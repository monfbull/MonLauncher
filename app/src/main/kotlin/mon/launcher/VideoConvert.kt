package mon.launcher

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Video wallpapers play at 1080p and at most 30 fps. A 4K clip needed about 240 MB of decoder memory on the onn
 * (2 GB) and pushed the whole TV into swap; 1080p needs about a quarter of that. Larger or faster clips are
 * converted once, at upload, on the TV.
 */
private const val MAX_SHORT_SIDE = 1080
private const val MAX_FPS = 30f
/** A minute of 4K converts in well under this on the onn, if it works at all. */
private const val TIMEOUT_MS = 10 * 60_000L
/**
 * The most the onn's H.264 encoder takes. Its hardware encoder needs it: 10 Mbit/s showed visible blocks.
 * A minute is about 150 MB.
 */
private const val BITRATE = 20_000_000

private class VideoInfo(val width: Int, val height: Int, val fps: Float?)

/** Size as shown (rotation applied) and frame rate, or null if it can't be read. */
private fun videoInfo(file: File): VideoInfo? {
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(file.path)
        val format = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return null
        var w = format.getInteger(MediaFormat.KEY_WIDTH)
        var h = format.getInteger(MediaFormat.KEY_HEIGHT)
        val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
        if (rotation % 180 != 0) w = h.also { h = w }
        val fps = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                .recoverCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrNull()
        } else null
        VideoInfo(w, h, fps)
    } catch (e: Exception) {
        null
    } finally {
        extractor.release()
    }
}

/** True if [file] is above 1080p or above 30 fps. */
fun needsConversion(file: File): Boolean {
    val info = videoInfo(file) ?: return false
    return minOf(info.width, info.height) > MAX_SHORT_SIDE || (info.fps ?: 0f) > MAX_FPS + 1
}

/**
 * Converts [source] to 1080p (shorter side), at most 30 fps, H.264, without sound, into [target].
 * Blocks until done. [onProgress] gets 0..1 now and then. Throws [IllegalArgumentException] with a message for
 * the phone page if it fails. Must not be called on the main thread.
 */
@OptIn(UnstableApi::class)
fun convertVideo(context: Context, source: File, target: File, onProgress: (Float) -> Unit) {
    val info = videoInfo(source) ?: throw IllegalArgumentException("Not a video the TV can read")
    val scale = minOf(1f, MAX_SHORT_SIDE.toFloat() / minOf(info.width, info.height))
    // Even sizes: encoders want them.
    val width = (info.width * scale / 2).roundToInt() * 2
    val height = (info.height * scale / 2).roundToInt() * 2
    // Shrink first: every step after it then works on 1080p frames. With the frame drop first, a second
    // full 4K GPU stage ran out of GPU memory on the onn.
    val effects = buildList<Effect> {
        add(Presentation.createForWidthAndHeight(width, height, Presentation.LAYOUT_SCALE_TO_FIT))
        val fps = info.fps ?: 0f
        if (fps > MAX_FPS + 1) {
            // Keep exactly every 2nd (or 3rd...) frame, so motion stays even: 59.94 becomes 29.97, 50 becomes 25.
            // The default effect aims at exactly 30 and drops unevenly from 59.94, which stuttered.
            val keepEvery = kotlin.math.ceil(fps / (MAX_FPS + 0.5f)).toInt()
            add(FrameDropEffect.createSimpleFrameDropEffect(fps, fps / keepEvery))
        }
    }

    val thread = HandlerThread("VideoConvert").apply { start() }
    val handler = Handler(thread.looper)
    val done = CountDownLatch(1)
    var failure: ExportException? = null
    var transformer: Transformer? = null
    try {
        handler.post {
            val t = Transformer.Builder(context)
                .setLooper(thread.looper)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setEncoderFactory(
                    DefaultEncoderFactory.Builder(context)
                        .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(BITRATE).build())
                        .setEnableFallback(true)
                        .build(),
                )
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) = done.countDown()
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        failure = exportException
                        done.countDown()
                    }
                })
                .build()
            transformer = t
            val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(source)))
                .setRemoveAudio(true)
                .setEffects(Effects(emptyList(), effects))
                .build()
            t.start(item, target.path)
        }
        val holder = ProgressHolder()
        val giveUpAt = System.currentTimeMillis() + TIMEOUT_MS
        while (!done.await(500, TimeUnit.MILLISECONDS)) {
            if (System.currentTimeMillis() > giveUpAt) {
                handler.post { transformer?.cancel() }
                target.delete()
                throw IllegalArgumentException("Converting that video took too long. Export it at 1080p and try again.")
            }
            handler.post {
                if (transformer?.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    onProgress(holder.progress / 100f)
                }
            }
        }
    } finally {
        if (failure != null || !target.exists()) handler.post { transformer?.cancel() }
        thread.quitSafely()
    }
    failure?.let {
        target.delete()
        val available = runCatching {
            File("/proc/meminfo").readLines().firstOrNull { line -> line.startsWith("MemAvailable") }
        }.getOrNull()
        logProblem("Couldn't convert ${source.name} (${info.width}x${info.height}, ${info.fps} fps; $available)", it)
        throw IllegalArgumentException("The TV couldn't convert that video to 1080p (${it.errorCodeName}). Export it at 1080p and try again.")
    }
}
