package app.recordly.android

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * `getAppSetting` / `setAppSetting` storage.
 *
 * The four synchronous bridge methods read through here. Values are JSON-encoded
 * so that objects (editor preferences, export history) round-trip unchanged.
 */
class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("recordly.settings", Context.MODE_PRIVATE)

    fun found(key: String): Boolean = prefs.contains(key)

    fun get(key: String): Any? {
        val raw = prefs.getString(key, null) ?: return null
        return decode(raw)
    }

    fun set(key: String, value: Any?) {
        if (value == null || value == JSONObject.NULL) {
            prefs.edit().remove(key).apply()
            return
        }
        prefs.edit().putString(key, encode(value)).apply()
    }

    /** Raw JSON for a key, or `null` when absent. Used by the sync transport. */
    fun getJson(key: String): String? = prefs.getString(key, null)

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(listener)

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

    private fun encode(value: Any?): String = when (value) {
        null -> "null"
        is JSONObject, is JSONArray -> value.toString()
        is String -> JSONObject.quote(value)
        is Boolean, is Int, is Long, is Double, is Float -> value.toString()
        else -> JSONObject.quote(value.toString())
    }

    private fun decode(raw: String): Any? = try {
        val parsed = JSONTokener(raw).nextValue()
        if (parsed == JSONObject.NULL) null else parsed
    } catch (error: JSONException) {
        raw
    }

    companion object {
        const val PREF_THEME = "recordly.theme"

        /**
         * "Hide recording controls from captured video"
         * (`get-`/`set-hud-overlay-capture-protection`).
         *
         * Read by [MainActivity] when capture starts and written by the bridge,
         * so the key lives here rather than in either of them.
         */
        const val PREF_HUD_CAPTURE_PROTECTION = "recordly.hud.captureProtection"

        /** Recording device preferences shared between the bridge and Sileo setup. */
        const val PREF_RECORDING = "recordly.recording.preferences"
        const val KEY_MICROPHONE_ENABLED = "microphoneEnabled"
        const val KEY_CAMERA_ENABLED = "cameraEnabled"

        /**
         * "Keep the front-camera preview bubble visible (burned in) while
         * recording instead of hiding it and recording a separate webcam
         * track". Defaults to `false`: the historical behaviour (hide the
         * preview, write `<take>-webcam.mp4` / `<take>-webcam.json`) is kept
         * untouched for every existing install.
         */
        const val KEY_SHOW_CAMERA_PREVIEW_WHILE_RECORDING = "showCameraPreviewWhileRecording"
        const val KEY_CAMERA_SHAPE = "cameraShape"
        const val KEY_CAMERA_CENTER_X = "cameraCenterX"
        const val KEY_CAMERA_CENTER_Y = "cameraCenterY"
        const val KEY_HUD_CENTER_X = "hudCenterX"
        const val KEY_HUD_CENTER_Y = "hudCenterY"
    }

    fun mergeRecordingPreference(key: String, value: Any?) {
        val current = get(PREF_RECORDING)
        val merged = if (current is JSONObject) JSONObject(current.toString()) else JSONObject()
        merged.put(key, value ?: JSONObject.NULL)
        set(PREF_RECORDING, merged)
    }

    fun preferredMicrophoneEnabled(defaultValue: Boolean = true): Boolean {
        val stored = get(PREF_RECORDING) as? JSONObject ?: return defaultValue
        return if (stored.has(KEY_MICROPHONE_ENABLED)) {
            stored.optBoolean(KEY_MICROPHONE_ENABLED, defaultValue)
        } else {
            defaultValue
        }
    }

    /** Camera bubble is opt-in: screen-only recording stays the default. */
    fun preferredCameraEnabled(): Boolean {
        val stored = get(PREF_RECORDING) as? JSONObject ?: return false
        return stored.optBoolean(KEY_CAMERA_ENABLED, false)
    }

    /**
     * Burn the live camera preview into the take instead of recording a
     * separate webcam track. Opt-in and off by default; see
     * [KEY_SHOW_CAMERA_PREVIEW_WHILE_RECORDING].
     */
    fun preferredShowCameraPreviewWhileRecording(): Boolean {
        val stored = get(PREF_RECORDING) as? JSONObject ?: return false
        return stored.optBoolean(KEY_SHOW_CAMERA_PREVIEW_WHILE_RECORDING, false)
    }

    fun setShowCameraPreviewWhileRecording(enabled: Boolean) {
        mergeRecordingPreference(KEY_SHOW_CAMERA_PREVIEW_WHILE_RECORDING, enabled)
    }

    fun preferredCameraShape(): String {
        val stored = get(PREF_RECORDING) as? JSONObject ?: return "CIRCLE"
        return stored.optString(KEY_CAMERA_SHAPE, "CIRCLE").ifBlank { "CIRCLE" }
    }

    /** Bubble centre as fractions of the display, or null before first drag. */
    fun cameraCenter(): Pair<Float, Float>? {
        val stored = get(PREF_RECORDING) as? JSONObject ?: return null
        if (!stored.has(KEY_CAMERA_CENTER_X) || !stored.has(KEY_CAMERA_CENTER_Y)) return null
        return stored.optDouble(KEY_CAMERA_CENTER_X, -1.0).toFloat() to
            stored.optDouble(KEY_CAMERA_CENTER_Y, -1.0).toFloat()
    }

    fun setCameraCenter(xFraction: Float, yFraction: Float) {
        mergeRecordingPreference(KEY_CAMERA_CENTER_X, xFraction.toDouble())
        mergeRecordingPreference(KEY_CAMERA_CENTER_Y, yFraction.toDouble())
    }

    /** Recording HUD position as display fractions, or null before first drag. */
    fun hudCenter(): Pair<Float, Float>? {
        val stored = get(PREF_RECORDING) as? JSONObject ?: return null
        if (!stored.has(KEY_HUD_CENTER_X) || !stored.has(KEY_HUD_CENTER_Y)) return null
        return stored.optDouble(KEY_HUD_CENTER_X, -1.0).toFloat() to
            stored.optDouble(KEY_HUD_CENTER_Y, -1.0).toFloat()
    }

    fun setHudCenter(xFraction: Float, yFraction: Float) {
        mergeRecordingPreference(KEY_HUD_CENTER_X, xFraction.toDouble())
        mergeRecordingPreference(KEY_HUD_CENTER_Y, yFraction.toDouble())
    }
}
