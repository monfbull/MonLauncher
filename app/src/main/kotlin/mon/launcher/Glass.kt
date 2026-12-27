package mon.launcher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

private val NO_WALLPAPER_GLASS = Color(0xFF2A2B31)

private val vivid = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(1.1f) })

/** Reused across draws. See [shadowCard]. */
private val glassClip = Path()

/**
 * Frosted glass: the blurred wallpaper, lined up with the screen behind this element.
 * Over a playing video wallpaper, the light glass follows the video (see [LiveGlass]).
 */
fun Modifier.dockGlass(
    backdrop: ImageBitmap?,
    screen: IntSize,
    corner: Dp,
    rimStrength: Float = 1f,
    tint: Float = 0.18f,
): Modifier = composed {
    var origin by remember { mutableStateOf(Offset.Zero) }
    // Only the light glass follows the video. Panels use the heavy blur over a paused video.
    val live = LocalLiveGlass.current?.takeIf { backdrop != null && backdrop === LocalWallpaper.current?.glassImage }
    onGloballyPositioned { origin = it.positionInRoot() }.drawBehind {
        val radius = CornerRadius(corner.toPx().coerceAtMost(size.height / 2))
        glassClip.reset()
        glassClip.addRoundRect(RoundRect(0f, 0f, size.width, size.height, radius))
        clipPath(glassClip) {
            val frame = live?.frame
            if (frame != null && screen != IntSize.Zero) {
                drawImage(frame, dstOffset = IntOffset(-origin.x.toInt(), -origin.y.toInt()), dstSize = screen, colorFilter = vivid)
            } else if (backdrop != null && screen != IntSize.Zero) {
                drawImage(
                    backdrop,
                    dstOffset = IntOffset(-origin.x.toInt(), -origin.y.toInt()),
                    dstSize = screen,
                    colorFilter = vivid,
                )
            } else {
                // Opaque base, so content behind the glass doesn't show through.
                drawRect(NO_WALLPAPER_GLASS)
            }
            drawRect(Color.Black.copy(alpha = tint))
            drawRect(Brush.verticalGradient(0f to Color.White.copy(alpha = 0.07f), 0.35f to Color.Transparent))
        }
        val width = 1.dp.toPx()
        drawRoundRect(
            Brush.verticalGradient(0f to Color.White.copy(alpha = 0.22f * rimStrength), 1f to Color.White.copy(alpha = 0.10f * rimStrength)),
            topLeft = Offset(width / 2, width / 2),
            size = size.copy(width = size.width - width, height = size.height - width),
            cornerRadius = CornerRadius(radius.x - width / 2),
            style = Stroke(width),
        )
    }
}

// Slightly translucent so the dock shows through the tiles.
private val graphiteTop = Color(0xFF5C5C63).copy(alpha = 0.38f)
private val graphiteBottom = Color(0xFF3E3E44).copy(alpha = 0.38f)

/**
 * [lit] goes from 0 (not focused) to 1 (focused). It's read only while drawing, so a focus animation
 * redraws the tile on each frame without recomposing it. The brushes are made once per size, and faded
 * with alpha.
 */
fun Modifier.tileSurface(lit: () -> Float, corner: Dp, rimBright: Float = 0.32f): Modifier = drawWithCache {
    val radius = CornerRadius(corner.toPx())
    val body = Brush.verticalGradient(0f to graphiteTop, 1f to graphiteBottom)
    val sheen = Brush.verticalGradient(0f to Color.White.copy(alpha = 0.07f), 0.45f to Color.Transparent)
    val rim = Rim(size, radius, bright = rimBright, dim = 0.10f, width = 1.dp.toPx())
    val restBlur = 10.dp.toPx()
    val restDrop = 3.dp.toPx()
    val litBlur = 24.dp.toPx()
    val litDrop = 10.dp.toPx()
    onDrawWithContent {
        val lit = lit()
        // The resting and focused shadows, crossfaded. Each is rendered once, see [shadowOutside].
        if (lit < 1f) shadowOutside(radius, blur = restBlur, dropY = restDrop, alpha = 0.32f * (1f - lit))
        if (lit > 0f) shadowOutside(radius, blur = litBlur, dropY = litDrop, alpha = 0.50f * lit)
        drawRoundRect(body, cornerRadius = radius)
        drawContent()
        if (lit > 0f) {
            drawRoundRect(sheen, cornerRadius = radius, alpha = lit)
            rim.draw(this, lit)
        }
    }
}

