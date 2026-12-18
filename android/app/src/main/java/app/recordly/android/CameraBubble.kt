package app.recordly.android

import android.content.ComponentCallbacks
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Path
import android.graphics.SurfaceTexture
import android.graphics.PixelFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Pure camera-orientation math shared by the bubble and the segment join.
 *
 * The recorder receives raw sensor-landscape frames; the MP4 orientation
 * hint is the only thing that tells a player how far the device was turned
 * when those frames were shot. One joined file carries exactly one hint and
 * one track size, so parts recorded at different turns (a rotation across
 * pause/resume) cannot be merged under a single hint — the join checks
 * compatibility with [compatibleForJoin] instead of silently playing a
 * later part sideways. Deliberately free of Android types for JVM tests.
 */
object CameraOrientation {

    fun normalizeDegrees(degrees: Int): Int = ((degrees % 360) + 360) % 360

    /**
     * Clockwise display turn for the recorder's orientation hint:
     * front adds the display turn, back subtracts it. The sensor already
     * supplies the orientation of the unmirrored recorder frames.
     */
    fun uprightRotationDegrees(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontCamera: Boolean,
    ): Int {
        val sensor = normalizeDegrees(sensorOrientation)
        val display = normalizeDegrees(displayRotationDegrees)
        return normalizeDegrees(if (isFrontCamera) sensor + display else sensor - display)
    }

    /**
     * True when [other] can be muxed into [reference]'s track: same
     * normalized hint and same size. A zero size means "unknown" (the
     * extractor is authoritative at join time) and does not disqualify.
     */
    fun compatibleForJoin(
        referenceHint: Int,
        referenceWidth: Int,
        referenceHeight: Int,
        otherHint: Int,
        otherWidth: Int,
        otherHeight: Int,
    ): Boolean =
        normalizeDegrees(referenceHint) == normalizeDegrees(otherHint) &&
            (referenceWidth <= 0 || otherWidth <= 0 || referenceWidth == otherWidth) &&
            (referenceHeight <= 0 || otherHeight <= 0 || referenceHeight == otherHeight)
}

/**
 * Mode B ("keep the front-camera preview visible while recording") policy.
 *
 * Two mutually exclusive camera behaviours share the one camera device:
 * - default (`showCameraPreviewWhileRecording == false`): the preview window
 *   is hidden before the first frame and a separate `<take>-webcam.mp4`
 *   track is recorded (the editor composites it);
 * - Mode B (`true`): the shaped preview window stays alive in preview-only
 *   mode and is burned into the screen capture by MediaProjection, and no
 *   separate track exists. Keeping the preview surface in the session (and
 *   never starting a recorder) is what avoids both a double bubble in the
 *   editor and the Camera2 surface-teardown hazard of the track path.
 *
 * Pure so the capture service, the overlay and JVM tests share one reading
 * of the preference. Free of Android types.
 */
object CameraPreviewWhileRecordingPolicy {

    /** The preview stays on screen during the take: opted in *and* camera wanted. */
    fun effectiveShowPreviewWhileRecording(
        showCameraPreviewWhileRecording: Boolean,
        cameraEnabled: Boolean,
    ): Boolean = showCameraPreviewWhileRecording && cameraEnabled

    /**
     * Mode B additionally needs to *draw* the preview window for the whole
     * take, which is an overlay window: without `Settings.canDrawOverlays`
     * there is no bubble to burn in, and silently running Mode B would
     * produce a take with no camera content at all. The capture service
     * only enters Mode B when the overlay permission is present and falls
     * back cleanly to the separate-track mode otherwise (the track needs
     * no window).
     */
    fun effectiveShowPreviewWhileRecording(
        showCameraPreviewWhileRecording: Boolean,
        cameraEnabled: Boolean,
        canDrawOverlays: Boolean,
    ): Boolean = showCameraPreviewWhileRecording && cameraEnabled && canDrawOverlays

    /** Hide the preview before capture (only the separate-track mode does). */
    fun shouldHidePreviewForRecording(
        showCameraPreviewWhileRecording: Boolean,
        cameraEnabled: Boolean,
    ): Boolean = cameraEnabled && !showCameraPreviewWhileRecording

    /** Record the separate `-webcam.mp4` track (never in effective Mode B). */
    fun shouldRecordSeparateTrack(
        showCameraPreviewWhileRecording: Boolean,
        cameraEnabled: Boolean,
    ): Boolean = shouldRecordSeparateTrack(
        showCameraPreviewWhileRecording = showCameraPreviewWhileRecording,
        cameraEnabled = cameraEnabled,
        canDrawOverlays = true,
    )

    fun shouldRecordSeparateTrack(
        showCameraPreviewWhileRecording: Boolean,
        cameraEnabled: Boolean,
        canDrawOverlays: Boolean,
    ): Boolean = cameraEnabled && !effectiveShowPreviewWhileRecording(
        showCameraPreviewWhileRecording = showCameraPreviewWhileRecording,
        cameraEnabled = cameraEnabled,
        canDrawOverlays = canDrawOverlays,
    )

    /**
     * Whether an overlay hide (the Sileo setup going away at capture start,
     * detach, dismissal) may stop the bubble. Mid-take it never may: in
     * Mode B the bubble *is* take content, and in track mode the capture
     * service owns the device until finalize. Idle (not recording) it
     * always may — including when a stale Mode B flag survived a take —
     * so dismissing the setup between takes can never leak a live camera.
     */
    fun shouldStopBubbleOnOverlayHide(
        isRecording: Boolean,
        previewWhileRecording: Boolean,
    ): Boolean = !isRecording
}

/** Safe-area insets (px) an overlay window must stay inside. */
data class OverlayInsets(
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
)

/**
 * Pure clamping math for the floating camera bubble and the in-take recording
 * HUD. Given the display size, the safe insets (system bars + display cutout)
 * and an overlay's size/margin, it keeps the overlay fully inside the safe
 * area, and recomputes a valid position from persisted centre fractions when
 * the display rotates. Deliberately free of Android types for JVM tests.
 *
 * Positions are window top-left coordinates. Centre fractions are of the
 * *full* display (the persisted format both overlays already use), so a
 * fraction saved in portrait maps to the same relative spot in landscape
 * before clamping pulls it back inside the new safe area. When an overlay is
 * larger than the safe area it pins to the safe area's top-left corner, so
 * its start edge is always reachable instead of stranded off-screen.
 */
object OverlayBounds {

    private fun sane(value: Int): Int = value.coerceAtLeast(0)

    fun safeWidth(displayWidth: Int, insets: OverlayInsets): Int =
        (displayWidth - sane(insets.left) - sane(insets.right)).coerceAtLeast(0)

    fun safeHeight(displayHeight: Int, insets: OverlayInsets): Int =
        (displayHeight - sane(insets.top) - sane(insets.bottom)).coerceAtLeast(0)

