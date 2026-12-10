package mon.launcher

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.MediaExtractorCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil
import kotlin.math.roundToInt

/** The TV's memory in bytes, as Android reports it: a little under what's on the box. */
fun totalMemory(context: Context): Long {
    val info = ActivityManager.MemoryInfo()
    context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
    return info.totalMem
}

/**
 * True on a TV with less memory than the 2 GB onn, the smallest TV video wallpapers have been tried on
 * (it reports 1.97 GB). A playing video keeps a decoder and its frames in memory the whole time Home is
 * showing, which such a TV may not have to spare. Only a warning is shown: the video is still allowed.
 */
fun lowMemoryForVideo(context: Context): Boolean =
    context.getSystemService(ActivityManager::class.java).isLowRamDevice || totalMemory(context) < 1_800_000_000L

/** Shown wherever a video wallpaper can be picked or sent, on a TV where [lowMemoryForVideo]. */
const val LOW_MEMORY_VIDEO_WARNING = "This TV has less than 2 GB of memory. A video wallpaper may make it slow. Photos won't."

internal val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "mov", "webm", "mkv")

fun isVideoFile(file: File) = file.extension.lowercase() in VIDEO_EXTENSIONS

/** Longest clip accepted. A little over a minute, so a clip trimmed to "1:00" on a phone isn't refused. */
private const val MAX_VIDEO_MS = 61_000L

/**
 * Video wallpapers are 4K at most, and 60 fps at most. Whether this TV can play a clip at its size and
 * speed is then up to its decoder, which [checkVideo] asks: the onn refuses H.264 at 4K and 60 fps.
 * The video plays on a layer of its own under the launcher, so on a 4K screen a 4K clip shows at full sharpness. It needs about four times the decoder
 * memory of 1080p.
 */
private const val MAX_SHORT_SIDE = 2160
private const val MAX_FPS = 60

/**
 * Throws [IllegalArgumentException] with a message for the phone page if the TV can't use [file] as a
 * video wallpaper: no video track, too long, above 4K or 60 fps, or no decoder on this TV for its format.
 * Nothing is converted on the TV: that took minutes, and the phone or computer that sends the clip does it better.
 */
fun checkVideo(file: File) {
    val extractor = MediaExtractor()
    try {
        runCatching { extractor.setDataSource(file.path) }
            .onFailure { throw IllegalArgumentException("Not a video the TV can read") }
        val track = (0 until extractor.trackCount)
            .firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            ?: throw IllegalArgumentException("That file has no video in it")
        val format = extractor.getTrackFormat(track)
        // Some files don't say how long they are or how fast they play (webm and mkv often don't).
        // Then the length is asked for another way, and the speed is measured from the first frames.
        val durationMs = (if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else 0L)
            .takeIf { it > 0 } ?: videoDurationMs(file)
        if (durationMs > MAX_VIDEO_MS) {
            throw IllegalArgumentException("The video is ${durationMs / 1000} seconds long. Trim it to a minute or less.")
        }
        val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
        val width = format.getInteger(MediaFormat.KEY_WIDTH)
        val height = format.getInteger(MediaFormat.KEY_HEIGHT)
        val stated = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE) }
                .recoverCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE).roundToInt() }.getOrNull()
        } else null
        val fps = stated?.takeIf { it > 0 } ?: measuredFps(extractor, track)
        if (minOf(width, height) > MAX_SHORT_SIDE) {
            throw IllegalArgumentException("The video is ${width}x$height. Export it at 4K or smaller.")
        }
        if ((fps ?: 0) > MAX_FPS + 1) {
            throw IllegalArgumentException("The video is $fps fps. Export it at $MAX_FPS fps or less.")
        }
        // So the decoder check below counts the speed too.
        if (stated == null && fps != null) format.setInteger(MediaFormat.KEY_FRAME_RATE, minOf(fps, MAX_FPS))
        // Declared limits are checked strictly. On the onn, H.264 at 4K and 60 fps (level 5.2) is over them,
        // and its decoder really does refuse to start for such a clip, both for playback and for reading frames.
        if (MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format) == null) {
            val what = "${codecName(mime)} at ${width}x$height" + (fps?.let { " and $it fps" } ?: "")
            throw IllegalArgumentException(
                "The TV can't play $what. Export it at 30 fps, or as HEVC.",
            )
        }
    } finally {
        extractor.release()
    }
}

/** Frames per second, from the times of the first frames of [track]. Null if there are too few to tell. */
private fun measuredFps(extractor: MediaExtractor, track: Int): Int? = runCatching {
    extractor.selectTrack(track)
    val times = ArrayList<Long>()
    while (times.size < 90) {
        val time = extractor.sampleTime
        if (time < 0) break
        times += time
        if (!extractor.advance()) break
    }
    extractor.unselectTrack(track)
    val span = if (times.size < 10) 0L else times.max() - times.min()
    val measured = if (span > 0) ((times.size - 1) * 1_000_000.0 / span).roundToInt() else return@runCatching null
    // A measured speed can be one off. The usual speeds are taken as meant, so a 30 fps clip measured
    // as 31 isn't checked against the decoder as something faster than it is.
    listOf(24, 25, 30, 48, 50, 60).firstOrNull { kotlin.math.abs(it - measured) <= 1 } ?: measured
}.getOrNull()

private fun codecName(mime: String) = when (mime) {
    MediaFormat.MIMETYPE_VIDEO_AVC -> "H.264"
    MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC"
    MediaFormat.MIMETYPE_VIDEO_VP9 -> "VP9"
    MediaFormat.MIMETYPE_VIDEO_AV1 -> "AV1"
    MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION -> "Dolby Vision"
    else -> mime.removePrefix("video/")
}

/**
 * Video length in milliseconds, or 0 if the file doesn't say. Some clips that play fine carry no length
 * (seen with a 4K stock clip), so it's only used to show progress.
 */
