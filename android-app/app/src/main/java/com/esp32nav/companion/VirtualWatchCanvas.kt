package com.esp32nav.companion

import android.graphics.Paint as NativePaint
import android.graphics.Typeface
import android.text.TextUtils
import android.text.TextPaint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private data class PreviewPayload(
    val arrow: String,
    val distance: String,
    val points: List<PixelPoint>,
    val label: String,
    val sideRoadStubs: List<ScreenSideRoadStub>
)

@androidx.compose.runtime.Composable
fun VirtualWatchCanvas(
    payload: String,
    modifier: Modifier = Modifier
) {
    val parsed = parsePreviewPayload(payload)
    var currentPlaceName by remember { mutableStateOf("") }
    var placeBannerVisibleUntilMs by remember { mutableLongStateOf(0L) }
    var redrawTick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(parsed?.arrow, parsed?.label) {
        if (parsed != null && parsed.arrow != "F" &&
            parsed.label.isNotBlank() && parsed.label != currentPlaceName
        ) {
            currentPlaceName = parsed.label
            placeBannerVisibleUntilMs = System.currentTimeMillis() + 2_000L
        }
    }
    LaunchedEffect(placeBannerVisibleUntilMs) {
        val remaining = placeBannerVisibleUntilMs - System.currentTimeMillis()
        if (remaining > 0) {
            kotlinx.coroutines.delay(remaining)
            redrawTick++
        }
    }
    Canvas(
        modifier = modifier
            .size(240.dp)
            .clip(CircleShape)
            .background(Color.Black)
            .semantics {
                contentDescription = parsed?.let {
                    "Navigation preview: ${it.arrow}, ${it.distance}, ${it.label}"
                } ?: "Invalid navigation payload"
            }
    ) {
        redrawTick
        withTransform({
            scale(
                scaleX = size.width / 240f,
                scaleY = size.height / 240f,
                pivot = androidx.compose.ui.geometry.Offset.Zero
            )
        }) {
            drawCircle(Color.Black, radius = 120f, center = Offset(120f, 120f))
            if (parsed != null) {
                if (parsed.arrow == "F") {
                    drawArrivalView(parsed.label)
                } else {
                    clipRect(top = 68f) {
                        parsed.sideRoadStubs.forEach { stub -> drawSideRoadStub(stub) }
                        if (parsed.points.size > 1) {
                            val routePath = smoothRoutePath(parsed.points)
                            drawPath(
                                path = routePath,
                                color = Color(0xFF005A6E),
                                style = Stroke(
                                    width = 10f,
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round
                                )
                            )
                            drawPath(
                                path = routePath,
                                color = Color(0xFF00F0FF),
                                style = Stroke(
                                    width = 6f,
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round
                                )
                            )
                        }

                        drawNavigationArrow()
                        parsed.points.lastOrNull()?.let { end ->
                            drawCircle(Color(0xFFFF3333), radius = 7f, center = end.toOffset())
                        }
                    }

                    drawManeuverArrow(parsed.arrow)

                    val textPaint = NativePaint(NativePaint.ANTI_ALIAS_FLAG).apply {
                        color = android.graphics.Color.WHITE
                        textSize = 19f
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        textAlign = NativePaint.Align.CENTER
                    }
                    drawContext.canvas.nativeCanvas.drawText(
                        parsed.distance,
                        120f,
                        80f,
                        textPaint
                    )

                    if (currentPlaceName.isNotBlank() &&
                        System.currentTimeMillis() < placeBannerVisibleUntilMs
                    ) {
                        drawPlaceBanner(currentPlaceName)
                    }
                }
            }
        }
    }
}