    /** Clamps a top-left position so the overlay sits inside the safe area. */
    fun clampPosition(
        x: Int,
        y: Int,
        displayWidth: Int,
        displayHeight: Int,
        insets: OverlayInsets,
        overlayWidth: Int,
        overlayHeight: Int,
        marginPx: Int = 0,
    ): Pair<Int, Int> {
        if (displayWidth <= 0 || displayHeight <= 0) return 0 to 0
        val margin = sane(marginPx)
        val width = sane(overlayWidth)
        val height = sane(overlayHeight)
        val minX = sane(insets.left) + margin
        val maxX = displayWidth - sane(insets.right) - margin - width
        val minY = sane(insets.top) + margin
        val maxY = displayHeight - sane(insets.bottom) - margin - height
        return (if (maxX < minX) minX else x.coerceIn(minX, maxX)) to
            (if (maxY < minY) minY else y.coerceIn(minY, maxY))
    }

    /** Clamps a centre so a pill of the given half-extents stays in the safe area. */
    fun clampCenterX(
        centerX: Float,
        displayWidth: Int,
        insets: OverlayInsets,
        halfWidth: Int,
        marginPx: Int = 0,
    ): Float {
        if (displayWidth <= 0) return 0f
        val margin = sane(marginPx)
        val half = sane(halfWidth)
        val min = (sane(insets.left) + margin + half).toFloat()
        val max = (displayWidth - sane(insets.right) - margin - half).toFloat()
        val safeCenter = (sane(insets.left) + displayWidth - sane(insets.right)) / 2f
        return when {
            !centerX.isFinite() -> safeCenter
            max < min -> safeCenter
            else -> centerX.coerceIn(min, max)
        }
    }

    /** Clamps a centre so a pill of the given half-extents stays in the safe area. */
    fun clampCenterY(
        centerY: Float,
        displayHeight: Int,
        insets: OverlayInsets,
        halfHeight: Int,
        marginPx: Int = 0,
    ): Float {
        if (displayHeight <= 0) return 0f
        val margin = sane(marginPx)
        val half = sane(halfHeight)
        val min = (sane(insets.top) + margin + half).toFloat()
        val max = (displayHeight - sane(insets.bottom) - margin - half).toFloat()
        val safeCenter = (sane(insets.top) + displayHeight - sane(insets.bottom)) / 2f
        return when {
            !centerY.isFinite() -> safeCenter
            max < min -> safeCenter
            else -> centerY.coerceIn(min, max)
        }
    }

    fun clampCenter(
        centerX: Float,
        centerY: Float,
        displayWidth: Int,
        displayHeight: Int,
        insets: OverlayInsets,
        halfWidth: Int,
        halfHeight: Int,
        marginPx: Int = 0,
    ): Pair<Float, Float> = clampCenterX(centerX, displayWidth, insets, halfWidth, marginPx) to
        clampCenterY(centerY, displayHeight, insets, halfHeight, marginPx)

    /** Top-left position for a centre point, clamped inside the safe area. */
    fun positionForCenter(
        centerX: Float,
        centerY: Float,
        displayWidth: Int,
        displayHeight: Int,
        insets: OverlayInsets,
        overlayWidth: Int,
        overlayHeight: Int,
        marginPx: Int = 0,
    ): Pair<Int, Int> {
        val cx = if (centerX.isFinite()) centerX else displayWidth / 2f
        val cy = if (centerY.isFinite()) centerY else displayHeight / 2f
        return clampPosition(
            (cx - overlayWidth / 2f).roundToInt(),
            (cy - overlayHeight / 2f).roundToInt(),
            displayWidth,
            displayHeight,
            insets,
            overlayWidth,
            overlayHeight,
            marginPx,
        )
    }

    /**
     * Top-left position for persisted centre fractions of the full display,
     * clamped inside the (possibly new, post-rotation) safe area.
     */
    fun positionForCenterFractions(
        fractionX: Float,
        fractionY: Float,
        displayWidth: Int,
        displayHeight: Int,
        insets: OverlayInsets,
        overlayWidth: Int,
        overlayHeight: Int,
        marginPx: Int = 0,
    ): Pair<Int, Int> {
        val fx = if (fractionX.isFinite()) fractionX.coerceIn(0f, 1f) else 0.5f
        val fy = if (fractionY.isFinite()) fractionY.coerceIn(0f, 1f) else 0.5f
        return positionForCenter(
            fx * displayWidth,
            fy * displayHeight,
            displayWidth,
            displayHeight,
            insets,
            overlayWidth,
            overlayHeight,
            marginPx,
        )
    }

    /** Centre fractions of the full display for a top-left position. */
    fun centerFractions(
        x: Int,
        y: Int,
        overlayWidth: Int,
        overlayHeight: Int,
        displayWidth: Int,
        displayHeight: Int,
    ): Pair<Float, Float> {
        if (displayWidth <= 0 || displayHeight <= 0) return 0.5f to 0.5f
        return ((x + overlayWidth / 2f) / displayWidth) to
            ((y + overlayHeight / 2f) / displayHeight)
    }

    /**
     * Recomputes a valid clamped position after the display itself changed
     * (rotation swaps width/height and moves the insets to other edges):
     * the old position becomes centre fractions of the old display, which
     * are then resolved against the new display and its safe area.
     */
    fun reclampForNewDisplay(
        x: Int,
        y: Int,
        overlayWidth: Int,
        overlayHeight: Int,
        oldDisplayWidth: Int,
        oldDisplayHeight: Int,
        newDisplayWidth: Int,
        newDisplayHeight: Int,
        newInsets: OverlayInsets,
        marginPx: Int = 0,
    ): Pair<Int, Int> {
        if (oldDisplayWidth <= 0 || oldDisplayHeight <= 0) {
            return clampPosition(
                x, y, newDisplayWidth, newDisplayHeight, newInsets,
                overlayWidth, overlayHeight, marginPx,
            )
        }
        val fractions = centerFractions(
            x, y, overlayWidth, overlayHeight, oldDisplayWidth, oldDisplayHeight,
        )
        return positionForCenterFractions(
            fractions.first,
            fractions.second,
            newDisplayWidth,
            newDisplayHeight,
            newInsets,
            overlayWidth,
            overlayHeight,
            marginPx,
        )
    }
}

/** A fresh display size plus safe insets, queried at the moment of use. */
internal data class OverlayDisplayBounds(
    val width: Int,
    val height: Int,
    val insets: OverlayInsets,
)

/**
 * Current display bounds and safe insets for an overlay window: the maximum
 * window metrics with system-bars + display-cutout insets on API 30+, and a
 * status-bar-only fallback below that (the launcher overlay windows this
 * serves all ship on API 29+; only the status bar is guaranteed there).
 * Queried fresh rather than cached, because a rotation swaps the metrics
 * and moves the cutout/nav insets to other edges under a resting overlay.
 */
