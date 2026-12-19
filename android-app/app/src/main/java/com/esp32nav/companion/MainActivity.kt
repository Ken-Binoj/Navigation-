package com.esp32nav.companion

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.location.Location
import android.os.Process
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.esp32nav.companion.ui.theme.NAV_PrototypeTheme
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.LocationSettingsRequest
import com.google.android.gms.location.Priority
import com.google.android.gms.common.api.ResolvableApiException
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import androidx.compose.animation.core.Animatable
import org.json.JSONException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

internal data class ShareRequest(val id: Int, val text: String)

private data class PendingGpsShare(
    val requestId: Int,
    val requestText: String,
    val destination: SharedDestination
)

private const val CRASH_PREFERENCES = "ble_nav_preferences"
private const val LAST_CRASH_TRACE_KEY = "last_crash_trace"
private const val MAX_CRASH_TRACE_LENGTH = 4_000
private val crashHandlerInstalled = AtomicBoolean(false)

class MainActivity : ComponentActivity() {
    internal var shareRequest by mutableStateOf<ShareRequest?>(null)
        private set
    private var nextShareRequestId = 0

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashLogHandler()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = AndroidColor.rgb(9, 11, 16)
        window.navigationBarColor = AndroidColor.rgb(9, 11, 16)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        receiveShareIntent(intent)
        setContent {
            NAV_PrototypeTheme(dynamicColor = false) {
                NavigationScreen()
            }
        }
    }

    private fun installCrashLogHandler() {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                getSharedPreferences(CRASH_PREFERENCES, Context.MODE_PRIVATE)
                    .edit()
                    .putString(
                        LAST_CRASH_TRACE_KEY,
                        Log.getStackTraceString(throwable).take(MAX_CRASH_TRACE_LENGTH)
                    )
                    .commit()
            } finally {
                if (previousHandler != null) {
                    previousHandler.uncaughtException(thread, throwable)
                } else {
                    Process.killProcess(Process.myPid())
                    exitProcess(10)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveShareIntent(intent)
    }

    private fun receiveShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND ||
            intent.type?.substringBefore(';') != "text/plain"
        ) {
            return
        }
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            ?.takeIf(String::isNotBlank)
            ?: return
        shareRequest = ShareRequest(++nextShareRequestId, sharedText)
    }
}

