package com.esp32nav.companion

import kotlin.math.atan2
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sign
import kotlin.math.sqrt
import java.util.Locale

data class NavigationInstruction(
    val arrow: String,
    val distance: String
)

data class PixelPoint(
    val x: Int,
    val y: Int
)

data class ScreenSideRoadStub(
    val x: Int,
    val y: Int,
    val angle: Int,
    val distanceMeters: Double,
    val id: Int = 0
)

data class SimulationSample(
    val location: GeoPoint,
    val bearingDegrees: Float
)

object NavProjection {
    private val ROUNDABOUT_TYPES = setOf("roundabout", "rotary", "roundabout turn")
    private const val EARTH_RADIUS_METERS = 6_371_000.0
    private const val MIN_LOOKAHEAD_METERS = 100.0
    private const val MAX_LOOKAHEAD_METERS = 280.0
    private const val ZOOM_IN_DISTANCE_METERS = 100.0
    private const val ZOOM_OUT_DISTANCE_METERS = 250.0
    private const val CLOSE_TURN_DISTANCE_METERS = 100.0
    private const val LOOKAHEAD_SMOOTHING_ALPHA = 0.15
    private const val HEADING_LOOKAHEAD_METERS = 25.0
    private const val USABLE_FORWARD_HEIGHT_PIXELS = 110.0
    private const val VIEWPORT_LEFT = 15.0
    private const val VIEWPORT_RIGHT = 225.0
    private const val VIEWPORT_TOP = 68.0
    private const val VIEWPORT_BOTTOM = 225.0
    private const val SLICE_LOOKAHEAD_MULTIPLIER = 1.15
    private const val MAX_PACKET_POINTS = 20
    private const val MAX_PACKET_BYTES = 320
    private const val MAX_EXTENDED_PACKET_BYTES = 380
    private const val MAX_LABEL_CHARACTERS = 24
    private const val MAX_SIDE_ROAD_STUBS = 6
    private const val STUB_POSITION_ALPHA = 0.45
    private const val STUB_ANGLE_ALPHA = 0.20f
    private const val MACRO_TANGENT_HALF_SPAN_PIXELS = 15.0
    private const val SIMPLIFICATION_TOLERANCE_PIXELS = 1.5
    private const val ROUTE_SMOOTHING_ALPHA = 0.24
    private const val ROUTE_RESET_DISTANCE_PIXELS = 80.0
    private const val ROUTE_MATCH_BACKTRACK_METERS = 15.0
    private const val ROUTE_MATCH_FORWARD_METERS = 100.0
    private const val ROUTE_MATCH_FALLBACK_DISTANCE_METERS = 60.0
    private const val ARRIVAL_REMAINING_METERS = 20.0
    private const val SIMULATION_ARRIVAL_PROGRESS = 0.999

    fun formatMeta(
        progressPct: Int,
        remainingDistanceText: String,
        etaText: String,
        rainLockEnabled: Boolean,
        progressRingEnabled: Boolean,
        rerouting: Boolean
    ): String {
        require(progressPct in 0..100) { "Trip progress must be between 0 and 100." }
        val remaining = remainingDistanceText.replace(',', ' ').replace('|', ' ').trim()
        val eta = etaText.replace(',', ' ').replace('|', ' ').trim()
        require(remaining.isNotEmpty() && eta.isNotEmpty()) {
            "Trip metadata requires remaining distance and ETA."
        }
        return "$progressPct,$remaining,$eta," +
            "R${if (rainLockEnabled) 1 else 0}" +
            "P${if (progressRingEnabled) 1 else 0}" +
            "A${if (rerouting) 1 else 0}"
    }

    fun appendMeta(payload: String, meta: String): String {
        if (payload.startsWith("F|")) return payload
        val packet = "$payload|$meta"
        require(packet.toByteArray(Charsets.UTF_8).size <= MAX_EXTENDED_PACKET_BYTES) {
            "Navigation payload exceeds the 380-byte BLE limit"
        }
        return packet
    }

    fun formatRemainingTripDistance(distanceMeters: Double): String {
        if (!distanceMeters.isFinite()) return "--"
        val distance = distanceMeters.coerceAtLeast(0.0)
        return if (distance < 1_000.0) {
            "${distance.roundToInt()} m"
        } else {
            "${(distance / 1_000.0).roundToInt()} km"
        }
    }

    data class RouteMatch(
        val routeIndex: Int,
        val segmentFraction: Double,
        val closestPoint: GeoPoint,
        val perpendicularDistanceMeters: Double,
        val segmentBearingDegrees: Float
    )

    private data class StubCandidate(
        val id: Int,
        val x: Double,
        val y: Double,
        val angle: Float,
        val distanceMeters: Double
    )

    private data class SmoothedStub(
        val x: Double,
        val y: Double,
        val angle: Float
    )

    class RouteProgressMatcher {
        var lastMatchedRouteIndex: Int = 0
            private set
        var lastMatchedRouteDistanceMeters: Double = 0.0
            private set

        fun match(currentLocation: GeoPoint, route: NavigationRoute): RouteMatch? {
            if (route.points.size < 2) return null
            val cumulativeDistances = cumulativeRouteDistances(route.points)
            val match = findRouteMatch(
                currentLocation,
                route.points,
                cumulativeDistances,
                (lastMatchedRouteDistanceMeters - ROUTE_MATCH_BACKTRACK_METERS)
                    .coerceAtLeast(0.0),
                min(
                    cumulativeDistances.last(),
                    lastMatchedRouteDistanceMeters + ROUTE_MATCH_FORWARD_METERS
                )
            )
            val selected = if (
                match != null &&
                match.perpendicularDistanceMeters > ROUTE_MATCH_FALLBACK_DISTANCE_METERS
            ) {
                findRouteMatch(currentLocation, route.points, 0, route.points.lastIndex)
            } else {
                match
            }
            if (selected != null) {
                val candidateDistance =
                    cumulativeDistances[selected.routeIndex] +
                        (cumulativeDistances[selected.routeIndex + 1] -
                            cumulativeDistances[selected.routeIndex]) *
                        selected.segmentFraction
                lastMatchedRouteDistanceMeters =
                    max(lastMatchedRouteDistanceMeters, candidateDistance)
                val progress = routeProgressAtDistance(
                    route.points,
                    cumulativeDistances,
                    lastMatchedRouteDistanceMeters,
                    lastMatchedRouteIndex
                )
                lastMatchedRouteIndex = progress.segmentIndex
                return RouteMatch(
                    routeIndex = progress.segmentIndex,
                    segmentFraction = progress.segmentFraction,
                    closestPoint = progress.closestPoint,
                    perpendicularDistanceMeters =
                        distanceMeters(currentLocation, progress.closestPoint),
                    segmentBearingDegrees = bearingBetween(
                        progress.closestPoint,
                        route.points[progress.segmentIndex + 1]
                    ).toFloat()
                )
            }
            return null
        }

        fun reset() {
            lastMatchedRouteIndex = 0
            lastMatchedRouteDistanceMeters = 0.0
        }
    }