fun videoDurationMs(file: File): Long {
    // Doesn't wait for a turn: nothing is decoded, and a wallpaper must load while glass frames are being made.
    val fromFile = withRetriever(file, decodes = false) {
        it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { ms -> ms > 0 }
    }
    if (fromFile != null) return fromFile
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(file.path)
        (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            ?.takeIf { it.containsKey(MediaFormat.KEY_DURATION) }
            ?.getLong(MediaFormat.KEY_DURATION)?.let { it / 1000 }?.takeIf { it > 0 } ?: 0L
    } catch (e: Exception) {
        0L
    } finally {
        extractor.release()
    }
}

/**
 * A frame of [file] at [timeUs], scaled and center-cropped to exactly [width]x[height], the same way the
 * playing video is cropped to the screen. Null if it can't be read.
 */
fun videoFrame(file: File, timeUs: Long, width: Int, height: Int, exact: Boolean = false): Bitmap? =
    withRetriever(file) { coverFrame(it, timeUs, width, height, exact) }

private fun <T> withRetriever(file: File, decodes: Boolean = true, block: (MediaMetadataRetriever) -> T?): T? {
    val retriever = MediaMetadataRetriever()
    // One at a time: each frame read needs a video decoder.
    if (decodes) videoDecoderTurn.lock()
    return try {
        retriever.setDataSource(file.path)
        block(retriever)
    } catch (e: Exception) {
        logProblem("Couldn't read video ${file.name}", e)
        null
    } finally {
        runCatching { retriever.release() }
        if (decodes) videoDecoderTurn.unlock()
    }
}

/**
 * [exact]: the frame at [timeUs] (slow: decodes from the previous keyframe). Otherwise the nearest
 * keyframe at or before it (fast).
 */
private fun coverFrame(retriever: MediaMetadataRetriever, timeUs: Long, width: Int, height: Int, exact: Boolean): Bitmap? {
    var videoW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
    var videoH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
    val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
    if (rotation % 180 != 0) videoW = videoH.also { videoH = videoW }
    // Fit the whole frame into a box at least as big as the target, then cut the middle out.
    val scale = maxOf(width.toFloat() / videoW, height.toFloat() / videoH)
    val fitW = (videoW * scale).roundToInt().coerceAtLeast(width)
    val fitH = (videoH * scale).roundToInt().coerceAtLeast(height)
    val option = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_PREVIOUS_SYNC
    val params = MediaMetadataRetriever.BitmapParams().apply { preferredConfig = Bitmap.Config.ARGB_8888 }
    val frame = retriever.getScaledFrameAtTime(timeUs, option, fitW, fitH, params) ?: return null
    if (frame.width == width && frame.height == height) return frame
    // The retriever keeps the aspect ratio, so one side is the target size and the other is larger.
    val s = maxOf(width.toFloat() / frame.width, height.toFloat() / frame.height)
    val cropW = (width / s).roundToInt().coerceIn(1, frame.width)
    val cropH = (height / s).roundToInt().coerceIn(1, frame.height)
    val cropped = Bitmap.createBitmap(frame, (frame.width - cropW) / 2, (frame.height - cropH) / 2, cropW, cropH)
    val result = if (cropped.width == width && cropped.height == height) cropped else Bitmap.createScaledBitmap(cropped, width, height, true)
    if (result !== frame) frame.recycle()
    return result
}

/**
 * Held while something decodes a video in the background. The onn runs only so many video decoders at
 * once: with a wallpaper playing and glass frames being made, a third one for checking an upload may not start.
 */
internal val videoDecoderTurn = ReentrantLock()

/**
 * Takes the TV's video decoder from the playing wallpaper for a moment. A 4K wallpaper can use up all the
 * decoding the onn has, so reading a frame of another 4K clip, or making its glass frames, fails while it plays.
 */
internal object PlayingVideo {
    private val players = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    /** [lend] is called on the main thread: true to let go of the decoder, false to take it back. */
    fun add(lend: (Boolean) -> Unit) = players.add(lend)

    fun remove(lend: (Boolean) -> Unit) = players.remove(lend)

    /** Runs [block] with the wallpaper stopped. The still poster shows meanwhile. Not for the main thread. */
    fun <T> stoppedWhile(block: () -> T): T = videoDecoderTurn.withLock {
        val stopped = CountDownLatch(1)
        main.post {
            players.forEach { it(true) }
            stopped.countDown()
        }
        stopped.await(3, TimeUnit.SECONDS)
        try {
            block()
        } finally {
            main.post { players.forEach { it(false) } }
        }
    }
}

/**
 * A small blurred copy of every frame of a video, for the dock glass, with each frame's time. Made once per
 * video, at upload or the first time it's shown, by decoding the video from start to end. Kept as JPEGs, one
 * after another in [frames], and read one at a time as the video plays, so only a few are in memory.
 */
