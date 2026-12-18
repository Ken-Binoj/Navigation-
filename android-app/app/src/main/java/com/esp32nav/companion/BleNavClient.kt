package com.esp32nav.companion

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class BleConnectionState {
    Disconnected,
    Scanning,
    Connecting,
    Connected
}

class BleNavClient private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? =
        appContext.getSystemService(BluetoothManager::class.java)?.adapter
    private val preferences =
        appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private val writeMutex = Mutex()
    private val writeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _connectionState =
        MutableStateFlow(BleConnectionState.Disconnected)
    private val _lastError = MutableStateFlow<String?>(null)

    val connectionState: StateFlow<BleConnectionState> = _connectionState.asStateFlow()
    val lastError: StateFlow<String?> = _lastError.asStateFlow()
    val isRainLockEnabled: Boolean
        get() = rainLockEnabled
    val isProgressRingEnabled: Boolean
        get() = progressRingEnabled

    @Volatile
    private var gatt: BluetoothGatt? = null
    @Volatile
    private var routeCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile
    private var userRequestedDisconnect = false
    @Volatile
    private var rainLockEnabled = preferences.getBoolean(PREFERENCE_RAIN_LOCK, false)
    @Volatile
    private var progressRingEnabled =
        preferences.getBoolean(PREFERENCE_PROGRESS_RING, false)
    private var scanCallback: ScanCallback? = null
    private var isDirectConnectionAttempt = false
    private var automaticReconnectAttempt = false
    private var lastWriteMs = 0L
    private var pendingPayload: ByteArray? = null
    private var flushJob: Job? = null

    private val scanTimeout = Runnable {
        if (_connectionState.value == BleConnectionState.Scanning) {
            stopScanning()
            _connectionState.value = BleConnectionState.Disconnected
            _lastError.value = "No ESP32-Nav device found nearby."
            scheduleAutomaticReconnect()
        }
    }
    private val directConnectTimeout = Runnable {
        if (_connectionState.value == BleConnectionState.Connecting &&
            isDirectConnectionAttempt
        ) {
            fallbackToScan()
        }
    }
    private val automaticReconnect = Runnable {
        if (userRequestedDisconnect ||
            _connectionState.value != BleConnectionState.Disconnected
        ) return@Runnable
        automaticReconnectAttempt = true
        val savedAddress = preferences.getString(PREFERENCE_LAST_ADDRESS, null)
        if (savedAddress != null && MAC_ADDRESS.matches(savedAddress)) {
            connectDirectly(savedAddress)
        } else {
            startScanning(RECONNECT_SCAN_TIMEOUT_MILLIS)
        }
    }

    @get:SuppressLint("MissingPermission")
    val isBluetoothEnabled: Boolean
        get() = adapter?.isEnabled == true

    @SuppressLint("MissingPermission")
    fun connect() {
        userRequestedDisconnect = false
        automaticReconnectAttempt = false
        handler.removeCallbacks(automaticReconnect)
        if (!hasRequiredBlePermissions()) {
            _lastError.value = "Bluetooth permissions are required before scanning."
            return
        }
        val bluetoothAdapter = adapter
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            _lastError.value = "Bluetooth is unavailable or turned off."
            return
        }

        _lastError.value = null
        val savedAddress = preferences.getString(PREFERENCE_LAST_ADDRESS, null)
        if (savedAddress != null && MAC_ADDRESS.matches(savedAddress)) {
            connectDirectly(savedAddress)
        } else {
            startScanning()
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectDirectly(address: String) {
        _connectionState.value = BleConnectionState.Connecting
        isDirectConnectionAttempt = true
        try {
            val device = adapter?.getRemoteDevice(address)
            if (device == null) {
                startScanning()
                return
            }
            gatt = device.connectGatt(
                appContext,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE
            )
            if (gatt == null) {
                fallbackToScan()
            } else {
                handler.postDelayed(directConnectTimeout, DIRECT_CONNECT_TIMEOUT_MILLIS)
            }
        } catch (_: IllegalArgumentException) {
            startScanning()
        } catch (error: SecurityException) {
            failConnection("Bluetooth connect permission was not granted: ${error.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startScanning(timeoutMillis: Long = SCAN_TIMEOUT_MILLIS) {
        isDirectConnectionAttempt = false
        handler.removeCallbacks(directConnectTimeout)
        _connectionState.value = BleConnectionState.Scanning
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (_connectionState.value != BleConnectionState.Scanning) return
                val deviceNames = listOfNotNull(
                    result.scanRecord?.deviceName,
                    result.device.name
                )
                val advertisesService =
                    result.scanRecord?.serviceUuids?.contains(ParcelUuid(SERVICE_UUID)) == true
                if (deviceNames.any { it.equals(DEVICE_NAME, ignoreCase = true) } ||
                    advertisesService
                ) {
                    stopScanning()
                    _connectionState.value = BleConnectionState.Connecting
                    connectToScannedDevice(result.device)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                stopScanning()
                _connectionState.value = BleConnectionState.Disconnected
                _lastError.value = "BLE scan failed (code $errorCode)."
                scheduleAutomaticReconnect()
            }
        }

        scanCallback = callback
        try {
            adapter?.bluetoothLeScanner?.startScan(
                null,
                settings,
                callback
            ) ?: run {
                scanCallback = null
                _connectionState.value = BleConnectionState.Disconnected
                _lastError.value = "This device does not support BLE scanning."
                scheduleAutomaticReconnect()
                return
            }
            handler.postDelayed(scanTimeout, timeoutMillis)
        } catch (error: SecurityException) {
            stopScanning()
            _connectionState.value = BleConnectionState.Disconnected
            _lastError.value = "Bluetooth scan permission was not granted: ${error.message}"
            scheduleAutomaticReconnect()
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToScannedDevice(device: BluetoothDevice) {
        try {
            gatt = device.connectGatt(
                appContext,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE
            )
            if (gatt == null) failConnection("Could not start the BLE connection.")
        } catch (error: SecurityException) {
            failConnection("Bluetooth connect permission was not granted: ${error.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun fallbackToScan() {
        handler.removeCallbacks(directConnectTimeout)
        isDirectConnectionAttempt = false
        val failedGatt = gatt
        gatt = null
        routeCharacteristic = null
        failedGatt?.disconnect()
        failedGatt?.close()
        startScanning(
            if (automaticReconnectAttempt) {
                RECONNECT_SCAN_TIMEOUT_MILLIS
            } else {
                SCAN_TIMEOUT_MILLIS
            }
        )
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        userRequestedDisconnect = true
        handler.removeCallbacks(automaticReconnect)
        handler.removeCallbacks(scanTimeout)
        handler.removeCallbacks(directConnectTimeout)
        flushJob?.cancel()
        flushJob = null
        stopScanning()
        val currentGatt = gatt
        gatt = null
        isDirectConnectionAttempt = false
        routeCharacteristic = null
        pendingPayload = null
        lastWriteMs = 0L
        _connectionState.value = BleConnectionState.Disconnected
        if (currentGatt != null) {
            currentGatt.disconnect()
            currentGatt.close()
        }
    }

    fun setDisplayConfig(rainLock: Boolean, progressRing: Boolean) {
        rainLockEnabled = rainLock
        progressRingEnabled = progressRing
        preferences.edit()
            .putBoolean(PREFERENCE_RAIN_LOCK, rainLock)
            .putBoolean(PREFERENCE_PROGRESS_RING, progressRing)
            .apply()
        if (_connectionState.value != BleConnectionState.Connected) return
        val packet = configPacket().toByteArray(Charsets.UTF_8)
        writeScope.launch {
            writeMutex.withLock {
                if (_connectionState.value == BleConnectionState.Connected) {
                    writePayload(packet)
                }
            }
        }
    }

    suspend fun sendPayload(packet: String): Boolean = withContext(Dispatchers.Main.immediate) {
        writeMutex.withLock {
        val bytes = packet.toByteArray(Charsets.UTF_8)
        require(bytes.isNotEmpty() && bytes.size <= MAX_PAYLOAD_BYTES) {
            "BLE payload must contain 1 to $MAX_PAYLOAD_BYTES UTF-8 bytes."
        }
        if (_connectionState.value != BleConnectionState.Connected) {
            _lastError.value = "Connect to ESP32-Nav before sending a route."
            return@withLock false
        }

        if (packet == IDLE_PACKET || packet.startsWith("CFG|")) {
            if (packet == IDLE_PACKET) {
                flushJob?.cancel()
                flushJob = null
                pendingPayload = null
            }
            return@withLock writePayload(bytes)
        }

        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastWriteMs
        if (lastWriteMs == 0L || elapsed >= WRITE_INTERVAL_MILLIS) {
            flushJob?.cancel()
            flushJob = null
            pendingPayload = null
            return@withLock writePayload(bytes)
        }

        pendingPayload = coalesceLatestPayload(pendingPayload, bytes)
        if (flushJob?.isActive != true) {
            val remaining = (WRITE_INTERVAL_MILLIS - elapsed).coerceAtLeast(0L)
            flushJob = writeScope.launch {
                delay(remaining)
                flushPendingPayload()
            }
        }
        _lastError.value = null
        true
        }
    }

    private suspend fun flushPendingPayload() {
        writeMutex.withLock {
            val bytes = pendingPayload ?: return@withLock
            if (_connectionState.value != BleConnectionState.Connected) {
                pendingPayload = null
                return@withLock
            }
            var elapsed = SystemClock.elapsedRealtime() - lastWriteMs
            while (lastWriteMs != 0L && elapsed < WRITE_INTERVAL_MILLIS) {
                delay(WRITE_INTERVAL_MILLIS - elapsed)
                elapsed = SystemClock.elapsedRealtime() - lastWriteMs
            }
            pendingPayload = null
            if (!writePayload(bytes)) pendingPayload = bytes
        }
    }

    @SuppressLint("MissingPermission")
    private fun writePayload(bytes: ByteArray): Boolean {
        val currentGatt = gatt
        val characteristic = routeCharacteristic
        if (currentGatt == null || characteristic == null) {
            _lastError.value = "The route BLE characteristic is not available."
            return false
        }
        val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            currentGatt.writeCharacteristic(
                characteristic,
                bytes,
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType =
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            @Suppress("DEPRECATION")
            characteristic.value = bytes
            @Suppress("DEPRECATION")
            currentGatt.writeCharacteristic(characteristic)
        }
        if (!accepted) {
            _lastError.value = "The BLE route write was rejected."
            return false
        }
        lastWriteMs = SystemClock.elapsedRealtime()
        _lastError.value = null
        return true
    }

    private fun coalesceLatestPayload(previous: ByteArray?, latest: ByteArray): ByteArray {
        if (previous == null) return latest
        val previousText = previous.toString(Charsets.UTF_8)
        val latestText = latest.toString(Charsets.UTF_8)
        val previousParts = previousText.split('|', limit = 6)
        val latestParts = latestText.split('|', limit = 6)
        if (latestParts.size >= 4 && latestParts[0] != "F" &&
            latestParts[3].isEmpty() && previousParts.size >= 4 &&
            previousParts[3].isNotEmpty()
        ) {
            var points = latestParts[2].split(';').filter(String::isNotEmpty)
            val label = previousParts[3]
            var stubs = latestParts.getOrElse(4) { "" }
                .split(';')
                .filter(String::isNotEmpty)
            fun mergePayload(labelValue: String = label): String =
                "${latestParts[0]}|${latestParts[1]}|" +
                    "${points.joinToString(";")}|$labelValue|" +
                    "${stubs.joinToString(";")}" +
                    if (latestParts.size >= 6) "|${latestParts[5]}" else ""

            var merged = mergePayload()
            while (merged.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES &&
                stubs.isNotEmpty()
            ) {
                stubs = stubs.dropLast(1)
                merged = mergePayload()
            }
            while (merged.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES &&
                points.size > 2
            ) {
                points = points.filterIndexed { index, _ ->
                    index == 0 || index == points.lastIndex || index % 2 == 0
                }
                merged = mergePayload()
            }
            var boundedLabel = label
            while (merged.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES &&
                boundedLabel.isNotEmpty()
            ) {
                val count = boundedLabel.codePointCount(0, boundedLabel.length)
                boundedLabel = boundedLabel.substring(
                    0,
                    boundedLabel.offsetByCodePoints(0, count - 1)
                )
                merged = mergePayload(boundedLabel)
            }
            if (merged.toByteArray(Charsets.UTF_8).size <= MAX_PAYLOAD_BYTES) {
                return merged.toByteArray(Charsets.UTF_8)
            }
        }
        return latest
    }

    private fun resetWriteQueue() {
        flushJob?.cancel()
        flushJob = null
        pendingPayload = null
        lastWriteMs = 0L
    }

    @SuppressLint("MissingPermission")
    fun close() {
        handler.removeCallbacks(automaticReconnect)
        handler.removeCallbacks(scanTimeout)
        handler.removeCallbacks(directConnectTimeout)
        flushJob?.cancel()
        flushJob = null
        stopScanning()
        isDirectConnectionAttempt = false
        pendingPayload = null
        lastWriteMs = 0L
        gatt?.close()
        gatt = null
        routeCharacteristic = null
        _connectionState.value = BleConnectionState.Disconnected
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(
            currentGatt: BluetoothGatt,
            status: Int,
            newState: Int
        ) {
            if (gatt !== currentGatt) {
                currentGatt.close()
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                if (isDirectConnectionAttempt) {
                    fallbackToScan()
                    return
                }
                failConnection("BLE connection failed (status $status).")
                currentGatt.close()
                return
            }

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    handler.removeCallbacks(directConnectTimeout)
                    isDirectConnectionAttempt = false
                    _connectionState.value = BleConnectionState.Connecting
                    if (!currentGatt.requestMtu(REQUESTED_MTU)) {
                        failConnection("Could not request the BLE MTU.")
                        currentGatt.disconnect()
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (isDirectConnectionAttempt) {
                        fallbackToScan()
                        return
                    }
                    currentGatt.close()
                    if (gatt === currentGatt) gatt = null
                    routeCharacteristic = null
                    handler.post { resetWriteQueue() }
                    _connectionState.value = BleConnectionState.Disconnected
                    scheduleAutomaticReconnect()
                }
            }
        }

        override fun onMtuChanged(currentGatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS || mtu < MIN_WRITE_MTU) {
                failConnection("BLE MTU negotiation failed (negotiated $mtu bytes).")
                currentGatt.disconnect()
                return
            }
            if (!currentGatt.discoverServices()) {
                failConnection("Could not discover BLE services.")
                currentGatt.disconnect()
            }
        }

        override fun onServicesDiscovered(currentGatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failConnection("BLE service discovery failed.")
                currentGatt.disconnect()
                return
            }
            val characteristic = currentGatt
                .getService(SERVICE_UUID)
                ?.getCharacteristic(ROUTE_CHARACTERISTIC_UUID)
            if (characteristic == null) {
                failConnection("ESP32-Nav is missing the route characteristic.")
                currentGatt.disconnect()
                return
            }

            routeCharacteristic = characteristic
            resetWriteQueue()
            preferences.edit()
                .putString(PREFERENCE_LAST_ADDRESS, currentGatt.device.address)
                .apply()
            if (!writePayload(configPacket().toByteArray(Charsets.UTF_8))) {
                currentGatt.disconnect()
                return
            }
            automaticReconnectAttempt = false
            _lastError.value = null
            _connectionState.value = BleConnectionState.Connected
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanning() {
        handler.removeCallbacks(scanTimeout)
        val callback = scanCallback ?: return
        scanCallback = null
        try {
            adapter?.bluetoothLeScanner?.stopScan(callback)
        } catch (error: SecurityException) {
            _lastError.value = "Bluetooth scan permission was revoked: ${error.message}"
        }
    }

    private fun failConnection(message: String) {
        handler.removeCallbacks(directConnectTimeout)
        isDirectConnectionAttempt = false
        _lastError.value = message
        routeCharacteristic = null
        _connectionState.value = BleConnectionState.Disconnected
        scheduleAutomaticReconnect()
    }

    private fun configPacket(): String =
        "CFG|R${if (rainLockEnabled) 1 else 0}|P${if (progressRingEnabled) 1 else 0}"

    private fun scheduleAutomaticReconnect() {
        if (userRequestedDisconnect) return
        handler.removeCallbacks(automaticReconnect)
        handler.postDelayed(automaticReconnect, RECONNECT_INTERVAL_MILLIS)
    }

    private fun hasRequiredBlePermissions(): Boolean {
        val requiredPermissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                android.Manifest.permission.BLUETOOTH_SCAN,
                android.Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            listOf(android.Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return requiredPermissions.all { permission ->
            ContextCompat.checkSelfPermission(appContext, permission) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    companion object {
        const val DEVICE_NAME = "ESP32-Nav"
        private const val IDLE_PACKET = "IDLE"
        private const val REQUESTED_MTU = 512
        private const val MIN_WRITE_MTU = 383
        private const val MAX_PAYLOAD_BYTES = 380
        private const val SCAN_TIMEOUT_MILLIS = 10_000L
        private const val RECONNECT_SCAN_TIMEOUT_MILLIS = 5_000L
        private const val DIRECT_CONNECT_TIMEOUT_MILLIS = 3_000L
        private const val RECONNECT_INTERVAL_MILLIS = 4_000L
        private const val WRITE_INTERVAL_MILLIS = 150L
        private const val PREFERENCES_NAME = "ble_nav_preferences"
        private const val PREFERENCE_LAST_ADDRESS = "last_connected_address"
        private const val PREFERENCE_RAIN_LOCK = "rain_lock_enabled"
        private const val PREFERENCE_PROGRESS_RING = "progress_ring_enabled"
        private val MAC_ADDRESS =
            Regex("(?i)[0-9a-f]{2}(?::[0-9a-f]{2}){5}")
        val SERVICE_UUID: UUID = UUID.fromString("12345678-1234-1234-1234-1234567890ab")
        val ROUTE_CHARACTERISTIC_UUID: UUID =
            UUID.fromString("12345678-1234-1234-1234-1234567890ac")

        @Volatile
        private var sharedInstance: BleNavClient? = null

        fun getInstance(context: Context): BleNavClient =
            sharedInstance ?: synchronized(this) {
                sharedInstance ?: BleNavClient(context).also { sharedInstance = it }
            }
    }
}