    fun buildPayload(
        currentLocation: GeoPoint,
        bearingDegrees: Float,
        route: NavigationRoute,
        matcher: RouteProgressMatcher? = null,
        label: String = "",
        arrivalLabel: String? = null,
        routeProgressMeters: Double? = null
    ): String {
        if (arrivalLabel != null) {
            return encodePayload(
                NavigationInstruction("F", "0 m"),
                emptyList(),
                arrivalLabel,
                emptyList()
            )
        }
        val instruction = upcomingInstruction(
            currentLocation,
            route,
            matcher,
            routeProgressMeters
        )
        val lookaheadMeters = desiredLookaheadRadiusMeters(
            currentLocation,
            route,
            matcher,
            routeProgressMeters
        )
        val points = projectRoute(
            currentLocation,
            bearingDegrees,
            route,
            lookaheadMeters,
            matcher,
            routeProgressMeters
        ).points
        val stubs = projectSideRoadStubs(
            currentLocation,
            bearingDegrees,
            route,
            lookaheadMeters,
            points,
            routeProgressMeters
        )
        return encodePayload(instruction, points, label, stubs)
    }

    class RoutePayloadSmoother {
        private var previousPoints: List<PixelPoint>? = null
        private var smoothedLookaheadMeters: Double? = null
        private var stubRoute: NavigationRoute? = null
        private val smoothedStubState: MutableMap<Int, SmoothedStub> = mutableMapOf()
        val currentLookaheadMeters: Double?
            get() = smoothedLookaheadMeters

        fun buildPayload(
            currentLocation: GeoPoint,
            bearingDegrees: Float,
            route: NavigationRoute,
            matcher: RouteProgressMatcher? = null,
            label: String = "",
            arrivalLabel: String? = null,
            routeProgressMeters: Double? = null
        ): String {
            if (stubRoute !== route) {
                smoothedStubState.clear()
                stubRoute = route
            }
            if (arrivalLabel != null) {
                previousPoints = emptyList()
                return encodePayload(
                    NavigationInstruction("F", "0 m"),
                    emptyList(),
                    arrivalLabel,
                    emptyList()
                )
            }
            val instruction = upcomingInstruction(
                currentLocation,
                route,
                matcher,
                routeProgressMeters
            )
            val targetLookahead = desiredLookaheadRadiusMeters(
                currentLocation,
                route,
                matcher,
                routeProgressMeters
            )
            val previousLookahead = smoothedLookaheadMeters
            val currentLookahead = if (previousLookahead == null) {
                targetLookahead
            } else {
                previousLookahead +
                    (targetLookahead - previousLookahead) * LOOKAHEAD_SMOOTHING_ALPHA
            }
            smoothedLookaheadMeters = currentLookahead

            val projected = projectRoute(
                currentLocation,
                bearingDegrees,
                route,
                currentLookahead,
                matcher,
                routeProgressMeters
            )
            val stablePoints = stabilizeProjectedPoints(previousPoints, projected)
            previousPoints = stablePoints
            val stubs = projectSideRoadStubs(
                currentLocation,
                bearingDegrees,
                route,
                currentLookahead,
                stablePoints,
                routeProgressMeters,
                smoothedStubState
            )
            return encodePayload(instruction, stablePoints, label, stubs)
        }
    }

    private fun encodePayload(
        instruction: NavigationInstruction,
        points: List<PixelPoint>,
        label: String,
        sideRoadStubs: List<ScreenSideRoadStub>
    ): String {
        var payloadPoints = points
        var payloadLabel = sanitizeLabel(label)
        var payloadStubs = sideRoadStubs.take(MAX_SIDE_ROAD_STUBS)
        var payload = formatPayload(
            instruction,
            payloadPoints,
            payloadLabel,
            payloadStubs
        )
        while (payload.toByteArray(Charsets.UTF_8).size > MAX_PACKET_BYTES &&
            payloadStubs.isNotEmpty()
        ) {
            payloadStubs = payloadStubs.dropLast(1)
            payload = formatPayload(instruction, payloadPoints, payloadLabel, payloadStubs)
        }
        while (payload.toByteArray(Charsets.UTF_8).size > MAX_PACKET_BYTES &&
            payloadPoints.size > 2
        ) {
            val reduced = payloadPoints.filterIndexed { index, _ ->
                index == 0 || index == payloadPoints.lastIndex || index % 2 == 0
            }
            payloadPoints = if (reduced.size < payloadPoints.size) {
                reduced
            } else {
                listOf(payloadPoints.first(), payloadPoints.last())
            }
            payload = formatPayload(instruction, payloadPoints, payloadLabel, payloadStubs)
        }
        while (payload.toByteArray(Charsets.UTF_8).size > MAX_PACKET_BYTES &&
            payloadLabel.isNotEmpty()
        ) {
            val characterCount = payloadLabel.codePointCount(0, payloadLabel.length)
            payloadLabel = truncateCodePoints(payloadLabel, characterCount - 1)
            payload = formatPayload(instruction, payloadPoints, payloadLabel, payloadStubs)
        }
        require(payload.toByteArray(Charsets.UTF_8).size <= MAX_PACKET_BYTES) {
            "Navigation payload exceeds the 320-byte BLE limit"
        }
        return payload
    }

    fun sanitizeLabel(label: String): String {
        val sanitized = label.filterNot { it == '|' || it == ';' }
        val characterCount = sanitized.codePointCount(0, sanitized.length)
        return if (characterCount > MAX_LABEL_CHARACTERS) {
            truncateCodePoints(sanitized, MAX_LABEL_CHARACTERS - 3) + "..."
        } else {
            sanitized
        }
    }

    private fun truncateCodePoints(value: String, maximum: Int): String {
        if (maximum <= 0) return ""
        val count = value.codePointCount(0, value.length)
        if (count <= maximum) return value
        val end = value.offsetByCodePoints(0, maximum)
        return value.substring(0, end)
    }

    private fun stabilizeProjectedPoints(
        previous: List<PixelPoint>?,
        current: ProjectedRoute
    ): List<PixelPoint> {
        if (current.points.size < 2) return current.points
        val resampledCurrent = resamplePoints(current.points, MAX_PACKET_POINTS)
        val pinnedPoints = current.pinnedIndices.map(current.points::get)
        if (previous == null || previous.size < 2) {
            return restorePinnedPoints(resampledCurrent, pinnedPoints)
        }

        val resampledPrevious = resamplePoints(previous, MAX_PACKET_POINTS)
        val previousEnd = resampledPrevious.last()
        val currentEnd = resampledCurrent.last()
        if (pixelDistance(previousEnd, currentEnd) > ROUTE_RESET_DISTANCE_PIXELS) {
            return restorePinnedPoints(resampledCurrent, pinnedPoints)
        }

        val smoothed = resampledCurrent.mapIndexed { index, target ->
            if (index == 0) {
                target
            } else {
                val old = resampledPrevious[index]
                PixelPoint(
                    x = (old.x + (target.x - old.x) * ROUTE_SMOOTHING_ALPHA)
                        .roundToInt().coerceIn(0, 240),
                    y = (old.y + (target.y - old.y) * ROUTE_SMOOTHING_ALPHA)
                        .roundToInt().coerceIn(0, 240)
                )
            }
        }
        return restorePinnedPoints(smoothed, pinnedPoints)
    }

