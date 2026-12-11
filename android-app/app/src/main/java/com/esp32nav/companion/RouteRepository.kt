package com.esp32nav.companion

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import kotlin.math.abs

data class GeoPoint(
    val latitude: Double,
    val longitude: Double
) : java.io.Serializable

data class RouteStep(
    val type: String,
    val modifier: String,
    val location: GeoPoint,
    val distanceMeters: Double,
    val routePointIndex: Int,
    val exit: Int = 1
) : java.io.Serializable

data class RouteSideRoad(
    val latitude: Double,
    val longitude: Double,
    val relativeAngle: Float,
    val compassBearing: Float = relativeAngle,
    val id: Int = 0
) : java.io.Serializable

data class NavigationRoute(
    val points: List<GeoPoint>,
    val steps: List<RouteStep>,
    val totalDistanceMeters: Double = 0.0,
    val durationSeconds: Double = 0.0,
    val sideRoads: List<RouteSideRoad> = emptyList(),
    val summary: String = ""
) : java.io.Serializable

data class RouteFetchResult(
    val route: NavigationRoute,
    val usedFallback: Boolean,
    val failureMessage: String? = null,
    val routes: List<NavigationRoute> = listOf(route)
)

class RouteRepository(
    private val httpClient: OkHttpClient = NetworkClient.shared
) {
    suspend fun fetchDrivingRoute(
        start: GeoPoint,
        destination: GeoPoint,
        useFallbackOnError: Boolean = true
    ): RouteFetchResult =
        withContext(Dispatchers.IO) {
            val primaryError = try {
                val routes = fetchFromOsrm(start, destination, PRIMARY_OSRM_URL)
                return@withContext RouteFetchResult(
                    route = routes.first(),
                    usedFallback = false,
                    routes = routes
                )
            } catch (error: IOException) {
                error
            }

            val backupError = try {
                val routes = fetchFromOsrm(start, destination, BACKUP_OSRM_URL)
                return@withContext RouteFetchResult(
                    route = routes.first(),
                    usedFallback = false,
                    routes = routes
                )
            } catch (error: IOException) {
                error
            }
            val combinedError = IOException(
                "OSRM route failed: primary ${describeFailure(primaryError)}; " +
                    "backup ${describeFailure(backupError)}",
                backupError
            ).apply {
                addSuppressed(primaryError)
            }
            if (!useFallbackOnError) {
                throw combinedError
            }
            RouteFetchResult(
                route = FALLBACK_ROUTE,
                usedFallback = true,
                failureMessage = combinedError.message
            )
        }

    @Throws(IOException::class, JSONException::class)
    private fun fetchFromOsrm(
        start: GeoPoint,
        destination: GeoPoint,
        server: String
    ): List<NavigationRoute> {
        val coordinates = String.format(
            Locale.US,
            "%.6f,%.6f;%.6f,%.6f",
            start.longitude,
            start.latitude,
            destination.longitude,
            destination.latitude
        )
        val url =
            "$server/route/v1/driving/$coordinates" +
                "?overview=full&geometries=geojson&steps=true&alternatives=true"
        val request = Request.Builder().url(url).get().build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}")
            }
            val body = response.body?.string()
                ?: throw IOException("OSRM returned an empty response")
            return parseRoutes(JSONObject(body))
        }
    }

    private fun describeFailure(error: IOException): String {
        val message = error.message.orEmpty()
        return if (message.startsWith("HTTP ")) {
            message
        } else {
            error.javaClass.simpleName + if (message.isBlank()) "" else ": $message"
        }
    }

    private fun parseRoutes(response: JSONObject): List<NavigationRoute> {
        if (response.optString("code") != "Ok") {
            throw JSONException("OSRM did not return a route")
        }
        val routeArray = response.getJSONArray("routes")
        if (routeArray.length() == 0) throw JSONException("OSRM returned no routes")
        return buildList(minOf(routeArray.length(), MAX_ALTERNATIVE_ROUTES)) {
            for (index in 0 until minOf(routeArray.length(), MAX_ALTERNATIVE_ROUTES)) {
                add(parseRoute(routeArray.getJSONObject(index), index + 1))
            }
        }
    }

    private fun parseRoute(route: JSONObject, routeNumber: Int): NavigationRoute {
        val coordinateArray =
            route.getJSONObject("geometry").getJSONArray("coordinates")
        val points = buildList(coordinateArray.length()) {
            for (index in 0 until coordinateArray.length()) {
                val coordinate = coordinateArray.getJSONArray(index)
                add(
                    GeoPoint(
                        latitude = coordinate.getDouble(1),
                        longitude = coordinate.getDouble(0)
                    )
                )
            }
        }
        if (points.isEmpty()) {
            throw JSONException("OSRM returned an empty route geometry")
        }

        val steps = mutableListOf<RouteStep>()
        val sideRoads = mutableListOf<RouteSideRoad>()
        val legs = route.getJSONArray("legs")
        val firstLegSummary = legs.optJSONObject(0)?.optString("summary").orEmpty()
        for (legIndex in 0 until legs.length()) {
            val legSteps = legs.getJSONObject(legIndex).getJSONArray("steps")
            for (stepIndex in 0 until legSteps.length()) {
                val step = legSteps.getJSONObject(stepIndex)
                collectSideRoads(step, sideRoads)
                val maneuver = step.getJSONObject("maneuver")
                val location = maneuver.getJSONArray("location")
                val maneuverLocation = GeoPoint(
                    latitude = location.getDouble(1),
                    longitude = location.getDouble(0)
                )
                val type = maneuver.optString("type")
                val modifier = maneuver.optString("modifier")
                if (shouldIgnoreManeuver(type, modifier)) continue
                steps += RouteStep(
                    type = type,
                    modifier = modifier,
                    location = maneuverLocation,
                    distanceMeters = step.optDouble("distance", 0.0),
                    routePointIndex = closestPointIndex(points, maneuverLocation),
                    exit = if (type in ROUNDABOUT_TYPES) {
                        maneuver.optInt("exit", 1).coerceIn(1, 6)
                    } else {
                        1
                    }
                )
            }
        }
        return NavigationRoute(
            points = points,
            steps = steps,
            totalDistanceMeters = route.optDouble("distance", 0.0),
            durationSeconds = route.optDouble("duration", 0.0),
            sideRoads = sideRoads,
            summary = firstLegSummary.ifBlank { "Route $routeNumber" }
        )
    }

    private fun collectSideRoads(step: JSONObject, sideRoads: MutableList<RouteSideRoad>) {
        val intersections = step.optJSONArray("intersections") ?: return
        for (intersectionIndex in 0 until intersections.length()) {
            val intersection = intersections.optJSONObject(intersectionIndex) ?: continue
            val location = intersection.optJSONArray("location") ?: continue
            if (location.length() < 2) continue
            val longitude = location.optDouble(0, Double.NaN)
            val latitude = location.optDouble(1, Double.NaN)
            if (!latitude.isFinite() || !longitude.isFinite()) continue

            val bearings = intersection.optJSONArray("bearings") ?: continue
            val incomingIndex = intersection.optInt("in", -1)
            val outgoingIndex = intersection.optInt("out", -1)
            if (outgoingIndex !in 0 until bearings.length()) continue
            val outgoingBearing = bearings.optInt(outgoingIndex, -1)
            if (outgoingBearing !in 0..359) continue
            for (bearingIndex in 0 until bearings.length()) {
                if (bearingIndex == incomingIndex || bearingIndex == outgoingIndex) {
                    continue
                }
                val bearing = bearings.optInt(bearingIndex, -1)
                if (bearing !in 0..359) continue
                val relativeAngle = normalizeSignedAngle(bearing - outgoingBearing)
                if (abs(relativeAngle) < 8f) continue
                sideRoads += RouteSideRoad(
                    latitude = latitude,
                    longitude = longitude,
                    relativeAngle = relativeAngle,
                    compassBearing = bearing.toFloat(),
                    id = sideRoads.size
                )
            }
        }
    }

    private fun normalizeSignedAngle(angle: Int): Float =
        ((angle + 540) % 360 - 180).toFloat()

    private fun shouldIgnoreManeuver(
        type: String,
        modifier: String
    ): Boolean {
        val normalizedType = type.lowercase(Locale.ROOT)
        if (normalizedType == "depart" || normalizedType == "notification") return true
        return (normalizedType == "new name" || normalizedType == "continue") &&
            modifier.lowercase(Locale.ROOT) !in DIRECTIONAL_MODIFIERS
    }

    private fun closestPointIndex(points: List<GeoPoint>, target: GeoPoint): Int =
        points.indices.minByOrNull { index -> distanceMeters(points[index], target) } ?: 0

    private fun distanceMeters(first: GeoPoint, second: GeoPoint): Double {
        val latitudeRadians = Math.toRadians((first.latitude + second.latitude) / 2.0)
        val north = Math.toRadians(second.latitude - first.latitude) * EARTH_RADIUS_METERS
        val east = Math.toRadians(second.longitude - first.longitude) *
            EARTH_RADIUS_METERS * kotlin.math.cos(latitudeRadians)
        return kotlin.math.hypot(east, north)
    }

    companion object {
        private const val EARTH_RADIUS_METERS = 6_371_000.0
        private const val PRIMARY_OSRM_URL = "https://router.project-osrm.org"
        private const val BACKUP_OSRM_URL = "https://routing.openstreetmap.de/routed-car"
        private const val MAX_ALTERNATIVE_ROUTES = 3
        private val DIRECTIONAL_MODIFIERS = setOf(
            "slight left",
            "slight right",
            "left",
            "right",
            "sharp left",
            "sharp right",
            "uturn"
        )
        private val ROUNDABOUT_TYPES = setOf("roundabout", "rotary", "roundabout turn")

        const val FALLBACK_PLACE_NAME = "Current Loc"
        val SAMPLE_START = GeoPoint(10.1630, 76.3900)
        val SAMPLE_DESTINATION = GeoPoint(10.1520, 76.4019)

        val FALLBACK_ROUTE = NavigationRoute(
            points = listOf(
                GeoPoint(10.1630, 76.3900),
                GeoPoint(10.1600, 76.3930),
                GeoPoint(10.1590, 76.3980),
                GeoPoint(10.1565, 76.4005),
                GeoPoint(10.1550, 76.3970),
                GeoPoint(10.1520, 76.4019)
            ),
            steps = listOf(
                RouteStep("depart", "", GeoPoint(10.1630, 76.3900), 0.0, 0),
                RouteStep("turn", "right", GeoPoint(10.1590, 76.3980), 0.0, 2),
                RouteStep("turn", "left", GeoPoint(10.1550, 76.3970), 0.0, 4),
                RouteStep("arrive", "", GeoPoint(10.1520, 76.4019), 0.0, 5)
            )
        )
    }
}
