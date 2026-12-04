package mon.launcher

import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import mon.launcher.core.Sky
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * White line icons drawn on a 24-unit grid, with the same soft shadow as the clock text.
 * The native canvas is used because Compose paths have no shadow layer.
 */
@Composable
fun WeatherIcon(sky: Sky, modifier: Modifier = Modifier, alpha: Float = 0.8f) {
    val paints = remember(alpha) { IconPaints(alpha) }
    Canvas(modifier) { drawSky(sky, size.minDimension / 24f, paints) }
}

private class IconPaints(alpha: Float) {
    private val white = android.graphics.Color.argb((alpha * 255).toInt(), 255, 255, 255)
    private val shadow = android.graphics.Color.argb(102, 0, 0, 0) // 40%, like the clock's text shadow
    val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = white
        setShadowLayer(12f, 0f, 1.5f, shadow)
    }
    val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = white
        setShadowLayer(12f, 0f, 1.5f, shadow)
    }
}

private fun DrawScope.drawSky(sky: Sky, u: Float, paints: IconPaints) = drawIntoCanvas { compose ->
    val canvas = compose.nativeCanvas
    paints.line.strokeWidth = 1.8f * u

    fun line(x1: Float, y1: Float, x2: Float, y2: Float) = canvas.drawLine(x1 * u, y1 * u, x2 * u, y2 * u, paints.line)

    fun sun(cx: Float, cy: Float, r: Float) {
        canvas.drawCircle(cx * u, cy * u, r * u, paints.line)
        repeat(8) { i ->
            val angle = i * PI / 4
            val inner = r + 2.4f
            val outer = r + 4.4f
            line(
                cx + inner * cos(angle).toFloat(), cy + inner * sin(angle).toFloat(),
                cx + outer * cos(angle).toFloat(), cy + outer * sin(angle).toFloat(),
            )
        }
    }

    // A crescent: the circle with an offset circle cut out of it.
    fun moon(cx: Float, cy: Float, r: Float) {
        val path = circle(cx, cy, r, u)
        path.op(circle(cx + r * 0.55f, cy - r * 0.45f, r * 0.85f, u), Path.Op.DIFFERENCE)
        canvas.drawPath(path, paints.line)
    }

    val upper = cloud(0f, -3f, 1f, u) // leaves room for rain, snow or lightning underneath
    when (sky) {
        Sky.Clear -> sun(12f, 12f, 4.5f)
        Sky.ClearNight -> moon(12f, 12f, 8f)
        Sky.PartlyCloudy, Sky.PartlyCloudyNight -> {
            val front = cloud(3.2f, 4.2f, 0.85f, u)
            canvas.save()
            // The cloud is open in the middle, so the sun or moon is cut away behind it instead.
            canvas.clipOutPath(front)
            if (sky == Sky.PartlyCloudy) sun(8.5f, 8.5f, 3f) else moon(9f, 9f, 5.5f)
            canvas.restore()
            canvas.drawPath(front, paints.line)
        }
        Sky.Cloudy -> canvas.drawPath(cloud(-1f, 0f, 1f, u), paints.line)
        Sky.Fog -> {
            line(5f, 7f, 19f, 7f)
            line(3f, 11f, 21f, 11f)
            line(6f, 15f, 18f, 15f)
            line(8f, 19f, 16f, 19f)
        }
        Sky.Rain -> {
            canvas.drawPath(upper, paints.line)
            line(9f, 18f, 8f, 21f)
            line(13f, 18f, 12f, 21f)
            line(17f, 18f, 16f, 21f)
        }
        Sky.Snow -> {
            canvas.drawPath(upper, paints.line)
            listOf(9f to 19f, 13f to 21f, 17f to 19f).forEach { (x, y) -> canvas.drawCircle(x * u, y * u, 1.2f * u, paints.dot) }
        }
        Sky.Storm -> {
            canvas.drawPath(upper, paints.line)
            canvas.drawPath(
                Path().apply {
                    moveTo(13.5f * u, 15.5f * u)
                    lineTo(11f * u, 19.2f * u)
                    lineTo(14f * u, 19.2f * u)
                    lineTo(11.5f * u, 23f * u)
                },
                paints.line,
            )
        }
    }
}

private fun circle(cx: Float, cy: Float, r: Float, u: Float) =
    Path().apply { addCircle(cx * u, cy * u, r * u, Path.Direction.CW) }

/** Three bumps on a flat base, about 5..21 wide and 6.5..18 tall at scale 1, moved by (dx, dy). */
private fun cloud(dx: Float, dy: Float, scale: Float, u: Float): Path {
    fun x(value: Float) = (dx + value * scale) * u
    fun y(value: Float) = (dy + value * scale) * u
    val path = Path().apply { addCircle(x(8.5f), y(14.5f), 3.5f * scale * u, Path.Direction.CW) }
    path.op(Path().apply { addCircle(x(13.5f), y(11.5f), 5f * scale * u, Path.Direction.CW) }, Path.Op.UNION)
    path.op(Path().apply { addCircle(x(18f), y(14.8f), 3.2f * scale * u, Path.Direction.CW) }, Path.Op.UNION)
    path.op(Path().apply { addRect(RectF(x(8.5f), y(12f), x(18f), y(18f)), Path.Direction.CW) }, Path.Op.UNION)
    return path
}
