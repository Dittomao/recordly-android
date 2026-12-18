package app.recordly.android

import android.os.Build
import org.json.JSONObject

/**
 * Presentation policy for touch telemetry.
 *
 * Recordly's renderer draws a mouse cursor sprite from `CursorTelemetryPoint`
 * samples. Android has no pointer: the samples come from accessibility click
 * events, so drawing an arrow at the tap is wrong twice over — it is a cursor
 * the user never used, and it is not how a touch reads on screen.
 *
 * Upstream separates the two visuals: `showCursor` gates the sprite, while
 * `cursorClickEffect` draws independently at the press position. Turning the
 * sprite off and enabling a click effect therefore yields a touch indicator —
 * an expanding, fading pulse at the tap — with no renderer patch:
 *
 *   showCursor              false   (no arrow in preview or export)
 *   cursorClickEffect       echo    (concentric rings at the tap)
 *   cursorClickEffectColor  #2563EB (visible on light and dark UI)
 *   cursorIdleHide.enabled  false   (see below)
 *   connectZooms            true    (glide smoothly across nearby taps; return wide on pauses)
 *   connectedZoomGapMs      700     (outer connection limit; touch runs use at most 100 ms)
 *   connectedZoomDurationMs 500     (crisp pan glide between targets)
 *   zoomClassicMode         true    (frame the tap, do not follow a cursor)
 *   zoomMotionBlur          0.20    (subtle shutter blur, only in motion)
 *
 * Idle hide exists to fade an unattended *cursor*. With tap-only telemetry
 * every tap closes an idle interval, so the container opacity is 0 at the
 * instant of the tap and fades in over 150 ms — the pulse would start after
 * the finger. Disabling idle hide makes the pulse begin with the tap.
 *
 * Touch framing has no continuous pointer to follow, so classic framing
 * anchors every auto region on the tapped view. The renderer only connects
 * compressed automatic visits; spaced presses each get a return to wide.
 *
 * The click effect is a platform policy, like hiding the sprite: a white or
 * gray pulse disappears on a light notification card, and Recordly's desktop
 * click effects are cursor decoration rather than touch feedback. Other stored
 * effects are normalised to `echo` on load/save for that reason.
 *
 * These are applied where editor settings enter Kotlin — saved projects and the
 * editor-preferences app setting — so both restored projects and new takes see
 * them, and they survive a renderer reload.
 */
object TouchPresentation {

    /** `editorPreferences.ts`'s `EDITOR_PREFERENCES_STORAGE_KEY`. */
    const val EDITOR_PREFERENCES_KEY = "recordly.editor.preferences"

    /**
     * One-time marker for the floating-frame look. Existing installs get the
     * touch composition once; later user changes are respected.
     */
    const val LOOK_MIGRATION_KEY = "recordly.android.touchFrameMigrated.v3"

    private const val TOUCH_WALLPAPER = "/wallpapers/sonoma-dark.jpg"
    // 35 on Recordly's 0-100 padding scale is 7% per side, so the captured
    // screen occupies ~86% of the frame. That is the measured width of the
    // Windows reference composition (132..1787 of 1920).
    private const val TOUCH_PADDING = 35
    private const val TOUCH_RADIUS = 3

    private const val TOUCH_EFFECT = "echo"
    private const val TOUCH_COLOR = "#2563EB"
    private const val TOUCH_ZOOM_BLUR = 0.20
    private const val TOUCH_CONNECTED_ZOOM_GAP_MS = 700
    private const val TOUCH_CONNECTED_ZOOM_DURATION_MS = 500
    private const val MOTION_PREFS_FLAG = "_androidTouchMotionV1"

