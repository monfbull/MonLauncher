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

/** The permission that lets the launcher read images in Download. It was renamed in Android 13. */
val photoPermission: String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) android.Manifest.permission.READ_MEDIA_IMAGES
    else android.Manifest.permission.READ_EXTERNAL_STORAGE

/** Where video wallpapers' glass frames are kept. See [BlurTrack]. */
fun blurTrackRoot(context: Context) = File(context.filesDir, "wallpaper-track")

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
            .sortedByDescending { it.lastModified() }
    }

    fun import(file: File): File = file.inputStream().use { save(file.name, it) }

    /**
     * Throws and keeps nothing if [data] is too large, isn't a readable image or a video this TV can play,
     * or ends before [expectedBytes] (an upload that was cut off).
     */
    enum class Step { Converting, Glass }

    /** [onStep]: what's being done to a video after it's saved, and how far along (0..1). */
    fun save(name: String, data: InputStream, expectedBytes: Long? = null, onStep: (Step, Float) -> Unit = { _, _ -> }): File {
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
                    total += n
                    if (total > limitBytes) throw IllegalArgumentException("${if (video) "Video" else "Image"} is larger than ${limitBytes / 1_000_000} MB")
                    out.write(buffer, 0, n)
                }
                if (expectedBytes != null && total != expectedBytes) throw IllegalArgumentException("The upload was cut off")
            }
            if (video) checkVideo(target)
            else if (!isImage(target)) throw IllegalArgumentException("Not an image the TV can read")
            if (!video) return target
            val result = if (needsConversion(target)) convert(target) { onStep(Step.Converting, it) } else target
            // The glass frames are made now, so the glass follows the video from the first time it plays.
            // If this fails, they're made again when the video is shown.
            videoDurationMs(result)?.let { duration ->
                BlurTrack.load(blurTrackRoot(context), result, duration) { onStep(Step.Glass, it) }
            }
            return result
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    /** Replaces [original] with a 1080p copy. See [convertVideo]. */
    private fun convert(original: File, onProgress: (Float) -> Unit): File {
        val temp = File(context.cacheDir, "converting.mp4")
        try {
            temp.delete()
            onProgress(0f)
            convertVideo(context, original, temp, onProgress)
            val result = uniqueName(original.nameWithoutExtension + ".mp4")
            if (!temp.renameTo(result)) {
                temp.copyTo(result, overwrite = true)
            }
            original.delete()
            return result
        } finally {
            temp.delete()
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
            // "#2": made with ImageDecoder, so phone photos are upright. Older thumbnails are made again.
            val cached = File(thumbDir, Integer.toHexString("$key#2".hashCode()) + ".jpg")
            val bitmap = (if (cached.exists()) BitmapFactory.decodeFile(cached.path) else null)
                ?: decodeSmall(file)?.also { small ->
                    runCatching {
                        thumbDir.mkdirs()
                        cached.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                    }
                }
            bitmap?.drawOnly()?.asImageBitmap()?.also { it.prepareToDraw(); thumbs.put(key, it) }
        }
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
        val EXTENSIONS = setOf("jpg", "jpeg", "png", "webp") + VIDEO_EXTENSIONS
        const val THUMB_WIDTH = 480
        const val MAX_BYTES = 60_000_000L
        const val MAX_VIDEO_BYTES = 200_000_000L
        const val SEEDED = "seeded_default"
        const val DEFAULT_NAME = "default.jpg"
    }
}
