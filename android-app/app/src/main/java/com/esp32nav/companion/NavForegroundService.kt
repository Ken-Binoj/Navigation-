package com.esp32nav.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class NavForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val routeRepository by lazy { RouteRepository() }
    private val placeNameResolver by lazy { PlaceNameResolver(this) }
    private val bleClient by lazy { BleNavClient.getInstance(this) }
    private val locationClient by lazy {
        LocationServices.getFusedLocationProviderClient(this)
    }

    private var activeRoute: NavigationRoute? = null
    private var destination: GeoPoint? = null
    private var intermediatePoints: List<GeoPoint> = emptyList()
    private var travelMode = RouteRepository.TRAVEL_MODE_TWO_WHEELER
    private var destinationName = "Destination"
    private var currentPlaceName = RouteRepository.FALLBACK_PLACE_NAME
    private var lastSentPlaceName = ""
    private var latestSample: SimulationSample? = null
    private var routeMatcher = NavProjection.RouteProgressMatcher()
    private var payloadSmoother = NavProjection.RoutePayloadSmoother()
    private var locationCallback: LocationCallback? = null
    private var placeLookupJob: Job? = null
    private var rerouteJob: Job? = null
    private var connectionWatcher: Job? = null
    private var keepaliveJob: Job? = null
    private var lastMovingBearing: Float? = null
    private var offRouteSinceMillis = 0L
    private var lastRerouteAtMillis = 0L
    private var isReroutingOrOffRoute = false
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_TRIP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val startIntent = intent ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        if (startIntent.action == ACTION_UPDATE_ROUTE) {
            val updatedRoute = startIntent.navigationRoute() ?: return START_NOT_STICKY
            if (activeRoute == null) return START_NOT_STICKY
            activeRoute = updatedRoute
            publishRoute(updatedRoute, "Route details updated")
            serviceScope.launch { sendLatestPayload() }
            return START_STICKY
        }
        val route = startIntent.navigationRoute()
        val destinationLatitude =
            startIntent.getDoubleExtra(EXTRA_DESTINATION_LATITUDE, Double.NaN)
        val destinationLongitude =
            startIntent.getDoubleExtra(EXTRA_DESTINATION_LONGITUDE, Double.NaN)
        if (route == null || destinationLatitude?.isFinite() != true ||
            destinationLongitude?.isFinite() != true
        ) {
            stopSelf()
            return START_NOT_STICKY
        }

        activeRoute = route
        destination = GeoPoint(destinationLatitude, destinationLongitude)
        intermediatePoints = parseIntermediatePoints(
            startIntent.getStringExtra(EXTRA_INTERMEDIATE_POINTS)
        )
        travelMode = startIntent.getStringExtra(EXTRA_TRAVEL_MODE)
            ?.takeIf {
                it == RouteRepository.TRAVEL_MODE_TWO_WHEELER ||
                    it == RouteRepository.TRAVEL_MODE_DRIVE
            }
            ?: RouteRepository.TRAVEL_MODE_TWO_WHEELER
        destinationName = NavProjection.sanitizeLabel(
            startIntent.getStringExtra(EXTRA_DESTINATION_NAME).orEmpty()
                .ifBlank { "Destination" }
        )
        createNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        acquireWakeLock()
        startLocationTracking()
        observeBleConnection()
        startKeepalive()
        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        locationCallback?.let { locationClient.removeLocationUpdates(it) }
        locationCallback = null
        placeLookupJob?.cancel()
        rerouteJob?.cancel()
        connectionWatcher?.cancel()
        keepaliveJob?.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        serviceScope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }

    private fun startLocationTracking() {
        if (locationCallback != null) return
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                result.lastLocation?.let(::handleLocation)
            }
        }
        locationCallback = callback
        try {
            locationClient.requestLocationUpdates(
                LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
                    .setMinUpdateIntervalMillis(500L)
                    .build(),
                callback,
                Looper.getMainLooper()
            ).addOnFailureListener { error ->
                publishStatus("GPS update failed: ${error.message ?: "unknown error"}")
            }
        } catch (error: SecurityException) {
            publishStatus("Location permission is required: ${error.message}")
        }
    }

    private fun handleLocation(location: Location) {
        val route = activeRoute ?: return
        val point = GeoPoint(location.latitude, location.longitude)
        val match = routeMatcher.match(point, route)
        val bearing = if (
            location.hasBearing() && location.hasSpeed() && location.speed >= 2.0f
        ) {
            location.bearing.also { lastMovingBearing = it }
        } else {
            match?.segmentBearingDegrees ?: lastMovingBearing ?: 0f
        }
        latestSample = SimulationSample(point, bearing)
        val gpsText = "GPS: %.5f, %.5f · %.0f°".format(
            location.latitude,
            location.longitude,
            bearing
        )
        publishSample(point, bearing, gpsText)
        checkForReroute(location, point, match)
        serviceScope.launch {
            resolvePlaceNameIfEligible(location, point)
            sendLatestPayload()
        }
    }

    private suspend fun resolvePlaceNameIfEligible(location: Location, point: GeoPoint) {
        val locationAgeNanos =
            android.os.SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos
        val eligible = location.hasAccuracy() &&
            location.accuracy <= MAX_GEOCODE_ACCURACY_METERS &&
            location.elapsedRealtimeNanos > 0L &&
            locationAgeNanos in 0L..MAX_GEOCODE_LOCATION_AGE_NANOS
        if (!eligible || placeLookupJob?.isActive == true) return
        placeLookupJob = serviceScope.launch {
            val resolvedName = placeNameResolver.resolveIfNeeded(point)
            if (!resolvedName.isNullOrBlank() && resolvedName != currentPlaceName) {
                currentPlaceName = resolvedName
                sendLatestPayload()
            }
        }
    }

    private fun checkForReroute(
        location: Location,
        point: GeoPoint,
        match: NavProjection.RouteMatch?
    ) {
        if (!location.hasAccuracy() || location.accuracy > MAX_REROUTE_ACCURACY_METERS) {
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (match == null || match.perpendicularDistanceMeters <= OFF_ROUTE_DISTANCE_METERS) {
            offRouteSinceMillis = 0L
            rerouteJob?.cancel()
            rerouteJob = null
            updateReroutingState(false)
            return
        }
        updateReroutingState(true)
        if (offRouteSinceMillis == 0L) offRouteSinceMillis = now
        val longEnough = now - offRouteSinceMillis >= OFF_ROUTE_DURATION_MILLIS
        val cooldownComplete = lastRerouteAtMillis == 0L ||
            now - lastRerouteAtMillis >= REROUTE_COOLDOWN_MILLIS
        if (!longEnough || !cooldownComplete || rerouteJob?.isActive == true) return

        val destination = destination ?: return
        lastRerouteAtMillis = now
        publishStatus("Rerouting...")
        rerouteJob = serviceScope.launch {
            try {
                val result = routeRepository.fetchDrivingRoute(
                    start = point,
                    destination = destination,
                    useFallbackOnError = false,
                    intermediates = intermediatePoints,
                    travelMode = travelMode
                )
                val reroutedRoute = result.routes.firstOrNull() ?: result.route
                activeRoute = reroutedRoute
                routeMatcher.reset()
                payloadSmoother = NavProjection.RoutePayloadSmoother()
                offRouteSinceMillis = 0L
                updateReroutingState(false)
                publishRoute(reroutedRoute, "Reroute complete")
                sendLatestPayload()
                if (reroutedRoute.sourceLabel.startsWith("Google") &&
                    reroutedRoute.stubStatus == RouteRepository.LOADING_STUB_STATUS
                ) {
                    serviceScope.launch {
                        try {
                            val enrichedRoute =
                                routeRepository.enrichRouteWithOsrmStubs(reroutedRoute)
                            if (activeRoute === reroutedRoute) {
                                activeRoute = enrichedRoute
                                publishRoute(enrichedRoute, "Reroute stubs updated")
                                sendLatestPayload()
                            }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            publishStatus("Reroute stub enrichment failed")
                        }
                    }
                }
            } catch (error: IOException) {
                publishStatus(error.message?.takeIf {
                    it.startsWith("OSRM route failed:")
                } ?: "OSRM reroute failed: ${error.javaClass.simpleName}")
            } catch (error: JSONException) {
                publishStatus("OSRM reroute failed: invalid response")
            } catch (error: CancellationException) {
                throw error
            }
        }
    }

    private suspend fun sendLatestPayload() {
        val sample = latestSample ?: return
        val route = activeRoute ?: return
        val remainingRouteMeters = NavProjection.remainingRouteDistanceMeters(
            sample.location,
            route,
            routeMatcher
        )
        val arrived = remainingRouteMeters <= ARRIVAL_RADIUS_METERS
        val arrivalLabel = if (arrived) destinationName else null
        val label = if (arrivalLabel == null) {
            currentPlaceName.takeIf {
                it.isNotBlank() && it != lastSentPlaceName
            }.orEmpty()
        } else {
            ""
        }
        val routePacket = payloadSmoother.buildPayload(
            sample.location,
            sample.bearingDegrees,
            route,
            routeMatcher,
            label = label,
            arrivalLabel = arrivalLabel,
        )
        val totalDistance = NavProjection.routeDistanceMeters(route)
        val geometryDistance = NavProjection.routeGeometryDistanceMeters(route)
        val progressPct = if (geometryDistance > 0.0) {
            (routeMatcher.lastMatchedRouteDistanceMeters / geometryDistance * 100.0)
                .toInt().coerceIn(0, 100)
        } else {
            0
        }
        val etaSeconds = (if (totalDistance > 0.0 && route.durationSeconds > 0.0) {
            (route.durationSeconds * remainingRouteMeters / totalDistance).toLong()
        } else {
            0L
        })
        val etaText = SimpleDateFormat("h:mm a", Locale.getDefault()).format(
            Date(System.currentTimeMillis() + etaSeconds * 1_000L)
        )
        val meta = NavProjection.formatMeta(
            progressPct = progressPct,
            remainingDistanceText =
                NavProjection.formatRemainingTripDistance(remainingRouteMeters),
            etaText = etaText,
            rainLockEnabled = bleClient.isRainLockEnabled,
            progressRingEnabled = bleClient.isProgressRingEnabled,
            rerouting = isReroutingOrOffRoute
        )
        val packet = NavProjection.appendMeta(routePacket, meta)
        val sent = try {
            bleClient.sendPayload(packet)
        } catch (error: IllegalArgumentException) {
            publishStatus(error.message ?: "Could not send the route payload.")
            false
        }
        if (sent) {
            if (arrivalLabel != null) {
                lastSentPlaceName = ""
            } else if (label.isNotEmpty()) {
                lastSentPlaceName = label
            }
        }
        publishPayload(packet)
    }

    private fun observeBleConnection() {
        if (connectionWatcher?.isActive == true) return
        connectionWatcher = serviceScope.launch {
            var wasConnected = false
            bleClient.connectionState.collect { state ->
                val connected = state == BleConnectionState.Connected
                if (connected && !wasConnected) {
                    lastSentPlaceName = ""
                    sendLatestPayload()
                }
                wasConnected = connected
            }
        }
    }

    private fun startKeepalive() {
        if (keepaliveJob?.isActive == true) return
        keepaliveJob = serviceScope.launch {
            while (true) {
                delay(KEEPALIVE_INTERVAL_MILLIS)
                if (bleClient.connectionState.value == BleConnectionState.Connected) {
                    sendLatestPayload()
                }
            }
        }
    }

    private fun publishSample(point: GeoPoint, bearing: Float, status: String) {
        publish(ACTION_UPDATE) {
            putExtra(EXTRA_LATITUDE, point.latitude)
            putExtra(EXTRA_LONGITUDE, point.longitude)
            putExtra(EXTRA_BEARING, bearing)
            putExtra(EXTRA_LOCATION_MESSAGE, status)
            putExtra(EXTRA_PLACE_NAME, currentPlaceName)
        }
    }

    private fun publishStatus(status: String) {
        publish(ACTION_UPDATE) { putExtra(EXTRA_STATUS, status) }
    }

    private fun updateReroutingState(active: Boolean) {
        if (isReroutingOrOffRoute == active) return
        isReroutingOrOffRoute = active
        publish(ACTION_UPDATE) { putExtra(EXTRA_REROUTING, active) }
    }

    private fun publishPayload(payload: String) {
        publish(ACTION_UPDATE) { putExtra(EXTRA_PAYLOAD, payload) }
    }

    private fun publishRoute(route: NavigationRoute, status: String) {
        publish(ACTION_UPDATE) {
            putExtra(EXTRA_ROUTE, route as java.io.Serializable)
            putExtra(EXTRA_STATUS, status)
        }
    }

    private inline fun publish(action: String, extras: Intent.() -> Unit) {
        sendBroadcast(Intent(action).setPackage(packageName).apply(extras))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Navigation session",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps live navigation and the ESP32 display connection active."
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_directions)
            .setContentTitle("ESP32 Nav Active")
            .setContentText("Streaming to display")
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:NavForegroundService")
            .apply { acquire() }
    }

    private fun Intent.navigationRoute(): NavigationRoute? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return getSerializableExtra(EXTRA_ROUTE, NavigationRoute::class.java)
        }
        @Suppress("DEPRECATION")
        return getSerializableExtra(EXTRA_ROUTE) as? NavigationRoute
    }

    private fun parseIntermediatePoints(value: String?): List<GeoPoint> =
        value.orEmpty().split(';').mapNotNull { encodedPoint ->
            val coordinates = encodedPoint.split(',')
            if (coordinates.size != 2) return@mapNotNull null
            val latitude = coordinates[0].toDoubleOrNull() ?: return@mapNotNull null
            val longitude = coordinates[1].toDoubleOrNull() ?: return@mapNotNull null
            if (!latitude.isFinite() || !longitude.isFinite() ||
                latitude !in -90.0..90.0 || longitude !in -180.0..180.0
            ) {
                return@mapNotNull null
            }
            GeoPoint(latitude, longitude)
        }

    companion object {
        const val ACTION_START_TRIP = "com.esp32nav.companion.action.START_TRIP"
        const val ACTION_STOP_TRIP = "com.esp32nav.companion.action.STOP_TRIP"
        const val ACTION_UPDATE_ROUTE = "com.esp32nav.companion.action.UPDATE_ROUTE"
        const val ACTION_UPDATE = "com.esp32nav.companion.action.NAV_UPDATE"
        const val EXTRA_ROUTE = "route"
        const val EXTRA_DESTINATION_LATITUDE = "destination_latitude"
        const val EXTRA_DESTINATION_LONGITUDE = "destination_longitude"
        const val EXTRA_DESTINATION_NAME = "destination_name"
        const val EXTRA_INTERMEDIATE_POINTS = "intermediate_points"
        const val EXTRA_TRAVEL_MODE = "travel_mode"
        const val EXTRA_LATITUDE = "latitude"
        const val EXTRA_LONGITUDE = "longitude"
        const val EXTRA_BEARING = "bearing"
        const val EXTRA_LOCATION_MESSAGE = "location_message"
        const val EXTRA_PLACE_NAME = "place_name"
        const val EXTRA_STATUS = "status"
        const val EXTRA_PAYLOAD = "payload"
        const val EXTRA_REROUTING = "rerouting_or_off_route"

        private const val NOTIFICATION_CHANNEL_ID = "navigation_session"
        private const val NOTIFICATION_ID = 501
        private const val MAX_GEOCODE_ACCURACY_METERS = 60f
        private const val MAX_GEOCODE_LOCATION_AGE_NANOS = 15_000_000_000L
        private const val OFF_ROUTE_DISTANCE_METERS = 45.0
        private const val MAX_REROUTE_ACCURACY_METERS = 40f
        private const val OFF_ROUTE_DURATION_MILLIS = 3_000L
        private const val REROUTE_COOLDOWN_MILLIS = 15_000L
        private const val ARRIVAL_RADIUS_METERS = 20.0
        private const val KEEPALIVE_INTERVAL_MILLIS = 2_500L
    }
}
