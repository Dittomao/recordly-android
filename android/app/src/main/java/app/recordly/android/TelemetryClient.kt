package app.recordly.android

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import java.io.File

/**
 * The accessibility service lives in its own lightweight process. On Android
 * the service shares the application's main thread and heap with the full
 * WebView editor, so loading a project, exporting, or a low-memory kill could
 * stall or remove tap tracking. Keeping it separate makes the system-bound
 * service resilient to the editor and gives the app a place to report its real
 * connection state.
 *
 * The editor/capture process talks to the service process over a private
 * provider. Calls are small and infrequent (session boundaries, pause/resume,
 * and reading the sidecar), unlike the per-event accessibility callback.
 */
data class TelemetryStatus(
    val enabled: Boolean,
    val connected: Boolean,
    val activeSession: Boolean,
    val disconnects: Int = 0,
)

object TelemetryConnection {
    private const val TAG = "TelemetryAccessibilityService"

    @Volatile
    private var service: TelemetryAccessibilityService? = null

    // Android can invalidate the client without unbinding the Service. Ask
    // the framework for the live subscription, including on start and stop.
    val connected: Boolean
        get() {
            val current = service ?: return false
            return current.canReceiveTaps() && service === current
        }

    @Volatile
    var disconnects: Int = 0
        private set

    fun markConnected(current: TelemetryAccessibilityService) {
        service = current
        current.refreshSegment()
        Log.i(TAG, "service connected")
    }

    fun refreshSegment() = service?.refreshSegment()

    fun markDisconnected(current: TelemetryAccessibilityService, reason: String) {
        if (service !== current) return
        service = null
        disconnects++
        Log.w(TAG, "service disconnected: $reason")
    }

    fun status(context: Context): TelemetryStatus = TelemetryStatus(
        enabled = TelemetryAccessibilityService.isEnabled(context),
        connected = connected,
        activeSession = TouchTelemetry.hasSession(),
    )
}

/**
 * Provider entry point in the `:telemetry` process. It is not exported; only
 * this app's own processes (same UID) can call it.
 */
class TelemetryProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun getType(uri: Uri): String? = null

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = context ?: return Bundle().apply { putBoolean("ok", false) }
        val input = extras ?: Bundle.EMPTY
        input.classLoader = TelemetryContract::class.java.classLoader
        return TelemetryContract.dispatch(context, method, input)
    }
}

object TelemetryContract {
    const val AUTHORITY_SUFFIX = ".telemetry"
    const val STATUS = "status"
    const val START_SESSION = "start_session"
    const val STOP_SESSION = "stop_session"
    const val SET_SCREEN_SIZE = "set_screen_size"
    const val PAUSE_CLOCK = "pause_clock"
    const val RESUME_CLOCK = "resume_clock"
    const val ALIGN_ORIGIN = "align_origin"
    const val SAMPLES = "samples"
    const val PAUSED_TOTAL = "paused_total"

    const val KEY_OK = "ok"
    const val KEY_ENABLED = "enabled"
    const val KEY_CONNECTED = "connected"
    const val KEY_ACTIVE = "active"
    const val KEY_VALUE = "value"
    const val KEY_SAMPLES = "samples"
    const val KEY_WIDTH = "width"
    const val KEY_HEIGHT = "height"
    const val KEY_COUNT = "count"
    const val KEY_DISCONNECTS = "disconnects"

    fun authority(context: Context): String = context.packageName + AUTHORITY_SUFFIX

