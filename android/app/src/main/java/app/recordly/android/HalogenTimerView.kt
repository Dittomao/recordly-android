package app.recordly.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Parcelable
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Choreographer
import android.view.View
import android.view.View.BaseSavedState
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The "halogen timer" pill: a black rounded pill holding a 5x5 red dot matrix
 * (corners omitted) on the left and a counting `m:ss` timer on the right.
 *
 * The dots are a travelling wave, measured frame-by-frame from the reference
 * video (`sasha_birukoff_-_halogen-timer-3-square-seamless.mp4`):
 *
 *  - loop period 1200 ms; every dot is fully lit for 533 ms of it, with a
 *    100 ms fade in and a 100 ms fade out;
 *  - a dot's fade-in starts at `60 ms * (3*col - row) + 51 ms` into the loop,
 *    so the lit band sweeps left-to-right, tipping slightly up as it goes,
 *    and wraps seamlessly (a dot leaving on the right re-enters on the left
 *    in the next loop);
 *  - unlit dots are not black, they sit at about a third of the lit red.
 *
 * Geometry measured from the same video, as fractions of the pill height:
 * left padding 0.240, dot pitch 0.122, dot diameter 0.083, gap after the
 * matrix 0.297, right padding 0.302, text size 0.395.
 *
 * The view is self-contained (no dependencies beyond the framework) and
 * animates itself while attached. Drive it with [start]/[pause]/[resume]/
 * [reset], or set [elapsedMs] directly from your own clock — the wave keeps
 * its own wall-clock phase either way, so per-second external updates do not
 * make the dots jump.
 */
class HalogenTimerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    /** The displayed elapsed time. Setting it rebases the internal clock. */
    var elapsedMs: Long = 0L
        set(value) {
            accumulatedMs = max(0L, value)
            if (isRunning) runningSinceMs = frameTimeMs()
            lastFormatted = null
            updateContentDescription()
            requestLayout()
            invalidate()
        }

    /** Whether the internal clock (and the wave) is advancing. */
    var isRunning: Boolean = false
        private set

    /**
     * Whether the dot wave animates. It runs from attach by default so the
     * pill looks alive in a layout preview; [pause] freezes it together with
     * the clock. The system animator scale (reduced motion) is honoured on
     * top of this flag.
     */
    var waveAnimationEnabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            setWaveAdvancing(wantsWave())
            syncFrameLoop()
            invalidate()
        }

    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_PILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = COLOR_BORDER
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_DOT_ON }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        // Tabular figures keep the pill width steady as digits change.
        fontFeatureSettings = "\"tnum\" 1"
    }

    private val pillRect = RectF()
    private val pillPath = android.graphics.Path()

    // Layout metrics, recomputed from the measured height.
    private var heightPx = 0f
    private var pitchPx = 0f
    private var dotRadiusPx = 0f
    private var leftPadPx = 0f
    private var gridHalfPx = 0f
    private var gapPx = 0f
    private var rightPadPx = 0f
    private var textPx = 0f

    // Clock state. `accumulatedMs` is baked elapsed time; while running the
    // live value adds the time since `runningSinceMs` (frame-clock ms).
    private var accumulatedMs = 0L
    private var runningSinceMs = 0L
    private var lastFormatted: String? = null

    // Wave state, accumulated the same way so pause/detach freezes the phase.
    private var waveAccumulatedMs = 0L
    private var waveSinceMs = 0L
    private var waveAdvancing = false

    private var reduceMotion = false
    private var paused = false
    private var frameLoopPosted = false
    private var lastWaveDrawMs = 0L

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            frameLoopPosted = false
            if (!isAttachedToWindow) return
            val nowMs = frameTimeMs()
            if (waveAdvancing && nowMs - lastWaveDrawMs >= WAVE_FRAME_INTERVAL_MS - 4L) {
                lastWaveDrawMs = nowMs
                invalidate()
            }
            if (isRunning) {
                val formatted = formatElapsed(currentElapsedMs(nowMs))
                if (formatted != lastFormatted) {
                    val lengthChanged = formatted.length != lastFormatted?.length
                    lastFormatted = formatted
                    updateContentDescription()
                    if (lengthChanged) requestLayout()
                    if (!waveAdvancing) invalidate()
                }
            }
            syncFrameLoop()
        }
    }

    init {
        attrs?.let { set ->
            val typed = context.obtainStyledAttributes(
                set, R.styleable.HalogenTimerView, defStyleAttr, 0,
            )
            try {
                elapsedMs = typed.getInt(R.styleable.HalogenTimerView_halogenElapsedMs, 0).toLong()
                if (typed.getBoolean(R.styleable.HalogenTimerView_halogenRunning, false)) {
                    isRunning = true
                    runningSinceMs = frameTimeMs()
                }
            } finally {
                typed.recycle()
            }
        }
        // The clock does not run inside a layout preview / edit-mode rendering.
        if (isInEditMode) waveAnimationEnabled = false
    }

    /** Starts (or resumes) counting from the current [elapsedMs]. */
    fun start() {
        if (isRunning) return
        isRunning = true
        paused = false
        runningSinceMs = frameTimeMs()
        setWaveAdvancing(wantsWave())
        syncFrameLoop()
    }

    /** Freezes both the clock and the wave at their current values. */
    fun pause() {
        if (!isRunning) return
        accumulatedMs = currentElapsedMs(frameTimeMs())
        isRunning = false
        paused = true
        setWaveAdvancing(false)
        syncFrameLoop()
        invalidate()
    }

    /** Resumes after [pause]. Equivalent to [start]. */
    fun resume() = start()

    /** Back to `0:00`. The wave keeps its current phase. */
    fun reset() {
        elapsedMs = 0L
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultHeight = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, DEFAULT_HEIGHT_DP, resources.displayMetrics,
        ).roundToInt()
        val measuredHeight = resolveSize(defaultHeight, heightMeasureSpec)
        computeMetrics(measuredHeight.toFloat())

        val textWidth = textPaint.measureText(formatElapsed(currentElapsedMs(frameTimeMs())))
        val desiredWidth = (
            leftPadPx + gridBoxWidthPx() + gapPx + textWidth + rightPadPx
            ).roundToInt()
        val measuredWidth = resolveSize(desiredWidth, widthMeasureSpec)
        setMeasuredDimension(measuredWidth, measuredHeight)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeMetrics(h.toFloat())
        pillRect.set(0f, 0f, w.toFloat(), h.toFloat())
        pillPath.reset()
        pillPath.addRoundRect(pillRect, h / 2f, h / 2f, android.graphics.Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        if (heightPx <= 0f || width.toFloat() <= 0f) return
        val radius = heightPx / 2f

        canvas.drawRoundRect(pillRect, radius, radius, pillPaint)
        val strokePx = max(1f, heightPx * BORDER_FRACTION)
        borderPaint.strokeWidth = strokePx
        val borderInset = strokePx / 2f
        canvas.drawRoundRect(
            pillRect.left + borderInset, pillRect.top + borderInset,
            pillRect.right - borderInset, pillRect.bottom - borderInset,
            radius - borderInset, radius - borderInset, borderPaint,
        )

        canvas.save()
        canvas.clipPath(pillPath)

        val waveMs = currentWaveMs()
        val gridTopCenterY = heightPx / 2f - 2f * pitchPx
        val gridLeftCenterX = leftPadPx + dotRadiusPx
        for (row in 0 until GRID) {
            for (col in 0 until GRID) {
                if (isCorner(row, col)) continue
                val brightness = HalogenWave.brightness(col, row, waveMs)
                dotPaint.alpha = ((DOT_DIM_ALPHA + (1f - DOT_DIM_ALPHA) * brightness) * 255f)
                    .roundToInt()
                canvas.drawCircle(
                    gridLeftCenterX + col * pitchPx,
                    gridTopCenterY + row * pitchPx,
                    dotRadiusPx,
                    dotPaint,
                )
            }
        }

        val label = formatElapsed(currentElapsedMs(frameTimeMs()))
        val zoneLeft = leftPadPx + gridBoxWidthPx() + gapPx
        val zoneRight = width - rightPadPx
        val textWidth = textPaint.measureText(label)
        val textX = zoneLeft + (zoneRight - zoneLeft - textWidth) / 2f
        val fontMetrics = textPaint.fontMetrics
        val baseline = heightPx / 2f - (fontMetrics.ascent + fontMetrics.descent) / 2f
        canvas.drawText(label, textX, baseline, textPaint)

        canvas.restore()
        dotPaint.alpha = 255
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        reduceMotion = areAnimatorsDisabled()
        // The wave runs as a preview from first attach, like the video's first
        // frame; start() turns the clock on as well.
        setWaveAdvancing(wantsWave())
        if (isRunning) runningSinceMs = frameTimeMs()
        syncFrameLoop()
    }

    override fun onDetachedFromWindow() {
        freezeClocks()
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        frameLoopPosted = false
        super.onDetachedFromWindow()
    }

    override fun onSaveInstanceState(): Parcelable {
        val saved = SavedState(super.onSaveInstanceState())
        saved.elapsedMs = currentElapsedMs(frameTimeMs())
        saved.running = isRunning
        saved.paused = paused
        saved.waveMs = currentWaveMs()
        return saved
    }

    override fun onRestoreInstanceState(state: Parcelable?) {
        if (state is SavedState) {
            super.onRestoreInstanceState(state.superState)
            accumulatedMs = state.elapsedMs
            waveAccumulatedMs = state.waveMs
            paused = state.paused && !state.running
            lastFormatted = null
            updateContentDescription()
            if (state.running) start()
            requestLayout()
            invalidate()
        } else {
            super.onRestoreInstanceState(state)
        }
    }

    private fun computeMetrics(height: Float) {
        heightPx = height
        pitchPx = height * PITCH_FRACTION
        dotRadiusPx = height * DOT_RADIUS_FRACTION
        leftPadPx = height * LEFT_PAD_FRACTION
        gridHalfPx = 2f * pitchPx
        gapPx = height * GAP_FRACTION
        rightPadPx = height * RIGHT_PAD_FRACTION
        textPx = height * TEXT_FRACTION
        textPaint.textSize = textPx
    }

    private fun gridBoxWidthPx(): Float = 2f * gridHalfPx + 2f * dotRadiusPx

    private fun isCorner(row: Int, col: Int): Boolean =
        (row == 0 || row == GRID - 1) && (col == 0 || col == GRID - 1)

    private fun currentElapsedMs(nowMs: Long): Long =
        if (isRunning) accumulatedMs + (nowMs - runningSinceMs) else accumulatedMs

    private fun currentWaveMs(): Long =
        if (waveAdvancing) waveAccumulatedMs + (frameTimeMs() - waveSinceMs) else waveAccumulatedMs

    private fun setWaveAdvancing(advancing: Boolean) {
        if (waveAdvancing == advancing) return
        if (advancing) {
            waveSinceMs = frameTimeMs()
        } else {
            waveAccumulatedMs = currentWaveMs()
        }
        waveAdvancing = advancing
    }

    private fun freezeClocks() {
        val now = frameTimeMs()
        if (isRunning) accumulatedMs = currentElapsedMs(now)
        if (waveAdvancing) waveAccumulatedMs = currentWaveMs()
        waveAdvancing = false
    }

    /** Posts the frame loop at 30 fps while the wave runs, or 1 Hz for text only. */
    private fun syncFrameLoop() {
        val shouldRun = isAttachedToWindow && (waveAdvancing || isRunning)
        if (shouldRun && !frameLoopPosted) {
            frameLoopPosted = true
            val delayMs = if (waveAdvancing) {
                WAVE_FRAME_INTERVAL_MS
            } else {
                (1000L - (currentElapsedMs(frameTimeMs()) % 1000L)).coerceIn(16L, 1000L)
            }
            Choreographer.getInstance().postFrameCallbackDelayed(frameCallback, delayMs)
        } else if (!shouldRun && frameLoopPosted) {
            frameLoopPosted = false
            Choreographer.getInstance().removeFrameCallback(frameCallback)
        }
    }

    private fun wantsWave(): Boolean =
        waveAnimationEnabled && !reduceMotion && !paused && isAttachedToWindow

    // One monotonic clock for both the elapsed timer and the wave, so their
    // accumulation stamps are directly comparable.
    private fun frameTimeMs(): Long = SystemClock.uptimeMillis()

    private fun areAnimatorsDisabled(): Boolean = try {
        val scale = Settings.Global.getFloat(
            context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f,
        )
        scale == 0f
    } catch (_: Exception) {
        false
    }

    private fun updateContentDescription() {
        val label = formatElapsed(currentElapsedMs(frameTimeMs()))
        if (contentDescription != label) contentDescription = label
    }

    /** Formats as `m:ss`, or `h:mm:ss` at an hour and over (the video's style). */
    internal fun formatElapsed(ms: Long): String {
        val totalSeconds = (max(0L, ms) / 1000L)
        val seconds = totalSeconds % 60
        val minutes = (totalSeconds / 60) % 60
        val hours = totalSeconds / 3600
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(totalSeconds / 60, seconds)
        }
    }

    private class SavedState : BaseSavedState {
        var elapsedMs: Long = 0L
        var running: Boolean = false
        var paused: Boolean = false
        var waveMs: Long = 0L

        constructor(superState: Parcelable?) : super(superState)

        private constructor(parcel: android.os.Parcel) : super(parcel) {
            elapsedMs = parcel.readLong()
            running = parcel.readInt() == 1
            paused = parcel.readInt() == 1
            waveMs = parcel.readLong()
        }

        override fun writeToParcel(out: android.os.Parcel, flags: Int) {
            super.writeToParcel(out, flags)
            out.writeLong(elapsedMs)
            out.writeInt(if (running) 1 else 0)
            out.writeInt(if (paused) 1 else 0)
            out.writeLong(waveMs)
        }

        companion object {
            @JvmField
            val CREATOR = object : Parcelable.Creator<SavedState> {
                override fun createFromParcel(source: android.os.Parcel): SavedState =
                    SavedState(source)

                override fun newArray(size: Int): Array<SavedState?> = arrayOfNulls(size)
            }
        }
    }

    companion object {
        private const val GRID = 5
        private const val DEFAULT_HEIGHT_DP = 56f
        // Reference video cadence (36 frames per 1200 ms loop): avoids 120 Hz
        // redundant redraws on high-refresh displays while keeping the wave smooth.
        private const val WAVE_FRAME_INTERVAL_MS = 33L

        // Geometry fractions of pill height, measured from the reference video.
        private const val LEFT_PAD_FRACTION = 0.240f
        private const val PITCH_FRACTION = 0.122f
        private const val DOT_RADIUS_FRACTION = 0.042f
        private const val GAP_FRACTION = 0.297f
        private const val RIGHT_PAD_FRACTION = 0.302f
        private const val TEXT_FRACTION = 0.395f
        private const val BORDER_FRACTION = 0.012f

        private const val DOT_DIM_ALPHA = 0.34f

        private val COLOR_PILL = Color.parseColor("#19171F")
        private val COLOR_BORDER = Color.parseColor("#535159")
        private val COLOR_DOT_ON = Color.parseColor("#FF0B10")
    }
}

