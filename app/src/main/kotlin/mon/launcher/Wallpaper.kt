package mon.launcher

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import mon.launcher.core.PixelSize
import mon.launcher.core.decodePlan
import java.io.File

/**
 * [sharp] is 1920x1080.
 * [glass] is a light blur, for the dock and settings button.
 * [heavy] is a strong blur, for the grid, panels and upload page.
 * For a video, all three come from its first frame: the still shown until the video starts.
 *
 * The [ImageBitmap] wrappers are made once and live exactly as long as this object, so Compose sees the
 * same image on every frame and the bitmaps are freed together when the wallpaper is replaced.
 */
class WallpaperImages(
    val sharp: Bitmap,
    val glass: Bitmap,
    val heavy: Bitmap,
    val version: String,
    /** Set for a video wallpaper. The three pictures are then made from its first frame. */
    val video: VideoWallpaper? = null,
) {
    val sharpImage: ImageBitmap = sharp.asImageBitmap()
    val glassImage: ImageBitmap = glass.asImageBitmap()
    val heavyImage: ImageBitmap = heavy.asImageBitmap()
}

/**
 * A copy kept only on the GPU, for pictures that are only ever drawn. A normal bitmap that gets drawn
 * exists twice, in app memory and as a GPU texture. Can't be read back (getPixels, compress), so only
 * for finished pictures. Returns this bitmap if the copy can't be made.
 */
internal fun Bitmap.drawOnly(): Bitmap =
    if (config == Bitmap.Config.HARDWARE) this else copy(Bitmap.Config.HARDWARE, false) ?: this

/** Changes when the file is replaced or edited. */
fun wallpaperVersion(file: File) = "${file.path}:${file.lastModified()}:${file.length()}"

/**
 * Six 1080p screens, about 50 MB.
 * Lets a 12 MP portrait photo decode at full size, so it stays sharp after cropping.
 */
internal const val MAX_DECODE_PIXELS = 6L * 1920 * 1080

/**
 * Decodes [file] straight into a [target]-shaped picture: scaled down and center-cropped by the decoder,
 * so the full-size photo is never in memory (a 12 MP photo used to need about 50 MB, plus copies).
 * ImageDecoder also turns phone photos upright from their EXIF orientation, which BitmapFactory ignores.
 * The result can be smaller than [target] for small pictures. Null if it can't be read.
 */
internal fun decodeScreenSized(file: File, target: PixelSize, maxPixels: Long): Bitmap? = runCatching {
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
        // Software, because the blurs read the pixels.
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        // info.size is already upright.
        val plan = decodePlan(PixelSize(info.size.width, info.size.height), target, maxPixels)
        decoder.setTargetSize(plan.scaled.width, plan.scaled.height)
        decoder.crop = Rect(plan.cropLeft, plan.cropTop, plan.cropLeft + plan.crop.width, plan.cropTop + plan.crop.height)
    }
}.onFailure { logProblem("Couldn't decode ${file.name}", it) }.getOrNull()

/** Shrinks [src] by [shrink] and box-blurs it twice. Kept small: drawing it stretched blurs it more. */
internal fun blurSmall(src: Bitmap, shrink: Int, radius: Int): Bitmap {
    val small = if (shrink == 1) src else Bitmap.createScaledBitmap(src, src.width / shrink, src.height / shrink, true)
    return Wallpaper.boxBlur(Wallpaper.boxBlur(small, radius), radius)
}

object Wallpaper {
    private const val WIDTH = 1920
    private const val HEIGHT = 1080

    /** Wallpapers kept in the cache. */
    private const val CACHED = 4

    /** 2: decoded with ImageDecoder, so phone photos are upright. */
    private const val CACHE_FORMAT = 2

    /**
     * The pictures, and for a newly processed wallpaper, [saveToCache] to call after showing them.
     */
    class Loaded(val images: WallpaperImages, val saveToCache: (() -> Unit)?)

