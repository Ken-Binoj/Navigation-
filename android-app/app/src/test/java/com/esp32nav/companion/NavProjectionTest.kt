package com.esp32nav.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.ObjectOutputStream

class NavProjectionTest {
    @Test
    fun navigationMetaUsesTheBackwardCompatibleSixthField() {
        val meta = NavProjection.formatMeta(
            progressPct = 62,
            remainingDistanceText = "23 km",
            etaText = "4:25 PM",
            rainLockEnabled = false,
            progressRingEnabled = true,
            rerouting = false
        )
        val payload = NavProjection.appendMeta(
            "S|180 m|120,185;120,130|Nedumbassery|",
            meta
        )

        assertEquals("62,23 km,4:25 PM,R0P1A0", meta)
        assertEquals(6, payload.split('|', limit = 6).size)
        assertTrue(payload.toByteArray(Charsets.UTF_8).size <= 380)
        assertEquals(
            "850 m",
            NavProjection.formatRemainingTripDistance(850.0)
        )
        assertEquals(
            "F|0 m||Kochi Airport|",
            NavProjection.appendMeta("F|0 m||Kochi Airport|", meta)
        )
    }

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
    fun sideRoadAngleUsesWorldBearingAndClampsOnlyAcrossRoad() {
        val route = NavigationRoute(
            points = listOf(GeoPoint(0.0, 0.0), eastPoint(500.0)),
            steps = emptyList(),
            sideRoads = listOf(
                RouteSideRoad(
                    latitude = 0.0,
                    longitude = eastPoint(100.0).longitude,
                    relativeAngle = 10f,
                    compassBearing = 85f
                )
            )
        )

        val stubs = NavProjection.projectSideRoadStubs(
            currentLocation = GeoPoint(0.0, 0.0),
            bearingDegrees = 0f,
            route = route
        )

        assertEquals(listOf(85), stubs.map(ScreenSideRoadStub::angle))
    }

    @Test
    fun dropsSideRoadsWithInvalidCompassBearings() {
        val junction = northPoint(100.0)
        val route = NavigationRoute(
            points = listOf(northPoint(0.0), northPoint(500.0)),
            steps = emptyList(),
            sideRoads = listOf(
                RouteSideRoad(
                    latitude = junction.latitude,
                    longitude = junction.longitude,
                    relativeAngle = Float.NaN,
                    compassBearing = Float.NaN
                )
            )
        )

        assertTrue(
            NavProjection.projectSideRoadStubs(
                currentLocation = northPoint(0.0),
                bearingDegrees = 0f,
                route = route
            ).isEmpty()
        )
    }

    @Test
    fun stubAnglesStayFixedToTheirWorldCompassBearing() {
        val junction = northPoint(100.0)
        val routePoints = listOf(northPoint(0.0), northPoint(500.0))

        fun projectedAngle(relativeAngle: Float, compassBearing: Float): Int =
            NavProjection.projectSideRoadStubs(
                currentLocation = northPoint(0.0),
                bearingDegrees = 0f,
                route = NavigationRoute(
                    points = routePoints,
                    steps = emptyList(),
                    sideRoads = listOf(
                        RouteSideRoad(
                            latitude = junction.latitude,
                            longitude = junction.longitude,
                            relativeAngle = relativeAngle,
                            compassBearing = compassBearing,
                        )
                    )
                )
            ).single().angle

        assertEquals(230, projectedAngle(relativeAngle = 3f, compassBearing = 230f))
        assertEquals(130, projectedAngle(relativeAngle = -3f, compassBearing = 130f))
        assertEquals(300, projectedAngle(relativeAngle = 40f, compassBearing = 300f))
    }

    @Test
    fun payloadSmootherGlidesStubPositionAndAngleBetweenFrames() {
        val junction = northPoint(100.0)
        val route = NavigationRoute(
            points = listOf(northPoint(0.0), northPoint(500.0)),
            steps = emptyList(),
            sideRoads = listOf(
                RouteSideRoad(
                    latitude = junction.latitude,
                    longitude = junction.longitude,
                    relativeAngle = 30f,
                    compassBearing = 30f,
                    id = 7
                )
            )
        )
        val smoother = NavProjection.RoutePayloadSmoother()

        val firstAngle = stubAngle(
            smoother.buildPayload(northPoint(0.0), 0f, route)
        )
        val secondAngle = stubAngle(
            smoother.buildPayload(northPoint(0.0), 20f, route)
        )
        assertEquals(30, firstAngle)
        assertEquals(26, secondAngle)

        val positionSmoother = NavProjection.RoutePayloadSmoother()
        val firstY = stubY(positionSmoother.buildPayload(northPoint(0.0), 0f, route))
        val secondY = stubY(positionSmoother.buildPayload(northPoint(10.0), 0f, route))
        assertTrue(kotlin.math.abs(secondY - firstY) <= 2)
    }

    @Test
    fun payloadSmootherClearsStubStateWhenRouteChanges() {
        val junction = northPoint(100.0)
        val firstRoute = NavigationRoute(
            points = listOf(northPoint(0.0), northPoint(500.0)),
            steps = emptyList(),
            sideRoads = listOf(
                RouteSideRoad(
                    junction.latitude,
                    junction.longitude,
                    relativeAngle = 30f,
                    compassBearing = 30f,
                    id = 0
                )
            )
        )
        val secondRoute = firstRoute.copy(
            sideRoads = listOf(
                RouteSideRoad(
                    junction.latitude,
                    junction.longitude,
                    relativeAngle = -160f,
                    compassBearing = 200f,
                    id = 0
                )
            )
        )
        val smoother = NavProjection.RoutePayloadSmoother()

        smoother.buildPayload(northPoint(0.0), 0f, firstRoute)
        val angleAfterRouteChange = stubAngle(
            smoother.buildPayload(northPoint(0.0), 0f, secondRoute)
        )

        assertEquals(200, angleAfterRouteChange)
    }