class BlurTrack private constructor(
    val frames: File,
    private val times: LongArray,
    private val offsets: LongArray,
    private val sizes: IntArray,
) {
    val count get() = times.size
    val largestFrame = sizes.max()

    /** The frame showing at [presentationUs]: the last one that starts at or before it. */
    fun indexAt(presentationUs: Long): Int {
        var lo = 0
        var hi = times.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (times[mid] <= presentationUs) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** Reads frame [index] as a JPEG from [file], which is [frames] opened, into [into]. Returns its length. */
    fun read(file: RandomAccessFile, index: Int, into: ByteArray): Int {
        file.seek(offsets[index])
        file.readFully(into, 0, sizes[index])
        return sizes[index]
    }

    companion object {
        /** Each frame is stretched to the screen, which blurs it further. */
        const val WIDTH = 320
        const val HEIGHT = 180
        /** 6: read with the player's file reader. 5: shrunk and blurred on the graphics chip. 3: all frames in one file. 2: every frame, 320x180, box blur radius 1 twice. Change when the frames are made differently. */
        private const val FORMAT = 6

        private fun dirFor(root: File, file: File): Pair<File, String> {
            val stamp = "${wallpaperVersion(file)}#$FORMAT"
            return File(root, Integer.toHexString(stamp.hashCode())) to stamp
        }

        /** The track for [file] if it has been made, else null. */
        fun existing(root: File, file: File): BlurTrack? {
            val (dir, stamp) = dirFor(root, file)
            return open(dir, stamp)
        }

        private fun open(dir: File, stamp: String): BlurTrack? = runCatching {
            if (File(dir, "stamp").readText() != stamp) return null
            val track = DataInputStream(File(dir, "index").inputStream().buffered()).use { input ->
                val count = input.readInt()
                if (count <= 0) return null
                val times = LongArray(count)
                val offsets = LongArray(count)
                val sizes = IntArray(count)
                for (i in 0 until count) {
                    times[i] = input.readLong()
                    offsets[i] = input.readLong()
                    sizes[i] = input.readInt()
                }
                BlurTrack(File(dir, "frames"), times, offsets, sizes)
            }
            dir.setLastModified(System.currentTimeMillis())
            track
        }.getOrNull()

        /**
         * Returns the track for [file], making it first if needed. Null if it can't be made.
         * [isActive] is checked between frames, so a superseded job stops early. [onProgress] gets 0..1.
         * [background]: made behind the home screen and the playing video, so it gives way to them.
         * Blocks: not for the main thread.
         */
        fun load(
            context: Context,
            root: File,
            file: File,
            durationMs: Long,
            isActive: () -> Boolean = { true },
            background: Boolean = false,
            onProgress: (Float) -> Unit = {},
        ): BlurTrack? {
            val (dir, stamp) = dirFor(root, file)
            open(dir, stamp)?.let { return it }
            onProgress(0f) // says straight away that the glass is being made
            val started = SystemClock.elapsedRealtime()
            val thread = Process.myTid()
            val priority = Process.getThreadPriority(thread)
            if (background) Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            try {
                // The folder is only touched during this job's turn. A job that was stopped must not clear
                // the folder a newer job for the same video has started to fill.
                videoDecoderTurn.withLock {
                    // Another job may have made it while this one waited.
                    open(dir, stamp)?.let { return it }
                    if (!isActive()) return null
                    dir.deleteRecursively()
                    dir.mkdirs()
                    val made = try {
                        make(context, file, dir, durationMs, isActive, onProgress)
                    } catch (e: Exception) {
                        logProblem("Couldn't make the glass frames for ${file.name}", e)
                        false
                    }
                    if (!made) {
                        dir.deleteRecursively()
                        return null
                    }
                    File(dir, "stamp").writeText(stamp) // last, so a half-made track is never used
                    prune(root, dir, file)
                }
            } finally {
                if (background) Process.setThreadPriority(thread, priority)
            }
            return open(dir, stamp)?.also {
                android.util.Log.i(
                    "MonLauncher",
                    "Made ${it.count} glass frames for ${file.name} in ${SystemClock.elapsedRealtime() - started} ms, " +
                        "${it.frames.length() / 1024} KB",
                )
            }
        }

        /**
         * Removes the glass frames of videos that are no longer in the library, which is the folder [file]
         * is in. Every video still there keeps its frames, so the wallpaper in use never loses them.
         * Only during a turn ([videoDecoderTurn]): a folder being filled has no stamp yet.
         */
        private fun prune(root: File, made: File, file: File) {
            val wanted = file.parentFile?.listFiles().orEmpty().filter { isVideoFile(it) }
                .mapTo(HashSet()) { "${wallpaperVersion(it)}#$FORMAT" }
            root.listFiles().orEmpty().filter { it.isDirectory && it != made }.forEach { dir ->
                val stamp = runCatching { File(dir, "stamp").readText() }.getOrNull()
                if (stamp !in wanted) dir.deleteRecursively()
            }
        }

        /**
         * Decodes every frame of [file] in order and writes each to [dir] as a blurred [WIDTH]x[HEIGHT] picture,
         * cropped like the screen. False if stopped, or the video has no frames.
         *
         * The graphics chip shrinks and blurs the frames ([GlShrinker]). If that doesn't work on a TV, the
         * frames are copied out of the decoder and shrunk here ([FrameShrinker]), which on the onn took
         * about 100 ms a frame: reading a decoder's frame from the app is slow there.
         */
        private fun make(context: Context, file: File, dir: File, durationMs: Long, isActive: () -> Boolean, onProgress: (Float) -> Unit): Boolean {
            val viaGpu = try {
                decodeTo(context, file, dir, durationMs, isActive, onProgress, gpu = true)
            } catch (first: Exception) {
                // Most likely no decoder was free, because the wallpaper is playing.
                logProblem("Couldn't make the glass frames for ${file.name}, trying with the wallpaper stopped", first)
                try {
                    PlayingVideo.stoppedWhile { decodeTo(context, file, dir, durationMs, isActive, onProgress, gpu = true) }
                } catch (e: Exception) {
                    logProblem("Couldn't make the glass frames for ${file.name} on the graphics chip, trying without", e)
                    null
                }
            }
            return viaGpu ?: decodeTo(context, file, dir, durationMs, isActive, onProgress, gpu = false)
        }

        @OptIn(UnstableApi::class)
        private fun decodeTo(
            context: Context,
            file: File,
            dir: File,
            fileDurationMs: Long,
            isActive: () -> Boolean,
            onProgress: (Float) -> Unit,
            gpu: Boolean,
        ): Boolean {
            // The player's own file reader, so the glass frames cover exactly what the player plays. Android's
            // reader stopped a few seconds into some clips (4K stock clips that don't say how long they are),
            // and the glass froze there while the video played on.
            val extractor = MediaExtractorCompat(context.applicationContext)
            var codec: MediaCodec? = null
            var gl: GlShrinker? = null
            val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
            try {
                extractor.setDataSource(Uri.fromFile(file), 0)
                val track = (0 until extractor.trackCount)
                    .first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
                val turned = rotation % 180 != 0
                val durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else fileDurationMs
                val videoW = format.getInteger(MediaFormat.KEY_WIDTH)
                val videoH = format.getInteger(MediaFormat.KEY_HEIGHT)
                val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
                codec = decoder
                if (gpu) {
                    // The decoder turns the picture upright itself when it draws to a surface.
                    gl = GlShrinker(WIDTH, HEIGHT, shownWidth = if (turned) videoH else videoW, shownHeight = if (turned) videoW else videoH)
                    decoder.configure(format, gl.surface, null, 0)
                } else {
                    format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                    decoder.configure(format, null, null, 0)
                }
                decoder.start()
                val info = MediaCodec.BufferInfo()
                val times = ArrayList<Long>()
                val offsets = ArrayList<Long>()
                val sizes = ArrayList<Int>()
                val shrinker = if (gpu) null else FrameShrinker(rotation)
                val pixels = IntArray(if (gpu) 0 else WIDTH * HEIGHT)
                val scratch = IntArray(if (gpu) 0 else WIDTH * HEIGHT)
                val jpeg = ByteArrayOutputStream(32 * 1024)
                var written = 0L
                var inputDone = false
                var fed = 0L
                val fileBytes = file.length().coerceAtLeast(1)
                // Where the time goes, for the log.
                var waitNs = 0L
                var frameNs = 0L
                var saveNs = 0L
                File(dir, "frames").outputStream().buffered(256 * 1024).use { out ->
                    while (true) {
                        if (!isActive()) return false
                        if (!inputDone) {
                            val inIndex = decoder.dequeueInputBuffer(10_000)
                            if (inIndex >= 0) {
                                val size = extractor.readSampleData(decoder.getInputBuffer(inIndex)!!, 0)
                                if (size < 0) {
                                    decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                                    extractor.advance()
                                    fed += size
                                }
                            }
                        }
                        val t0 = System.nanoTime()
                        val outIndex = decoder.dequeueOutputBuffer(info, 10_000)
                        waitNs += System.nanoTime() - t0
                        if (outIndex < 0) continue
                        val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val hasFrame = info.size > 0
                        val t1 = System.nanoTime()
                        if (gl != null) {
                            if (hasFrame) gl.expectFrame()
                            decoder.releaseOutputBuffer(outIndex, hasFrame)
                            if (hasFrame) bitmap.copyPixelsFromBuffer(gl.shrink())
                        } else {
                            if (hasFrame) {
                                val image = decoder.getOutputImage(outIndex) ?: error("The decoder gives no readable frames")
                                image.use { shrinker!!.shrink(it, pixels) }
                                repeat(2) {
                                    Wallpaper.pass(pixels, scratch, WIDTH, HEIGHT, 1, horizontal = true)
                                    Wallpaper.pass(scratch, pixels, WIDTH, HEIGHT, 1, horizontal = false)
                                }
                                bitmap.setPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
                            }
                            decoder.releaseOutputBuffer(outIndex, false)
                        }
                        val t2 = System.nanoTime()
                        frameNs += t2 - t1
                        if (hasFrame) {
                            jpeg.reset()
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, jpeg)
                            jpeg.writeTo(out)
                            times += info.presentationTimeUs
                            offsets += written
                            sizes += jpeg.size()
                            written += jpeg.size()
                            // A file that doesn't say how long it is: by how much of it has been read.
                            onProgress(
                                (if (durationMs > 0) info.presentationTimeUs / 1000f / durationMs else fed.toFloat() / fileBytes)
                                    .coerceIn(0f, 1f),
                            )
                        }
                        saveNs += System.nanoTime() - t2
                        if (end) break
                    }
                }
                if (times.isEmpty()) return false
                DataOutputStream(File(dir, "index").outputStream().buffered()).use { out ->
                    out.writeInt(times.size)
                    for (i in times.indices) {
                        out.writeLong(times[i])
                        out.writeLong(offsets[i])
                        out.writeInt(sizes[i])
                    }
                }
                android.util.Log.i(
                    "MonLauncher",
                    "Glass frames (${if (gpu) "graphics chip" else "copied"}, ${decoder.name}): waiting for the decoder " +
                        "${waitNs / 1_000_000} ms, shrinking and blurring ${frameNs / 1_000_000} ms, saving ${saveNs / 1_000_000} ms",
                )
                return true
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { gl?.close() }
                extractor.release()
                bitmap.recycle()
            }
        }
    }
}