    fun dispatch(context: Context, method: String, extras: Bundle): Bundle {
        val result = Bundle().apply { putBoolean(KEY_OK, true) }
        when (method) {
            STATUS -> {
                val status = TelemetryConnection.status(context)
                result.putBoolean(KEY_ENABLED, status.enabled)
                result.putBoolean(KEY_CONNECTED, status.connected)
                result.putBoolean(KEY_ACTIVE, status.activeSession)
                result.putInt(KEY_DISCONNECTS, TelemetryConnection.disconnects)
            }
            START_SESSION -> {
                TouchTelemetry.startSession()
                result.putBoolean(KEY_CONNECTED, TelemetryConnection.connected)
                result.putInt(KEY_DISCONNECTS, TelemetryConnection.disconnects)
            }
            STOP_SESSION -> {
                result.putBoolean(KEY_ACTIVE, TouchTelemetry.hasSession())
                TouchTelemetry.stopSession()
                result.putBoolean(KEY_CONNECTED, TelemetryConnection.connected)
                result.putInt(KEY_DISCONNECTS, TelemetryConnection.disconnects)
                result.putInt(KEY_COUNT, TouchTelemetry.sampleCount())
                // Aggregate counters only (no tap contents): safe to keep
                // in every build — they are the first thing a bug report
                // needs when taps went missing.
                result.putString("summary", TouchTelemetry.summary())
            }
            SET_SCREEN_SIZE -> TouchTelemetry.setScreenSize(
                extras.getInt(KEY_WIDTH),
                extras.getInt(KEY_HEIGHT),
            )
            PAUSE_CLOCK -> result.putLong(
                KEY_VALUE,
                TouchTelemetry.pauseClock(
                    extras.getLong("at", SystemClock.uptimeMillis()).takeIf { it > 0L }
                        ?: SystemClock.uptimeMillis(),
                ),
            )
            RESUME_CLOCK -> result.putLong(KEY_VALUE, TouchTelemetry.resumeClock())
            ALIGN_ORIGIN -> TouchTelemetry.alignOriginTo(extras.getLong("origin"))
            SAMPLES -> result.putString(KEY_SAMPLES, TouchTelemetry.samples().toString())
            PAUSED_TOTAL -> result.putLong(KEY_VALUE, TouchTelemetry.currentPausedTotalMs())
            else -> {
                result.putBoolean(KEY_OK, false)
                result.putString("error", "Unknown telemetry method: $method")
            }
        }
        // A quiet screen may not send another event after a pause or rebind.
        // Drop the previous window's bounds at the boundary itself.
        when (method) {
            START_SESSION, STOP_SESSION, PAUSE_CLOCK, RESUME_CLOCK -> TelemetryConnection.refreshSegment()
        }
        return result
    }
}

/** Client runs in the editor/capture process. Never touches the service state directly. */
object TelemetryClient {
    private const val TAG = "TelemetryClient"

    private fun call(context: Context?, method: String, extras: Bundle = Bundle.EMPTY): Bundle? {
        if (context == null) return null
        val uri = Uri.Builder()
            .scheme("content")
            .authority(TelemetryContract.authority(context))
            .build()
        return try {
            val input = Bundle(extras)
            input.classLoader = TelemetryContract::class.java.classLoader
            context.contentResolver.call(uri, method, null, input)
        } catch (error: Throwable) {
            Log.w(TAG, "telemetry call failed: $method", error)
            null
        }
    }

    fun status(context: Context? = AppHost.applicationContext()): TelemetryStatus {
        val reply = call(context, TelemetryContract.STATUS)
        if (reply != null && reply.getBoolean(TelemetryContract.KEY_OK, false)) {
            return TelemetryStatus(
                enabled = reply.getBoolean(TelemetryContract.KEY_ENABLED, false),
                connected = reply.getBoolean(TelemetryContract.KEY_CONNECTED, false),
                activeSession = reply.getBoolean(TelemetryContract.KEY_ACTIVE, false),
                disconnects = reply.getInt(TelemetryContract.KEY_DISCONNECTS, 0),
            )
        }
        // If the telemetry process cannot be reached, read the system switch so
        // an enabled-but-dead service is reported as unresponsive, not "off".
        val enabled = context?.let { TelemetryAccessibilityService.isEnabled(it) } ?: false
        return TelemetryStatus(enabled = enabled, connected = false, activeSession = false)
    }

