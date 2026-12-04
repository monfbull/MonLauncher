package mon.launcher

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.roundToInt

internal val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "mov", "webm", "mkv")

fun isVideoFile(file: File) = file.extension.lowercase() in VIDEO_EXTENSIONS

/** Longest clip accepted. A little over a minute, so a clip trimmed to "1:00" on a phone isn't refused. */
private const val MAX_VIDEO_MS = 61_000L

/**
 * Throws [IllegalArgumentException] with a message for the phone page if the TV can't use [file] as a
 * video wallpaper: no video track, too long, or no decoder on this TV for its format and size.
 * Nothing is converted: a format the TV can't decode can't be converted on the TV either.
 */
fun checkVideo(file: File) {
    val extractor = MediaExtractor()
    try {
        runCatching { extractor.setDataSource(file.path) }
            .onFailure { throw IllegalArgumentException("Not a video the TV can read") }
        val format = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            ?: throw IllegalArgumentException("That file has no video in it")
        val durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else 0L
        if (durationMs > MAX_VIDEO_MS) {
            throw IllegalArgumentException("The video is ${durationMs / 1000} seconds long. Trim it to a minute or less.")
        }
        val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
        val width = format.getInteger(MediaFormat.KEY_WIDTH)
        val height = format.getInteger(MediaFormat.KEY_HEIGHT)
        val fps = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE) }
                .recoverCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE).roundToInt() }.getOrNull()
        } else null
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

private fun codecName(mime: String) = when (mime) {
    MediaFormat.MIMETYPE_VIDEO_AVC -> "H.264"
    MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC"
    MediaFormat.MIMETYPE_VIDEO_VP9 -> "VP9"
    MediaFormat.MIMETYPE_VIDEO_AV1 -> "AV1"
    MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION -> "Dolby Vision"
    else -> mime.removePrefix("video/")
}

/** Video length in milliseconds, or null if it can't be read. */
fun videoDurationMs(file: File): Long? = withRetriever(file) {
    it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { ms -> ms > 0 }
}

/**
 * A frame of [file] at [timeUs], scaled and center-cropped to exactly [width]x[height], the same way the
 * playing video is cropped to the screen. Null if it can't be read.
 */
fun videoFrame(file: File, timeUs: Long, width: Int, height: Int, exact: Boolean = false): Bitmap? =
    withRetriever(file) { coverFrame(it, timeUs, width, height, exact) }

