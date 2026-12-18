package app.recordly.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the one screen-capture session the app can have at a time.
 *
 * This is the piece that makes MediaProjection usable from the bridge. The
 * renderer asks `startNativeScreenRecording`, which must block until the user
 * has answered the system consent dialog — and that dialog needs an **Activity**,
 * while the bridge talks to the service from a worker thread and outlives any
 * single activity instance. So the activity registers its launchers here, the
 * service reports its lifecycle here, and [start]/[stop] hand back futures the
 * bridge can await without knowing about either.
 *
 * The state machine is deliberately small: IDLE → RECORDING ⇄ PAUSED → IDLE,
 * with FINALIZING as the window where the muxer is being closed and segments
 * joined. Everything that can be asked twice (stop, pause on a paused session)
 * answers from state rather than acting twice — the renderer's stop path can
 * legitimately race the notification's stop action.
 */
object CaptureSession {

    private const val TAG = "CaptureSession"

    /** Consent can legitimately take a while; the user is reading a dialog. */
    private const val CONSENT_TIMEOUT_S = 600L

    /** Remuxing a long recording is disk-bound; a minute is generous. */
    private const val STOP_TIMEOUT_S = 60L

    /**
     * How long a system-initiated stop waits for the renderer to drive it.
     *
     * Long enough for a healthy page to answer `onStopRecordingFromTray`
     * (it is a single synchronous JS callback), short enough that a dead page
     * does not leave the projection and its notification alive.
     */
    private const val FALLBACK_STOP_DELAY_MS = 2_500L

    enum class Phase { IDLE, RECORDING, PAUSED, FINALIZING }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set

    /** Incremented per take (under [lock]); stale async work checks it. */
    private var takeGeneration = 0

    private val fallbackStopScheduled = AtomicBoolean(false)

    /** The finished file of the last capture, for recovery paths. */
    @Volatile
    var lastOutput: File? = null
        private set

    /**
     * Video from a take that finished with nobody waiting for it.
     *
     * Only the fallback and interrupted paths can produce one: a normal stop
     * hands its path straight to the renderer, and offering it again would open
     * the same recording twice. See [recoverAsync].
     */
    @Volatile
    private var recoverable: File? = null

    /**
     * True while the pending stop was created by the native fallback timer
     * ([scheduleFallbackStop]) rather than by the renderer's own stop call.
     * Guarded by [lock]. The fallback's own nobody-awaits-this future must
     * not masquerade as a JS adoption: ownership decides whether
     * [onCaptureStopped] leaves the file [recoverable] for native delivery
     * or hands it to the page that is waiting on the stop future.
     */
    private var fallbackStopOwned = false

    /**
     * Whether [lastOutput] has already been handed to exactly one adopter
     * (the page, the running activity, or launch recovery). Guarded by
     * [lock]. A late JS stop that finds this set is told the take was
     * already adopted instead of adopting it a second time.
     */
    private var lastOutputClaimed = false

    /**
     * Set when the native recorder overlay ends a take.
     *
     * The overlay never loaded the renderer's HUD surface, so no page handler
     * will adopt the finished file. The activity claims it once capture stops.
     */
    @Volatile
    private var openEditorOnStop = false

    // --- bug-report diagnostics (lifecycle + counts only, never paths) --- //

    private val diagLock = Any()
    private val diagEvents = java.util.ArrayDeque<String>()

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var lastTakeSizeBytes = 0L

    @Volatile
    private var lastTakeDurationMs = 0L

    @Volatile
    private var lastTakeEndedAtMs = 0L

    @Volatile
    private var lastTakeMicrophone = false

    @Volatile
    private var diagLoaded = false

    private fun diagFile(): File? =
        AppHost.applicationContext()?.let { File(it.cacheDir, "capture-diagnostics.json") }

    /** Rewrites the small diagnostics snapshot so it survives process death. */
    private fun persistDiag() {
        val file = diagFile() ?: return
        runCatching {
            val body = JSONObject().apply {
                put("error", lastError ?: "")
                put("events", JSONArray(diagEvents.toList()))
                put("lastTake", JSONObject().apply {
                    put("fileSizeBytes", lastTakeSizeBytes)
                    put("durationMs", lastTakeDurationMs)
                    put("endedAtEpochMs", lastTakeEndedAtMs)
                    put("microphone", lastTakeMicrophone)
                })
            }
            file.writeText(body.toString())
        }
    }

