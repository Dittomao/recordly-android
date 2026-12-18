package app.recordly.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import android.widget.RemoteViews
import android.widget.Toast
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure dimension check for segment joining. A `MediaMuxer` video track's
 * width/height are fixed by the format it was created with, so a segment
 * encoded at any other size must never contribute samples to the joined
 * file — its SPS/PPS would contradict the track and corrupt the MP4.
 * A non-positive expected size means "no lock recorded" and does not
 * disqualify anything. Free of Android types for JVM tests.
 */
object SegmentCompatibility {

    fun dimensionsMatch(
        width: Int,
        height: Int,
        expectedWidth: Int,
        expectedHeight: Int,
    ): Boolean =
        expectedWidth <= 0 || expectedHeight <= 0 ||
            (width == expectedWidth && height == expectedHeight)
}

/**
 * Orphaned per-take scratch (`files/capture-<nanoTime>/segment-*.mp4`).
 *
 * A process kill or OOM mid-take strands the whole directory. The sweep is
 * deliberately conservative: it only ever deletes direct children of
 * `filesDir` that (a) match the scratch naming, (b) are older than
 * [MAX_ORPHAN_AGE_MS], and (c) are not the directory of the take currently
 * recording. Finished takes live under `media/recordings/` and never match.
 */
object CaptureScratchCleanup {

    const val MAX_ORPHAN_AGE_MS: Long = 2L * 60L * 60L * 1000L

    fun isScratchDirName(name: String): Boolean =
        name == "capture" || name.startsWith("capture-")

    fun isOrphan(
        dirName: String,
        lastModifiedMs: Long,
        nowMs: Long,
        activeDirPath: String?,
        candidatePath: String,
        maxAgeMs: Long = MAX_ORPHAN_AGE_MS,
    ): Boolean {
        if (!isScratchDirName(dirName)) return false
        if (activeDirPath != null && candidatePath == activeDirPath) return false
        // Unknown age (0) is not evidence of an orphan; a future stamp is
        // clock skew, not age.
        if (lastModifiedMs <= 0L) return false
        return nowMs - lastModifiedMs > maxAgeMs
    }

    /**
     * Deletes every orphaned scratch directory directly under [filesDir] and
     * returns those removed. Best-effort: listing or deletion failures are
     * skipped so a sweep can never break capture startup.
     */
    fun sweep(
        filesDir: File,
        activeDir: File?,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = MAX_ORPHAN_AGE_MS,
    ): List<File> {
        val deleted = ArrayList<File>()
        val children = runCatching { filesDir.listFiles() }.getOrNull() ?: return deleted
        for (child in children) {
            if (!child.isDirectory) continue
            val orphan = isOrphan(
                child.name,
                child.lastModified(),
                nowMs,
                activeDir?.absolutePath,
                child.absolutePath,
                maxAgeMs,
            )
            if (orphan && runCatching { child.deleteRecursively() }.getOrDefault(false)) {
                deleted.add(child)
            }
        }
        return deleted
    }
}

/**
 * Storage guard for capture: a free-space preflight before a take starts and
 * honest classification of "the disk filled up" failures afterwards.
 *
 * A recording writes segment files and then a joined MP4, so starting (or
 * resuming) with almost no space free guarantees a truncated take. The
 * preflight threshold is deliberately a margin, not a prediction of the
 * take's final size: below it the honest outcome is to refuse with a clear
 * message instead of producing "The recording produced no video" seconds
 * later. An unknown reading (-1, the stat failed) never blocks a take —
 * a broken stat must not masquerade as a full disk. Free of Android types
 * for JVM tests; the service supplies the `StatFs` reading.
 */
object CaptureStoragePreflight {

    /** Minimum free margin expected before capture starts. */
    const val MIN_FREE_BYTES: Long = 100L * 1024L * 1024L

    const val LOW_STORAGE_MESSAGE =
        "Not enough storage space to start the recording. Free up space and try again."

    const val NO_SPACE_MESSAGE = "Not enough storage space to finish the recording"

    fun isCriticallyLow(freeBytes: Long, minimumFreeBytes: Long = MIN_FREE_BYTES): Boolean =
        freeBytes >= 0L && freeBytes < minimumFreeBytes

    fun preflightMessage(freeBytes: Long, minimumFreeBytes: Long = MIN_FREE_BYTES): String? =
        if (isCriticallyLow(freeBytes, minimumFreeBytes)) LOW_STORAGE_MESSAGE else null

    /**
     * True when [error] (or any cause in its chain) reports a full disk.
     * MediaMuxer/MediaCodec surface this as an `IOException` whose message
     * carries the OS text ("No space left on device"), the errno name
     * ("ENOSPC") or the errno number, wrapped at various depths.
     */
    fun isNoSpaceError(error: Throwable?): Boolean {
        var current = error
        while (current != null) {
            if (isNoSpaceMessage(current.message)) return true
            current = current.cause
        }
        return false
    }

    private fun isNoSpaceMessage(message: String?): Boolean {
        if (message.isNullOrEmpty()) return false
        val text = message.lowercase()
        return text.contains("no space left") ||
            text.contains("enospc") ||
            text.contains("errno 28")
    }

    /**
     * Full-disk verdict for a failed finalize: the error says so, or the
     * disk is critically low right now (a truncated segment/muxer often
     * fails without an exception at all).
     */
    fun isNoSpaceFailure(error: Throwable?, freeBytes: Long): Boolean =
        isNoSpaceError(error) || isCriticallyLow(freeBytes)
}

/**
 * User-visible notices for partial capture failures, selected from plain
 * booleans so the service never has to guess at save time.
 *
 * A camera or microphone track dying mid-take must not fail an otherwise
 * valid screen recording, but it must not vanish silently either: the
 * saved-recording notice (toast + notification, see `notifySaved`) carries
 * the loss. Free of Android types for JVM tests.
 */
object CaptureFailureNotice {

    const val MICROPHONE_UNAVAILABLE_MESSAGE =
        "Microphone unavailable. Continuing screen recording without audio."

    const val MICROPHONE_INTERRUPTED_MESSAGE =
        "Microphone interrupted during recording — audio may be incomplete."

    const val CAMERA_INTERRUPTED_MESSAGE =
        "Camera interrupted during recording — camera video may be incomplete."

    const val CAMERA_UNAVAILABLE_MESSAGE =
        "Camera unavailable during recording — recording saved without camera video."

    fun microphoneNotice(interrupted: Boolean): String? =
        if (interrupted) MICROPHONE_INTERRUPTED_MESSAGE else null

    /**
     * Camera verdict for a finished take. A written track with a failed
     * segment in between is a partial loss (interrupted); an enabled camera
     * with no written track at all is unavailable — including the
     * single-segment case where the only segment died, and the
     * multi-segment case where every retry failed. A disabled camera is
     * never news.
     */
    fun cameraNotice(
        cameraEnabled: Boolean,
        webcamWritten: Boolean,
        anyCameraFailure: Boolean,
    ): String? = when {
        !cameraEnabled -> null
        webcamWritten && anyCameraFailure -> CAMERA_INTERRUPTED_MESSAGE
        webcamWritten -> null
        else -> CAMERA_UNAVAILABLE_MESSAGE
    }

    /** Joins distinct notices into one saved-recording message, or null. */
    fun combine(vararg notices: String?): String? =
        notices.filterNotNull().distinct().joinToString(" ").ifEmpty { null }

    /**
     * The notice attached to a saved recording. A storage failure replaces
     * the camera verdict (the camera part is then a symptom, not the
     * cause); the microphone verdict always rides along when present.
     */
    fun savedNotice(
        tapNotice: String?,
        microphoneInterrupted: Boolean,
        cameraEnabled: Boolean,
        webcamWritten: Boolean,
        cameraFailure: Boolean,
        storageFailed: Boolean,
    ): String? = combine(
        tapNotice,
        if (storageFailed) CaptureStoragePreflight.NO_SPACE_MESSAGE else null,
        microphoneNotice(microphoneInterrupted),
        if (storageFailed) {
            null
        } else {
            cameraNotice(cameraEnabled, webcamWritten, cameraFailure)
        },
    )
}

/**
 * Screen recording: MediaProjection → VirtualDisplay → MediaCodec(H.264) → MP4.
 *
 * Three Android rules shape this class, and each one costs a rewrite if broken:
 *
 *  1. `startForeground` must run **before** `getMediaProjection`. On API 34+ the
 *     consent token is bound to the foreground service; obtaining the projection
 *     first yields a projection that dies the moment the activity stops.
 *  2. Only **one** `VirtualDisplay` may be created per projection (API 34+). So
 *     pausing cannot tear the display down and recreate it; it detaches the
 *     encoder surface (`setSurface(null)`) and leaves the display alive.
 *  3. Because the display survives, every pause/resume cycle needs a **new**
 *     encoder: a MediaCodec cannot be restarted, and an encoder's timeline
 *     cannot skip a span. Each cycle is one "segment" — its own codec, surface
 *     and muxer — and the segments are joined on stop.
 *
 * Capture geometry is locked for the whole take (rule 4): the virtual
 * display is created once at the encoded size and never resized, and every
 * segment encodes at those dimensions, because a MediaMuxer track's
 * dimensions cannot change mid-file. A mid-take rotation therefore cannot
 * stretch or corrupt the track — SurfaceFlinger fits the rotated logical
 * display into the fixed frame (letterboxed), and tap telemetry is fitted
 * into the same locked frame ([CaptureGeometry] in TouchTelemetry.kt).
 * Resizing the display or encoder at rotation would produce segments whose
 * samples contradict the joined track, so resume and recovery always reuse
 * the locked size.
 *
 * A segment is also the unit of timestamp bookkeeping. Every frame's
 * presentation time comes from the producer in the monotonic clock, and the
 * joined timeline drops the paused spans, which is exactly what the telemetry
 * clock does ([TouchTelemetry.pauseClock]). That is what keeps a tap landing on
 * the frame it was made over, even across a pause.
 *
 * Each segment can also carry an AAC microphone stream. Both tracks are joined
 * against the first screen frame's clock, with the same paused spans removed.
 */
class ScreenCaptureService : Service() {

