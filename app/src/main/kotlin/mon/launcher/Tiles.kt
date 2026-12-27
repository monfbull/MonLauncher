package mon.launcher

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mon.launcher.core.Tile

private val tileShape = RoundedCornerShape(TILE_CORNER)
/** Light blue, so it reads as news rather than an error. */
private val BADGE = Color(0xFF5AC8FA)

/** Focus within this time of a tile appearing snaps instead of animating. */
private const val INITIAL_FOCUS_MS = 600L

/** How much a focused tile grows (10%). */
const val FOCUS_GROWTH = 0.10f

/** Logos (art that isn't a full banner) sit inside this much padding on each side, as a fraction of the tile. */
const val ART_PAD_X = 0.15f
const val ART_PAD_Y = 0.2f

/** The glow around the focused app, picked in Settings. Null when it's off. */
val LocalFocusGlow = staticCompositionLocalOf<FocusGlow?> { null }

@Composable
fun AppTile(
    tile: Tile,
    size: DpSize,
    images: TileImages,
    requester: FocusRequester,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
    /** The app is being moved: the glow goes away, as the lift and the arrows show which app it is. */
    moving: Boolean = false,
) {
    // Null while loading. Loads again when the app changes (an update can bring a new banner).
    val shown by produceState(
        images.peek(tile)?.let(::Shown) ?: Shown(null).takeIf { images.hasNoArt(tile) },
        tile,
        images.changes,
    ) { value = Shown(images.get(tile)) }
    val glow = LocalFocusGlow.current?.takeIf { !moving }?.let { choice ->
        // White for an app with no picture. Null until the picture's color is known.
        choice.color ?: shown?.let { if (it.art == null) Color.White else it.art.accent }
    }
    FocusableTile(size, requester, onClick, onLongPress, modifier, opensApp = true, glow = glow) {
        shown?.let { TileContent(tile, it.art, size) }
    }
}

/** A finished load. [art] is null if the app has no picture. */
private class Shown(val art: TileArt?)

@Composable
private fun TileContent(tile: Tile, art: TileArt?, size: DpSize) {
    if (art == null) {
        // No banner or icon: the app's name, so the tile isn't blank.
        BasicText(
            tile.label,
            Modifier.padding(horizontal = 10.dp),
            style = TextStyle(color = Color.White, fontFamily = Inter, fontWeight = FontWeight.Medium, fontSize = 15.sp, textAlign = TextAlign.Center),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        return
    }
    if (art.fill) {
        Image(art.image, tile.label, Modifier.fillMaxSize().clip(tileShape), contentScale = ContentScale.Crop)
        return
    }
    art.image.let {
        Image(
            it,
            tile.label,
            Modifier.fillMaxSize().padding(horizontal = size.width * ART_PAD_X, vertical = size.height * ART_PAD_Y),
            contentScale = ContentScale.Fit,
        )
    }
}

@Composable
fun TextTile(
    text: String,
    size: DpSize,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    requester: FocusRequester = remember { FocusRequester() },
) {
    FocusableTile(size, requester, onClick, onLongPress = {}, modifier) {
        BasicText(
            text,
            style = TextStyle(color = Color.White, fontFamily = Inter, fontWeight = FontWeight.Medium, fontSize = 15.sp, textAlign = TextAlign.Center),
        )
    }
}

/** [image] is null while loading. */
@Composable
fun PhotoTile(
    image: ImageBitmap?,
    description: String,
    size: DpSize,
    requester: FocusRequester,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
    /** Marks a video with a play symbol. */
    video: Boolean = false,
) {
    FocusableTile(
        size, requester, onClick, onLongPress, modifier,
        surface = { lit -> tileSurface(lit, TILE_CORNER, rimBright = 0.7f) },
    ) {
        image?.let { Image(it, description, Modifier.fillMaxSize().clip(tileShape), contentScale = ContentScale.Crop) }
        if (video) {
            Box(
                Modifier.align(Alignment.BottomStart).padding(8.dp).size(26.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center,
            ) {
                BasicText("▶", style = TextStyle(color = Color.White, fontSize = 11.sp))
            }
        }
    }
}

@Composable
fun SettingsButton(
    backdrop: ImageBitmap?,
    screen: IntSize,
    requester: FocusRequester,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** A small dot that says Settings has something new, like an update. */
    badge: Boolean = false,
) {
    val corner = SETTINGS_BUTTON.width / 2
    FocusableTile(
        SETTINGS_BUTTON, requester, { onClick() }, onLongPress = {}, modifier,
        corner = corner,
        glow = LocalFocusGlow.current?.let { it.color ?: Color.White },
        surface = { lit -> buttonGlass(backdrop, screen, lit, corner) },
    ) {
        Image(painterResource(R.drawable.ic_settings), "Settings", Modifier.size(26.dp), alpha = 0.9f)
        if (badge) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 9.dp, end = 9.dp)
                    .size(9.dp)
                    .clip(RoundedCornerShape(50))
                    .background(BADGE),
            )
        }
    }
}

/**
 * Grows when focused.
 * Shrinks a little while OK is held.
 * Calls [onLongPress] if OK is held long enough.
 */
@Composable
private fun FocusableTile(
    size: DpSize,
    requester: FocusRequester,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
    corner: Dp = TILE_CORNER,
    opensApp: Boolean = false,
    /** The color of the glow when focused. Null for no glow. */
    glow: Color? = null,
    /** [lit] gives 0 (not focused) to 1 (focused). Read it only while drawing, so animating doesn't recompose. */
    surface: Modifier.(lit: () -> Float) -> Modifier = { lit -> tileSurface(lit, corner) },
    content: @Composable BoxScope.() -> Unit,
) {
    val sounds = LocalSounds.current
    var focused by remember { mutableStateOf(false) }
    var pressing by remember { mutableStateOf(false) }
    var longPressed by remember { mutableStateOf(false) }
    val shownAt = remember { SystemClock.uptimeMillis() }
    val litAnim = remember { Animatable(0f) }
    LaunchedEffect(focused) {
        val target = if (focused) 1f else 0f
        if (focused && SystemClock.uptimeMillis() - shownAt < INITIAL_FOCUS_MS) litAnim.snapTo(target)
        else litAnim.animateTo(target, tween(180))
    }
    val lit = { litAnim.value }
    val dip by animateFloatAsState(if (pressing && !longPressed) 0.93f else 1f, tween(110), label = "tileDip")

    Box(
        modifier
            .size(size)
            .graphicsLayer {
                val scale = (1f + FOCUS_GROWTH * lit()) * dip
                scaleX = scale
                scaleY = scale
            }
            .focusGlow(glow, lit, corner)
            .surface(lit)
            .focusRequester(requester)
            .onFocusChanged {
                if (it.isFocused && !focused) sounds?.focusMoved()
                focused = it.isFocused
                if (!it.isFocused) {
                    pressing = false
                    longPressed = false
                }
            }
            .onKeyEvent { event ->
                if (!event.isSelect) return@onKeyEvent false
                when (event.type) {
                    KeyEventType.KeyDown -> {
                        if (event.nativeKeyEvent.repeatCount == 0) {
                            pressing = true
                            longPressed = false
                        } else if (event.nativeKeyEvent.isLongPress && pressing && !longPressed) {
                            longPressed = true
                            onLongPress()
                        }
                        true
                    }
                    KeyEventType.KeyUp -> {
                        if (pressing && !longPressed) {
                            if (opensApp) sounds?.opened() else sounds?.clicked()
                            onClick()
                        }
                        pressing = false
                        longPressed = false
                        true
                    }
                    else -> false
                }
            }
            .focusable(),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}