/**
 * Shrinks and blurs a decoder's frames on the graphics chip. The decoder draws each frame to [surface];
 * [shrink] then gives it back as [width]x[height] RGBA, cropped to fill like the screen and blurred like
 * two box blurs of radius 1. The frame never reaches the app at full size.
 *
 * Everything but the constructor's caller thread is its own: made, used and closed on one thread.
 */
private class GlShrinker(private val width: Int, private val height: Int, shownWidth: Int, shownHeight: Int) {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var context = EGL14.EGL_NO_CONTEXT
    private var target = EGL14.EGL_NO_SURFACE
    private val callbacks = HandlerThread("GlassFrames").apply { start() }
    private val arrived = Semaphore(0)
    private val videoTexture: Int
    private val frames: SurfaceTexture
    val surface: Surface
    private val small: Int
    private val smallBuffer: Int
    private val shrinkProgram: Int
    private val blurProgram: Int
    private val matrix = FloatArray(16)
    private val pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
    private val corners = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    /** The part of the picture that fills a [width]x[height] screen: left, bottom, width, height, each 0..1. */
    private val crop: FloatArray

    init {
        try {
            check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 1)) { "No EGL" }
            val configs = arrayOfNulls<EGLConfig>(1)
            val found = IntArray(1)
            EGL14.eglChooseConfig(
                display,
                intArrayOf(
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE,
                ),
                0, configs, 0, 1, found, 0,
            )
            val config = configs[0].takeIf { found[0] > 0 } ?: error("No EGL config")
            context = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
            )
            check(context != EGL14.EGL_NO_CONTEXT) { "No EGL context" }
            target = EGL14.eglCreatePbufferSurface(
                display, config, intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE), 0,
            )
            check(target != EGL14.EGL_NO_SURFACE) { "No EGL surface" }
            check(EGL14.eglMakeCurrent(display, target, target, context)) { "Couldn't use the EGL context" }

            val ids = IntArray(2)
            GLES20.glGenTextures(2, ids, 0)
            videoTexture = ids[0]
            small = ids[1]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexture)
            smooth(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, small)
            smooth(GLES20.GL_TEXTURE_2D)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            val buffers = IntArray(1)
            GLES20.glGenFramebuffers(1, buffers, 0)
            smallBuffer = buffers[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, smallBuffer)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, small, 0)
            check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) { "No framebuffer" }
            shrinkProgram = program(SHRINK_VERTEX, SHRINK_FRAGMENT)
            blurProgram = program(BLUR_VERTEX, BLUR_FRAGMENT)

            frames = SurfaceTexture(videoTexture)
            // On a thread of its own: this one is busy feeding the decoder and has no message loop.
            frames.setOnFrameAvailableListener({ arrived.release() }, Handler(callbacks.looper))
            surface = Surface(frames)
        } catch (e: Throwable) {
            close()
            throw e
        }
        // Like ContentScale.Crop: the middle of the picture, in the screen's shape.
        val shape = width.toFloat() / height
        val shown = shownWidth.toFloat() / shownHeight
        crop = if (shown > shape) floatArrayOf((1 - shape / shown) / 2, 0f, shape / shown, 1f)
            else floatArrayOf(0f, (1 - shown / shape) / 2, 1f, shown / shape)
    }

    private fun smooth(kind: Int) {
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun program(vertex: String, fragment: String): Int {
        val id = GLES20.glCreateProgram()
        for ((kind, source) in listOf(GLES20.GL_VERTEX_SHADER to vertex, GLES20.GL_FRAGMENT_SHADER to fragment)) {
            val shader = GLES20.glCreateShader(kind)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "Shader: ${GLES20.glGetShaderInfoLog(shader)}" }
            GLES20.glAttachShader(id, shader)
        }
        GLES20.glBindAttribLocation(id, 0, "corner")
        GLES20.glLinkProgram(id)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "Program: ${GLES20.glGetProgramInfoLog(id)}" }
        return id
    }

    /** Call just before telling the decoder to draw a frame, then [shrink]. */
    fun expectFrame() = arrived.drainPermits()

    /** Waits for the frame the decoder was told to draw. The result is reused by the next call. */
    fun shrink(): ByteBuffer {
        check(arrived.tryAcquire(5, TimeUnit.SECONDS)) { "The decoder drew no frame" }
        frames.updateTexImage()
        frames.getTransformMatrix(matrix)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, corners)

        // The video, shrunk to the small size: each pixel is the average of the video pixels it covers.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, smallBuffer)
        GLES20.glUseProgram(shrinkProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(shrinkProgram, "video"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(shrinkProgram, "place"), 1, false, matrix, 0)
        GLES20.glUniform4fv(GLES20.glGetUniformLocation(shrinkProgram, "crop"), 1, crop, 0)
        // A quarter of a small pixel, as a share of the whole picture.
        GLES20.glUniform2f(GLES20.glGetUniformLocation(shrinkProgram, "quarter"), crop[2] / width / 4, crop[3] / height / 4)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        // The small picture, blurred.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glUseProgram(blurProgram)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, small)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(blurProgram, "small"), 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(blurProgram, "pixel"), 1f / width, 1f / height)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        pixels.position(0)
        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        pixels.position(0)
        return pixels
    }

    fun close() {
        runCatching { surface.release() }
        runCatching { frames.release() }
        callbacks.quitSafely()
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (target != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, target)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
        }
    }

    private companion object {
        /**
         * The first row drawn is the top of the picture: glReadPixels gives rows from the bottom up, and a
         * bitmap wants them from the top down.
         */
        const val SHRINK_VERTEX = """
            attribute vec2 corner;
            uniform mat4 place;
            uniform vec4 crop;
            uniform vec2 quarter;
            varying vec2 at;
            varying vec2 right;
            varying vec2 up;
            void main() {
                gl_Position = vec4(corner, 0.0, 1.0);
                vec2 spot = vec2(corner.x * 0.5 + 0.5, 0.5 - corner.y * 0.5);
                at = (place * vec4(crop.xy + spot * crop.zw, 0.0, 1.0)).xy;
                right = (place * vec4(quarter.x, 0.0, 0.0, 0.0)).xy;
                up = (place * vec4(0.0, quarter.y, 0.0, 0.0)).xy;
            }
        """

        /** Sixteen samples spread evenly over the small pixel. Each is already the average of up to four video pixels. */
        const val SHRINK_FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES video;
            varying vec2 at;
            varying vec2 right;
            varying vec2 up;
            void main() {
                vec3 sum = vec3(0.0);
                for (int y = 0; y < 4; y++) {
                    for (int x = 0; x < 4; x++) {
                        sum += texture2D(video, at + (float(x) - 1.5) * right + (float(y) - 1.5) * up).rgb;
                    }
                }
                gl_FragColor = vec4(sum / 16.0, 1.0);
            }
        """

        const val BLUR_VERTEX = """
            attribute vec2 corner;
            varying vec2 at;
            void main() {
                gl_Position = vec4(corner, 0.0, 1.0);
                at = corner * 0.5 + 0.5;
            }
        """

        /** Weights 1 2 3 2 1 each way: the same as a box blur of radius 1 done twice. */
        const val BLUR_FRAGMENT = """
            precision highp float;
            uniform sampler2D small;
            uniform vec2 pixel;
            varying vec2 at;
            void main() {
                vec3 sum = vec3(0.0);
                for (int y = -2; y <= 2; y++) {
                    for (int x = -2; x <= 2; x++) {
                        float weight = (3.0 - abs(float(x))) * (3.0 - abs(float(y)));
                        sum += weight * texture2D(small, at + vec2(float(x), float(y)) * pixel).rgb;
                    }
                }
                gl_FragColor = vec4(sum / 81.0, 1.0);
            }
        """
    }
}

/**
 * Shrinks a decoder's YUV frames to [BlurTrack.WIDTH]x[BlurTrack.HEIGHT] RGB, cropped to fill like the screen
 * and turned upright by [rotation]. Each output pixel averages four samples, so fine detail doesn't flicker
 * from frame to frame.
 *
 * Only used where [GlShrinker] doesn't work. The frame is copied out of the decoder in three pieces, and
 * where each sample sits in them is worked out once, for the first frame.
 */
private class FrameShrinker(private val rotation: Int) {
    private var yBytes = ByteArray(0)
    private var uBytes = ByteArray(0)
    private var vBytes = ByteArray(0)
    /** For each output pixel, where its four samples are in [yBytes], [uBytes] and [vBytes]. */
    private var yAt = IntArray(0)
    private var uAt = IntArray(0)
    private var vAt = IntArray(0)
    /** What the tables were made for. A frame laid out differently makes them again. */
    private var layout = IntArray(0)

    fun shrink(image: android.media.Image, out: IntArray) {
        val y = image.planes[0]
        val u = image.planes[1]
        val v = image.planes[2]
        val crop = image.cropRect
        val now = intArrayOf(
            crop.left, crop.top, crop.width(), crop.height(),
            y.rowStride, y.pixelStride, u.rowStride, u.pixelStride, v.rowStride, v.pixelStride,
        )
        if (!now.contentEquals(layout)) {
            plan(crop, y, u, v)
            layout = now
        }
        yBytes = copy(y.buffer, yBytes)
        uBytes = copy(u.buffer, uBytes)
        vBytes = copy(v.buffer, vBytes)
        val yBytes = yBytes
        val uBytes = uBytes
        val vBytes = vBytes
        val yAt = yAt
        val uAt = uAt
        val vAt = vAt
        var k = 0
        for (i in 0 until BlurTrack.WIDTH * BlurTrack.HEIGHT) {
            // Sums of four samples, so everything below is times four.
            val yy = (yBytes[yAt[k]].toInt() and 0xFF) + (yBytes[yAt[k + 1]].toInt() and 0xFF) +
                (yBytes[yAt[k + 2]].toInt() and 0xFF) + (yBytes[yAt[k + 3]].toInt() and 0xFF) - 4 * 16
            val uu = (uBytes[uAt[k]].toInt() and 0xFF) + (uBytes[uAt[k + 1]].toInt() and 0xFF) +
                (uBytes[uAt[k + 2]].toInt() and 0xFF) + (uBytes[uAt[k + 3]].toInt() and 0xFF) - 4 * 128
            val vv = (vBytes[vAt[k]].toInt() and 0xFF) + (vBytes[vAt[k + 1]].toInt() and 0xFF) +
                (vBytes[vAt[k + 2]].toInt() and 0xFF) + (vBytes[vAt[k + 3]].toInt() and 0xFF) - 4 * 128
            k += 4
            // BT.709, limited range: how HD video is stored. In 1024ths; the shift also divides by four.
            val c = 1192 * yy
            val r = ((c + 1836 * vv) shr 12).coerceIn(0, 255)
            val g = ((c - 218 * uu - 546 * vv) shr 12).coerceIn(0, 255)
            val b = ((c + 2163 * uu) shr 12).coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    /** One copy of the whole plane: reading the decoder's buffer a byte at a time is many times slower. */
    private fun copy(buffer: java.nio.ByteBuffer, into: ByteArray): ByteArray {
        val all = buffer.duplicate()
        all.rewind()
        val size = all.remaining()
        val bytes = if (into.size >= size) into else ByteArray(size)
        all.get(bytes, 0, size)
        return bytes
    }

    private fun plan(crop: android.graphics.Rect, y: android.media.Image.Plane, u: android.media.Image.Plane, v: android.media.Image.Plane) {
        val width = BlurTrack.WIDTH
        val height = BlurTrack.HEIGHT
        val bw = crop.width()
        val bh = crop.height()
        val turned = rotation % 180 != 0
        val dw = if (turned) bh else bw
        val dh = if (turned) bw else bh
        val scale = maxOf(width.toFloat() / dw, height.toFloat() / dh)
        val offX = (dw - width / scale) / 2
        val offY = (dh - height / scale) / 2
        val step = 1 / scale
        yAt = IntArray(width * height * 4)
        uAt = IntArray(width * height * 4)
        vAt = IntArray(width * height * 4)
        var k = 0
        for (oy in 0 until height) {
            for (ox in 0 until width) {
                for (s in 0 until 4) {
                    val px = (offX + (ox + 0.25f + 0.5f * (s and 1)) * step).toInt().coerceIn(0, dw - 1)
                    val py = (offY + (oy + 0.25f + 0.5f * (s shr 1)) * step).toInt().coerceIn(0, dh - 1)
                    // Position on screen back to the stored frame.
                    val bx: Int
                    val by: Int
                    when (rotation) {
                        90 -> { bx = py; by = bh - 1 - px }
                        180 -> { bx = bw - 1 - px; by = bh - 1 - py }
                        270 -> { bx = bw - 1 - py; by = px }
                        else -> { bx = px; by = py }
                    }
                    val sx = crop.left + bx
                    val sy = crop.top + by
                    yAt[k] = sy * y.rowStride + sx * y.pixelStride
                    uAt[k] = (sy / 2) * u.rowStride + (sx / 2) * u.pixelStride
                    vAt[k] = (sy / 2) * v.rowStride + (sx / 2) * v.pixelStride
                    k++
                }
            }
        }
    }
}

/** A video wallpaper. [track] arrives later if it wasn't made at upload. */
@Stable
class VideoWallpaper(val file: File, val durationMs: Long) {
    var track by mutableStateOf<BlurTrack?>(null)
}

/**
 * The dock glass for a playing video: the blurred copy of the video frame on screen. Read only while drawing,
 * so a new frame redraws the glass without recomposing anything.
 */
@Stable
class LiveGlass {
    var frame by mutableStateOf<ImageBitmap?>(null)
}

/** Set while a video wallpaper's glass is live. [dockGlass] uses it in place of the still blur. */
val LocalLiveGlass = compositionLocalOf<LiveGlass?> { null }

/**
 * Which video frame is on screen when. The player reports each frame just before it's shown, with the time it
 * will be shown, so the glass can show the matching blurred frame on the same screen refresh.
 */
class VideoClock {
    private val lock = Any()
    /** Pairs of (display time in System.nanoTime, frame time in µs), oldest first. */
    private val frames = ArrayDeque<LongArray>()

    /** From the player's thread. */
    fun onFrame(presentationUs: Long, releaseNs: Long) = synchronized(lock) {
        frames.addLast(longArrayOf(releaseNs, presentationUs))
        while (frames.size > 16) frames.removeFirst()
    }

    /** The frame time of the video frame on screen at [timeNs], or null if none is known. */
    fun shownAt(timeNs: Long): Long? = synchronized(lock) {
        while (frames.size > 1 && frames[1][0] <= timeNs) frames.removeFirst()
        frames.firstOrNull()?.takeIf { it[0] <= timeNs }?.get(1)
    }

    fun clear() = synchronized(lock) { frames.clear() }
}

/**
 * About how long after a composition frame starts it reaches the screen (two refreshes at 60 Hz). The glass
 * picks the video frame that will be showing then.
 */
private const val GLASS_LEAD_NS = 33_000_000L

/**
 * Reused pictures for the glass, filled from the track's JPEGs on a background thread. Two are never
 * overwritten: the one on screen and the one before it, which the render thread may still be drawing.
 */
private class GlassFrames(private val track: BlurTrack) {
    private val slots = Array(5) { Bitmap.createBitmap(BlurTrack.WIDTH, BlurTrack.HEIGHT, Bitmap.Config.ARGB_8888) }
    private val images = slots.map { it.asImageBitmap() }
    /** Main thread only: the frame each slot holds (-1 for none), and whether it has finished loading. */
    private val holds = IntArray(slots.size) { -1 }
    private val ready = BooleanArray(slots.size)
    private var shown = -1
    private var previous = -1
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    /** Worker thread only. */
    private var file: RandomAccessFile? = null
    private val jpeg = ByteArray(track.largestFrame)
    @Volatile private var closed = false
    /** Main thread only: reads that failed in a row. After a few, nothing more is read. */
    private var failures = 0

    /** True once the frames can't be read, for example their file is gone. The still glass shows then. */
    val broken get() = failures >= 3

    /** The picture for [index] if it's loaded. Also starts loading the next two. */
    fun take(index: Int): ImageBitmap? {
        val wanted = intArrayOf(index, (index + 1) % track.count, (index + 2) % track.count)
        for (frame in wanted) load(frame, wanted)
        val slot = holds.indices.firstOrNull { holds[it] == index && ready[it] } ?: return null
        if (slot != shown) {
            previous = shown
            shown = slot
        }
        return images[slot]
    }

    private fun load(frame: Int, wanted: IntArray) {
        if (broken || holds.any { it == frame }) return
        val slot = holds.indices.firstOrNull { it != shown && it != previous && holds[it] !in wanted } ?: return
        holds[slot] = frame
        ready[slot] = false
        val bitmap = slots[slot]
        worker.execute {
            if (closed) return@execute
            val ok = runCatching {
                val opened = file ?: RandomAccessFile(track.frames, "r").also { file = it }
                val size = track.read(opened, frame, jpeg)
                val options = BitmapFactory.Options().apply { inBitmap = bitmap; inMutable = true }
                BitmapFactory.decodeByteArray(jpeg, 0, size, options) != null
            }.getOrDefault(false)
            main.post {
                if (closed) return@post
                if (ok) failures = 0 else failures++
                if (holds[slot] == frame) {
                    if (ok) ready[slot] = true else holds[slot] = -1
                }
            }
        }
    }

    fun close() {
        closed = true
        worker.execute { runCatching { file?.close() } }
        worker.shutdown()
    }
}

/**
 * The glass for a video wallpaper with a [track]. While [running], it follows the video frame on screen.
 * While the video isn't [showing], the still poster is on screen, and the glass shows the poster's frame:
 * so coming back from an app, the glass never holds the frame the video was on when it stopped. A video
 * that's showing but paused keeps the glass it has.
 */
@Composable
fun rememberLiveGlass(track: BlurTrack?, clock: VideoClock, running: Boolean, showing: Boolean): LiveGlass? {
    if (track == null) return null
    val glass = remember(track) { LiveGlass() }
    val frames = remember(track) { GlassFrames(track) }
    DisposableEffect(frames) { onDispose { frames.close() } }
    LaunchedEffect(track, running, showing) {
        if (!showing) {
            // The poster is the video's first frame. Loading it also loads the next two, so the glass
            // starts together with the video. Until it's loaded, the still glass (the blurred poster) draws.
            while (true) {
                val image = frames.take(0)
                glass.frame = image
                if (image != null || frames.broken) return@LaunchedEffect
                withFrameNanos { }
            }
        }
        if (!running) return@LaunchedEffect
        while (!frames.broken) {
            val now = withFrameNanos { it }
            val time = clock.shownAt(now + GLASS_LEAD_NS) ?: continue
            val image = frames.take(track.indexAt(time)) ?: continue
            // Only a new frame redraws the glass: about 30 times a second, not every screen refresh.
            if (glass.frame !== image) glass.frame = image
        }
    }
    // Not checked for frames here: that would recompose the home screen each time a frame arrives.
    // The glass draws the still blur until it has one.
    return glass
}

/**
 * Plays [video] full-screen, muted and looping, center-cropped like a still wallpaper, behind everything
 * else. The player exists only while the launcher is visible: it's released when an app is in front, so
 * the app gets the TV's video decoder and its memory, and starts from the beginning on the way back.
 * [playing] pauses it without releasing it. [onRendering] says whether a frame of the video is on screen,
 * so the still poster can be shown until then.
 */
@Composable
fun VideoWallpaperLayer(video: VideoWallpaper, clock: VideoClock, playing: Boolean, onRendering: (Boolean) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var size by remember { mutableStateOf(VideoSize.UNKNOWN) }
    val rendering by rememberUpdatedState(onRendering)
    val loop = remember(video.file) { VideoLoop(context, video.file, clock, onRendering = { rendering(it) }, onSize = { size = it }) }
    // Straight from the lifecycle events, not through Compose state: Compose doesn't recompose while the
    // launcher is off screen, so a state change would only release the player once Home came back.
    DisposableEffect(loop, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> loop.setOnScreen(true)
                Lifecycle.Event.ON_RESUME -> loop.setInFront(true)
                Lifecycle.Event.ON_PAUSE -> loop.setInFront(false)
                Lifecycle.Event.ON_STOP -> loop.setOnScreen(false)
                else -> Unit
            }
        }
        // Also brings a new observer up to the state the launcher is in now.
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            loop.release()
        }
    }
    LaunchedEffect(loop, playing) { loop.setPlaying(playing) }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { loop.view },
            modifier = Modifier.layout { measurable, constraints -> coverLayout(measurable, constraints, size) },
        )
    }
}

/** One [ExoPlayer] drawing into a [SurfaceView] behind the launcher's window. Main thread only. */
@OptIn(UnstableApi::class)
private class VideoLoop(
    context: Context,
    private val file: File,
    private val clock: VideoClock,
    /** False until a frame is on screen, and again once the player is gone or playback failed. */
    private val onRendering: (Boolean) -> Unit,
    private val onSize: (VideoSize) -> Unit,
) {
    private val appContext = context.applicationContext
    val view = SurfaceView(context)
    private var player: ExoPlayer? = null
    private var onScreen = false
    private var inFront = false
    private var playing = false
    /**
     * Errors in a row, back to 0 once a frame shows. An error can pass: no decoder was free because glass
     * frames were being made, or another app took the decoder. So the player is started again a few
     * times, each wait longer than the last, and once more on each return to Home. After
     * [MAX_FAILURES] it's left alone until then, so a file the TV can't play isn't tried over and over.
     */
    private var failures = 0
    private val main = Handler(Looper.getMainLooper())
    private val retry = Runnable { sync() }
    /** Something else needs the decoder for a moment, see [PlayingVideo]. */
    private var lent = false
    private val lend: (Boolean) -> Unit = {
        lent = it
        sync()
    }

    init {
        PlayingVideo.add(lend)
    }

    fun setOnScreen(value: Boolean) {
        // One more try on each return to Home.
        if (value && !onScreen && failures >= MAX_FAILURES) failures = MAX_FAILURES - 1
        onScreen = value
        sync()
    }

    private fun failed() {
        failures++
        stop()
        main.removeCallbacks(retry)
        // 5, 15 and 45 seconds: a little longer in all than glass frames take to make.
        if (failures < MAX_FAILURES) main.postDelayed(retry, RETRY_MS * Math.pow(3.0, failures - 1.0).toLong())
    }

    fun setInFront(value: Boolean) {
        inFront = value
        sync()
    }

    fun setPlaying(value: Boolean) {
        playing = value
        sync()
    }

    fun release() {
        PlayingVideo.remove(lend)
        main.removeCallbacks(retry)
        onScreen = false
        stop()
    }

    private fun sync() {
        if (!onScreen || failures >= MAX_FAILURES || lent) return stop()
        val current = player ?: start() ?: return
        current.playWhenReady = playing && inFront
    }

    private fun start(): ExoPlayer? = try {
        val exo = ExoPlayer.Builder(appContext)
            .setLoadControl(
                // A local file needs only a little read-ahead. The defaults keep up to about 50 s,
                // which is tens of MB in the launcher's own memory.
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(1_000, 3_000, 250, 500)
                    .setTargetBufferBytes(8 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .build(),
            )
            .build()
        player = exo
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        exo.volume = 0f
        exo.repeatMode = Player.REPEAT_MODE_ONE
        exo.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        // Never ask the TV to change its refresh rate for a wallpaper: with "match frame rate" on, some
        // TVs would blank the screen while the HDMI mode switches.
        exo.videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        exo.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (player !== exo) return
                failures = 0
                onRendering(true)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (player === exo) onSize(videoSize)
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                logProblem("Video wallpaper ${file.name} stopped: ${error.errorCodeName}", error)
                if (player === exo) failed()
            }
        })
        exo.setVideoFrameMetadataListener { presentationUs, releaseNs, _, _ -> clock.onFrame(presentationUs, releaseNs) }
        exo.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onDroppedVideoFrames(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long,
            ) {
                android.util.Log.i("MonLauncher", "Video wallpaper dropped $droppedFrames frames in $elapsedMs ms")
            }
        })
        exo.setVideoSurfaceView(view)
        exo.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
        exo.prepare()
        exo
    } catch (e: Exception) {
        logProblem("Couldn't play video wallpaper ${file.name}", e)
        failed()
        null
    }

    private fun stop() {
        val current = player ?: return
        player = null
        runCatching { current.release() }
        clock.clear()
        // The surface keeps no picture once the player is gone: the poster covers it again.
        onRendering(false)
    }

    private companion object {
        const val MAX_FAILURES = 4
        const val RETRY_MS = 5_000L
    }
}

/** Sizes the video to cover the whole area, keeping its shape, centered: like ContentScale.Crop. */
private fun androidx.compose.ui.layout.MeasureScope.coverLayout(
    measurable: androidx.compose.ui.layout.Measurable,
    constraints: Constraints,
    size: VideoSize,
): androidx.compose.ui.layout.MeasureResult {
    val w = constraints.maxWidth
    val h = constraints.maxHeight
    val aspect = if (size.width > 0 && size.height > 0) size.width * size.pixelWidthHeightRatio / size.height else w.toFloat() / h
    val (vw, vh) = if (aspect > w.toFloat() / h) (h * aspect).roundToInt() to h else w to (w / aspect).roundToInt()
    val placeable = measurable.measure(Constraints.fixed(vw, vh))
    return layout(w, h) { placeable.place((w - vw) / 2, (h - vh) / 2) }
}