    /**
     * Android touch policy for an `editor` object (a project's `editor` node
     * or a preferences blob): cursor sprite off, classic touch framing, the
     * shared-spring motion values, and the blue echo pulse. Unknown keys are
     * untouched so upstream fields round-trip.
     *
     * This deliberately does NOT touch export settings: a `.recordly`
     * document is the user's (or a desktop-authored project's) record, and
     * rewriting its `exportQuality`/frame rate/encoding mode on every
     * load/save silently destroyed choices made elsewhere. Export defaults
     * live in [applyPreferencesDefaultsToEditor], which only the editor-
     * preferences path applies.
     */
    fun applyTouchPolicyToEditor(editor: JSONObject, legacyMotion: Boolean = false) {
        editor.put("showCursor", false)
        editor.put("loopCursor", false)
        editor.put("connectZooms", true)
        editor.put("connectedZoomGapMs", TOUCH_CONNECTED_ZOOM_GAP_MS)
        editor.put("connectedZoomDurationMs", TOUCH_CONNECTED_ZOOM_DURATION_MS)
        editor.put("zoomClassicMode", true)
        // Recordly's default Focused preset: 200 ms in, 200 / 0.7 ms out.
        // Its visible curve matches the Windows reference. The shared
        // compositor samples the spring by timestamp in preview and export.
        editor.put("zoomInDurationMs", 200.0)
        editor.put("zoomOutDurationMs", 285.7142857142857)
        // Older Android builds forced 0 even if the user enabled blur. Upgrade
        // that old default once, then preserve the user's saved intensity.
        val blur = editor.optDouble("zoomMotionBlur")
        editor.put(
            "zoomMotionBlur",
            if (!blur.isFinite() || (legacyMotion && blur == 0.0)) TOUCH_ZOOM_BLUR else blur,
        )
        editor.put("cursorMotionBlur", 0.0)
        editor.put("cursorClickEffect", TOUCH_EFFECT)
        editor.put("cursorClickEffectColor", TOUCH_COLOR)
        editor.put("cursorClickEffectScale", 1.2)
        editor.put("cursorClickEffectOpacity", 0.9)
        editor.put("cursorClickEffectDurationMs", 420)

        val idleHide = editor.optJSONObject("cursorIdleHide") ?: JSONObject()
        idleHide.put("enabled", false)
        if (!idleHide.has("idleThresholdMs")) idleHide.put("idleThresholdMs", 2000)
        if (!idleHide.has("fadeDelayMs")) idleHide.put("fadeDelayMs", 500)
        if (!idleHide.has("fadeDurationMs")) idleHide.put("fadeDurationMs", 300)
        if (!idleHide.has("movementTolerancePx")) idleHide.put("movementTolerancePx", 2)
        editor.put("cursorIdleHide", idleHide)
    }

    /**
     * Export-setting defaults for the editor *preferences* blob only (never
     * a project document; see [applyTouchPolicyToEditor]). A fresh install
     * starts at the matched high-quality recipe — FHD (the 1080p-class
     * preset for the project aspect) with quality bitrate at 60 fps on a
     * real phone, HD on the emulator whose WebCodecs encoder only supports
     * 720p-class H.264 (576x1280 portrait) instead of failing at FHD.
     * Stored values are validated, not forced: an explicit choice (e.g.
     * 720p `hd`, 30 fps, Balanced encoding — or even `medium` on an
     * emulator) survives untouched, and only a blank/missing/unknown value
     * falls back to the platform default. If an explicit `medium` cannot
     * encode on this device, the renderer's own runtime `mp4Support` probe
     * clamps it at export time; the stored preference is not rewritten.
     */
    fun applyPreferencesDefaultsToEditor(editor: JSONObject) {
        editor.put("advancedExportSettings", true)
        editor.put(
            "exportQuality",
            validatedExportQuality(editor.optString("exportQuality", ""), isEmulator()),
        )
        editor.put(
            "exportEncodingMode",
            validatedExportEncodingMode(editor.optString("exportEncodingMode", "")),
        )
        editor.put("mp4FrameRate", validatedMp4FrameRate(editor.opt("mp4FrameRate")))
    }

    /**
     * Normalises a `.recordly` document in place; a document without `editor` is a no-op.
     * Touch policy only — project export settings are preserved exactly as
     * authored (see [applyTouchPolicyToEditor]).
     */
    fun applyToProject(document: JSONObject, legacyMotion: Boolean = false) {
        document.optJSONObject("editor")?.let { applyTouchPolicyToEditor(it, legacyMotion) }
    }

    /**
     * The stored export quality when it is a value the renderer offers
     * (`hd` = 720p-class, `medium` = FHD-class). An explicit valid choice is
     * always preserved — including `medium` on an emulator, where the
     * renderer's runtime encoder probe (not this stored preference) is
     * responsible for clamping what cannot encode. Only a blank, missing or
     * unknown value falls back to the platform default for this device
     * (`hd` on an emulator, `medium` on a phone). Pure for JVM tests.
     */
    fun validatedExportQuality(raw: String?, emulator: Boolean): String {
        val preserved = raw?.trim()?.lowercase()?.takeIf { it == "hd" || it == "medium" }
        return preserved ?: if (emulator) "hd" else "medium"
    }

