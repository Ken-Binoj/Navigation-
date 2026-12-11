package com.esp32nav.companion

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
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
            )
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
            )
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
            )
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
            )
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
            httpClient = respondingClient(listOf(503, 429), requestedHosts)
        )

        val result = repository.fetchDrivingRoute(START, DESTINATION)

        assertTrue(result.usedFallback)
        assertEquals(RouteRepository.FALLBACK_ROUTE, result.route)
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
            httpClient = respondingClient(listOf(503, 429), requestedHosts)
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
    }
}