    private fun restorePinnedPoints(
        points: List<PixelPoint>,
        pinnedPoints: List<PixelPoint>
    ): List<PixelPoint> {
        if (points.size < 3 || pinnedPoints.isEmpty()) return points
        val result = points.toMutableList()
        val usedIndices = mutableSetOf(0, result.lastIndex)
        for (pinned in pinnedPoints) {
            val closestIndex = result.indices
                .filterNot(usedIndices::contains)
                .minByOrNull { pixelDistance(result[it], pinned) }
                ?: break
            result[closestIndex] = pinned
            usedIndices += closestIndex
        }
        return result
    }

    private fun resamplePoints(points: List<PixelPoint>, count: Int): List<PixelPoint> {
        if (points.size <= 1) return points
        val segmentLengths = points.zipWithNext { first, second ->
            pixelDistance(first, second)
        }
        val totalLength = segmentLengths.sum()
        if (totalLength == 0.0) return List(count) { points.first() }

        return List(count) { sampleIndex ->
            if (sampleIndex == 0) return@List points.first()
            if (sampleIndex == count - 1) return@List points.last()
            val targetLength = totalLength * sampleIndex / (count - 1)
            var traversed = 0.0
            for (segmentIndex in segmentLengths.indices) {
                val length = segmentLengths[segmentIndex]
                if (targetLength <= traversed + length ||
                    segmentIndex == segmentLengths.lastIndex
                ) {
                    val fraction = if (length == 0.0) 0.0 else
                        ((targetLength - traversed) / length).coerceIn(0.0, 1.0)
                    val start = points[segmentIndex]
                    val end = points[segmentIndex + 1]
                    return@List PixelPoint(
                        x = (start.x + (end.x - start.x) * fraction).roundToInt(),
                        y = (start.y + (end.y - start.y) * fraction).roundToInt()
                    )
                }
                traversed += length
            }
            points.last()
        }
    }

    private fun pixelDistance(first: PixelPoint, second: PixelPoint): Double =
        hypot((second.x - first.x).toDouble(), (second.y - first.y).toDouble())

    fun upcomingInstruction(
        currentLocation: GeoPoint,
        route: NavigationRoute,
        matcher: RouteProgressMatcher? = null,
        routeProgressMeters: Double? = null
    ): NavigationInstruction {
        if (route.points.isEmpty()) return NavigationInstruction("S", "--")

        val progress = closestRouteProgress(
            currentLocation,
            route.points,
            matcher,
            routeProgressMeters
        )
        val upcoming = route.steps.firstOrNull {
            it.type != "depart" && it.routePointIndex > progress.segmentIndex
        }
        val distanceToEnd = remainingDistance(progress, route.points, route.points.lastIndex)
        if (upcoming == null) {
            return if (
                hasReachedRouteEnd(route, distanceToEnd, routeProgressMeters)
            ) {
                NavigationInstruction("F", "0 m")
            } else {
                NavigationInstruction("S", formatDistance(distanceToEnd))
            }
        }

        val distanceToManeuver =
            remainingDistance(progress, route.points, upcoming.routePointIndex)
        if (upcoming.type == "arrive") {
            return if (
                hasReachedRouteEnd(route, distanceToEnd, routeProgressMeters)
            ) {
                NavigationInstruction("F", "0 m")
            } else {
                NavigationInstruction("S", formatDistance(distanceToEnd))
            }
        }
        return NavigationInstruction(
            arrow = maneuverCode(upcoming.type, upcoming.modifier, upcoming.exit),
            distance = formatDistance(distanceToManeuver)
        )
    }

    private fun hasReachedRouteEnd(
        route: NavigationRoute,
        remainingRouteMeters: Double,
        routeProgressMeters: Double?
    ): Boolean {
        if (routeProgressMeters != null) {
            val totalRouteMeters = route.points.zipWithNext(::distanceMeters).sum()
            return totalRouteMeters > 0.0 &&
                routeProgressMeters >= totalRouteMeters * SIMULATION_ARRIVAL_PROGRESS
        }
        return remainingRouteMeters <= ARRIVAL_REMAINING_METERS
    }

    fun projectRoute(
        currentLocation: GeoPoint,
        bearingDegrees: Float,
        route: NavigationRoute,
        matcher: RouteProgressMatcher? = null,
        routeProgressMeters: Double? = null
    ): List<PixelPoint> =
        projectRoute(
            currentLocation,
            bearingDegrees,
            route,
            desiredLookaheadRadiusMeters(
                currentLocation,
                route,
                matcher,
                routeProgressMeters
            ),
            matcher,
            routeProgressMeters
        ).points

    fun projectSideRoadStubs(
        currentLocation: GeoPoint,
        bearingDegrees: Float,
        route: NavigationRoute,
        matcher: RouteProgressMatcher? = null,
        routeProgressMeters: Double? = null
    ): List<ScreenSideRoadStub> = projectSideRoadStubs(
        currentLocation,
        bearingDegrees,
        route,
        desiredLookaheadRadiusMeters(
            currentLocation,
            route,
            matcher,
            routeProgressMeters
        ),
        projectRoute(
            currentLocation,
            bearingDegrees,
            route,
            matcher,
            routeProgressMeters
        ),
        routeProgressMeters
    )