@Composable
private fun NavigationScreen() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val crashPreferences = remember {
        context.getSharedPreferences(CRASH_PREFERENCES, Context.MODE_PRIVATE)
    }
    var lastCrashTrace by rememberSaveable {
        mutableStateOf(
            crashPreferences.getString(LAST_CRASH_TRACE_KEY, "")
                ?.takeIf(String::isNotBlank)
        )
    }
    val scope = rememberCoroutineScope()
    val routeRepository = remember { RouteRepository() }
    val shareParser = remember { GoogleMapsShareParser(context) }
    val placeNameResolver = remember { PlaceNameResolver(context) }
    val bleClient = remember { BleNavClient.getInstance(context) }
    val displayPreferences = remember {
        context.getSharedPreferences("ble_nav_preferences", Context.MODE_PRIVATE)
    }
    val connectionState by bleClient.connectionState.collectAsState()
    val bleError by bleClient.lastError.collectAsState()
    val locationClient = remember { LocationServices.getFusedLocationProviderClient(context) }
    val shareRequest = (context as? MainActivity)?.shareRequest
    var pendingSharedText by rememberSaveable {
        mutableStateOf(shareRequest?.text)
    }

    var route by remember { mutableStateOf(RouteRepository.FALLBACK_ROUTE) }
    var availableRoutes by remember { mutableStateOf(listOf(RouteRepository.FALLBACK_ROUTE)) }
    var routeLoaded by remember { mutableStateOf(false) }
    var selectedRouteIndex by remember { mutableIntStateOf(0) }
    var progress by remember { mutableFloatStateOf(0f) }
    var isAutoRunning by remember { mutableStateOf(false) }
    var liveGpsMode by remember { mutableStateOf(false) }
    var liveSample by remember { mutableStateOf<SimulationSample?>(null) }
    var locationMessage by remember { mutableStateOf("Simulator ready") }
    var routeMessage by remember { mutableStateOf("") }
    var servicePayload by remember { mutableStateOf<String?>(null) }
    var currentPlaceName by remember {
        mutableStateOf(RouteRepository.FALLBACK_PLACE_NAME)
    }
    var lastSentPlaceName by remember { mutableStateOf("") }
    var liveLocationEligibleForGeocoding by remember { mutableStateOf(false) }
    var liveLocationAccuracyMeters by remember { mutableFloatStateOf(Float.POSITIVE_INFINITY) }
    var permissionMessage by remember { mutableStateOf<String?>(null) }
    var isFetchingRoute by remember { mutableStateOf(false) }
    var isResolvingSharedRoute by remember { mutableStateOf(false) }
    var sharedRouteRequestGeneration by remember { mutableIntStateOf(0) }
    var sharedDestination by remember { mutableStateOf<SharedDestination?>(null) }
    var selectedTravelMode by remember {
        mutableStateOf(RouteRepository.TRAVEL_MODE_TWO_WHEELER)
    }
    var routeStartLocation by remember { mutableStateOf<GeoPoint?>(null) }
    var sharedRouteAvailable by remember { mutableStateOf(false) }
    var tripActive by remember { mutableStateOf(false) }
    var tripServiceStarted by remember { mutableStateOf(false) }
    var switchingTravelMode by remember { mutableStateOf<String?>(null) }
    var stubDebounceJob by remember { mutableStateOf<Job?>(null) }
    var stubEnrichmentInFlight by remember {
        mutableStateOf(emptySet<NavigationRoute>())
    }
    var isRerouting by remember { mutableStateOf(false) }
    var isReroutingOrOffRoute by remember { mutableStateOf(false) }
    var rainLockEnabled by remember {
        mutableStateOf(displayPreferences.getBoolean("rain_lock_enabled", false))
    }
    var progressRingEnabled by remember {
        mutableStateOf(displayPreferences.getBoolean("progress_ring_enabled", false))
    }
    var retryAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingPermissionAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingPermissionSet by remember { mutableStateOf(emptyList<String>()) }
    var pendingGpsShare by remember { mutableStateOf<PendingGpsShare?>(null) }
    var gpsRouteContinuation by remember { mutableStateOf<PendingGpsShare?>(null) }
    var gpsPromptDestination by remember { mutableStateOf<SharedDestination?>(null) }
    var pendingBluetoothAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingNotificationAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val routeMatcher = remember(
        route.points,
        route.steps,
        route.totalDistanceMeters,
        route.durationSeconds
    ) { NavProjection.RouteProgressMatcher() }
    val currentRoute by rememberUpdatedState(route)
    val currentRouteMatcher by rememberUpdatedState(routeMatcher)

    LaunchedEffect(rainLockEnabled, progressRingEnabled) {
        displayPreferences.edit()
            .putBoolean("rain_lock_enabled", rainLockEnabled)
            .putBoolean("progress_ring_enabled", progressRingEnabled)
            .apply()
        bleClient.setDisplayConfig(rainLockEnabled, progressRingEnabled)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val action = pendingPermissionAction
        val requested = pendingPermissionSet
        pendingPermissionAction = null
        pendingPermissionSet = emptyList()
        if (action != null && arePermissionsGranted(context, requested)) {
            permissionMessage = null
            action()
        } else if (action != null) {
            permissionMessage = "Permission denied. Enable the requested access to continue."
            isResolvingSharedRoute = false
        }
    }

    val bluetoothEnableLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val action = pendingBluetoothAction
        pendingBluetoothAction = null
        if (result.resultCode == Activity.RESULT_OK) {
            action?.invoke()
        } else {
            permissionMessage = "Bluetooth must be enabled to connect to ESP32-Nav."
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingNotificationAction
        pendingNotificationAction = null
        if (!granted) {
            permissionMessage =
                "Notifications are disabled; navigation will continue without a visible notification."
        }
        action?.invoke()
    }

    val locationSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val pending = pendingGpsShare
        if (pending != null &&
            (context as? MainActivity)?.shareRequest?.id == pending.requestId
        ) {
            if (result.resultCode == Activity.RESULT_OK) {
                pendingGpsShare = null
                gpsPromptDestination = null
                permissionMessage = null
                gpsRouteContinuation = pending
            } else {
                gpsPromptDestination = pending.destination
                permissionMessage = GPS_OFF_MESSAGE
                routeMessage = GPS_OFF_MESSAGE
                isResolvingSharedRoute = false
            }
        }
    }

    fun withPermissions(permissions: List<String>, action: () -> Unit) {
        val missing = permissions.filterNot { permissionGranted(context, it) }
        if (missing.isEmpty()) {
            permissionMessage = null
            action()
        } else {
            pendingPermissionAction = action
            pendingPermissionSet = permissions
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    fun withBluetoothEnabled(action: () -> Unit) {
        if (bleClient.isBluetoothEnabled) {
            action()
        } else {
            pendingBluetoothAction = action
            bluetoothEnableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }
    }

    fun withNotificationPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !permissionGranted(context, Manifest.permission.POST_NOTIFICATIONS)
        ) {
            pendingNotificationAction = action
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            action()
        }
    }

    fun startTrip() {
        val destination = sharedDestination ?: return
        isAutoRunning = false
        withPermissions(tripPermissions()) {
            withBluetoothEnabled {
                withNotificationPermission {
                    scope.launch {
                        placeNameResolver.reset()
                        currentPlaceName = RouteRepository.FALLBACK_PLACE_NAME
                        lastSentPlaceName = ""
                        isReroutingOrOffRoute = false
                        servicePayload = null
                        tripServiceStarted = false
                        liveLocationEligibleForGeocoding = false
                        tripActive = true
                        liveGpsMode = true
                        locationMessage = "Waiting for GPS fix…"
                        if (connectionState == BleConnectionState.Disconnected) {
                            bleClient.connect()
                        }
                        val serviceIntent = Intent(
                            context,
                            NavForegroundService::class.java
                        ).apply {
                            action = NavForegroundService.ACTION_START_TRIP
                            putExtra(
                                NavForegroundService.EXTRA_ROUTE,
                                route as java.io.Serializable
                            )
                            putExtra(
                                NavForegroundService.EXTRA_DESTINATION_LATITUDE,
                                destination.lat
                            )
                            putExtra(
                                NavForegroundService.EXTRA_DESTINATION_LONGITUDE,
                                destination.lon
                            )
                            putExtra(NavForegroundService.EXTRA_DESTINATION_NAME, destination.name)
                            putExtra(
                                NavForegroundService.EXTRA_INTERMEDIATE_POINTS,
                                destination.waypoints.joinToString(";") {
                                    "${it.latitude},${it.longitude}"
                                }
                            )
                            putExtra(
                                NavForegroundService.EXTRA_TRAVEL_MODE,
                                selectedTravelMode
                            )
                        }
                        ContextCompat.startForegroundService(context, serviceIntent)
                        tripServiceStarted = true
                    }
                }
            }
        }
    }

    fun startSimulation() {
        isAutoRunning = false
        isReroutingOrOffRoute = false
        tripActive = false
        tripServiceStarted = false
        liveGpsMode = false
        liveSample = null
        liveLocationEligibleForGeocoding = false
        locationMessage = "Simulator ready"
        servicePayload = null
        lastSentPlaceName = ""
        progress = 0f
        routeMatcher.reset()
        sharedRouteAvailable = false
        routeLoaded = true
        context.stopService(Intent(context, NavForegroundService::class.java))

        if (connectionState == BleConnectionState.Disconnected) {
            withPermissions(bluetoothPermissions()) {
                withBluetoothEnabled {
                    if (connectionState == BleConnectionState.Disconnected) {
                        bleClient.connect()
                    }
                }
            }
        }
    }

    fun cancelRouteSelection() {
        stubDebounceJob?.cancel()
        isAutoRunning = false
        routeLoaded = false
        sharedRouteAvailable = false
        sharedDestination = null
        routeStartLocation = null
        route = RouteRepository.FALLBACK_ROUTE
        availableRoutes = listOf(RouteRepository.FALLBACK_ROUTE)
        selectedRouteIndex = 0
        progress = 0f
        routeMessage = ""
        retryAction = null
    }

    fun cacheStubResult(original: NavigationRoute, updated: NavigationRoute) {
        val index = availableRoutes.indexOf(original)
        if (index < 0) return
        val nextRoutes = availableRoutes.toMutableList()
        nextRoutes[index] = updated
        availableRoutes = nextRoutes
        if (route == original) {
            route = updated
            if (tripActive && tripServiceStarted) {
                val updateIntent = Intent(context, NavForegroundService::class.java).apply {
                    action = NavForegroundService.ACTION_UPDATE_ROUTE
                    putExtra(NavForegroundService.EXTRA_ROUTE, updated as java.io.Serializable)
                }
                ContextCompat.startForegroundService(context, updateIntent)
            }
        }
    }

    fun scheduleSelectedRouteStubEnrichment(index: Int) {
        val selected = availableRoutes.getOrNull(index) ?: return
        if (!selected.sourceLabel.startsWith("Google") ||
            selected.stubStatus != RouteRepository.LOADING_STUB_STATUS ||
            selected in stubEnrichmentInFlight
        ) {
            return
        }
        stubDebounceJob?.cancel()
        stubDebounceJob = scope.launch {
            delay(STUB_ENRICHMENT_DEBOUNCE_MILLIS)
            if (selectedRouteIndex != index ||
                availableRoutes.getOrNull(index) != selected ||
                selected in stubEnrichmentInFlight
            ) {
                return@launch
            }
            stubEnrichmentInFlight = stubEnrichmentInFlight + selected
            scope.launch {
                try {
                    val enriched = routeRepository.enrichRouteWithOsrmStubs(selected)
                    cacheStubResult(selected, enriched)
                } catch (error: IOException) {
                    cacheStubResult(
                        selected,
                        selected.copy(
                            stubStatus = error.message
                                ?.takeIf { it.startsWith("HTTP ") }
                                ?.let { "0 stubs ($it)" }
                                ?: "0 stubs (OSRM busy)"
                        )
                    )
                } catch (_: JSONException) {
                    cacheStubResult(selected, selected.copy(stubStatus = "0 stubs (OSRM busy)"))
                } finally {
                    stubEnrichmentInFlight = stubEnrichmentInFlight - selected
                }
            }
        }
    }

    fun loadSharedRoute(
        destination: SharedDestination,
        travelMode: String = selectedTravelMode
    ) {
        val requestGeneration = ++sharedRouteRequestGeneration
        scope.launch {
            isResolvingSharedRoute = true
            routeLoaded = false
            retryAction = null
            routeMessage = "Getting current location…"
            var fetchingLocation = true
            try {
                val cancellationTokenSource = CancellationTokenSource()
                val location = withTimeoutOrNull(LOCATION_LOOKUP_TIMEOUT_MILLIS) {
                    getCurrentLocation(locationClient, cancellationTokenSource)
                }
                if (location == null) {
                    cancellationTokenSource.cancel()
                    if (requestGeneration == sharedRouteRequestGeneration) {
                        routeMessage = GPS_FIX_UNAVAILABLE_MESSAGE
                        retryAction = { loadSharedRoute(destination, travelMode) }
                    }
                    return@launch
                }
                if (requestGeneration != sharedRouteRequestGeneration) return@launch
                val start = GeoPoint(location.latitude, location.longitude)
                fetchingLocation = false
                routeMessage = "Fetching route…"
                val result = routeRepository.fetchDrivingRoute(
                    start = start,
                    destination = GeoPoint(destination.lat, destination.lon),
                    useFallbackOnError = false,
                    intermediates = destination.waypoints,
                    travelMode = travelMode
                )
                if (requestGeneration != sharedRouteRequestGeneration) return@launch
                availableRoutes = result.routes
                selectedRouteIndex = 0
                route = result.routes.firstOrNull() ?: result.route
                routeMatcher.reset()
                progress = 0f
                liveSample = NavProjection.positionAtProgress(route.points, 0f)
                    .let { SimulationSample(start, it.bearingDegrees) }
                sharedDestination = destination
                routeStartLocation = start
                sharedRouteAvailable = true
                routeLoaded = true
                scheduleSelectedRouteStubEnrichment(0)
                routeMessage =
                    "${route.sourceLabel} route loaded · ${formatRouteDistance(route.totalDistanceMeters)}"
                retryAction = null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (requestGeneration == sharedRouteRequestGeneration) {
                    routeMessage = if (fetchingLocation) {
                        GPS_FIX_UNAVAILABLE_MESSAGE
                    } else {
                        error.message?.takeIf(String::isNotBlank)
                            ?: "Failed fetching route."
                    }
                    retryAction = { loadSharedRoute(destination, travelMode) }
                }
            } finally {
                if (requestGeneration == sharedRouteRequestGeneration) {
                    isResolvingSharedRoute = false
                    if (switchingTravelMode == travelMode) {
                        switchingTravelMode = null
                    }
                }
            }
        }
    }

    fun showGpsUnavailable(pending: PendingGpsShare) {
        pendingGpsShare = pending
        gpsPromptDestination = pending.destination
        permissionMessage = GPS_OFF_MESSAGE
        routeMessage = GPS_OFF_MESSAGE
        isResolvingSharedRoute = false
    }

    fun checkLocationSettingsForSharedRoute(
        request: ShareRequest,
        destination: SharedDestination
    ) {
        pendingSharedText = request.text
        isResolvingSharedRoute = true
        routeMessage = "Checking device location…"
        permissionMessage = null
        val pending = PendingGpsShare(request.id, request.text, destination)
        val settingsRequest = LocationSettingsRequest.Builder()
            .addLocationRequest(
                LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 2_000L).build()
            )
            .build()
        try {
            LocationServices.getSettingsClient(context)
                .checkLocationSettings(settingsRequest)
                .addOnSuccessListener {
                    if ((context as? MainActivity)?.shareRequest?.id != request.id) {
                        return@addOnSuccessListener
                    }
                    pendingGpsShare = null
                    gpsPromptDestination = null
                    permissionMessage = null
                    loadSharedRoute(destination)
                }
                .addOnFailureListener { error ->
                    if ((context as? MainActivity)?.shareRequest?.id != request.id) {
                        return@addOnFailureListener
                    }
                    val resolvableError = error as? ResolvableApiException
                    if (resolvableError == null) {
                        showGpsUnavailable(pending)
                        return@addOnFailureListener
                    }
                    pendingGpsShare = pending
                    gpsPromptDestination = destination
                    routeMessage = "Turn on device location to continue…"
                    try {
                        locationSettingsLauncher.launch(
                            IntentSenderRequest.Builder(resolvableError.resolution).build()
                        )
                    } catch (_: IntentSender.SendIntentException) {
                        showGpsUnavailable(pending)
                    }
                }
        } catch (_: SecurityException) {
            showGpsUnavailable(pending)
        }
    }

    fun resolveSharedRequest(request: ShareRequest) {
        pendingSharedText = request.text
        scope.launch {
            isResolvingSharedRoute = true
            pendingGpsShare = null
            gpsRouteContinuation = null
            gpsPromptDestination = null
            retryAction = null
            placeNameResolver.reset()
            currentPlaceName = RouteRepository.FALLBACK_PLACE_NAME
            sharedDestination = null
            routeStartLocation = null
            sharedRouteAvailable = false
            routeLoaded = false
            routeMessage = "Resolving destination…"
            try {
                val destination = shareParser.resolve(pendingSharedText ?: request.text)
                sharedDestination = destination
                withPermissions(locationPermissions()) {
                    checkLocationSettingsForSharedRoute(request, destination)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: DestinationResolutionException) {
                routeMessage = error.message ?: "Failed resolving Maps destination."
                retryAction = { resolveSharedRequest(request) }
            } catch (error: Exception) {
                routeMessage = "Failed resolving Maps destination: ${error.describeFailure()}"
                retryAction = { resolveSharedRequest(request) }
            } finally {
                isResolvingSharedRoute = false
            }
        }
    }

    fun fetchTestRoute() {
        scope.launch {
            isFetchingRoute = true
            placeNameResolver.reset()
            currentPlaceName = RouteRepository.FALLBACK_PLACE_NAME
            sharedDestination = null
            routeStartLocation = null
            sharedRouteAvailable = false
            routeLoaded = false
            retryAction = null
            routeMessage = "Fetching OSRM driving route…"
            try {
                val result = routeRepository.fetchDrivingRoute(
                    RouteRepository.SAMPLE_START,
                    RouteRepository.SAMPLE_DESTINATION
                )
                availableRoutes = result.routes
                selectedRouteIndex = 0
                route = result.routes.firstOrNull() ?: result.route
                progress = 0f
                routeLoaded = true
                if (result.usedFallback) {
                    routeMessage = "${result.failureMessage ?: "OSRM route failed"}; using offline sample."
                    retryAction = { fetchTestRoute() }
                } else {
                    routeMessage = "OSRM driving route loaded."
                }
            } catch (error: JSONException) {
                routeMessage = "OSRM route failed: invalid response (${error.describeFailure()})"
                retryAction = { fetchTestRoute() }
            } catch (error: IOException) {
                routeMessage = error.message?.takeIf {
                    it.startsWith("OSRM route failed:")
                } ?: "OSRM route failed: ${error.describeFailure()}"
                retryAction = { fetchTestRoute() }
            } finally {
                isFetchingRoute = false
            }
        }
    }

    LaunchedEffect(gpsRouteContinuation?.requestId) {
        val pending = gpsRouteContinuation ?: return@LaunchedEffect
        gpsRouteContinuation = null
        delay(500L)
        if ((context as? MainActivity)?.shareRequest?.id == pending.requestId) {
            loadSharedRoute(pending.destination)
        }
    }

    LaunchedEffect(shareRequest?.id) {
        val request = shareRequest ?: return@LaunchedEffect
        pendingSharedText = request.text
        resolveSharedRequest(request)
    }

    DisposableEffect(context, tripActive, routeMatcher) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!tripActive || intent?.action != NavForegroundService.ACTION_UPDATE) return

                val latitude = intent.getDoubleExtra(
                    NavForegroundService.EXTRA_LATITUDE,
                    Double.NaN
                )
                val longitude = intent.getDoubleExtra(
                    NavForegroundService.EXTRA_LONGITUDE,
                    Double.NaN
                )
                if (latitude.isFinite() && longitude.isFinite()) {
                    val bearing = intent.getFloatExtra(
                        NavForegroundService.EXTRA_BEARING,
                        0f
                    )
                    liveSample = SimulationSample(GeoPoint(latitude, longitude), bearing)
                    locationMessage = intent.getStringExtra(
                        NavForegroundService.EXTRA_LOCATION_MESSAGE
                    ) ?: locationMessage
                    intent.getStringExtra(NavForegroundService.EXTRA_PLACE_NAME)
                        ?.takeIf(String::isNotBlank)
                        ?.let { currentPlaceName = it }
                }

                intent.getStringExtra(NavForegroundService.EXTRA_PAYLOAD)
                    ?.let { servicePayload = it }
                intent.getStringExtra(NavForegroundService.EXTRA_STATUS)
                    ?.let { routeMessage = it }
                if (intent.hasExtra(NavForegroundService.EXTRA_REROUTING)) {
                    isReroutingOrOffRoute = intent.getBooleanExtra(
                        NavForegroundService.EXTRA_REROUTING,
                        false
                    )
                }

                val updatedRoute = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getSerializableExtra(
                        NavForegroundService.EXTRA_ROUTE,
                        NavigationRoute::class.java
                    )
                } else {
                    @Suppress("DEPRECATION")
                    (intent.getSerializableExtra(NavForegroundService.EXTRA_ROUTE)
                        as? NavigationRoute)
                }
                if (updatedRoute != null) {
                    val routeChanged = route.points != updatedRoute.points ||
                        route.steps != updatedRoute.steps ||
                        route.totalDistanceMeters != updatedRoute.totalDistanceMeters ||
                        route.durationSeconds != updatedRoute.durationSeconds
                    route = updatedRoute
                    if (routeChanged) {
                        availableRoutes = listOf(updatedRoute)
                        selectedRouteIndex = 0
                        routeMatcher.reset()
                        progress = 0f
                        servicePayload = null
                    } else {
                        val routesWithUpdate = availableRoutes.toMutableList()
                        val selectedIndex = selectedRouteIndex.coerceIn(
                            0,
                            routesWithUpdate.lastIndex.coerceAtLeast(0)
                        )
                        if (routesWithUpdate.isNotEmpty()) {
                            routesWithUpdate[selectedIndex] = updatedRoute
                            availableRoutes = routesWithUpdate
                        }
                    }
                    sharedRouteAvailable = true
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(NavForegroundService.ACTION_UPDATE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose { context.unregisterReceiver(receiver) }
    }

    val locationCallback = remember(route, routeMatcher) {
        object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val location = result.lastLocation ?: return
                val previous = liveSample
                val locationPoint = GeoPoint(location.latitude, location.longitude)
                val locationAgeNanos =
                    SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos
                liveLocationEligibleForGeocoding =
                    location.hasAccuracy() &&
                        location.accuracy <= MAX_GEOCODE_ACCURACY_METERS &&
                        location.elapsedRealtimeNanos > 0L &&
                        locationAgeNanos in 0L..MAX_GEOCODE_LOCATION_AGE_NANOS
                liveLocationAccuracyMeters = if (location.hasAccuracy()) {
                    location.accuracy
                } else {
                    Float.POSITIVE_INFINITY
                }
                val routeMatch = routeMatcher.match(locationPoint, route)
                val bearing = if (
                    location.hasBearing() && location.hasSpeed() && location.speed >= 2.0f
                ) {
                    location.bearing
                } else {
                    routeMatch?.segmentBearingDegrees ?: previous?.bearingDegrees ?: 0f
                }
                liveSample = SimulationSample(
                    locationPoint,
                    bearing
                )
                locationMessage = "GPS: %.5f, %.5f · %.0f°".format(
                    location.latitude,
                    location.longitude,
                    bearing
                )
            }
        }
    }

    LaunchedEffect(tripActive, liveGpsMode, sharedDestination, selectedTravelMode) {
            val destination = sharedDestination ?: return@LaunchedEffect
            if (tripActive || !liveGpsMode) return@LaunchedEffect
            var offRouteSinceMillis = 0L
            var lastRerouteAtMillis = 0L

            snapshotFlow {
                liveSample?.let { sample -> sample to liveLocationAccuracyMeters }
            }
                .filterNotNull()
                .collect { (sample, accuracyMeters) ->
                    if (!accuracyMeters.isFinite() || accuracyMeters > 40f) {
                        return@collect
                    }
                    val match = currentRouteMatcher.match(sample.location, currentRoute)
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (match == null || match.perpendicularDistanceMeters <= OFF_ROUTE_DISTANCE_METERS) {
                        offRouteSinceMillis = 0L
                        isReroutingOrOffRoute = false
                        return@collect
                    }
                    isReroutingOrOffRoute = true
                    if (offRouteSinceMillis == 0L) offRouteSinceMillis = now
                    val offRouteLongEnough =
                        now - offRouteSinceMillis >= OFF_ROUTE_DURATION_MILLIS
                    val cooldownComplete =
                        lastRerouteAtMillis == 0L || now - lastRerouteAtMillis >= REROUTE_COOLDOWN_MILLIS
                    if (!offRouteLongEnough || !cooldownComplete || isRerouting) return@collect

                    lastRerouteAtMillis = now
                    isRerouting = true
                    isResolvingSharedRoute = true
                    routeMessage = "Rerouting..."
                    retryAction = null
                    try {
                        val result = routeRepository.fetchDrivingRoute(
                            start = sample.location,
                            destination = GeoPoint(destination.lat, destination.lon),
                            useFallbackOnError = false,
                            intermediates = destination.waypoints,
                            travelMode = selectedTravelMode
                        )
                        routeMatcher.reset()
                        availableRoutes = result.routes
                        selectedRouteIndex = 0
                        route = result.routes.firstOrNull() ?: result.route
                        routeMessage = "Reroute complete · ${formatRouteDistance(route.totalDistanceMeters)}"
                        offRouteSinceMillis = 0L
                        isReroutingOrOffRoute = false
                    } catch (error: IOException) {
                        routeMessage = error.message?.takeIf {
                            it.startsWith("OSRM route failed:")
                        } ?: "OSRM reroute failed: ${error.describeFailure()}"
                        retryAction = { loadSharedRoute(destination) }
                    } catch (error: JSONException) {
                        routeMessage = "OSRM reroute failed: invalid response (${error.describeFailure()})"
                        retryAction = { loadSharedRoute(destination) }
                    } finally {
                        isResolvingSharedRoute = false
                        isRerouting = false
                    }
                }
    }

    DisposableEffect(liveGpsMode, tripActive, locationClient, locationCallback) {
        if (liveGpsMode && !tripActive) {
            try {
                locationClient.requestLocationUpdates(
                    LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
                        .setMinUpdateIntervalMillis(500L)
                        .build(),
                    locationCallback,
                    Looper.getMainLooper()
                ).addOnFailureListener { error ->
                    locationMessage = "GPS update failed: ${error.message ?: "unknown error"}"
                }
                locationMessage = "Waiting for GPS fix…"
            } catch (error: SecurityException) {
                locationMessage = "Location permission is required: ${error.message}"
            }
        }
        onDispose {
            locationClient.removeLocationUpdates(locationCallback)
        }
    }

    val simulationSample = remember(route, progress) {
        NavProjection.positionAtProgress(route.points, progress)
    }
    val simulationRouteProgressMeters = if (liveGpsMode) {
        null
    } else {
        NavProjection.routeProgressMetersAtProgress(route, progress)
    }
    val activeSample = if (liveGpsMode) liveSample ?: simulationSample else simulationSample
    val totalTripDistanceMeters = NavProjection.routeDistanceMeters(route)
    val remainingTripDistanceMeters = if (liveGpsMode) {
        NavProjection.remainingRouteDistanceMeters(
            activeSample.location,
            route,
            routeMatcher
        )
    } else {
        NavProjection.remainingRouteDistanceMetersAtProgress(route, progress)
    }.coerceAtLeast(0.0)
    val tripProgressPct = if (totalTripDistanceMeters > 0.0) {
        if (liveGpsMode) {
            val geometryDistance = NavProjection.routeGeometryDistanceMeters(route)
            if (geometryDistance > 0.0) {
                ((geometryDistance - remainingTripDistanceMeters) /
                    geometryDistance * 100.0).toInt().coerceIn(0, 100)
            } else {
                0
            }
        } else {
            (progress * 100.0f).toInt().coerceIn(0, 100)
        }
    } else {
        0
    }
    val estimatedRemainingSeconds = (if (
        totalTripDistanceMeters > 0.0 && route.durationSeconds > 0.0
    ) {
        route.durationSeconds * remainingTripDistanceMeters / totalTripDistanceMeters
    } else {
        remainingTripDistanceMeters / 25.0
    }).toLong().coerceAtLeast(0L)
    val etaText = SimpleDateFormat("h:mm a", Locale.getDefault()).format(
        Date(System.currentTimeMillis() + estimatedRemainingSeconds * 1_000L)
    )
    val tripMeta = NavProjection.formatMeta(
        progressPct = tripProgressPct,
        remainingDistanceText =
            NavProjection.formatRemainingTripDistance(remainingTripDistanceMeters),
        etaText = etaText,
        rainLockEnabled = rainLockEnabled,
        progressRingEnabled = progressRingEnabled,
        rerouting = isReroutingOrOffRoute
    )
    LaunchedEffect(isAutoRunning, route) {
        if (!isAutoRunning) return@LaunchedEffect
        val totalDistanceMeters = NavProjection.routeDistanceMeters(route).toFloat()
        if (!totalDistanceMeters.isFinite() || totalDistanceMeters <= 0f) {
            isAutoRunning = false
            return@LaunchedEffect
        }

        var simulatedProgress = progress
        while (simulatedProgress < 1f) {
            kotlinx.coroutines.delay(50L)
            simulatedProgress = (
                simulatedProgress + (25.0f * 0.05f) / totalDistanceMeters
                ).coerceAtMost(1f)
            progress = simulatedProgress
        }
        isAutoRunning = false
    }
    LaunchedEffect(placeNameResolver) {
        while (true) {
            val location = if (liveGpsMode) {
                liveSample?.location ?: simulationSample.location
            } else {
                simulationSample.location
            }
            if (!tripActive && routeLoaded &&
                (!liveGpsMode || liveLocationEligibleForGeocoding)
            ) {
                val resolvedName = placeNameResolver.resolveIfNeeded(location)
                if (!resolvedName.isNullOrBlank()) currentPlaceName = resolvedName
            }
            kotlinx.coroutines.delay(1_000L)
        }
    }
    val arrived = if (liveGpsMode) {
        NavProjection.remainingRouteDistanceMeters(
            activeSample.location,
            route,
            routeMatcher
        ) <= ARRIVAL_RADIUS_METERS
    } else {
        progress >= SIMULATION_ARRIVAL_PROGRESS
    }
    val arrivalLabel = if (arrived) {
        sharedDestination?.name?.takeIf(String::isNotBlank) ?: "Destination"
    } else {
        null
    }
    val packetLabel = arrivalLabel ?: currentPlaceName.takeIf {
        it.isNotBlank() && it != lastSentPlaceName
    }.orEmpty()
    val smoothedBearing = remember {
        Animatable(simulationSample.bearingDegrees)
    }
    LaunchedEffect(activeSample.bearingDegrees, liveGpsMode) {
        val target = NavProjection.normalizeBearing(activeSample.bearingDegrees)
        val alpha = if (liveGpsMode) 0.18f else 0.28f
        while (true) {
            val current = smoothedBearing.value
            val delta = NavProjection.shortestAngleDelta(current, target)
            if (abs(delta) < 0.25f) {
                smoothedBearing.snapTo(target)
                break
            }
            smoothedBearing.snapTo(
                NavProjection.normalizeBearing(current + delta * alpha)
            )
            withFrameNanos { }
        }
    }
    val renderedBearing = smoothedBearing.value
    val routeSmoother = remember(route) {
        NavProjection.RoutePayloadSmoother()
    }
    val computedPayload = remember(
        activeSample.location,
        renderedBearing,
        route,
        routeSmoother,
        routeMatcher,
        currentPlaceName,
        lastSentPlaceName,
        tripMeta,
        arrivalLabel,
        simulationRouteProgressMeters
    ) {
        NavProjection.appendMeta(
            routeSmoother.buildPayload(
                activeSample.location,
                renderedBearing,
                route,
                routeMatcher,
                label = packetLabel,
                arrivalLabel = arrivalLabel,
                routeProgressMeters = simulationRouteProgressMeters
            ),
            tripMeta
        )
    }
    val payload = if (tripActive) servicePayload ?: computedPayload else computedPayload
    val zoomMeters = routeSmoother.currentLookaheadMeters
        ?: NavProjection.desiredLookaheadRadiusMeters(
            activeSample.location,
            route,
            routeMatcher,
            simulationRouteProgressMeters
        )
    val nextTurnMeters =
        NavProjection.distanceToNextTurnMeters(
            activeSample.location,
            route,
            routeMatcher,
            simulationRouteProgressMeters
        )
    val latestPayload = rememberUpdatedState(payload)
    val showingRouteSelection =
        sharedRouteAvailable && sharedDestination != null && !tripActive
    val latestRouteLoaded =
        rememberUpdatedState(routeLoaded && !tripActive && !showingRouteSelection)

    LaunchedEffect(connectionState) {
        if (connectionState == BleConnectionState.Connected) {
            lastSentPlaceName = ""
            snapshotFlow {
                latestPayload.value.takeIf { latestRouteLoaded.value }
            }
                .filterNotNull()
                .distinctUntilChanged()
                .collect { packet ->
                    try {
                        if (bleClient.sendPayload(packet)) {
                            val label = packet.split('|', limit = 6)
                                .getOrElse(3) { "" }
                            if (packet.startsWith("F|")) {
                                lastSentPlaceName = ""
                            } else if (label.isNotEmpty()) {
                                lastSentPlaceName = label
                            }
                        }
                    } catch (error: IllegalArgumentException) {
                        routeMessage = error.message ?: "Could not send the route payload."
                    }
            }
        }
    }

    LaunchedEffect(connectionState, tripActive, routeLoaded, showingRouteSelection) {
        if (connectionState != BleConnectionState.Connected ||
            tripActive || !routeLoaded || showingRouteSelection
        ) {
            return@LaunchedEffect
        }
        while (true) {
            kotlinx.coroutines.delay(2_500L)
            if (bleClient.connectionState.value == BleConnectionState.Connected) {
                try {
                    bleClient.sendPayload(latestPayload.value)
                } catch (error: IllegalArgumentException) {
                    routeMessage = error.message ?: "Could not send the route payload."
                }
            }
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFF090B10)
    ) {
        if (showingRouteSelection && sharedDestination != null) {
            val destination = sharedDestination!!
            RouteSelectionMap(
                routes = availableRoutes,
                selectedRouteIndex = selectedRouteIndex,
                start = routeStartLocation ?: route.points.first(),
                destination = GeoPoint(destination.lat, destination.lon),
                destinationName = destination.name,
                selectedTravelMode = selectedTravelMode,
                switchingTravelMode = switchingTravelMode,
                onRouteSelected = { index ->
                    availableRoutes.getOrNull(index)?.let { selected ->
                        selectedRouteIndex = index
                        route = selected
                        routeMatcher.reset()
                        progress = 0f
                        scheduleSelectedRouteStubEnrichment(index)
                    }
                },
                onTravelModeSelected = { travelMode ->
                    selectedTravelMode = travelMode
                    switchingTravelMode = travelMode
                    loadSharedRoute(destination, travelMode)
                },
                onStartTrip = { startTrip() },
                onSimulate = { startSimulation() },
                onCancel = { cancelRouteSelection() },
                modifier = Modifier.fillMaxSize()
            )
        } else Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "ESP32 NAV",
                color = Color.White,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Heading-up BLE route preview",
                color = Color(0xFF9AA4B2),
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(14.dp))

            if (routeLoaded) {
                VirtualWatchCanvas(payload = payload)
            } else {
                ReadyToRideCard()
            }

            if (routeMessage.isNotBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .background(Color(0xFF141922))
                        .padding(start = 10.dp, top = 5.dp, end = 5.dp, bottom = 5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = routeMessage,
                        modifier = Modifier.weight(1f),
                        color = if (retryAction != null) Color(0xFFFFB4AB) else Color(0xFFB5C0CD),
                        fontSize = 12.sp
                    )
                    retryAction?.let { retry ->
                        TextButton(
                            onClick = retry,
                            enabled = !isResolvingSharedRoute && !isFetchingRoute
                        ) {
                            Text("Retry")
                        }
                    }
                }
            }

            if (isResolvingSharedRoute) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = Color(0xFF00D9FF),
                        strokeWidth = 2.dp
                    )
                    Text(
                        text = "Resolving destination…",
                        modifier = Modifier.padding(start = 9.dp),
                        color = Color.White,
                        fontSize = 13.sp
                    )
                }
            }
            sharedDestination?.let { destination ->
                if (tripActive) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = destination.name,
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp
                        )
                        Text(
                            text = "${formatRouteDistance(route.totalDistanceMeters)} · " +
                                formatRouteDuration(route.durationSeconds),
                            modifier = Modifier.padding(top = 2.dp),
                            color = Color(0xFF9AA4B2),
                            fontSize = 12.sp
                        )
                        Button(
                            onClick = {
                                scope.launch {
                                    if (!bleClient.sendPayload("IDLE")) {
                                        routeMessage = bleClient.lastError.value
                                            ?: "Could not return the display to idle."
                                    }
                                }
                                isAutoRunning = false
                                tripActive = false
                                tripServiceStarted = false
                                liveGpsMode = false
                                liveSample = null
                                liveLocationEligibleForGeocoding = false
                                locationMessage = "Simulator ready"
                                servicePayload = null
                                lastSentPlaceName = ""
                                routeLoaded = false
                                sharedRouteAvailable = false
                                sharedDestination = null
                                routeStartLocation = null
                                route = RouteRepository.FALLBACK_ROUTE
                                availableRoutes = listOf(RouteRepository.FALLBACK_ROUTE)
                                selectedRouteIndex = 0
                                progress = 0f
                                routeMessage = ""
                                retryAction = null
                                context.stopService(
                                    Intent(context, NavForegroundService::class.java)
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFB3261E)
                            )
                        ) {
                            Text("End Trip")
                        }
                    }
                }
            }

            if (routeLoaded && !showingRouteSelection) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "RAW BLE PAYLOAD",
                    modifier = Modifier.fillMaxWidth(),
                    color = Color(0xFF8F9BAA),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = payload,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 5.dp)
                        .background(Color(0xFF141922))
                        .padding(10.dp),
                    color = Color(0xFFBDEFF4),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${payload.toByteArray(Charsets.UTF_8).size} bytes",
                        color = Color(0xFF9AA4B2),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                    Text(
                        text = "Zoom: ${zoomMeters.roundToInt()}m | Next turn: " +
                            (nextTurnMeters?.roundToInt()?.let { "${it}m" } ?: "--"),
                        color = Color(0xFF9AA4B2),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                    Text(
                        text = "Build #19",
                        color = Color(0xFF657181),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            if (!showingRouteSelection) {
                Button(
                    onClick = { fetchTestRoute() },
                    enabled = !isFetchingRoute && !tripActive,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (isFetchingRoute) "Fetching Route…" else "Fetch Test Route")
                }
            }
            if (routeLoaded && !showingRouteSelection) {
                Text(
                    text = "From %.4f, %.4f → %.4f, %.4f".format(
                        RouteRepository.SAMPLE_START.latitude,
                        RouteRepository.SAMPLE_START.longitude,
                        RouteRepository.SAMPLE_DESTINATION.latitude,
                        RouteRepository.SAMPLE_DESTINATION.longitude
                    ),
                    modifier = Modifier.padding(top = 5.dp),
                    color = Color(0xFF9AA4B2),
                    fontSize = 10.sp
                )

                Spacer(Modifier.height(12.dp))
                Text(
                    text = "Simulation Progress · ${(progress * 100).toInt()}%",
                    modifier = Modifier.fillMaxWidth(),
                    color = Color.White,
                    fontSize = 13.sp
                )
                Slider(
                    value = progress,
                    onValueChange = {
                        isAutoRunning = false
                        progress = it
                    },
                    valueRange = 0f..1f,
                    enabled = !liveGpsMode,
                    modifier = Modifier.fillMaxWidth()
                )
                if (!liveGpsMode && !tripActive) {
                    Button(
                        onClick = {
                            if (isAutoRunning) {
                                isAutoRunning = false
                            } else {
                                if (progress >= 0.99f) {
                                    progress = 0f
                                    routeMatcher.reset()
                                }
                                isAutoRunning = true
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                    ) {
                        Text(if (isAutoRunning) "Pause" else "Auto Run (90 km/h)")
                    }
                }
                Text(
                    text = if (liveGpsMode) locationMessage else "Virtual GPS · $locationMessage",
                    modifier = Modifier.fillMaxWidth(),
                    color = Color(0xFF9AA4B2),
                    fontSize = 11.sp
                )
                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            isAutoRunning = false
                            if (liveGpsMode) {
                                liveGpsMode = false
                                isReroutingOrOffRoute = false
                                liveSample = null
                                liveLocationEligibleForGeocoding = false
                                locationMessage = "Simulator ready"
                            } else {
                                withPermissions(locationPermissions()) {
                                    liveLocationEligibleForGeocoding = false
                                    liveGpsMode = true
                                }
                            }
                        },
                        enabled = !tripActive,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (liveGpsMode) "Use Simulator" else "Live GPS Mode")
                    }
                }
            }

            if (!showingRouteSelection) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = Color(0xFF141922),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Rain Lock",
                                modifier = Modifier.weight(1f),
                                color = Color.White,
                                fontSize = 14.sp
                            )
                            Switch(
                                checked = rainLockEnabled,
                                onCheckedChange = { rainLockEnabled = it }
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Outer-Bezel Trip Progress",
                                modifier = Modifier.weight(1f),
                                color = Color.White,
                                fontSize = 14.sp
                            )
                            Switch(
                                checked = progressRingEnabled,
                                onCheckedChange = { progressRingEnabled = it }
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            Button(
                onClick = {
                    withPermissions(bluetoothPermissions()) {
                        if (connectionState == BleConnectionState.Connected ||
                            connectionState == BleConnectionState.Connecting ||
                            connectionState == BleConnectionState.Scanning
                        ) {
                            bleClient.disconnect()
                        } else {
                            withBluetoothEnabled { bleClient.connect() }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    when (connectionState) {
                        BleConnectionState.Disconnected -> "Connect"
                        BleConnectionState.Scanning -> "Cancel Scan"
                        BleConnectionState.Connecting -> "Disconnect"
                        BleConnectionState.Connected -> "Disconnect"
                    }
                )
            }
            Text(
                text = when (connectionState) {
                    BleConnectionState.Disconnected -> "Bluetooth · Disconnected"
                    BleConnectionState.Scanning -> "Bluetooth · Scanning for ESP32-Nav…"
                    BleConnectionState.Connecting -> "Bluetooth · Connecting…"
                    BleConnectionState.Connected -> "Bluetooth · Connected to ESP32-Nav"
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                color = if (connectionState == BleConnectionState.Connected) {
                    Color(0xFF00D9FF)
                } else {
                    Color(0xFF9AA4B2)
                },
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(8.dp))

            listOfNotNull(permissionMessage, bleError.takeIf { routeLoaded })
                .forEach { message ->
                    Text(
                        text = message,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 5.dp),
                        color = Color(0xFFFFB4AB),
                        fontSize = 11.sp
                    )
                }
            if (gpsPromptDestination != null && pendingGpsShare != null) {
                Button(
                    onClick = {
                        pendingGpsShare?.let { pending ->
                            checkLocationSettingsForSharedRoute(
                                ShareRequest(pending.requestId, pending.requestText),
                                pending.destination
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                ) {
                    Text("Retry Location Check")
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    lastCrashTrace?.let { trace ->
        AlertDialog(
            onDismissRequest = {
                crashPreferences.edit().remove(LAST_CRASH_TRACE_KEY).apply()
                lastCrashTrace = null
            },
            title = { Text(CRASH_LOG_TITLE) },
            text = {
                Text(
                    text = trace,
                    modifier = Modifier
                        .height(320.dp)
                        .verticalScroll(rememberScrollState()),
                    color = Color(0xFFD0D7DE),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    clipboardManager.setPrimaryClip(
                        ClipData.newPlainText(CRASH_LOG_TITLE, trace)
                    )
                }) {
                    Text("Copy")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    crashPreferences.edit().remove(LAST_CRASH_TRACE_KEY).apply()
                    lastCrashTrace = null
                }) {
                    Text("Dismiss")
                }
            },
            containerColor = Color(0xFF121820),
            titleContentColor = Color.White,
            textContentColor = Color(0xFFD0D7DE)
        )
    }
}

@Composable
private fun ReadyToRideCard() {
    Surface(
        modifier = Modifier.size(240.dp),
        shape = CircleShape,
        color = Color(0xFF0D1720),
        border = BorderStroke(1.dp, Color(0xFF16485B))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Canvas(Modifier.size(72.dp)) {
                drawCircle(Color(0xFF102A35), radius = 35f)
                drawLine(
                    color = Color(0xFF00D9FF),
                    start = Offset(17f, 50f),
                    end = Offset(34f, 36f),
                    strokeWidth = 5f,
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = Color(0xFF00D9FF),
                    start = Offset(34f, 36f),
                    end = Offset(51f, 43f),
                    strokeWidth = 5f,
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = Color(0xFF00D9FF),
                    start = Offset(51f, 43f),
                    end = Offset(57f, 22f),
                    strokeWidth = 5f,
                    cap = StrokeCap.Round
                )
                drawCircle(Color(0xFF00E676), radius = 5f, center = Offset(17f, 50f))
                drawCircle(Color.White, radius = 5f, center = Offset(57f, 22f))
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Ready to Ride",
                color = Color.White,
                fontSize = 21.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Text(
                text = "Share a destination or fetch a test route to get started.",
                modifier = Modifier.padding(top = 6.dp),
                color = Color(0xFF9AA4B2),
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                lineHeight = 17.sp
            )
        }
    }
}

private fun locationPermissions(): List<String> =
    listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

private fun tripPermissions(): List<String> =
    (locationPermissions() + bluetoothPermissions()).distinct()

private fun bluetoothPermissions(): List<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT
        )
    } else {
        locationPermissions()
    }

private fun permissionGranted(context: Context, permission: String): Boolean {
    return ContextCompat.checkSelfPermission(context, permission) ==
        PackageManager.PERMISSION_GRANTED
}

private fun arePermissionsGranted(context: Context, permissions: List<String>): Boolean =
    permissions.all { permissionGranted(context, it) }

private suspend fun getCurrentLocation(
    locationClient: com.google.android.gms.location.FusedLocationProviderClient,
    cancellationTokenSource: CancellationTokenSource
): Location? {
    val lastLocation = suspendCancellableCoroutine<Location?> { continuation ->
        try {
            locationClient.lastLocation
                .addOnSuccessListener { location ->
                    if (continuation.isActive) continuation.resume(location)
                }
                .addOnFailureListener { error ->
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
        } catch (error: Exception) {
            if (continuation.isActive) continuation.resumeWithException(error)
        }
    }
    if (lastLocation != null) return lastLocation

    return suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancellationTokenSource.cancel() }
        try {
            locationClient.getCurrentLocation(
                Priority.PRIORITY_BALANCED_POWER_ACCURACY,
                cancellationTokenSource.token
            ).addOnSuccessListener { location ->
                if (continuation.isActive) continuation.resume(location)
            }.addOnFailureListener { error ->
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        } catch (error: Exception) {
            if (continuation.isActive) continuation.resumeWithException(error)
        }
    }
}

private const val LOCATION_LOOKUP_TIMEOUT_MILLIS = 10_000L
private const val GPS_FIX_UNAVAILABLE_MESSAGE =
    "Could not get GPS fix — move near a window or tap Retry"
private const val CRASH_LOG_TITLE = "Last Crash Report"

private fun formatRouteDistance(distanceMeters: Double): String =
    if (distanceMeters < 1_000.0) {
        "${distanceMeters.toInt()} m"
    } else {
        "%.1f km".format(distanceMeters / 1_000.0)
    }

private const val STUB_ENRICHMENT_DEBOUNCE_MILLIS = 400L
private const val GPS_OFF_MESSAGE = "GPS is off — turn on Location to route from here"
private const val OFF_ROUTE_DISTANCE_METERS = 45.0
private const val OFF_ROUTE_DURATION_MILLIS = 3_000L
private const val REROUTE_COOLDOWN_MILLIS = 10_000L
private const val ARRIVAL_RADIUS_METERS = 20.0
private const val SIMULATION_ARRIVAL_PROGRESS = 0.999f
private const val MAX_GEOCODE_ACCURACY_METERS = 60f
private const val MAX_GEOCODE_LOCATION_AGE_NANOS = 15_000_000_000L

private fun Throwable.describeFailure(): String {
    val type = javaClass.simpleName.ifBlank { "UnknownError" }
    val detail = message?.trim().orEmpty()
    return if (detail.isBlank()) type else "$type: $detail"
}