    // --- projection ------------------------------------------------------ //

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // Called when we stop it ourselves and when the user revokes capture
            // from the system UI. Only the latter is news: the take has already
            // ended, so it is recovered rather than stopped.
            if (stopping) return
            Log.i(TAG, "projection revoked by the system")
            CaptureSession.onCaptureInterrupted("Screen capture was stopped by the system.")
        }
    }

    // --- segments -------------------------------------------------------- //

    private val segments = ArrayList<Segment>()

    @Volatile
    private var recording = false

    @Volatile
    private var paused = false

    @Volatile
    private var stopping = false

    // Raw display size and encoded size at take start. Locked for the whole
    // take (see the class doc): resume/recovery never recompute them, so
    // every segment — and the joined muxer track — shares these dimensions
    // even if the device rotated while paused.
    private var width = 0
    private var height = 0
    private var encodeWidth = 0
    private var encodeHeight = 0
    private var densityDpi = 0

    private var microphoneEnabled = false
    private var cameraEnabled = false

    /**
     * Consecutive camera-track failures, reset by a segment that produced a
     * usable part.
     *
     * One failure is usually transient — the setup preview's surface is being
     * torn down, the camera was briefly busy, or a session configure lost a
     * race — so the next segment tries again instead of a single missed start
     * silencing the camera for the rest of the take. [MAX_CAMERA_TRACK_FAILURES]
     * in a row is treated as deterministic (no camera device, permission
     * revoked mid-take) and ends the retries. The screen track is never
     * affected either way.
     */
    private var cameraTrackFailures = 0

    /**
     * Whether any segment's camera track was unusable, and whether any
     * segment's microphone failed after producing samples. Both feed the
     * saved-recording notice in [CaptureFailureNotice]: the screen track is
     * saved either way, but the loss must reach the user instead of staying
     * a log line. Reset at take start; [recordCameraTrackOutcome] and
     * [endCurrentSegment] set them per segment so a paused-away or recovered
     * segment's loss survives into the final verdict.
     */
    private var cameraFailureDuringTake = false
    private var microphoneInterruptedDuringTake = false

    /** Last segment-start failure, for ENOSPC classification at the call site. */
    @Volatile
    private var segmentStartError: Throwable? = null

    private var microphoneUnavailableNotified = false
    private var tapFocusStarted = false
    private var tapFocusDisconnectsAtStart = 0
    private var recoveryAttempts = 0

    /** Where the joined timeline starts: the first frame's presentation time. */
    @Volatile
    private var timelineBasePtsUs = -1L

    private val originAligned = AtomicBoolean(false)

    private val finalizer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "recordly-capture").apply { isDaemon = true }
    }

    /**
     * Serialises everything that touches the encoder, muxer and projection.
     *
     * Those calls arrive from three places with no ordering between them: the
     * main thread (`ACTION_START`), the finalizer thread (`ACTION_STOP`,
     * notification pause) and the bridge's worker threads (`pause()`/`resume()`
     * straight from the renderer). A pause can legitimately arrive a few
     * milliseconds after start — the warm-start path does exactly that — so the
     * lock is not defensive, it is the ordering.
     */
    private val captureLock = Any()

    // ------------------------------------------------------------------ //
    // Lifecycle
    // ------------------------------------------------------------------ //

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        // Orphaned scratch from a process kill / OOM mid-take (see
        // CaptureScratchCleanup). Runs on the finalizer thread: sweeping
        // deletes files, which does not belong on the main thread, and the
        // age gate plus the active-dir skip make an early run harmless.
        runCatching { finalizer.execute { sweepOrphanCaptureDirs() } }
            .onFailure { Log.w(TAG, "orphan sweep dropped: finalizer shut down", it) }
    }

    private fun sweepOrphanCaptureDirs() {
        if (recording || stopping) return
        val deleted = CaptureScratchCleanup.sweep(filesDir, segmentDirOverride)
        if (deleted.isNotEmpty()) {
            Log.i(
                TAG,
                "swept ${deleted.size} orphan capture scratch dir(s): " +
                    deleted.joinToString(", ") { it.name },
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startCapture(intent)

            /** Finalize now. Reached only from [CaptureSession.stopAsync]. */
            ACTION_STOP -> handleStopAction()

            /**
             * The notification's Stop is a request to the renderer, not a
             * command to this service: the page owns the end of a take.
             */
            ACTION_STOP_FROM_NOTIFICATION -> CaptureSession.onStopFromTray()

            // A pause waits for the encoder to flush EOS, which can take a few
            // seconds; the main thread is not where that belongs.
            ACTION_TOGGLE_PAUSE -> runCatching {
                finalizer.execute {
                    if (paused) CaptureSession.resume() else CaptureSession.pause()
                }
            }.onFailure { Log.w(TAG, "pause toggle dropped: finalizer shut down", it) }

            else -> Log.w(TAG, "unknown action ${intent?.action}")
        }
        // A restart would try to reuse a dead projection token; the recording is
        // unrecoverable once the process is gone, so there is nothing to resume.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
        SileoOverlay.hideRecordingHud()
        CameraBubble.stop()
        if (recording) {
            // The projection dies with this service, so finish the file now on
            // a background thread rather than lose every segment on disk.
            if (Looper.myLooper() == Looper.getMainLooper()) {
                finalizer.execute { runCatching { stopInternal() } }
            } else {
                runCatching { stopInternal() }
            }
        } else {
            teardown()
        }
        finalizer.shutdown()
        super.onDestroy()
    }

    private fun startCapture(intent: Intent) = synchronized(captureLock) {
        startCaptureLocked(intent)
    }

    private fun startCaptureLocked(intent: Intent) {
        if (recording || stopping) {
            CaptureSession.onCaptureFailed("A recording is already in progress")
            return
        }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        if (resultData == null) {
            CaptureSession.onCaptureFailed("The screen capture permission was lost")
            stopSelf()
            return
        }

        microphoneEnabled = intent.getBooleanExtra(EXTRA_MICROPHONE, false) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        // The front camera records to a separate sibling track (the editor
        // composites it), so only the camera grant gates it — overlay drawing
        // is needed solely for the setup preview bubble.
        cameraEnabled = SettingsStore(this).preferredCameraEnabled() &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        cameraTrackFailures = 0
        cameraFailureDuringTake = false
        microphoneInterruptedDuringTake = false
        segmentStartError = null
        microphoneUnavailableNotified = false
        timelineBasePtsUs = -1L
        originAligned.set(false)
        // Android requires the projection to be tied to a live foreground
        // service. If the notification cannot start, continuing would leave a
        // recording with no reachable stop control (and no projection on 14+).
        if (!showNotification(starting = true)) {
            CaptureSession.onCaptureFailed("Could not start the recording service")
            stopSelf()
            return
        }

        // Storage preflight, after startForeground (the projection token is
        // bound to the live foreground service) but before consuming it:
        // a take started into a nearly full disk ends as a truncated file
        // and a generic "produced no video" error, so refuse up front with
        // the honest reason instead. An unreadable stat (-1) never blocks.
        val freeBytes = availableBytes(filesDir)
        CaptureStoragePreflight.preflightMessage(freeBytes)?.let { message ->
            Log.w(TAG, "capture preflight refused: $freeBytes bytes free in ${filesDir.path}")
            CaptureSession.onCaptureFailed(message)
            stopSelf()
            return
        }

        val manager = getSystemService(MediaProjectionManager::class.java)
        val obtained = try {
            manager.getMediaProjection(resultCode, resultData)
        } catch (error: Throwable) {
            Log.e(TAG, "getMediaProjection failed", error)
            null
        }
        if (obtained == null) {
            CaptureSession.onCaptureFailed("Could not start screen capture")
            stopSelf()
            return
        }
        projection = obtained
        obtained.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

        val metrics = displayMetrics()
        width = metrics.widthPixels and 1.inv()
        height = metrics.heightPixels and 1.inv()
        densityDpi = metrics.densityDpi
        val (resolvedWidth, resolvedHeight) = resolveSupportedEncodeSize(width, height)
        encodeWidth = resolvedWidth
        encodeHeight = resolvedHeight
        // Locked from here on: the virtual display is created once at this
        // size (API 34+ allows only one per projection) and never resized.
        // A mid-take rotation is handled by fitting, never by resizing the
        // display or encoder — see the class doc, rule 4.

        val display = try {
            obtained.createVirtualDisplay(
                "recordly-capture",
                encodeWidth,
                encodeHeight,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null,
                null,
                Handler(Looper.getMainLooper()),
            )
        } catch (error: Throwable) {
            Log.e(TAG, "createVirtualDisplay failed", error)
            null
        }
        if (display == null) {
            runCatching { obtained.stop() }
            projection = null
            CaptureSession.onCaptureFailed("Could not mirror the screen")
            stopSelf()
            return
        }
        virtualDisplay = display

        // Telemetry and capture share this boundary; the origin is corrected to
        // the first encoded frame's timestamp once the encoder reports it.
        recoveryAttempts = 0
        val tapStart = TelemetryClient.startSession(this)
        tapFocusStarted = tapStart?.connected == true
        // Don't silently record a whole take without taps when the user has
        // enabled Tap focus but the system's connection is no longer usable.
        if (!tapFocusStarted && TelemetryAccessibilityService.isEnabled(this)) {
            TelemetryClient.stopSession(this)
            teardown()
            CaptureSession.onCaptureFailed(
                "Tap focus lost its connection. Tap Fix in the recorder before trying again.",
            )
            stopSelf()
            return
        }
        tapFocusDisconnectsAtStart = tapStart?.disconnects ?: 0
        // Lock telemetry to the take-started raw dims (their aspect is the
        // encoded frame's aspect, alignment rounding aside). The telemetry
        // process tracks the *current* rotated size separately and fits tap
        // bounds into this locked frame — see CaptureGeometry.
        TelemetryClient.setScreenSize(width, height, this)

        // Only allocate scratch once the take can start. Keep unjoined
        // segments from a previous interrupted capture available for recovery.
        segmentDirOverride = File(filesDir, "capture-${System.nanoTime()}")
        segmentDir.mkdirs()

        // The setup preview must not burn into the screen track, and it must be
        // gone before the first camera-track segment configures its recorder.
        // Removing the preview window destroys its TextureView surface, and
        // CameraBubble answers that by reconfiguring (or closing) the camera
        // session. When the segment recorder configured first, that teardown
        // landed on top of the freshly configured session; the recorder then
        // never started and the take had no `-webcam.mp4` at all (seen on a
        // Nord 5, screen track and cursor sidecar both intact). Calling this
        // from the main thread before startSegment() posts the teardown to the
        // camera thread ahead of the recorder setup, so the queue orders them.
        // This only detaches the preview: the camera thread and component stay
        // alive, and beginTrackSegment reopens the device.
        if (cameraEnabled) CameraBubble.hideForRecording()

        val first = startSegment(pauseOffsetMs = 0L)
        if (first == null) {
            TelemetryClient.stopSession(this)
            // The take never started; don't leave the just-created scratch
            // directory (and any partial first segment) behind as debris.
            cleanupSegments()
            teardown()
            CaptureSession.onCaptureFailed(
                encoderFailureMessage("Could not start the video encoder"),
            )
            stopSelf()
            return
        }

        recording = true
        paused = false
        stopping = false
        SileoOverlay.showRecordingHud(this)
        showNotification()
        CaptureSession.onCaptureStarted(microphoneEnabled)
        Log.i(TAG, "capture started ${width}x$height (encode ${encodeWidth}x$encodeHeight) @ $densityDpi (microphone=$microphoneEnabled)")
    }

    /**
     * Free bytes on [dir]'s volume, or -1 when the stat failed. -1 is
     * "unknown", never "full": [CaptureStoragePreflight] treats it as such.
     */
    private fun availableBytes(dir: File): Long = runCatching {
        StatFs(dir.path).availableBytes
    }.getOrElse { error ->
        Log.w(TAG, "free-space stat failed for ${dir.path}", error)
        -1L
    }

    /**
     * [fallback] unless the last segment-start failure was a full disk, in
     * which case the honest storage message replaces the generic encoder
     * wording (the encoder is not what failed).
     */
    private fun encoderFailureMessage(fallback: String): String =
        if (CaptureStoragePreflight.isNoSpaceError(segmentStartError)) {
            CaptureStoragePreflight.NO_SPACE_MESSAGE
        } else {
            fallback
        }

    /**
     * The display's real size, not the app's window.
     *
     * `resources.displayMetrics` follows the window on API 30+ (window size
     * classes), which would crop the recording to our own activity. The display
     * is what is being mirrored.
     */
    private fun displayMetrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        val bounds = try {
            val wm = getSystemService(WindowManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) wm?.maximumWindowMetrics?.bounds else null
        } catch (error: Throwable) {
            Log.w(TAG, "maximumWindowMetrics unavailable", error)
            null
        }
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            dm.widthPixels = bounds.width()
            dm.heightPixels = bounds.height()
            dm.densityDpi = resources.displayMetrics.densityDpi
            return dm
        }
        @Suppress("DEPRECATION")
        val display: Display? = getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        display?.getRealMetrics(dm)
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0) {
            dm.widthPixels = resources.displayMetrics.widthPixels
            dm.heightPixels = resources.displayMetrics.heightPixels
            dm.densityDpi = resources.displayMetrics.densityDpi
        }
        return dm
    }

    // ------------------------------------------------------------------ //
    // Pause / resume
    // ------------------------------------------------------------------ //

    private fun pauseInternal(): Boolean = synchronized(captureLock) {
        pauseInternalLocked()
    }

    private fun pauseInternalLocked(): Boolean {
        if (!recording || paused || stopping) return false
        paused = true
        // Same instant for the telemetry clock and for the next segment's
        // offset, so the two timelines stay in lockstep.
        val boundary = SystemClock.uptimeMillis()
        val endMonoUs = System.nanoTime() / 1000L
        TelemetryClient.pauseClock(boundary, this)
        SileoOverlay.dispatchRecordingEvent("tapswoop-recording-paused")
        // The camera track stops with the segment below (endCurrentSegment),
        // in lockstep with the screen encoder and the telemetry clock.
        // Detach before ending the segment so SurfaceFlinger cleanly disconnects
        // before the encoder releases its BufferQueue consumer.
        runCatching { virtualDisplay?.surface = null }
        endCurrentSegment(endMonoUs)
        showNotification()
        Log.i(TAG, "capture paused")
        return true
    }

    private fun resumeInternal(): String? = synchronized(captureLock) {
        resumeInternalLocked()
    }

    private fun resumeInternalLocked(): String? {
        // Explicit errors, never an overloaded null: callers treat null as
        // success, and a resume that lands after stop must not be able to
        // resurrect a RECORDING phase over a finished take.
        if (!recording) return "No screen recording is active"
        if (stopping) return "Recording is stopping"
        if (!paused) return null
        // Resuming writes a new segment file; into a critically full disk
        // it would only truncate. Stay paused (the take so far is safe)
        // and say why, rather than claiming a resume that produces nothing.
        if (CaptureStoragePreflight.isCriticallyLow(availableBytes(filesDir))) {
            return CaptureStoragePreflight.NO_SPACE_MESSAGE
        }
        // A rotation while paused must not change the locked encode size:
        // the new segment's samples have to fit the first segment's muxer
        // track. SurfaceFlinger letterboxes the rotated display into the
        // fixed frame and telemetry fits taps the same way, so only log it.
        runCatching { displayMetrics() }.getOrNull()?.let { current ->
            if (
                CaptureGeometry.dimensionsSwapped(
                    width, height, current.widthPixels, current.heightPixels,
                )
            ) {
                Log.i(
                    TAG,
                    "display rotated while paused; keeping locked capture " +
                        "geometry ${encodeWidth}x$encodeHeight",
                )
            }
        }
        val offset = TelemetryClient.resumeClock(this)
        val segment = startSegment(offset)
        if (segment == null) {
            // Stay paused rather than claim a resume that produces no video.
            TelemetryClient.pauseClock(context = this)
            return encoderFailureMessage("Could not restart the video encoder")
        }
        paused = false
        SileoOverlay.dispatchRecordingEvent("tapswoop-recording-resumed")
        showNotification()
        Log.i(TAG, "capture resumed (segment ${segment.index})")
        return null
    }

    // ------------------------------------------------------------------ //
    // Stop / finalize
    // ------------------------------------------------------------------ //

    private fun handleStopAction() {
        if (stopping) return
        stopping = true
        showNotification(finishing = true)
        runCatching { finalizer.execute { stopInternal() } }
            .onFailure { Log.w(TAG, "stop dropped: finalizer shut down", it) }
    }

    /**
     * Closes the encoder, joins the segments and writes the cursor sidecar.
     * Runs off the main thread; always ends by reporting to [CaptureSession].
     */
    private fun stopInternal() = synchronized(captureLock) {
        stopInternalLocked()
    }

    private fun stopInternalLocked() {
        stopping = true
        recording = false
        paused = false
        SileoOverlay.hideRecordingHud()
        val endMonoUs = System.nanoTime() / 1000L
        val tapSession = TelemetryClient.stopSession(this)
        runCatching { virtualDisplay?.surface = null }
        endCurrentSegment(endMonoUs)
        // Take ownership before dropping the projection and joining the MP4.
        // A failed provider read must not masquerade as a take with no taps.
        val taps = if (tapSession == null || tapSession.sampleCount == 0) JSONArray() else {
            val first = TelemetryClient.samples(this)
            if (first.length() == tapSession.sampleCount) first else TelemetryClient.samples(this)
        }
        teardown()

        val target = outputFile()
        val webcamTarget = webcamFileFor(target)
        val cameraSidecarTarget = cameraSidecarFor(target)
        // Snapshot both joins' inputs before either runs: joinSegments() ends by
        // clearing the segment list and deleting the scratch directory. The
        // camera parts follow exactly the segments the screen join keeps, so the
        // two tracks stay slot-for-slot; a camera part whose screen segment was
        // dropped would shift every frame after it.
        val usableSegments = usableScreenSegments()
        val cameraOffsetMs = cameraTrackOffsetMs(usableSegments)
        // Snapshot the partial-failure verdicts before either join clears
        // the segment list. The per-segment flags cover segments whose
        // handles were already consumed (pause/recovery outcomes); the
        // snapshot covers the final segment and recovered segments.
        // `hasSamples` validates the AAC file, so a microphone failure that
        // left a readable track counts as interrupted (audio may still be
        // incomplete), while a zero-sample loss keeps the existing
        // immediate "microphone unavailable" toast from endCurrentSegment.
        val segmentSnapshot = synchronized(segments) { segments.toList() }
        val anyCameraFailure = cameraFailureDuringTake ||
            segmentSnapshot.any { it.cameraTrack?.failed == true }
        val microphoneInterrupted = microphoneInterruptedDuringTake ||
            segmentSnapshot.any { segment ->
                val microphone = segment.microphone
                microphone != null && microphone.failure != null && microphone.hasSamples()
            }
        var webcamWritten = false
        var cameraJoinError: Throwable? = null
        if (cameraEnabled) {
            webcamWritten = try {
                joinCameraSegments(webcamTarget, usableSegments)
            } catch (error: Throwable) {
                Log.e(TAG, "could not join camera segments", error)
                cameraJoinError = error
                false
            }
            if (!webcamWritten) {
                // No track means no sidecar: a `-webcam.json` beside a take with
                // nothing to composite would claim a camera track that is not
                // there.
                Log.w(
                    TAG,
                    "camera enabled but no webcam track for ${target.name} " +
                        "(segments=${usableSegments.size}, " +
                        "cameraTrackFailures=$cameraTrackFailures)",
                )
                webcamTarget.delete()
                cameraSidecarTarget.delete()
            }
        }
        // Snapshot the stalled count before the join: a successful join
        // clears the segment list, and a failed one leaves the scratch for
        // cleanup below (kept only when a stalled segment may still hold
        // frames worth diagnosing, matching joinSegments).
        val stalledSegments = synchronized(segments) {
            segments.count { it.sampleCount > 0 && it.finished.count != 0L }
        }
        var joinError: Throwable? = null
        val written = try {
            joinSegments(target, usableSegments)
        } catch (error: Throwable) {
            Log.e(TAG, "could not join recording segments", error)
            joinError = error
            false
        }

        if (!written) {
            // onCaptureStopped(null) can only report the generic "produced
            // no video" failure, so a full disk gets its honest message
            // from here instead (same toast style as the saved notice).
            val storageFailed = CaptureStoragePreflight.isNoSpaceFailure(
                joinError, availableBytes(filesDir),
            ) || synchronized(segments) {
                segments.any { CaptureStoragePreflight.isNoSpaceError(it.failureError) }
            }
            if (storageFailed) toastNotice(CaptureStoragePreflight.NO_SPACE_MESSAGE)
            target.delete()
            webcamTarget.delete()
            cameraSidecarTarget.delete()
            // The join failed, so the scratch segments are unrecoverable in
            // this process: delete them instead of orphaning capture-* dirs
            // until the age-gated sweep (a stalled segment's files stay for
            // diagnosis, under the same rule a successful join uses).
            cleanupSegments(keepFiles = stalledSegments > 0)
            CameraBubble.stop()
            CaptureSession.onCaptureStopped(null)
            stopSelf()
            return
        }

        val savedTaps = writeSidecar(target, taps)
        val tapNotice = when {
            !savedTaps || (tapSession != null && tapSession.sampleCount != taps.length()) ->
                "Couldn't save all taps. You can add zooms in the editor."
            tapSession?.connected != true || !tapFocusStarted ||
                tapSession.disconnects != tapFocusDisconnectsAtStart ->
                "Tap focus was disconnected. Some taps may be missing."
            taps.length() == 0 -> "No taps detected. You can add zooms in the editor."
            else -> null
        }
        if (webcamWritten) writeCameraSidecar(target, webcamTarget, cameraOffsetMs)
        CameraBubble.stop()
        Log.i(TAG, "recording written: ${target.path} (${target.length()} bytes)")
        CaptureSession.onCaptureStopped(target)
        // One saved-recording notice: tap loss, a storage failure on the
        // camera join, an interrupted microphone, and a lost/partial
        // camera track all ride the same toast + notification instead of
        // failing (or silently shrinking) an otherwise valid screen take.
        val finalNotice = CaptureFailureNotice.savedNotice(
            tapNotice = tapNotice,
            microphoneInterrupted = microphoneInterrupted,
            cameraEnabled = cameraEnabled,
            webcamWritten = webcamWritten,
            cameraFailure = anyCameraFailure,
            storageFailed = CaptureStoragePreflight.isNoSpaceError(cameraJoinError),
        )
        notifySaved(target, finalNotice)
        stopSelf()
    }

    /** Releases the projection and display; safe to call twice. */
    private fun teardown() = synchronized(captureLock) {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        projection?.let { active ->
            runCatching { active.unregisterCallback(projectionCallback) }
            runCatching { active.stop() }
        }
        projection = null
    }

    private fun endCurrentSegment(endedMonoUs: Long = System.nanoTime() / 1000L) {
        val segment = synchronized(segments) { segments.lastOrNull() } ?: return
        if (segment.endedMonoUs <= 0L) segment.endedMonoUs = endedMonoUs
        segment.endRequested = true
        // The drain thread signals EOS and flushes the muxer. Ten seconds is
        // several frame times past generous; a slow device should still finish,
        // and a wedged segment is handled below without throwing.
        //
        // Keep the microphone running until the video has flushed: it used to
        // stop at the same instant as the EOS request, while the encoder still
        // emitted queued frames, leaving the video 100-300 ms longer than the
        // audio. The join drops audio past the final frame.
        if (!segment.finished.await(SEGMENT_DRAIN_TIMEOUT_S, TimeUnit.SECONDS)) {
            Log.w(TAG, "segment ${segment.index} did not drain in time")
        }
        segment.microphone?.let { microphone ->
            microphone.requestStop()
            if (!microphone.finished.await(SEGMENT_DRAIN_TIMEOUT_S, TimeUnit.SECONDS)) {
                Log.w(TAG, "microphone segment ${segment.index} did not drain in time")
            }
            if (microphone.failure != null) {
                // A cleanup/EOS failure does not invalidate the AAC samples that
                // were already muxed; validate the file instead of disabling
                // the microphone for the rest of the take.
                Log.w(TAG, "microphone segment ${segment.index} did not finish cleanly", microphone.failure)
                // Samples were muxed but the segment did not finish cleanly
                // (read error / dead object / unexpected stop mid-take):
                // the audio that remains may end early. Record it for the
                // saved-recording notice — the video is kept either way.
                // A zero-sample loss keeps the immediate toast below and
                // stays out of the final notice, so it is told only once.
                if (microphone.hasSamples()) microphoneInterruptedDuringTake = true
            }
            if (!microphone.hasSamples()) notifyMicrophoneUnavailable()
        }
        segment.cameraTrack?.let { handle ->
            CameraBubble.stopTrackSegment(handle)
            val stopped = handle.stopped.await(SEGMENT_DRAIN_TIMEOUT_S, TimeUnit.SECONDS)
            recordCameraTrackOutcome(segment.index, handle, stopped)
        }
    }

    /**
     * Counts one segment's camera track as usable or not, and says why in the
     * log. A take that ended without a `-webcam.mp4` used to leave no trace
     * beyond the missing file.
     *
     * A clean result resets [cameraTrackFailures] so a transient failure early
     * in a take cannot accumulate into the limit.
     */
    private fun recordCameraTrackOutcome(
        index: Int,
        handle: CameraBubble.TrackHandle,
        stopped: Boolean,
    ) {
        val reason = when {
            !stopped -> "recorder did not stop within ${SEGMENT_DRAIN_TIMEOUT_S}s"
            handle.failed -> handle.failureReason ?: "camera recorder reported a failure"
            handle.startedMonoUs < 0L -> "camera recorder never started"
            !handle.file.isFile -> "camera segment file is missing"
            handle.file.length() <= 0L -> "camera segment file is empty"
            else -> null
        }
        if (reason == null) {
            cameraTrackFailures = 0
            return
        }
        // Preserved for the take-level verdict: a single-segment take whose
        // only track died, and a multi-segment take where every retry
        // failed, both surface as "camera unavailable" at save time, while
        // a later usable part downgrades the same signal to "interrupted".
        cameraFailureDuringTake = true
        cameraTrackFailures += 1
        Log.w(
            TAG,
            "camera segment $index unusable: $reason " +
                "(consecutive failures: $cameraTrackFailures); screen capture continues",
        )
    }

    private fun outputFile(): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val dir = AppHost.recordingsDir(this)
        var candidate = File(dir, "$RECORDING_PREFIX$stamp.mp4")
        var index = 2
        while (candidate.exists()) {
            candidate = File(dir, "$RECORDING_PREFIX$stamp-$index.mp4")
            index++
        }
        return candidate
    }

    /**
     * Copies encoded video and audio into one MP4 without re-encoding. Always
     * rebases the first screen frame to zero, including a take with one segment.
     *
     * [usable] is the snapshot the camera join also used, so both tracks are
     * built from the same segments even if a stalled drain finishes late.
     */
    private fun joinSegments(target: File, usable: List<Segment>): Boolean {
        val stalled = synchronized(segments) {
            segments.count { it.sampleCount > 0 && it.finished.count != 0L }
        }
        if (usable.isEmpty()) {
            Log.w(TAG, "no encoded samples; nothing to write")
            return false
        }
        target.parentFile?.mkdirs()

        val muxer = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val buffer = java.nio.ByteBuffer.allocateDirect(MAX_SAMPLE_BYTES)
        val info = MediaCodec.BufferInfo()
        var muxerStarted = false
        var writtenSamples = 0
        try {
            val videoTrack = muxer.addTrack(trackFormat(usable.first().file, "video/"))
            val audioSource = usable.firstNotNullOfOrNull { segment ->
                segment.microphone?.takeIf { it.hasSamples() }
            }
            val audioTrack = audioSource?.let { muxer.addTrack(trackFormat(it.file, "audio/")) }
            muxer.start()
            muxerStarted = true
            val lastOutUs = LongArray(if (audioTrack == null) 1 else 2) { -1L }
            // MediaMuxer has no per-sample duration for the final video sample:
            // it repeats the previous sample interval. After a long static
            // stretch that made the container ~0.8 s longer than the audio and
            // the real content. Keeping the last encoded sample here lets us
            // append one short duplicate at a normal frame interval, bounding
            // the final duration without re-encoding.
            var lastVideoSample: ByteArray? = null
            var lastVideoPtsUs = -1L
            var lastVideoFlags = 0
            if (usable.first().firstVideoMonoUs < 0L) return false
            timelineBasePtsUs = usable.first().firstVideoMonoUs - usable.first().pauseOffsetMs * 1000L
            val firstVideoSize = segmentVideoSize(usable.first().file)
            for ((segmentIndex, segment) in usable.withIndex()) {
                // Belt and braces on top of usableScreenSegments: never feed
                // samples encoded at a different size into a track declared
                // at the first segment's size — that corrupts the MP4. All
                // segments encode at the locked size, so this only fires if
                // an encoder ever reported something else.
                val size = segmentVideoSize(segment.file)
                if (
                    size != null && firstVideoSize != null &&
                    !SegmentCompatibility.dimensionsMatch(
                        size.first, size.second, firstVideoSize.first, firstVideoSize.second,
                    )
                ) {
                    Log.w(
                        TAG,
                        "segment $segmentIndex is ${size.first}x${size.second}, first " +
                            "segment is ${firstVideoSize.first}x${firstVideoSize.second}; " +
                            "skipping its samples",
                    )
                    continue
                }
                val readers = ArrayList<EncodedTrack>()
                try {
                    readers.add(EncodedTrack(
                        segment.file, "video/", videoTrack, segment.firstVideoMonoUs, segment.pauseOffsetMs,
                    ))
                    if (audioTrack != null) {
                        segment.microphone?.takeIf { it.hasSamples() }?.let { microphone ->
                            readers.add(EncodedTrack(
                                microphone.file, "audio/", audioTrack,
                                microphone.firstSamplePtsUs, segment.pauseOffsetMs,
                            ))
                        }
                    }
                    // Interleave the tracks by their shared presentation clock.
                    // selectTrack already selects the first sample; never advance
                    // before writing it (short segments can contain one frame).
                    val videoReader = readers.firstOrNull { it.outputTrack == videoTrack }
                    val nextSegmentStartUs = usable.getOrNull(segmentIndex + 1)?.let { next ->
                        next.firstVideoMonoUs - timelineBasePtsUs - next.pauseOffsetMs * 1000L
                    } ?: Long.MAX_VALUE
                    val segmentActiveEndUs = if (segment.endedMonoUs > 0L) {
                        segment.endedMonoUs - timelineBasePtsUs - segment.pauseOffsetMs * 1000L
                    } else {
                        -1L
                    }
                    var segmentLastVideoOutUs = -1L
                    while (true) {
                        val reader = readers.filter { it.extractor.sampleTime >= 0L }
                            .minByOrNull { it.joinedTimeUs() } ?: break
                        val ptsUs = reader.joinedTimeUs()
                        if (ptsUs < 0L) {
                            // Microphone startup may precede the first screen
                            // frame. Drop its preroll instead of shifting video.
                            reader.extractor.advance()
                            continue
                        }
                        buffer.clear()
                        val size = reader.extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val track = reader.outputTrack
                        val joinedUs = max(ptsUs, lastOutUs[track] + 1L)
                        // Preserve all audio inside this segment's true active
                        // wall-clock span (e.g. a static screen at the end of a
                        // take) while still capping past the segment end or the
                        // start of the next resumed segment.
                        val videoExhausted =
                            videoReader == null || videoReader.extractor.sampleTime < 0L
                        if (track == audioTrack && videoExhausted) {
                            val maxTailUs = maxOf(segmentLastVideoOutUs, segmentActiveEndUs) + AUDIO_TAIL_TOLERANCE_US
                            val audioCapUs = minOf(maxTailUs, nextSegmentStartUs)
                            if (segmentLastVideoOutUs >= 0L && joinedUs > audioCapUs) {
                                reader.extractor.advance()
                                continue
                            }
                        }
                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = joinedUs
                        info.flags = reader.extractor.sampleFlags
                        muxer.writeSampleData(track, buffer, info)
                        if (track == videoTrack) {
                            writtenSamples++
                            val duplicate = buffer.duplicate()
                            duplicate.position(info.offset)
                            duplicate.limit(info.offset + size)
                            lastVideoSample = ByteArray(size).also(duplicate::get)
                            lastVideoPtsUs = joinedUs
                            segmentLastVideoOutUs = joinedUs
                            lastVideoFlags = info.flags
                        }
                        lastOutUs[track] = joinedUs
                        reader.extractor.advance()
                    }
                } finally {
                    readers.forEach { runCatching { it.extractor.release() } }
                }
            }
            // Bound the final frame's duration cleanly; if static audio ran
            // longer and the final sample is a keyframe, extend the static hold
            // to match audio safely without P-frame smear.
            val tail = lastVideoSample
            if (tail != null && lastVideoPtsUs >= 0L) {
                val intervalUs = 1_000_000L / TARGET_FRAME_RATE
                val audioTailUs = if (audioTrack != null) lastOutUs[audioTrack] else -1L
                val targetEndUs = if (
                    audioTailUs > lastVideoPtsUs + intervalUs &&
                    (lastVideoFlags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                ) {
                    audioTailUs
                } else {
                    lastVideoPtsUs + intervalUs
                }
                val tailBuffer = java.nio.ByteBuffer.wrap(tail)
                info.offset = 0
                info.size = tail.size
                info.presentationTimeUs = targetEndUs
                info.flags = lastVideoFlags
                muxer.writeSampleData(videoTrack, tailBuffer, info)
                writtenSamples++
            }
            // A failed stop can leave an MP4 without its index. Propagate that
            // failure so it cannot be reported as a saved recording.
            muxer.stop()
            muxerStarted = false
        } finally {
            runCatching { if (muxerStarted) muxer.stop() }
            runCatching { muxer.release() }
        }
        if (writtenSamples == 0) return false
        if (stalled > 0) {
            // Do not delete the only copy of the frames that missed the deadline.
            // The scratch directory is process-local and the next take clears
            // it, but it survives long enough to be pulled for diagnosis.
            Log.w(
                TAG,
                "$stalled segment(s) missed the drain deadline; keeping scratch at ${segmentDir.path}",
            )
        }
        cleanupSegments(keepFiles = stalled > 0)
        return target.length() > 0L
    }

    private fun MicrophoneCapture.hasSamples(): Boolean {
        if (sampleCount <= 0 || !file.isFile || file.length() <= 0L) return false
        // A cleanup or EOS failure can leave a valid AAC track behind. Check the
        // file instead of trusting `failure`, which also records muxer.release
        // problems that do not affect the samples.
        return runCatching { trackFormat(file, "audio/") }.isSuccess
    }

    private fun trackFormat(file: File, mimePrefix: String): MediaFormat {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            return (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
                .first { it.getString(MediaFormat.KEY_MIME)?.startsWith(mimePrefix) == true }
        } finally {
            extractor.release()
        }
    }

    private inner class EncodedTrack(
        file: File,
        mimePrefix: String,
        val outputTrack: Int,
        private val captureFirstPtsUs: Long,
        private val pauseOffsetMs: Long,
    ) {
        val extractor = MediaExtractor()
        private val fileFirstPtsUs: Long

        init {
            try {
                extractor.setDataSource(file.path)
                val track = (0 until extractor.trackCount).first { index ->
                    extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                        ?.startsWith(mimePrefix) == true
                }
                extractor.selectTrack(track)
                fileFirstPtsUs = extractor.sampleTime
            } catch (error: Throwable) {
                extractor.release()
                throw error
            }
        }

        fun joinedTimeUs(): Long = extractor.sampleTime - fileFirstPtsUs +
            captureFirstPtsUs - timelineBasePtsUs - pauseOffsetMs * 1000L
    }

    private fun cleanupSegments(keepFiles: Boolean = false) {
        synchronized(segments) { segments.clear() }
        if (!keepFiles) runCatching { segmentDir.deleteRecursively() }
    }

    /**
     * The cursor sidecar, beside the video at `<video>.cursor.json`.
     *
     * This is the same shape the bridge writes (`{version, samples}`) and the
     * same place `getCursorTelemetry` looks. It is written here rather than by
     * the renderer because the samples only exist natively, and because the
     * editor asks for them before anything else has had a chance to save.
     */
    private fun writeSidecar(video: File, samples: JSONArray): Boolean {
        val body = JSONObject().apply {
            put("version", 1)
            put("samples", samples)
        }
        try {
            File(video.path + ".cursor.json").writeText(body.toString())
            Log.i(TAG, "cursor sidecar: ${samples.length()} samples")
            return true
        } catch (error: Throwable) {
            Log.w(TAG, "could not write cursor sidecar", error)
            return false
        }
    }

    private fun webcamFileFor(video: File): File =
        File(video.parentFile, video.nameWithoutExtension + "-webcam.mp4")

    /** Placement hints for the camera track; the same stem as [webcamFileFor]. */
    private fun cameraSidecarFor(video: File): File =
        File(video.parentFile, video.nameWithoutExtension + "-webcam.json")

    /**
     * The screen segments that can contribute samples to the joined take.
     *
     * Also the camera join's input: limiting the camera parts to these segments
     * keeps the webcam file slot-for-slot with the screen file, and a camera
     * part from a segment the screen join drops would shift every following
     * frame of the overlay.
     */
    private fun usableScreenSegments(): List<Segment> = synchronized(segments) {
        segments.filter { segment ->
            if (
                segment.finished.count != 0L || segment.sampleCount <= 0 ||
                segment.firstVideoMonoUs < 0L
            ) {
                return@filter false
            }
            // A segment whose track is not the locked encode size cannot
            // contribute to the joined file (see SegmentCompatibility) and
            // must not shift the camera join's slot alignment either, so it
            // is excluded here, where both joins share the snapshot.
            val size = segmentVideoSize(segment.file)
            if (size == null) {
                Log.w(TAG, "segment ${segment.index} has no readable video track; excluding from join")
                false
            } else if (
                !SegmentCompatibility.dimensionsMatch(size.first, size.second, encodeWidth, encodeHeight)
            ) {
                Log.w(
                    TAG,
                    "segment ${segment.index} is ${size.first}x${size.second}, not locked " +
                        "${encodeWidth}x$encodeHeight; excluding from join",
                )
                false
            } else {
                true
            }
        }
    }

    /** Encoded video size of [file]'s first video track, or null if unreadable. */
    private fun segmentVideoSize(file: File): Pair<Int, Int>? = runCatching {
        val format = trackFormat(file, "video/")
        format.getInteger(MediaFormat.KEY_WIDTH) to format.getInteger(MediaFormat.KEY_HEIGHT)
    }.getOrNull()

    /**
     * When the webcam track starts on the joined screen timeline, in ms, or `0`
     * with no usable camera part.
     *
     * Read from the first segment that actually has a usable camera part, not
     * from segment 0: when the first track failed, the old segment-0 read
     * reported a silent `0` even though the webcam file began one or more
     * segments later. The screen base keeps the segment's pause offset so the
     * value matches the instant joinSegments() rebases the screen track to.
     */
    private fun cameraTrackOffsetMs(usable: List<Segment>): Long {
        val base = usable.firstOrNull() ?: return 0L
        val cameraStartUs = usable.asSequence()
            .mapNotNull { it.cameraTrack }
            .firstOrNull { !it.failed && it.startedMonoUs >= 0L }
            ?.startedMonoUs ?: return 0L
        val screenBaseUs = if (base.firstVideoMonoUs >= 0L) base.firstVideoMonoUs else base.startedMonoUs
        val timelineBaseUs = screenBaseUs - base.pauseOffsetMs * 1000L
        return (cameraStartUs - timelineBaseUs) / 1000L
    }

    /**
     * Joins the per-segment camera MP4s into `<take>-webcam.mp4` by copying
     * samples (no re-encode), rebasing each segment after the previous one.
     * Pause gaps are removed the same way the screen join removes them, so
     * the two tracks stay aligned segment-for-segment.
     *
     * A segment without a usable camera part is skipped and the next part is
     * appended directly; the sidecar offset can only place the track's start,
     * so a camera gap in the middle of a take would compress what follows. That
     * is a limit of the one-offset contract, not of this join.
     *
     * [usableScreen] is the segment snapshot [usableScreenSegments] returned
     * before the screen join ran (that join clears and deletes the segments).
     */
    private fun joinCameraSegments(target: File, usableScreen: List<Segment>): Boolean {
        val parts = usableScreen.mapNotNull { it.cameraTrack }
        val usableHandles = parts.mapNotNull { handle ->
            if (handle.failed || handle.startedMonoUs < 0L) return@mapNotNull null
            val file = handle.file
            if (!file.isFile || file.length() <= 0L) return@mapNotNull null
            // MediaRecorder.stop() can report done just before its writer
            // appends the MP4 `moov` atom; copying at that instant produced a
            // 720p camera file ffprobe rejected with "moov atom not found"
            // (seen on the API 37 emulator). Wait for a readable container.
            if (!awaitFinalizedCameraFile(file)) {
                Log.w(TAG, "camera segment ${file.name} never finalized; skipping it")
                return@mapNotNull null
            }
            handle
        }
        // One joined file has one track size and one orientation hint. A
        // part recorded after a mid-pause rotation carries a different hint
        // (its raw frames turned with the device); muxing it under the first
        // part's hint would play it sideways, so only parts matching the
        // first usable part's size + hint are joined and the rest are
        // dropped (logged). The extractor size is authoritative; the handle
        // fields are the fallback. Dropping compresses the camera timeline
        // exactly like the existing missing-part case above.
        val reference = usableHandles.firstOrNull()
        val compatibleHandles = if (reference == null) {
            emptyList()
        } else {
            val referenceSize = segmentVideoSize(reference.file)
            val referenceWidth = referenceSize?.first ?: reference.videoWidth
            val referenceHeight = referenceSize?.second ?: reference.videoHeight
            usableHandles.filter { handle ->
                val size = segmentVideoSize(handle.file)
                    ?: (handle.videoWidth to handle.videoHeight)
                val compatible = CameraOrientation.compatibleForJoin(
                    referenceHint = reference.orientationHint,
                    referenceWidth = referenceWidth,
                    referenceHeight = referenceHeight,
                    otherHint = handle.orientationHint,
                    otherWidth = size.first,
                    otherHeight = size.second,
                )
                if (!compatible) {
                    Log.w(
                        TAG,
                        "camera segment ${handle.file.name} is ${size.first}x${size.second} " +
                            "hint=${handle.orientationHint}; first usable part is " +
                            "${referenceWidth}x$referenceHeight hint=${reference.orientationHint}; " +
                            "dropping it from the join",
                    )
                }
                compatible
            }
        }
        val usable = compatibleHandles.map { it.file }
        if (usable.isEmpty()) {
            Log.w(
                TAG,
                if (parts.isEmpty()) {
                    "camera enabled but no segment started a camera track"
                } else {
                    "camera enabled: ${parts.size} camera part(s), none usable"
                },
            )
            return false
        }
        target.parentFile?.mkdirs()
        if (usable.size == 1) {
            usable.first().copyTo(target, overwrite = true)
            return target.length() > 0L
        }
        val muxer = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val buffer = java.nio.ByteBuffer.allocateDirect(MAX_SAMPLE_BYTES)
        val info = MediaCodec.BufferInfo()
        var muxerStarted = false
        var written = 0
        try {
            val track = muxer.addTrack(trackFormat(usable.first(), "video/"))
            // MediaMuxer does not carry the input file's rotation metadata
            // through a re-mux; without this a pause/resume take played the
            // camera sideways even though each segment was written with 90.
            muxer.setOrientationHint(compatibleHandles.first().orientationHint)
            muxer.start()
            muxerStarted = true
            var offsetUs = 0L
            var lastOutUs = -1L
            for (file in usable) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(file.path)
                    val sourceTrack = (0 until extractor.trackCount).first { index ->
                        extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                            ?.startsWith("video/") == true
                    }
                    extractor.selectTrack(sourceTrack)
                    var segmentFirstUs = -1L
                    var segmentLastUs = -1L
                    while (true) {
                        val sampleTime = extractor.sampleTime
                        if (sampleTime < 0L) break
                        if (segmentFirstUs < 0L) segmentFirstUs = sampleTime
                        segmentLastUs = sampleTime
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val ptsUs = maxOf(offsetUs + (sampleTime - segmentFirstUs), lastOutUs + 1L)
                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = ptsUs
                        info.flags = extractor.sampleFlags
                        muxer.writeSampleData(track, buffer, info)
                        lastOutUs = ptsUs
                        written++
                        extractor.advance()
                    }
                    if (segmentLastUs >= segmentFirstUs && segmentFirstUs >= 0L) {
                        offsetUs += (segmentLastUs - segmentFirstUs) + 33_333L
                    }
                } finally {
                    extractor.release()
                }
            }
            muxer.stop()
            muxerStarted = false
        } finally {
            runCatching { if (muxerStarted) muxer.stop() }
            runCatching { muxer.release() }
        }
        return written > 0 && target.length() > 0L
    }

    /**
     * True once [file] is a readable MP4 with at least one track.
     *
     * The camera recorder's Java `stop()` and the MPEG4Writer's final `moov`
     * append are not ordered strongly enough for a join that starts right
     * after the segment latch releases: the mdat was complete but the file
     * was still 3 KB short and ffprobe could not open it. This polls briefly
     * instead of trusting the file length alone.
     */
    private fun awaitFinalizedCameraFile(file: File, timeoutMs: Long = 3_000L): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (file.isFile && file.length() > 0L) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(file.path)
                    if (extractor.trackCount > 0) return true
                } catch (error: Throwable) {
                    // The writer is still appending the moov atom.
                } finally {
                    extractor.release()
                }
            }
            Thread.sleep(20L)
        }
        return false
    }

    /**
     * Placement/sync hints for the editor, beside the take at
     * `<stem>-webcam.json`. The bridge copies these into the recording
     * session; the editor seeds its overlay defaults from them. Position and
     * size are approximations of the setup bubble — the editor owns the
     * final placement and can move everything afterwards.
     */
    private fun writeCameraSidecar(video: File, webcam: File, offsetMs: Long) {
        try {
            val store = SettingsStore(this)
            val shape = CameraBubble.Shape.fromName(store.preferredCameraShape())
            val density = resources.displayMetrics.density
            val bubbleW = shape.widthDp * density
            val bubbleH = shape.heightDp * density
            val center = store.cameraCenter()
            val displayW = width.coerceAtLeast(1)
            val displayH = height.coerceAtLeast(1)
            val marginPx = 12f * density
            fun axis(centerPx: Float, displaySize: Int, bubbleSize: Float): Double {
                val available = (displaySize - bubbleSize - 2f * marginPx).coerceAtLeast(1f)
                return ((centerPx - bubbleSize / 2f - marginPx) / available)
                    .toDouble().coerceIn(0.0, 1.0)
            }
            val centerX = (center?.first ?: 0.83f) * displayW
            val centerY = (center?.second ?: 0.80f) * displayH
            val minDim = minOf(displayW, displayH).coerceAtLeast(1)
            val sizePercent = (bubbleW / minDim * 100f).coerceIn(10f, 100f)
            val editorShape = when (shape) {
                CameraBubble.Shape.CIRCLE -> "circle"
                CameraBubble.Shape.SQUARE -> "squircle"
                CameraBubble.Shape.RECTANGLE -> "rectangle"
                CameraBubble.Shape.TRIANGLE -> "triangle"
            }
            val body = JSONObject().apply {
                put("timeOffsetMs", offsetMs)
                put("webcamShape", editorShape)
                put("webcamPositionX", axis(centerX, displayW, bubbleW))
                put("webcamPositionY", axis(centerY, displayH, bubbleH))
                put("webcamSize", sizePercent.toDouble())
            }
            cameraSidecarFor(video).writeText(body.toString())
            Log.i(
                TAG,
                "camera sidecar: offset=${offsetMs}ms shape=$editorShape webcam=${webcam.name}",
            )
        } catch (error: Throwable) {
            Log.w(TAG, "could not write camera sidecar", error)
        }
    }

    // ------------------------------------------------------------------ //
    // Encoding
    // ------------------------------------------------------------------ //

    private inner class Segment(val index: Int, val pauseOffsetMs: Long) {
        val file = File(segmentDir, "segment-$index.mp4")

        lateinit var codec: MediaCodec
        lateinit var surface: Surface
        lateinit var muxer: MediaMuxer

        var trackIndex = -1
        var muxerStarted = false
        var startedMonoUs = 0L

        @Volatile
        var endedMonoUs = 0L

        @Volatile
        var sampleCount = 0

        @Volatile
        var firstVideoPtsUs = -1L

        @Volatile
        var firstVideoMonoUs = -1L

        @Volatile
        var videoPtsToMonoOffsetUs = 0L

        @Volatile
        var failedUnexpectedly = false

        /**
         * First encoder/muxer failure for this segment (drain exception or a
         * muxer stop that would not finalize). Classified at recovery/finalize
         * time so a full disk reads as a storage error, not a generic
         * encoder stop.
         */
        @Volatile
        var failureError: Throwable? = null

        var microphone: MicrophoneCapture? = null

        var cameraTrack: CameraBubble.TrackHandle? = null

        @Volatile
        var endRequested = false

        val finished = CountDownLatch(1)
    }

    private fun resolveSupportedEncodeSize(rawW: Int, rawH: Int): Pair<Int, Int> {
        val caps = findAvcVideoCapabilities()
        val wAlign = (caps?.widthAlignment ?: 2).coerceAtLeast(2)
        val hAlign = (caps?.heightAlignment ?: 2).coerceAtLeast(2)
        val longEdge = max(rawW, rawH)
        // Cap capture longest edge to FHD (1920 px), matching phone export
        // output so 1.5K+ displays do not encode >2x redundant pixels/frame.
        val (targetW, targetH) = if (longEdge > MAX_CAPTURE_LONG_EDGE) {
            val scale = MAX_CAPTURE_LONG_EDGE.toDouble() / longEdge.toDouble()
            val w = ((rawW * scale).roundToInt() / wAlign * wAlign).coerceAtLeast(wAlign)
            val h = ((rawH * scale).roundToInt() / hAlign * hAlign).coerceAtLeast(hAlign)
            w to h
        } else {
            (rawW / wAlign * wAlign).coerceAtLeast(wAlign) to
                (rawH / hAlign * hAlign).coerceAtLeast(hAlign)
        }
        if (caps == null) return targetW to targetH
        if (caps.isSizeSupported(targetW, targetH)) return targetW to targetH
        for (pct in intArrayOf(90, 80, 75, 67, 50)) {
            val w = ((targetW * pct / 100) / wAlign * wAlign).coerceAtLeast(wAlign)
            val h = ((targetH * pct / 100) / hAlign * hAlign).coerceAtLeast(hAlign)
            if (caps.isSizeSupported(w, h)) return w to h
        }
        val maxW = (caps.supportedWidths.upper / wAlign * wAlign).coerceAtLeast(wAlign)
        val maxH = (caps.supportedHeights.upper / hAlign * hAlign).coerceAtLeast(hAlign)
        return minOf(targetW, maxW) to minOf(targetH, maxH)
    }

    private fun findAvcVideoCapabilities(): MediaCodecInfo.VideoCapabilities? = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .firstOrNull { info ->
                info.isEncoder && info.supportedTypes.any {
                    it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                }
            }
            ?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            ?.videoCapabilities
    }.getOrNull()

    private fun encoderFormat(
        capabilities: MediaCodecInfo.VideoCapabilities?,
        includeRepeatAfter: Boolean,
    ): MediaFormat = MediaFormat.createVideoFormat(
        MediaFormat.MIMETYPE_VIDEO_AVC,
        encodeWidth,
        encodeHeight,
    ).apply {
        setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
        )
        val rawBitrate = bitrate(encodeWidth, encodeHeight)
        val clampedBitrate = capabilities?.bitrateRange?.let { range ->
            rawBitrate.coerceIn(range.lower, range.upper)
        } ?: rawBitrate
        val maxFps = capabilities?.let { caps ->
            runCatching { caps.getSupportedFrameRatesFor(encodeWidth, encodeHeight).upper.toInt() }.getOrNull()
        } ?: TARGET_FRAME_RATE
        val configuredFps = maxFps.coerceIn(24, TARGET_FRAME_RATE)
        setInteger(MediaFormat.KEY_BIT_RATE, clampedBitrate)
        setInteger(MediaFormat.KEY_FRAME_RATE, configuredFps)
        // A second between keyframes: the editor seeks while trimming, and each
        // pause boundary starts a new file so it starts on one anyway.
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        if (includeRepeatAfter) {
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, STATIC_FRAME_REPEAT_US)
        }
    }

    /**
     * Scaled from upstream's desktop figure by pixel count.
     *
     * `BITRATE_BASE` is 18 Mbps for a desktop 1920×1080 at 60 fps
     * (`recorderCaptureOptions.ts`). This keeps the same bits-per-pixel, clamps
     * to what a phone encoder will accept, and never goes below the quality
     * floor that makes text legible after the editor re-encodes on export.
     */
    private fun bitrate(w: Int = encodeWidth, h: Int = encodeHeight): Int {
        val pixels = w.toLong() * h.toLong()
        val scaled = (18_000_000L * pixels / (1920L * 1080L)).coerceIn(8_000_000L, 24_000_000L)
        return scaled.toInt()
    }

    private fun configureVideoEncoder(codec: MediaCodec) {
        val capabilities = runCatching {
            codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
        }.getOrNull() ?: findAvcVideoCapabilities()
        try {
            codec.configure(
                encoderFormat(capabilities, includeRepeatAfter = true),
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
        } catch (error: Throwable) {
            Log.w(TAG, "retrying encoder configure without KEY_REPEAT_PREVIOUS_FRAME_AFTER", error)
            codec.configure(
                encoderFormat(capabilities, includeRepeatAfter = false),
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
        }
    }

    private fun startSegment(pauseOffsetMs: Long): Segment? {
        // A stale error from an earlier segment must not classify this one.
        segmentStartError = null
        val index = synchronized(segments) { segments.size }
        val segment = Segment(index, pauseOffsetMs)
        segment.file.delete()
        segment.file.parentFile?.mkdirs()

        return try {
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            configureVideoEncoder(codec)
            val surface = codec.createInputSurface()
            val muxer = MediaMuxer(segment.file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            segment.codec = codec
            segment.surface = surface
            segment.muxer = muxer
            codec.start()

            val display = virtualDisplay ?: throw IllegalStateException("VirtualDisplay is gone")
            display.surface = surface
            segment.startedMonoUs = System.nanoTime() / 1000L

            if (microphoneEnabled) {
                segment.microphone = try {
                    MicrophoneCapture.start(File(segmentDir, "microphone-$index.m4a"))
                } catch (error: Throwable) {
                    Log.w(TAG, "could not start the microphone", error)
                    microphoneEnabled = false
                    notifyMicrophoneUnavailable()
                    null
                }
            }
            if (cameraEnabled) {
                if (cameraTrackFailures < MAX_CAMERA_TRACK_FAILURES) {
                    val handle = CameraBubble.beginTrackSegment(
                        this,
                        File(segmentDir, "webcam-$index.mp4"),
                    )
                    // Stored even when the recorder failed: endCurrentSegment
                    // logs why and the camera join skips failed handles. Keeping
                    // the handle is also what lets a later segment (pause or
                    // resume, a recovered encoder) try the camera again instead
                    // of a single missed start silencing it for the take.
                    segment.cameraTrack = handle
                    if (handle.failed) {
                        Log.w(
                            TAG,
                            "camera track segment $index failed to start; " +
                                "screen capture continues without it",
                        )
                    }
                } else {
                    Log.w(
                        TAG,
                        "camera track skipped for segment $index after " +
                            "$cameraTrackFailures consecutive failures",
                    )
                }
            }
            synchronized(segments) { segments.add(segment) }

            Thread({ drain(segment) }, "recordly-encoder-$index").apply {
                isDaemon = true
            }.start()
            segment
        } catch (error: Throwable) {
            Log.e(TAG, "cannot start encoder segment $index", error)
            segmentStartError = error
            runCatching { virtualDisplay?.surface = null }
            segment.cameraTrack?.let { CameraBubble.stopTrackSegment(it) }
            segment.microphone?.requestStop()
            runCatching { segment.codec.stop() }
            runCatching { segment.codec.release() }
            runCatching { segment.surface.release() }
            runCatching { segment.muxer.release() }
            null
        }
    }

    /**
     * Drains one encoder until EOS, writing samples straight into its muxer.
     *
     * Runs on its own thread so a pause can wait for a clean finish: the caller
     * sets [Segment.endRequested] and joins, which guarantees the file is
     * complete (moov written) before anything reads it.
     */
    private fun drain(segment: Segment) {
        val info = MediaCodec.BufferInfo()
        var eosSignalled = false
        var eosDeadline = 0L
        var lastKeyFrameMonoUs = 0L
        var lastSyncRequestMonoUs = 0L
        var unexpectedFailure = false
        try {
            while (true) {
                if (!eosSignalled && segment.endRequested) {
                    // Required for surface input: queuing an empty buffer into
                    // an input surface is not possible.
                    runCatching { segment.codec.signalEndOfInputStream() }
                    eosSignalled = true
                    eosDeadline = SystemClock.uptimeMillis() + SEGMENT_DRAIN_TIMEOUT_MS
                }
                if (eosSignalled && SystemClock.uptimeMillis() > eosDeadline) {
                    Log.w(TAG, "segment ${segment.index}: no EOS from the encoder")
                    break
                }
                when (val status = segment.codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        segment.trackIndex = segment.muxer.addTrack(segment.codec.outputFormat)
                        segment.muxer.start()
                        segment.muxerStarted = true
                    }

                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit

                    else -> if (status >= 0) {
                        val buffer = segment.codec.getOutputBuffer(status)
                        if (info.size > 0 && buffer != null && segment.muxerStarted &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            val monoUs = recordVideoTimestamp(segment, info.presentationTimeUs)
                            if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) {
                                lastKeyFrameMonoUs = monoUs
                            } else if (
                                lastKeyFrameMonoUs > 0L &&
                                monoUs - lastKeyFrameMonoUs >= KEYFRAME_REQUEST_INTERVAL_US &&
                                monoUs - lastSyncRequestMonoUs >= 1_000_000L
                            ) {
                                runCatching {
                                    segment.codec.setParameters(
                                        Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) },
                                    )
                                }
                                lastSyncRequestMonoUs = monoUs
                            }
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            segment.muxer.writeSampleData(segment.trackIndex, buffer, info)
                            segment.sampleCount += 1
                            if (segment.sampleCount >= 5) recoveryAttempts = 0
                        }
                        segment.codec.releaseOutputBuffer(status, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            if (!segment.endRequested) unexpectedFailure = true
                            break
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            Log.e(TAG, "encoder segment ${segment.index} failed", error)
            if (segment.failureError == null) segment.failureError = error
            if (!segment.endRequested) unexpectedFailure = true
        } finally {
            if (unexpectedFailure) {
                if (segment.endedMonoUs <= 0L) segment.endedMonoUs = System.nanoTime() / 1000L
                segment.failedUnexpectedly = true
                segment.microphone?.requestStop()
            }
            runCatching { segment.codec.stop() }
            runCatching { segment.codec.release() }
            runCatching { segment.surface.release() }
            // A muxer that cannot finalize (full disk writing the moov atom)
            // must keep its error for classification instead of vanishing
            // into runCatching; the segment is unusable either way.
            runCatching { if (segment.muxerStarted) segment.muxer.stop() }
                .onFailure { error ->
                    Log.w(TAG, "segment ${segment.index} muxer stop failed", error)
                    if (segment.failureError == null) segment.failureError = error
                }
            runCatching { segment.muxer.release() }
            segment.finished.countDown()
        }
        if (unexpectedFailure && recording && !paused && !stopping) {
            finalizer.execute { recoverDroppedSegment() }
        }
    }

    private fun recordVideoTimestamp(segment: Segment, ptsUs: Long): Long {
        if (segment.firstVideoPtsUs < 0L) {
            val nowMonoUs = System.nanoTime() / 1000L
            val nowBootUs = SystemClock.elapsedRealtimeNanos() / 1000L
            val nowUptimeMs = SystemClock.uptimeMillis()
            val monoDelta = nowMonoUs - ptsUs
            val bootDelta = nowBootUs - ptsUs
            val offsetUs = when {
                monoDelta in -500_000L..15_000_000L -> 0L
                bootDelta in -500_000L..15_000_000L -> nowMonoUs - nowBootUs
                else -> nowMonoUs - ptsUs
            }
            segment.videoPtsToMonoOffsetUs = offsetUs
            segment.firstVideoPtsUs = ptsUs
            segment.firstVideoMonoUs = ptsUs + offsetUs
            alignTimeline(segment, segment.firstVideoMonoUs, nowMonoUs, nowUptimeMs)
        }
        return ptsUs + segment.videoPtsToMonoOffsetUs
    }

    private fun recoverDroppedSegment() = synchronized(captureLock) {
        if (!recording || paused || stopping) return@synchronized
        val current = synchronized(segments) { segments.lastOrNull() }
        if (current != null && !current.failedUnexpectedly) return@synchronized
        // A full disk killed this segment; a replacement segment fills the
        // same disk and truncates too, so do not spend recovery attempts
        // discovering that — interrupt with the storage reason instead.
        if (CaptureStoragePreflight.isNoSpaceError(current?.failureError)) {
            Log.e(TAG, "capture segment stopped: storage full", current?.failureError)
            CaptureSession.onCaptureInterrupted(CaptureStoragePreflight.NO_SPACE_MESSAGE)
            return@synchronized
        }
        if (projection == null || virtualDisplay == null || recoveryAttempts >= MAX_RECOVERY_ATTEMPTS) {
            Log.e(TAG, "capture segment stopped unexpectedly and cannot recover (attempts=$recoveryAttempts)")
            CaptureSession.onCaptureInterrupted("Screen capture encoder stopped unexpectedly.")
            return@synchronized
        }
        recoveryAttempts++
        Log.w(TAG, "recovering encoder on live virtual display (attempt $recoveryAttempts)")
        // The failed segment's camera recorder is still holding the session:
        // release it before the replacement asks for its own track, otherwise
        // the new handle fails immediately because the old track is active and
        // the old file never gets its index written. Its screen file stays in
        // the join; the camera part is counted like any other segment's.
        current?.let { failed ->
            failed.cameraTrack?.let { handle ->
                CameraBubble.stopTrackSegment(handle)
                val stopped = handle.stopped.await(SEGMENT_DRAIN_TIMEOUT_S, TimeUnit.SECONDS)
                recordCameraTrackOutcome(failed.index, handle, stopped)
            }
        }
        val replacement = startSegment(TelemetryClient.currentPausedTotalMs(this))
        if (replacement == null) {
            CaptureSession.onCaptureInterrupted(
                encoderFailureMessage("Could not recover the screen capture encoder."),
            )
        }
    }

    /**
     * Points the telemetry clock at the instant the first frame was captured.
     *
     * Normalized to `CLOCK_MONOTONIC` in [recordVideoTimestamp] so sleep time
     * (`CLOCK_BOOTTIME`) or 0-based encoder timestamps cannot shift tap times.
     */
    private fun alignTimeline(segment: Segment, firstMonoUs: Long, nowMonoUs: Long, nowUptimeMs: Long) {
        if (!originAligned.compareAndSet(false, true)) return
        val capturedAtUptime = nowUptimeMs - (nowMonoUs - firstMonoUs) / 1000L
        TelemetryClient.alignOriginTo(capturedAtUptime - segment.pauseOffsetMs, this)
        Log.i(TAG, "timeline aligned to first frame at uptime $capturedAtUptime")
    }

    // ------------------------------------------------------------------ //
    // Notification
    // ------------------------------------------------------------------ //

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
        val recordingChannel = manager.getNotificationChannel(CHANNEL_ID)
            ?: NotificationChannel(CHANNEL_ID, "Screen recording", NotificationManager.IMPORTANCE_DEFAULT)
                .apply {
                    setSound(null, null)
                    setShowBadge(false)
                    enableVibration(false)
                    enableLights(false)
                }
        recordingChannel.description = getString(R.string.recording_channel_description, getString(R.string.app_name))
        manager.createNotificationChannel(recordingChannel)
        if (manager.getNotificationChannel(SAVED_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    SAVED_CHANNEL_ID,
                    "Saved recordings",
                    // The one notification worth a sound: it arrives when the
                    // user is in another app and is how they learn the take is
                    // over and the editor is ready.
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "Tells you when a recording has finished"
                    setShowBadge(true)
                },
            )
        }
    }

    /**
     * Capture must be stoppable after the user leaves Recordly for the app being
     * recorded, which makes the notification the only reachable control. Pause
     * acts on the service; stop is routed through [CaptureSession], so the
     * renderer still ends the session and opens the editor.
     */
    private fun showNotification(starting: Boolean = false, finishing: Boolean = false): Boolean {
        val text = when {
            finishing -> "Finishing the recording…"
            starting -> "Starting…"
            paused -> "Paused"
            else -> "Recording"
        }
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_recording)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                }
            }

        if (!starting && !finishing) {
            val compact = RemoteViews(packageName, R.layout.notification_recording).apply {
                setTextViewText(R.id.recording_status, text)
                setTextViewText(R.id.recording_pause_action, if (paused) "Resume" else "Pause")
                setOnClickPendingIntent(R.id.recording_pause_action, serviceIntent(ACTION_TOGGLE_PAUSE, 1))
                setOnClickPendingIntent(R.id.recording_stop_action, serviceIntent(ACTION_STOP_FROM_NOTIFICATION, 2))
            }
            builder.setStyle(Notification.DecoratedCustomViewStyle())
                .setCustomContentView(compact)
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    if (paused) "Resume" else "Pause",
                    serviceIntent(ACTION_TOGGLE_PAUSE, 1),
                ).build(),
            )
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    "Stop",
                    serviceIntent(ACTION_STOP_FROM_NOTIFICATION, 2),
                ).build(),
            )
        }

        val notification = builder.build()
        if (finishing) {
            // The service is already foregrounded. Android may have revoked
            // the projection, so starting it again with that foreground
            // type would recheck a permission we no longer hold.
            return runCatching {
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
            }.onFailure { Log.w(TAG, "cannot update the finishing notification", it) }.isSuccess
        }
        return try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    (if (microphoneEnabled) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) or
                    (if (cameraEnabled) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0),
            )
            true
        } catch (error: Throwable) {
            Log.e(TAG, "startForeground failed", error)
            false
        }
    }

    private fun notifyMicrophoneUnavailable() {
        if (microphoneUnavailableNotified) return
        microphoneUnavailableNotified = true
        toastNotice(CaptureFailureNotice.MICROPHONE_UNAVAILABLE_MESSAGE)
    }

    /**
     * The service's one toast style, matching `CaptureSession`'s private
     * user notice: a long text toast on the main thread, best-effort. Used
     * for failures the session cannot phrase (a storage-full finalize whose
     * `onCaptureStopped(null)` would otherwise read as a generic error).
     */
    private fun toastNotice(message: String) {
        Handler(Looper.getMainLooper()).post {
            runCatching {
                Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
            }.onFailure { Log.w(TAG, "user notice toast failed", it) }
        }
    }

    /**
     * The way back into the app.
     *
     * A recording ends while the user is in whatever they were recording, and
     * the foreground notification that was their only control disappears with
     * the service. Without this they are left in another app with no signal that
     * anything happened. Tapping it opens Recordly, which by then has already
     * been reloaded into the editor with this recording loaded.
     */
    private fun notifySaved(file: File, notice: String?) {
        if (notice != null) toastNotice(notice)
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val builder = Notification.Builder(this, SAVED_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_recording)
            .setContentTitle("Recording saved")
            .setContentText(notice ?: file.name)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
        runCatching { manager.notify(SAVED_NOTIFICATION_ID, builder.build()) }
            .onFailure { Log.w(TAG, "cannot post the saved notification", it) }
    }

    private fun openAppIntent(): PendingIntent? {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return null
        return PendingIntent.getActivity(
            this,
            0,
            launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun serviceIntent(action: String, requestCode: Int): PendingIntent = PendingIntent.getService(
        this,
        requestCode,
        Intent(this, ScreenCaptureService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    // ------------------------------------------------------------------ //
    // Shared entry points
    // ------------------------------------------------------------------ //

    // Written at take start (main thread), read by the finalizer thread's
    // orphan sweep and by drain threads via segmentDir.
    @Volatile
    private var segmentDirOverride: File? = null

    private val segmentDir: File
        get() = segmentDirOverride ?: File(filesDir, "capture")

    companion object {
        private const val TAG = "ScreenCapture"

        const val ACTION_START = "app.recordly.android.action.START_CAPTURE"
        const val ACTION_STOP = "app.recordly.android.action.STOP_CAPTURE"
        const val ACTION_STOP_FROM_NOTIFICATION = "app.recordly.android.action.STOP_FROM_NOTIFICATION"
        const val ACTION_TOGGLE_PAUSE = "app.recordly.android.action.TOGGLE_PAUSE"

        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_RESULT_DATA = "resultData"
        private const val EXTRA_MICROPHONE = "capturesMicrophone"

        private const val LEGACY_CHANNEL_ID = "recordly-capture"
        private const val CHANNEL_ID = "recordly-capture-controls"
        private const val SAVED_CHANNEL_ID = "recordly-saved"
        private const val NOTIFICATION_ID = 0x5245
        private const val SAVED_NOTIFICATION_ID = 0x5246

        private const val TARGET_FRAME_RATE = 60
        private const val MAX_CAPTURE_LONG_EDGE = 1920
        private const val STATIC_FRAME_REPEAT_US = 250_000L
        private const val KEYFRAME_REQUEST_INTERVAL_US = 2_000_000L
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val SEGMENT_DRAIN_TIMEOUT_S = 10L
        private const val SEGMENT_DRAIN_TIMEOUT_MS = 3_000L
        private const val AUDIO_TAIL_TOLERANCE_US = 40_000L
        private const val MAX_SAMPLE_BYTES = 8 * 1024 * 1024
        private const val MAX_RECOVERY_ATTEMPTS = 3

        /**
         * Consecutive camera segments that may fail before the track is given
         * up for the rest of the take. A camera start can lose to a transient
         * condition (preview teardown, camera briefly busy, a session configure
         * race), so one strike must not disable it; a missing device or revoked
         * permission fails the same way every time, which is the third strike.
         */
        private const val MAX_CAMERA_TRACK_FAILURES = 3

        /** Upstream names recordings `recording-<stamp>`; exports rely on it. */
        const val RECORDING_PREFIX = "recording-"

        /**
         * `@Volatile` because the bridge's worker threads read it: without the
         * happens-before edge a resume issued milliseconds after the service
         * started could legally observe `null` and report "the capture service
         * is not running" while the service was encoding.
         */
        @Volatile
        private var instance: ScreenCaptureService? = null

        /** Starts capture with a freshly granted projection token. */
        fun begin(context: Context, resultCode: Int, data: Intent, capturesMicrophone: Boolean = false) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_MICROPHONE, capturesMicrophone)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** Update notification state without starting a second capture. */
        fun updateNotification(context: Context) {
            instance?.showNotification()
        }

        /**
         * Asks the live service to stop. The service keeps running until the
         * file is written, so this only kicks off finalization; the result
         * arrives at [CaptureSession.onCaptureStopped].
         */
        fun requestStop(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
                .onFailure {
                    // Background service start refused: the service is already
                    // foregrounded, so this happens only if it died underneath.
                    Log.w(TAG, "could not reach the capture service", it)
                    CaptureSession.onCaptureStopped(null)
                }
        }

        fun pauseCapture(): Boolean = instance?.pauseInternal() ?: false

        fun resumeCapture(): String? {
            val service = instance ?: return "The capture service is not running"
            // `null` from resumeInternal means success; an Elvis expression
            // would mistake that success for a missing service.
            return service.resumeInternal()
        }

        fun isRecording(): Boolean = instance?.recording == true
    }
}
