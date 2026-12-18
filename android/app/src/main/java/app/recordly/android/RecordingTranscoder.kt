package app.recordly.android

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AssetLoader
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExoPlayerAssetLoader
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure full-format comparison for sample-copy joins: two video tracks may
 * share one muxer track only when every key that defines how their samples
 * decode matches — mime, dimensions, color standard/transfer/range,
 * profile/level and the codec parameter sets (`csd-0` SPS, `csd-1` PPS,
 * `csd-2` when present). Comparing dimensions alone (the historical
 * check) let a transcoded segment with a different SPS/PPS be copied
 * under a raw segment's track header, corrupting the joined MP4; the
 * capture join normalizes such mismatches through [RecordingTranscoder]
 * instead. Keys arrive as plain values (csd bytes hex-encoded by the
 * caller) so this stays free of Android types for JVM tests.
 */
internal object VideoFormatCompatibility {

    data class Keys(
        val mime: String?,
        val width: Int,
        val height: Int,
        val colorStandard: Int,
        val colorTransfer: Int,
        val colorRange: Int,
        val profile: Int,
        val level: Int,
        val csd0Hex: String?,
        val csd1Hex: String?,
        val csd2Hex: String?,
    )

    fun matches(a: Keys, b: Keys): Boolean {
        if (a.mime != b.mime) return false
        if (a.width != b.width || a.height != b.height) return false
        if (a.colorStandard != b.colorStandard ||
            a.colorTransfer != b.colorTransfer ||
            a.colorRange != b.colorRange
        ) {
            return false
        }
        if (a.profile != b.profile || a.level != b.level) return false
        if (a.csd0Hex != b.csd0Hex || a.csd1Hex != b.csd1Hex) return false
        // csd-2 (e.g. HEVC VPS / AV1 config) only constrains the join when
        // either side carries it: both absent is a match, one-sided is not.
        if (a.csd2Hex != b.csd2Hex) return false
        return true
    }
}

/** The slow path: one encoder produces a continuous, compatible video track. */
@OptIn(UnstableApi::class)
internal object RecordingTranscoder {
    private const val TAG = "RecordingTranscoder"
    private const val CANCEL_CHECK_MS = 100L

    // Encoder parity with ScreenCaptureService's segment encoder, whose
    // output these files are sample-copied alongside: no B-frames
    // (KEY_MAX_B_FRAMES 0), a keyframe every second (KEY_I_FRAME_INTERVAL
    // 1) and the same static-frame repeat (250 ms). Profile/level are
    // intentionally NOT pinned: the capture encoder pins none either
    // (KEY_PROFILE unset), so both take the selected encoder's default
    // profile. When the defaults still diverge (a transcoded minority
    // segment next to raw dominant ones), the capture join detects the
    // full-format mismatch and re-encodes every kept segment through
    // this one factory, so a muxed track never mixes SPS/PPS sets.
    private const val REPEAT_PREVIOUS_FRAME_US = 250_000L

    private fun encoderSettings(): VideoEncoderSettings =
        VideoEncoderSettings.Builder()
            .setMaxBFrames(0)
            .setiFrameIntervalSeconds(1f)
            .setRepeatPreviousFrameIntervalUs(REPEAT_PREVIOUS_FRAME_US)
            .build()

    /** Returns the actual start of [appended] on the encoded timeline, in ms. */
    fun append(
        context: Context,
        current: File,
        appended: File,
        output: File,
        width: Int,
        height: Int,
        hasAudio: Boolean,
        isCancelled: () -> Boolean,
    ): Long {
        val firstDurationUs = AtomicLong(0L)
        val result = encode(
            context = context,
            inputs = listOf(current, appended),
            output = output,
            width = width,
            height = height,
            hasAudio = hasAudio,
            isCancelled = isCancelled,
            onFirstItemDurationUs = { firstDurationUs.set(it) },
        )
        val durationUs = firstDurationUs.get()
        if (durationUs <= 0L || result.videoFrameCount <= 0) {
            throw RecordingImport.Failure("The converted recordings have no readable join point")
        }
        return (durationUs + 500L) / 1000L
    }