    private fun projectSideRoadStubs(
        currentLocation: GeoPoint,
        bearingDegrees: Float,
        route: NavigationRoute,
        lookaheadRadiusMeters: Double,
        renderedRoutePoints: List<PixelPoint>,
        routeProgressMeters: Double? = null,
        smoothedStubState: MutableMap<Int, SmoothedStub>? = null
    ): List<ScreenSideRoadStub> {
        if (route.sideRoads.isEmpty()) return emptyList()
        val renderedCurve = sampleRoundedRouteCurve(renderedRoutePoints)
        if (renderedCurve.size < 2) return emptyList()
        val pixelsPerMeter =
            USABLE_FORWARD_HEIGHT_PIXELS / lookaheadRadiusMeters.coerceAtLeast(1.0)
        val bearingRadians = Math.toRadians(bearingDegrees.toDouble())
        val candidates = route.sideRoads.mapNotNull { sideRoad ->
            if (!sideRoad.latitude.isFinite() || !sideRoad.longitude.isFinite() ||
                !sideRoad.relativeAngle.isFinite() || !sideRoad.compassBearing.isFinite()
            ) {
                return@mapNotNull null
            }
            val roadPoint = GeoPoint(sideRoad.latitude, sideRoad.longitude)
            val (east, north) = localMeters(currentLocation, roadPoint)
            val rightMeters = east * cos(bearingRadians) - north * sin(bearingRadians)
            val forwardMeters = east * sin(bearingRadians) + north * cos(bearingRadians)
            val projectedX = 120.0 + rightMeters * pixelsPerMeter
            val projectedY = 185.0 - forwardMeters * pixelsPerMeter
            if (projectedX !in 20.0..220.0 || projectedY !in 75.0..215.0) {
                return@mapNotNull null
            }
            val snapped = closestPointOnCurve(
                ScreenCoordinate(projectedX, projectedY),
                renderedCurve
            ) ?: return@mapNotNull null
            if (hypot(projectedX - snapped.point.x, projectedY - snapped.point.y) > 45.0) {
                return@mapNotNull null
            }
            val macroRoadAngle = macroRoadAngleAt(
                renderedCurve,
                snapped.distanceAlongCurve,
                snapped.routeAngle
            )
            val baseAngle = normalizeBearing(sideRoad.compassBearing - bearingDegrees)
            val diff = normalizeSignedAngle(baseAngle - macroRoadAngle)
            val relativeSign = sign(sideRoad.relativeAngle)
            val screenAngle = if (
                (relativeSign > 0f && diff < 0f) ||
                (relativeSign < 0f && diff > 0f)
            ) {
                normalizeBearing(
                    macroRoadAngle +
                        relativeSign * max(12f, abs(sideRoad.relativeAngle))
                )
            } else {
                baseAngle
            }
            val x = snapped.point.x
            val y = snapped.point.y
            if (x !in 20.0..220.0 || y !in 75.0..215.0) return@mapNotNull null
            StubCandidate(
                id = sideRoad.id,
                x = x,
                y = y,
                angle = screenAngle,
                distanceMeters = distanceMeters(currentLocation, roadPoint)
            )
        }.sortedBy(StubCandidate::distanceMeters)

        val visible = mutableListOf<ScreenSideRoadStub>()
        val visibleCandidates = mutableListOf<StubCandidate>()
        for (candidate in candidates) {
            val overlapsSameDirection = visible.any { kept ->
                pixelDistance(
                    PixelPoint(candidate.x.roundToInt(), candidate.y.roundToInt()),
                    PixelPoint(kept.x, kept.y)
                ) < 12.0 && angularDifference(
                    normalizeBearing(candidate.angle).roundToInt() % 360,
                    kept.angle
                ) <= 45
            }
            if (!overlapsSameDirection) {
                visibleCandidates += candidate
                visible += ScreenSideRoadStub(
                    x = candidate.x.roundToInt(),
                    y = candidate.y.roundToInt(),
                    angle = normalizeBearing(candidate.angle).roundToInt() % 360,
                    distanceMeters = candidate.distanceMeters,
                    id = candidate.id
                )
            }
            if (visibleCandidates.size == MAX_SIDE_ROAD_STUBS) break
        }
        if (smoothedStubState == null) return visible

        val visibleIds = visibleCandidates.mapTo(mutableSetOf(), StubCandidate::id)
        smoothedStubState.keys.retainAll(visibleIds)
        return visibleCandidates.map { candidate ->
            val previous = smoothedStubState[candidate.id]
            val state = if (previous == null) {
                SmoothedStub(candidate.x, candidate.y, normalizeBearing(candidate.angle))
            } else {
                SmoothedStub(
                    x = previous.x + (candidate.x - previous.x) * STUB_POSITION_ALPHA,
                    y = previous.y + (candidate.y - previous.y) * STUB_POSITION_ALPHA,
                    angle = normalizeBearing(
                        previous.angle +
                            shortestAngleDelta(previous.angle, candidate.angle) *
                            STUB_ANGLE_ALPHA
                    )
                )
            }
            smoothedStubState[candidate.id] = state
            ScreenSideRoadStub(
                x = state.x.roundToInt(),
                y = state.y.roundToInt(),
                angle = state.angle.roundToInt() % 360,
                distanceMeters = candidate.distanceMeters,
                id = candidate.id
            )
        }
    }

    private fun sampleRoundedRouteCurve(points: List<PixelPoint>): List<ScreenCoordinate> {
        if (points.size < 2) return emptyList()
        if (points.size == 2) {
            return listOf(
                ScreenCoordinate(points[0].x.toDouble(), points[0].y.toDouble()),
                ScreenCoordinate(points[1].x.toDouble(), points[1].y.toDouble())
            )
        }

        val curve = mutableListOf(
            ScreenCoordinate(points.first().x.toDouble(), points.first().y.toDouble())
        )
        var current = curve.first()
        for (index in 1 until points.lastIndex) {
            val previous = points[index - 1]
            val vertex = points[index]
            val next = points[index + 1]
            val firstDistance = pixelDistance(previous, vertex)
            val secondDistance = pixelDistance(vertex, next)
            if (firstDistance == 0.0 || secondDistance == 0.0) {
                curve += ScreenCoordinate(vertex.x.toDouble(), vertex.y.toDouble())
                current = curve.last()
                continue
            }
            val radius = minOf(0.28 * firstDistance, 0.28 * secondDistance, 14.0)
            val before = ScreenCoordinate(
                vertex.x + (previous.x - vertex.x) * radius / firstDistance,
                vertex.y + (previous.y - vertex.y) * radius / firstDistance
            )
            val after = ScreenCoordinate(
                vertex.x + (next.x - vertex.x) * radius / secondDistance,
                vertex.y + (next.y - vertex.y) * radius / secondDistance
            )
            if (hypot(current.x - before.x, current.y - before.y) > 0.0) {
                curve += before
            }
            repeat(8) { step ->
                val t = (step + 1) / 8.0
                val inverseT = 1.0 - t
                curve += ScreenCoordinate(
                    inverseT * inverseT * before.x +
                        2.0 * inverseT * t * vertex.x + t * t * after.x,
                    inverseT * inverseT * before.y +
                        2.0 * inverseT * t * vertex.y + t * t * after.y
                )
            }
            current = after
        }
        val last = points.last()
        curve += ScreenCoordinate(last.x.toDouble(), last.y.toDouble())
        return curve
    }

    private fun closestPointOnCurve(
        target: ScreenCoordinate,
        curve: List<ScreenCoordinate>
    ): CurveSnap? {
        var closest: CurveSnap? = null
        var closestDistance = Double.POSITIVE_INFINITY
        var distanceBeforeSegment = 0.0
        for (index in 1 until curve.size) {
            val start = curve[index - 1]
            val end = curve[index]
            val deltaX = end.x - start.x
            val deltaY = end.y - start.y
            val segmentLengthSquared = deltaX * deltaX + deltaY * deltaY
            if (segmentLengthSquared == 0.0) continue
            val segmentLength = sqrt(segmentLengthSquared)
            val fraction = (
                ((target.x - start.x) * deltaX + (target.y - start.y) * deltaY) /
                    segmentLengthSquared
                ).coerceIn(0.0, 1.0)
            val point = ScreenCoordinate(
                start.x + deltaX * fraction,
                start.y + deltaY * fraction
            )
            val distance = hypot(target.x - point.x, target.y - point.y)
            if (distance < closestDistance) {
                closestDistance = distance
                closest = CurveSnap(
                    point = point,
                    routeAngle = normalizeBearing(
                        Math.toDegrees(atan2(deltaX, -deltaY)).toFloat()
                    ),
                    distanceAlongCurve = distanceBeforeSegment + segmentLength * fraction
                )
            }
            distanceBeforeSegment += segmentLength
        }
        return closest
    }

    private fun macroRoadAngleAt(
        curve: List<ScreenCoordinate>,
        distanceAlongCurve: Double,
        fallbackAngle: Float
    ): Float {
        val before = pointAtCurveDistance(
            curve,
            distanceAlongCurve - MACRO_TANGENT_HALF_SPAN_PIXELS
        )
        val after = pointAtCurveDistance(
            curve,
            distanceAlongCurve + MACRO_TANGENT_HALF_SPAN_PIXELS
        )
        val deltaX = after.x - before.x
        val deltaY = after.y - before.y
        if (hypot(deltaX, deltaY) < 1e-6) return fallbackAngle
        return normalizeBearing(Math.toDegrees(atan2(deltaX, -deltaY)).toFloat())
    }