    /** Stored MP4 frame rate when offered by the renderer, else the 60 fps default. Pure for JVM tests. */
    fun validatedMp4FrameRate(raw: Any?): Int {
        val parsed = when (raw) {
            is Number -> raw.toDouble().takeIf { it.isFinite() }?.let { kotlin.math.round(it).toInt() }
            is String -> raw.trim().toIntOrNull() ?: raw.trim().toDoubleOrNull()?.let { kotlin.math.round(it).toInt() }
            else -> null
        }
        return if (parsed == 24 || parsed == 30 || parsed == 60) parsed!! else 60
    }

    /** Stored export encoding mode when offered by the renderer, else Balanced's sibling default `quality`. Pure for JVM tests. */
    fun validatedExportEncodingMode(raw: String?): String =
        raw?.trim()?.lowercase()?.takeIf { it == "fast" || it == "balanced" || it == "quality" } ?: "quality"

    /**
     * The AOSP emulator's software H.264 encoder advertises only 720p-class
     * WebCodecs support. Real phones encode 1080p60 in hardware, so the higher
     * FHD default is kept there.
     */
    private fun isEmulator(): Boolean {
        val fingerprint = (Build.FINGERPRINT ?: "").lowercase()
        val model = (Build.MODEL ?: "").lowercase()
        val hardware = (Build.HARDWARE ?: "").lowercase()
        val product = (Build.PRODUCT ?: "").lowercase()
        return fingerprint.startsWith("generic") ||
            fingerprint.contains("emulator") ||
            model.contains("sdk_gphone") ||
            model.contains("emulator") ||
            hardware.contains("goldfish") ||
            hardware.contains("ranchu") ||
            product.contains("sdk")
    }

    /**
     * The floating-frame composition: the capture is inset on a wallpaper with
     * rounded corners and a shadow, so auto-zoom has a device-like frame to
     * move over. Applied once to existing preferences; new installs start with
     * it from [seed].
     */
    fun applyLook(editor: JSONObject) {
        editor.put("wallpaper", TOUCH_WALLPAPER)
        editor.put(
            "padding",
            JSONObject().apply {
                put("top", TOUCH_PADDING)
                put("bottom", TOUCH_PADDING)
                put("left", TOUCH_PADDING)
                put("right", TOUCH_PADDING)
                put("linked", true)
            },
        )
        editor.put("borderRadius", TOUCH_RADIUS)
        editor.put("borderRadiusUnit", "percent")
        editor.put("shadowIntensity", 0.6)
        editor.put("backgroundBlur", 0)
    }

    fun isEditorPreferencesKey(key: String): Boolean = key == EDITOR_PREFERENCES_KEY

    /**
     * Coerces a stored settings value on its way through the sync bridge.
     * Non-object values (including `null`, which clears a setting) pass through
     * unchanged; only the editor-preferences blob is rewritten.
     */
    fun coerceSetting(key: String, value: Any?, loading: Boolean = false): Any? {
        if (!isEditorPreferencesKey(key) || value !is JSONObject) return value
        applyTouchPolicyToEditor(value, legacyMotion = loading && !value.optBoolean(MOTION_PREFS_FLAG))
        applyPreferencesDefaultsToEditor(value)
        // Renderer preference snapshots only write known keys; keep the
        // migration marker here rather than making it part of their contract.
        value.put(MOTION_PREFS_FLAG, true)
        return value
    }

    /**
     * The value reported when no editor preferences have been stored yet, so a
     * fresh install starts with touch presentation instead of falling back to
     * the renderer's desktop defaults.
     */
    fun seed(): JSONObject = JSONObject().also {
        applyTouchPolicyToEditor(it)
        applyPreferencesDefaultsToEditor(it)
        applyLook(it)
        // Stamp the motion-migration marker up front so the seeded blob is
        // indistinguishable from one [coerceSetting] has already migrated:
        // the legacy blur upgrade must not fire again on a fresh install's
        // second load.
        it.put(MOTION_PREFS_FLAG, true)
    }
}