    fun isActive(context: Context? = AppHost.applicationContext()): Boolean {
        val status = status(context)
        return status.enabled && status.connected
    }

    data class StartedSession(val connected: Boolean, val disconnects: Int)

    fun startSession(context: Context? = AppHost.applicationContext()): StartedSession? {
        val reply = call(context, TelemetryContract.START_SESSION) ?: return null
        return StartedSession(
            connected = reply.getBoolean(TelemetryContract.KEY_CONNECTED, false),
            disconnects = reply.getInt(TelemetryContract.KEY_DISCONNECTS, 0),
        )
    }

    data class StoppedSession(val connected: Boolean, val sampleCount: Int, val disconnects: Int)

    fun stopSession(context: Context): StoppedSession? {
        val reply = call(context, TelemetryContract.STOP_SESSION)
        val active = reply?.getBoolean(TelemetryContract.KEY_ACTIVE) == true
        val connected = reply?.getBoolean(TelemetryContract.KEY_CONNECTED) == true
        val disconnects = reply?.getInt(TelemetryContract.KEY_DISCONNECTS, 0) ?: 0
        val summary = "active=$active connected=$connected disconnects=$disconnects ${reply?.getString("summary")}"
        Log.i(TAG, "capture ended: $summary")
        runCatching { File(context.cacheDir, "last-tap-counts.txt").writeText(summary) }
        // An idle provider may still have the preceding take's samples.
        if (!active) return null
        return StoppedSession(connected, reply.getInt(TelemetryContract.KEY_COUNT), disconnects)
    }

    fun setScreenSize(width: Int, height: Int, context: Context? = AppHost.applicationContext()) {
        call(context, TelemetryContract.SET_SCREEN_SIZE, Bundle().apply {
            putInt(TelemetryContract.KEY_WIDTH, width)
            putInt(TelemetryContract.KEY_HEIGHT, height)
        })
    }

    fun pauseClock(atUptime: Long = SystemClock.uptimeMillis(), context: Context? = AppHost.applicationContext()): Long {
        val reply = call(context, TelemetryContract.PAUSE_CLOCK, Bundle().apply { putLong("at", atUptime) })
        return reply?.takeIf { it.getBoolean(TelemetryContract.KEY_OK, false) }
            ?.getLong(TelemetryContract.KEY_VALUE, 0L) ?: 0L
    }

    /**
     * Null when the telemetry process could not answer: a fabricated `0L`
     * offset would silently misalign every later tap against the resumed
     * segment, so callers that resume video must refuse instead.
     */
    fun resumeClock(context: Context? = AppHost.applicationContext()): Long? {
        val reply = call(context, TelemetryContract.RESUME_CLOCK)
        return reply?.takeIf { it.getBoolean(TelemetryContract.KEY_OK, false) }
            ?.getLong(TelemetryContract.KEY_VALUE, 0L)
    }

    fun alignOriginTo(originUptime: Long, context: Context? = AppHost.applicationContext()) {
        call(context, TelemetryContract.ALIGN_ORIGIN, Bundle().apply { putLong("origin", originUptime) })
    }

    fun samples(context: Context? = AppHost.applicationContext()): JSONArray {
        val reply = call(context, TelemetryContract.SAMPLES) ?: return JSONArray()
        return try {
            JSONArray(reply.getString(TelemetryContract.KEY_SAMPLES) ?: "[]")
        } catch (error: Exception) {
            Log.w(TAG, "could not parse telemetry samples", error)
            JSONArray()
        }
    }

    fun currentPausedTotalMs(context: Context? = AppHost.applicationContext()): Long {
        val reply = call(context, TelemetryContract.PAUSED_TOTAL)
        return reply?.takeIf { it.getBoolean(TelemetryContract.KEY_OK, false) }
            ?.getLong(TelemetryContract.KEY_VALUE, 0L) ?: 0L
    }
}
