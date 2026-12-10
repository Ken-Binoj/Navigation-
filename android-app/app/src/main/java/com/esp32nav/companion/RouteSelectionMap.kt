package com.esp32nav.companion

import android.view.MotionEvent
import android.graphics.Color as AndroidColor
import android.graphics.drawable.GradientDrawable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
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
import kotlin.math.ceil

@Composable
fun RouteSelectionMap(
    routes: List<NavigationRoute>,
    selectedRouteIndex: Int,
    start: GeoPoint,
    destination: GeoPoint,
    destinationName: String,
    onRouteSelected: (Int) -> Unit,
    onStartTrip: () -> Unit,
    onSimulate: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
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
    val routeFitKey = remember(routes, start, destination) {
        31 * (31 * routes.hashCode() + start.hashCode()) + destination.hashCode()
    }
    var lastFittedRouteKey by remember(mapView) { mutableStateOf<Int?>(null) }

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

    Column(modifier = modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clipToBounds()
        ) {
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
                                10f,
                                index,
                                onRouteSelected
                            )
                        }
                    }
                    routes.getOrNull(selectedRouteIndex)?.let { route ->
                        view.overlays += createRoutePolyline(
                            view,
                            route,
                            AndroidColor.rgb(0, 75, 100),
                            18f,
                            selectedRouteIndex,
                            onRouteSelected
                        )
                        view.overlays += createRoutePolyline(
                            view,
                            route,
                            AndroidColor.rgb(0, 212, 255),
                            14f,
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
                                    text = "via ${route.summary.ifBlank { "Route ${index + 1}" }}",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelLarge
                                )
                                Text(
                                    text = "${formatMapRouteDistance(route.totalDistanceMeters)} · " +
                                        formatRouteDuration(route.durationSeconds),
                                    color = Color(0xFF9AA4B2),
                                    style = MaterialTheme.typography.labelSmall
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
    setColor(color)
    setWidth(strokeWidth)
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