internal fun overlayDisplayBounds(
    context: Context,
    windowManager: WindowManager? = null,
): OverlayDisplayBounds {
    val wm = windowManager ?: runCatching {
        context.getSystemService(WindowManager::class.java)
    }.getOrNull()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
        try {
            val metrics = wm.maximumWindowMetrics
            val bounds = metrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                val insets = metrics.windowInsets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                return OverlayDisplayBounds(
                    bounds.width(),
                    bounds.height(),
                    OverlayInsets(insets.left, insets.top, insets.right, insets.bottom),
                )
            }
        } catch (error: Throwable) {
            Log.w("CameraBubble", "maximumWindowMetrics unavailable", error)
        }
    }
    val metrics = context.resources.displayMetrics
    val statusBar = runCatching {
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        if (id > 0) context.resources.getDimensionPixelSize(id) else 0
    }.getOrDefault(0).takeIf { it > 0 }
        ?: (24 * metrics.density).roundToInt()
    return OverlayDisplayBounds(
        metrics.widthPixels,
        metrics.heightPixels,
        OverlayInsets(top = statusBar),
    )
}

/**
 * Registers an application-context [ComponentCallbacks] that fires on every
 * configuration change — including a device rotation while TapSwoop is
 * backgrounded mid-take, where the portrait-locked activity itself never
 * rotates. The caller unregisters with [unregisterOverlayDisplayCallbacks].
 */
internal fun registerOverlayDisplayCallbacks(
    context: Context,
    onChange: () -> Unit,
): ComponentCallbacks {
    val callbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) = onChange()

        override fun onLowMemory() = Unit
    }
    context.applicationContext.registerComponentCallbacks(callbacks)
    return callbacks
}

internal fun unregisterOverlayDisplayCallbacks(
    context: Context,
    callbacks: ComponentCallbacks?,
) {
    if (callbacks != null) {
        runCatching { context.applicationContext.unregisterComponentCallbacks(callbacks) }
    }
}

/**
 * Front-camera bubble: a shaped live preview shown while the recorder setup
 * is open, plus the separate camera track recorded alongside the screen.
 *
 * The recorded track is a sibling `<take>-webcam.mp4` file, never composited
 * into the screen capture: the editor owns placement/shape/size and the
 * exporter composites it, exactly like upstream's desktop webcam flow. The
 * bubble window is therefore preview-only — [hideForRecording] removes it
 * before the first frame so the preview cannot burn into the screen track,
 * while the same camera device keeps feeding the segment recorder.
 *
 * Mode B (`showCameraPreviewWhileRecording`) keeps this preview window on
 * screen during the take in preview-only mode: [previewWhileRecording]
 * blocks [hideForRecording] and [beginTrackSegment], so there is no separate
 * track, no editor bubble over the burned-in one, and no preview-surface
 * teardown under a fresh recorder session.
 *
 * This object is the single owner of the front camera device. Preview
 * ([start]) and track segments ([beginTrackSegment]) share one device and
 * one repeating session whose targets are rebuilt whenever the surface set
 * changes (preview shown/hidden, segment start/stop). Dragging the preview
 * persists its centre as display fractions; the capture service seeds the
 * editor defaults from those fractions and the preferred shape.
 */
object CameraBubble {
    private const val TAG = "CameraBubble"

    enum class Shape(val widthDp: Int, val heightDp: Int) {
        CIRCLE(120, 120),
        SQUARE(112, 112),
        RECTANGLE(168, 112),
        TRIANGLE(124, 124);

        val aspect: Float get() = widthDp.toFloat() / heightDp.toFloat()

        companion object {
            fun fromName(name: String?): Shape =
                entries.firstOrNull { it.name == name } ?: CIRCLE
        }
    }

    private val lock = Any()
    private var thread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    /**
     * Set when [stopInternal] has handed the camera thread its teardown:
     * the posted `closeCamera()` + `quitSafely()` must not run against a
     * thread a later start has already revived. [ensureCameraThread]
     * clears it when it creates a fresh thread.
     */
    @Volatile
    private var cameraShutdown = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var windowManager: WindowManager? = null
    private var container: FrameLayout? = null
    private var textureView: TextureView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var appContext: Context? = null
    private var displayWidth = 0
    private var displayHeight = 0
    private var displayInsets = OverlayInsets()
    private var bubbleMarginPx = 0
    private var displayCallbacks: ComponentCallbacks? = null
    private var displayCallbackContext: Context? = null

    // Camera device and preview stream state. `characteristics` and the chosen
    // preview size are volatile because the main-thread preview transform also
    // reads them; the rest stays on the camera thread.
    private var cameraId: String? = null

    @Volatile
    private var characteristics: CameraCharacteristics? = null
    private var previewSurface: Surface? = null

    /** Chosen camera stream size feeding the preview; source aspect = w / h. */
    @Volatile
    private var previewStreamSize: Size? = null

    // Last preview matrix applied, on the main thread only. Lets the per-frame
    // display check skip rebuilding a matrix whose inputs did not change.
    private var appliedTexture: TextureView? = null
    private var appliedViewWidth = 0
    private var appliedViewHeight = 0
    private var appliedBufferWidth = 0
    private var appliedBufferHeight = 0
    private var appliedMirror = false

    // Track (separate-file) recorder state, touched only on the camera thread.
    private var recorder: MediaRecorder? = null
    private var recorderSurface: Surface? = null
    private var recorderStarted = false
    private var deviceOpening = false
    private var sessionGeneration = 0

    @Volatile
    private var trackHandle: TrackHandle? = null

    @Volatile
    private var trackActive = false

    /** One recorded camera segment; the service awaits [stopped] at segment end. */
    class TrackHandle(val file: File) {
        @Volatile
        var startedMonoUs = -1L

        @Volatile
        var failed = false

        /**
         * First failure reason, when known ("Camera disconnected", "Camera
         * error (2)", ...). The capture service logs it in the segment
         * outcome and folds it into the saved-recording notice, so a track
         * that died mid-take is distinguishable from one that never started.
         */
        @Volatile
        var failureReason: String? = null

        /** MP4 display turn the segment recorder wrote; the join re-applies it. */
        @Volatile
        var orientationHint = 0

        /** Recorder stream size chosen for this segment (0 until started). */
        @Volatile
        var videoWidth = 0

        @Volatile
        var videoHeight = 0

        val stopped = CountDownLatch(1)
    }

    @Volatile
    var attached = false
        private set

    @Volatile
    var shape: Shape = Shape.CIRCLE
        private set