private fun parsePreviewPayload(payload: String): PreviewPayload? {
    if (payload.toByteArray(Charsets.UTF_8).size > 320) return null
    val parts = payload.split('|', limit = 5)
    if (parts.size !in 3..5 || parts[0].isBlank() || parts[1].isBlank()) return null
    val arrow = parts[0]
    if (arrow !in setOf("S", "L", "R", "SL", "SR", "U", "F") &&
        !ROUNDABOUT_CODE.matches(arrow)
    ) {
        return null
    }

    val points = if (parts[2].isEmpty()) {
        emptyList()
    } else {
        parts[2].split(';').map { encodedPoint ->
            val coordinates = encodedPoint.split(',')
            if (coordinates.size != 2) return null
            val x = coordinates[0].toIntOrNull() ?: return null
            val y = coordinates[1].toIntOrNull() ?: return null
            if (x !in 0..240 || y !in 0..240) return null
            PixelPoint(x, y)
        }
    }
    if (points.size > 25 ||
        (arrow == "F" && points.isNotEmpty()) ||
        (arrow != "F" && points.isEmpty())
    ) {
        return null
    }
    val sideRoadStubs = parts.getOrElse(4) { "" }
        .takeIf(String::isNotEmpty)
        ?.split(';')
        ?.map { encodedStub ->
            val values = encodedStub.split(',')
            if (values.size != 3) return null
            val x = values[0].toIntOrNull() ?: return null
            val y = values[1].toIntOrNull() ?: return null
            val angle = values[2].toIntOrNull() ?: return null
            if (x !in 0..240 || y !in 0..240 || angle !in 0..359) return null
            ScreenSideRoadStub(x, y, angle, 0.0)
        }.orEmpty()
    if (sideRoadStubs.size > 6) return null
    return PreviewPayload(
        arrow,
        parts[1],
        points,
        NavProjection.sanitizeLabel(parts.getOrElse(3) { "" }),
        sideRoadStubs
    )
}

private fun DrawScope.drawSideRoadStub(stub: ScreenSideRoadStub) {
    val radians = Math.toRadians(stub.angle.toDouble())
    val start = Offset(stub.x.toFloat(), stub.y.toFloat())
    val end = Offset(
        stub.x + kotlin.math.sin(radians).toFloat() * 53f,
        stub.y - kotlin.math.cos(radians).toFloat() * 53f
    )
    drawLine(
        brush = Brush.linearGradient(
            colors = listOf(Color(0xFF6E737D), Color.Transparent),
            start = start,
            end = end
        ),
        start = start,
        end = end,
        strokeWidth = 5f,
        cap = StrokeCap.Butt
    )
}

private fun DrawScope.drawArrivalView(destination: String) {
    val green = Color(0xFF00E676)
    drawLine(green, Offset(101f, 63f), Offset(114f, 76f), 7f, StrokeCap.Round)
    drawLine(green, Offset(114f, 76f), Offset(141f, 48f), 7f, StrokeCap.Round)

    val paint = TextPaint(NativePaint.ANTI_ALIAS_FLAG).apply {
        textAlign = NativePaint.Align.CENTER
        typeface = Typeface.create("sans-serif-bold", Typeface.NORMAL)
    }
    paint.color = android.graphics.Color.WHITE
    paint.textSize = 22f
    drawContext.canvas.nativeCanvas.drawText("Arrived at", 120f, 111f, paint)

    paint.color = android.graphics.Color.rgb(0, 240, 255)
    paint.textSize = 18f
    val maxWidth = 172f
    val words = destination.ifBlank { "Destination" }
        .split(Regex("\\s+"))
        .filter(String::isNotEmpty)
    val visibleLines = mutableListOf<String>()
    var currentLine = ""
    var wordIndex = 0
    var truncated = false
    while (wordIndex < words.size) {
        val word = words[wordIndex]
        val candidate = if (currentLine.isEmpty()) word else "$currentLine $word"
        if (paint.measureText(candidate) <= maxWidth) {
            currentLine = candidate
            wordIndex++
        } else {
            if (currentLine.isNotEmpty()) {
                visibleLines += currentLine
                currentLine = ""
                if (visibleLines.size == 2) {
                    truncated = true
                    break
                }
            } else {
                visibleLines += appendThreeDots(word, paint, maxWidth)
                wordIndex++
                truncated = true
                break
            }
        }
    }
    if (currentLine.isNotEmpty() && visibleLines.size < 2) {
        visibleLines += currentLine
    }
    if (wordIndex < words.size) truncated = true
    if (truncated && visibleLines.isNotEmpty()) {
        visibleLines[visibleLines.lastIndex] = appendThreeDots(
            visibleLines.last().removeSuffix("..."),
            paint,
            maxWidth
        )
    }
    visibleLines.forEachIndexed { index, line ->
        drawContext.canvas.nativeCanvas.drawText(line, 120f, 145f + index * 25f, paint)
    }
}

