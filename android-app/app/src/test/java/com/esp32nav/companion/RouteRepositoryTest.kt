package com.esp32nav.companion

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RouteRepositoryTest {
    @Test
    fun parsesAlternativeRoutesAndRetainsDirectionalManeuvers() = runBlocking {
        val requestedHosts = mutableListOf<String>()
        val repository = RouteRepository(
            httpClient = respondingClient(
                statusCodes = listOf(200),
                requestedHosts = requestedHosts,
                responseBodies = listOf(ALTERNATIVE_ROUTES_JSON)
            ),
            googleMapsApiKey = ""
        )

        val result = repository.fetchDrivingRoute(START, DESTINATION)

        assertEquals(2, result.routes.size)
        assertEquals(100.0, result.route.totalDistanceMeters, 0.0)
        assertEquals(50.0, result.route.durationSeconds, 0.0)
        assertEquals(
            listOf("continue", "turn", "turn", "arrive"),
            result.route.steps.map { it.type }
        )
        assertEquals(180.0, result.routes[1].totalDistanceMeters, 0.0)
        assertTrue(requestUrlHasAlternatives)
    }

    @Test
    fun parsesRouteSummariesAndFallsBackForBlankSummaries() = runBlocking {
        val repository = RouteRepository(
            httpClient = respondingClient(
                statusCodes = listOf(200),
                requestedHosts = mutableListOf(),
                responseBodies = listOf(ROUTE_SUMMARIES_JSON)
            ),
            googleMapsApiKey = ""
        )

        val routes = repository.fetchDrivingRoute(START, DESTINATION).routes

        assertEquals(listOf("NH 544", "Route 2"), routes.map(NavigationRoute::summary))
    }

    @Test
    fun parsesSideRoadBearingsFromOsrmIntersections() = runBlocking {
        val repository = RouteRepository(
            httpClient = respondingClient(
                statusCodes = listOf(200),
                requestedHosts = mutableListOf(),
                responseBodies = listOf(SIDE_ROADS_JSON)
            ),
            googleMapsApiKey = ""
        )

        val route = repository.fetchDrivingRoute(START, DESTINATION).route

        assertEquals(
            listOf(
                RouteSideRoad(40.0, -73.0, -60f, compassBearing = 40f, id = 0),
                RouteSideRoad(40.0, -73.0, 100f, compassBearing = 200f, id = 1)
            ),
            route.sideRoads
        )
    }

    @Test
    fun retainsOffRampAndForkManeuversAndFalseEntrySideRoads() = runBlocking {
        val repository = RouteRepository(
            httpClient = respondingClient(
                statusCodes = listOf(200),
                requestedHosts = mutableListOf(),
                responseBodies = listOf(OFF_RAMP_FORK_JSON)
            ),
            googleMapsApiKey = ""
        )

        val route = repository.fetchDrivingRoute(START, DESTINATION).route

        assertEquals(
            listOf("off ramp", "fork", "arrive"),
            route.steps.map { it.type }
        )
        assertEquals(
            listOf(1, 2),
            route.steps
                .filter { it.type == "off ramp" || it.type == "fork" }
                .map(RouteStep::routePointIndex)
        )
        assertEquals(
            listOf(90f, -180f),
            route.sideRoads.map(RouteSideRoad::relativeAngle)
        )
        assertEquals(
            listOf(0, 1),
            route.sideRoads.map(RouteSideRoad::id)
        )
        assertEquals(
            listOf(180f, 270f),
            route.sideRoads.map(RouteSideRoad::compassBearing)
        )
    }

    @Test
    fun usesOfflineRouteAndReportsBothFailuresWhenBothOsrmServersFail() = runBlocking {
        val requestedHosts = mutableListOf<String>()
        val repository = RouteRepository(
            httpClient = respondingClient(listOf(503, 429), requestedHosts),
            googleMapsApiKey = ""
        )

        val result = repository.fetchDrivingRoute(START, DESTINATION)

        assertTrue(result.usedFallback)
        assertEquals(
            RouteRepository.FALLBACK_ROUTE.copy(
                stubStatus = "0 stubs (Offline sample)",
                routeDebugInfo = "Offline Fallback (OSRM unavailable)"
            ),
            result.route
        )
        assertTrue(result.failureMessage.orEmpty().contains("primary HTTP 503"))
        assertTrue(result.failureMessage.orEmpty().contains("backup HTTP 429"))
        assertEquals(
            listOf("router.project-osrm.org", "routing.openstreetmap.de"),
            requestedHosts
        )
    }

    @Test
    fun sharedRouteReportsBothOsrmFailuresInsteadOfUsingOfflineRoute() = runBlocking {
        val requestedHosts = mutableListOf<String>()
        val repository = RouteRepository(
            httpClient = respondingClient(listOf(503, 429), requestedHosts),
            googleMapsApiKey = ""
        )

        val error = try {
            repository.fetchDrivingRoute(START, DESTINATION, useFallbackOnError = false)
            fail("Expected the shared route request to report OSRM failures.")
            return@runBlocking
        } catch (expected: IOException) {
            expected
        }

        assertTrue(error.message.orEmpty().contains("primary HTTP 503"))
        assertTrue(error.message.orEmpty().contains("backup HTTP 429"))
        assertEquals(2, requestedHosts.size)
    }

    @Test
    fun returnsGoogleRoutesImmediatelyAndEnrichesOnlyWhenRequested() = runBlocking {
        val requests = mutableListOf<Request>()
        val repository = RouteRepository(
            httpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    requests += request
                    val body = if (request.url.encodedPath.contains("/match/")) {
                        MATCHED_SIDE_ROADS_JSON
                    } else {
                        GOOGLE_ROUTE_JSON
                    }
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("test")
                        .body(body.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build(),
            googleMapsApiKey = "test-key"
        )

        val result = repository.fetchDrivingRoute(START, DESTINATION)
        val routeRequest = requests.single()
        val routeBodyBuffer = okio.Buffer()
        routeRequest.body!!.writeTo(routeBodyBuffer)
        val requestJson = org.json.JSONObject(routeBodyBuffer.readUtf8())

        assertEquals("Google (Bike)", result.route.sourceLabel)
        assertEquals(1_234.0, result.route.totalDistanceMeters, 0.0)
        assertEquals(1_420.0, result.route.durationSeconds, 0.0)
        assertEquals(3, result.route.points.size)
        assertEquals(listOf("left", ""), result.route.steps.map(RouteStep::modifier))
        assertEquals(2, result.route.steps.last().exit)
        assertTrue(result.route.sideRoads.isEmpty())
        assertEquals(RouteRepository.LOADING_STUB_STATUS, result.route.stubStatus)
        assertEquals("Google • Bike • Traffic", result.route.routeDebugInfo)
        assertEquals("TWO_WHEELER", requestJson.getString("travelMode"))
        assertEquals("TRAFFIC_AWARE", requestJson.getString("routingPreference"))
        assertEquals("en-US", requestJson.getString("languageCode"))
        assertEquals("METRIC", requestJson.getString("units"))
        assertTrue(requestJson.getBoolean("computeAlternativeRoutes"))
        assertTrue(routeRequest.header("X-Goog-FieldMask").orEmpty().contains("routes.description"))
        assertEquals("en-US,en;q=0.9", routeRequest.header("Accept-Language"))
        assertEquals("test-key", routeRequest.header("X-Goog-Api-Key"))

        val enrichedRoute = repository.enrichRouteWithOsrmStubs(result.route)
        assertEquals(
            listOf(100f, -180f, -180f),
            enrichedRoute.sideRoads.map(RouteSideRoad::relativeAngle)
        )
        assertEquals("3 stubs", enrichedRoute.stubStatus)
        val matchRequest = requests.last()
        assertTrue(matchRequest.url.encodedPath.contains("/match/v1/driving/"))
        assertEquals("49;49;49", matchRequest.url.queryParameter("radiuses"))
        assertEquals(null, matchRequest.url.queryParameter("tidy"))
    }

    @Test
    fun retriesRestrictedGoogleTierAndUsesOsrmAfterQuotaError() = runBlocking {
        val requests = mutableListOf<Request>()
        val repository = RouteRepository(
            httpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    requests += request
                    val googleRequestCount =
                        requests.count { it.url.encodedPath.contains("computeRoutes") }
                    val (code, body) = when {
                        request.url.encodedPath.contains("computeRoutes") &&
                            googleRequestCount == 1 ->
                            403 to """{"error":"restricted mode"}"""
                        request.url.encodedPath.contains("computeRoutes") ->
                            429 to """{"error":"quota"}"""
                        request.url.encodedPath.contains("/route/v1/") ->
                            200 to ALTERNATIVE_ROUTES_JSON
                        else -> 200 to """{"code":"NoMatch","matchings":[]}"""
                    }
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message("test")
                        .body(body.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build(),
            googleMapsApiKey = "test-key"
        )

        val result = repository.fetchDrivingRoute(
            START,
            DESTINATION,
            intermediates = listOf(GeoPoint(40.0005, -72.9995))
        )
        val googleRequests = requests.filter { it.url.encodedPath.contains("computeRoutes") }
        val retryBuffer = okio.Buffer()
        googleRequests.last().body!!.writeTo(retryBuffer)
        val retryJson = org.json.JSONObject(retryBuffer.readUtf8())

        assertEquals("OSRM", result.route.sourceLabel)
        assertEquals(2, googleRequests.size)
        assertEquals("DRIVE", retryJson.getString("travelMode"))
        assertEquals("TRAFFIC_UNAWARE", retryJson.getString("routingPreference"))
        assertFalse(retryJson.getBoolean("computeAlternativeRoutes"))
        assertEquals(1, retryJson.getJSONArray("intermediates").length())
        assertTrue(requests.any { it.url.encodedPath.contains("/route/v1/driving/") })
        assertEquals("OSRM Fallback (Google HTTP 429)", result.route.routeDebugInfo)
    }

    @Test
    fun fallsBackToOsrmRouteAfterMapMatchFailure() = runBlocking {
        val requests = mutableListOf<Request>()
        val repository = RouteRepository(
            httpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    requests += request
                    val (code, body) = when {
                        request.url.encodedPath.contains("computeRoutes") ->
                            200 to GOOGLE_ROUTE_JSON
                        request.url.encodedPath.contains("/match/") ->
                            503 to """{"code":"Error"}"""
                        request.url.host == "router.project-osrm.org" &&
                            request.url.encodedPath.contains("/route/") ->
                            200 to GOOGLE_MATCH_FALLBACK_ROUTE_JSON
                        request.url.host == "routing.openstreetmap.de" &&
                            request.url.encodedPath.contains("/route/") ->
                            200 to GOOGLE_MATCH_FALLBACK_ROUTE_JSON
                        else -> 500 to """{"error":"unexpected request"}"""
                    }
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message("test")
                        .body(body.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build(),
            googleMapsApiKey = "test-key"
        )

        val googleRoute = repository.fetchDrivingRoute(START, DESTINATION).route
        val route = repository.enrichRouteWithOsrmStubs(googleRoute)
        val matchRequests = requests.filter { it.url.encodedPath.contains("/match/") }

        assertEquals(
            listOf("router.project-osrm.org"),
            matchRequests.map { it.url.host }
        )
        assertEquals(
            listOf("router.project-osrm.org"),
            requests.filter { it.url.encodedPath.contains("/route/") }.map { it.url.host }
        )
        assertEquals("2 stubs", route.stubStatus)
    }

    private fun respondingClient(
        statusCodes: List<Int>,
        requestedHosts: MutableList<String>,
        responseBodies: List<String> = statusCodes.map { """{"error":"test"}""" }
    ) = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            val request = chain.request()
            requestedHosts += request.url.host
            val code = statusCodes[requestedHosts.lastIndex]
            requestUrlHasAlternatives = request.url.queryParameter("alternatives") == "true"
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(responseBodies[requestedHosts.lastIndex].toResponseBody("application/json".toMediaType()))
                .build()
        })
        .build()

    companion object {
        private var requestUrlHasAlternatives = false
        private val START = GeoPoint(40.0, -73.0)
        private val DESTINATION = GeoPoint(40.001, -72.999)
        private const val ALTERNATIVE_ROUTES_JSON =
            """{"code":"Ok","routes":[{"distance":100,"duration":50,"geometry":{"coordinates":[[-73,40],[-72.9995,40.0005],[-72.999,40.001]]},"legs":[{"steps":[{"maneuver":{"type":"depart","modifier":"straight","location":[-73,40]},"distance":0},{"maneuver":{"type":"continue","modifier":"straight","location":[-72.9998,40.0002]},"distance":20},{"maneuver":{"type":"continue","modifier":"uturn","location":[-72.9997,40.0003]},"distance":10},{"maneuver":{"type":"turn","modifier":"slight left","bearing_before":0,"bearing_after":20,"location":[-72.9996,40.0004]},"distance":10},{"maneuver":{"type":"turn","modifier":"slight right","bearing_before":0,"bearing_after":40,"location":[-72.9995,40.0005]},"distance":20},{"maneuver":{"type":"arrive","location":[-72.999,40.001]},"distance":40}]}]},{"distance":180,"duration":70,"geometry":{"coordinates":[[-73,40],[-72.999,40.001]]},"legs":[{"steps":[]}]}]}"""
        private const val SIDE_ROADS_JSON =
            """{"code":"Ok","routes":[{"distance":100,"duration":50,"geometry":{"coordinates":[[-73,40],[-72.999,40.001]]},"legs":[{"steps":[{"maneuver":{"type":"depart","location":[-73,40]},"distance":0,"intersections":[{"location":[-73,40],"bearings":[10,100,104,40,200],"entry":[true,true,true,true,true],"in":0,"out":1}]}]}]}]}"""
        private const val ROUTE_SUMMARIES_JSON =
            """{"code":"Ok","routes":[{"distance":100,"duration":50,"geometry":{"coordinates":[[-73,40],[-72.999,40.001]]},"legs":[{"summary":"NH 544","steps":[]}]},{"distance":120,"duration":60,"geometry":{"coordinates":[[-73,40],[-72.999,40.001]]},"legs":[{"summary":"","steps":[]}]}]}"""
        private const val OFF_RAMP_FORK_JSON =
            """{"code":"Ok","routes":[{"distance":100,"duration":50,"geometry":{"coordinates":[[-73,40],[-72.9995,40.0005],[-72.999,40.001]]},"legs":[{"steps":[{"maneuver":{"type":"depart","modifier":"straight","location":[-73,40]},"distance":0},{"maneuver":{"type":"off ramp","modifier":"slight right","location":[-72.9995,40.0005]},"distance":30,"intersections":[{"location":[-72.9995,40.0005],"bearings":[0,90,180,270],"entry":[true,true,false,false],"in":0,"out":1}]},{"maneuver":{"type":"fork","modifier":"slight left","location":[-72.999,40.001]},"distance":30},{"maneuver":{"type":"arrive","location":[-72.999,40.001]},"distance":40}]}]}]}"""
        private const val GOOGLE_ROUTE_JSON =
            """{"routes":[{"distanceMeters":1234,"duration":"1420s","polyline":{"encodedPolyline":"_p~iF~ps|U_ulLnnqC_mqNvxq`@"},"legs":[{"steps":[{"distanceMeters":300,"staticDuration":"20s","navigationInstruction":{"maneuver":"TURN_LEFT","instructions":"Turn left"},"startLocation":{"latLng":{"latitude":38.5,"longitude":-120.2}},"endLocation":{"latLng":{"latitude":40.7,"longitude":-120.95}}},{"distanceMeters":934,"staticDuration":"40s","navigationInstruction":{"maneuver":"ROUNDABOUT_RIGHT","instructions":"At the roundabout, take the 2nd exit"},"startLocation":{"latLng":{"latitude":40.7,"longitude":-120.95}},"endLocation":{"latLng":{"latitude":43.252,"longitude":-126.453}}}]}]}]}"""
        private const val MATCHED_SIDE_ROADS_JSON =
            """{"code":"Ok","matchings":[{"legs":[{"steps":[{"intersections":[{"location":[-120.2,38.5],"bearings":[10,100,200],"entry":[true,true,true],"in":0,"out":1}]}]},{"steps":[{"intersections":[{"location":[-120.20001,38.50001],"bearings":[10,100,250],"entry":[true,true,true],"in":0,"out":1}]}]}]},{"legs":[{"steps":[{"intersections":[{"location":[-120.95,40.7],"bearings":[0,90,270],"entry":[true,true,true],"in":0,"out":1},{"location":[-120.95,40.7005],"bearings":[0,90,270],"entry":[true,true,true],"in":0,"out":1}]}]}]}]}"""
        private const val GOOGLE_MATCH_FALLBACK_ROUTE_JSON =
            """{"code":"Ok","routes":[{"legs":[{"steps":[{"intersections":[{"location":[-120.2,38.5],"bearings":[10,100,200],"entry":[true,true,true],"in":0,"out":1}]},{"intersections":[{"location":[-120.95,40.7],"bearings":[0,90,270],"entry":[true,true,true],"in":0,"out":1}]}]}]}]}"""
    }
}
