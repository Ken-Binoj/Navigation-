package com.esp32nav.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.ObjectOutputStream

class NavProjectionTest {
    @Test
    fun navigationRouteCanBeSentToTheForegroundService() {
        val route = NavigationRoute(
            points = buildList {
                add(GeoPoint(10.0, 20.0))
                add(GeoPoint(10.001, 20.001))
            },
            steps = listOf(
                RouteStep("turn", "left", GeoPoint(10.001, 20.001), 100.0, 1)
            )
        )
        val serialized = ByteArrayOutputStream()

        ObjectOutputStream(serialized).use { it.writeObject(route) }

        assertTrue(serialized.size() > 0)
    }

    @Test
    fun longLabelsAreSanitizedAndEllipsizedAtTheProtocolLimit() {
        assertEquals(
            "abcdefghijklmnopqrstu...",
            NavProjection.sanitizeLabel("abcdefghijklmnopqrstuvwxyz")
        )
        assertEquals(
            "abc",
            NavProjection.sanitizeLabel("abc|;")
        )
    }

    @Test
    fun projectionAnchorsCurrentLocationAndKeepsNorthAhead() {
        val route = NavigationRoute(
            points = listOf(
                GeoPoint(0.0, 0.0),
                GeoPoint(0.001, 0.0),
                GeoPoint(0.002, 0.0)
            ),
            steps = emptyList()
        )

        val pixels = NavProjection.projectRoute(route.points.first(), 0f, route)

        assertEquals(PixelPoint(120, 185), pixels.first())
        assertTrue(pixels.last().y < 185)
    }

    @Test
    fun projectionRotatesRouteToFollowTheCurrentHeading() {
        val route = NavigationRoute(
            points = listOf(
                GeoPoint(0.0, 0.0),
                GeoPoint(0.0, 0.001),
                GeoPoint(0.0, 0.002)
            ),
            steps = emptyList()
        )

        val pixels = NavProjection.projectRoute(route.points.first(), 90f, route)

        assertEquals(PixelPoint(120, 185), pixels.first())
        assertTrue(pixels.last().y < 185)
    }

    @Test
    fun projectsSideRoadStubsAndDecluttersOnlyNearbySimilarAngles() {
        val north = northPoint(100.0)
        val route = NavigationRoute(
            points = listOf(northPoint(0.0), northPoint(500.0)),
            steps = emptyList(),
            sideRoads = listOf(
                RouteSideRoad(north.latitude, north.longitude, 90f),
                RouteSideRoad(north.latitude, north.longitude, 90f),
                RouteSideRoad(north.latitude, north.longitude, 180f)
            )
        )

        val stubs = NavProjection.projectSideRoadStubs(
            northPoint(0.0),
            0f,
            route
        )
        val payload = NavProjection.buildPayload(northPoint(0.0), 0f, route)

        assertEquals(2, stubs.size)
        assertEquals(listOf(90, 180), stubs.map(ScreenSideRoadStub::angle))
        assertTrue(stubs.all { it.x in 20..220 && it.y in 75..215 })
        assertEquals(2, payload.split('|', limit = 5)[4].split(';').size)
    }

    @Test
    fun shallowForkStubIsNudgedOutwardAndAlignedStubIsDropped() {
        val junction = northPoint(100.0)
        val route = NavigationRoute(
            points = listOf(northPoint(0.0), northPoint(500.0)),
            steps = emptyList(),
            sideRoads = listOf(
                RouteSideRoad(junction.latitude, junction.longitude, 15f),
                RouteSideRoad(junction.latitude, junction.longitude, 4f)
            )
        )

        val stubs = NavProjection.projectSideRoadStubs(northPoint(0.0), 0f, route)

        assertEquals(listOf(29), stubs.map(ScreenSideRoadStub::angle))
    }