    private fun pointAtCurveDistance(
        curve: List<ScreenCoordinate>,
        distance: Double
    ): ScreenCoordinate {
        if (curve.size < 2) return curve.firstOrNull() ?: ScreenCoordinate(0.0, 0.0)
        val targetDistance = distance.coerceAtLeast(0.0)
        var traversed = 0.0
        for (index in 1 until curve.size) {
            val start = curve[index - 1]
            val end = curve[index]
            val deltaX = end.x - start.x
            val deltaY = end.y - start.y
            val segmentLength = hypot(deltaX, deltaY)
            if (segmentLength == 0.0) continue
            if (targetDistance <= traversed + segmentLength) {
                val fraction = ((targetDistance - traversed) / segmentLength)
                    .coerceIn(0.0, 1.0)
                return ScreenCoordinate(
                    start.x + deltaX * fraction,
                    start.y + deltaY * fraction
                )
            }
            traversed += segmentLength
        }
        return curve.last()
    }

    private fun normalizeSignedAngle(degrees: Float): Float =
        ((degrees + 540f) % 360f) - 180f

    private fun angularDifference(first: Int, second: Int): Int {
        val delta = abs(first - second)
        return min(delta, 360 - delta)
    }

    internal fun desiredLookaheadRadiusMeters(
        currentLocation: GeoPoint,
        route: NavigationRoute,
        matcher: RouteProgressMatcher? = null,
        routeProgressMeters: Double? = null
    ): Double {
        if (route.points.size < 2) return MAX_LOOKAHEAD_METERS
        val progress = closestRouteProgress(
            currentLocation,
            route.points,
            matcher,
            routeProgressMeters
        )
        val upcoming = route.steps.filter {
            it.type != "depart" && it.type != "arrive" &&
                it.routePointIndex > progress.segmentIndex
        }
        val next = upcoming.firstOrNull() ?: return MAX_LOOKAHEAD_METERS
        val distanceToNext = distanceToNextTurnMeters(
            currentLocation,
            route,
            matcher,
            routeProgressMeters
        )
            ?: return MAX_LOOKAHEAD_METERS
        val hasCloseFollowup = upcoming.getOrNull(1)?.let { following ->
            distanceBetweenRoutePoints(
                route.points,
                next.routePointIndex,
                following.routePointIndex
            ) <= CLOSE_TURN_DISTANCE_METERS
        } == true

        if (distanceToNext <= ZOOM_IN_DISTANCE_METERS || hasCloseFollowup) {
            return MIN_LOOKAHEAD_METERS
        }
        if (distanceToNext >= ZOOM_OUT_DISTANCE_METERS) {
            return MAX_LOOKAHEAD_METERS
        }
        val progressBetweenThresholds =
            (distanceToNext - ZOOM_IN_DISTANCE_METERS) /
                (ZOOM_OUT_DISTANCE_METERS - ZOOM_IN_DISTANCE_METERS)
        return MIN_LOOKAHEAD_METERS +
            (MAX_LOOKAHEAD_METERS - MIN_LOOKAHEAD_METERS) * progressBetweenThresholds
    }

    fun distanceToNextTurnMeters(
        currentLocation: GeoPoint,
        route: NavigationRoute,
        matcher: RouteProgressMatcher? = null,
        routeProgressMeters: Double? = null
    ): Double? {
        if (route.points.size < 2) return null
        val progress = closestRouteProgress(
            currentLocation,
            route.points,
            matcher,
            routeProgressMeters
        )
        val nextTurn = route.steps.firstOrNull {
            it.type != "depart" && it.type != "arrive" &&
                it.routePointIndex > progress.segmentIndex
        } ?: return null
        return remainingDistance(progress, route.points, nextTurn.routePointIndex)
    }

    fun remainingRouteDistanceMeters(
        currentLocation: GeoPoint,
        route: NavigationRoute,
        matcher: RouteProgressMatcher? = null
    ): Double {
        if (route.points.size < 2) return Double.POSITIVE_INFINITY
        val progress = closestRouteProgress(currentLocation, route.points, matcher)
        return remainingDistance(progress, route.points, route.points.lastIndex)
    }

    fun remainingRouteDistanceMetersAtProgress(
        route: NavigationRoute,
        progress: Float
    ): Double {
        if (route.points.size < 2) return Double.POSITIVE_INFINITY
        val totalDistance = route.points.zipWithNext(::distanceMeters).sum()
        val traveledDistance = totalDistance * progress.coerceIn(0f, 1f)
        return (totalDistance - traveledDistance).coerceAtLeast(0.0)
    }

    fun routeProgressMetersAtProgress(
        route: NavigationRoute,
        progress: Float
    ): Double {
        val totalDistance = route.points.zipWithNext(::distanceMeters).sum()
        return totalDistance * progress.coerceIn(0f, 1f)
    }

    fun routeDistanceMeters(route: NavigationRoute): Double =
        route.totalDistanceMeters.takeIf { it.isFinite() && it > 0.0 }
            ?: routeGeometryDistanceMeters(route)

    fun routeGeometryDistanceMeters(route: NavigationRoute): Double =
        route.points.zipWithNext(::distanceMeters).sum()

    private fun projectRoute(
        currentLocation: GeoPoint,
        bearingDegrees: Float,
        route: NavigationRoute,
        lookaheadRadiusMeters: Double,
        matcher: RouteProgressMatcher? = null,
        routeProgressMeters: Double? = null
    ): ProjectedRoute {
        if (route.points.isEmpty()) {
            return ProjectedRoute(listOf(PixelPoint(120, 185)), emptySet())
        }

        val progress = closestRouteProgress(
            currentLocation,
            route.points,
            matcher,
            routeProgressMeters
        )
        val routeSlice = sliceRoute(
            currentLocation,
            progress,
            route.points,
            route.steps,
            lookaheadRadiusMeters * SLICE_LOOKAHEAD_MULTIPLIER
        )
        val pixelsPerMeter =
            USABLE_FORWARD_HEIGHT_PIXELS / lookaheadRadiusMeters.coerceAtLeast(1.0)
        val projectedCoordinates = routeSlice.points.map { point ->
            val (east, north) = localMeters(currentLocation, point)
            val bearing = Math.toRadians(bearingDegrees.toDouble())
            val rightMeters = east * cos(bearing) - north * sin(bearing)
            val forwardMeters = east * sin(bearing) + north * cos(bearing)
            ScreenCoordinate(
                x = 120.0 + rightMeters * pixelsPerMeter,
                y = 185.0 - forwardMeters * pixelsPerMeter
            )
        }
        val visible = clipProjectedRoute(projectedCoordinates)
        val pinnedIndices = routeSlice.pinnedIndices.mapNotNull(visible.sourceToVisibleIndex::get)
        val simplified = simplifyToLimit(
            visible.points,
            MAX_PACKET_POINTS,
            pinnedIndices.toSet(),
            SIMPLIFICATION_TOLERANCE_PIXELS
        )
        val simplifiedPinnedIndices = simplified.indices.filter { index ->
            pinnedIndices.any { pinned -> visible.points.getOrNull(pinned) == simplified[index] }
        }.toSet()
        return ProjectedRoute(simplified, simplifiedPinnedIndices)
    }

