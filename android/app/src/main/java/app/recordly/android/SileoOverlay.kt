package app.recordly.android

import android.annotation.SuppressLint
import android.app.Activity
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * The floating recorder setup, rendered with the actual Sileo component.
 *
 * A native Canvas copy of Sileo's silhouette was never the interaction: the
 * product's fluid shape comes from two SVG rectangles in one Gaussian-blur and
 * alpha-threshold filter, moved by a 600 ms spring. That implementation is
 * upstream React, so the overlay is a small transparent [WebView] that loads
 * only [recorder.html] — not the editor renderer — positioned at the top center
 * of the foreground activity's root container.
 *
 * Keeping the surface inside the attached activity root avoids Android
 * WindowManager move animations when expanding horizontally, avoids WebView
 * height-resize stalls, and avoids Android's 0.8 alpha clamp on untouchable
 * system alert windows — while selective touch forwarding lets taps beside the
 * compact pill and outside taps when expanded reach the app underneath.
 *
 * The setup is removed before capture starts. Pause/stop remain in the
 * foreground notification; see `android/README.md`.
 */
object SileoOverlay {

    private const val TAG = "SileoOverlay"

    private const val READY_TIMEOUT_MS = 12_000L
    private const val START_DELAY_MS = 480L

    /** Compact pill width including horizontal shadow/padding margin. */
    private const val COMPACT_DP = 182
    private const val HUD_COMPACT_WIDTH_DP = 118
    private const val HUD_PANEL_WIDTH_DP = 268
    private const val HUD_PANEL_HEIGHT_DP = 56
    private const val FIXED_WEBVIEW_HEIGHT_DP = 360
    private const val INITIAL_BODY_HEIGHT_DP = 248

    private val main = Handler(Looper.getMainLooper())

    private class Host(
        val activityRoot: FrameLayout,
        val root: OverlayRoot,
        val webView: WebView,
        val baseUrl: String,
        /** Width of the expanded body, in pixels. */
        val bodyWidth: Int,
        /** Total WebView height, in pixels. */
        val webViewHeight: Int,
    ) {
        var ready = false
        var expanded = false
        val finished = AtomicBoolean(false)
        /** True once reparented into a system overlay window for a take. */
        var systemWindow = false
        var windowManager: WindowManager? = null
        /** Page not ready yet: dispatch recording-started from `ready()`. */
        var pendingRecordingStart = false
        /** Last system-window size applied (resizes are boundary-only). */
        var hudLastW = -1
        var hudLastH = -1
        var hudReadyRetries = 0
        /** System-window position (px); MIN_VALUE until placed. */
        var windowX = Int.MIN_VALUE
        var windowY = Int.MIN_VALUE
        var dragBaseY = 0
        var dragBaseCenterX = 0f
    }

    private var activityRef: WeakReference<Activity>? = null
    private var activityRootRef: WeakReference<FrameLayout>? = null

    @Volatile
    private var host: Host? = null
        set(value) {
            field = value
            (activityRef?.get() as? MainActivity)?.updateBackOwner()
        }

    @Volatile
    private var starting = false

    private var pendingStartRunnable: Runnable? = null

    @Volatile
    private var lastBaseUrl: String? = null

    @Volatile
    private var hudDismissedForTake = false

    // The controls panel is a separate small window: the pill never resizes,
    // so tapping it cannot move or distort the pill (the expand jump).
    private var hudPanelRoot: LinearLayout? = null
    private var hudPanelPause: Button? = null
    private var hudPanelDismiss: Runnable? = null

