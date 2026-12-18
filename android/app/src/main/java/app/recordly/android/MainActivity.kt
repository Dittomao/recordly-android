package app.recordly.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture

/**
 * Single-activity host for the Recordly renderer.
 *
 * There is deliberately no Compose and no second activity: the entire UI is the
 * upstream web app, and everything native exists to serve it. Startup order is
 * load-bearing:
 *
 *   1. [AppHost] installs the renderer from assets onto disk (Range needs a
 *      real file) and starts the loopback server — once per process
 *   2. attach the JS interface
 *   3. load the app
 *
 * The bridge object must be attached before `loadUrl`, because the shim is
 * inlined in the document head and snapshots `window.__recordlyNative` while
 * parsing.
 */
class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var root: FrameLayout
    private lateinit var overlayHost: FrameLayout
    private lateinit var rendererBack: OnBackPressedCallback
    private var atHomeRoot = false
    private var webViewPaused = false

    // On an unobstructed Home screen the system must own the entire gesture
    // (including the preview of the launcher or the previous activity).
    internal fun updateBackOwner(homeRoot: Boolean = atHomeRoot) {
        atHomeRoot = homeRoot
        if (::rendererBack.isInitialized && !isDestroyed) {
            rendererBack.isEnabled = !homeRoot || SileoOverlay.isShowing() || webView.canGoBack()
        }
    }
    private val settingsStore by lazy { SettingsStore(this) }
    private val chromeThemeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == SettingsStore.PREF_THEME) runOnUiThread { applyWindowChrome() }
    }
    private var safeInsetTopDp = 0f
    private var safeInsetRightDp = 0f
    private var safeInsetBottomDp = 0f
    private var safeInsetLeftDp = 0f
    private var bridge: NativeBridge? = null

    /** This instance's capture hooks, so onDestroy only detaches its own. */
    private var captureHooks: CaptureSession.Hooks? = null

    /**
     * While an export is active the renderer must stay IMPORTANT and NOT
     * waived when backgrounded, or Android may freeze/kill it mid-render.
     * [ExportForegroundService] is the source of truth (stream sessions +
     * the renderer's setExportActive); this only mirrors it onto the policy.
     */
    @Volatile
    private var exportActive = false

    /**
     * Renderer-driven playback keep-alive (see `NativeBridge.setPlaybackActive`):
     * held only while the editor reports active playback, so an idle Home or
     * a paused editor still respects the OS screen timeout.
     */
    @Volatile
    private var playbackActive = false

    private val exportActiveListener: (Boolean) -> Unit = { active ->
        exportActive = active
        runOnUiThread {
            if (!isDestroyed) {
                applyExportRendererPriority(active)
                updateKeepScreenOn()
            }
        }
    }

    private fun applyExportRendererPriority(active: Boolean) {
        if (!::webView.isInitialized || isDestroyed) return
        webView.setRendererPriorityPolicy(
            WebView.RENDERER_PRIORITY_IMPORTANT,
            !active,
        )
    }

    /**
     * Scoped keep-screen-on: the flag is held only while an export or an
     * active playback is running, never permanently from `onCreate`, so the
     * OS timeout governs idle screens. UI-thread only (window flags).
     */
    private fun updateKeepScreenOn() {
        if (isDestroyed || isFinishing) return
        if (exportActive || playbackActive) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** Bridge entry point (via `NativeBridge.setPlaybackActive`). */
    fun setPlaybackActive(active: Boolean) {
        playbackActive = active
        runOnUiThread { updateKeepScreenOn() }
    }

    /** Origin of the installed renderer; every surface is a path under it. */
    private var baseUrl = ""

    /**
     * Which surface the WebView is showing.
     *
     * Switching surfaces is a reload, so it must not be done speculatively: the
     * dashboard asks for the editor it is already in, and reloading would throw
     * away whatever the user had open.
     */
    @Volatile
    private var surface = SURFACE_EDITOR

    /**
     * Activity results come back here rather than at the call site because the
     * dialogs are started from the bridge's worker threads, minutes apart from
     * where the answer is consumed. Registered as fields so they survive
     * activity recreation (an orientation change during the consent dialog).
     */
    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            CaptureSession.onConsentResult(result.resultCode, result.data)
        }

    private val permissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            CaptureSession.onPermissionsResult(granted)
        }

    /**
     * One microphone prompt at a time, shared with the onboarding setup.
     * Capture asks through its own launcher; this exists so the page can show
     * the real grant before the user starts a take.
     */
    private var microphoneRequest: CompletableFuture<Boolean>? = null
    private val microphoneLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            microphoneRequest?.complete(granted)
            microphoneRequest = null
        }

    /** Camera counterpart for the bubble toggle in the recorder setup. */
    private var cameraRequest: CompletableFuture<Boolean>? = null
    private val cameraLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            cameraRequest?.complete(granted)
            cameraRequest = null
        }

    private val documentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            DocumentPicker.onResult(applicationContext, result.resultCode, result.data)
        }

    /**
     * Mail compose handed off by the feedback bridge. The result decides
     * whether the dialog may claim success: the mail app returns OK only
     * after its own Send, and CANCELED when the user backs out instead.
     */
    private var mailResultCallback: ((Int) -> Unit)? = null
    private val mailLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = mailResultCallback
            mailResultCallback = null
            callback?.invoke(result.resultCode)
        }

    fun launchMailIntent(intent: Intent, onResult: (Int) -> Unit) {
        mailResultCallback = onResult
        mailLauncher.launch(intent)
    }

    /**
     * The page's own `<input type="file">` (image and video wallpapers).
     *
     * `WebChromeClient.onShowFileChooser` is the only way a WebView can open a
     * picker for it. Without an override the input silently does nothing, which
     * is what it looked like before this was added.
     */
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = fileChooserCallback
            fileChooserCallback = null
            if (callback == null) return@registerForActivityResult
            val data = result.data
            if (result.resultCode != RESULT_OK || data == null) {
                callback.onReceiveValue(null)
                return@registerForActivityResult
            }
            val uris = ArrayList<Uri>()
            data.data?.let { uris.add(it) }
            data.clipData?.let { clip ->
                for (index in 0 until clip.itemCount) uris.add(clip.getItemAt(index).uri)
            }
            callback.onReceiveValue(uris.toTypedArray().takeIf { it.isNotEmpty() })
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        // No permanent FLAG_KEEP_SCREEN_ON here: it is scoped to active work
        // (export / reported playback) by updateKeepScreenOn(), so an idle
        // Home or paused editor respects the OS screen timeout.

        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        webView = WebView(this).apply {
            settings.configureForApp()
            webChromeClient = consoleClient()
            webViewClient = navigationClient()
            // Keep the renderer IMPORTANT while visible, but waive that pin when
            // backgrounded so an 8 GB device does not thrash zRAM holding an
            // idle editor WebView above foreground apps. Overlay takes finalize
            // natively; fallback HUD takes wake the WebView on stop if alive,
            // and fall back natively if the OS reclaimed it. An active export
            // un-waives the pin via exportActiveListener below.
            setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)
        }

        // True edge-to-edge: WebView fills 100% of the physical display so the
        // web surface, light/dark themes, dimmed sheets, and full-screen Liquid
        // Glass sweep animations paint cleanly behind the transparent status
        // bar, camera cutout, and gesture navigation bar. System bar insets are
        // forwarded as CSS custom properties (`--cut-safe-*`) so controls stay
        // in the safe area without shrinking the WebView. Only an open soft
        // keyboard (IME) shrinks the WebView bottom. Sileo's setup overlay sits
        // inside a separate padded `overlayHost` so its top pill stays below
        // the status bar.
        overlayHost = FrameLayout(this)
        root = FrameLayout(this).apply {
            addView(
                webView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                overlayHost,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            overlayHost.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            val imeBottom = if (insets.isVisible(WindowInsetsCompat.Type.ime())) ime.bottom else 0
            val lp = webView.layoutParams as FrameLayout.LayoutParams
            if (lp.bottomMargin != imeBottom) {
                lp.bottomMargin = imeBottom
                webView.layoutParams = lp
            }
            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            safeInsetTopDp = bars.top / density
            safeInsetRightDp = bars.right / density
            safeInsetBottomDp = if (imeBottom > 0) 0f else bars.bottom / density
            safeInsetLeftDp = bars.left / density
            applyWebSafeAreaInsets()
            insets
        }
        ViewCompat.requestApplyInsets(root)
        setContentView(root)
        settingsStore.registerListener(chromeThemeListener)
        applyWindowChrome()

        rendererBack = object : OnBackPressedCallback(true) {
            private var previewing = false
            private var pendingProgress: Float? = null
            private val sendProgress = Runnable {
                val progress = pendingProgress ?: return@Runnable
                pendingProgress = null
                webView.evaluateJavascript("window.__recordlyBackPreview?.progress($progress)", null)
            }

            override fun handleOnBackStarted(backEvent: BackEventCompat) {
                previewing = !SileoOverlay.isShowing()
                if (previewing) {
                    val direction = if (backEvent.swipeEdge == BackEventCompat.EDGE_RIGHT) -1 else 1
                    webView.evaluateJavascript("window.__recordlyBackPreview?.start($direction)", null)
                }
            }

            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                if (!previewing) return
                if (pendingProgress == null) webView.postOnAnimation(sendProgress)
                pendingProgress = backEvent.progress.coerceIn(0f, 1f)
            }

            private fun endPreview() {
                webView.removeCallbacks(sendProgress)
                pendingProgress = null
                previewing = false
            }

            override fun handleOnBackCancelled() {
                if (!previewing) return
                endPreview()
                webView.evaluateJavascript("window.__recordlyBackPreview?.cancel()", null)
            }

            override fun handleOnBackPressed() {
                if (SileoOverlay.handleBack()) {
                    handleOnBackCancelled()
                    return
                }
                endPreview()
                // Hand Back to the renderer: close the top overlay or settings
                // sheet, or move from the editor to Home. Only Home with nothing
                // open falls through to the system and leaves the app.
                webView.evaluateJavascript(
                    "Boolean(window.__recordlyDismissCutRoomOverlay?.())",
                ) { handled ->
                    if (handled == "true" || isFinishing || isDestroyed) return@evaluateJavascript
                    if (webView.canGoBack()) webView.goBack() else finish()
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, rendererBack)
        ExportForegroundService.addActiveListener(exportActiveListener)

        attachCaptureHooks()
        SileoOverlay.attach(this, overlayHost)
        DocumentPicker.attach(this) { intent ->
            runOnUiThread {
                try {
                    documentLauncher.launch(intent)
                } catch (error: Exception) {
                    DocumentPicker.onLaunchError(error.message ?: "Could not open the file picker")
                }
            }
        }

        Thread({
            try {
                val host = AppHost.ensure(this)
                runOnUiThread { attachBridge(host.baseUrl, host.media, host.rendererRoot, host.token) }
            } catch (error: Throwable) {
                Log.e(TAG, "startup failed", error)
                runOnUiThread { showFatal(error) }
            }
        }, "recordly-startup").start()
    }

    override fun onDestroy() {
        ExportForegroundService.removeActiveListener(exportActiveListener)
        settingsStore.unregisterListener(chromeThemeListener)
        microphoneRequest?.complete(false)
        microphoneRequest = null
        cameraRequest?.complete(false)
        cameraRequest = null
        // An uncancelled callback leaves the page's input permanently busy.
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = null
        mailResultCallback?.invoke(RESULT_CANCELED)
        mailResultCallback = null
        CaptureSession.detach(captureHooks)
        SileoOverlay.detach(this)
        DocumentPicker.detach(this)
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        // The loopback server is owned by [AppHost] and outlives individual
        // activity instances on purpose; it is freed with the process.
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyWindowChrome()
        // Re-clamp the floating overlays against the new display bounds and
        // safe insets. Their own application-context callbacks cover the
        // common case (this activity is portrait-locked, so a device
        // rotation mid-take never reaches here); this call is idempotent.
        CameraBubble.refreshForDisplayChange()
        SileoOverlay.refreshForDisplayChange()
    }

    private fun pauseWebViewForBackground() {
        if (!::webView.isInitialized || isDestroyed || webViewPaused) return
        webViewPaused = true
        webView.onPause()
    }

    private fun resumeWebView() {
        if (!::webView.isInitialized || isDestroyed || !webViewPaused) return
        webViewPaused = false
        webView.onResume()
    }

    override fun onResume() {
        super.onResume()
        resumeWebView()
        // Re-assert the export hold in case the state changed while paused.
        exportActive = ExportForegroundService.isActive()
        applyExportRendererPriority(exportActive)
        updateKeepScreenOn()
        applyWindowChrome()
        // Revoking "Display over other apps" from system settings removes the
        // window on some builds and leaves our state pointing at it on others.
        SileoOverlay.hideIfPermissionMissing(this)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyWindowChrome()
    }

    override fun onStop() {
        super.onStop()
        // The setup is a pre-recording surface, not a persistent widget: it
        // appears only from Home's New recording and must not follow the user
        // out of TapSwoop or greet them on the next launch. A live capture is
        // owned by the foreground service and keeps its notification.
        if (CaptureSession.isRecording()) {
            pauseWebViewForBackground()
        } else {
            SileoOverlay.hide()
        }
    }

    /** Prompt for the microphone from the activity that can show the dialog. */
    private fun requestMicrophoneAccess(): CompletableFuture<Boolean> {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            return CompletableFuture.completedFuture(true)
        }
        microphoneRequest?.let { return it }
        val result = CompletableFuture<Boolean>()
        microphoneRequest = result
        try {
            microphoneLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } catch (error: Exception) {
            microphoneRequest = null
            result.completeExceptionally(error)
        }
        return result
    }

    /** Prompt for the camera from the activity that can show the dialog. */
    private fun requestCameraAccess(): CompletableFuture<Boolean> {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            return CompletableFuture.completedFuture(true)
        }
        cameraRequest?.let { return it }
        val result = CompletableFuture<Boolean>()
        cameraRequest = result
        try {
            cameraLauncher.launch(Manifest.permission.CAMERA)
        } catch (error: Exception) {
            cameraRequest = null
            result.completeExceptionally(error)
        }
        return result
    }

    /** Keep system bars transparent and flip their icon/pill contrast with the active theme. */
    @Suppress("DEPRECATION")
    private fun applyWindowChrome() {
        val light = when (settingsStore.get(SettingsStore.PREF_THEME)) {
            "light" -> true
            "dark" -> false
            else -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK !=
                Configuration.UI_MODE_NIGHT_YES
        }
        val ground = getColor(if (light) R.color.cut_room_light_ground else R.color.cut_room_dark_ground)
        root.setBackgroundColor(ground)
        webView.setBackgroundColor(ground)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    private fun applyWebSafeAreaInsets() {
        if (!::webView.isInitialized) return
        val js = String.format(
            java.util.Locale.US,
            "(function(s){s.setProperty('--cut-safe-top','%.2fpx');s.setProperty('--cut-safe-right','%.2fpx');s.setProperty('--cut-safe-bottom','%.2fpx');s.setProperty('--cut-safe-left','%.2fpx');})(document.documentElement.style);",
            safeInsetTopDp,
            safeInsetRightDp,
            safeInsetBottomDp,
            safeInsetLeftDp,
        )
        postJs(js)
    }

    // ------------------------------------------------------------------ //
    // Capture integration
    // ------------------------------------------------------------------ //

    private fun attachCaptureHooks() {
        val hooks =
            CaptureSession.Hooks(
                requestPermissions = { permissions -> permissionsLauncher.launch(permissions) },
                requestProjection = {
                    val manager = getSystemService(MediaProjectionManager::class.java)
                    // Prefer a full-display request so users cannot
                    // accidentally choose single-app capture, which excludes
                    // system UI. Android still enforces its capture protections.
                    val intent =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            runCatching {
                                manager.createScreenCaptureIntent(
                                    MediaProjectionConfig.createConfigForDefaultDisplay()
                                )
                            }.getOrElse { manager.createScreenCaptureIntent() }
                        } else {
                            manager.createScreenCaptureIntent()
                        }
                    projectionLauncher.launch(intent)
                },
                showHud = { navigateTo(SURFACE_HUD) },
                showEditor = { navigateTo(SURFACE_EDITOR) },
                // Both fire from the capture service, whose stop path runs on
                // its own thread; window flags and task ordering are main-thread
                // work.
                onRecordingStarted = { runOnUiThread { enterRecordingChrome() } },
                onRecordingStopped = {
                    runOnUiThread {
                        SileoOverlay.hide()
                        resumeWebView()
                        exitRecordingChrome()
                        returnToForeground()
                        // A native fallback stop (notification/HUD Stop with a
                        // paused or absent page) queues the finished take as
                        // recoverable. Adopt it here, in the already-running
                        // activity, instead of leaving it for the next cold
                        // start — claim-guarded so the JS stop path and the
                        // finished hook below cannot adopt it twice.
                        CaptureSession.peekRecoverable()?.let { adoptRecoveredRecording(it) }
                    }
                },
                onRecordingFinished = { file ->
                    runOnUiThread {
                        SileoOverlay.hide()
                        resumeWebView()
                        adoptRecoveredRecording(file)
                    }
                },
                bringAppToFront = { runOnUiThread { returnToForeground() } },
                requestCameraPermission = ::requestCameraAccess,
                wakeRenderer = { runOnUiThread { resumeWebView() } },
            )
        captureHooks = hooks
        CaptureSession.attach(hooks)
    }

    /**
     * The single adoption path for a take that finished with no renderer to
     * hand it to (native fallback stop, overlay stop, delivery before a new
     * take). [CaptureSession.claimRecoverable] makes it exactly-once: the
     * onRecordingStopped adoption and the onRecordingFinished delivery race
     * through here, the loser stands down, and a late JS stop is told the
     * take was already adopted. With no live activity/bridge the file stays
     * queued for launch recovery instead of being dropped.
     */
    private fun adoptRecoveredRecording(file: File) {
        if (isFinishing || isDestroyed) {
            Log.w(TAG, "recording finished after the activity was destroyed")
            CaptureSession.retainRecoverable(file)
            return
        }
        val current = bridge
        if (current == null) {
            Log.w(TAG, "recording finished without a bridge; leaving it for recovery")
            CaptureSession.retainRecoverable(file)
            return
        }
        if (!CaptureSession.claimRecoverable(file)) {
            Log.i(TAG, "recording already adopted; skipping duplicate handoff: ${file.name}")
            return
        }
        current.adoptRecording(file)
        // The Home lives inside the editor surface, so setting the same
        // surface is a no-op. Reload explicitly so the editor hydrates
        // from the adopted recording.
        surface = SURFACE_EDITOR
        webView.post {
            if (!isDestroyed) webView.loadUrl(surfaceUrl(SURFACE_EDITOR, "editor"))
        }
    }

    /**
     * Records start with Recordly *as* the app being recorded, and whatever is
     * on screen when the take ends is what the user sees next.
     *
     * `FLAG_SECURE` is the only way to keep our own surface out of the capture:
     * a secure window is omitted from MediaProjection output, so returning to
     * Recordly mid-recording leaves a black span instead of a recording of the
     * recorder. Moving the task back keeps the first frame of the recording from
     * being our own UI.
     */
    private fun enterRecordingChrome() {
        if (hudCaptureProtectionEnabled()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        // `false`, not `true`: the non-root flag makes the call a no-op when
        // Recordly is the root of its task, which is the normal cold-start
        // case. The recorder then stays on screen and records itself.
        moveTaskToBack(false)
    }

    /**
     * The dashboard's "Hide recording controls from captured video" setting,
     * default true. Only an explicit `false` — the "record my own app" mode —
     * lets our UI be captured.
     */
    private fun hudCaptureProtectionEnabled(): Boolean =
        (SettingsStore(this).get(SettingsStore.PREF_HUD_CAPTURE_PROTECTION) as? Boolean) ?: true

    private fun exitRecordingChrome() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    /**
     * Brings Recordly back after a take ends.
     *
     * The recording was started from this app and then backgrounded, so ending
     * it is the user saying they are done — the editor should be in front of
     * them, as it is on desktop. A background *activity start* is refused on
     * Android 10+, but reordering our own task is allowed, which is what this
     * uses. If even that is refused, the "Recording saved" notification is the
     * way back.
     */
    @Suppress("DEPRECATION")
    private fun returnToForeground() {
        val task = taskId
        if (task <= 0) return
        runCatching {
            (getSystemService(android.app.ActivityManager::class.java))
                ?.moveTaskToFront(task, android.app.ActivityManager.MOVE_TASK_NO_USER_ACTION)
        }.onFailure { Log.i(TAG, "cannot bring the task forward: ${it.message}") }
    }

    /**
     * Reloads the single WebView into one of the renderer's surfaces.
     *
     * Electron gives the recorder a window of its own
     * (`?windowType=hud-overlay`) plus the editor window. Android has one
     * WebView, so switching surfaces is a reload — and the reload is what the
     * post-recording handoff needs anyway: the editor hydrates from the current
     * video path on mount (`useInitialEditorSource`).
     */
    private fun navigateTo(target: String) {
        if (baseUrl.isEmpty()) {
            Log.w(TAG, "navigation before the renderer is ready: $target")
            return
        }
        if (target == surface) return
        surface = target
        // Returning to the editor surface is a recording handoff (the HUD
        // was showing), never a fresh launch: hydrate the take.
        val startupView = if (target == SURFACE_EDITOR) "editor" else null
        webView.post { webView.loadUrl(surfaceUrl(target, startupView)) }
    }

    /**
     * One of the renderer's surfaces.
     *
     * `onboardingPreview=0` matters because the renderer is built as a
     * development build (see `recordly-upstream/vite.android.config.mjs`), and that build
     * otherwise opens the onboarding preview tour on every surface.
     *
     * [startupView] tells the editor surface whether this load is a fresh
     * launch (home: the dashboard, projects open explicitly) or a
     * recording handoff (editor: hydrate the new take). It defaults to
     * none — the document then falls back to its other signals — so each
     * load site states its intent instead of inheriting whatever the last
     * project was.
     */
    private fun surfaceUrl(target: String, startupView: String? = null): String {
        val base = String.format(
            java.util.Locale.US,
            "%s/?windowType=%s&onboardingPreview=0&safeTop=%.2f&safeRight=%.2f&safeBottom=%.2f&safeLeft=%.2f",
            baseUrl,
            target,
            safeInsetTopDp,
            safeInsetRightDp,
            safeInsetBottomDp,
            safeInsetLeftDp,
        )
        return if (startupView.isNullOrEmpty()) base else "$base&startupView=$startupView"
    }

    // ------------------------------------------------------------------ //
    // Bridge wiring
    // ------------------------------------------------------------------ //

    private fun attachBridge(
        baseUrl: String,
        registry: MediaRegistry,
        assetRoot: File,
        token: String,
    ) {
        this.baseUrl = baseUrl
        val host = NativeBridge(
            context = this,
            baseUrl = { baseUrl },
            media = registry,
            assetRoot = assetRoot,
            onResolve = { id, payloadJson ->
                postJs(
                    "window.__recordlyNativeResolve(" +
                        JSONObject.quote(id) + "," + JSONObject.quote(payloadJson) + ")",
                )
            },
            onReject = { id, message ->
                postJs(
                    "window.__recordlyNativeReject(" +
                        JSONObject.quote(id) + "," + JSONObject.quote(message) + ")",
                )
            },
            onEmit = { channel, payloadJson ->
                postJs(
                    "window.__recordlyNativeEmit(" +
                        JSONObject.quote(channel) + "," + JSONObject.quote(payloadJson) + ")",
                )
            },
            tokenProvider = { token },
            requestMicrophonePermission = ::requestMicrophoneAccess,
        )
        bridge = host
        // The capture service outlives page reloads, so it reaches the page
        // through whichever bridge is current.
        CaptureSession.emitter = { channel, payload -> host.emit(channel, payload) }
        // Bind before loadUrl: the interface must exist while the document is
        // being parsed, and the shell snapshots it in the head.
        webView.addJavascriptInterface(host, HOST_NAME)
        // A take finalized by the native fallback has nobody to open it. Doing
        // that here, before the first load, means the editor hydrates into the
        // recording exactly as it would after a normal stop. Without an
        // orphan this is a fresh launch: land on Home (the dashboard inside
        // the editor surface) instead of resuming the last project.
        var adoptedOrphan = false
        CaptureSession.takeRecoverable()?.let { orphan ->
            adoptedOrphan = true
            Log.i(TAG, "adopting a recording that finished without the renderer: ${orphan.name}")
            host.adoptRecording(orphan)
        }
        webView.loadUrl(surfaceUrl(SURFACE_EDITOR, if (adoptedOrphan) "editor" else "home"))
    }

    private fun postJs(script: String) {
        webView.post { webView.evaluateJavascript(script, null) }
    }

    // ------------------------------------------------------------------ //
    // WebView configuration
    // ------------------------------------------------------------------ //

    private fun consoleClient(): WebChromeClient = object : WebChromeClient() {
        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            Log.d(
                WEB_TAG,
                "${message.message()} @ ${message.sourceId()}:${message.lineNumber()}",
            )
            return true
        }

        override fun onShowFileChooser(
            view: WebView,
            callback: ValueCallback<Array<Uri>>,
            params: FileChooserParams,
        ): Boolean {
            // The renderer uses one hidden input at a time; answering the old
            // callback first means a second request cannot be stranded.
            fileChooserCallback?.onReceiveValue(null)
            fileChooserCallback = callback

            // `accept` mixes MIME types (`image/*`) with extensions (`.mp4`).
            // Intent extras take MIME types only; an extension passed as one
            // makes the picker reject the filter and show nothing.
            val accepted = params.acceptTypes
                .flatMap { it.split(',') }
                .map { it.trim() }
                .filter { it.isNotEmpty() && it.contains('/') }
                .distinct()
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                type = accepted.firstOrNull() ?: "*/*"
                if (accepted.isNotEmpty()) putExtra(Intent.EXTRA_MIME_TYPES, accepted.toTypedArray())
                putExtra(
                    Intent.EXTRA_ALLOW_MULTIPLE,
                    params.mode == FileChooserParams.MODE_OPEN_MULTIPLE,
                )
            }
            return try {
                fileChooserLauncher.launch(intent)
                true
            } catch (error: Throwable) {
                Log.w(TAG, "cannot open the page file picker", error)
                fileChooserCallback = null
                callback.onReceiveValue(null)
                false
            }
        }
    }

    private fun navigationClient(): WebViewClient = object : WebViewClient() {
        override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
            updateBackOwner(false)
        }

        override fun onPageFinished(view: WebView, url: String) {
            // Track what actually loaded, not only what we asked for: a page
            // that reloaded itself would otherwise leave `surface` stale, and
            // the next `navigateTo` to the same surface would be a no-op.
            url.substringAfter("windowType=", "")
                .substringBefore('&')
                .takeIf { it.isNotEmpty() }
                ?.let { surface = it }
            applyWebSafeAreaInsets()
            applyWindowChrome()
            // Definitive boot diagnostic: if electronAPI is undefined here, the
            // inlined bridge did not execute and the renderer is about to die.
            view.evaluateJavascript(BOOT_PROBE) { result ->
                Log.i(TAG, "boot probe: $result")
            }
        }

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            // The renderer must never navigate off the loopback origin; an
            // external link opens in the browser instead of replacing the app.
            val url = request.url
            val expectedPort = android.net.Uri.parse(baseUrl).port
            val local = url.scheme == "http" && url.host == "127.0.0.1" &&
                expectedPort > 0 && url.port == expectedPort
            if (local) return false
            // Non-local main-frame navigations to a safe external scheme open
            // in the user's browser/mail app; the WebView itself stays on the
            // loopback origin, so always report the load as handled. All
            // other schemes (`intent:`, `javascript:`, `file:`, …) and
            // subframe loads are blocked outright.
            if (ExternalUrlPolicy.shouldOpenExternally(url.scheme, url.host, request.isForMainFrame)) {
                val opened = runCatching {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, url)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.onFailure { error ->
                    Log.i(TAG, "cannot open external link in the browser: $url (${error.message})")
                }.isSuccess
                if (!opened) Log.i(TAG, "blocking external navigation: $url")
            } else {
                Log.i(TAG, "blocking external navigation: $url")
            }
            return true
        }

        override fun onRenderProcessGone(
            view: WebView,
            detail: RenderProcessGoneDetail,
        ): Boolean {
            // Returning true keeps the app alive; the WebView itself is dead.
            Log.e(TAG, "renderer process gone (crashed=${detail.didCrash()})")
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
            recreate()
            return true
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun WebSettings.configureForApp() {
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        mediaPlaybackRequiresUserGesture = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        cacheMode = WebSettings.LOAD_NO_CACHE
        useWideViewPort = true
        loadWithOverviewMode = false
        textZoom = 100
        setSupportZoom(false)
    }

    // ------------------------------------------------------------------ //
    // Failure surface
    // ------------------------------------------------------------------ //

    private fun showFatal(error: Throwable) {
        val message = TextView(this).apply {
            setBackgroundColor(Color.BLACK)
            setTextColor(Color.WHITE)
            text = "${getString(R.string.startup_error, getString(R.string.app_name))}\n\n${error.javaClass.simpleName}: ${error.message}"
            setPadding(48, 96, 48, 48)
            textSize = 14f
        }
        setContentView(message)
        Log.e(TAG, "fatal", error)
    }

    private companion object {
        const val TAG = "Recordly"
        const val WEB_TAG = "RecordlyWeb"
        const val HOST_NAME = "__recordlyHost"

        /** The renderer's two surfaces; Electron hosts each in its own window. */
        const val SURFACE_EDITOR = "editor"
        const val SURFACE_HUD = "hud-overlay"

        /**
         * Reports what actually exists in the page after load. `electronAPI`
         * absent ⇒ the inlined bridge never ran. `recordlyHost` absent ⇒
         * addJavascriptInterface did not take. Method count ⇒ the shim built
         * its full surface.
         */
        const val BOOT_PROBE =
            "JSON.stringify({" +
                "electronAPI: typeof window.electronAPI," +
                "recordlyHost: typeof window.__recordlyHost," +
                "recordlyNative: typeof window.__recordlyNative," +
                "methods: window.__recordlyBridge ? window.__recordlyBridge.methods.length : -1," +
                "inlineBridge: document.documentElement.innerHTML.indexOf('recordly-android-bridge') >= 0" +
                "})"
    }
}

/**
 * Which non-loopback URLs may leave the WebView for the user's browser.
 *
 * Pure (scheme/host strings only) so the safety filter is unit-testable on
 * the JVM. Only `http`/`https` to a non-loopback host and `mailto:` qualify;
 * everything else — `intent:`, `javascript:`, `file:`, `data:`, … — is
 * blocked, and the caller still reports the navigation as handled so the
 * WebView never leaves the loopback origin.
 */
internal object ExternalUrlPolicy {

    fun isLoopbackHost(host: String?): Boolean {
        val normalized = host?.trim()?.lowercase() ?: return false
        return normalized == "127.0.0.1" || normalized == "localhost" ||
            normalized == "::1" || normalized == "[::1]"
    }

    fun isSafeExternalScheme(scheme: String?): Boolean = when (scheme?.trim()?.lowercase()) {
        "http", "https", "mailto" -> true
        else -> false
    }

    fun shouldOpenExternally(scheme: String?, host: String?, isForMainFrame: Boolean): Boolean {
        if (!isForMainFrame || !isSafeExternalScheme(scheme)) return false
        return when (scheme?.trim()?.lowercase()) {
            "mailto" -> true
            else -> !host.isNullOrBlank() && !isLoopbackHost(host)
        }
    }
}