    private fun loadDiagOnce() {
        if (diagLoaded) return
        diagLoaded = true
        val file = diagFile() ?: return
        runCatching {
            if (!file.isFile) return
            val body = JSONObject(file.readText())
            synchronized(diagLock) {
                if (diagEvents.isNotEmpty()) return@synchronized
                val events = body.optJSONArray("events") ?: JSONArray()
                for (index in 0 until events.length()) {
                    diagEvents.addLast(events.optString(index).take(300))
                }
                val error = body.optString("error")
                if (error.isNotEmpty()) lastError = error
                val take = body.optJSONObject("lastTake") ?: JSONObject()
                lastTakeSizeBytes = take.optLong("fileSizeBytes")
                lastTakeDurationMs = take.optLong("durationMs")
                lastTakeEndedAtMs = take.optLong("endedAtEpochMs")
                lastTakeMicrophone = take.optBoolean("microphone")
            }
        }
    }

    private fun noteDiag(event: String) {
        val stamp = java.text.SimpleDateFormat(
            "HH:mm:ss.SSS",
            java.util.Locale.US,
        ).format(java.util.Date())
        synchronized(diagLock) {
            diagEvents.addLast("$stamp $event")
            while (diagEvents.size > 60) diagEvents.removeFirst()
        }
        persistDiag()
    }

    /** Structured capture diagnostics for bug reports and failure messages. */
    fun diagnosticsJson(): JSONObject {
        loadDiagOnce()
        return synchronized(diagLock) {
            JSONObject().apply {
                put("phase", phase.name)
                lastError?.let { put("error", it) }
                put("events", JSONArray(diagEvents.toList()))
                put("lastTake", JSONObject().apply {
                    put("fileSizeBytes", lastTakeSizeBytes)
                    put("durationMs", lastTakeDurationMs)
                    put("endedAtEpochMs", lastTakeEndedAtMs)
                    put("microphone", lastTakeMicrophone)
                })
            }
        }
    }

    /** Installed by [NativeBridge]; the only route to the renderer. */
    @Volatile
    var emitter: ((String, JSONObject) -> Unit)? = null

    // --- activity wiring (set by MainActivity, cleared with it) ---------- //

    /**
     * What capture needs from the single activity.
     *
     * A data class rather than individual fields because the activity swaps the
     * whole set in and out together, and a half-attached set is the kind of bug
     * that only shows up after an orientation change.
     */
    class Hooks(
        /** Runtime permission prompt (notifications, microphone). */
        val requestPermissions: (Array<String>) -> Unit,
        /** The system MediaProjection consent dialog. */
        val requestProjection: () -> Unit,
        /** Load the recording surface (`?windowType=hud-overlay`). */
        val showHud: () -> Unit,
        /** Load the editor surface (`?windowType=editor`). */
        val showEditor: () -> Unit,
        /** Capture began: keep our UI out of the recording. */
        val onRecordingStarted: () -> Unit,
        /** Capture is over, file written. */
        val onRecordingStopped: () -> Unit,
        /**
         * The overlay asked to end the take and open the editor.
         *
         * The normal renderer stop path owns its own handoff; this is only for
         * a stop initiated by the native recorder overlay, where the page never
         * saw the HUD surface.
         */
        val onRecordingFinished: ((File) -> Unit)? = null,
        /**
         * Brings the app's task forward before the overlay requests projection.
         *
         * The setup can be open over another app; Android will not show a
         * MediaProjection consent from a background activity.
         */
        val bringAppToFront: (() -> Unit)? = null,
        /**
         * Camera permission prompt for the bubble toggle in the recorder
         * setup. Completes with the system answer; null when no activity
         * is attached, in which case the toggle simply stays off.
         */
        val requestCameraPermission: (() -> CompletableFuture<Boolean>)? = null,
        /** Wakes a background-paused WebView if a non-overlay HUD stop needs JS. */
        val wakeRenderer: (() -> Unit)? = null,
    )

    @Volatile
    private var hooks: Hooks? = null

    // --- in-flight requests --------------------------------------------- //

    private val lock = Any()
    private var pendingStart: CompletableFuture<JSONObject>? = null
    private var pendingMicrophone = false
    private var pendingPermissions: CompletableFuture<Map<String, Boolean>>? = null
    private var pendingStop: CompletableFuture<JSONObject>? = null
    private var pendingConsent: CountDownLatch? = null

