package mon.launcher

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import mon.launcher.core.PixelSize
import java.io.File
import java.io.InputStream
import kotlin.concurrent.withLock

/** The permission that lets the launcher read images in Download. It was renamed in Android 13. */
val photoPermission: String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) android.Manifest.permission.READ_MEDIA_IMAGES
    else android.Manifest.permission.READ_EXTERNAL_STORAGE

/** Where video wallpapers' glass frames are kept. See [BlurTrack]. */
fun blurTrackRoot(context: Context) = File(context.filesDir, "wallpaper-track")

/** Where the pictures made from each wallpaper are kept. See [Wallpaper.load]. */
fun wallpaperCacheRoot(context: Context) = File(context.filesDir, "wallpaper")

/** Android 13 and later split reading videos from reading images. */
val mediaPermissions: List<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) listOf(photoPermission, android.Manifest.permission.READ_MEDIA_VIDEO)
    else listOf(photoPermission)

/**
 * Wallpapers live in app storage, so deleting needs no extra permission.
 * Uninstalling the launcher removes them.
 */
class WallpaperLibrary(private val context: Context) {
    val folder = File(context.filesDir, "wallpapers")
    // Deprecated, but reading files directly with the photo permission needs the real path.
    // A hardcoded /sdcard/Download is wrong on some devices.
    @Suppress("DEPRECATION")
    private val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    private val prefs = context.getSharedPreferences("wallpapers", Context.MODE_PRIVATE)
    private val thumbDir = File(context.cacheDir, "wallpaper-thumbs")
    /** Limited by memory, not count. A 480-wide thumbnail is about 0.5 MB, so this holds about 24. */
    private val thumbs = object : LruCache<String, ImageBitmap>(12 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.asAndroidBitmap().allocationByteCount / 1024
    }

    /** Only runs once, so a deleted default doesn't come back. */
    fun seedDefault() {
        if (prefs.getBoolean(SEEDED, false)) return
        if (list().isEmpty()) {
            runCatching {
                folder.mkdirs()
                context.resources.openRawResource(R.raw.default_wallpaper).use { input ->
                    File(folder, DEFAULT_NAME).outputStream().use { input.copyTo(it) }
                }
            }.onFailure { logProblem("Couldn't add the default wallpaper", it) }
        }
        prefs.edit().putBoolean(SEEDED, true).apply()
    }

    /** Newest first. */
    fun list(): List<File> = images(folder, depth = 1).sortedByDescending { it.lastModified() }

    /** Skips files already in the library (same name and size). */
    fun inDownloads(): List<File> {
        val have = list().map { it.name to it.length() }.toSet()
        return images(downloads, depth = 3)
            .filter { (it.name to it.length()) !in have }
            // Films and other videos too large to be a wallpaper aren't offered.
            .filter { !isVideoFile(it) || it.length() <= MAX_VIDEO_BYTES }
            .sortedByDescending { it.lastModified() }
    }

    /** Copies a file from Download into the library. Throws like [save]. */
    fun import(file: File, isActive: () -> Boolean = { true }, onStep: (Step, Float) -> Unit = { _, _ -> }): File {
        if (isVideoFile(file)) {
            // Checked before it's copied: a film in Download is refused straight away.
            if (file.length() > MAX_VIDEO_BYTES) throw IllegalArgumentException("Video is larger than ${MAX_VIDEO_BYTES / 1_000_000} MB")
            checkVideo(file)
        }
        return file.inputStream().use { save(file.name, it, isActive = isActive, onStep = onStep) }
    }

    /** [Glass]: a video's glass frames are being made. [Picture]: what the TV shows of the file is, see [prepare]. */
    enum class Step { Glass, Picture }

    /**
     * Makes what the TV shows of [file] now, so it's there the moment the file is reported as arrived:
     * its thumbnail, and with [asWallpaper] the wallpaper pictures. For a large photo each takes a second
     * or more. Nothing is lost if this fails: they're made again when first shown. Blocks.
     */
    fun prepare(file: File, asWallpaper: Boolean) {
        runCatching {
            val cached = thumbFile(file)
            if (!cached.exists()) decodeSmall(file)?.let { small ->
                writeThumb(cached, small)
                small.recycle()
            }
        }.onFailure { logProblem("Couldn't make a thumbnail for ${file.name}", it) }
        if (!asWallpaper) return
        runCatching {
            Wallpaper.load(wallpaperCacheRoot(context), file)?.let { loaded ->
                loaded.saveToCache?.invoke()
                // Only the saved copies were wanted. The launcher reads them when it sets the wallpaper.
                loaded.images.run { listOf(sharp, glass, heavy) }.forEach { it.recycle() }
            }
        }.onFailure { logProblem("Couldn't prepare wallpaper ${file.name}", it) }
    }

    /**
     * Throws and keeps nothing if [data] is too large, isn't a readable image or a video this TV can play,
     * ends before [expectedBytes] (an upload that was cut off), or [isActive] turns false (it was cancelled).
     * [onStep]: what's being done to a video after it's saved, and how far along (0..1).
     */
    fun save(
        name: String,
        data: InputStream,
        expectedBytes: Long? = null,
        isActive: () -> Boolean = { true },
        onStep: (Step, Float) -> Unit = { _, _ -> },
    ): File {
        folder.mkdirs()
        val target = uniqueName(safeName(name))
        val video = isVideoFile(target)
        val limitBytes = if (video) MAX_VIDEO_BYTES else MAX_BYTES
        try {
            target.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = data.read(buffer)
                    if (n < 0) break
                    if (!isActive()) throw IllegalArgumentException(CANCELLED)
                    total += n
                    if (total > limitBytes) throw IllegalArgumentException("${if (video) "Video" else "Image"} is larger than ${limitBytes / 1_000_000} MB")
                    out.write(buffer, 0, n)
                }
                if (expectedBytes != null && total != expectedBytes) throw IllegalArgumentException("The upload was cut off")
            }
            if (video) videoDecoderTurn.withLock { checkVideo(target) }
            else if (!isImage(target)) throw IllegalArgumentException("Not an image the TV can read")
            if (!video) return target
            // The glass frames are made now, so the glass follows the video from the first time it plays.
            // If this fails, they're made again when the video is shown.
            BlurTrack.load(context, blurTrackRoot(context), target, videoDurationMs(target), isActive) { onStep(Step.Glass, it) }
            if (!isActive()) throw IllegalArgumentException(CANCELLED)
            return target
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    enum class Export { Saved, AlreadyThere, Failed }

