package mon.launcher

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mon.launcher.core.Logo
import mon.launcher.core.PixelSize
import mon.launcher.core.Tile
import mon.launcher.core.accentColor
import kotlin.math.ceil

/** [fill] images (banners) cover the whole tile. Others get padding. */
class TileArt(val image: ImageBitmap, val fill: Boolean, private var sample: PixelSample?) {
    /** The logo's color, for the glow around the focused app. Null until it's been worked out, just after the picture shows. */
    var accent by mutableStateOf<Color?>(null)
        private set

    suspend fun findAccent(on: CoroutineDispatcher) {
        val from = sample ?: return
        sample = null
        accent = withContext(on) { Color(accentColor(from.pixels, from.width, from.height)) }
    }
}

/** Every second pixel of a picture: plenty to find its [TileArt.accent], in a quarter of the time. */
class PixelSample(bitmap: Bitmap) {
    val width = bitmap.width / 2
    val height = bitmap.height / 2
    val pixels = IntArray(bitmap.width * bitmap.height).let { all ->
        bitmap.getPixels(all, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        IntArray(width * height) { all[it / width * 2 * bitmap.width + it % width * 2] }
    }
}

/** The sample is taken first: a [drawOnly] picture can't be read back. */
private fun tileArt(bitmap: Bitmap, fill: Boolean): TileArt {
    val sample = PixelSample(bitmap)
    return TileArt(bitmap.drawOnly().asImageBitmap(), fill, sample)
}

/**
 * The pixel sizes tile art is reduced to before it's cached: what the grid tile (the larger tile)
 * shows when focused, at this screen's density.
 */
class TileArtSizes(density: Float) {
    private val width = GRID_TILE.width.value * density * (1 + FOCUS_GROWTH)
    private val height = GRID_TILE.height.value * density * (1 + FOCUS_GROWTH)

    /** Banners, cropped to fill the tile. */
    val fill = PixelSize(ceil(width).toInt(), ceil(height).toInt())

    /** Logos, shown whole inside the tile's padding. */
    val onCard = PixelSize(ceil(width * (1 - 2 * ART_PAD_X)).toInt(), ceil(height * (1 - 2 * ART_PAD_Y)).toInt())
}

/**
 * With an icon pack: pack image, else icon foreground, else TV banner, else full icon.
 * Without a pack: TV banner, else full icon.
 */
class TileImages(
    private val apps: AppSource,
    private val iconPacks: IconPacks,
    private val sizes: TileArtSizes,
    private val scope: CoroutineScope,
) {
    /** Limited by memory, not count: banners and logos differ a lot in size. */
    private val cache = object : LruCache<String, TileArt>(CACHE_KB) {
        override fun sizeOf(key: String, value: TileArt) = value.image.asAndroidBitmap().allocationByteCount / 1024
    }

    /** One at a time, so a cold start keeps the other cores for loading pictures. */
    private val accents = Dispatchers.Default.limitedParallelism(1)

    /** Tiles with no picture at all, so they aren't loaded again each time they come on screen. */
    private val noArt = HashSet<String>()

    /** Goes up when pictures are dropped because an app or the icon pack changed. Tiles load again when it does. */
    var changes by mutableIntStateOf(0)
        private set

    var pack: String? = null
        set(value) {
            if (value == field) return
            field = value
            cache.evictAll()
            noArt.clear()
            // A tile the pack has no logo for is the same before and after, so it wouldn't load again by itself.
            changes++
        }

    /** Lets tiles draw on their first frame. */
    fun peek(tile: Tile): TileArt? = cache.get(key(tile))

    /** True if loading [tile]'s picture found none. */
    fun hasNoArt(tile: Tile): Boolean = key(tile) in noArt

    /** After an app is installed, updated or removed: its banner or icon may have changed. */
    fun forget(packageName: String) {
        cache.snapshot().keys.filter { packageOf(it) == packageName }.forEach { cache.remove(it) }
        noArt.removeAll { packageOf(it) == packageName }
        changes++
    }

    /**
     * Drops every cached picture except [tiles]' (the dock, which shows first on return).
     * The rest load again as the grid opens. Pictures still on screen stay in memory until they leave it.
     */
    fun keepOnly(tiles: List<Tile>) {
        val kept = tiles.mapNotNull { tile -> key(tile).let { key -> cache.get(key)?.let { key to it } } }
        cache.evictAll()
        kept.forEach { (key, art) -> cache.put(key, art) }
    }

    /** Call early, so opening the grid doesn't wait on disk reads. */
    suspend fun preload(tiles: List<Tile>) = tiles.forEach { get(it) }

    /**
     * Loads that have started but not finished, so a tile asked for twice (by [preload] and by the tile
     * itself, at cold start) is loaded once. Only touched on the main thread, like every caller of [get].
     */
    private val inFlight = HashMap<String, Deferred<TileArt?>>()

    suspend fun get(tile: Tile): TileArt? {
        val key = key(tile)
        cache.get(key)?.let { return it }
        if (key in noArt) return null
        inFlight[key]?.let { return it.await() }
        // Runs in the activity's scope, so a tile that leaves the screen doesn't cancel a load
        // another caller is waiting for.
        val load = scope.async(start = CoroutineStart.LAZY) { load(tile, key) }
        inFlight[key] = load
        load.invokeOnCompletion { if (inFlight[key] === load) inFlight.remove(key) }
        return load.await()
    }

    private suspend fun load(tile: Tile, key: String): TileArt? {
        val pack = pack
        val art = withContext(Dispatchers.IO) {
            runCatching {
                val logo = (tile.logo as? Logo.Asset)?.let { asset -> pack?.let { iconPacks.load(it, asset.name, sizes.onCard) } }
                fun onCard(bitmap: Bitmap?) = bitmap?.let { tileArt(it, fill = false) }
                fun banner() = apps.banner(tile.packageName, sizes.fill)?.let { tileArt(it, fill = true) }
                if (pack != null) {
                    onCard(logo) ?: onCard(apps.iconArtwork(tile.packageName, sizes.onCard, transparentOnly = true)) ?: banner()
                        ?: onCard(apps.iconArtwork(tile.packageName, sizes.onCard))
                } else {
                    banner() ?: onCard(apps.iconArtwork(tile.packageName, sizes.onCard))
                }
            }.onFailure { logProblem("Couldn't load tile picture for ${tile.packageName}", it) }.getOrNull()
        } ?: return null.also { noArt += key }
        // Not waited for, so it can't hold up the picture.
        scope.launch { art.findAccent(accents) }
        return art.also { it.image.prepareToDraw(); cache.put(key, it) }
    }

    private fun key(tile: Tile) = "$pack|${tile.packageName}|${tile.logo}"

    private fun packageOf(key: String) = key.split('|').getOrNull(1)

    private companion object {
        /** About 16 MB. At tile size a banner is about 240 KB, so this holds 60+ apps. */
        const val CACHE_KB = 16 * 1024
    }
}
