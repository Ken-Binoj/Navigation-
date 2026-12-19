package com.esp32nav.companion

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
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
import androidx.compose.runtime.mutableIntStateOf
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
    val latestOnRouteSelected by rememberUpdatedState(onRouteSelected)
    var isOsmSelected by remember(apiKey) {
        mutableStateOf(apiKey.isBlank())
    }
    var googleMapReady by remember { mutableStateOf(false) }
    var googleMapGeneration by remember { mutableIntStateOf(0) }
    val mapView = remember(context) {
        Configuration.getInstance().userAgentValue = context.packageName
        MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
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
        }
    }
    val googleMapView = remember(context, apiKey) {
        if (apiKey.isBlank()) {
            null
        } else {
            WebView(context).apply {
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
                val mainHandler = Handler(Looper.getMainLooper())
                addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onRouteSelected(index: Int) {
                            mainHandler.post { latestOnRouteSelected(index) }
                        }

                        @JavascriptInterface
                        fun onMapReady() {
                            mainHandler.post {
                                googleMapReady = true
                                googleMapGeneration += 1
                            }
                        }

                        @JavascriptInterface
                        fun onMapError() {
                            mainHandler.post { isOsmSelected = true }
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
                        if (request?.isForMainFrame == true ||
                            request?.url?.host?.endsWith("maps.googleapis.com") == true
                        ) {
                            isOsmSelected = true
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        if (request?.url?.host?.endsWith("maps.googleapis.com") == true) {
                            isOsmSelected = true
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
            }
        }
    }
    val routeGeometry = routes.map(NavigationRoute::points)
    val routeFitKey = remember(routeGeometry, start, destination) {
        31 * (31 * routeGeometry.hashCode() + start.hashCode()) + destination.hashCode()
    }
    var lastFittedRouteKey by remember(mapView) { mutableStateOf<Int?>(null) }
    var lastGoogleFitToken by remember(googleMapView) {
        mutableStateOf<Pair<Int, Int>?>(null)
    }

    DisposableEffect(mapView, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        mapView.onResume()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onPause()
            mapView.onDetach()
        }
    }

    DisposableEffect(googleMapView, lifecycleOwner) {
        val webView = googleMapView
        if (webView == null) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> webView.onResume()
                    Lifecycle.Event.ON_PAUSE -> webView.onPause()
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            webView.onResume()
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    LaunchedEffect(googleMapView, googleMapReady, isOsmSelected) {
        if (googleMapView == null || googleMapReady || isOsmSelected) {
            return@LaunchedEffect
        }
        delay(GOOGLE_MAP_READY_TIMEOUT_MILLIS)
        if (!googleMapReady) isOsmSelected = true
    }

    LaunchedEffect(
        googleMapView,
        googleMapReady,
        googleMapGeneration,
        isOsmSelected,
        routeFitKey,
        selectedRouteIndex,
        routes,
        start,
        destination
    ) {
        val webView = googleMapView
        if (webView == null || !googleMapReady || isOsmSelected) {
            return@LaunchedEffect
        }
        val fitToken = googleMapGeneration to routeFitKey
        val shouldFitBounds = lastGoogleFitToken != fitToken
        val data = googleMapRouteData(
            routes = routes,
            selectedRouteIndex = selectedRouteIndex,
            start = start,
            destination = destination,
            fitBounds = shouldFitBounds
        )
        webView.evaluateJavascript("window.updateRoutes($data)", null)
        if (shouldFitBounds) lastGoogleFitToken = fitToken
    }

    Column(modifier = modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clipToBounds()
        ) {
            if (isOsmSelected || googleMapView == null) {
                AndroidView(
                    factory = { mapView },
                    modifier = Modifier
                        .fillMaxSize()
                        .clipToBounds(),
                    update = { view ->
                        view.overlays.clear()
                        routes.forEachIndexed { index, route ->
                            if (index != selectedRouteIndex) {
                                view.overlays += createRoutePolyline(
                                    view,
                                    route,
                                    AndroidColor.rgb(142, 150, 160),
                                    5f,
                                    index,
                                    onRouteSelected
                                )
                            }
                        }
                        routes.getOrNull(selectedRouteIndex)?.let { route ->
                            view.overlays += createRoutePolyline(
                                view,
                                route,
                                AndroidColor.rgb(0, 212, 255),
                                7f,
                                selectedRouteIndex,
                                onRouteSelected
                            )
                        }
                        view.overlays += createMarker(
                            view,
                            start,
                            "Start",
                            AndroidColor.rgb(0, 210, 105)
                        )
                        view.overlays += createMarker(
                            view,
                            destination,
                            "Destination",
                            AndroidColor.rgb(235, 65, 65)
                        )
                        view.invalidate()
                    }
                )
            } else {
                AndroidView(
                    factory = { googleMapView },
                    modifier = Modifier
                        .fillMaxSize()
                        .clipToBounds()
                )
            }
            Surface(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp),
                color = Color(0xE610141A),
                shape = CircleShape,
                border = androidx.compose.foundation.BorderStroke(
                    1.dp,
                    Color(0xFF58616D)
                )
            ) {
                Row(
                    modifier = Modifier.padding(3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MapModeChip(
                        label = "GMap",
                        selected = !isOsmSelected,
                        enabled = apiKey.isNotBlank(),
                        onClick = { isOsmSelected = false }
                    )
                    MapModeChip(
                        label = "OSM",
                        selected = isOsmSelected,
                        enabled = true,
                        onClick = { isOsmSelected = true }
                    )
                }
            }
        }

        LaunchedEffect(mapView, routeFitKey) {
            if (lastFittedRouteKey == routeFitKey) return@LaunchedEffect
            val allPoints = routes.flatMap(NavigationRoute::points) +
                listOf(start, destination)
            if (allPoints.isEmpty()) return@LaunchedEffect
            val north = allPoints.maxOf(GeoPoint::latitude)
            val south = allPoints.minOf(GeoPoint::latitude)
            val east = allPoints.maxOf(GeoPoint::longitude)
            val west = allPoints.minOf(GeoPoint::longitude)
            mapView.post {
                mapView.zoomToBoundingBox(
                    BoundingBox(north, east, south, west),
                    false,
                    (80 * context.resources.displayMetrics.density).toInt()
                )
            }
            lastFittedRouteKey = routeFitKey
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

@Composable
private fun MapModeChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick),
        color = if (selected) Color(0xFF00D4FF) else Color.Transparent,
        shape = CircleShape
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            color = if (selected) Color(0xFF071218) else Color.White,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1
        )
    }
}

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
            window.gm_authFailure = function() { AndroidMapBridge.onMapError(); };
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
            src="https://maps.googleapis.com/maps/api/js?key=$encodedKey&callback=initializeMap"
            onerror="AndroidMapBridge.onMapError()"></script>
        </body>
        </html>
    """.trimIndent()
}

private const val GOOGLE_MAP_READY_TIMEOUT_MILLIS = 5_000L

private fun createRoutePolyline(
    mapView: MapView,
    route: NavigationRoute,
    color: Int,
    width: Float,
    routeIndex: Int,
    onRouteSelected: (Int) -> Unit
): Polyline = Polyline(mapView, true).apply {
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