    /**
     * Re-encodes one video-only [input] onto the [width] x [height] canvas
     * with the same centered, aspect-preserving fit ([Presentation]) the
     * append path uses: dominant-orientation content fills the canvas,
     * minority-orientation content is fitted inside it (pillar/letterboxed,
     * never stretched or cropped). Video only — capture segments carry their
     * microphone audio in a sibling file the fast join muxes separately.
     * Throws [RecordingImport.Failure] when the device cannot decode/encode.
     */
    fun transcodeToCanvas(
        context: Context,
        input: File,
        output: File,
        width: Int,
        height: Int,
        isCancelled: () -> Boolean = { false },
    ) {
        val result = encode(
            context = context,
            inputs = listOf(input),
            output = output,
            width = width,
            height = height,
            hasAudio = false,
            isCancelled = isCancelled,
            onFirstItemDurationUs = null,
        )
        if (result.videoFrameCount <= 0 || !output.isFile || output.length() <= 0L) {
            throw RecordingImport.Failure(
                "The converted recording segment at ${width}×$height has no readable video",
            )
        }
    }

    private fun encode(
        context: Context,
        inputs: List<File>,
        output: File,
        width: Int,
        height: Int,
        hasAudio: Boolean,
        isCancelled: () -> Boolean,
        onFirstItemDurationUs: ((Long) -> Unit)?,
    ): ExportResult {
        val items = inputs.mapIndexed { index, file ->
            val fit = Presentation.createForWidthAndHeight(width, height, Presentation.LAYOUT_SCALE_TO_FIT)
            val media = MediaItem.Builder().setUri(Uri.fromFile(file)).setMediaId(index.toString()).build()
            EditedMediaItem.Builder(media)
                .setEffects(Effects(emptyList(), listOf(fit)))
                .build()
        }
        // Including audio on the sequence fills missing parts with silence.
        // Media3 also resamples changes in ordinary mono/stereo input formats.
        val sequence = if (hasAudio) EditedMediaItemSequence.withAudioAndVideoFrom(items)
        else EditedMediaItemSequence.withVideoFrom(items)
        val composition = Composition.Builder(sequence)
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()

        val thread = HandlerThread("recordly-import").apply { start() }
        val handler = Handler(thread.looper)
        val done = CompletableFuture<ExportResult>()
        handler.post {
            if (isCancelled()) {
                done.completeExceptionally(RecordingImport.Failure("Import cancelled"))
                return@post
            }
            try {
                val loaders = ExoPlayerAssetLoader.Factory(
                    context, DefaultDecoderFactory.Builder(context).build(), Clock.DEFAULT,
                )
                val transformer = Transformer.Builder(context)
                    .setLooper(thread.looper)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setPortraitEncodingEnabled(true)
                    .setAssetLoaderFactory { item, looper, listener, settings ->
                        // Observe the duration at the same seam Media3 uses
                        // to place the second clip, without re-probing it.
                        val timed = object : AssetLoader.Listener by listener {
                            override fun onDurationUs(durationUs: Long) {
                                if (item.mediaItem.mediaId == "0") {
                                    onFirstItemDurationUs?.invoke(durationUs)
                                }
                                listener.onDurationUs(durationUs)
                            }
                        }
                        loaders.createAssetLoader(item, looper, timed, settings)
                    }
                    // Do not quietly reduce the current project's resolution.
                    .setEncoderFactory(
                        DefaultEncoderFactory.Builder(context)
                            .setEnableFallback(false)
                            .setRequestedVideoEncoderSettings(encoderSettings())
                            .build(),
                    )
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            done.complete(exportResult)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException,
                        ) {
                            done.completeExceptionally(exportException)
                        }
                    })
                    .build()
                transformer.start(composition, output.path)
                handler.post(object : Runnable {
                    override fun run() {
                        if (done.isDone) return
                        if (isCancelled()) {
                            runCatching { transformer.cancel() }
                                .onFailure { Log.w(TAG, "Could not cancel transcode cleanly", it) }
                            done.completeExceptionally(RecordingImport.Failure("Import cancelled"))
                        } else {
                            handler.postDelayed(this, CANCEL_CHECK_MS)
                        }
                    }
                })
            } catch (error: Throwable) {
                done.completeExceptionally(error)
            }
        }
        val result = try {
            done.get()
        } catch (error: ExecutionException) {
            val cause = error.cause ?: error
            if (cause is RecordingImport.Failure) throw cause
            Log.w(TAG, "Could not transcode recordings into ${width}x$height H.264", cause)
            // Keep the underlying cause chain on the Failure: callers
            // classify full-disk failures (ENOSPC from the muxer inside
            // Media3's ExportException) by walking it, and a generic
            // message alone would misreport a full disk as a codec error.
            throw RecordingImport.Failure(
                "Android could not convert these recordings at ${width}×$height. " +
                    "The device must support decoding both clips and encoding the project size.",
            ).apply { initCause(cause) }
        } finally {
            thread.quitSafely()
        }
        if (isCancelled()) throw RecordingImport.Failure("Import cancelled")
        return result
    }
}