    /** Remux/finalize must never run on the main thread. */
    private val finalizer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "recordly-finalize").apply { isDaemon = true }
    }

    fun attach(hooks: Hooks) {
        this.hooks = hooks
    }

    fun detach(expected: Hooks? = null) {
        // Activity recreation attaches the new instance's hooks before the
        // old instance is destroyed; an unguarded detach from the old
        // instance would clear the live hooks and every later start fails.
        if (expected != null && hooks !== expected) return
        hooks = null
        // An activity destroyed mid-dialog will never deliver a result.
        finishStart(failure("The app left the foreground before capture started"))
        completePermissions(emptyMap())
        // Release the consent watchdog (and the single finalizer thread that
        // awaits it); the dialog result will never arrive.
        synchronized(lock) {
            pendingConsent?.countDown()
            pendingConsent = null
        }
    }

    fun showHud(): Boolean {
        val action = hooks?.showHud ?: return false
        action()
        return true
    }

    fun showEditor(): Boolean {
        val action = hooks?.showEditor ?: return false
        action()
        return true
    }

    fun bringAppToFront() {
        hooks?.bringAppToFront?.invoke()
    }

    fun isRecording(): Boolean = phase == Phase.RECORDING || phase == Phase.PAUSED

    fun isStarting(): Boolean = synchronized(lock) { pendingStart != null }

    /** Setup-side camera permission request (bubble toggle). */
    fun requestCameraPermissionNow(): CompletableFuture<Boolean>? =
        hooks?.requestCameraPermission?.invoke()

    // ------------------------------------------------------------------ //
    // Start
    // ------------------------------------------------------------------ //

    /**
     * Asks for the runtime permissions capture needs, then for MediaProjection
     * consent, then starts the service. Resolves with the renderer's own result
     * shape: `{success:true}` or `{success:false, userNotified, error}`.
     */
    fun start(context: Context, wantsMicrophone: Boolean): CompletableFuture<JSONObject> {
        synchronized(lock) {
            if (phase != Phase.IDLE) {
                return CompletableFuture.completedFuture(failure("A recording is already in progress"))
            }
            pendingStart?.let {
                return CompletableFuture.completedFuture(failure("Capture is already starting"))
            }
            // An unadopted finished take is never wiped to make room for a
            // new one. With no activity able to adopt it right now the start
            // is refused and the file stays queued for the next launch
            // (attachBridge adopts it there); with an activity attached it
            // is delivered for adoption below and only that adoption —
            // claimRecoverable — clears the slot.
            val pendingRecovery = recoverable
            if (pendingRecovery != null && hooks?.onRecordingFinished == null) {
                Log.w(TAG, "start refused: a finished recording is waiting to be opened")
                noteDiag("start refused: unadopted recording pending")
                return CompletableFuture.completedFuture(
                    failure("A finished recording is waiting to be opened"),
                )
            }
            val future = CompletableFuture<JSONObject>()
            pendingStart = future
            pendingMicrophone = wantsMicrophone
            // A new take owns the stop/answer window. Without this, a stop
            // issued after a failed start (or by a stale page) returned the
            // previous recording. The previous file stays on disk; it is just
            // no longer an answer for this take. `recoverable` is separate:
            // it is an unopened take, not a stale stop answer, so it survives
            // until its adopter claims it.
            lastOutput = null
            lastOutputClaimed = false
            Log.i(TAG, "start requested (microphone=$wantsMicrophone)")
            noteDiag("start requested microphone=$wantsMicrophone")
            if (pendingRecovery != null) {
                noteDiag("delivering pending recording for adoption before new take")
                Handler(Looper.getMainLooper()).post {
                    try {
                        hooks?.onRecordingFinished?.invoke(pendingRecovery)
                    } catch (error: Throwable) {
                        Log.w(TAG, "pending recording delivery failed", error)
                    }
                }
            }

            val app = context.applicationContext
            val wanted = mutableListOf<String>()
            // Notifications are how capture is stopped once the user is in
            // another app, so ask for them before they matter.
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                wanted += Manifest.permission.POST_NOTIFICATIONS
            }
            if (wantsMicrophone &&
                ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                wanted += Manifest.permission.RECORD_AUDIO
            }

            if (wanted.isEmpty()) {
                requestConsentLocked()
            } else {
                requestRuntimePermissions(wanted.toTypedArray(), onDone = { requestConsentLocked() })
            }
            return future
        }
    }

    /** Must be called while holding [lock]. */
    private fun requestConsentLocked() {
        val launch = hooks?.requestProjection
        if (launch == null) {
            finishStart(failure("The app is not in the foreground"))
            return
        }
        pendingConsent = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                launch()
            } catch (error: Throwable) {
                Log.e(TAG, "cannot show the capture consent dialog", error)
                synchronized(lock) {
                    pendingConsent?.countDown()
                    pendingConsent = null
                }
                finishStart(failure("Could not open the screen capture dialog"))
            }
        }
        // The dialog's result arrives on the main thread; this latch only
        // guards against a launcher that silently never runs.
        finalizer.execute {
            val latch = synchronized(lock) { pendingConsent }
            if (latch != null && !latch.await(CONSENT_TIMEOUT_S, TimeUnit.SECONDS)) {
                synchronized(lock) {
                    if (pendingConsent === latch) pendingConsent = null
                }
                finishStart(failure("Screen capture permission timed out"))
            }
        }
    }

    private fun requestRuntimePermissions(
        permissions: Array<String>,
        onDone: () -> Unit,
    ) {
        val launch = hooks?.requestPermissions
        if (launch == null) {
            onDone()
            return
        }
        val future = CompletableFuture<Map<String, Boolean>>()
        synchronized(lock) { pendingPermissions = future }
        Handler(Looper.getMainLooper()).post {
            try {
                launch(permissions)
            } catch (error: Throwable) {
                Log.w(TAG, "permission request failed", error)
                completePermissions(emptyMap())
            }
        }
        future.whenComplete { granted, _ ->
            val microphoneDenied = permissions.contains(Manifest.permission.RECORD_AUDIO) &&
                granted[Manifest.permission.RECORD_AUDIO] != true
            if (microphoneDenied) {
                // Capture can still proceed without a microphone; the renderer
                // shows the audio state itself, and a denied mic must not block
                // a screen recording the user asked for.
                Log.i(TAG, "microphone denied; recording video only")
                noteDiag("microphone permission denied; video only")
                notifyUser("Microphone permission was denied. Recording the screen without audio.")
            }
            onDone()
        }
    }

    fun onPermissionsResult(granted: Map<String, Boolean>) = completePermissions(granted)

    private fun completePermissions(granted: Map<String, Boolean>) {
        val future = synchronized(lock) {
            pendingPermissions.also { pendingPermissions = null }
        }
        future?.complete(granted)
    }

    /**
     * Called by the activity with the system dialog's answer. A successful
     * result starts the foreground service, which owns the projection from
     * here on.
     */
    fun onConsentResult(resultCode: Int, data: Intent?) {
        val wantsMicrophone = synchronized(lock) {
            pendingConsent?.countDown()
            pendingConsent = null
            if (pendingStart == null) return
            pendingMicrophone
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            // `canceled` distinguishes a dismissed dialog from a real failure:
            // the renderer stops cleanly for the former and surfaces the latter.
            noteDiag("consent denied or canceled")
            finishStart(failure("Screen capture permission was denied").put("canceled", true))
            return
        }
        noteDiag("consent granted microphone=$wantsMicrophone")
        val context = AppHost.applicationContext()
        if (context == null) {
            finishStart(failure("The app is not running"))
            return
        }
        try {
            ScreenCaptureService.begin(
                context, resultCode, data,
                capturesMicrophone = wantsMicrophone &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED,
            )
        } catch (error: Throwable) {
            Log.e(TAG, "cannot start the capture service", error)
            noteDiag("capture service start failed: ${error.message}")
            finishStart(failure(error.message ?: "Could not start screen capture"))
        }
    }

    /** The service is encoding; the start request is satisfied. */
    fun onCaptureStarted(microphoneActive: Boolean = false) {
        val duplicate = synchronized(lock) {
            if (phase == Phase.RECORDING || phase == Phase.PAUSED) {
                true
            } else {
                phase = Phase.RECORDING
                takeGeneration++
                false
            }
        }
        if (duplicate) {
            Log.w(TAG, "duplicate capture-started callback ignored")
            return
        }
        lastTakeMicrophone = microphoneActive
        noteDiag("recording started microphone=$microphoneActive")
        finishStart(JSONObject().apply {
            put("success", true)
            put("microphoneActive", microphoneActive)
            put("microphoneFallbackRequired", false)
        })
        hooks?.onRecordingStarted?.invoke()
    }

    /** The service could not start capture, with a message for the user. */
    fun onCaptureFailed(message: String) {
        val ignoreForFinalizing = synchronized(lock) {
            if (phase == Phase.FINALIZING) {
                true
            } else {
                phase = Phase.IDLE
                false
            }
        }
        if (ignoreForFinalizing) {
            // A late start failure must not clobber the pending stop of a
            // take that is already finalizing successfully.
            Log.w(TAG, "capture failure ignored during finalization: $message")
            noteDiag("late capture failure ignored during finalizing: $message")
            return
        }
        lastError = message
        noteDiag("capture failed: $message")
        finishStart(failure(message))
        finishStop(failure(message), markClaimedByPage = false)
        emit(EVENT_RECORDING_STATE, JSONObject().put("recording", false))
    }

    private fun finishStart(result: JSONObject) {
        val future = synchronized(lock) {
            pendingMicrophone = false
            pendingStart.also { pendingStart = null }
        } ?: return
        if (!result.optBoolean("success", false) && !result.optBoolean("canceled", false)) {
            lastError = result.optString("error", "Could not start the recording")
            persistDiag()
            notifyUser(result.optString("error", "Could not start the recording"))
        }
        future.complete(result)
    }

    // ------------------------------------------------------------------ //
    // Pause / resume
    // ------------------------------------------------------------------ //

    fun pause(): JSONObject {
        if (phase != Phase.RECORDING) {
            return if (phase == Phase.PAUSED) JSONObject().put("success", true)
            else failure("No screen recording is active")
        }
        val started = ScreenCaptureService.pauseCapture()
        if (!started) {
            Log.w(TAG, "pause was refused by the capture service (phase=$phase)")
            noteDiag("pause refused phase=$phase")
            return failure("Could not pause the screen recording")
        }
        synchronized(lock) {
            if (phase == Phase.RECORDING) phase = Phase.PAUSED
        }
        Log.i(TAG, "paused")
        noteDiag("paused")
        return JSONObject().put("success", true)
    }

    fun resume(): JSONObject {
        if (phase != Phase.PAUSED) {
            return if (phase == Phase.RECORDING) JSONObject().put("success", true)
            else failure("No screen recording is active")
        }
        val error = ScreenCaptureService.resumeCapture()
        if (error != null) {
            Log.w(TAG, "resume failed: $error (phase=$phase)")
            noteDiag("resume failed: $error")
            return failure(error)
        }
        synchronized(lock) {
            if (phase == Phase.PAUSED) phase = Phase.RECORDING
        }
        Log.i(TAG, "resumed")
        noteDiag("resumed")
        return JSONObject().put("success", true)
    }

    /**
     * The renderer's pause/resume boundary in wall-clock milliseconds. Converted
     * here because the telemetry clock is session-relative uptime.
     */
    fun markCursorPaused() = AppHost.applicationContext()?.let { TelemetryClient.pauseClock(context = it) }

    fun markCursorResumed() = AppHost.applicationContext()?.let { TelemetryClient.resumeClock(it) }

    // ------------------------------------------------------------------ //
    // Stop
    // ------------------------------------------------------------------ //

    /**
     * Finalizes the capture and resolves with `{success:true, path}` — the
     * absolute path of the MP4, which is also what the cursor sidecar sits
     * beside. Safe to call twice: the second caller gets the same answer.
     */
    fun stop(): JSONObject = try {
        stopAsync().get(STOP_TIMEOUT_S, TimeUnit.SECONDS)
    } catch (error: Exception) {
        Log.e(TAG, "finalize timed out", error)
        noteDiag("finalize timed out")
        failure("Timed out while finishing the recording")
    }

    /** Non-blocking [stop], for callers that must not hold a thread. */
    fun stopAsync(): CompletableFuture<JSONObject> = stopAsyncInternal(fromFallback = false)

    /**
     * [stopAsync] with stop ownership. Whoever creates the pending-stop
     * future owns the finished file: the renderer's stop/recover calls own
     * it and adopt it in the page; the fallback timer owns it and the file
     * is delivered natively instead (see [onCaptureStopped]). Joining an
     * existing pending stop never transfers ownership.
     */
    private fun stopAsyncInternal(fromFallback: Boolean): CompletableFuture<JSONObject> {
        val future = synchronized(lock) {
            if (phase == Phase.IDLE) {
                val output = lastOutput
                val claimedBefore = lastOutputClaimed
                if (output != null && !claimedBefore) lastOutputClaimed = true
                return CompletableFuture.completedFuture(
                    output?.let { ok(it).put("alreadyAdopted", claimedBefore) }
                        ?: failure("No screen recording is active"),
                )
            }
            if (pendingStop != null) return@synchronized pendingStop
            CompletableFuture<JSONObject>().also {
                pendingStop = it
                fallbackStopOwned = fromFallback
            }
        } ?: return CompletableFuture.completedFuture(failure("No screen recording is active"))

        if (phase != Phase.FINALIZING) phase = Phase.FINALIZING
        val context = AppHost.applicationContext()
        if (context == null) {
            synchronized(lock) {
                pendingStop = null
                fallbackStopOwned = false
            }
            return CompletableFuture.completedFuture(failure("The app is not running"))
        }
        ScreenCaptureService.requestStop(context)
        return future
    }

    /** Called by the service once the file is on disk. */
    fun onCaptureStopped(file: File?) {
        phase = Phase.IDLE
        if (file != null) {
            lastOutput = file
            synchronized(lock) { lastOutputClaimed = false }
            lastTakeSizeBytes = file.length()
            lastTakeDurationMs = CaptureMath.durationMs(file)
            lastTakeEndedAtMs = System.currentTimeMillis()
            noteDiag(
                "recording stopped sizeBytes=$lastTakeSizeBytes durationMs=$lastTakeDurationMs",
            )
        } else {
            lastError = "The recording produced no video"
            noteDiag("recording stopped with no video")
        }
        val result = if (file != null) ok(file) else failure("The recording produced no video")
        val wasFallbackOwned = synchronized(lock) {
            fallbackStopOwned.also { fallbackStopOwned = false }
        }
        val openEditor = openEditorOnStop
        openEditorOnStop = false
        // Ownership, once: a JS-owned stop is adopted by the waiting page;
        // a fallback-owned or overlay stop — and a stop nobody was waiting
        // for — is delivered natively. Completing the fallback's own future
        // must not count as adoption: nobody with a page is awaiting it,
        // which is exactly how the file used to be lost while the activity
        // sat running (recoverable was never set, so the next launch was
        // the first chance to open it).
        val jsOwned = !wasFallbackOwned && !openEditor
        val adopted = finishStop(result, markClaimedByPage = jsOwned)
        val nativeDelivered = file != null && (openEditor || wasFallbackOwned || !adopted)
        if (nativeDelivered) {
            synchronized(lock) { recoverable = file }
        }
        emit(EVENT_RECORDING_STATE, JSONObject().put("recording", false))
        // The running activity adopts any queued recoverable here (claim-
        // guarded), and the finished hook below is the second, idempotent
        // delivery for overlay/fallback takes: whichever claims first
        // wins, the other stands down instead of reloading twice.
        hooks?.onRecordingStopped?.invoke()
        if (file != null && (openEditor || wasFallbackOwned)) {
            hooks?.onRecordingFinished?.invoke(file)
        }
    }

    /**
     * Preserves a finished take for launch recovery if the activity could
     * not open it. Never overwrites a different take already queued.
     */
    fun retainRecoverable(file: File) {
        synchronized(lock) {
            val existing = recoverable
            if (existing == null || existing.path == file.path) {
                recoverable = file
            }
        }
    }

    /**
     * Ends a take started from the native overlay and asks the activity to open
     * the editor with the finished file.
     *
     * Kept separate from [stopAsync] so the renderer's own stop path, which
     * performs its handoff in the page, is unchanged.
     */
    fun stopForEditor(): CompletableFuture<JSONObject> {
        openEditorOnStop = true
        return stopAsync()
    }

    /**
     * Marks a take as started from the native overlay.
     *
     * If the user ends it from the system notification instead, the activity
     * still knows to open the finished file rather than dropping the user back
     * on the Home with no handoff.
     */
    fun markOverlayTake() {
        openEditorOnStop = true
    }

    /** The overlay start was cancelled; the normal HUD path owns the next take. */
    fun clearOverlayTake() {
        openEditorOnStop = false
    }

    /**
     * Returns whether an outstanding [stopAsync] caller received the file.
     * A successful page-owned completion ([markClaimedByPage]) claims the
     * output so a later duplicate stop cannot adopt it again.
     */
    private fun finishStop(result: JSONObject, markClaimedByPage: Boolean): Boolean {
        val future = synchronized(lock) {
            pendingStop.also { pendingStop = null }
        } ?: return false
        future.complete(result)
        val success = result.optBoolean("success", false)
        if (markClaimedByPage && success) {
            synchronized(lock) { lastOutputClaimed = true }
        }
        return success
    }

    // ------------------------------------------------------------------ //
    // System-initiated stop (notification action, projection revoked)
    // ------------------------------------------------------------------ //

    /**
     * The user tapped Stop in the notification.
     *
     * This is a *request*, not a stop. The renderer owns the end of a take: it
     * calls `stopNativeScreenRecording`, loads the editor with the result and
     * writes the session, which is also what brings the user back to the app.
     * Stopping natively here would leave a finished file with nobody to open
     * it. [scheduleFallbackStop] covers the case where the page cannot answer.
     */
    fun onStopFromTray() {
        if (!isRecording()) return
        if (openEditorOnStop) {
            // Overlay takes stay on the editor surface (which has no tray-stop
            // listener), so stop right away instead of waiting out the fallback.
            stopAsync()
            return
        }
        hooks?.wakeRenderer?.invoke()
        emit(EVENT_STOP_FROM_TRAY, JSONObject())
        scheduleFallbackStop()
    }

    /**
     * The system revoked the projection — another app started a capture, or the
     * user stopped it from the status bar.
     *
     * This is not the same event as [onStopFromTray]: the renderer's handler for
     * it adopts the file through [recoverAsync] instead of the normal stop path,
     * because the take has already ended and its latency budget is gone.
     */
    fun onCaptureInterrupted(message: String) {
        lastError = message
        noteDiag("interrupted: $message")
        if (!isRecording()) return
        if (openEditorOnStop) {
            notifyUser(message)
            stopAsync()
            return
        }
        hooks?.wakeRenderer?.invoke()
        emit(
            EVENT_RECORDING_INTERRUPTED,
            JSONObject().apply {
                put("reason", "capture-unavailable")
                put("message", message)
            },
        )
        scheduleFallbackStop()
    }

    /**
     * Finalizes without waiting for the renderer, after a grace period.
     *
     * Both system-initiated paths need this: the recorded page may be gone (a
     * WebView can be reclaimed while the user is in another app), and a
     * foreground service that keeps a dead projection alive would hold the
     * notification and the file forever.
     */
    private fun scheduleFallbackStop() {
        if (!fallbackStopScheduled.compareAndSet(false, true)) return
        val generation = synchronized(lock) { takeGeneration }
        try {
            finalizer.execute {
                try {
                    Thread.sleep(FALLBACK_STOP_DELAY_MS)
                    val staleTake = synchronized(lock) { takeGeneration != generation }
                    if (!staleTake && isRecording()) {
                        Log.i(TAG, "renderer did not stop capture; finalizing directly")
                        // Unpause a background-paused WebView first so the
                        // state event and any editor reload land immediately
                        // instead of waiting for the user to return.
                        hooks?.wakeRenderer?.invoke()
                        // Non-blocking: the blocking stop() timeout must not
                        // occupy the sole finalizer thread (it also runs the
                        // consent watchdog) while a long join completes.
                        // Fallback-owned so onCaptureStopped delivers the
                        // file natively even though this future completes.
                        stopAsyncInternal(fromFallback = true)
                    }
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                } finally {
                    fallbackStopScheduled.set(false)
                }
            }
        } catch (error: Throwable) {
            fallbackStopScheduled.set(false)
            Log.w(TAG, "fallback stop could not be scheduled", error)
        }
    }

    /**
     * Hands the renderer a take that ended without its stop path.
     *
     * Called from the `onRecordingInterrupted` handler. The finalize may still be
     * running (the interruption emit and this request are milliseconds apart, but
     * joining several segments is disk-bound), so this waits on the same future
     * rather than racing it to an empty answer. Once the recording has been
     * adopted it is not offered again.
     */
    /**
     * The orphaned take, if there is one, and forget it.
     *
     * Startup-only and synchronous: it runs before the first page load, so the
     * editor can open on the recording instead of the dashboard. A caller that
     * can wait (the interrupted handler) uses [recoverAsync].
     */
    fun takeRecoverable(): File? = synchronized(lock) {
        if (phase != Phase.IDLE) return null
        recoverable.also { file ->
            recoverable = null
            if (file != null && lastOutput?.path == file.path) lastOutputClaimed = true
        }
    }

    /** The finished take waiting for an adopter, without consuming it. */
    fun peekRecoverable(): File? = synchronized(lock) { recoverable }

    /**
     * Atomically claims [file] as the one adopter. Exactly one caller wins:
     * the onRecordingStopped adoption, the onRecordingFinished delivery, a
     * JS recovery, or launch recovery — never two. Losers stand down
     * instead of reloading the editor a second time.
     */
    fun claimRecoverable(file: File): Boolean = synchronized(lock) {
        val current = recoverable ?: return false
        if (current.path != file.path) return false
        recoverable = null
        if (lastOutput?.path == file.path) lastOutputClaimed = true
        true
    }

    fun recoverAsync(): CompletableFuture<JSONObject> {
        synchronized(lock) {
            if (phase != Phase.IDLE) {
                return stopAsync().thenApply { result ->
                    if (!result.optBoolean("success", false)) {
                        JSONObject().put("success", false)
                    } else {
                        JSONObject().apply {
                            put("success", true)
                            put("path", result.optString("path", ""))
                        }
                    }
                }
            }
            // Losing the race to the fallback stop lands here: the file is
            // already written, and this is the only caller that should get it.
            val file = recoverable
            recoverable = null
            if (file != null && lastOutput?.path == file.path) lastOutputClaimed = true
            return CompletableFuture.completedFuture(
                if (file != null) {
                    JSONObject().apply {
                        put("success", true)
                        put("path", file.path)
                    }
                } else {
                    JSONObject().put("success", false)
                },
            )
        }
    }

    private fun emit(channel: String, payload: JSONObject) {
        emitter?.invoke(channel, payload)
    }

    // ------------------------------------------------------------------ //
    // Shared result shapes
    // ------------------------------------------------------------------ //

    fun ok(file: File): JSONObject = JSONObject().apply {
        put("success", true)
        // `useRecorderStop` hands this straight to `setCurrentVideoPath`, and
        // every other path in the app (sidecar, project, telemetry) is keyed on
        // the absolute file path — the loopback URL embeds a port that changes
        // between runs.
        put("path", file.path)
        put("durationMs", CaptureMath.durationMs(file))
        // Microphone audio is captured and muxed natively. A browser fallback
        // requires getUserMedia and cannot keep recording in a background WebView.
        put("microphoneFallbackRequired", false)
    }

    fun failure(message: String): JSONObject = JSONObject().apply {
        put("success", false)
        // The renderer treats `success:false` on the Windows path as "try the
        // browser API instead", which cannot work inside a WebView. Claiming
        // the user was told is what stops that dead-end fallback; [notifyUser]
        // is where the claim comes true.
        put("userNotified", true)
        put("error", message)
        put("message", message)
    }

    /** Native feedback for paths where the renderer only logs. */
    private fun notifyUser(message: String) {
        val context = AppHost.applicationContext() ?: return
        Handler(Looper.getMainLooper()).post {
            runCatching {
                android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG)
                    .show()
            }
        }
    }

    const val EVENT_RECORDING_STATE = "onRecordingStateChanged"
    const val EVENT_STOP_FROM_TRAY = "onStopRecordingFromTray"
    const val EVENT_RECORDING_INTERRUPTED = "onRecordingInterrupted"

    /** Kept here so the service and the bridge agree on what "done" means. */
    private object CaptureMath {
        /** Duration is read from the file the muxer just wrote, not inferred. */
        fun durationMs(file: File): Long {
            val retriever = android.media.MediaMetadataRetriever()
            return try {
                retriever.setDataSource(file.path)
                retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
            } catch (error: Throwable) {
                0L
            } finally {
                runCatching { retriever.release() }
            }
        }
    }

    /** True when the accessibility service that feeds taps is enabled. */
    fun isTapServiceEnabled(): Boolean =
        AppHost.applicationContext()?.let { TelemetryClient.isActive(it) } ?: false

    /** Used by the bridge to report the projection state honestly. */
    fun mediaProjectionManager(): MediaProjectionManager? =
        AppHost.applicationContext()?.getSystemService(MediaProjectionManager::class.java)
}