    /**
     * Mode B for the current take: the preview window stays alive and
     * preview-only during capture (burned into the screen track), so no
     * separate MediaRecorder segment may start. Set by the capture service
     * at take start/resume from the take's preference snapshot; cleared by
     * [stop]. While set, [hideForRecording] and [beginTrackSegment] are
     * no-ops/failures rather than teardown — the live bubble must never be
     * closed or glitched mid-take by overlay start/stop plumbing.
     */
    @Volatile
    var previewWhileRecording: Boolean = false
        private set

    fun setPreviewWhileRecordingMode(enabled: Boolean) {
        previewWhileRecording = enabled
    }

    fun isPreviewWhileRecording(): Boolean = previewWhileRecording

    private val mainHandler = Handler(Looper.getMainLooper())

    fun start(context: Context) {
        val app = context.applicationContext
        mainHandler.post { startInternal(app) }
    }

    fun stop() {
        mainHandler.post { stopInternal() }
    }

    /**
     * Starts one camera-track segment recording to [file] (unmirrored; the
     * editor's mirror setting owns display flipping, as on desktop). The
     * recorder starts asynchronously once the capture session configures —
     * [TrackHandle.startedMonoUs] records that instant for sync offsets.
     * Failures fail open: the handle reports [TrackHandle.failed] and the
     * screen recording continues without a camera track.
     */
    fun beginTrackSegment(context: Context, file: File): TrackHandle {
        val handle = TrackHandle(file)
        val app = context.applicationContext
        if (previewWhileRecording) {
            // Mode B: the live preview is burned into the screen track.
            // Starting a recorder here would put a second bubble (the
            // editor's) over the burned-in one and reintroduce the preview
            // surface teardown this mode exists to avoid.
            handle.failed = true
            handle.failureReason = "Camera preview is kept visible while recording"
            handle.stopped.countDown()
            return handle
        }
        if (ContextCompat.checkSelfPermission(app, android.Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            handle.failed = true
            handle.failureReason = "Camera permission denied"
            handle.stopped.countDown()
            return handle
        }
        synchronized(lock) {
            if (trackActive) {
                handle.failed = true
                handle.failureReason = "Camera track already active"
                handle.stopped.countDown()
                return handle
            }
            trackHandle = handle
            trackActive = true
        }
        ensureCameraThread(app)
        val handler = cameraHandler
        if (handler == null) {
            synchronized(lock) {
                trackHandle = null
                trackActive = false
            }
            handle.failed = true
            handle.failureReason = "Camera unavailable"
            handle.stopped.countDown()
            return handle
        }
        handler.post { startRecorder(app, handle) }
        return handle
    }

    /** Stops a segment recorder and rebuilds the session preview-only. */
    fun stopTrackSegment(handle: TrackHandle) {
        val handler = cameraHandler
        if (handler == null) {
            handle.stopped.countDown()
            return
        }
        handler.post {
            try {
                if (recorderStarted) {
                    runCatching { recorder?.stop() }
                        .onFailure { error ->
                            Log.w(TAG, "camera recorder stop failed", error)
                            // A recorder that will not stop cleanly usually
                            // left no readable MP4; say so on the handle
                            // instead of reporting a usable segment.
                            handle.failed = true
                            if (handle.failureReason == null) {
                                handle.failureReason =
                                    "Camera recorder failed to stop: ${error.message ?: error.javaClass.simpleName}"
                            }
                        }
                }
            } finally {
                releaseRecorder()
                synchronized(lock) {
                    if (trackHandle === handle) {
                        trackHandle = null
                        trackActive = false
                    }
                }
                configureSession()
                handle.stopped.countDown()
            }
        }
    }

    /**
     * Removes the preview window before the first captured frame (the track
     * keeps recording; only the on-screen preview goes away). The device and
     * thread stay alive for the active segment.
     */
    fun hideForRecording() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hideForRecordingInternal()
        } else {
            mainHandler.post { hideForRecordingInternal() }
        }
    }

    private fun hideForRecordingInternal() {
        if (previewWhileRecording) return
        synchronized(lock) {
            if (!attached) return
            attached = false
        }
        unregisterBubbleDisplayCallbacks()
        val host = container
        val wm = windowManager
        if (host != null && wm != null) {
            runCatching { wm.removeView(host) }
        }
        synchronized(lock) {
            container = null
            textureView = null
            layoutParams = null
        }
        appliedTexture = null
    }

    private fun ensureCameraThread(app: Context) {
        synchronized(lock) {
            if (thread != null && !cameraShutdown) return
            val created = HandlerThread("recordly-camera-bubble").apply { start() }
            thread = created
            cameraHandler = Handler(created.looper)
            cameraShutdown = false
            appContext = app
            shape = Shape.fromName(SettingsStore(app).preferredCameraShape())
        }
    }

    fun setShape(context: Context, next: Shape) {
        val app = context.applicationContext
        SettingsStore(app).mergeRecordingPreference(
            SettingsStore.KEY_CAMERA_SHAPE,
            next.name,
        )
        mainHandler.post {
            shape = next
            if (!attached) return@post
            val container = container ?: return@post
            val params = layoutParams ?: return@post
            val wm = windowManager ?: return@post
            val bounds = refreshDisplayBounds(app, wm)
            val size = shapeSizePx(app)
            // Keep the bubble's centre where it was; clamp into the safe area.
            val centerX = params.x + params.width / 2f
            val centerY = params.y + params.height / 2f
            params.width = size.first
            params.height = size.second
            val clamped = OverlayBounds.positionForCenter(
                centerX, centerY,
                bounds.width, bounds.height, bounds.insets,
                size.first, size.second, bubbleMarginPx,
            )
            params.x = clamped.first
            params.y = clamped.second
            runCatching { wm.updateViewLayout(container, params) }
            applyOutline()
            // The stream aspect follows the shape; resize the buffer and
            // rebuild the session at the new size.
            cameraHandler?.post { resizePreviewStream(app) }
        }
    }

    private fun startInternal(app: Context) {
        synchronized(lock) {
            if (attached) return
        }
        if (!Settings.canDrawOverlays(app)) {
            Log.w(TAG, "camera bubble skipped: overlay permission missing")
            return
        }
        if (ContextCompat.checkSelfPermission(app, android.Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "camera bubble skipped: camera permission missing")
            return
        }
        val wm = app.getSystemService(WindowManager::class.java) ?: return
        val bounds = refreshDisplayBounds(app, wm)
        if (displayWidth <= 0 || displayHeight <= 0) return
        shape = Shape.fromName(SettingsStore(app).preferredCameraShape())

        ensureCameraThread(app)
        val thread = this.thread
        this.windowManager = wm
        this.appContext = app

        val (widthPx, heightPx) = shapeSizePx(app)
        // Restore by persisted centre fractions, clamped inside the safe
        // area (below the status bar / clear of a punch-hole cutout) rather
        // than the raw display corner, so a bubble saved near an edge in one
        // orientation cannot resurface under the cutout in another.
        val center = SettingsStore(app).cameraCenter()
        val start = OverlayBounds.positionForCenterFractions(
            center?.first ?: 0.83f,
            center?.second ?: 0.80f,
            bounds.width, bounds.height, bounds.insets,
            widthPx, heightPx, bubbleMarginPx,
        )
        val left = start.first
        val top = start.second

        val host = FrameLayout(app)
        host.clipToOutline = true
        val texture = TextureView(app)
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                cameraHandler?.post { onPreviewSurfaceAvailable(app, st) }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                // TextureView.onSizeChanged() resets the producer to the view
                // size; re-assert the camera stream size the matrix expects.
                previewStreamSize?.let { st.setDefaultBufferSize(it.width, it.height) }
                // The size change also drops the layer's transform. Invalidate
                // the cache so the matrix is re-applied even though its input
                // dimensions are unchanged; otherwise the preview falls back
                // to the stretched, unrotated default (seen on the emulator).
                appliedTexture = null
                applyPreviewTransform()
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                cameraHandler?.post { onPreviewSurfaceGone() }
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
        host.addView(
            texture,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        host.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyOutline()
            // A layout pass can reset the layer transform; always rebuild.
            appliedTexture = null
            applyPreviewTransform()
        }
        installDrag(app, host)

        val params = WindowManager.LayoutParams(
            widthPx,
            heightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = left
            y = top
            // No SHORT_EDGES cutout mode: toggling it recreates the host
            // activity (config change), which used to detach capture hooks
            // mid-setup. The bubble clamps inside the safe area instead.
        }
        try {
            wm.addView(host, params)
        } catch (error: Throwable) {
            Log.w(TAG, "camera bubble window failed", error)
            thread?.quitSafely()
            return
        }
        synchronized(lock) {
            container = host
            textureView = texture
            layoutParams = params
            attached = true
        }
        registerBubbleDisplayCallbacks(app)
        host.post { applyOutline(); applyPreviewTransform() }
    }

    /**
     * Re-clamps the bubble after a display/configuration change (rotation
     * swaps the bounds and moves the cutout/bar insets to other edges).
     * Called from the application-context callbacks registered while the
     * bubble is attached — which fire even while TapSwoop is backgrounded —
     * and from `MainActivity.onConfigurationChanged`. Idempotent: a second
     * call recomputes fractions from the already-updated bounds.
     */
    fun refreshForDisplayChange() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            reclampForDisplayChange()
        } else {
            mainHandler.post { reclampForDisplayChange() }
        }
    }

    private fun reclampForDisplayChange() {
        val app = appContext ?: return
        val wm = windowManager ?: return
        val host = container ?: return
        val params = layoutParams ?: return
        if (!attached || params.width <= 0 || params.height <= 0) return
        val oldWidth = displayWidth
        val oldHeight = displayHeight
        val bounds = refreshDisplayBounds(app, wm)
        if (bounds.width <= 0 || bounds.height <= 0) return
        val clamped = OverlayBounds.reclampForNewDisplay(
            params.x, params.y, params.width, params.height,
            oldWidth, oldHeight,
            bounds.width, bounds.height, bounds.insets,
            bubbleMarginPx,
        )
        if (clamped.first != params.x || clamped.second != params.y) {
            params.x = clamped.first
            params.y = clamped.second
            runCatching { wm.updateViewLayout(host, params) }
        }
        appliedTexture = null
        applyPreviewTransform()
        // A quarter-turn also swaps which stream size presents upright
        // (choosePreviewSizeForShape keys off the display rotation), so the
        // old buffer dimensions would leave the Mode B preview — burned
        // straight into the take — stretched or side-turned. Recompute the
        // preview stream on the camera thread (it reconfigures the
        // session) whenever the display actually changed size.
        if (bounds.width != oldWidth || bounds.height != oldHeight) {
            cameraHandler?.post { resizePreviewStream(app) }
        }
    }

    private fun registerBubbleDisplayCallbacks(app: Context) {
        if (displayCallbacks != null) return
        displayCallbackContext = app
        displayCallbacks = registerOverlayDisplayCallbacks(app) {
            refreshForDisplayChange()
        }
    }

    private fun unregisterBubbleDisplayCallbacks() {
        val context = displayCallbackContext ?: appContext
        if (context != null) {
            unregisterOverlayDisplayCallbacks(context, displayCallbacks)
        }
        displayCallbacks = null
        displayCallbackContext = null
    }

    /** Fresh bounds + insets, cached for drag math and rotation reclamps. */
    private fun refreshDisplayBounds(
        context: Context,
        wm: WindowManager,
    ): OverlayDisplayBounds {
        val bounds = overlayDisplayBounds(context, wm)
        displayWidth = bounds.width
        displayHeight = bounds.height
        displayInsets = bounds.insets
        bubbleMarginPx = (12 * context.resources.displayMetrics.density).roundToInt()
        return bounds
    }

    private fun clampBubblePosition(x: Int, y: Int, widthPx: Int, heightPx: Int): Pair<Int, Int> =
        OverlayBounds.clampPosition(
            x, y, displayWidth, displayHeight, displayInsets,
            widthPx, heightPx, bubbleMarginPx,
        )

    /**
     * Tears the bubble down with thread affinity: this runs on the main
     * thread (posted by [stop]) and owns the window/views, while the
     * Camera2 device, session and recorder are owned by the camera
     * thread — `closeCamera()` + `looper.quitSafely()` are posted there,
     * guarded by [cameraShutdown] so a stale teardown cannot close a
     * camera a restart has already reopened.
     */
    private fun stopInternal() {
        previewWhileRecording = false
        unregisterBubbleDisplayCallbacks()
        val handler: Handler?
        val cameraThread: HandlerThread?
        synchronized(lock) {
            if (!attached && device == null && thread == null && !trackActive) return
            attached = false
            cameraShutdown = true
            handler = cameraHandler
            cameraThread = thread
            cameraHandler = null
            thread = null
        }
        // Views live on the main thread: remove the window here.
        val host = container
        val wm = windowManager
        if (host != null && wm != null) {
            runCatching { wm.removeView(host) }
        }
        synchronized(lock) {
            container = null
            textureView = null
            layoutParams = null
            windowManager = null
            appContext = null
        }
        appliedTexture = null
        // Camera resources live on the camera thread: close them there.
        // Awaited (bounded) because start/stop are both main-thread posts:
        // without the latch a restart could reopen the camera between this
        // teardown and the camera thread running it, and the stale
        // closeCamera would then shut the new session. The shutdown flag
        // is the belt to the latch's braces if the wait ever times out.
        if (handler != null && cameraThread != null) {
            val cameraClosed = CountDownLatch(1)
            handler.post {
                try {
                    if (cameraShutdown) {
                        closeCamera()
                    }
                } finally {
                    cameraThread.quitSafely()
                    cameraClosed.countDown()
                }
            }
            if (!cameraClosed.await(3L, TimeUnit.SECONDS)) {
                Log.w(TAG, "camera thread did not finish teardown in time")
            }
        } else {
            // No camera thread was ever started (nothing to close on it);
            // a device without a thread cannot exist, so this is inert.
            cameraThread?.quitSafely()
        }
    }

    private fun installDrag(app: Context, host: FrameLayout) {
        var startRawX = 0f
        var startRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        host.setOnTouchListener { _, event ->
            val params = layoutParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Refresh once per gesture: a rotation since the last
                    // touch must not leave the drag clamping against the
                    // previous orientation's bounds and insets.
                    windowManager?.let { wm ->
                        val bounds = refreshDisplayBounds(app, wm)
                        if (bounds.width > 0 && bounds.height > 0) {
                            val clamped = clampBubblePosition(
                                params.x, params.y, params.width, params.height,
                            )
                            if (clamped.first != params.x || clamped.second != params.y) {
                                params.x = clamped.first
                                params.y = clamped.second
                                runCatching { wm.updateViewLayout(host, params) }
                            }
                        }
                    }
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startRawX
                    val dy = event.rawY - startRawY
                    if (!dragging && hypot(dx, dy) > 12f) dragging = true
                    if (dragging) {
                        val wm = windowManager ?: return@setOnTouchListener true
                        val clamped = clampBubblePosition(
                            startX + dx.roundToInt(),
                            startY + dy.roundToInt(),
                            params.width, params.height,
                        )
                        params.x = clamped.first
                        params.y = clamped.second
                        runCatching { wm.updateViewLayout(host, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging && displayWidth > 0 && displayHeight > 0) {
                        val fractions = OverlayBounds.centerFractions(
                            params.x, params.y, params.width, params.height,
                            displayWidth, displayHeight,
                        )
                        SettingsStore(app).setCameraCenter(fractions.first, fractions.second)
                    }
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun shapeSizePx(context: Context): Pair<Int, Int> {
        val density = context.resources.displayMetrics.density
        return (shape.widthDp * density).roundToInt() to
            (shape.heightDp * density).roundToInt()
    }

    /** Main-thread entry point for [applyPreviewTransformNow]. */
    private fun applyPreviewTransform() {
        val texture = textureView ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyPreviewTransformNow(texture)
        } else {
            mainHandler.post { applyPreviewTransformNow(texture) }
        }
    }

    /**
     * Rebuilds the preview matrix: square pixels, cover-cropped, and mirrored.
     *
     * The preview SurfaceTexture arrives **already display-oriented**: the
     * camera HAL applies its buffer transform for SurfaceTexture consumers.
     * Adding the sensor rotation here rotated an upright face onto its side
     * on both the API 37 emulator and the Nord 5. Only MediaRecorder's surface
     * receives raw landscape frames, so only the recorded track needs the MP4
     * orientation hint ([uprightRotationDegrees]).
     *
     * `Matrix.post*` calls compose in call order, with the view centre as the
     * pivot throughout:
     * 1. undo TextureView's default stretch-to-view so buffer pixels are square;
     * 2. scale uniformly to cover the view (center-crop, never letterbox);
     * 3. mirror horizontally for the front camera, last, so the selfie image
     *    faces the same way as a mirror.
     */
    private fun applyPreviewTransformNow(texture: TextureView) {
        val viewWidth = texture.width
        val viewHeight = texture.height
        if (viewWidth <= 0 || viewHeight <= 0) return
        val buffer = previewStreamSize ?: return
        if (buffer.width <= 0 || buffer.height <= 0) return
        val mirror = isFrontCamera()
        if (texture === appliedTexture &&
            viewWidth == appliedViewWidth &&
            viewHeight == appliedViewHeight &&
            buffer.width == appliedBufferWidth &&
            buffer.height == appliedBufferHeight &&
            mirror == appliedMirror
        ) {
            return
        }

        val sourceWidth = buffer.width.toFloat()
        val sourceHeight = buffer.height.toFloat()
        val viewW = viewWidth.toFloat()
        val viewH = viewHeight.toFloat()
        val centerX = viewW / 2f
        val centerY = viewH / 2f
        // Cover, not fit: crop the smaller axis instead of stretching either.
        val cover = maxOf(viewW / sourceWidth, viewH / sourceHeight)

        val matrix = Matrix()
        // TextureView draws the buffer stretched across the view; undo that
        // first so the uniform cover scale below keeps faces in proportion.
        // (This is why the old mirror-only matrix looked vertically squeezed.)
        matrix.postScale(sourceWidth / viewW, sourceHeight / viewH, centerX, centerY)
        matrix.postScale(cover, cover, centerX, centerY)
        // Selfie mirror last: a horizontal flip in the final upright frame.
        // Only the preview is mirrored; the recorded track stays unmirrored.
        if (mirror) matrix.postScale(-1f, 1f, centerX, centerY)
        texture.setTransform(matrix)

        appliedTexture = texture
        appliedViewWidth = viewWidth
        appliedViewHeight = viewHeight
        appliedBufferWidth = buffer.width
        appliedBufferHeight = buffer.height
        appliedMirror = mirror
    }

    /**
     * Clockwise turn for MediaRecorder's MP4 orientation hint.
     *
     * The recorded track receives raw landscape frames with no display
     * transform, unlike the preview SurfaceTexture:
     * - front: (SENSOR_ORIENTATION + display) % 360;
     * - back:  (SENSOR_ORIENTATION - display + 360) % 360.
     * A 270-degree front sensor on a portrait display (0) therefore writes 270.
     */
    private fun uprightRotationDegrees(app: Context?): Int =
        uprightRotationDegrees(displayRotationDegrees(app))

    private fun uprightRotationDegrees(displayRotation: Int): Int {
        val sensorOrientation =
            characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        return CameraOrientation.uprightRotationDegrees(
            sensorOrientation,
            displayRotation,
            isFrontCamera(),
        )
    }

    /** Display turn in degrees; the bubble lives on the default display. */
    @Suppress("DEPRECATION")
    private fun displayRotationDegrees(app: Context?): Int {
        val context = app ?: return 0
        return runCatching {
            val rotation = context.getSystemService(WindowManager::class.java)
                ?.defaultDisplay?.rotation ?: Surface.ROTATION_0
            rotation * 90
        }.getOrElse { error ->
            Log.w(TAG, "display rotation unavailable", error)
            0
        }
    }

    /** Front when the camera reports front; unknown keeps the selfie mirror. */
    private fun isFrontCamera(): Boolean =
        characteristics?.get(CameraCharacteristics.LENS_FACING) !=
            CameraCharacteristics.LENS_FACING_BACK

    private fun applyOutline() {
        val host = container ?: return
        val width = host.width
        val height = host.height
        if (width <= 0 || height <= 0) return
        host.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                when (shape) {
                    Shape.CIRCLE -> outline.setOval(0, 0, width, height)
                    Shape.SQUARE -> outline.setRoundRect(
                        0, 0, width, height,
                        minOf(width, height) * 0.28f,
                    )
                    Shape.RECTANGLE -> outline.setRoundRect(
                        0, 0, width, height,
                        minOf(width, height) * 0.22f,
                    )
                    Shape.TRIANGLE -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            outline.setConvexPath(roundedTrianglePath(width, height))
                        } else {
                            outline.setRoundRect(0, 0, width, height, minOf(width, height) * 0.2f)
                        }
                    }
                }
            }
        }
        host.invalidateOutline()
    }

    /** Upward triangle whose three corners are replaced by quadratic arcs —
     *  rounded vertices, never sharp points, per the shape contract. */
    private fun roundedTrianglePath(width: Int, height: Int): Path {
        val vertices = listOf(
            width * 0.5f to height * 0.07f,
            width * 0.93f to height * 0.90f,
            width * 0.07f to height * 0.90f,
        )
        val radius = minOf(width, height) * 0.16f
        fun along(from: Pair<Float, Float>, to: Pair<Float, Float>, dist: Float): Pair<Float, Float> {
            val dx = to.first - from.first
            val dy = to.second - from.second
            val length = hypot(dx, dy).coerceAtLeast(1f)
            return (from.first + dx / length * dist) to (from.second + dy / length * dist)
        }
        val path = Path()
        for (index in vertices.indices) {
            val vertex = vertices[index]
            val previous = vertices[(index + vertices.size - 1) % vertices.size]
            val next = vertices[(index + 1) % vertices.size]
            val enter = along(vertex, previous, radius)
            val exit = along(vertex, next, radius)
            if (index == 0) path.moveTo(enter.first, enter.second)
            else path.lineTo(enter.first, enter.second)
            path.quadTo(vertex.first, vertex.second, exit.first, exit.second)
        }
        path.close()
        return path
    }

    /**
     * Picks a stream size whose *presented* aspect best matches the bubble.
     * On a 90/270 turn the buffer's axes swap, so the comparison uses h/w;
     * matching the aspect before that turn would pick a size that crops more.
     */
    private fun choosePreviewSizeForShape(app: Context, sizes: Array<Size>): Size =
        choosePreviewSize(
            sizes = sizes,
            targetAspect = shape.aspect,
            quarterTurn = uprightRotationDegrees(app) % 180 != 0,
        )

    private fun choosePreviewSize(
        sizes: Array<Size>,
        targetAspect: Float,
        quarterTurn: Boolean = false,
    ): Size {
        val candidates = sizes.filter { it.width >= 320 && it.height >= 240 }
        val pool = if (candidates.isNotEmpty()) candidates else sizes.toList()
        return pool.minByOrNull { size ->
            val bufferAspect = size.width.toFloat() / size.height
            // What the bubble will actually show after the sensor turn.
            val presentedAspect = if (quarterTurn) 1f / bufferAspect else bufferAspect
            abs(presentedAspect - targetAspect) * 10f +
                abs(size.width * size.height - 480 * 480 * targetAspect) / (480f * 480f)
        } ?: sizes.first()
    }

    private fun frontCameraId(manager: CameraManager): String? =
        manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_FRONT
        } ?: manager.cameraIdList.firstOrNull()

    private fun streamSizes(app: Context): Array<Size> {
        val manager = app.getSystemService(CameraManager::class.java) ?: return arrayOf(Size(640, 480))
        val id = cameraId ?: frontCameraId(manager) ?: return arrayOf(Size(640, 480))
        cameraId = id
        val chars = manager.getCameraCharacteristics(id)
        characteristics = chars
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        return map?.getOutputSizes(SurfaceTexture::class.java)?.takeIf { it.isNotEmpty() }
            ?: arrayOf(Size(640, 480))
    }

    private fun chooseRecorderSize(sizes: Array<Size>): Size {
        val candidates = sizes.filter { it.width in 320..1920 && it.height in 240..1920 }
        val pool = if (candidates.isNotEmpty()) candidates else sizes.toList()
        return pool.minByOrNull { size ->
            abs(size.width * size.height - 1280 * 720) + abs(size.width - 1280) * 720
        } ?: Size(640, 480)
    }

    // --- Everything below runs on the camera thread. ---

    private fun onPreviewSurfaceAvailable(app: Context, surfaceTexture: SurfaceTexture) {
        val size = choosePreviewSizeForShape(app, streamSizes(app))
        previewStreamSize = size
        surfaceTexture.setDefaultBufferSize(size.width, size.height)
        previewSurface = Surface(surfaceTexture)
        appliedTexture = null
        applyPreviewTransform()
        ensureDevice(app)
        configureSession()
    }

    private fun onPreviewSurfaceGone() {
        val surface = previewSurface
        previewSurface = null
        previewStreamSize = null
        runCatching { surface?.release() }
        if (trackActive) {
            // The segment recorder keeps the device, and the active session
            // already excludes this preview surface (configureSession), so
            // there is nothing to rebuild. Reconfiguring here would tear down
            // a session the recorder may just have started on.
        } else {
            closeCamera()
        }
    }

    private fun resizePreviewStream(app: Context) {
        val textureView = textureView ?: return
        val surfaceTexture = textureView.surfaceTexture ?: return
        val size = choosePreviewSizeForShape(app, streamSizes(app))
        previewStreamSize = size
        surfaceTexture.setDefaultBufferSize(size.width, size.height)
        appliedTexture = null
        applyPreviewTransform()
        configureSession()
    }

    private fun ensureDevice(app: Context) {
        if (device != null || deviceOpening) return
        val handler = cameraHandler ?: return
        try {
            val manager = app.getSystemService(CameraManager::class.java) ?: return
            val id = cameraId ?: frontCameraId(manager) ?: run {
                Log.w(TAG, "no camera device available")
                return
            }
            cameraId = id
            characteristics = manager.getCameraCharacteristics(id)
            deviceOpening = true
            @Suppress("MissingPermission")
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    deviceOpening = false
                    device = camera
                    configureSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    deviceOpening = false
                    Log.w(TAG, "camera disconnected")
                    camera.close()
                    if (device === camera) device = null
                    // Invalidate any session configured against the dead
                    // device before failing the track: its callbacks would
                    // otherwise race the recorder teardown below.
                    sessionGeneration++
                    failActiveTrack("Camera disconnected")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    deviceOpening = false
                    Log.w(TAG, "camera error: $error")
                    camera.close()
                    if (device === camera) device = null
                    sessionGeneration++
                    failActiveTrack("Camera error ($error)")
                }
            }, handler)
        } catch (error: Throwable) {
            deviceOpening = false
            Log.w(TAG, "ensureDevice failed", error)
        }
    }

    private fun configureSession() {
        val handler = cameraHandler ?: return
        val dev = device ?: return
        // Preview and track frames are never needed at the same time: the
        // setup window is removed before the first segment and comes back
        // only between takes. Excluding the preview surface while a track is
        // active is what makes segment start deterministic. Removing the
        // preview window queues its Surface teardown, and the segment recorder
        // can reach this method before that teardown runs; Camera2 then threw
        // `IllegalArgumentException: Surface was abandoned` and the take had no
        // camera file (reproduced on the API 37 emulator and a Nord 5).
        // `isValid` additionally drops a surface whose consumer is already
        // gone instead of handing it to the camera again.
        val targets = listOfNotNull(
            previewSurface.takeIf { !trackActive && recorderSurface == null },
            recorderSurface,
        ).filter { it.isValid }
        val generation = ++sessionGeneration
        try { session?.close() } catch (error: Throwable) { Log.w(TAG, "session close failed", error) }
        session = null
        if (targets.isEmpty()) return
        try {
            val recordingTrack = recorderSurface != null
            val requestBuilder = dev.createCaptureRequest(
                if (recordingTrack) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW,
            ).apply {
                targets.forEach { addTarget(it) }
                if (recordingTrack && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    // The MP4 hint handles the sensor turn. Keep the recorder's
                    // buffer in sensor coordinates even if the HAL offers auto
                    // rotate-and-crop for the portrait activity.
                    val modes = characteristics?.get(
                        CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES,
                    )
                    if (modes?.contains(CaptureRequest.SCALER_ROTATE_AND_CROP_NONE) == true) {
                        set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)
                    }
                }
                val afModes = characteristics?.get(
                    CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
                )
                if (afModes?.contains(CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true) {
                    set(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                    )
                }
            }
            @Suppress("DEPRECATION")
            dev.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(captureSession: CameraCaptureSession) {
                        if (generation != sessionGeneration) {
                            runCatching { captureSession.close() }
                            return
                        }
                        session = captureSession
                        try {
                            captureSession.setRepeatingRequest(
                                requestBuilder.build(),
                                null,
                                handler,
                            )
                            maybeStartRecorder()
                        } catch (error: Throwable) {
                            Log.w(TAG, "preview request failed", error)
                        }
                    }

                    override fun onConfigureFailed(captureSession: CameraCaptureSession) {
                        Log.w(TAG, "camera session configure failed")
                        runCatching { captureSession.close() }
                        if (generation == sessionGeneration && recorderSurface != null && !recorderStarted) {
                            trackHandle?.let { failTrack(it, "Camera session failed to configure") }
                        }
                    }
                },
                handler,
            )
        } catch (error: Throwable) {
            Log.w(TAG, "camera session failed", error)
            trackHandle?.let { failTrack(it, "Camera session failed: ${error.message ?: error.javaClass.simpleName}") }
        }
    }

    private fun startRecorder(app: Context, handle: TrackHandle) {
        try {
            val size = chooseRecorderSize(streamSizes(app))
            // Raw recorder frames stay landscape and unmirrored; this MP4 hint
            // is what lets players/editor show the track in portrait. Keep it
            // on the handle so a pause/resume join can rewrite it.
            val orientation = uprightRotationDegrees(app)
            handle.orientationHint = orientation
            // The join uses the encoded size and hint to align this segment
            // with the other camera segments across display changes.
            handle.videoWidth = size.width
            handle.videoHeight = size.height
            val created: MediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(app)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            created.apply {
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                setVideoSize(size.width, size.height)
                setVideoFrameRate(30)
                setOrientationHint(orientation)
                setVideoEncodingBitRate(2_500_000)
                setOutputFile(handle.file.absolutePath)
                prepare()
            }
            recorder = created
            recorderSurface = created.surface
            recorderStarted = false
            ensureDevice(app)
            configureSession()
        } catch (error: Throwable) {
            Log.w(TAG, "camera track segment failed to start", error)
            failTrack(handle, "Camera recorder failed to start: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun maybeStartRecorder() {
        val handle = trackHandle ?: return
        val created = recorder ?: return
        if (recorderStarted || !trackActive) return
        try {
            created.start()
            recorderStarted = true
            handle.startedMonoUs = System.nanoTime() / 1000L
        } catch (error: Throwable) {
            Log.w(TAG, "camera recorder start failed", error)
            failTrack(handle, "Camera recorder failed to start: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun releaseRecorder() {
        val created = recorder
        recorder = null
        recorderStarted = false
        runCatching { created?.release() }
        val surface = recorderSurface
        recorderSurface = null
        runCatching { surface?.release() }
    }

    /**
     * Fails the active track, if any, for a device-level loss (disconnect /
     * HAL error). Without this the callbacks only closed the device and the
     * segment looked successful: the handle kept `failed == false` and the
     * service could only discover the loss as a missing/unreadable file at
     * join time. The screen recording is never failed here — the handle is
     * simply marked so the service can report the camera loss at save time
     * and retry the camera on the next segment.
     */
    private fun failActiveTrack(reason: String) {
        val handle = trackHandle ?: return
        if (!trackActive) return
        failTrack(handle, reason)
    }

    private fun failTrack(handle: TrackHandle, reason: String? = null) {
        handle.failed = true
        if (handle.failureReason == null) {
            handle.failureReason = reason ?: "Camera recorder reported a failure"
        }
        releaseRecorder()
        synchronized(lock) {
            if (trackHandle === handle) {
                trackHandle = null
                trackActive = false
            }
        }
        configureSession()
        handle.stopped.countDown()
    }

    private fun closeCamera() {
        sessionGeneration++
        try { session?.close() } catch (error: Throwable) { Log.w(TAG, "session close failed", error) }
        try { device?.close() } catch (error: Throwable) { Log.w(TAG, "device close failed", error) }
        session = null
        device = null
        releaseRecorder()
        val surface = previewSurface
        previewSurface = null
        previewStreamSize = null
        runCatching { surface?.release() }
        val handle = synchronized(lock) {
            val current = trackHandle
            trackHandle = null
            trackActive = false
            current
        }
        // Closing the camera under an active track (service teardown) loses
        // that segment; record it instead of leaving a successful-looking
        // handle whose latch nobody counts down (stopInternal reads
        // trackHandle after closeCamera, where it is already null).
        if (handle != null) {
            handle.failed = true
            if (handle.failureReason == null) handle.failureReason = "Camera closed"
            handle.stopped.countDown()
        }
    }
}