    @Test
    fun slightManeuverModifiersHaveDistinctArrowCodes() {
        val points = listOf(northPoint(0.0), northPoint(500.0))
        val cases = listOf(
            Triple("off ramp", "slight left", "SL"),
            Triple("fork", "slight right", "SR"),
            Triple("on ramp", "sharp left", "L"),
            Triple("merge", "sharp right", "R"),
            Triple("turn", "left", "L"),
            Triple("end of road", "right", "R"),
            Triple("new name", "slight left", "SL"),
            Triple("continue", "slight right", "SR"),
            Triple("turn", "uturn", "U")
        )

        cases.forEach { (type, modifier, expectedArrow) ->
            val route = NavigationRoute(
                points = points,
                steps = listOf(
                    RouteStep(type, modifier, points.last(), 500.0, 1)
                )
            )

            assertEquals(
                expectedArrow,
                NavProjection.upcomingInstruction(points.first(), route).arrow
            )
        }
    }

    @Test
    fun packetStaysWithinPointAndByteLimits() {
        val routePoints = (0..60).map { index ->
            GeoPoint(
                latitude = index * 0.00003 + if (index % 2 == 0) 0.0 else 0.00002,
                longitude = index * 0.00001
            )
        }
        val route = NavigationRoute(routePoints, emptyList())
        val payload = NavProjection.buildPayload(routePoints.first(), 0f, route)
        val fields = payload.split('|', limit = 5)

        assertTrue(payload.toByteArray(Charsets.UTF_8).size <= 320)
        assertEquals(5, fields.size)
        assertTrue(
            fields[0] in listOf(
                "S", "L", "R", "SL", "SR", "U", "F",
                "O1", "O2", "O3", "O4", "O5", "O6"
            )
        )
        assertTrue(fields[1].isNotBlank())
        val points = fields[2].split(';')
        assertTrue(points.size <= 20)
        points.forEach { encoded ->
            val coordinates = encoded.split(',')
            assertEquals(2, coordinates.size)
            assertTrue(coordinates[0].toInt() in 0..240)
            assertTrue(coordinates[1].toInt() in 0..240)
        }
    }

    @Test
    fun simulatorInterpolatesPositionAndLooksAheadAcrossTurns() {
        val route = listOf(
            GeoPoint(0.0, 0.0),
            GeoPoint(0.001, 0.0),
            GeoPoint(0.001, 0.001)
        )

        val first = NavProjection.positionAtProgress(route, 0.25f)
        val next = NavProjection.positionAtProgress(route, 0.26f)
        val beforeCorner = NavProjection.positionAtProgress(route, 0.47f)
        val atCorner = NavProjection.positionAtProgress(route, 0.50f)

        assertNotEquals(first.location, next.location)
        assertTrue(
            kotlin.math.abs(
                NavProjection.shortestAngleDelta(
                    beforeCorner.bearingDegrees,
                    atCorner.bearingDegrees
                )
            ) < 90f
        )
    }

    @Test
    fun bearingSmoothingUsesShortestPathAcrossNorth() {
        assertEquals(1f, NavProjection.shortestAngleDelta(359f, 0f), 0.001f)
        assertEquals(-1f, NavProjection.shortestAngleDelta(0f, 359f), 0.001f)
    }

    @Test
    fun routePayloadSmootherDampsOneFrameGeometryJumps() {
        val firstRoute = NavigationRoute(
            listOf(
                GeoPoint(0.0, 0.0),
                GeoPoint(0.001, 0.0),
                GeoPoint(0.001, 0.001)
            ),
            emptyList()
        )
        val changedRoute = firstRoute.copy(
            points = listOf(
                GeoPoint(0.0, 0.0),
                GeoPoint(0.001, 0.0),
                GeoPoint(0.001, 0.0025)
            )
        )
        val smoother = NavProjection.RoutePayloadSmoother()
        val firstPoints = payloadPoints(
            smoother.buildPayload(firstRoute.points.first(), 0f, firstRoute)
        )
        val stablePoints = payloadPoints(
            smoother.buildPayload(changedRoute.points.first(), 0f, changedRoute)
        )
        val rawPoints = payloadPoints(
            NavProjection.buildPayload(changedRoute.points.first(), 0f, changedRoute)
        )

        assertEquals(20, stablePoints.size)
        assertTrue(
            pixelDistance(stablePoints.last(), firstPoints.last()) <
                pixelDistance(rawPoints.last(), firstPoints.last())
        )
    }