// Shared so nothing is allocated per frame. Safe because drawing only runs on the main thread.
private val shadowDrawPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

/**
 * Pre-rendered shadows. A blur computed while drawing runs on the CPU, and focus animations used to
 * redo it on every frame for every tile. Few sizes exist (dock tile, grid tile, panel rows, button),
 * so a small cache covers them: a grid tile's focused shadow is about 140 KB (one byte per pixel).
 */
private val shadowMasks = object : android.util.LruCache<ShadowKey, ShadowMask>(2 * 1024 * 1024) {
    override fun sizeOf(key: ShadowKey, value: ShadowMask) = value.bitmap.allocationByteCount
}

/** [spread] makes the shape that's blurred larger than the card on each side, so a glow is strong at the card's edge. */
private data class ShadowKey(val width: Int, val height: Int, val radius: Int, val blur: Int, val dropY: Int, val spread: Int)

/** An alpha-only image of the shadow, with the card's own area cut out. [margin] pixels on each side. */
private class ShadowMask(val bitmap: android.graphics.Bitmap, val margin: Int)

private fun renderShadow(key: ShadowKey): ShadowMask {
    val margin = key.blur * 2 + key.dropY + key.spread
    val bitmap = android.graphics.Bitmap.createBitmap(
        key.width + margin * 2,
        key.height + margin * 2,
        android.graphics.Bitmap.Config.ALPHA_8,
    )
    val canvas = android.graphics.Canvas(bitmap)
    val m = margin.toFloat()
    val r = key.radius.toFloat()
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    // BlurMaskFilter rejects a radius of 0.
    paint.maskFilter = android.graphics.BlurMaskFilter(key.blur.coerceAtLeast(1).toFloat(), android.graphics.BlurMaskFilter.Blur.NORMAL)
    val s = key.spread.toFloat()
    canvas.drawRoundRect(m - s, m + key.dropY - s, m + key.width + s, m + key.height + key.dropY + s, r + s, r + s, paint)
    // Cut the card out, so the shadow doesn't show through translucent tiles.
    val clear = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR)
    }
    // A glow reaches one pixel over the card, or its smoothed edge would leave a dark seam between them.
    val over = if (key.spread > 0) 1f else 0f
    canvas.drawRoundRect(m + over, m + over, m + key.width - over, m + key.height - over, r - over, r - over, clear)
    bitmap.prepareToDraw()
    return ShadowMask(bitmap, margin)
}

/** A soft shadow below the card, or a glow in another [color], only outside it. Drawn from a cached image. */
private fun DrawScope.shadowOutside(
    radius: CornerRadius,
    blur: Float,
    dropY: Float,
    alpha: Float,
    color: Color = Color.Black,
    spread: Float = 0f,
) {
    if (alpha <= 0f) return
    val key = ShadowKey(
        size.width.roundToInt(),
        size.height.roundToInt(),
        radius.x.roundToInt(),
        blur.roundToInt(),
        dropY.roundToInt(),
        spread.roundToInt(),
    )
    if (key.width <= 0 || key.height <= 0) return
    val mask = shadowMasks.get(key) ?: renderShadow(key).also { shadowMasks.put(key, it) }
    // An ALPHA_8 image is drawn in the paint's color, at the given alpha.
    shadowDrawPaint.color = color.toArgb()
    shadowDrawPaint.alpha = (alpha * 255).roundToInt().coerceIn(0, 255)
    drawIntoCanvas {
        it.nativeCanvas.drawBitmap(mask.bitmap, -mask.margin.toFloat(), -mask.margin.toFloat(), shadowDrawPaint)
    }
}

/**
 * Light coming off the focused tile: pale at the tile's edge, then the full color as it fades out. There's no
 * line, which would look like a border around a white banner. It has to fade out within [DOCK_PADDING].
 * Goes before the tile's surface, so it's drawn over the shadow. [lit] is read while drawing, see [tileSurface].
 * Draws nothing when [color] is null. It stays in the modifier chain, so turning it on or off can't move focus.
 */