    private fun clipProjectedRoute(coordinates: List<ScreenCoordinate>): VisibleRoute {
        if (coordinates.isEmpty()) {
            return VisibleRoute(listOf(PixelPoint(120, 185)), emptyMap())
        }

        val points = mutableListOf(PixelPoint(120, 185))
        val sourceToVisibleIndex = mutableMapOf<Int, Int>()
        var previous = ScreenCoordinate(120.0, 185.0)
        for (sourceIndex in 1 until coordinates.size) {
            val endpoint = coordinates[sourceIndex]
            val endpointInside = endpoint.isInsideViewport()
            val clippedEndpoint = if (endpointInside) endpoint else {
                endpoint.clipExitFrom(previous)
            } ?: break
            val pixel = PixelPoint(
                clippedEndpoint.x.roundToInt(),
                clippedEndpoint.y.roundToInt()
            )
            if (pixel != points.last()) points += pixel
            if (endpointInside) {
                sourceToVisibleIndex[sourceIndex] = points.lastIndex
                previous = endpoint
            } else {
                break
            }
        }
        return VisibleRoute(points, sourceToVisibleIndex)
    }

    private fun ScreenCoordinate.isInsideViewport(): Boolean =
        x in VIEWPORT_LEFT..VIEWPORT_RIGHT && y in VIEWPORT_TOP..VIEWPORT_BOTTOM

    private fun ScreenCoordinate.clipExitFrom(start: ScreenCoordinate): ScreenCoordinate? {
        val deltaX = x - start.x
        val deltaY = y - start.y
        var fraction = 1.0

        if (x > VIEWPORT_RIGHT && deltaX > 0.0) {
            fraction = min(fraction, (VIEWPORT_RIGHT - start.x) / deltaX)
        } else if (x < VIEWPORT_LEFT && deltaX < 0.0) {
            fraction = min(fraction, (VIEWPORT_LEFT - start.x) / deltaX)
        }
        if (y > VIEWPORT_BOTTOM && deltaY > 0.0) {
            fraction = min(fraction, (VIEWPORT_BOTTOM - start.y) / deltaY)
        } else if (y < VIEWPORT_TOP && deltaY < 0.0) {
            fraction = min(fraction, (VIEWPORT_TOP - start.y) / deltaY)
        }

        if (fraction !in 0.0..1.0) return null
        return ScreenCoordinate(
            x = start.x + deltaX * fraction,
            y = start.y + deltaY * fraction
        )
    }

    fun positionAtProgress(route: List<GeoPoint>, progress: Float): SimulationSample {
        if (route.isEmpty()) return SimulationSample(GeoPoint(0.0, 0.0), 0f)
        if (route.size == 1) return SimulationSample(route.first(), 0f)

        val segmentLengths = route.zipWithNext { a, b -> distanceMeters(a, b) }
        val totalDistance = segmentLengths.sum()
        if (totalDistance <= 0.0) return SimulationSample(route.first(), 0f)

        val targetDistance = totalDistance * progress.coerceIn(0f, 1f)
        val location = pointAtDistance(route, segmentLengths, targetDistance)
        val lookAheadDistance = min(totalDistance, targetDistance + HEADING_LOOKAHEAD_METERS)
        val bearing = if (lookAheadDistance > targetDistance) {
            bearingBetween(location, pointAtDistance(route, segmentLengths, lookAheadDistance))
        } else {
            val lookBehindDistance = max(0.0, targetDistance - HEADING_LOOKAHEAD_METERS)
            bearingBetween(pointAtDistance(route, segmentLengths, lookBehindDistance), location)
        }
        return SimulationSample(location, normalizeBearing(bearing.toFloat()))
    }

    fun shortestAngleDelta(fromDegrees: Float, toDegrees: Float): Float =
        ((normalizeBearing(toDegrees) - normalizeBearing(fromDegrees) + 540f) % 360f) - 180f

    fun normalizeBearing(degrees: Float): Float = ((degrees % 360f) + 360f) % 360f

    fun formatDistance(distanceMeters: Double): String =
        if (distanceMeters >= 1_000.0) {
            String.format(Locale.US, "%.1f km", distanceMeters / 1_000.0)
        } else {
            "${distanceMeters.coerceAtLeast(0.0).toInt()} m"
        }

    fun distanceMetersBetween(first: GeoPoint, second: GeoPoint): Double =
        distanceMeters(first, second)

    private fun formatPayload(
        instruction: NavigationInstruction,
        points: List<PixelPoint>,
        label: String,
        sideRoadStubs: List<ScreenSideRoadStub>
    ): String = buildString {
        append(instruction.arrow)
        append('|')
        append(instruction.distance)
        append('|')
        append(points.joinToString(";") { "${it.x},${it.y}" })
        append('|')
        append(label)
        append('|')
        append(
            sideRoadStubs.joinToString(";") {
                "${it.x},${it.y},${it.angle}"
            }
        )
    }

    private fun maneuverCode(type: String, modifier: String, exit: Int): String {
        if (type in ROUNDABOUT_TYPES) return "O${exit.coerceIn(1, 6)}"
        if (type == "uturn" || modifier.contains("uturn", ignoreCase = true)) return "U"
        return when (modifier.lowercase(Locale.ROOT)) {
            "slight left" -> "SL"
            "slight right" -> "SR"
            "left", "sharp left" -> "L"
            "right", "sharp right" -> "R"
            else -> "S"
        }
    }

    private fun sliceRoute(
        currentLocation: GeoPoint,
        progress: RouteProgress,
        route: List<GeoPoint>,
        steps: List<RouteStep>,
        lookaheadRadiusMeters: Double
    ): RouteSlice {
        val result = mutableListOf(currentLocation)
        if (route.size == 1) return RouteSlice(result, emptySet())

        val routeIndexToSliceIndex = mutableMapOf<Int, Int>()
        var previous = progress.closestPoint
        var distanceAhead = 0.0
        for (index in progress.segmentIndex + 1 until route.size) {
            val next = route[index]
            val segmentDistance = distanceMeters(previous, next)
            if (distanceAhead + segmentDistance > lookaheadRadiusMeters) {
                val fraction = if (segmentDistance == 0.0) 0.0 else {
                    ((lookaheadRadiusMeters - distanceAhead) / segmentDistance).coerceIn(0.0, 1.0)
                }
                result += GeoPoint(
                    latitude = previous.latitude + (next.latitude - previous.latitude) * fraction,
                    longitude = previous.longitude + (next.longitude - previous.longitude) * fraction
                )
                break
            }
            result += next
            routeIndexToSliceIndex[index] = result.lastIndex
            distanceAhead += segmentDistance
            previous = next
            if (distanceAhead >= lookaheadRadiusMeters) break
        }

        val pinnedIndices = steps.asSequence()
            .filter { it.type != "depart" && it.type != "arrive" }
            .mapNotNull { routeIndexToSliceIndex[it.routePointIndex] }
            .toSet()
        return RouteSlice(result, pinnedIndices)
    }

    private data class RouteProgress(
        val segmentIndex: Int,
        val segmentFraction: Double,
        val closestPoint: GeoPoint,
        val perpendicularDistanceMeters: Double = 0.0
    )

    private data class RouteSlice(
        val points: List<GeoPoint>,
        val pinnedIndices: Set<Int>
    )

    private data class ProjectedRoute(
        val points: List<PixelPoint>,
        val pinnedIndices: Set<Int>
    )

    private data class ScreenCoordinate(val x: Double, val y: Double)

    private data class CurveSnap(
        val point: ScreenCoordinate,
        val routeAngle: Float,
        val distanceAlongCurve: Double
    )