    private val hudPauseExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "recordly-hud-pause").apply { isDaemon = true }
    }

    /** Coalesces pause/resume intent: taps during a segment drain drop. */
    private val hudToggleBusy = AtomicBoolean(false)

    // Native pause-aware HUD clock (main thread only). The page mirrors it
    // from event details; if the page is ever recreated mid-take (renderer
    // death), the next started event carries the accumulated elapsed so
    // the timer reconciles instead of restarting at 0:00.
    private var hudAccumMs = 0L
    private var hudSinceMs = 0L
    private var hudPausedUi = false

    private fun hudElapsedNowMs(): Long =
        hudAccumMs + if (hudSinceMs != 0L) SystemClock.uptimeMillis() - hudSinceMs else 0L

    private fun adjustHudClock(name: String) {
        val now = SystemClock.uptimeMillis()
        when (name) {
            "tapswoop-recording-started" -> {
                if (hudSinceMs == 0L && !hudPausedUi) hudSinceMs = now
            }
            "tapswoop-recording-paused" -> {
                if (hudSinceMs != 0L) {
                    hudAccumMs += now - hudSinceMs
                    hudSinceMs = 0L
                }
                hudPausedUi = true
            }
            "tapswoop-recording-resumed" -> {
                if (hudSinceMs == 0L) hudSinceMs = now
                hudPausedUi = false
            }
            "tapswoop-recording-stopped" -> {
                hudAccumMs = 0L
                hudSinceMs = 0L
                hudPausedUi = false
            }
        }
    }

    fun attach(activity: Activity, root: FrameLayout) {
        val bind = Runnable {
            activityRef = WeakReference(activity)
            activityRootRef = WeakReference(root)
            // Activity recreated mid-take (e.g. main-renderer death): if the
            // system HUD is gone, recreate it; the native clock and the
            // started-event detail reconcile the page timer/paused state.
            if (host == null && CaptureSession.isRecording()) {
                val baseUrl = lastBaseUrl
                if (baseUrl != null && canDraw(activity)) {
                    createSystemHostLocked(activity.applicationContext, baseUrl)
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) bind.run() else main.post(bind)
    }

    fun detach(activity: Activity) {
        val clean = Runnable {
            if (activityRef?.get() === activity) {
                pendingStartRunnable?.let { main.removeCallbacks(it) }
                pendingStartRunnable = null
                starting = false
                if (CaptureSession.phase == CaptureSession.Phase.IDLE && !CaptureSession.isStarting()) {
                    CaptureSession.clearOverlayTake()
                }
                // A system-window HUD belongs to the take, not the activity:
                // destroying the activity (recreate, swipe-away) must not
                // tear it down while capture continues in the service.
                val keepSystemHud = host?.systemWindow == true && CaptureSession.isRecording()
                if (!keepSystemHud) hideLocked()
                activityRef = null
                activityRootRef = null
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) clean.run() else main.post(clean)
    }

    fun canDraw(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun isShowing(): Boolean = host != null

    fun isStarting(): Boolean = starting

    private fun isActivityForeground(): Boolean =
        (activityRef?.get() as? ComponentActivity)?.lifecycle?.currentState
            ?.isAtLeast(Lifecycle.State.STARTED) == true

    /** Routes Activity Back to an open overlay before leaving or backing out of the app. */
    fun handleBack(): Boolean {
        val current = host ?: return false
        main.post {
            if (host !== current || current.finished.get()) return@post
            current.webView.evaluate("window.dispatchEvent(new Event('tapswoop-recorder-back'))")
        }
        return true
    }

    /** Dismisses a leftover setup after the permission is revoked in Settings. */
    fun hideIfPermissionMissing(context: Context) {
        if (!canDraw(context)) hide()
    }

    /**
     * Shows the setup if **Display over other apps** is granted. The view is
     * attached on the main thread; callers get an optimistic answer and the HUD
     * fallback covers a missing host.
     */
    fun show(context: Context, baseUrl: String): Boolean {
        lastBaseUrl = baseUrl
        if (!canDraw(context)) return false
        if (starting || CaptureSession.isStarting() || CaptureSession.phase != CaptureSession.Phase.IDLE) {
            return true
        }
        main.post {
            if (starting || CaptureSession.isStarting() || CaptureSession.phase != CaptureSession.Phase.IDLE) {
                return@post
            }
            // A second press must not open the body; only the pill's own tap
            // does that. Refresh the compact dismiss timer if it is still shut.
            val current = host
            if (current != null) {
                if (!current.expanded && !current.finished.get()) {
                    current.webView.evaluate("window.dispatchEvent(new Event('tapswoop-recorder-ping'))")
                }
                return@post
            }
            showLocked(baseUrl)
        }
        return true
    }

    fun hide() {
        main.post { hideLocked() }
    }

    // ------------------------------------------------------------------ //
    // Recording HUD (same page, recording phase, system window)
    // ------------------------------------------------------------------ //

    /**
     * Brings the recorder page into its recording phase for a take: the
     * fixed Halogen pill, floating over other apps, with the separate
     * Pause/Stop/Hide panel on tap.
     *
     * The pill and panel do NOT use `FLAG_SECURE`: both tested platforms
     * (the API 37 emulator and the Nord 5) paint secure overlay windows as
     * window-sized black patches inside MediaProjection recordings. Dropping
     * the flag makes the recording show the counter exactly as it floats —
     * the real pill/panel over the content — instead of a black hole. A
     * counter-free take remains available by choosing single-app capture in
     * the Android consent dialog.
     */
    fun showRecordingHud(context: Context) {
        val app = context.applicationContext
        main.post {
            hudDismissedForTake = false
            hudAccumMs = 0L
            hudSinceMs = SystemClock.uptimeMillis()
            hudPausedUi = false
            if (!canDraw(app)) {
                Log.w(TAG, "recording HUD skipped: overlay permission missing")
                return@post
            }
            val current = host
            if (current != null && !current.finished.get()) {
                if (current.systemWindow) {
                    dispatchRecordingEventLocked(current, "tapswoop-recording-started")
                } else {
                    migrateToSystemWindow(current, app)
                }
                return@post
            }
            val baseUrl = lastBaseUrl
            if (baseUrl == null) {
                Log.w(TAG, "recording HUD skipped: renderer origin unknown")
                return@post
            }
            createSystemHostLocked(app, baseUrl)
        }
    }

    fun dispatchRecordingEvent(name: String) {
        main.post {
            // The native clock is authoritative even when no host exists
            // (events during a host gap still accumulate correctly and are
            // reconciled into the page on the next started dispatch).
            adjustHudClock(name)
            updateHudPanelPauseLabel()
            val current = host ?: return@post
            if (!current.finished.get()) {
                dispatchRecordingEventLocked(current, name)
            }
        }
    }

    fun hideRecordingHud() {
        main.post { hideLocked() }
    }

    // ------------------------------------------------------------------ //
    // Recording controls panel (separate window, pill never resizes)
    // ------------------------------------------------------------------ //

    fun toggleHudPanel() {
        main.post {
            if (hudPanelRoot != null) hideHudPanel(immediate = false) else showHudPanel()
        }
    }

    private fun showHudPanel() {
        val entry = host ?: return
        if (!entry.systemWindow || entry.finished.get() || hudPanelRoot != null) return
        val app = entry.root.context.applicationContext
        val density = app.resources.displayMetrics.density
        fun dp(value: Float): Int = (value * density).roundToInt()
        val metrics = app.resources.displayMetrics
        val panelWidth = dp(HUD_PANEL_WIDTH_DP.toFloat())
        val panelHeight = dp(HUD_PANEL_HEIGHT_DP.toFloat())

        val card = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.parseColor("#19181D"))
                cornerRadius = 16f * density
                setStroke((1f * density).roundToInt(), Color.parseColor("#535159"))
            }
        }
        val pause = hudPanelButton(app, if (hudPausedUi) "Resume" else "Pause") {
            if (hudPausedUi) {
                hudPauseExecutor.execute { CaptureSession.resume() }
            } else {
                hudPauseExecutor.execute { CaptureSession.pause() }
            }
            noteHudPanelActivity()
        }
        val stop = hudPanelButton(app, "Stop", danger = true) {
            hideHudPanel(immediate = true)
            CaptureSession.onStopFromTray()
        }
        val hide = hudPanelButton(app, "Hide") {
            hudDismissedForTake = true
            hideLocked()
        }
        hudPanelPause = pause
        val buttonParams = { marginEnd: Int ->
            LinearLayout.LayoutParams(0, dp(40f), 1f).apply { this.marginEnd = marginEnd }
        }
        card.addView(pause, buttonParams(dp(6f)))
        card.addView(stop, buttonParams(dp(6f)))
        card.addView(hide, buttonParams(0))

        val wm = app.getSystemService(WindowManager::class.java) ?: return
        val anchor = entry.root.layoutParams as? WindowManager.LayoutParams ?: return
        val pillCenterX = anchor.x + anchor.width / 2f
        val x = (pillCenterX - panelWidth / 2f).roundToInt()
            .coerceIn(dp(8f), (metrics.widthPixels - panelWidth - dp(8f)).coerceAtLeast(0))
        var y = anchor.y + anchor.height + dp(4f)
        val above = y + panelHeight > metrics.heightPixels - dp(8f)
        if (above) y = (anchor.y - panelHeight - dp(4f)).coerceAtLeast(dp(8f))
        val params = WindowManager.LayoutParams(
            panelWidth,
            panelHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
        card.pivotX = if (pillCenterX < metrics.widthPixels / 2f) {
            panelWidth * 0.25f
        } else {
            panelWidth * 0.75f
        }
        card.pivotY = if (above) panelHeight.toFloat() else 0f
        card.alpha = 0f
        card.scaleX = 0.92f
        card.scaleY = 0.92f
        try {
            wm.addView(card, params)
        } catch (error: Throwable) {
            Log.w(TAG, "recording controls panel failed", error)
            return
        }
        hudPanelRoot = card
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
        noteHudPanelActivity()
    }

    private fun hideHudPanel(immediate: Boolean) {
        val card = hudPanelRoot ?: return
        hudPanelRoot = null
        hudPanelPause = null
        hudPanelDismiss?.let { main.removeCallbacks(it) }
        hudPanelDismiss = null
        val app = card.context.applicationContext
        val wm = app.getSystemService(WindowManager::class.java)
        val remove = Runnable { runCatching { wm?.removeView(card) } }
        if (immediate) {
            remove.run()
        } else {
            card.animate()
                .alpha(0f)
                .scaleX(0.94f)
                .scaleY(0.94f)
                .setDuration(120)
                .withEndAction(remove)
                .start()
        }
    }

    private fun noteHudPanelActivity() {
        hudPanelDismiss?.let { main.removeCallbacks(it) }
        val dismiss = Runnable { hideHudPanel(immediate = false) }
        hudPanelDismiss = dismiss
        // Short idle life: the panel sits on top of the recorded app, so it
        // folds itself quickly once the user stops pressing it.
        main.postDelayed(dismiss, 6_000L)
    }

    private fun updateHudPanelPauseLabel() {
        hudPanelPause?.text = if (hudPausedUi) "Resume" else "Pause"
    }

    private fun hudPanelButton(
        app: Context,
        text: String,
        danger: Boolean = false,
        onClick: () -> Unit,
    ): Button {
        val density = app.resources.displayMetrics.density
        return Button(app).apply {
            this.text = text
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.parseColor(if (danger) "#FF7A7A" else "#F4F4F4"))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.parseColor("#2A2A2E"))
                cornerRadius = 12f * density
            }
            minWidth = 0
            minimumWidth = 0
            stateListAnimator = null
            setPadding(0, 0, 0, 0)
            setOnClickListener { onClick() }
        }
    }

    private fun dispatchRecordingEventLocked(entry: Host, name: String) {
        adjustHudClock(name)
        if (!entry.ready) {
            if (name == "tapswoop-recording-started") entry.pendingRecordingStart = true
            return
        }
        val elapsed = hudElapsedNowMs()
        entry.webView.evaluate(
            "window.dispatchEvent(new CustomEvent('$name'," +
                "{detail:{elapsedMs:$elapsed,paused:$hudPausedUi}}))",
        )
    }

    private fun migrateToSystemWindow(entry: Host, app: Context) {
        val wm = app.getSystemService(WindowManager::class.java) ?: return
        runCatching { entry.activityRoot.removeView(entry.root) }
        // The window now drives the WebView's size (it was fixed to the
        // setup body size in the activity). MATCH_PARENT makes the page
        // viewport track the window, so the pill re-centres on the next
        // page resize instead of clipping at the window edge. Elevation
        // goes away too: its shadow would render outside the secure
        // window's bounds.
        entry.webView.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        entry.root.elevation = 0f
        entry.systemWindow = true
        entry.windowManager = wm
        ensureHudStartPosition(entry, app)
        val windowParams = hudWindowParams(entry)
        try {
            wm.addView(entry.root, windowParams)
            entry.hudLastW = windowParams.width
            entry.hudLastH = windowParams.height
            entry.windowX = windowParams.x
            entry.windowY = windowParams.y
            configureHudDrag(entry, app)
        } catch (error: Throwable) {
            Log.w(TAG, "recording HUD window failed; restoring setup surface", error)
            entry.systemWindow = false
            entry.windowManager = null
            entry.webView.layoutParams = FrameLayout.LayoutParams(
                entry.bodyWidth,
                entry.webViewHeight,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply { topMargin = dp(app, 12) }
            entry.root.elevation = dp(app, 16).toFloat()
            runCatching {
                entry.activityRoot.addView(
                    entry.root,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
            entry.webView.evaluate(
                "window.dispatchEvent(new Event('tapswoop-recorder-start-failed'))",
            )
            return
        }
        dispatchRecordingEventLocked(entry, "tapswoop-recording-started")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createSystemHostLocked(app: Context, baseUrl: String) {
        val wm = app.getSystemService(WindowManager::class.java) ?: return
        val screenWidth = app.resources.displayMetrics.widthPixels
        // Same body width as the activity-hosted setup, so a standalone HUD
        // host lays the page out identically (no width-driven relayout).
        val bodyWidth = minOf(dp(app, 374), screenWidth - dp(app, 24))
            .coerceAtLeast(dp(app, 260))
        val compactWidth = minOf(dp(app, 214), bodyWidth)
        val webViewHeight = dp(app, FIXED_WEBVIEW_HEIGHT_DP)

        var entryRef: Host? = null

        val webView = WebView(app).apply {
            settings.configureForOverlay()
            setBackgroundColor(Color.TRANSPARENT)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isFocusable = true
            isFocusableInTouchMode = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setOnLongClickListener { true }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    Log.d(TAG, "recorder console: ${message.message()}")
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean = !request.url.toString().startsWith(baseUrl)

                override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail,
                ): Boolean {
                    Log.w(TAG, "recorder WebView renderer exited (crashed=${detail.didCrash()})")
                    val created = entryRef
                    if (created != null && created.systemWindow) {
                        // Mid-take renderer death: reload in place. ready()
                        // re-dispatches recording-started with the native
                        // clock's accumulated elapsed, so the timer (and
                        // paused state) reconciles instead of restarting.
                        created.pendingRecordingStart = true
                        view?.reload()
                    } else {
                        hide()
                    }
                    return true
                }
            }
        }

        lateinit var root: OverlayRoot
        root = OverlayRoot(
            context = app,
            bodyWidth = bodyWidth,
            topMarginPx = dp(app, 12),
            compactHeightPx = dp(app, 64),
            initialCompactWidthPx = compactWidth,
            initialExpandedHeightPx = dp(app, 200),
            onOutside = {
                host?.let { active ->
                    active.expanded = false
                    root.updateGeometry(compactWidth = null, expandedHeight = null, expanded = false)
                }
                webView.evaluate("window.dispatchEvent(new Event('tapswoop-recorder-outside'))")
            },
        ).apply {
            elevation = 0f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(
                webView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }

        val entry = Host(
            activityRoot = FrameLayout(app),
            root = root,
            webView = webView,
            baseUrl = baseUrl,
            bodyWidth = bodyWidth,
            webViewHeight = webViewHeight,
        ).apply {
            systemWindow = true
            windowManager = wm
            pendingRecordingStart = true
        }
        host = entry
        entryRef = entry
        webView.addJavascriptInterface(RecorderBridge(entry), "TapswoopRecorder")
        ensureHudStartPosition(entry, app)
        try {
            val windowParams = hudWindowParams(entry)
            wm.addView(root, windowParams)
            entry.hudLastW = windowParams.width
            entry.hudLastH = windowParams.height
            entry.windowX = windowParams.x
            entry.windowY = windowParams.y
            configureHudDrag(entry, app)
        } catch (error: Throwable) {
            Log.w(TAG, "recording HUD window failed", error)
            host = null
            runCatching { entry.webView.destroy() }
            return
        }
        webView.loadUrl("$baseUrl/recorder.html")
        val readyTimeout = object : Runnable {
            override fun run() {
                if (host !== entry || entry.ready || entry.finished.get()) return
                if (CaptureSession.isRecording() && entry.hudReadyRetries < 1) {
                    // One bounded reload: the started event re-dispatches
                    // from ready() with the native clock's elapsed/paused.
                    entry.hudReadyRetries++
                    entry.pendingRecordingStart = true
                    Log.w(TAG, "recording HUD page not ready; reloading once")
                    entry.webView.reload()
                    main.postDelayed(this, READY_TIMEOUT_MS)
                } else {
                    Log.w(TAG, "recording HUD page did not become ready")
                    hideLocked()
                }
            }
        }
        main.postDelayed(readyTimeout, READY_TIMEOUT_MS)
    }

    private fun hudWindowParams(entry: Host): WindowManager.LayoutParams {
        val context = entry.root.context
        val metrics = context.resources.displayMetrics
        // The HUD window is always the pill's own size; the controls live in
        // a separate panel window, so nothing resizes this window during a
        // take (that resize was the source of the expand jump/wiggle).
        val width = dp(context, HUD_COMPACT_WIDTH_DP)
        val height = dp(context, 64)
        val maxX = (metrics.widthPixels - width).coerceAtLeast(0)
        val maxY = (metrics.heightPixels - height).coerceAtLeast(0)
        val x = if (entry.windowX == Int.MIN_VALUE) {
            maxX / 2
        } else {
            entry.windowX.coerceIn(0, maxX)
        }
        val y = if (entry.windowY == Int.MIN_VALUE) {
            dp(context, 12)
        } else {
            entry.windowY.coerceIn(0, maxY)
        }
        return WindowManager.LayoutParams(
            // Width never changes for a take: the page viewport staying
            // constant is what keeps its width state (and the pill's
            // measured width) from feeding back into layout mid-morph.
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
    }

    /** Restores the saved HUD position (display fractions) before first show. */
    private fun ensureHudStartPosition(entry: Host, app: Context) {
        if (entry.windowX != Int.MIN_VALUE && entry.windowY != Int.MIN_VALUE) return
        val metrics = app.resources.displayMetrics
        val saved = SettingsStore(app).hudCenter() ?: return
        val width = dp(app, HUD_COMPACT_WIDTH_DP)
        val height = dp(app, 64)
        entry.windowX = (saved.first * metrics.widthPixels - width / 2f).roundToInt()
            .coerceIn(0, (metrics.widthPixels - width).coerceAtLeast(0))
        entry.windowY = (saved.second * metrics.heightPixels - height / 2f).roundToInt()
            .coerceIn(0, (metrics.heightPixels - height).coerceAtLeast(0))
    }

    /**
     * Makes the HUD's pill/header band a drag handle: dragging moves the
     * system window (position persisted as display fractions), a tap still
     * toggles the card. Slop keeps a fingertip wobble from being a drag.
     */
    private fun configureHudDrag(entry: Host, app: Context) {
        val metrics = app.resources.displayMetrics
        entry.root.configureDrag(
            enabled = true,
            zoneHeightPx = dp(app, 42),
            slopPx = 10f * metrics.density,
            onStart = {
                // Dragging the pill dismisses the controls panel; it would
                // otherwise stay anchored to the old position.
                hideHudPanel(immediate = true)
                val params = entry.root.layoutParams as? WindowManager.LayoutParams
                if (params != null) {
                    entry.dragBaseCenterX = params.x + params.width / 2f
                    entry.dragBaseY = params.y
                }
            },
            onMove = { dx, dy ->
                val wm = entry.windowManager ?: return@configureDrag
                val params = entry.root.layoutParams as? WindowManager.LayoutParams
                    ?: return@configureDrag
                // Clamp the *pill centre*, not the window edge: on touch-down
                // the window is pre-grown for the morph, so an edge clamp
                // would pin the pill near the middle of the screen.
                val pillHalf = dp(app, HUD_COMPACT_WIDTH_DP / 2) + dp(app, 6)
                val minCenter = pillHalf.toFloat()
                val maxCenter = (metrics.widthPixels - pillHalf).toFloat()
                val centerX = (entry.dragBaseCenterX + dx).coerceIn(minCenter, maxCenter)
                params.x = (centerX - params.width / 2f).roundToInt()
                val compactHeight = dp(app, 64)
                params.y = (entry.dragBaseY + dy).coerceIn(
                    0,
                    (metrics.heightPixels - compactHeight).coerceAtLeast(0),
                )
                runCatching { wm.updateViewLayout(entry.root, params) }
                entry.windowX = params.x
                entry.windowY = params.y
            },
            onEnd = { _, _ ->
                val params = entry.root.layoutParams as? WindowManager.LayoutParams
                    ?: return@configureDrag
                // The window never changes size during a take, so the drag
                // position is final as-is. Persist its centre.
                SettingsStore(app).setHudCenter(
                    (params.x + params.width / 2f) / metrics.widthPixels,
                    (params.y + params.height / 2f) / metrics.heightPixels,
                )
            },
        )
    }

    fun openAccessibilitySettings(context: Context) {
        val intent = android.content.Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun openPermissionSettings(context: Context) {
        val intent = android.content.Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            android.net.Uri.parse("package:${context.packageName}"),
        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure {
                runCatching {
                    context.startActivity(
                        android.content.Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
    }

    // ------------------------------------------------------------------ //
    // Host view
    // ------------------------------------------------------------------ //

    @SuppressLint("SetJavaScriptEnabled")
    private fun showLocked(baseUrl: String) {
        if (starting || CaptureSession.isStarting() || CaptureSession.phase != CaptureSession.Phase.IDLE) {
            return
        }
        val activity = activityRef?.get()
        val activityRoot = activityRootRef?.get()
        if (activity == null || activityRoot == null || activity.isFinishing || activity.isDestroyed) {
            fallbackToHud("The floating recorder is unavailable on this screen")
            return
        }

        val screenWidth = activityRoot.width.takeIf { it > 0 }
            ?: activity.resources.displayMetrics.widthPixels
        val bodyWidth = minOf(dp(activity, 374), screenWidth - dp(activity, 24))
            .coerceAtLeast(dp(activity, 260))
        val compactWidth = minOf(dp(activity, COMPACT_DP), bodyWidth)
            .coerceAtLeast(dp(activity, 160))
        val compactHeight = dp(activity, 64)
        val initialExpandedHeight = dp(activity, INITIAL_BODY_HEIGHT_DP)
        val webViewHeight = dp(activity, FIXED_WEBVIEW_HEIGHT_DP)
        val topMarginPx = dp(activity, 12)

        val webView = WebView(activity).apply {
            settings.configureForOverlay()
            setBackgroundColor(Color.TRANSPARENT)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isFocusable = true
            isFocusableInTouchMode = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setOnLongClickListener { true }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    Log.d(TAG, "recorder console: ${message.message()}")
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean = !request.url.toString().startsWith(baseUrl)

                override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail,
                ): Boolean {
                    Log.w(TAG, "recorder WebView renderer exited (crashed=${detail.didCrash()})")
                    fallbackToHud("The floating recorder could not load")
                    return true
                }
            }
        }

        lateinit var root: OverlayRoot
        root = OverlayRoot(
            context = activity,
            bodyWidth = bodyWidth,
            topMarginPx = topMarginPx,
            compactHeightPx = compactHeight,
            initialCompactWidthPx = compactWidth,
            initialExpandedHeightPx = initialExpandedHeight,
            onOutside = {
                host?.let { active ->
                    active.expanded = false
                    root.updateGeometry(compactWidth = null, expandedHeight = null, expanded = false)
                }
                webView.evaluate("window.dispatchEvent(new Event('tapswoop-recorder-outside'))")
            },
        ).apply {
            elevation = dp(activity, 16).toFloat()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(
                webView,
                FrameLayout.LayoutParams(
                    bodyWidth,
                    webViewHeight,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL,
                ).apply {
                    topMargin = topMarginPx
                },
            )
        }

        activityRoot.addView(
            root,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val entry = Host(
            activityRoot = activityRoot,
            root = root,
            webView = webView,
            baseUrl = baseUrl,
            bodyWidth = bodyWidth,
            webViewHeight = webViewHeight,
        )
        host = entry

        // Re-attach the camera preview with the setup when it was left on:
        // toggling on starts it, reopening the setup should show it again.
        val appContext = activity.applicationContext
        if (SettingsStore(appContext).preferredCameraEnabled() &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            CameraBubble.start(appContext)
        }

        webView.addJavascriptInterface(RecorderBridge(entry), "TapswoopRecorder")
        webView.loadUrl("$baseUrl/recorder.html")

        // A page that never reports ready would otherwise stay open silently.
        main.postDelayed({
            if (host === entry && !entry.ready) {
                Log.w(TAG, "recorder page did not become ready")
                hideLocked()
                CaptureSession.showHud()
            }
        }, READY_TIMEOUT_MS)
    }

    private fun hideLocked() {
        hideHudPanel(immediate = true)
        val current = host ?: return
        if (!current.finished.compareAndSet(false, true)) return
        host = null
        // The setup preview bubble lives with the setup; a take in progress
        // owns it through the capture service instead.
        if (!CaptureSession.isRecording()) CameraBubble.stop()
        if (current.systemWindow) {
            runCatching { current.windowManager?.removeView(current.root) }
        } else {
            runCatching { current.activityRoot.removeView(current.root) }
        }
        runCatching { current.webView.stopLoading() }
        current.root.removeAllViews()
        runCatching { current.webView.destroy() }
    }

    private fun fallbackToHud(message: String) {
        hideLocked()
        main.post {
            AppHost.applicationContext()?.let {
                Toast.makeText(it, message, Toast.LENGTH_LONG).show()
            }
            CaptureSession.showHud()
        }
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()



    // ------------------------------------------------------------------ //
    // Page bridge
    // ------------------------------------------------------------------ //

    private class RecorderBridge(private val entry: Host) {

        @JavascriptInterface
        fun ready() {
            main.post {
                if (host !== entry) return@post
                entry.ready = true
                // The pill is already at the top. This only tells the page
                // which phase it is in; there is no window travel to animate.
                // A standalone HUD host goes straight to its recording phase.
                if (entry.pendingRecordingStart) {
                    entry.pendingRecordingStart = false
                    dispatchRecordingEventLocked(entry, "tapswoop-recording-started")
                } else {
                    entry.webView.evaluateJavascript(
                        "window.dispatchEvent(new Event('tapswoop-recorder-arrived'))",
                        null,
                    )
                }
            }
        }

        @JavascriptInterface
        fun prepare(expandedHeightCss: Double) {
            main.post {
                if (host !== entry) return@post
                val context = entry.root.context
                val density = context.resources.displayMetrics.density
                if (expandedHeightCss > 0.0) {
                    val height = (expandedHeightCss * density).roundToInt()
                        .coerceIn(dp(context, 64), entry.webViewHeight)
                    entry.root.updateGeometry(compactWidth = null, expandedHeight = height, expanded = entry.expanded)
                }
            }
        }

        @JavascriptInterface
        fun resize(heightCss: Double, pillCss: Double, expanded: Boolean) {
            main.post {
                if (host !== entry) return@post
                val context = entry.root.context
                val density = context.resources.displayMetrics.density
                val newHeight = if (expanded && heightCss > 0.0) {
                    (heightCss * density).roundToInt().coerceIn(dp(context, 64), entry.webViewHeight)
                } else {
                    null
                }
                val newCompact = if (!expanded && pillCss > 0.0) {
                    ((pillCss + 24.0) * density).roundToInt().coerceIn(dp(context, 160), entry.bodyWidth)
                } else {
                    null
                }
                entry.expanded = expanded
                entry.root.updateGeometry(compactWidth = newCompact, expandedHeight = newHeight, expanded = expanded)
            }
        }

        @JavascriptInterface
        fun tapFocusStatus(): String {
            val status = TelemetryClient.status(entry.root.context.applicationContext)
            return JSONObject().apply {
                put("success", true)
                put("trusted", status.enabled && status.connected)
                put("enabled", status.enabled)
                put("connected", status.connected)
                put("prompted", false)
            }.toString()
        }

        @JavascriptInterface
        fun openTapFocusSettings() {
            main.post {
                openAccessibilitySettings(entry.root.context.applicationContext)
            }
        }

        @JavascriptInterface
        fun microphone(): Boolean =
            SettingsStore(entry.root.context).preferredMicrophoneEnabled(defaultValue = true)

        @JavascriptInterface
        fun setMicrophone(enabled: Boolean) {
            SettingsStore(entry.root.context)
                .mergeRecordingPreference(SettingsStore.KEY_MICROPHONE_ENABLED, enabled)
        }

        @JavascriptInterface
        fun camera(): Boolean {
            val context = entry.root.context
            return SettingsStore(context).preferredCameraEnabled() &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        }

        @JavascriptInterface
        fun setCamera(enabled: Boolean) {
            main.post {
                val context = entry.root.context.applicationContext
                val store = SettingsStore(context)
                if (!enabled) {
                    store.mergeRecordingPreference(SettingsStore.KEY_CAMERA_ENABLED, false)
                    CameraBubble.stop()
                    return@post
                }
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    store.mergeRecordingPreference(SettingsStore.KEY_CAMERA_ENABLED, true)
                    CameraBubble.start(context)
                    return@post
                }
                val request = CaptureSession.requestCameraPermissionNow()
                if (request == null) {
                    store.mergeRecordingPreference(SettingsStore.KEY_CAMERA_ENABLED, false)
                    return@post
                }
                request.whenComplete { granted, _ ->
                    main.post {
                        if (granted == true) {
                            store.mergeRecordingPreference(
                                SettingsStore.KEY_CAMERA_ENABLED,
                                true,
                            )
                            CameraBubble.start(context)
                        } else {
                            store.mergeRecordingPreference(
                                SettingsStore.KEY_CAMERA_ENABLED,
                                false,
                            )
                        }
                    }
                }
            }
        }

        @JavascriptInterface
        fun cameraShape(): String =
            SettingsStore(entry.root.context).preferredCameraShape()

        @JavascriptInterface
        fun setCameraShape(shape: String) {
            main.post {
                CameraBubble.setShape(
                    entry.root.context,
                    CameraBubble.Shape.fromName(shape),
                )
            }
        }

        @JavascriptInterface
        fun start(microphone: Boolean) {
            main.post { startRecording(entry, microphone) }
        }

        @JavascriptInterface
        fun close() {
            main.post { hideLocked() }
        }

        @JavascriptInterface
        fun hudPause() {
            if (host !== entry || entry.finished.get()) return
            if (!hudToggleBusy.compareAndSet(false, true)) return
            hudPauseExecutor.execute {
                try {
                    if (host === entry && !entry.finished.get()) CaptureSession.pause()
                } finally {
                    hudToggleBusy.set(false)
                }
            }
        }

        @JavascriptInterface
        fun hudResume() {
            if (host !== entry || entry.finished.get()) return
            if (!hudToggleBusy.compareAndSet(false, true)) return
            hudPauseExecutor.execute {
                try {
                    if (host === entry && !entry.finished.get()) CaptureSession.resume()
                } finally {
                    hudToggleBusy.set(false)
                }
            }
        }

        @JavascriptInterface
        fun hudStop() {
            main.post {
                if (host === entry && !entry.finished.get()) CaptureSession.onStopFromTray()
            }
        }

        @JavascriptInterface
        fun hudHide() {
            main.post {
                if (host !== entry) return@post
                hudDismissedForTake = true
                hideLocked()
            }
        }

        @JavascriptInterface
        fun hudPanel() {
            if (host === entry) toggleHudPanel()
        }

        private fun startRecording(entry: Host, microphone: Boolean) {
            if (host !== entry || starting) return
            val context = entry.root.context.applicationContext
            starting = true
            SettingsStore(context).mergeRecordingPreference(SettingsStore.KEY_MICROPHONE_ENABLED, microphone)
            CaptureSession.markOverlayTake()
            CaptureSession.bringAppToFront()
            // The host stays alive across the consent gap: on success the
            // capture service moves it into a system window in its recording
            // phase; on failure it is told to return to the setup phase.
            val runnable = object : Runnable {
                override fun run() {
                    if (pendingStartRunnable !== this) return
                    pendingStartRunnable = null
                    val request = try {
                        CaptureSession.start(context, microphone)
                    } catch (error: Throwable) {
                        starting = false
                        CaptureSession.clearOverlayTake()
                        entry.webView.evaluate(
                            "window.dispatchEvent(new Event('tapswoop-recorder-start-failed'))",
                        )
                        Toast.makeText(
                            context,
                            error.message ?: "Could not start the recording",
                            Toast.LENGTH_LONG,
                        ).show()
                        if (isActivityForeground()) show(context, entry.baseUrl)
                        return
                    }
                    request.whenComplete { result, error ->
                        val success = error == null && result?.optBoolean("success", false) == true
                        if (success) {
                            starting = false
                            return@whenComplete
                        }
                        CaptureSession.clearOverlayTake()
                        val canceled = result?.optBoolean("canceled", false) == true
                        main.post {
                            starting = false
                            entry.webView.evaluate(
                                "window.dispatchEvent(new Event('tapswoop-recorder-start-failed'))",
                            )
                            if (!canceled && result?.optBoolean("userNotified") != true) {
                                Toast.makeText(
                                    context,
                                    result?.optString("error").orEmpty()
                                        .ifBlank { error?.message ?: "Could not start the recording" },
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                            if (isActivityForeground()) show(context, entry.baseUrl)
                        }
                    }
                }
            }
            pendingStartRunnable = runnable
            main.postDelayed(runnable, START_DELAY_MS)
        }
    }
}

/**
 * Full-bounds transparent overlay container inside the activity root.
 *
 * While compact, only touches within the centered pill bounds are delivered to
 * the overlay [WebView]; taps anywhere else pass straight through to the app
 * underneath. While expanded, touches inside the card go to its controls, and
 * touches outside fold the card while still reaching the app underneath.
 */
private class OverlayRoot(
    context: Context,
    var bodyWidth: Int,
    private val topMarginPx: Int,
    private val compactHeightPx: Int,
    initialCompactWidthPx: Int,
    initialExpandedHeightPx: Int,
    private val onOutside: () -> Unit,
) : FrameLayout(context) {

    private var compactWidthPx = initialCompactWidthPx

    /** Current compact pill width in px (system-window sizing for the HUD). */
    val compactWidthPxValue: Int get() = compactWidthPx
    private var expandedHeightPx = initialExpandedHeightPx
    private var expandedState = false
    private var forwardingTouch = false

    // Window dragging (system HUD only): grab the pill/header band and move.
    private var dragEnabled = false
    private var dragZoneHeightPx = 0f
    private var dragSlopPx = 0f
    private var dragStartListener: (() -> Unit)? = null
    private var dragMoveListener: ((Int, Int) -> Unit)? = null
    private var dragEndListener: ((Int, Int) -> Unit)? = null
    private var trackingDrag = false
    private var dragging = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var pendingDragDx = 0
    private var pendingDragDy = 0
    private var dragMovePosted = false

    // One window move per animation frame: coalescing touch moves keeps the
    // overlay's surface from being repositioned several times per vsync,
    // which is what makes a dragged overlay look jittery.
    private val dragFrameRunnable = Runnable {
        dragMovePosted = false
        if (dragging) dragMoveListener?.invoke(pendingDragDx, pendingDragDy)
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun updateGeometry(
        compactWidth: Int?,
        expandedHeight: Int?,
        expanded: Boolean,
        contentWidth: Int? = null,
    ) {
        if (compactWidth != null) compactWidthPx = compactWidth
        if (expandedHeight != null) expandedHeightPx = expandedHeight
        if (contentWidth != null) bodyWidth = contentWidth
        expandedState = expanded
    }

    fun configureDrag(
        enabled: Boolean,
        zoneHeightPx: Int,
        slopPx: Float,
        onStart: () -> Unit,
        onMove: (Int, Int) -> Unit,
        onEnd: (Int, Int) -> Unit,
    ) {
        dragEnabled = enabled
        dragZoneHeightPx = zoneHeightPx.toFloat()
        dragSlopPx = slopPx
        dragStartListener = onStart
        dragMoveListener = onMove
        dragEndListener = onEnd
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val viewLeft = (width - bodyWidth) / 2f
                val viewTop = topMarginPx.toFloat()
                val inside = if (expandedState) {
                    event.x >= viewLeft && event.x <= viewLeft + bodyWidth &&
                        event.y >= viewTop && event.y <= viewTop + expandedHeightPx
                } else {
                    val half = compactWidthPx / 2f
                    val centerX = width / 2f
                    event.x >= centerX - half && event.x <= centerX + half &&
                        event.y >= viewTop && event.y <= viewTop + compactHeightPx
                }
                if (!inside) {
                    forwardingTouch = false
                    if (expandedState) {
                        onOutside()
                    }
                    return false
                }
                forwardingTouch = true
                trackingDrag = false
                dragging = false
                if (dragEnabled) {
                    // The pill/header band is the grab handle: dragging moves
                    // the whole overlay window; a tap still toggles the card.
                    val inBand = event.y >= topMarginPx &&
                        event.y <= topMarginPx + dragZoneHeightPx
                    val inCard = !expandedState ||
                        (event.x >= viewLeft && event.x <= viewLeft + bodyWidth)
                    if (inBand && inCard) {
                        trackingDrag = true
                        downRawX = event.rawX
                        downRawY = event.rawY
                    }
                }
                return super.dispatchTouchEvent(event)
            }

            MotionEvent.ACTION_MOVE -> {
                if (trackingDrag) {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && kotlin.math.hypot(dx, dy) >= dragSlopPx) {
                        dragging = true
                        dragStartListener?.invoke()
                        // Cancel the WebView gesture: after a drag the pill
                        // must not also register a tap.
                        val cancel = MotionEvent.obtain(event)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                    if (dragging) {
                        pendingDragDx = dx.roundToInt()
                        pendingDragDy = dy.roundToInt()
                        if (!dragMovePosted) {
                            dragMovePosted = true
                            postOnAnimation(dragFrameRunnable)
                        }
                        return true
                    }
                }
                if (!forwardingTouch) return false
                return super.dispatchTouchEvent(event)
            }

            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    removeCallbacks(dragFrameRunnable)
                    dragMovePosted = false
                    dragMoveListener?.invoke(dx.roundToInt(), dy.roundToInt())
                    dragging = false
                    trackingDrag = false
                    forwardingTouch = false
                    dragEndListener?.invoke(dx.roundToInt(), dy.roundToInt())
                    return true
                }
                trackingDrag = false
                if (!forwardingTouch) return false
                forwardingTouch = false
                return super.dispatchTouchEvent(event)
            }

            MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    removeCallbacks(dragFrameRunnable)
                    dragMovePosted = false
                    dragMoveListener?.invoke(dx.roundToInt(), dy.roundToInt())
                    dragging = false
                    trackingDrag = false
                    forwardingTouch = false
                    dragEndListener?.invoke(dx.roundToInt(), dy.roundToInt())
                    return true
                }
                trackingDrag = false
                if (!forwardingTouch) return false
                forwardingTouch = false
                return super.dispatchTouchEvent(event)
            }

            else -> {
                if (!forwardingTouch) return false
                return super.dispatchTouchEvent(event)
            }
        }
    }
}

private fun WebSettings.configureForOverlay() {
    javaScriptEnabled = true
    domStorageEnabled = false
    allowFileAccess = false
    allowContentAccess = false
    setSupportZoom(false)
    builtInZoomControls = false
    displayZoomControls = false
    mediaPlaybackRequiresUserGesture = true
    cacheMode = WebSettings.LOAD_NO_CACHE
    userAgentString = "$userAgentString TapSwoopRecorder"
}

private fun WebView.evaluate(script: String) {
    runCatching { evaluateJavascript(script, null) }
}