/**
 * The travelling wave behind the dot matrix. Pure math, no Android types, so
 * it can be unit-tested on the JVM: a dot's fade-in starts
 * `STEP_MS * (3*col - row) + OFFSET_MS` into each 1200 ms loop.
 */
internal object HalogenWave {
    const val LOOP_MS = 1200L
    const val FADE_MS = 100L
    const val HOLD_END_MS = 533L
    private const val STEP_MS = 60L
    private const val OFFSET_MS = 51L

    /** 0 = dim, 1 = fully lit, smoothstep fades at both edges of the window. */
    fun brightness(col: Int, row: Int, timeMs: Long): Float {
        val fadeStartMs = STEP_MS * (3L * col - row) + OFFSET_MS
        val phase = mod(timeMs - fadeStartMs, LOOP_MS)
        return when {
            phase < FADE_MS -> smoothstep(phase / FADE_MS.toFloat())
            phase < HOLD_END_MS -> 1f
            phase < HOLD_END_MS + FADE_MS -> 1f - smoothstep(
                (phase - HOLD_END_MS) / FADE_MS.toFloat(),
            )
            else -> 0f
        }
    }

    private fun smoothstep(t: Float): Float {
        val clamped = t.coerceIn(0f, 1f)
        return clamped * clamped * (3f - 2f * clamped)
    }

    private fun mod(value: Long, modulus: Long): Long {
        val result = value % modulus
        return if (result < 0) result + modulus else result
    }
}