    private data class VisibleRoute(
        val points: List<PixelPoint>,
        val sourceToVisibleIndex: Map<Int, Int>
    )

    private fun closestRouteProgress(
        location: GeoPoint,
        route: List<GeoPoint>,
        matcher: RouteProgressMatcher? = null,
        routeProgressMeters: Double? = null
    ): RouteProgress {
        if (route.size == 1) return RouteProgress(0, 0.0, route.first())
        if (routeProgressMeters != null) {
            return routeProgressAtDistance(
                route,
                cumulativeRouteDistances(route),
                routeProgressMeters,
                0
            )
        }

        val matched = matcher?.match(location, NavigationRoute(route, emptyList()))
        if (matched != null) {
            return RouteProgress(
                matched.routeIndex,
                matched.segmentFraction,
                matched.closestPoint,
                matched.perpendicularDistanceMeters
            )
        }

        return closestRouteProgressInRange(location, route, 0, route.lastIndex - 1)
    }

    private fun routeProgressAtDistance(
        route: List<GeoPoint>,
        cumulativeDistances: DoubleArray,
        targetDistanceMeters: Double,
        firstSegmentIndex: Int
    ): RouteProgress {
        if (route.size == 1) return RouteProgress(0, 0.0, route.first())
        val target = targetDistanceMeters.coerceIn(0.0, cumulativeDistances.last())
        val firstIndex = firstSegmentIndex.coerceIn(0, route.lastIndex - 1)
        for (index in firstIndex until route.lastIndex) {
            val start = route[index]
            val end = route[index + 1]
            val startDistance = cumulativeDistances[index]
            val segmentLength = cumulativeDistances[index + 1] - startDistance
            if (target <= cumulativeDistances[index + 1] ||
                index == route.lastIndex - 1
            ) {
                val fraction = if (segmentLength == 0.0) 0.0 else {
                    ((target - startDistance) / segmentLength).coerceIn(0.0, 1.0)
                }
                return RouteProgress(
                    segmentIndex = index,
                    segmentFraction = fraction,
                    closestPoint = GeoPoint(
                        latitude = start.latitude + (end.latitude - start.latitude) * fraction,
                        longitude = start.longitude + (end.longitude - start.longitude) * fraction
                    )
                )
            }
        }
        return RouteProgress(route.lastIndex - 1, 1.0, route.last())
    }

    private fun closestRouteProgressInRange(
        location: GeoPoint,
        route: List<GeoPoint>,
        firstSegmentIndex: Int,
        lastSegmentIndex: Int
    ): RouteProgress {
        if (route.size == 1) return RouteProgress(0, 0.0, route.first())

        var bestProgress = RouteProgress(0, 0.0, route.first())
        var bestDistanceSquared = Double.POSITIVE_INFINITY
        for (index in firstSegmentIndex.coerceIn(0, route.lastIndex - 1)..lastSegmentIndex.coerceIn(
            0,
            route.lastIndex - 1
        )) {
            val (startEast, startNorth) = localMeters(location, route[index])
            val (endEast, endNorth) = localMeters(location, route[index + 1])
            val deltaEast = endEast - startEast
            val deltaNorth = endNorth - startNorth
            val lengthSquared = deltaEast * deltaEast + deltaNorth * deltaNorth
            val fraction = if (lengthSquared == 0.0) 0.0 else {
                (-(startEast * deltaEast + startNorth * deltaNorth) / lengthSquared)
                    .coerceIn(0.0, 1.0)
            }
            val projectedEast = startEast + deltaEast * fraction
            val projectedNorth = startNorth + deltaNorth * fraction
            val distanceSquared =
                projectedEast * projectedEast + projectedNorth * projectedNorth
            if (distanceSquared < bestDistanceSquared) {
                bestDistanceSquared = distanceSquared
                val start = route[index]
                val end = route[index + 1]
                bestProgress = RouteProgress(
                    segmentIndex = index,
                    segmentFraction = fraction,
                    closestPoint = GeoPoint(
                        latitude = start.latitude + (end.latitude - start.latitude) * fraction,
                        longitude = start.longitude + (end.longitude - start.longitude) * fraction
                    ),
                    perpendicularDistanceMeters = sqrt(distanceSquared)
                )
            }
        }
        return bestProgress
    }

    private fun findRouteMatch(
        currentLocation: GeoPoint,
        route: List<GeoPoint>,
        firstSegmentIndex: Int,
        lastSegmentIndex: Int
    ): RouteMatch? {
        if (route.size < 2) return null
        val progress = closestRouteProgressInRange(
            currentLocation,
            route,
            firstSegmentIndex,
            lastSegmentIndex
        )
        val segmentEnd = route[(progress.segmentIndex + 1).coerceAtMost(route.lastIndex)]
        return RouteMatch(
            routeIndex = progress.segmentIndex,
            segmentFraction = progress.segmentFraction,
            closestPoint = progress.closestPoint,
            perpendicularDistanceMeters = progress.perpendicularDistanceMeters,
            segmentBearingDegrees = bearingBetween(progress.closestPoint, segmentEnd).toFloat()
        )
    }

    private fun findRouteMatch(
        currentLocation: GeoPoint,
        route: List<GeoPoint>,
        cumulativeDistances: DoubleArray,
        minDistanceMeters: Double,
        maxDistanceMeters: Double
    ): RouteMatch? {
        if (route.size < 2) return null
        var bestMatch: RouteMatch? = null
        var bestDistanceSquared = Double.POSITIVE_INFINITY
        for (index in 0 until route.lastIndex) {
            val startDistance = cumulativeDistances[index]
            val endDistance = cumulativeDistances[index + 1]
            if (endDistance < minDistanceMeters || startDistance > maxDistanceMeters) continue

            val segmentLength = endDistance - startDistance
            val minimumFraction = if (segmentLength == 0.0) 0.0 else {
                ((minDistanceMeters - startDistance) / segmentLength).coerceIn(0.0, 1.0)
            }
            val maximumFraction = if (segmentLength == 0.0) 0.0 else {
                ((maxDistanceMeters - startDistance) / segmentLength).coerceIn(0.0, 1.0)
            }
            val (startEast, startNorth) = localMeters(currentLocation, route[index])
            val (endEast, endNorth) = localMeters(currentLocation, route[index + 1])
            val deltaEast = endEast - startEast
            val deltaNorth = endNorth - startNorth
            val lengthSquared = deltaEast * deltaEast + deltaNorth * deltaNorth
            val projectedFraction = if (lengthSquared == 0.0) 0.0 else {
                -(startEast * deltaEast + startNorth * deltaNorth) / lengthSquared
            }
            val fraction = projectedFraction.coerceIn(minimumFraction, maximumFraction)
            val projectedEast = startEast + deltaEast * fraction
            val projectedNorth = startNorth + deltaNorth * fraction
            val distanceSquared =
                projectedEast * projectedEast + projectedNorth * projectedNorth
            if (distanceSquared < bestDistanceSquared) {
                val closestPoint = GeoPoint(
                    latitude = route[index].latitude +
                        (route[index + 1].latitude - route[index].latitude) * fraction,
                    longitude = route[index].longitude +
                        (route[index + 1].longitude - route[index].longitude) * fraction
                )
                bestDistanceSquared = distanceSquared
                bestMatch = RouteMatch(
                    routeIndex = index,
                    segmentFraction = fraction,
                    closestPoint = closestPoint,
                    perpendicularDistanceMeters = sqrt(distanceSquared),
                    segmentBearingDegrees = bearingBetween(
                        closestPoint,
                        route[index + 1]
                    ).toFloat()
                )
            }
        }
        return bestMatch
    }