    /** A copy in Download survives uninstalling the launcher. */
    fun exportToDownloads(file: File): Export {
        if (File(downloads, file.name).let { it.exists() && it.length() == file.length() }) return Export.AlreadyThere
        return if (copyToDownloads(file)) Export.Saved else Export.Failed
    }

    private fun copyToDownloads(file: File): Boolean = runCatching {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            put(MediaStore.Downloads.MIME_TYPE, mimeType(file))
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching false
        try {
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: error("couldn't open $uri")
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            true
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }.onFailure { logProblem("Couldn't save ${file.name} to Download", it) }.getOrDefault(false)

    private fun mimeType(file: File) = when (file.extension.lowercase()) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        else -> "image/jpeg"
    }

    /** Only deletes files in the library folder. Returns true if the file is gone. */
    fun delete(file: File): Boolean = file.parentFile == folder && (file.delete() || !file.exists())

    /** Drops the in-memory thumbnails. They come back quickly from the disk cache. */
    fun clearThumbnails() = thumbs.evictAll()

    /** Cached on disk and in memory. */
    suspend fun thumbnail(file: File): ImageBitmap? = try {
        loadThumbnail(file)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        logProblem("Couldn't make a thumbnail for ${file.name}", e)
        null
    }

    private suspend fun loadThumbnail(file: File): ImageBitmap? {
        val key = wallpaperVersion(file)
        thumbs.get(key)?.let { return it }
        return withContext(THUMBNAIL_DECODER) {
            val cached = thumbFile(file)
            val bitmap = (if (cached.exists()) BitmapFactory.decodeFile(cached.path) else null)
                // A video's frame may wait a minute for glass frames to finish. On a thread of its own,
                // so photos' thumbnails don't wait behind it.
                ?: (if (isVideoFile(file)) withContext(VIDEO_THUMBNAIL_DECODER) { decodeSmall(file) } else decodeSmall(file))?.also { small -> runCatching { writeThumb(cached, small) } }
            bitmap?.drawOnly()?.asImageBitmap()?.also { it.prepareToDraw(); thumbs.put(key, it) }
        }
    }

    /** "#2": made with ImageDecoder, so phone photos are upright. Older thumbnails are made again. */
    private fun thumbFile(file: File) = File(thumbDir, Integer.toHexString("${wallpaperVersion(file)}#2".hashCode()) + ".jpg")

    private fun writeThumb(cached: File, small: Bitmap) {
        thumbDir.mkdirs()
        cached.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 88, it) }
    }

    /** Thumbnails are shown at 16:9, so they're decoded straight to that shape: nothing visible is lost. */
    private fun decodeSmall(file: File): Bitmap? =
        if (isVideoFile(file)) videoFrame(file, 0, THUMB_WIDTH, THUMB_WIDTH * 9 / 16)
        else decodeScreenSized(file, PixelSize(THUMB_WIDTH, THUMB_WIDTH * 9 / 16), MAX_DECODE_PIXELS)

    private fun images(dir: File, depth: Int): List<File> {
        if (depth <= 0) return emptyList()
        return dir.listFiles().orEmpty().flatMap {
            when {
                it.isDirectory && !it.name.startsWith(".") -> images(it, depth - 1)
                it.isFile && it.extension.lowercase() in EXTENSIONS -> listOf(it)
                else -> emptyList()
            }
        }
    }

    private fun isImage(file: File): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        return bounds.outWidth > 0 && bounds.outHeight > 0
    }

    private fun safeName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().trimStart('.')
        val ext = base.substringAfterLast('.', "").lowercase()
        return when {
            base.isEmpty() -> "wallpaper.jpg"
            ext in EXTENSIONS -> base
            else -> "$base.jpg"
        }
    }

    private fun uniqueName(name: String): File {
        var file = File(folder, name)
        var n = 2
        while (file.exists()) {
            file = File(folder, "${name.substringBeforeLast('.')}-$n.${name.substringAfterLast('.')}")
            n++
        }
        return file
    }

    private companion object {
        /**
         * Thumbnails decode two at a time. Plain IO allows 64 at once, so opening the wallpaper page
         * with many photos decoded every visible one together: a burst of CPU and memory.
         */
        @OptIn(ExperimentalCoroutinesApi::class)
        val THUMBNAIL_DECODER = Dispatchers.IO.limitedParallelism(2)
        @OptIn(ExperimentalCoroutinesApi::class)
        val VIDEO_THUMBNAIL_DECODER = Dispatchers.IO.limitedParallelism(1)
        const val CANCELLED = "Cancelled"
        val EXTENSIONS = setOf("jpg", "jpeg", "png", "webp") + VIDEO_EXTENSIONS
        const val THUMB_WIDTH = 480
        const val MAX_BYTES = 60_000_000L
        const val MAX_VIDEO_BYTES = 200_000_000L
        const val SEEDED = "seeded_default"
        const val DEFAULT_NAME = "default.jpg"
    }
}