    @Test
    fun lookaheadZoomInterpolatesAndRespondsToCloselySpacedTurns() {
        val origin = northPoint(0.0)
        val route = NavigationRoute(
            points = listOf(origin, northPoint(185.0), northPoint(500.0)),
            steps = listOf(
                RouteStep("turn", "left", northPoint(185.0), 0.0, 1)
            )
        )
        val closeTurns = route.copy(
            points = listOf(origin, northPoint(300.0), northPoint(350.0), northPoint(600.0)),
            steps = listOf(
                RouteStep("turn", "left", northPoint(300.0), 0.0, 1),
                RouteStep("turn", "right", northPoint(350.0), 0.0, 2)
            )
        )

        assertEquals(
            202.0,
            NavProjection.desiredLookaheadRadiusMeters(origin, route),
            1.0
        )
        assertEquals(
            100.0,
            NavProjection.desiredLookaheadRadiusMeters(origin, closeTurns),
            0.0
        )
        assertEquals(
            280.0,
            NavProjection.desiredLookaheadRadiusMeters(
                origin,
                NavigationRoute(listOf(origin, northPoint(600.0)), emptyList())
            ),
            0.0
        )
    }

    @Test
    fun roundaboutExitCodeIsIncludedInCompactPayload() {
        val points = listOf(northPoint(0.0), northPoint(100.0), northPoint(200.0))
        val route = NavigationRoute(
            points = points,
            steps = listOf(
                RouteStep("rotary", "", points[1], 0.0, 1, exit = 6)
            )
        )

        val payload = NavProjection.buildPayload(points.first(), 0f, route)

        assertTrue(payload.startsWith("O6|"))
        assertTrue(payload.toByteArray(Charsets.UTF_8).size <= 320)
        assertTrue(payload.split('|', limit = 5)[2].split(';').size <= 20)
    }

    @Test
    fun payloadSanitizesAndBoundsPlaceLabels() {
        val routePoints = (0..60).map { eastPoint(it * 8.0) }
        val route = NavigationRoute(routePoints, emptyList())
        val payload = NavProjection.buildPayload(
            routePoints.first(),
            0f,
            route,
            label = "Near|Old;Town"
        )
        val fields = payload.split('|', limit = 5)

        assertEquals("NearOldTown", fields[3])
        assertTrue(payload.toByteArray(Charsets.UTF_8).size <= 320)
        assertEquals(
            24,
            NavProjection.sanitizeLabel("abcdefghijklmnopqrstuvwxy").length
        )
    }

    @Test
    fun arrivalPayloadHasNoRoutePointsAndUsesDestinationLabel() {
        val route = NavigationRoute(
            listOf(northPoint(0.0), northPoint(100.0)),
            emptyList()
        )
        val payload = NavProjection.RoutePayloadSmoother().buildPayload(
            currentLocation = route.points.last(),
            bearingDegrees = 0f,
            route = route,
            arrivalLabel = "Kochi Airport"
        )

        assertEquals("F|0 m||Kochi Airport|", payload)
        assertTrue(payload.toByteArray(Charsets.UTF_8).size <= 320)
    }

    @Test
    fun unicodeLabelsAreTrimmedWithoutBreakingThePacketByteLimit() {
        val points = (0..60).map { eastPoint(it * 8.0) }
        val route = NavigationRoute(
            points,
            emptyList(),
            sideRoads = (0..5).map { angle ->
                RouteSideRoad(
                    points.first().latitude,
                    points.first().longitude,
                    angle * 60f
                )
            }
        )
        val payload = NavProjection.buildPayload(
            points.first(),
            0f,
            route,
            label = "🏁".repeat(24)
        )

        assertTrue(payload.toByteArray(Charsets.UTF_8).size <= 320)
        assertEquals(5, payload.split('|', limit = 5).size)
        assertTrue(payload.split('|', limit = 5)[4].split(';').size <= 6)
    }