private fun <T> withRetriever(file: File, block: (MediaMetadataRetriever) -> T?): T? {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(file.path)
        block(retriever)
    } catch (e: Exception) {
        logProblem("Couldn't read video ${file.name}", e)
        null
    } finally {
        runCatching { retriever.release() }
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
 * A small blurred copy of every frame of a video, for the dock glass, with each frame's time. Made once per
 * video, at upload or the first time it's shown, by decoding the video from start to end, and kept in [dir]
 * as JPEGs. Frames are read from disk as they're needed, so only a few are in memory at a time.
 */
class BlurTrack(private val dir: File, private val times: LongArray) {
    val count get() = times.size

    fun frame(index: Int) = File(dir, "%05d.jpg".format(index))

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

    companion object {
        /** Each frame is stretched to the screen, which blurs it further. */
        const val WIDTH = 320
        const val HEIGHT = 180
        private const val KEPT = 4
        /** 2: every frame, 320x180, box blur radius 1 twice. Change when the frames are made differently. */
        private const val FORMAT = 2

        private fun dirFor(root: File, file: File): Pair<File, String> {
            val stamp = "${wallpaperVersion(file)}#$FORMAT"
            return File(root, Integer.toHexString(stamp.hashCode())) to stamp
        }

        /** The track for [file] if it has been made, else null. */
        fun existing(root: File, file: File): BlurTrack? {
            val (dir, stamp) = dirFor(root, file)
            if (runCatching { File(dir, "stamp").readText() }.getOrNull() != stamp) return null
            val times = runCatching {
                java.io.DataInputStream(File(dir, "times").inputStream().buffered()).use { input ->
                    LongArray(input.readInt()) { input.readLong() }
                }
            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
            dir.setLastModified(System.currentTimeMillis())
            return BlurTrack(dir, times)
        }

        /**
         * Returns the track for [file], making it first if needed. Null if it can't be made.
         * [isActive] is checked between frames, so a superseded job stops early. [onProgress] gets 0..1.
         */
        fun load(
            root: File,
            file: File,
            durationMs: Long,
            isActive: () -> Boolean = { true },
            onProgress: (Float) -> Unit = {},
        ): BlurTrack? {
            existing(root, file)?.let { return it }
            val (dir, stamp) = dirFor(root, file)
            dir.deleteRecursively()
            dir.mkdirs()
            val started = System.currentTimeMillis()
            val times = try {
                decodeAll(file, durationMs, isActive, onProgress) { index, bitmap ->
                    File(dir, "%05d.jpg".format(index)).outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                }
            } catch (e: Exception) {
                logProblem("Couldn't make the glass frames for ${file.name}", e)
                null
            }
            if (times == null || times.isEmpty()) {
                dir.deleteRecursively()
                return null
            }
            java.io.DataOutputStream(File(dir, "times").outputStream().buffered()).use { out ->
                out.writeInt(times.size)
                times.forEach { out.writeLong(it) }
            }
            File(dir, "stamp").writeText(stamp) // last, so a half-made track is never used
            android.util.Log.i(
                "MonLauncher",
                "Made ${times.size} glass frames for ${file.name} in ${(System.currentTimeMillis() - started) / 1000} s",
            )
            root.listFiles().orEmpty().filter { it.isDirectory && it != dir }
                .sortedByDescending { it.lastModified() }.drop(KEPT - 1).forEach { it.deleteRecursively() }
            return BlurTrack(dir, times)
        }

        /**
         * Decodes every frame of [file] in order and hands each to [save] as a blurred [WIDTH]x[HEIGHT] picture,
         * cropped like the screen. Returns the frame times in order, or null if stopped.
         */
        private fun decodeAll(
            file: File,
            durationMs: Long,
            isActive: () -> Boolean,
            onProgress: (Float) -> Unit,
            save: (Int, Bitmap) -> Unit,
        ): LongArray? {
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(file.path)
                val track = (0 until extractor.trackCount)
                    .first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
                codec = decoder
                decoder.configure(format, null, null, 0)
                decoder.start()
                val info = MediaCodec.BufferInfo()
                val times = ArrayList<Long>()
                val pixels = IntArray(WIDTH * HEIGHT)
                val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
                var inputDone = false
                while (true) {
                    if (!isActive()) return null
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
                            }
                        }
                    }
                    val outIndex = decoder.dequeueOutputBuffer(info, 10_000)
                    if (outIndex < 0) continue
                    val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (info.size > 0) {
                        val image = decoder.getOutputImage(outIndex) ?: error("The decoder gives no readable frames")
                        image.use { sample(it, rotation, pixels) }
                        bitmap.setPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
                        val blurred = blurSmall(bitmap, shrink = 1, radius = 1)
                        save(times.size, blurred)
                        blurred.recycle()
                        times += info.presentationTimeUs
                        if (durationMs > 0) onProgress((info.presentationTimeUs / 1000f / durationMs).coerceIn(0f, 1f))
                    }
                    decoder.releaseOutputBuffer(outIndex, false)
                    if (end) break
                }
                return times.toLongArray()
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                extractor.release()
            }
        }

        /**
         * Shrinks a YUV frame to [WIDTH]x[HEIGHT] RGB, cropped to fill like the screen, turned upright by
         * [rotation]. Each output pixel averages four samples, so fine detail doesn't flicker from frame to frame.
         */
        private fun sample(image: android.media.Image, rotation: Int, out: IntArray) {
            val crop = image.cropRect
            val bw = crop.width()
            val bh = crop.height()
            val turned = rotation % 180 != 0
            val dw = if (turned) bh else bw
            val dh = if (turned) bw else bh
            val scale = maxOf(WIDTH.toFloat() / dw, HEIGHT.toFloat() / dh)
            val offX = (dw - WIDTH / scale) / 2
            val offY = (dh - HEIGHT / scale) / 2
            val step = 1 / scale
            val y = image.planes[0]
            val u = image.planes[1]
            val v = image.planes[2]
            val yBuf = y.buffer
            val uBuf = u.buffer
            val vBuf = v.buffer
            var i = 0
            for (oy in 0 until HEIGHT) {
                for (ox in 0 until WIDTH) {
                    var r = 0
                    var g = 0
                    var b = 0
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
                        val yy = (yBuf.get(sy * y.rowStride + sx * y.pixelStride).toInt() and 0xFF) - 16
                        val uu = (uBuf.get((sy / 2) * u.rowStride + (sx / 2) * u.pixelStride).toInt() and 0xFF) - 128
                        val vv = (vBuf.get((sy / 2) * v.rowStride + (sx / 2) * v.pixelStride).toInt() and 0xFF) - 128
                        // BT.709, limited range: how HD video is stored.
                        val c = 1.164f * yy
                        r += (c + 1.793f * vv).toInt().coerceIn(0, 255)
                        g += (c - 0.213f * uu - 0.533f * vv).toInt().coerceIn(0, 255)
                        b += (c + 2.112f * uu).toInt().coerceIn(0, 255)
                    }
                    out[i++] = (0xFF shl 24) or ((r / 4) shl 16) or ((g / 4) shl 8) or (b / 4)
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
    @Volatile private var closed = false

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
        if (holds.any { it == frame }) return
        val slot = holds.indices.firstOrNull { it != shown && it != previous && holds[it] !in wanted } ?: return
        holds[slot] = frame
        ready[slot] = false
        val bitmap = slots[slot]
        worker.execute {
            if (closed) return@execute
            val ok = runCatching {
                val options = BitmapFactory.Options().apply { inBitmap = bitmap; inMutable = true }
                BitmapFactory.decodeFile(track.frame(frame).path, options) != null
            }.getOrDefault(false)
            main.post {
                if (!closed && holds[slot] == frame) {
                    if (ok) ready[slot] = true else holds[slot] = -1
                }
            }
        }
    }

    fun close() {
        closed = true
        worker.shutdown()
    }
}

