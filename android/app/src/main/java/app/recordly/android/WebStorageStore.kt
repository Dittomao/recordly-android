package app.recordly.android

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * Durable backing store for the renderer's `window.localStorage`.
 *
 * The loopback server listens on an ephemeral port (`ServerSocket(0)` in
 * [RecordlyServer]), so every cold start is a *new origin* and Chromium
 * correctly scopes the old port's `localStorage` away from the new one.
 * Keeping the port fixed would risk collisions and stale-server takeover, so
 * instead the app mirrors every `localStorage` mutation into these
 * app-private preferences (`bridge/android.js` does the mirroring) and seeds
 * the fresh origin from [snapshot] before React mounts.
 *
 * Size guards keep a runaway or hostile renderer from bloating the
 * preferences file: `SharedPreferences` has no hard limit, but an oversized
 * XML store would slow every read and could fail writes wholesale. Oversized
 * mutations are dropped (the in-page value still works for the session)
 * rather than truncating anyone's data silently.
 */
class WebStorageStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** The whole store as one JSON object string (`"{}"` when empty). */
    @Synchronized
    fun snapshot(): String {
        val body = JSONObject()
        for ((key, value) in prefs.all) {
            if (value is String) body.put(key, value)
        }
        return body.toString()
    }

    @Synchronized
    fun setItem(key: String, value: String) {
        if (key.isEmpty() || key.length > MAX_KEY_CHARS) return
        if (value.length > MAX_VALUE_CHARS) {
            Log.w(TAG, "refusing oversized web-storage value for key '${key.take(64)}' (${value.length} chars)")
            return
        }
        var total = key.length + value.length
        for ((existingKey, existingValue) in prefs.all) {
            if (existingKey == key) continue
            total += existingKey.length + (existingValue as? String)?.length.orZero()
        }
        if (total > MAX_TOTAL_CHARS) {
            Log.w(TAG, "refusing web-storage write over the ${MAX_TOTAL_CHARS}-char budget")
            return
        }
        prefs.edit().putString(key, value).apply()
    }

    @Synchronized
    fun removeItem(key: String) {
        if (key.isEmpty()) return
        prefs.edit().remove(key).apply()
    }

    @Synchronized
    fun clear() {
        prefs.edit().clear().apply()
    }

    private fun Int?.orZero(): Int = this ?: 0

    private companion object {
        const val TAG = "WebStorageStore"
        const val PREFS_NAME = "recordly_web_storage"
        const val MAX_KEY_CHARS = 1024
        const val MAX_VALUE_CHARS = 256 * 1024
        const val MAX_TOTAL_CHARS = 2 * 1024 * 1024
    }
}