private fun appendThreeDots(text: String, paint: TextPaint, maxWidth: Float): String {
    var endIndex = text.length
    while (endIndex > 0) {
        val candidate = text.substring(0, endIndex) + "..."
        if (paint.measureText(candidate) <= maxWidth) return candidate
        val codePoints = text.codePointCount(0, endIndex)
        endIndex = text.offsetByCodePoints(0, codePoints - 1)
    }
    return if (paint.measureText("...") <= maxWidth) "..." else ""
}

private fun DrawScope.drawPlaceBanner(placeName: String) {
    val paint = TextPaint(NativePaint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    val text = TextUtils.ellipsize(
        placeName,
        paint,
        76f,
        TextUtils.TruncateAt.END
    ).toString()
    drawRoundRect(
        color = Color(0xC7000000),
        topLeft = Offset(12f, 115f),
        size = Size(96f, 25f),
        cornerRadius = CornerRadius(8f)
    )
    drawRoundRect(
        color = Color(0xFF00F0FF),
        topLeft = Offset(12f, 115f),
        size = Size(96f, 25f),
        cornerRadius = CornerRadius(8f),
        style = Stroke(width = 1.5f)
    )
    drawContext.canvas.nativeCanvas.drawText(text, 20f, 132f, paint)
}

private fun DrawScope.drawNavigationArrow() {
    val x = 120f
    val y = 185f
    val outline = Path().apply {
        moveTo(x, y - 10f)
        lineTo(x + 9f, y + 10f)
        lineTo(x, y + 4f)
        lineTo(x - 9f, y + 10f)
        close()
    }
    val fill = Path().apply {
        moveTo(x, y - 8f)
        lineTo(x + 7f, y + 8f)
        lineTo(x, y + 3f)
        lineTo(x - 7f, y + 8f)
        close()
    }
    drawPath(outline, Color(0xFF172027))
    drawPath(fill, Color(0xFF00E676))
}

private fun DrawScope.drawManeuverArrow(arrow: String) {
    if (ROUNDABOUT_CODE.matches(arrow)) {
        drawRoundaboutIcon(arrow.last())
        return
    }

    val white = Color.White
    when (arrow) {
        "S" -> {
            drawIconPath(
                Path().apply {
                    moveTo(120f, 51f)
                    lineTo(120f, 29f)
                }
            )
            drawTriangle(110f, 29f, 120f, 16f, 130f, 29f, white)
        }

        "L" -> {
            drawIconPath(
                Path().apply {
                    moveTo(135f, 51f)
                    lineTo(135f, 33f)
                    quadraticTo(135f, 22f, 124f, 22f)
                    lineTo(114f, 22f)
                }
            )
            drawTriangle(114f, 13f, 100f, 22f, 114f, 31f, white)
        }

        "R" -> {
            drawIconPath(
                Path().apply {
                    moveTo(105f, 51f)
                    lineTo(105f, 33f)
                    quadraticTo(105f, 22f, 116f, 22f)
                    lineTo(126f, 22f)
                }
            )
            drawTriangle(126f, 13f, 140f, 22f, 126f, 31f, white)
        }

        "SL" -> {
            drawIconPath(
                Path().apply {
                    moveTo(120f, 51f)
                    lineTo(120f, 42f)
                    quadraticTo(120f, 34f, 114f, 28f)
                    lineTo(108f, 22f)
                }
            )
            drawTriangle(100f, 14f, 113f, 17f, 103f, 27f, white)
        }

        "SR" -> {
            drawIconPath(
                Path().apply {
                    moveTo(120f, 51f)
                    lineTo(120f, 42f)
                    quadraticTo(120f, 34f, 126f, 28f)
                    lineTo(132f, 22f)
                }
            )
            drawTriangle(140f, 14f, 127f, 17f, 137f, 27f, white)
        }

        "U" -> {
            drawIconPath(
                Path().apply {
                    moveTo(108f, 51f)
                    lineTo(108f, 32f)
                    quadraticTo(108f, 20f, 120f, 20f)
                    quadraticTo(132f, 20f, 132f, 32f)
                    lineTo(132f, 41f)
                }
            )
            drawTriangle(123f, 41f, 132f, 52f, 141f, 41f, white)
        }

        "F" -> {
            drawCircle(white, radius = 11f, center = Offset(120f, 26f))
            drawTriangle(110f, 29f, 130f, 29f, 120f, 51f, white)
            drawCircle(Color.Black, radius = 4f, center = Offset(120f, 26f))
        }
    }
}

private fun DrawScope.drawRoundaboutIcon(exit: Char) {
    val center = Offset(120f, 33f)
    drawCircle(
        color = Color.White,
        radius = 15f,
        center = center,
        style = Stroke(width = 3f)
    )
    drawArc(
        color = Color.White,
        startAngle = 220f,
        sweepAngle = 120f,
        useCenter = false,
        topLeft = Offset(107f, 20f),
        size = Size(26f, 26f),
        style = Stroke(width = 2f, cap = StrokeCap.Round)
    )

    val endAngle = Math.toRadians(340.0)
    val tipX = center.x + 13f * kotlin.math.cos(endAngle).toFloat()
    val tipY = center.y + 13f * kotlin.math.sin(endAngle).toFloat()
    val tangentX = -kotlin.math.sin(endAngle).toFloat()
    val tangentY = kotlin.math.cos(endAngle).toFloat()
    val baseX = tipX - tangentX * 4f
    val baseY = tipY - tangentY * 4f
    val normalX = kotlin.math.cos(endAngle).toFloat() * 2.5f
    val normalY = kotlin.math.sin(endAngle).toFloat() * 2.5f
    val arrowHead = Path().apply {
        moveTo(tipX, tipY)
        lineTo(baseX + normalX, baseY + normalY)
        lineTo(baseX - normalX, baseY - normalY)
        close()
    }
    drawPath(arrowHead, Color.White)
    drawLine(
        color = Color.White,
        start = Offset(120f, 48f),
        end = Offset(120f, 54f),
        strokeWidth = 3f,
        cap = StrokeCap.Round
    )

    val textPaint = NativePaint(NativePaint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        textSize = 15f
        typeface = Typeface.create("sans-serif-bold", Typeface.NORMAL)
        textAlign = NativePaint.Align.CENTER
    }
    drawContext.canvas.nativeCanvas.drawText(exit.toString(), 120f, 39f, textPaint)
}

private fun DrawScope.drawIconPath(path: Path) {
    drawPath(
        path,
        Color.White,
        style = Stroke(width = 6f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    )
}

private fun DrawScope.drawTriangle(
    x1: Float,
    y1: Float,
    x2: Float,
    y2: Float,
    x3: Float,
    y3: Float,
    color: Color
) {
    val triangle = Path().apply {
        moveTo(x1, y1)
        lineTo(x2, y2)
        lineTo(x3, y3)
        close()
    }
    drawPath(triangle, color)
}

private fun smoothRoutePath(points: List<PixelPoint>): Path = Path().apply {
    moveTo(points.first().x.toFloat(), points.first().y.toFloat())
    if (points.size == 2) {
        lineTo(points.last().x.toFloat(), points.last().y.toFloat())
        return@apply
    }

    for (index in 1 until points.lastIndex) {
        val previous = points[index - 1]
        val vertex = points[index]
        val next = points[index + 1]
        val previousDistance = pixelDistance(previous, vertex)
        val nextDistance = pixelDistance(vertex, next)
        val radius = minOf(0.28f * previousDistance, 0.28f * nextDistance, 14.0f)
        if (radius == 0f) {
            lineTo(vertex.x.toFloat(), vertex.y.toFloat())
            continue
        }

        val beforeX = vertex.x + (previous.x - vertex.x) * radius / previousDistance
        val beforeY = vertex.y + (previous.y - vertex.y) * radius / previousDistance
        val afterX = vertex.x + (next.x - vertex.x) * radius / nextDistance
        val afterY = vertex.y + (next.y - vertex.y) * radius / nextDistance
        lineTo(beforeX, beforeY)
        quadraticTo(vertex.x.toFloat(), vertex.y.toFloat(), afterX, afterY)
    }
    val last = points.last()
    lineTo(last.x.toFloat(), last.y.toFloat())
}

private fun pixelDistance(first: PixelPoint, second: PixelPoint): Float =
    kotlin.math.hypot(
        (second.x - first.x).toFloat(),
        (second.y - first.y).toFloat()
    )

private fun PixelPoint.toOffset() =
    Offset(x.toFloat(), y.toFloat())

private val ROUNDABOUT_CODE = Regex("O[1-6]")