/** Follows the video frame on screen while [running], showing the matching frame of [track]. */
@Composable
fun rememberLiveGlass(track: BlurTrack?, clock: VideoClock, running: Boolean): LiveGlass? {
    if (track == null) return null
    val glass = remember(track) { LiveGlass() }
    val frames = remember(track) { GlassFrames(track) }
    DisposableEffect(frames) { onDispose { frames.close() } }
    LaunchedEffect(track, running) {
        if (!running) return@LaunchedEffect
        while (true) {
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
 * else. The player exists only while the launcher is visible: it's released when an app is in front.
 * [playing] pauses it without releasing it. [onRendering] says whether a frame of the video is on screen,
 * so the still poster can be shown until then.
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoWallpaperLayer(video: VideoWallpaper, clock: VideoClock, playing: Boolean, onRendering: (Boolean) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var visible by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    var resumed by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    if (!visible) return

    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var size by remember { mutableStateOf(VideoSize.UNKNOWN) }
    val surface = remember { SurfaceView(context) }

    DisposableEffect(video.file) {
        val exo = ExoPlayer.Builder(context)
            .setLoadControl(
                // A local file needs only a little read-ahead. The defaults keep up to about 50 s,
                // which for a 4K clip is tens of MB in the launcher's own memory.
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(1_000, 3_000, 250, 500)
                    .setTargetBufferBytes(8 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .build(),
            )
            .build()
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
            override fun onRenderedFirstFrame() = onRendering(true)
            override fun onVideoSizeChanged(videoSize: VideoSize) { size = videoSize }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                logProblem("Video wallpaper ${video.file.name} stopped: ${error.errorCodeName}", error)
                onRendering(false)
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
        exo.setVideoSurfaceView(surface)
        exo.setMediaItem(MediaItem.fromUri(Uri.fromFile(video.file)))
        exo.prepare()
        player = exo
        onDispose {
            clock.clear()
            player = null
            onRendering(false)
            exo.release()
        }
    }

    val play = playing && resumed
    LaunchedEffect(player, play) { player?.playWhenReady = play }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { surface },
            modifier = Modifier.layout { measurable, constraints -> coverLayout(measurable, constraints, size) },
        )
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
