package app.recordly.android

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import kotlin.math.roundToInt

/**
 * Example usage of [HalogenTimerView] — not part of the editor flow.
 *
 * Shows the three ways to drive the pill:
 *
 *  1. **Self-running** — declare it in XML, then call [HalogenTimerView.start],
 *     [HalogenTimerView.pause] and [HalogenTimerView.reset] from buttons.
 *  2. **Externally driven** — a simulated recording clock owns the time and
 *     pushes [HalogenTimerView.elapsedMs] into the pill. This is how a real
 *     capture session would use it: the session accumulates elapsed time
 *     across pauses, and the pill just renders it (its wave keeps its own
 *     phase, so the per-tick updates don't make the dots jump).
 *  3. **Other sizes** — height drives all geometry, so 44dp and 72dp pills
 *     are the same component with a different layout height.
 *
 * Launch with:
 * `adb shell am start -n app.tapswoop.android.debug/app.recordly.android.HalogenTimerExampleActivity`
 */
class HalogenTimerExampleActivity : ComponentActivity() {

    private val handler = Handler(Looper.getMainLooper())

    // Second pill, created in code and driven by the simulated recording below.
    private lateinit var recordingTimer: HalogenTimerView

    // Simulated capture clock: accumulated elapsed + current run stamp,
    // the same shape TouchTelemetry/CaptureSession accumulate in real takes.
    private var recordingAccumulatedMs = 0L
    private var recordingSinceMs = 0L
    private var recording = false
    private var recordingPaused = false

    private val recordingTick = object : Runnable {
        override fun run() {
            recordingTimer.elapsedMs = recordingElapsedMs()
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_halogen_timer_example)

        // --- 1. Self-running pill (declared in XML) -------------------------
        val selfRunning = findViewById<HalogenTimerView>(R.id.halogen_self_running)
        findViewById<Button>(R.id.halogen_start).setOnClickListener { selfRunning.start() }
        findViewById<Button>(R.id.halogen_pause).setOnClickListener { selfRunning.pause() }
        findViewById<Button>(R.id.halogen_reset).setOnClickListener { selfRunning.reset() }
        // Counts up as soon as the example opens.
        selfRunning.start()

        // --- 2. Recording-driven pill (created in code) ---------------------
        recordingTimer = HalogenTimerView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(56f),
            )
            elapsedMs = 0L
        }
        findViewById<FrameLayout>(R.id.halogen_recording_host).addView(recordingTimer)

        val toggle = findViewById<Button>(R.id.recording_toggle)
        val pauseButton = findViewById<Button>(R.id.recording_pause)
        toggle.setOnClickListener {
            if (recording) {
                stopRecording()
                toggle.text = "Start recording"
                pauseButton.text = "Pause"
                pauseButton.isEnabled = false
            } else {
                startRecording()
                toggle.text = "Stop recording"
                pauseButton.text = "Pause"
                pauseButton.isEnabled = true
            }
        }
        pauseButton.setOnClickListener {
            if (recordingPaused) {
                resumeRecording()
                pauseButton.text = "Pause"
            } else {
                pauseRecording()
                pauseButton.text = "Resume"
                // Only the simulated clock stops: the tick keeps pushing the
                // same elapsedMs, so the text freezes while the wave — which
                // runs on its own while attached — keeps animating. That is
                // usually what a recording HUD wants on pause; call
                // recordingTimer.pause() instead if the dots should freeze too.
            }
        }

        // --- 3. Other sizes, preset times ------------------------------------
        val sizesHost = findViewById<FrameLayout>(R.id.halogen_sizes_host)
        val small = HalogenTimerView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44f),
            )
            elapsedMs = (9 * 60 + 59) * 1000L
        }
        val large = HalogenTimerView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(72f),
            ).apply { topMargin = dp(16f) }
            elapsedMs = (1 * 3600 + 2 * 60 + 3) * 1000L
        }
        val column = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        column.addView(small)
        column.addView(large)
        sizesHost.addView(column)
    }

    override fun onDestroy() {
        handler.removeCallbacks(recordingTick)
        super.onDestroy()
    }

    private fun recordingElapsedMs(): Long =
        if (recording && !recordingPaused) {
            recordingAccumulatedMs + (SystemClock.uptimeMillis() - recordingSinceMs)
        } else {
            recordingAccumulatedMs
        }

    private fun startRecording() {
        recording = true
        recordingPaused = false
        recordingAccumulatedMs = 0L
        recordingSinceMs = SystemClock.uptimeMillis()
        recordingTimer.elapsedMs = 0L
        // No start() call: the pill's internal clock stays off and the tick
        // below is the only source of time. The wave still animates because
        // it runs from attach by default.
        handler.removeCallbacks(recordingTick)
        handler.post(recordingTick)
    }

    private fun pauseRecording() {
        recordingAccumulatedMs = recordingElapsedMs()
        recordingPaused = true
    }

    private fun resumeRecording() {
        recordingSinceMs = SystemClock.uptimeMillis()
        recordingPaused = false
    }

    private fun stopRecording() {
        recording = false
        recordingPaused = false
        recordingAccumulatedMs = 0L
        handler.removeCallbacks(recordingTick)
        recordingTimer.elapsedMs = 0L
        recordingTimer.reset()
    }

    private fun dp(value: Float): Int =
        (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val TICK_MS = 100L
    }
}