    private fun cumulativeRouteDistances(route: List<GeoPoint>): DoubleArray {
        val distances = DoubleArray(route.size)
        for (index in 1 until route.size) {
            distances[index] = distances[index - 1] +
                distanceMeters(route[index - 1], route[index])
        }
        return distances
    }

    private fun remainingDistance(
        progress: RouteProgress,
        route: List<GeoPoint>,
        targetIndex: Int
    ): Double {
        if (route.size < 2 || targetIndex <= progress.segmentIndex) return 0.0
        val firstEnd = route[progress.segmentIndex + 1]
        var distance = distanceMeters(progress.closestPoint, firstEnd)
        for (index in progress.segmentIndex + 1 until min(targetIndex, route.lastIndex)) {
            distance += distanceMeters(route[index], route[index + 1])
        }
        return distance
    }

    private fun distanceBetweenRoutePoints(
        route: List<GeoPoint>,
        firstIndex: Int,
        secondIndex: Int
    ): Double {
        if (route.size < 2) return 0.0
        val start = min(firstIndex, secondIndex).coerceIn(0, route.lastIndex)
        val end = max(firstIndex, secondIndex).coerceIn(0, route.lastIndex)
        return (start until end).sumOf { index ->
            distanceMeters(route[index], route[index + 1])
        }
    }

    private fun localMeters(origin: GeoPoint, point: GeoPoint): Pair<Double, Double> {
        val latitudeRadians = Math.toRadians((origin.latitude + point.latitude) / 2.0)
        val east = Math.toRadians(point.longitude - origin.longitude) *
            EARTH_RADIUS_METERS * cos(latitudeRadians)
        val north = Math.toRadians(point.latitude - origin.latitude) * EARTH_RADIUS_METERS
        return east to north
    }

    private fun distanceMeters(first: GeoPoint, second: GeoPoint): Double {
        val (east, north) = localMeters(first, second)
        return hypot(east, north)
    }

    private fun bearingBetween(start: GeoPoint, end: GeoPoint): Double {
        val latitude1 = Math.toRadians(start.latitude)
        val latitude2 = Math.toRadians(end.latitude)
        val longitudeDelta = Math.toRadians(end.longitude - start.longitude)
        val y = sin(longitudeDelta) * cos(latitude2)
        val x = cos(latitude1) * sin(latitude2) -
            sin(latitude1) * cos(latitude2) * cos(longitudeDelta)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    private fun pointAtDistance(
        route: List<GeoPoint>,
        segmentLengths: List<Double>,
        targetDistance: Double
    ): GeoPoint {
        var traversed = 0.0
        for (index in segmentLengths.indices) {
            val segmentLength = segmentLengths[index]
            if (targetDistance <= traversed + segmentLength || index == segmentLengths.lastIndex) {
                val fraction = if (segmentLength == 0.0) 0.0 else
                    ((targetDistance - traversed) / segmentLength).coerceIn(0.0, 1.0)
                val start = route[index]
                val end = route[index + 1]
                return GeoPoint(
                    latitude = start.latitude + (end.latitude - start.latitude) * fraction,
                    longitude = start.longitude + (end.longitude - start.longitude) * fraction
                )
            }
            traversed += segmentLength
        }
        return route.last()
    }

    private fun simplifyToLimit(
        points: List<PixelPoint>,
        maxPoints: Int,
        pinnedIndices: Set<Int>,
        baseTolerance: Double
    ): List<PixelPoint> {
        if (points.size <= 2) return points

        val pinned = pinnedIndices.asSequence()
            .filter { it in 1 until points.lastIndex }
            .sorted()
            .take(maxPoints - 2)
            .toSet()
        val initial = douglasPeucker(points, baseTolerance, pinned)
        if (initial.size <= maxPoints) return initial

        var maximumDeviation = 1.0
        val start = points.first()
        val end = points.last()
        for (point in points.drop(1).dropLast(1)) {
            maximumDeviation = max(
                maximumDeviation,
                distanceToSegment(point, start, end)
            )
        }

        var low = baseTolerance
        var high = max(maximumDeviation, baseTolerance)
        repeat(24) {
            val tolerance = (low + high) / 2.0
            if (douglasPeucker(points, tolerance, pinned).size <= maxPoints) high = tolerance
            else low = tolerance
        }
        val simplified = douglasPeucker(points, high, pinned)
        if (simplified.size <= maxPoints) return simplified

        val selected = (pinned + setOf(0, points.lastIndex)).toMutableSet()
        val available = (1 until points.lastIndex).filterNot(selected::contains)
        val slots = maxPoints - selected.size
        if (slots > 0) {
            for (slot in 0 until slots) {
                val candidate = available[
                    (((slot + 0.5) * available.size / slots).toInt())
                        .coerceIn(0, available.lastIndex)
                ]
                selected += candidate
            }
        }
        return selected.sorted().take(maxPoints).map(points::get)
    }

    private fun douglasPeucker(
        points: List<PixelPoint>,
        tolerance: Double,
        pinnedIndices: Set<Int>
    ): List<PixelPoint> {
        if (points.size <= 2) return points
        val keep = BooleanArray(points.size)
        val anchors = (pinnedIndices + setOf(0, points.lastIndex))
            .filter { it in points.indices }
            .distinct()
            .sorted()
        anchors.forEach { keep[it] = true }

        for (anchorIndex in 0 until anchors.lastIndex) {
            val ranges = ArrayDeque<Pair<Int, Int>>()
            ranges.addLast(anchors[anchorIndex] to anchors[anchorIndex + 1])
            while (ranges.isNotEmpty()) {
                val (firstIndex, lastIndex) = ranges.removeLast()
                var greatestDistance = tolerance
                var greatestIndex = -1
                for (index in firstIndex + 1 until lastIndex) {
                    val distance =
                        distanceToSegment(points[index], points[firstIndex], points[lastIndex])
                    if (distance > greatestDistance) {
                        greatestDistance = distance
                        greatestIndex = index
                    }
                }
                if (greatestIndex >= 0) {
                    keep[greatestIndex] = true
                    ranges.addLast(firstIndex to greatestIndex)
                    ranges.addLast(greatestIndex to lastIndex)
                }
            }
        }
        return points.filterIndexed { index, _ -> keep[index] }
    }

    private fun distanceToSegment(point: PixelPoint, start: PixelPoint, end: PixelPoint): Double {
        val deltaX = (end.x - start.x).toDouble()
        val deltaY = (end.y - start.y).toDouble()
        val lengthSquared = deltaX * deltaX + deltaY * deltaY
        if (lengthSquared == 0.0) return hypot((point.x - start.x).toDouble(), (point.y - start.y).toDouble())

        val fraction = (
            ((point.x - start.x) * deltaX + (point.y - start.y) * deltaY) / lengthSquared
            ).coerceIn(0.0, 1.0)
        val nearestX = start.x + deltaX * fraction
        val nearestY = start.y + deltaY * fraction
        return hypot(point.x - nearestX, point.y - nearestY)
    }
}
