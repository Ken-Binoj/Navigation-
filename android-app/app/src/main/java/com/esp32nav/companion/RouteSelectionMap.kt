package com.esp32nav.companion

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.graphics.Color as AndroidColor
import android.graphics.drawable.GradientDrawable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint as OsmGeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun RouteSelectionMap(
    routes: List<NavigationRoute>,
    selectedRouteIndex: Int,
    selectedTravelMode: String,
    switchingTravelMode: String?,
    start: GeoPoint,
    destination: GeoPoint,
    destinationName: String,
    onRouteSelected: (Int) -> Unit,
    onTravelModeSelected: (String) -> Unit,
    onStartTrip: () -> Unit,
    onSimulate: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val apiKey = BuildConfig.GOOGLE_MAPS_API_KEY
    var useOsmFallback by remember(apiKey) {
        mutableStateOf(apiKey.isBlank())
    }
    val isDisposed = remember { AtomicBoolean(false) }
    val mainHandler = remember(context) { Handler(Looper.getMainLooper()) }
    val mapViewHolder = remember { arrayOfNulls<MapView>(1) }
    val mapAttachListenerHolder = remember {
        arrayOfNulls<View.OnAttachStateChangeListener>(1)
    }
    val mapFitKeyHolder = remember { intArrayOf(Int.MIN_VALUE) }
    fun postUiUpdate(update: () -> Unit) {
        if (isDisposed.get()) return
        mainHandler.post {
            if (!isDisposed.get()) update()
        }
    }
    val routeGeometry = routes.map(NavigationRoute::points)
    val routeFitKey = remember(routeGeometry, start, destination) {
        31 * (31 * routeGeometry.hashCode() + start.hashCode()) + destination.hashCode()
    }
    val latestOsmMapUpdate by rememberUpdatedState<(MapView) -> Unit> { mapView ->
        if (!mapView.isAttachedToWindow) return@rememberUpdatedState
        try {
            mapView.overlays.clear()
            routes.forEachIndexed { index, route ->
                if (index != selectedRouteIndex) {
                    mapView.overlays += createRoutePolyline(
                        mapView,
                        route,
                        AndroidColor.rgb(142, 150, 160),
                        5f,
                        index,
                        onRouteSelected
                    )
                }
            }
            routes.getOrNull(selectedRouteIndex)?.let { route ->
                mapView.overlays += createRoutePolyline(
                    mapView,
                    route,
                    AndroidColor.rgb(0, 212, 255),
                    7f,
                    selectedRouteIndex,
                    onRouteSelected
                )
            }
            mapView.overlays += createMarker(
                mapView,
                start,
                "Start",
                AndroidColor.rgb(0, 210, 105)
            )
            mapView.overlays += createMarker(
                mapView,
                destination,
                "Destination",
                AndroidColor.rgb(235, 65, 65)
            )
            if (mapFitKeyHolder[0] != routeFitKey) {
                val allPoints = routes.flatMap(NavigationRoute::points) + listOf(start, destination)
                if (allPoints.isNotEmpty()) {
                    val north = allPoints.maxOf(GeoPoint::latitude)
                    val south = allPoints.minOf(GeoPoint::latitude)
                    val east = allPoints.maxOf(GeoPoint::longitude)
                    val west = allPoints.minOf(GeoPoint::longitude)
                    mapView.zoomToBoundingBox(
                        BoundingBox(north, east, south, west),
                        false,
                        (80 * context.resources.displayMetrics.density).toInt()
                    )
                    mapFitKeyHolder[0] = routeFitKey
                }
            }
            mapView.invalidate()
        } catch (_: NullPointerException) {
            if (mapView.isAttachedToWindow) {
                postUiUpdate { useOsmFallback = true }
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        fun updateMapLifecycle() {
            val mapView = mapViewHolder[0] ?: return
            if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                mapView.onResume()
            } else {
                mapView.onPause()
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME || event == Lifecycle.Event.ON_PAUSE) {
                updateMapLifecycle()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        updateMapLifecycle()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            isDisposed.set(true)
        }
    }

    Column(modifier = modifier.fillMaxSize().safeDrawingPadding()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clipToBounds()
        ) {
            if (!useOsmFallback && apiKey.isNotBlank()) {
                GoogleMapPane(
                    apiKey = apiKey,
                    routes = routes,
                    selectedRouteIndex = selectedRouteIndex,
                    start = start,
                    destination = destination,
                    onRouteSelected = onRouteSelected,
                    onMapUnavailable = {
                        postUiUpdate { useOsmFallback = true }
                    }
                )
            } else {
                AndroidView(
                    factory = { viewContext ->
                        Configuration.getInstance().userAgentValue = viewContext.packageName
                        MapView(viewContext).apply {
                            setTileSource(TileSourceFactory.MAPNIK)
                            setMultiTouchControls(true)
                            zoomController.setVisibility(
                                CustomZoomButtonsController.Visibility.NEVER
                            )
                            isTilesScaledToDpi = true
                            minZoomLevel = 4.0
                            maxZoomLevel = 20.0
                            isFlingEnabled = true
                            clipChildren = true
                            clipToPadding = true
                            setOnTouchListener { view, event ->
                                when (event.actionMasked) {
                                    MotionEvent.ACTION_DOWN,
                                    MotionEvent.ACTION_POINTER_DOWN,
                                    MotionEvent.ACTION_MOVE ->
                                        view.parent?.requestDisallowInterceptTouchEvent(true)
                                    MotionEvent.ACTION_UP,
                                    MotionEvent.ACTION_CANCEL ->
                                        view.parent?.requestDisallowInterceptTouchEvent(false)
                                }
                                false
                            }
                            controller.setZoom(5.0)
                            mapViewHolder[0] = this
                            if (lifecycleOwner.lifecycle.currentState
                                    .isAtLeast(Lifecycle.State.RESUMED)
                            ) {
                                onResume()
                            }
                            val attachListener = object : View.OnAttachStateChangeListener {
                                override fun onViewAttachedToWindow(view: View) {
                                    latestOsmMapUpdate(this@apply)
                                }

                                override fun onViewDetachedFromWindow(view: View) = Unit
                            }
                            mapAttachListenerHolder[0] = attachListener
                            addOnAttachStateChangeListener(attachListener)
                        }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .clipToBounds(),
                    update = { view ->
                        if (!view.isAttachedToWindow) return@AndroidView
                        latestOsmMapUpdate(view)
                    },
                    onRelease = { view ->
                        mapAttachListenerHolder[0]?.let(view::removeOnAttachStateChangeListener)
                        mapAttachListenerHolder[0] = null
                        if (mapViewHolder[0] === view) mapViewHolder[0] = null
                        view.onPause()
                        view.onDetach()
                    }
                )
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = Color(0xFF090B10)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Text(
                    text = destinationName,
                    modifier = Modifier.padding(bottom = 8.dp),
                    color = Color.White,
                    style = MaterialTheme.typography.titleSmall
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        color = Color(0xFF171D25),
                        shape = MaterialTheme.shapes.small,
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp,
                            Color(0xFF39424E)
                        )
                    ) {
                        Text(
                            text = routes.getOrNull(selectedRouteIndex)?.sourceLabel ?: "OSRM",
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                            color = Color(0xFFB5C0CD),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    listOf(
                        RouteRepository.TRAVEL_MODE_TWO_WHEELER to "Bike",
                        RouteRepository.TRAVEL_MODE_DRIVE to "Car"
                    ).forEach { (mode, label) ->
                        val selected = selectedTravelMode == mode
                        val canSwitch = switchingTravelMode == null
                        Surface(
                            modifier = Modifier.clickable(enabled = canSwitch) {
                                if (!selected) onTravelModeSelected(mode)
                            },
                            color = if (selected) Color(0xFF103746) else Color(0xFF171D25),
                            shape = CircleShape,
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                if (selected) Color(0xFF00D4FF) else Color(0xFF39424E)
                            )
                        ) {
                            Text(
                                text = label,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                color = if (selected) Color(0xFFBDEFF4) else Color(0xFFB5C0CD),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
                switchingTravelMode?.let { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            color = Color(0xFF00D4FF),
                            strokeWidth = 2.dp
                        )
                        Text(
                            text = "Switching to ${
                                if (mode == RouteRepository.TRAVEL_MODE_DRIVE) "Car" else "Bike"
                            }…",
                            modifier = Modifier.padding(start = 7.dp),
                            color = Color(0xFFB5C0CD),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
                routes.getOrNull(selectedRouteIndex)?.let { route ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        color = Color(0xFF102126),
                        shape = MaterialTheme.shapes.small,
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp,
                            Color(0xFF28606B)
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${route.routeDebugInfo} • ${route.stubStatus}",
                                modifier = Modifier.weight(1f),
                                color = Color(0xFFBDEFF4),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    routes.forEachIndexed { index, route ->
                        val selected = index == selectedRouteIndex
                        Surface(
                            modifier = Modifier.clickable { onRouteSelected(index) },
                            color = if (selected) Color(0xFF103746) else Color(0xFF171D25),
                            shape = MaterialTheme.shapes.medium,
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                if (selected) Color(0xFF00D4FF) else Color(0xFF39424E)
                            )
                        ) {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                Text(
                                    text = formatRouteDuration(route.durationSeconds),
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                                )
                                Text(
                                    text = "${formatMapRouteDistance(route.totalDistanceMeters)} · " +
                                        route.summary.ifBlank { "Route ${index + 1}" },
                                    color = Color(0xFF9AA4B2),
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onStartTrip,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF168A54)
                        )
                    ) {
                        Text("Start Trip")
                    }
                    Button(
                        onClick = onSimulate,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF087FA3)
                        )
                    ) {
                        Text("Simulate")
                    }
                    Button(
                        onClick = onCancel,
                        modifier = Modifier
                            .size(48.dp)
                            .semantics {
                                contentDescription = "Cancel route selection"
                            },
                        shape = CircleShape,
                        contentPadding = PaddingValues(0.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFB3261E)
                        )
                    ) {
                        Text("×", fontSize = 26.sp)
                    }
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun GoogleMapPane(
    apiKey: String,
    routes: List<NavigationRoute>,
    selectedRouteIndex: Int,
    start: GeoPoint,
    destination: GeoPoint,
    onRouteSelected: (Int) -> Unit,
    onMapUnavailable: () -> Unit
) {
    val context = LocalContext.current
    val latestOnRouteSelected by rememberUpdatedState(onRouteSelected)
    var mapReady by remember { mutableStateOf(false) }
    var fitBoundsApplied by remember { mutableStateOf(false) }
    val isDisposed = remember { AtomicBoolean(false) }
    val mainHandler = remember(context) { Handler(Looper.getMainLooper()) }
    val webViewHolder = remember { arrayOfNulls<WebView>(1) }

    fun postUiUpdate(update: () -> Unit) {
        if (isDisposed.get()) return
        mainHandler.post {
            if (!isDisposed.get()) update()
        }
    }

    LaunchedEffect(mapReady) {
        if (mapReady) return@LaunchedEffect
        delay(GOOGLE_MAP_READY_TIMEOUT_MILLIS)
        if (!mapReady) onMapUnavailable()
    }

    AndroidView(
        factory = { viewContext ->
            try {
                WebView(viewContext).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    setBackgroundColor(AndroidColor.rgb(18, 18, 18))
                    addJavascriptInterface(
                        object {
                            @JavascriptInterface
                            fun onRouteSelected(index: Int) {
                                postUiUpdate { latestOnRouteSelected(index) }
                            }

                            @JavascriptInterface
                            fun onMapReady() {
                                postUiUpdate { mapReady = true }
                            }

                            @JavascriptInterface
                            fun onAuthFailure() {
                                postUiUpdate(onMapUnavailable)
                            }

                            @JavascriptInterface
                            fun onMapError() {
                                postUiUpdate(onMapUnavailable)
                            }
                        },
                        "AndroidMapBridge"
                    )
                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            if (request?.url?.host?.endsWith("maps.googleapis.com") == true) {
                                postUiUpdate(onMapUnavailable)
                            }
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: WebResourceResponse?
                        ) {
                            if (request?.url?.host?.endsWith("maps.googleapis.com") == true) {
                                postUiUpdate(onMapUnavailable)
                            }
                        }
                    }
                    setOnTouchListener { view, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN,
                            MotionEvent.ACTION_POINTER_DOWN,
                            MotionEvent.ACTION_MOVE ->
                                view.parent?.requestDisallowInterceptTouchEvent(true)
                            MotionEvent.ACTION_UP,
                            MotionEvent.ACTION_CANCEL ->
                                view.parent?.requestDisallowInterceptTouchEvent(false)
                        }
                        false
                    }
                    loadDataWithBaseURL(
                        "https://localhost/",
                        googleMapsHtml(apiKey),
                        "text/html",
                        "UTF-8",
                        null
                    )
                }.also { webViewHolder[0] = it }
            } catch (_: Throwable) {
                postUiUpdate(onMapUnavailable)
                View(viewContext).apply {
                    setBackgroundColor(AndroidColor.rgb(18, 18, 18))
                }
            }
        },
        modifier = Modifier.fillMaxSize().clipToBounds(),
        update = { view ->
            val webView = view as? WebView ?: return@AndroidView
            if (!mapReady || isDisposed.get()) return@AndroidView
            try {
                val data = googleMapRouteData(
                    routes = routes,
                    selectedRouteIndex = selectedRouteIndex,
                    start = start,
                    destination = destination,
                    fitBounds = !fitBoundsApplied
                )
                webView.evaluateJavascript("window.updateRoutes($data)", null)
                fitBoundsApplied = true
            } catch (_: RuntimeException) {
                postUiUpdate(onMapUnavailable)
            }
        }
    )

    DisposableEffect(Unit) {
        onDispose {
            isDisposed.set(true)
            val cleanup = Runnable {
                webViewHolder[0]?.let { webView ->
                    try {
                        webView.stopLoading()
                    } catch (_: Throwable) {
                    }
                    try {
                        webView.removeJavascriptInterface("AndroidMapBridge")
                    } catch (_: Throwable) {
                    }
                    try {
                        webView.loadUrl("about:blank")
                    } catch (_: Throwable) {
                    }
                    try {
                        (webView.parent as? ViewGroup)?.removeView(webView)
                    } catch (_: Throwable) {
                    }
                    try {
                        webView.destroy()
                    } catch (_: Throwable) {
                    }
                    webViewHolder[0] = null
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                cleanup.run()
            } else {
                mainHandler.post(cleanup)
            }
        }
    }
}

private fun googleMapRouteData(
    routes: List<NavigationRoute>,
    selectedRouteIndex: Int,
    start: GeoPoint,
    destination: GeoPoint,
    fitBounds: Boolean
): String = JSONObject().apply {
    put("selectedIndex", selectedRouteIndex)
    put("fitBounds", fitBounds)
    put("start", JSONObject().put("lat", start.latitude).put("lng", start.longitude))
    put(
        "destination",
        JSONObject().put("lat", destination.latitude).put("lng", destination.longitude)
    )
    put(
        "routes",
        JSONArray().apply {
            routes.forEach { route ->
                put(
                    JSONObject().put(
                        "points",
                        JSONArray().apply {
                            route.points.forEach { point ->
                                put(
                                    JSONObject()
                                        .put("lat", point.latitude)
                                        .put("lng", point.longitude)
                                )
                            }
                        }
                    )
                )
            }
        }
    )
}.toString()

private fun googleMapsHtml(apiKey: String): String {
    val encodedKey = Uri.encode(apiKey)
    return """
        <!doctype html>
        <html>
        <head>
          <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
          <style>
            html, body, #map {
              width: 100%; height: 100%; margin: 0; padding: 0;
              background: #121212; overflow: hidden;
            }
          </style>
          <script>
            window.gm_authFailure = function() { AndroidMapBridge.onAuthFailure(); };
            let map;
            let mapReadyReported = false;
            let routeLines = [];
            let routeMarkers = [];
            function reportMapReady() {
              if (!mapReadyReported) {
                mapReadyReported = true;
                AndroidMapBridge.onMapReady();
              }
            }
            function initializeMap() {
              map = new google.maps.Map(document.getElementById('map'), {
                center: {lat: 0, lng: 0},
                zoom: 4,
                gestureHandling: 'greedy',
                disableDefaultUI: true,
                streetViewControl: false,
                fullscreenControl: false,
                mapTypeControl: false,
                clickableIcons: false
              });
              google.maps.event.addListenerOnce(map, 'idle', reportMapReady);
              google.maps.event.addListenerOnce(map, 'tilesloaded', reportMapReady);
            }
            window.updateRoutes = function(data) {
              if (!map) return;
              routeLines.forEach(function(line) { line.setMap(null); });
              routeMarkers.forEach(function(marker) { marker.setMap(null); });
              routeLines = [];
              routeMarkers = [];
              const bounds = new google.maps.LatLngBounds();
              bounds.extend(data.start);
              bounds.extend(data.destination);
              const drawOrder = data.routes.map(function(_, index) { return index; })
                .sort(function(a, b) {
                  if (a === b) return 0;
                  if (a === data.selectedIndex) return 1;
                  if (b === data.selectedIndex) return -1;
                  return a - b;
                });
              drawOrder.forEach(function(index) {
                const points = data.routes[index].points;
                points.forEach(function(point) { bounds.extend(point); });
                const selected = index === data.selectedIndex;
                const line = new google.maps.Polyline({
                  path: points,
                  geodesic: true,
                  strokeColor: selected ? '#00D4FF' : '#8E96A0',
                  strokeOpacity: selected ? 1.0 : 0.78,
                  strokeWeight: selected ? 7 : 5,
                  zIndex: selected ? 10 : index
                });
                line.setMap(map);
                line.addListener('click', function() {
                  AndroidMapBridge.onRouteSelected(index);
                });
                routeLines.push(line);
              });
              routeMarkers.push(new google.maps.Marker({
                position: data.start,
                map: map,
                title: 'Start',
                icon: {
                  path: google.maps.SymbolPath.CIRCLE,
                  scale: 8,
                  fillColor: '#16C172',
                  fillOpacity: 1,
                  strokeColor: '#FFFFFF',
                  strokeWeight: 2
                }
              }));
              routeMarkers.push(new google.maps.Marker({
                position: data.destination,
                map: map,
                title: 'Destination',
                icon: {
                  path: google.maps.SymbolPath.CIRCLE,
                  scale: 8,
                  fillColor: '#E53935',
                  fillOpacity: 1,
                  strokeColor: '#FFFFFF',
                  strokeWeight: 2
                }
              }));
              if (data.fitBounds) map.fitBounds(bounds, 40);
            };
          </script>
        </head>
        <body>
          <div id="map"></div>
          <script async defer
            src="https://maps.googleapis.com/maps/api/js?key=$encodedKey&language=en&callback=initializeMap"
            onerror="AndroidMapBridge.onMapError()"></script>
        </body>
        </html>
    """.trimIndent()
}

private const val GOOGLE_MAP_READY_TIMEOUT_MILLIS = 6_000L

private fun createRoutePolyline(
    mapView: MapView,
    route: NavigationRoute,
    color: Int,
    width: Float,
    routeIndex: Int,
    onRouteSelected: (Int) -> Unit
): Polyline = Polyline().apply {
    infoWindow = null
    setPoints(route.points.map { OsmGeoPoint(it.latitude, it.longitude) })
    val strokeWidth = width * mapView.context.resources.displayMetrics.density
    outlinePaint.color = color
    outlinePaint.strokeWidth = strokeWidth
    outlinePaint.strokeCap = android.graphics.Paint.Cap.ROUND
    outlinePaint.strokeJoin = android.graphics.Paint.Join.ROUND
    setOnClickListener { _, _, _ ->
        onRouteSelected(routeIndex)
        true
    }
}

private fun createMarker(
    mapView: MapView,
    point: GeoPoint,
    title: String,
    color: Int
): Marker = Marker(mapView).apply {
    position = OsmGeoPoint(point.latitude, point.longitude)
    this.title = title
    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
    icon = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        setStroke(
            (2 * mapView.context.resources.displayMetrics.density).toInt(),
            AndroidColor.WHITE
        )
        val size = (20 * mapView.context.resources.displayMetrics.density).toInt()
        setSize(size, size)
    }
}

internal fun formatRouteDuration(durationSeconds: Double): String {
    val minutes = ceil(durationSeconds.coerceAtLeast(0.0) / 60.0).toInt()
    val hours = minutes / 60
    val remainingMinutes = minutes % 60
    return if (hours > 0) "${hours}h ${remainingMinutes}m" else "$minutes min"
}

private fun formatMapRouteDistance(distanceMeters: Double): String =
    if (distanceMeters < 1_000.0) {
        "${distanceMeters.toInt()} m"
    } else {
        "%.1f km".format(distanceMeters / 1_000.0)
    }