    @Test
    fun shallowForkStubsKeepTheirTrueRelativeAngles() {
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

        assertEquals(listOf(15), stubs.map(ScreenSideRoadStub::angle))
    }

    private fun stubAngle(payload: String): Int =
        payload.split('|', limit = 5)[4].substringAfterLast(',').toInt()

    private fun stubY(payload: String): Int =
        payload.split('|', limit = 5)[4].substringBefore(';').split(',')[1].toInt()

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

    @Test
    fun routeMatcherNeverMovesItsStoredProgressBackward() {
        val points = (0..30).map { northPoint(it * 10.0) }
        val route = NavigationRoute(points, emptyList())
        val matcher = NavProjection.RouteProgressMatcher()

        matcher.match(northPoint(100.0), route)
        val firstMatchedIndex = matcher.lastMatchedRouteIndex
        matcher.match(northPoint(90.0), route)

        assertEquals(100.0, matcher.lastMatchedRouteDistanceMeters, 0.5)
        assertEquals(firstMatchedIndex, matcher.lastMatchedRouteIndex)
    }

    @Test
    fun routeMatcherPrefersTheNearbyOutboundLegOverAParallelReturnLeg() {
        val points = listOf(
            routePoint(0.0, 0.0),
            routePoint(100.0, 0.0),
            routePoint(200.0, 0.0),
            routePoint(200.0, 10.0),
            routePoint(100.0, 10.0),
            routePoint(0.0, 10.0)
        )
        val matcher = NavProjection.RouteProgressMatcher()
        val route = NavigationRoute(points, emptyList())

        assertEquals(0, matcher.match(points.first(), route)?.routeIndex)
        val match = matcher.match(routePoint(150.0, 10.0), route)

        assertEquals(0, match?.routeIndex)
        assertEquals(100.0, matcher.lastMatchedRouteDistanceMeters, 1.0)
    }

    @Test
    fun remainingRouteDistanceFollowsThePolylineInsteadOfTheDirectLine() {
        val route = NavigationRoute(
            points = listOf(
                routePoint(0.0, 0.0),
                routePoint(100.0, 0.0),
                routePoint(100.0, 100.0),
                routePoint(0.0, 100.0)
            ),
            steps = emptyList()
        )

        val remaining = NavProjection.remainingRouteDistanceMeters(
            currentLocation = routePoint(50.0, 0.0),
            route = route
        )
        val directDistance = NavProjection.distanceMetersBetween(
            routePoint(50.0, 0.0),
            route.points.last()
        )

        assertEquals(250.0, remaining, 1.0)
        assertTrue(directDistance < remaining)
    }

    @Test
    fun exactSimulationProgressDoesNotSnapToTheNearbyReturnLeg() {
        val route = NavigationRoute(
            points = listOf(
                routePoint(0.0, 0.0),
                routePoint(100.0, 0.0),
                routePoint(100.0, 20.0),
                routePoint(0.0, 20.0),
                routePoint(0.0, 5.0)
            ),
            steps = emptyList()
        )
        val matcher = NavProjection.RouteProgressMatcher()
        matcher.match(route.points[1], route)
        matcher.match(route.points[2], route)
        matcher.match(route.points[3], route)
        assertTrue(matcher.lastMatchedRouteDistanceMeters > 200.0)

        val instruction = NavProjection.upcomingInstruction(
            currentLocation = route.points.first(),
            route = route,
            matcher = matcher,
            routeProgressMeters = NavProjection.routeProgressMetersAtProgress(route, 0f)
        )

        assertEquals("S", instruction.arrow)
        assertTrue(
            NavProjection.remainingRouteDistanceMetersAtProgress(route, 0f) > 25.0
        )
    }

    @Test
    fun simulationArrivalRequiresAtLeast999PercentExactProgress() {
        val route = NavigationRoute(
            points = listOf(
                routePoint(0.0, 0.0),
                routePoint(100.0, 0.0),
                routePoint(100.0, 100.0),
                routePoint(0.0, 100.0)
            ),
            steps = emptyList()
        )
        val matcher = NavProjection.RouteProgressMatcher()
        matcher.match(route.points.last(), route)

        val beforeEnd = NavProjection.upcomingInstruction(
            route.points.first(),
            route,
            matcher,
            NavProjection.routeProgressMetersAtProgress(route, 0.998f)
        )
        val atEnd = NavProjection.upcomingInstruction(
            route.points.first(),
            route,
            matcher,
            NavProjection.routeProgressMetersAtProgress(route, 0.999f)
        )

        assertEquals("S", beforeEnd.arrow)
        assertEquals("F", atEnd.arrow)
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

    private fun routePoint(northMeters: Double, eastMeters: Double): GeoPoint =
        GeoPoint(
            Math.toDegrees(northMeters / 6_371_000.0),
            Math.toDegrees(eastMeters / 6_371_000.0)
        )

    private fun pixelDistance(first: PixelPoint, second: PixelPoint): Double =
        kotlin.math.hypot(
            (first.x - second.x).toDouble(),
            (first.y - second.y).toDouble()
        )
}
