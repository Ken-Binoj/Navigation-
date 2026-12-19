package com.esp32nav.companion

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.TimeUnit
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
    val id: Int = 0,
    val routePointIndex: Int = 0,
    val distanceAlongRouteMeters: Double = 0.0
) : java.io.Serializable

data class NavigationRoute(
    val points: List<GeoPoint>,
    val steps: List<RouteStep>,
    val totalDistanceMeters: Double = 0.0,
    val durationSeconds: Double = 0.0,
    val sideRoads: List<RouteSideRoad> = emptyList(),
    val summary: String = "",
    val sourceLabel: String = "OSRM",
    val stubStatus: String = "0 stubs",
    val routeDebugInfo: String = "OSRM • driving"
) : java.io.Serializable

data class RouteFetchResult(
    val route: NavigationRoute,
    val usedFallback: Boolean,
    val failureMessage: String? = null,
    val routes: List<NavigationRoute> = listOf(route)
)

class RouteRepository(
    private val httpClient: OkHttpClient = NetworkClient.shared,
    private val googleMapsApiKey: String = BuildConfig.GOOGLE_MAPS_API_KEY
) {
    suspend fun fetchDrivingRoute(
        start: GeoPoint,
        destination: GeoPoint,
        useFallbackOnError: Boolean = true,
        intermediates: List<GeoPoint> = emptyList(),
        travelMode: String = TRAVEL_MODE_TWO_WHEELER
    ): RouteFetchResult =
        withContext(Dispatchers.IO) {
            var googleFailureReason: String? = null
            if (googleMapsApiKey.isNotBlank()) {
                try {
                    val routes = fetchGoogleRoutes(
                        start,
                        destination,
                        intermediates,
                        travelMode
                    )
                    return@withContext RouteFetchResult(
                        route = routes.first(),
                        usedFallback = false,
                        routes = routes
                    )
                } catch (error: IOException) {
                    googleFailureReason = describeGoogleFailure(error)
                } catch (error: JSONException) {
                    googleFailureReason = "Google Invalid response"
                }
            }

            val osrmDebugInfo = googleFailureReason?.let {
                "OSRM Fallback ($it)"
            } ?: "OSRM • driving"
            val primaryError = try {
                val routes = fetchFromOsrm(
                    start,
                    destination,
                    intermediates,
                    PRIMARY_OSRM_URL,
                    osrmDebugInfo
                )
                return@withContext RouteFetchResult(
                    route = routes.first(),
                    usedFallback = false,
                    routes = routes
                )
            } catch (error: IOException) {
                error
            }

            val backupError = try {
                val routes = fetchFromOsrm(
                    start,
                    destination,
                    intermediates,
                    BACKUP_OSRM_URL,
                    osrmDebugInfo
                )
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
                route = FALLBACK_ROUTE.copy(
                    stubStatus = "0 stubs (Offline sample)",
                    routeDebugInfo = googleFailureReason?.let {
                        "Offline Fallback ($it; OSRM unavailable)"
                    } ?: "Offline Fallback (OSRM unavailable)"
                ),
                usedFallback = true,
                failureMessage = combinedError.message
            )
        }

    suspend fun enrichRouteWithOsrmStubs(route: NavigationRoute): NavigationRoute =
        withContext(Dispatchers.IO) {
            if (!route.sourceLabel.startsWith("Google") ||
                route.stubStatus != LOADING_STUB_STATUS
            ) {
                return@withContext route
            }
            val enrichment = enrichWithOsrmStubs(route.points)
            route.copy(
                sideRoads = enrichment.sideRoads,
                stubStatus = enrichment.status
            )
        }

    @Throws(IOException::class, JSONException::class)
    private fun fetchFromOsrm(
        start: GeoPoint,
        destination: GeoPoint,
        intermediates: List<GeoPoint>,
        server: String,
        routeDebugInfo: String
    ): List<NavigationRoute> {
        val coordinates = (listOf(start) + intermediates + destination)
            .joinToString(";") { point ->
                String.format(Locale.US, "%.6f,%.6f", point.longitude, point.latitude)
            }
        val url =
            "$server/route/v1/driving/$coordinates" +
                "?overview=full&geometries=geojson&steps=true" +
                if (intermediates.isEmpty()) "&alternatives=true" else ""
        val request = Request.Builder().url(url).get().build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}")
            }
            val body = response.body?.string()
                ?: throw IOException("OSRM returned an empty response")
            return parseRoutes(JSONObject(body), "OSRM", routeDebugInfo)
        }
    }

    @Throws(IOException::class, JSONException::class)
    private fun fetchGoogleRoutes(
        start: GeoPoint,
        destination: GeoPoint,
        intermediates: List<GeoPoint>,
        travelMode: String
    ): List<NavigationRoute> {
        val requestedMode = travelMode.takeIf { it in SUPPORTED_TRAVEL_MODES }
            ?: TRAVEL_MODE_TWO_WHEELER
        val firstPreference = "TRAFFIC_AWARE"
        try {
            return fetchGoogleRoutesOnce(
                start,
                destination,
                intermediates,
                requestedMode,
                firstPreference
            )
        } catch (error: GoogleHttpException) {
            if (error.statusCode != 400 && error.statusCode != 403) throw error
        }

        return fetchGoogleRoutesOnce(
            start,
            destination,
            intermediates,
            TRAVEL_MODE_DRIVE,
            "TRAFFIC_UNAWARE"
        )
    }

    @Throws(IOException::class, JSONException::class)
    private fun fetchGoogleRoutesOnce(
        start: GeoPoint,
        destination: GeoPoint,
        intermediates: List<GeoPoint>,
        travelMode: String,
        routingPreference: String
    ): List<NavigationRoute> {
        val requestBody = JSONObject().apply {
            put("origin", googleLocation(start))
            put("destination", googleLocation(destination))
            if (intermediates.isNotEmpty()) {
                put(
                    "intermediates",
                    org.json.JSONArray().apply {
                        intermediates.forEach { put(googleLocation(it)) }
                    }
                )
            }
            put("travelMode", travelMode)
            put("routingPreference", routingPreference)
            put("languageCode", "en-US")
            put("units", "METRIC")
            put("computeAlternativeRoutes", intermediates.isEmpty())
            put("polylineQuality", "HIGH_QUALITY")
            put("polylineEncoding", "ENCODED_POLYLINE")
        }.toString().toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url(GOOGLE_ROUTES_URL)
            .header("Content-Type", "application/json")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("X-Goog-Api-Key", googleMapsApiKey)
            .header("X-Goog-FieldMask", GOOGLE_FIELD_MASK)
            .post(requestBody)
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw GoogleHttpException(response.code)
            val body = response.body?.string()
                ?: throw IOException("Google Routes returned an empty response")
            val routeArray = JSONObject(body).optJSONArray("routes")
                ?: throw JSONException("Google Routes returned no routes")
            if (routeArray.length() == 0) {
                throw JSONException("Google Routes returned no routes")
            }
            val sourceLabel = if (travelMode == TRAVEL_MODE_TWO_WHEELER) {
                "Google (Bike)"
            } else {
                "Google (Car)"
            }
            val trafficLabel =
                if (routingPreference.startsWith("TRAFFIC_AWARE")) "Traffic" else "No traffic"
            val modeLabel = if (travelMode == TRAVEL_MODE_TWO_WHEELER) "Bike" else "Car"
            val routeDebugInfo = "Google • $modeLabel • $trafficLabel"
            val parsedRoutes = buildList(minOf(routeArray.length(), MAX_ALTERNATIVE_ROUTES)) {
                for (index in 0 until minOf(routeArray.length(), MAX_ALTERNATIVE_ROUTES)) {
                    add(
                        parseGoogleRoute(
                            routeArray.getJSONObject(index),
                            start,
                            destination,
                            sourceLabel,
                            index + 1,
                            routeDebugInfo
                        )
                    )
                }
            }
            return parsedRoutes
        }
    }

    private fun googleLocation(point: GeoPoint): JSONObject =
        JSONObject().put(
            "location",
            JSONObject().put(
                "latLng",
                JSONObject()
                    .put("latitude", point.latitude)
                    .put("longitude", point.longitude)
            )
        )

    private fun parseGoogleRoute(
        route: JSONObject,
        start: GeoPoint,
        destination: GeoPoint,
        sourceLabel: String,
        routeNumber: Int,
        routeDebugInfo: String
    ): NavigationRoute {
        val points = decodeGooglePolyline(
            route.optJSONObject("polyline")?.optString("encodedPolyline").orEmpty()
        )
        if (points.isEmpty()) throw JSONException("Google Routes returned empty geometry")

        val steps = mutableListOf<RouteStep>()
        val legs = route.optJSONArray("legs") ?: org.json.JSONArray()
        for (legIndex in 0 until legs.length()) {
            val legSteps = legs.optJSONObject(legIndex)?.optJSONArray("steps")
                ?: continue
            for (stepIndex in 0 until legSteps.length()) {
                val step = legSteps.optJSONObject(stepIndex) ?: continue
                val instruction = step.optJSONObject("navigationInstruction")
                val maneuver = instruction?.optString("maneuver").orEmpty()
                val mapped = googleManeuver(
                    maneuver,
                    instruction?.optString("instructions").orEmpty()
                )
                val location = step.optJSONObject("startLocation")
                    ?.optJSONObject("latLng")
                    ?.let(::parseLatLng)
                    ?: continue
                steps += RouteStep(
                    type = mapped.first,
                    modifier = mapped.second,
                    location = location,
                    distanceMeters = step.optDouble("distanceMeters", 0.0),
                    routePointIndex = closestPointIndex(points, location),
                    exit = mapped.third
                )
            }
        }
        if (steps.isEmpty()) {
            steps += RouteStep("depart", "", start, 0.0, 0)
            steps += RouteStep("arrive", "", destination, 0.0, points.lastIndex)
        }
        val distanceMeters = route.optDouble("distanceMeters", 0.0)
        val durationSeconds = parseDurationSeconds(route.optString("duration"))
        return NavigationRoute(
            points = points,
            steps = steps,
            totalDistanceMeters = distanceMeters,
            durationSeconds = durationSeconds,
            summary = googleRouteSummary(route, routeNumber),
            sourceLabel = sourceLabel,
            stubStatus = LOADING_STUB_STATUS,
            routeDebugInfo = routeDebugInfo
        )
    }

    private fun parseLatLng(value: JSONObject): GeoPoint? {
        val latitude = value.optDouble("latitude", Double.NaN)
        val longitude = value.optDouble("longitude", Double.NaN)
        return if (latitude.isFinite() && longitude.isFinite() &&
            latitude in -90.0..90.0 && longitude in -180.0..180.0
        ) {
            GeoPoint(latitude, longitude)
        } else {
            null
        }
    }

    private fun googleManeuver(
        maneuver: String,
        instructions: String
    ): Triple<String, String, Int> =
        when (maneuver.uppercase(Locale.ROOT)) {
            "TURN_LEFT", "TURN_SHARP_LEFT" -> Triple("turn", "left", 1)
            "TURN_RIGHT", "TURN_SHARP_RIGHT" -> Triple("turn", "right", 1)
            "TURN_SLIGHT_LEFT", "RAMP_LEFT", "FORK_LEFT", "KEEP_LEFT" ->
                Triple("turn", "slight left", 1)
            "TURN_SLIGHT_RIGHT", "RAMP_RIGHT", "FORK_RIGHT", "KEEP_RIGHT" ->
                Triple("turn", "slight right", 1)
            "UTURN_LEFT", "UTURN_RIGHT" -> Triple("turn", "uturn", 1)
            "ROUNDABOUT_LEFT", "ROUNDABOUT_RIGHT" ->
                Triple("roundabout", "", ROUNDABOUT_EXIT_PATTERN.find(instructions)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(1, 6) ?: 1)
            "STRAIGHT", "DEPART", "MERGE", "NAME_CHANGE", "FERRY",
            "FERRY_TRAIN", "RAMP_UNSPECIFIED", "TURN_UNSPECIFIED" ->
                Triple("continue", "straight", 1)
            else -> Triple("continue", "straight", 1)
        }

    private fun parseDurationSeconds(duration: String): Double =
        duration.removeSuffix("s").toDoubleOrNull()?.takeIf(Double::isFinite) ?: 0.0

    private fun googleRouteSummary(route: JSONObject, routeNumber: Int): String {
        route.optString("description")
            .trim()
            .takeIf(String::isNotBlank)
            ?.let { return it }
        val instructions = buildList {
            val legs = route.optJSONArray("legs") ?: return@buildList
            for (legIndex in 0 until legs.length()) {
                val steps = legs.optJSONObject(legIndex)?.optJSONArray("steps") ?: continue
                for (stepIndex in 0 until steps.length()) {
                    val instruction = steps.optJSONObject(stepIndex)
                        ?.optJSONObject("navigationInstruction")
                        ?.optString("instructions")
                        .orEmpty()
                        .replace(HTML_TAG_PATTERN, "")
                        .trim()
                    if (instruction.isNotBlank()) add(instruction)
                    if (size == 2) return@buildList
                }
            }
        }
        return instructions.joinToString(" / ")
            .take(48)
            .ifBlank { "Route $routeNumber" }
    }

    private fun decodeGooglePolyline(encoded: String): List<GeoPoint> {
        val points = mutableListOf<GeoPoint>()
        var index = 0
        var latitude = 0
        var longitude = 0
        while (index < encoded.length) {
            val latResult = decodePolylineValue(encoded, index) ?: break
            index = latResult.second
            latitude += latResult.first
            val lonResult = decodePolylineValue(encoded, index) ?: break
            index = lonResult.second
            longitude += lonResult.first
            points += GeoPoint(latitude / 100_000.0, longitude / 100_000.0)
        }
        return points
    }

    private fun decodePolylineValue(encoded: String, startIndex: Int): Pair<Int, Int>? {
        var index = startIndex
        var result = 0
        var shift = 0
        while (index < encoded.length) {
            val value = encoded[index++].code - 63
            if (value !in 0..63 || shift > 30) return null
            result = result or ((value and 0x1f) shl shift)
            shift += 5
            if (value < 0x20) {
                val delta = if ((result and 1) != 0) (result shr 1).inv() else result shr 1
                return delta to index
            }
        }
        return null
    }

    private data class StubEnrichment(
        val sideRoads: List<RouteSideRoad>,
        val status: String
    )

    private data class RouteSnap(
        val distanceMeters: Double,
        val routePointIndex: Int,
        val distanceAlongRouteMeters: Double
    )

    private suspend fun enrichWithOsrmStubs(points: List<GeoPoint>): StubEnrichment {
        return try {
            if (points.size < 2) {
                return StubEnrichment(emptyList(), "0 stubs (No geometry)")
            }
            val matchPoints =
                sampleRoutePoints(points, MATCH_SAMPLE_COUNT, SAMPLE_MIN_DISTANCE_METERS)
            val failures = mutableListOf<Exception>()
            try {
                return fetchMatchedSideRoads(points, matchPoints)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failures += error
            }
            delay(ROUTE_FALLBACK_DELAY_MILLIS)
            val routePoints =
                sampleRoutePoints(points, ROUTE_SAMPLE_COUNT, SAMPLE_MIN_DISTANCE_METERS)
            for (server in STUB_ROUTE_SERVERS) {
                try {
                    return fetchRouteSideRoads(points, routePoints, server)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failures += error
                }
            }
            val httpFailure = failures.lastOrNull {
                it.message.orEmpty().startsWith("HTTP ")
            }
            val cause = httpFailure ?: failures.lastOrNull()
            val reason = when {
                cause?.message.orEmpty().startsWith("HTTP ") ->
                    cause?.message.orEmpty()
                cause is SocketTimeoutException ||
                    cause?.message.orEmpty().contains("timeout", ignoreCase = true) ->
                    "OSRM busy"
                else -> "OSRM busy"
            }
            StubEnrichment(emptyList(), "0 stubs ($reason)")
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            StubEnrichment(emptyList(), "0 stubs (OSRM busy)")
        }
    }

    @Throws(IOException::class, JSONException::class)
    private fun fetchMatchedSideRoads(
        routePoints: List<GeoPoint>,
        sampledPoints: List<GeoPoint>
    ): StubEnrichment {
        val coordinates = formatCoordinates(sampledPoints)
        val radiuses = List(sampledPoints.size) { MATCH_RADIUS_METERS }
            .joinToString(";")
        val request = Request.Builder()
            .url(
                "$PRIMARY_OSRM_URL/match/v1/driving/$coordinates" +
                    "?steps=true&overview=false&geometries=geojson&gaps=ignore" +
                    "&generate_hints=false&skip_waypoints=true&radiuses=$radiuses"
            )
            .get()
            .build()
        return stubHttpClient().newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}")
            }
            val body = response.body?.string()
                ?: throw IOException("Empty response")
            val json = JSONObject(body)
            val code = json.optString("code")
            if (code != "Ok") {
                throw IOException(code.ifBlank { "NoMatch" })
            }
            val matchings = json.optJSONArray("matchings")
                ?: throw IOException("NoMatch")
            if (matchings.length() == 0) throw IOException("NoMatch")
            val sideRoads = collectMatchedSideRoads(
                matchings = matchings,
                arrayName = "legs",
                routePoints = routePoints
            )
            if (sideRoads.isEmpty()) throw IOException("No stubs")
            StubEnrichment(sideRoads, formatStubCount(sideRoads.size))
        }
    }

    @Throws(IOException::class, JSONException::class)
    private fun fetchRouteSideRoads(
        googleRoutePoints: List<GeoPoint>,
        sampledPoints: List<GeoPoint>,
        server: String
    ): StubEnrichment {
        val coordinates = formatCoordinates(sampledPoints)
        val request = Request.Builder()
            .url(
                "$server/route/v1/driving/$coordinates" +
                    "?steps=true&overview=false&geometries=geojson&alternatives=false"
            )
            .get()
            .build()
        return stubHttpClient().newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body?.string() ?: throw IOException("Empty response")
            val json = JSONObject(body)
            if (json.optString("code") != "Ok") {
                throw IOException(json.optString("code").ifBlank { "OSRM busy" })
            }
            val routes = json.optJSONArray("routes") ?: throw IOException("No route")
            val sideRoads = collectMatchedSideRoads(
                matchings = routes,
                arrayName = "legs",
                routePoints = googleRoutePoints
            )
            if (sideRoads.isEmpty()) throw IOException("No stubs")
            StubEnrichment(sideRoads, formatStubCount(sideRoads.size))
        }
    }

    private fun collectMatchedSideRoads(
        matchings: org.json.JSONArray,
        arrayName: String,
        routePoints: List<GeoPoint>
    ): List<RouteSideRoad> {
        val sideRoads = mutableListOf<RouteSideRoad>()
        val seenIntersections = mutableListOf<GeoPoint>()
        for (matchingIndex in 0 until matchings.length()) {
            val legs = matchings.optJSONObject(matchingIndex)?.optJSONArray(arrayName)
                ?: continue
            for (legIndex in 0 until legs.length()) {
                val steps = legs.optJSONObject(legIndex)?.optJSONArray("steps")
                    ?: continue
                for (stepIndex in 0 until steps.length()) {
                    steps.optJSONObject(stepIndex)?.let { step ->
                        collectSideRoads(
                            step,
                            sideRoads,
                            routePoints,
                            seenIntersections
                        )
                    }
                }
            }
        }
        return sideRoads
    }

    private fun sampleRoutePoints(
        points: List<GeoPoint>,
        requestedCount: Int,
        minimumDistanceMeters: Double
    ): List<GeoPoint> {
        if (points.size <= 2) return points.distinct()
        val cumulativeDistances = ArrayList<Double>(points.size).apply {
            add(0.0)
            for (index in 1 until points.size) {
                add(last() + distanceMeters(points[index - 1], points[index]))
            }
        }
        val totalDistance = cumulativeDistances.last()
        if (totalDistance <= 0.0) return listOf(points.first(), points.last())
        val sampleCount = minOf(points.size, requestedCount).coerceAtLeast(2)
        val evenlySpaced = (0 until sampleCount).map { sampleIndex ->
            val targetDistance =
                totalDistance * sampleIndex / (sampleCount - 1)
            var segmentIndex = cumulativeDistances.binarySearch(targetDistance)
            if (segmentIndex < 0) segmentIndex = -segmentIndex - 2
            segmentIndex = segmentIndex.coerceIn(0, points.lastIndex - 1)
            val segmentStartDistance = cumulativeDistances[segmentIndex]
            val segmentLength =
                cumulativeDistances[segmentIndex + 1] - segmentStartDistance
            val fraction = if (segmentLength > 0.0) {
                (targetDistance - segmentStartDistance) / segmentLength
            } else {
                0.0
            }
            val start = points[segmentIndex]
            val end = points[segmentIndex + 1]
            GeoPoint(
                latitude = start.latitude + (end.latitude - start.latitude) * fraction,
                longitude = start.longitude + (end.longitude - start.longitude) * fraction
            )
        }
        val deduplicated = mutableListOf(evenlySpaced.first())
        evenlySpaced.drop(1).dropLast(1).forEach { point ->
            if (distanceMeters(deduplicated.last(), point) >= minimumDistanceMeters) {
                deduplicated += point
            }
        }
        val end = evenlySpaced.last()
        if (distanceMeters(deduplicated.last(), end) < minimumDistanceMeters &&
            deduplicated.size > 1
        ) {
            deduplicated[deduplicated.lastIndex] = end
        } else if (deduplicated.last() != end) {
            deduplicated += end
        }
        return deduplicated
    }

    private fun formatCoordinates(points: List<GeoPoint>): String =
        points.joinToString(";") {
            String.format(Locale.US, "%.5f,%.5f", it.longitude, it.latitude)
        }

    private fun stubHttpClient(): OkHttpClient = httpClient.newBuilder()
        .connectTimeout(STUB_HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(STUB_HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(STUB_HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private fun describeGoogleFailure(error: Exception): String =
        when {
            error is GoogleHttpException -> "Google HTTP ${error.statusCode}"
            error is SocketTimeoutException ||
                error.message.orEmpty().contains("timeout", ignoreCase = true) ->
                "Google Timeout"
            else -> "Google ${error.javaClass.simpleName}"
        }

    private fun describeFailure(error: IOException): String {
        val message = error.message.orEmpty()
        return if (message.startsWith("HTTP ")) {
            message
        } else {
            error.javaClass.simpleName + if (message.isBlank()) "" else ": $message"
        }
    }

    private fun parseRoutes(
        response: JSONObject,
        sourceLabel: String,
        routeDebugInfo: String
    ): List<NavigationRoute> {
        if (response.optString("code") != "Ok") {
            throw JSONException("OSRM did not return a route")
        }
        val routeArray = response.getJSONArray("routes")
        if (routeArray.length() == 0) throw JSONException("OSRM returned no routes")
        return buildList(minOf(routeArray.length(), MAX_ALTERNATIVE_ROUTES)) {
            for (index in 0 until minOf(routeArray.length(), MAX_ALTERNATIVE_ROUTES)) {
                add(
                    parseRoute(
                        routeArray.getJSONObject(index),
                        index + 1,
                        sourceLabel,
                        routeDebugInfo
                    )
                )
            }
        }
    }

    private fun parseRoute(
        route: JSONObject,
        routeNumber: Int,
        sourceLabel: String,
        routeDebugInfo: String
    ): NavigationRoute {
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
            summary = firstLegSummary.ifBlank { "Route $routeNumber" },
            sourceLabel = sourceLabel,
            stubStatus = formatStubCount(sideRoads.size),
            routeDebugInfo = routeDebugInfo
        )
    }

    private fun formatStubCount(count: Int): String =
        "$count ${if (count == 1) "stub" else "stubs"}"

    private fun collectSideRoads(
        step: JSONObject,
        sideRoads: MutableList<RouteSideRoad>,
        referenceRoute: List<GeoPoint>? = null,
        seenIntersections: MutableList<GeoPoint>? = null
    ) {
        val intersections = step.optJSONArray("intersections") ?: return
        for (intersectionIndex in 0 until intersections.length()) {
            val intersection = intersections.optJSONObject(intersectionIndex) ?: continue
            val location = intersection.optJSONArray("location") ?: continue
            if (location.length() < 2) continue
            val longitude = location.optDouble(0, Double.NaN)
            val latitude = location.optDouble(1, Double.NaN)
            if (!latitude.isFinite() || !longitude.isFinite()) continue
            val intersectionPoint = GeoPoint(latitude, longitude)
            val routeSnap = referenceRoute?.let { snapToPolyline(intersectionPoint, it) }
            if (routeSnap != null &&
                routeSnap.distanceMeters > MAX_STUB_ROUTE_DISTANCE_METERS
            ) {
                continue
            }
            if (seenIntersections != null) {
                if (seenIntersections.any {
                        distanceMeters(it, intersectionPoint) <= INTERSECTION_DEDUPE_METERS
                    }
                ) {
                    continue
                }
                seenIntersections += intersectionPoint
            }

            val bearings = intersection.optJSONArray("bearings") ?: continue
            val entries = intersection.optJSONArray("entry")
            val incomingIndex = intersection.optInt("in", -1)
            val outgoingIndex = intersection.optInt("out", -1)
            if (outgoingIndex !in 0 until bearings.length()) continue
            val outgoingBearing = bearings.optInt(outgoingIndex, -1)
            if (outgoingBearing !in 0..359) continue
            for (bearingIndex in 0 until bearings.length()) {
                if (bearingIndex == incomingIndex || bearingIndex == outgoingIndex) {
                    continue
                }
                if (entries != null && bearingIndex >= entries.length()) continue
                val bearing = bearings.optInt(bearingIndex, -1)
                if (bearing !in 0..359) continue
                val relativeAngle = normalizeSignedAngle(bearing - outgoingBearing)
                if (abs(relativeAngle) < 8f) continue
                sideRoads += RouteSideRoad(
                    latitude = latitude,
                    longitude = longitude,
                    relativeAngle = relativeAngle,
                    compassBearing = bearing.toFloat(),
                    id = sideRoads.size,
                    routePointIndex = routeSnap?.routePointIndex ?: 0,
                    distanceAlongRouteMeters = routeSnap?.distanceAlongRouteMeters ?: 0.0
                )
            }
        }
    }

    private fun snapToPolyline(point: GeoPoint, points: List<GeoPoint>): RouteSnap {
        if (points.isEmpty()) {
            return RouteSnap(Double.POSITIVE_INFINITY, 0, 0.0)
        }
        if (points.size == 1) {
            return RouteSnap(distanceMeters(point, points.single()), 0, 0.0)
        }
        val earthRadius = EARTH_RADIUS_METERS
        val longitudeScale = earthRadius * kotlin.math.cos(Math.toRadians(point.latitude))
        var closestSnap = RouteSnap(Double.POSITIVE_INFINITY, 0, 0.0)
        var distanceAlongRoute = 0.0
        for (index in 0 until points.lastIndex) {
            val start = points[index]
            val end = points[index + 1]
            val startX = Math.toRadians(start.longitude - point.longitude) * longitudeScale
            val startY = Math.toRadians(start.latitude - point.latitude) * earthRadius
            val deltaX = Math.toRadians(end.longitude - start.longitude) * longitudeScale
            val deltaY = Math.toRadians(end.latitude - start.latitude) * earthRadius
            val lengthSquared = deltaX * deltaX + deltaY * deltaY
            val fraction = if (lengthSquared > 0.0) {
                (-(startX * deltaX + startY * deltaY) / lengthSquared).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            val distance = kotlin.math.hypot(
                startX + fraction * deltaX,
                startY + fraction * deltaY
            )
            val segmentLength = distanceMeters(start, end)
            if (distance < closestSnap.distanceMeters) {
                closestSnap = RouteSnap(
                    distanceMeters = distance,
                    routePointIndex = index,
                    distanceAlongRouteMeters = distanceAlongRoute + segmentLength * fraction
                )
            }
            distanceAlongRoute += segmentLength
        }
        return closestSnap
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
        const val TRAVEL_MODE_TWO_WHEELER = "TWO_WHEELER"
        const val TRAVEL_MODE_DRIVE = "DRIVE"
        const val LOADING_STUB_STATUS = "Loading stubs…"

        private const val EARTH_RADIUS_METERS = 6_371_000.0
        private const val PRIMARY_OSRM_URL = "https://router.project-osrm.org"
        private const val BACKUP_OSRM_URL = "https://routing.openstreetmap.de/routed-car"
        private val STUB_ROUTE_SERVERS = listOf(PRIMARY_OSRM_URL, BACKUP_OSRM_URL)
        private const val GOOGLE_ROUTES_URL =
            "https://routes.googleapis.com/directions/v2:computeRoutes"
        private const val GOOGLE_FIELD_MASK =
            "routes.description,routes.duration,routes.distanceMeters,routes.polyline.encodedPolyline," +
                "routes.legs.steps.distanceMeters,routes.legs.steps.staticDuration," +
                "routes.legs.steps.navigationInstruction,routes.legs.steps.startLocation," +
                "routes.legs.steps.endLocation,routes.legs.steps.polyline.encodedPolyline"
        private const val MATCH_SAMPLE_COUNT = 24
        private const val ROUTE_SAMPLE_COUNT = 13
        private const val MATCH_RADIUS_METERS = 49
        private const val SAMPLE_MIN_DISTANCE_METERS = 20.0
        private const val ROUTE_FALLBACK_DELAY_MILLIS = 500L
        private const val STUB_HTTP_TIMEOUT_SECONDS = 12L
        private const val MAX_STUB_ROUTE_DISTANCE_METERS = 60.0
        private const val INTERSECTION_DEDUPE_METERS = 10.0
        private const val MAX_ALTERNATIVE_ROUTES = 3
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val SUPPORTED_TRAVEL_MODES =
            setOf(TRAVEL_MODE_TWO_WHEELER, TRAVEL_MODE_DRIVE)
        private val ROUNDABOUT_EXIT_PATTERN =
            Regex("""\b([1-6])(?:st|nd|rd|th)\b""", RegexOption.IGNORE_CASE)
        private val HTML_TAG_PATTERN = Regex("""<[^>]*>""")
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

private class GoogleHttpException(val statusCode: Int) :
    IOException("Google Routes returned HTTP $statusCode")