    @Test
    fun simplificationRetainsUpcomingManeuverVertex() {
        val points = (0..24).map { northPoint(it * 5.0) }
        val route = NavigationRoute(
            points = points,
            steps = listOf(
                RouteStep("turn", "right", points[10], 0.0, 10)
            )
        )

        val projected = NavProjection.projectRoute(points.first(), 0f, route)

        assertTrue(projected.size <= 20)
        assertTrue(projected.contains(PixelPoint(120, 130)))
    }

    @Test
    fun smallerLookaheadUsesLargerDirectProjectionScale() {
        val north50 = northPoint(50.0)
        val points = listOf(
            northPoint(0.0),
            north50,
            GeoPoint(north50.latitude, eastPoint(50.0).longitude)
        )
        val closeTurnRoute = NavigationRoute(
            points,
            listOf(RouteStep("turn", "left", points[1], 0.0, 1))
        )
        val openRoadRoute = NavigationRoute(points, emptyList())

        val closeTurnPixels =
            NavProjection.projectRoute(points.first(), 0f, closeTurnRoute)
        val openRoadPixels =
            NavProjection.projectRoute(points.first(), 0f, openRoadRoute)

        assertTrue(closeTurnPixels.contains(PixelPoint(120, 130)))
        assertTrue(openRoadPixels.contains(PixelPoint(120, 165)))
    }

    @Test
    fun projectedRouteClipsAtViewportAndStopsAtFirstExit() {
        val route = NavigationRoute(
            points = listOf(eastPoint(0.0), eastPoint(1_000.0)),
            steps = emptyList()
        )

        val projected = NavProjection.projectRoute(route.points.first(), 0f, route)

        assertTrue(projected.all { it.x in 15..225 && it.y in 68..225 })
        assertEquals(PixelPoint(225, 185), projected.last())
    }

    @Test
    fun nextTurnDistanceIsMeasuredFromCurrentRouteProgress() {
        val points = (0..4).map { northPoint(it * 100.0) }
        val route = NavigationRoute(
            points = points,
            steps = listOf(
                RouteStep("turn", "right", points[3], 0.0, 3)
            )
        )
        val interpolatedLocation = northPoint(125.0)
        val simulatedLocation = NavProjection.positionAtProgress(
            points,
            125.0f / 400.0f
        ).location

        assertEquals(
            175.0,
            NavProjection.distanceToNextTurnMeters(interpolatedLocation, route)!!,
            0.1
        )
        assertEquals(
            175.0,
            NavProjection.distanceToNextTurnMeters(simulatedLocation, route)!!,
            0.1
        )
    }

    @Test
    fun routeMatcherUsesForwardWindowAndFallsBackWhenFarFromIt() {
        val points = (0..60).map { northPoint(it * 10.0) }
        val route = NavigationRoute(points, emptyList())
        val matcher = NavProjection.RouteProgressMatcher()

        assertEquals(0, matcher.match(points[0], route)?.routeIndex)
        val farAheadMatch = matcher.match(points[40], route)

        assertTrue(farAheadMatch != null)
        assertTrue(farAheadMatch!!.routeIndex in 38..40)
        assertEquals(farAheadMatch.routeIndex, matcher.lastMatchedRouteIndex)
        matcher.reset()
        assertEquals(0, matcher.lastMatchedRouteIndex)
    }

    private fun payloadPoints(payload: String): List<PixelPoint> =
        payload.split('|', limit = 4)[2].split(';').map { encoded ->
            val (x, y) = encoded.split(',').map(String::toInt)
            PixelPoint(x, y)
        }

    private fun northPoint(distanceMeters: Double): GeoPoint =
        GeoPoint(Math.toDegrees(distanceMeters / 6_371_000.0), 0.0)

    private fun eastPoint(distanceMeters: Double): GeoPoint =
        GeoPoint(0.0, Math.toDegrees(distanceMeters / 6_371_000.0))

    private fun pixelDistance(first: PixelPoint, second: PixelPoint): Double =
        kotlin.math.hypot(
            (first.x - second.x).toDouble(),
            (first.y - second.y).toDouble()
        )
}