fun Modifier.focusGlow(color: Color?, lit: () -> Float, corner: Dp): Modifier = drawWithCache {
    if (color == null) return@drawWithCache onDrawWithContent { drawContent() }
    val radius = CornerRadius(corner.toPx())
    val pale = lerp(color, Color.White, 0.35f)
    val wideBlur = 8.5.dp.toPx()
    val wideSpread = 2.5.dp.toPx()
    val edgeBlur = 2.7.dp.toPx()
    val edgeSpread = 1.dp.toPx()
    onDrawWithContent {
        drawContent()
        val lit = lit()
        shadowOutside(radius, blur = wideBlur, dropY = 0f, alpha = 0.6f * lit, color = color, spread = wideSpread)
        shadowOutside(radius, blur = edgeBlur, dropY = 0f, alpha = 0.5f * lit, color = pale, spread = edgeSpread)
    }
}

/** Only drawn when focused, e.g. panel rows. [lit] is read while drawing, see [tileSurface]. */
fun Modifier.focusSurface(lit: () -> Float, corner: Dp): Modifier = drawWithCache {
    val radius = CornerRadius(corner.toPx())
    val body = Brush.verticalGradient(0f to graphiteTop.copy(alpha = 0.75f), 1f to graphiteBottom.copy(alpha = 0.75f))
    val sheen = Brush.verticalGradient(0f to Color.White.copy(alpha = 0.08f), 0.45f to Color.Transparent)
    val rim = Rim(size, radius, bright = 0.32f, dim = 0.10f, width = 1.dp.toPx())
    val blur = 12.dp.toPx()
    val drop = 5.dp.toPx()
    onDrawWithContent {
        val lit = lit()
        if (lit > 0f) {
            // Fades in at full size, so it's rendered once. See [shadowOutside].
            shadowOutside(radius, blur = blur, dropY = drop, alpha = 0.38f * lit)
            drawRoundRect(body, cornerRadius = radius, alpha = lit)
            drawContent()
            drawRoundRect(sheen, cornerRadius = radius, alpha = lit)
            rim.draw(this, lit)
        } else {
            drawContent()
        }
    }
}

/** [lit] is read while drawing, see [tileSurface]. */
fun Modifier.buttonGlass(backdrop: ImageBitmap?, screen: IntSize, lit: () -> Float, corner: Dp): Modifier =
    drawWithCache {
        val radius = CornerRadius(corner.toPx())
        val rim = Rim(size, radius, bright = 0.32f, dim = 0.10f, width = 1.dp.toPx())
        val blur = 14.dp.toPx()
        val drop = 7.dp.toPx()
        onDrawWithContent {
            val lit = lit()
            if (lit > 0f) shadowOutside(radius, blur = blur, dropY = drop, alpha = 0.45f * lit)
            drawContent()
            if (lit > 0f) {
                drawRoundRect(Color.White.copy(alpha = 0.10f), cornerRadius = radius, alpha = lit)
                rim.draw(this, lit)
            }
        }
    }.dockGlass(backdrop, screen, corner, rimStrength = 1.6f) // brighter rim: it sits alone on the wallpaper

/** Rim highlight, brightest at the top-left. Made once per size, then drawn at any strength. */
private class Rim(size: Size, radius: CornerRadius, bright: Float, dim: Float, private val width: Float) {
    private val inset = width / 2
    private val brush = Brush.linearGradient(
        0f to Color.White.copy(alpha = bright),
        0.5f to Color.White.copy(alpha = dim),
        1f to Color.White.copy(alpha = (bright + dim) / 2.5f),
        start = Offset.Zero,
        end = Offset(size.width, size.height),
    )
    private val topLeft = Offset(inset, inset)
    private val rimSize = size.copy(width = size.width - width, height = size.height - width)
    private val corner = CornerRadius(radius.x - inset, radius.y - inset)
    private val stroke = Stroke(width)

    fun draw(scope: DrawScope, alpha: Float) =
        scope.drawRoundRect(brush, topLeft, rimSize, corner, alpha = alpha, style = stroke)
}