    /**
     * Returns null if [file] can't be read.
     * Results are cached under [cacheRoot]. Decoding and blurring a large photo takes seconds, and
     * writing the cache takes a while too, so a new wallpaper is shown first and saved after.
     */
    fun load(cacheRoot: File, file: File): Loaded? {
        if (!file.canRead()) return null
        val video = if (isVideoFile(file)) VideoWallpaper(file, videoDurationMs(file)) else null
        val version = wallpaperVersion(file)
        // The processing format is part of the key, so pictures cached before a change are made again.
        val stamp = "$version#$CACHE_FORMAT"
        val dir = File(cacheRoot, Integer.toHexString(stamp.hashCode()))
        readCache(dir, stamp, version, video)?.let { dir.setLastModified(System.currentTimeMillis()); return Loaded(it, null) }
        val poster = if (video != null) {
            // If no decoder is free because a wallpaper is playing, once more with it stopped.
            val frame = videoFrame(file, 0, WIDTH, HEIGHT) ?: PlayingVideo.stoppedWhile { videoFrame(file, 0, WIDTH, HEIGHT) }
            if (frame == null) {
                logProblem("Couldn't read the first frame of ${file.name}")
                return null
            }
            frame
        } else null
        val fresh = decode(file, poster) ?: return null
        return Loaded(fresh.toImages(version, video)) {
            runCatching {
                writeCache(dir, stamp, fresh)
                prune(cacheRoot)
            }.onFailure { logProblem("Couldn't cache wallpaper ${file.name}", it) }
        }
    }

    private fun prune(cacheRoot: File) {
        cacheRoot.listFiles().orEmpty()
            .filter { it.isDirectory }
            .sortedByDescending { it.lastModified() }
            .drop(CACHED)
            .forEach { it.deleteRecursively() }
    }

    private class Processed(val sharp: Bitmap, val glassSmall: Bitmap, val heavySmall: Bitmap) {

        // The heavy blur stays a normal bitmap: the upload page compresses it, and it's tiny.
        fun toImages(version: String, video: VideoWallpaper?) = WallpaperImages(
            sharp = sharp.drawOnly(),
            glass = glassSmall.drawOnly(),
            heavy = heavySmall,
            version = version,
            video = video,
        )
    }

    /** Decodes straight to a GPU-only bitmap, see [drawOnly]. */
    private val drawOnlyDecode get() = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.HARDWARE }

    private fun readCache(dir: File, stamp: String, version: String, video: VideoWallpaper?): WallpaperImages? = runCatching {
        if (File(dir, "stamp").readText() != stamp) return null
        Processed(
            sharp = BitmapFactory.decodeFile(File(dir, "sharp.jpg").path, drawOnlyDecode) ?: return null,
            glassSmall = BitmapFactory.decodeFile(File(dir, "glass.png").path, drawOnlyDecode) ?: return null,
            heavySmall = BitmapFactory.decodeFile(File(dir, "heavy.png").path) ?: return null,
        ).toImages(version, video)
    }.getOrNull()

    private fun writeCache(dir: File, stamp: String, images: Processed) {
        dir.mkdirs()
        File(dir, "stamp").delete()
        File(dir, "sharp.jpg").outputStream().use { images.sharp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        File(dir, "glass.png").outputStream().use { images.glassSmall.compress(Bitmap.CompressFormat.PNG, 100, it) }
        File(dir, "heavy.png").outputStream().use { images.heavySmall.compress(Bitmap.CompressFormat.PNG, 100, it) }
        File(dir, "stamp").writeText(stamp) // written last, so a partial cache is never read
    }

    /** [poster]: a video's first frame, already screen-sized. Null for a picture. */
    private fun decode(file: File, poster: Bitmap?): Processed? {
        val decoded = poster ?: decodeScreenSized(file, PixelSize(WIDTH, HEIGHT), MAX_DECODE_PIXELS) ?: return null
        val sharp = if (decoded.width == WIDTH && decoded.height == HEIGHT) {
            decoded
        } else {
            // Small or extreme pictures come out smaller than the screen.
            Bitmap.createScaledBitmap(decoded, WIDTH, HEIGHT, true)
        }
        return Processed(
            sharp = sharp,
            glassSmall = blurSmall(sharp, shrink = 2, radius = 3),
            heavySmall = blurSmall(sharp, shrink = 24, radius = 4),
        )
    }


    internal fun boxBlur(src: Bitmap, radius: Int): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h).also { src.getPixels(it, 0, w, 0, 0, w, h) }
        val tmp = IntArray(w * h)
        pass(pixels, tmp, w, h, radius, horizontal = true)
        pass(tmp, pixels, w, h, radius, horizontal = false)
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    internal fun pass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val lines = if (horizontal) h else w
        val length = if (horizontal) w else h
        for (line in 0 until lines) {
            for (i in 0 until length) {
                var red = 0; var green = 0; var blue = 0; var n = 0
                for (k in -r..r) {
                    val j = (i + k).coerceIn(0, length - 1)
                    val p = if (horizontal) src[line * w + j] else src[j * w + line]
                    red += (p shr 16) and 0xFF; green += (p shr 8) and 0xFF; blue += p and 0xFF; n++
                }
                val out = (0xFF shl 24) or ((red / n) shl 16) or ((green / n) shl 8) or (blue / n)
                if (horizontal) dst[line * w + i] = out else dst[i * w + line] = out
            }
        }
    }
}
