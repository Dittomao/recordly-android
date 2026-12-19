package app.recordly.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.hardware.display.DisplayManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityRecord
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Method
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure geometry for mapping taps into the locked capture frame.
 *
 * The capture's video dimensions are fixed when a take starts (the muxer's
 * video track cannot change size), while the display — and with it every
 * accessibility bound — rotates under it. SurfaceFlinger mirrors the current
 * logical display into the fixed virtual-display frame with a uniform,
 * aspect-preserving fit, centred: a landscape display during a portrait take
 * lands letterboxed (top/bottom bars), a portrait display during a landscape
 * take pillarboxed. This object is that same fit in normalized coordinates,
 * so a tap and the pixels it was made over stay aligned in every orientation:
 *
 * - 0° and 180° keep the take-started dimensions, the fit is the identity,
 *   and normalized bounds pass through unchanged (both the mirrored video
 *   and the bounds live in the current logical space).
 * - 90° and 270° swap the current dimensions; the fit letterboxes them into
 *   the locked frame. Only the aspects matter, so the result is identical
 *   for the two landscape turns and for scaled (encoded) locked sizes.
 *
 * Deliberately free of Android types so it is unit-testable on the JVM.
 */
object CaptureGeometry {

    /** Normalized fit of the current display into the locked frame. */
    data class Fit(
        val offsetX: Double,
        val offsetY: Double,
        val scaleX: Double,
        val scaleY: Double,
    )

    /** A tap centre and target size in locked-frame normalized coordinates. */
    data class Mapped(
        val cx: Double,
        val cy: Double,
        val targetWidth: Double,
        val targetHeight: Double,
    )

    fun normalizeDegrees(degrees: Int): Int = ((degrees % 360) + 360) % 360

    /**
     * The aspect-preserving fit of a `currentWidth` x `currentHeight` display
     * into a `lockedWidth` x `lockedHeight` frame, in normalized terms:
     * `scaleX`/`scaleY` are the fractions of the frame the content occupies
     * and the offsets centre it. An unset lock (<= 1) means "not locked yet"
     * and falls back to the current size, i.e. the identity fit.
     */
    fun fit(
        currentWidth: Int,
        currentHeight: Int,
        lockedWidth: Int,
        lockedHeight: Int,
    ): Fit {
        if (currentWidth <= 0 || currentHeight <= 0) return Fit(0.0, 0.0, 1.0, 1.0)
        val effectiveLockedWidth = if (lockedWidth > 1) lockedWidth else currentWidth
        val effectiveLockedHeight = if (lockedHeight > 1) lockedHeight else currentHeight
        val currentAspect = currentWidth.toDouble() / currentHeight
        val lockedAspect = effectiveLockedWidth.toDouble() / effectiveLockedHeight
        return if (currentAspect > lockedAspect) {
            // Content wider than the frame: fills the width, letterboxed.
            val renderedHeightFraction = lockedAspect / currentAspect
            Fit(0.0, (1.0 - renderedHeightFraction) / 2.0, 1.0, renderedHeightFraction)
        } else {
            // Content narrower than the frame: fills the height, pillarboxed.
            val renderedWidthFraction = currentAspect / lockedAspect
            Fit((1.0 - renderedWidthFraction) / 2.0, 0.0, renderedWidthFraction, 1.0)
        }
    }

    /**
     * Maps a tap (centre and size in current-display pixels) into locked-frame
     * normalized coordinates in [0, 1]. Invalid current dimensions fall back
     * to the locked ones (identity fit) rather than dividing by zero.
     */
    fun mapPoint(
        centerXpx: Double,
        centerYpx: Double,
        rectWidthPx: Int,
        rectHeightPx: Int,
        currentWidth: Int,
        currentHeight: Int,
        lockedWidth: Int,
        lockedHeight: Int,
    ): Mapped {
        val effectiveLockedWidth = if (lockedWidth > 1) lockedWidth else currentWidth
        val effectiveLockedHeight = if (lockedHeight > 1) lockedHeight else currentHeight
        val effectiveCurrentWidth = if (currentWidth > 0) currentWidth else effectiveLockedWidth
        val effectiveCurrentHeight = if (currentHeight > 0) currentHeight else effectiveLockedHeight
        if (effectiveCurrentWidth <= 0 || effectiveCurrentHeight <= 0) {
            return Mapped(0.0, 0.0, 0.0, 0.0)
        }
        val fit = fit(
            effectiveCurrentWidth,
            effectiveCurrentHeight,
            effectiveLockedWidth,
            effectiveLockedHeight,
        )
        val cx = (fit.offsetX + (centerXpx / effectiveCurrentWidth) * fit.scaleX)
            .coerceIn(0.0, 1.0)
        val cy = (fit.offsetY + (centerYpx / effectiveCurrentHeight) * fit.scaleY)
            .coerceIn(0.0, 1.0)
        val targetWidth = ((rectWidthPx.toDouble() / effectiveCurrentWidth) * fit.scaleX)
            .coerceIn(0.0, 1.0)
        val targetHeight = ((rectHeightPx.toDouble() / effectiveCurrentHeight) * fit.scaleY)
            .coerceIn(0.0, 1.0)
        return Mapped(cx, cy, targetWidth, targetHeight)
    }

    /** One recorded segment's encoded canvas and how long it ran (paused spans excluded). */
    data class SegmentCanvas(
        val width: Int,
        val height: Int,
        val activeDurationMs: Long,
    )

    /**
     * The joined take's canvas: the encoded dimensions with the greatest
     * total *active recorded duration* across usable segments. Portrait
     * start followed by 30 s of landscape gameplay therefore joins to the
     * landscape canvas (the brief portrait lead-in is fitted into it),
     * while a mostly-portrait take keeps the portrait canvas. Segments at
     * identical dimensions form one group; duration ties keep the earliest
     * group's canvas (the take-start orientation) for stability. Returns
     * null when no segment has a usable size.
     */
    fun dominantCanvas(segments: List<SegmentCanvas>): Pair<Int, Int>? {
        val totals = LinkedHashMap<Pair<Int, Int>, Long>()
        for (segment in segments) {
            if (segment.width <= 0 || segment.height <= 0) continue
            val key = segment.width to segment.height
            totals[key] = (totals[key] ?: 0L) + segment.activeDurationMs.coerceAtLeast(0L)
        }
        var best: Pair<Int, Int>? = null
        var bestDurationMs = -1L
        for ((canvas, durationMs) in totals) {
            // Strictly greater wins: a tie keeps the earliest group.
            if (durationMs > bestDurationMs) {
                best = canvas
                bestDurationMs = durationMs
            }
        }
        return best
    }

    /**
     * Remaps a tap recorded in a segment-local normalized frame
     * ([sourceWidth] x [sourceHeight]) onto the final joined canvas
     * ([canvasWidth] x [canvasHeight]) with the same aspect-preserving fit
     * the pixels went through: dominant-orientation segments are identity,
     * a minority portrait segment inside a landscape canvas lands in the
     * pillarboxed centre band, and a minority landscape segment inside a
     * portrait canvas lands in the letterboxed band. Target sizes scale
     * with the same fit.
     */
    fun remapNormalized(
        cx: Double,
        cy: Double,
        targetWidth: Double,
        targetHeight: Double,
        sourceWidth: Int,
        sourceHeight: Int,
        canvasWidth: Int,
        canvasHeight: Int,
    ): Mapped {
        if (sourceWidth <= 0 || sourceHeight <= 0 || canvasWidth <= 0 || canvasHeight <= 0) {
            return Mapped(cx.coerceIn(0.0, 1.0), cy.coerceIn(0.0, 1.0), targetWidth, targetHeight)
        }
        val fit = fit(sourceWidth, sourceHeight, canvasWidth, canvasHeight)
        return Mapped(
            cx = (fit.offsetX + cx * fit.scaleX).coerceIn(0.0, 1.0),
            cy = (fit.offsetY + cy * fit.scaleY).coerceIn(0.0, 1.0),
            targetWidth = (targetWidth * fit.scaleX).coerceIn(0.0, 1.0),
            targetHeight = (targetHeight * fit.scaleY).coerceIn(0.0, 1.0),
        )
    }

    /**
     * Index of the segment a joined-timeline sample belongs to, from the
     * segments' joined start/end times (ms). A sample before the first
     * start (encoder pre-roll) belongs to the first segment; a sample in
     * the gap between segments (an orientation transition — paused spans
     * carry no samples) belongs to the following segment, whose local
     * frame it was recorded in; a sample after the last end belongs to the
     * last segment. Returns -1 when there are no segments.
     */
    fun segmentIndexForTime(
        timeMs: Long,
        segmentStartsMs: List<Long>,
        segmentEndsMs: List<Long>,
    ): Int {
        if (segmentStartsMs.isEmpty()) return -1
        for (index in segmentStartsMs.indices) {
            if (timeMs < segmentStartsMs[index]) return index
            val endMs = segmentEndsMs.getOrElse(index) { Long.MAX_VALUE }
            if (timeMs < endMs) return index
        }
        return segmentStartsMs.lastIndex
    }

    /** One recorded camera part: its raw size, MP4 orientation hint and active duration. */
    data class CameraSegmentCanvas(
        val width: Int,
        val height: Int,
        val orientationHintDegrees: Int,
        val activeDurationMs: Long,
    )

    /** The camera canvas every part is normalized onto at join time. */
    data class DominantCameraCanvas(
        val width: Int,
        val height: Int,
        val orientationHintDegrees: Int,
    )

    /**
     * The joined webcam track's canvas: the raw size + orientation hint
     * with the greatest total *active recorded duration* across camera
     * parts — the camera analogue of [dominantCanvas] for the screen
     * track. Size and hint group together: a part recorded after a
     * mid-take rotation carries different raw content under a different
     * hint, so it must not outvote (or be muxed under) the dominant
     * hint. Ties keep the earliest group. Returns null when no part has
     * a usable size.
     */
    fun dominantCameraCanvas(parts: List<CameraSegmentCanvas>): DominantCameraCanvas? {
        val totals = LinkedHashMap<Triple<Int, Int, Int>, Long>()
        for (part in parts) {
            if (part.width <= 0 || part.height <= 0) continue
            val key = Triple(part.width, part.height, part.orientationHintDegrees)
            totals[key] = (totals[key] ?: 0L) + part.activeDurationMs.coerceAtLeast(0L)
        }
        var best: Triple<Int, Int, Int>? = null
        var bestDurationMs = -1L
        for ((canvas, durationMs) in totals) {
            // Strictly greater wins: a tie keeps the earliest group.
            if (durationMs > bestDurationMs) {
                best = canvas
                bestDurationMs = durationMs
            }
        }
        return best?.let { DominantCameraCanvas(it.first, it.second, it.third) }
    }

    /**
     * True when [newWidth] x [newHeight] is the quarter-turn swap of
     * [previousWidth] x [previousHeight] — i.e. the display rotated 90°/270°
     * and every cached bound from the previous size is now stale.
     */
    fun dimensionsSwapped(
        previousWidth: Int,
        previousHeight: Int,
        newWidth: Int,
        newHeight: Int,
    ): Boolean =
        previousWidth > 0 && previousHeight > 0 && previousWidth != previousHeight &&
            newWidth == previousHeight && newHeight == previousWidth
}

/**
 * Generic, app-agnostic popup-anchor inference (Heuristic A).
 *
 * A popup opened by tapping a small control sits flush against that control:
 * one edge abuts the popup and a second edge aligns with one of the popup's
 * side edges. When exactly one candidate control cluster from the pre-popup
 * snapshot satisfies that two-axis alignment, it is the anchor the user
 * tapped. Nested wrappers around the same button share (nearly) one center
 * and form a single cluster; the smallest rect in the cluster — the actual
 * icon/button rather than a padded wrapper — is the anchor.
 *
 * Tolerances are density-aware (16 dp) so Material/Compose offsets and
 * margins of 8–16 dp still align at any display density, while staying far
 * tighter than the spacing between neighbouring toolbar controls.
 *
 * Pure geometry over plain [IntRect]s — deliberately free of Android types so
 * it is unit-testable on the JVM.
 */
object PopupAnchorInference {

    data class IntRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val centerX: Double get() = (left + right) / 2.0
        val centerY: Double get() = (top + bottom) / 2.0
    }

    /**
     * Outcome of anchor inference. [NoMatch] (zero matching clusters) is
     * distinct from [Ambiguous] (two or more): a missing node in a partial
     * snapshot may legitimately be found in an older snapshot or the
     * event-rect buffer, while genuine ambiguity in a complete snapshot
     * must not be papered over by a stale single match elsewhere.
     */
    sealed interface MatchResult {
        data class Matched(val rect: IntRect) : MatchResult
        object NoMatch : MatchResult
        data class Ambiguous(val clusterCount: Int) : MatchResult
    }

    private fun clampedDensity(density: Float): Float =
        if (density.isNaN()) 2.625f else density.coerceIn(1f, 5f)

    /** Alignment slack: 16 dp (42 px at 2.625x, 48 px at 3x). */
    fun alignTol(density: Float): Int =
        maxOf(12, (16f * clampedDensity(density)).roundToInt())

    /** Off-screen slack, also 16 dp: rejects slide-in activities off by >> 1000 px. */
    fun onscreenTol(density: Float): Int =
        maxOf(4, (16f * clampedDensity(density)).roundToInt())

    fun isQualifyingPopup(
        popup: IntRect,
        displayW: Int,
        displayH: Int,
        density: Float = 2.625f,
    ): Boolean {
        if (displayW <= 0 || displayH <= 0 || popup.width <= 0 || popup.height <= 0) return false
        val tol = onscreenTol(density)
        if (popup.left < -tol || popup.top < -tol ||
            popup.right > displayW + tol || popup.bottom > displayH + tol
        ) {
            return false
        }
        val width = popup.width.toDouble()
        val height = popup.height.toDouble()
        if (width < 0.04 * displayW || width > 0.92 * displayW) return false
        if (height < 0.03 * displayH || height > 0.85 * displayH) return false
        val area = popup.width.toLong() * popup.height.toLong()
        val displayArea = displayW.toLong() * displayH.toLong()
        if (area * 5L > displayArea * 3L) return false
        return true
    }

    fun findMatch(
        popup: IntRect,
        candidates: List<IntRect>,
        displayW: Int,
        displayH: Int,
        density: Float = 2.625f,
    ): MatchResult {
        if (!isQualifyingPopup(popup, displayW, displayH, density)) return MatchResult.NoMatch
        val tol = alignTol(density)
        val matches = candidates.distinct().filter { cand ->
            if (cand.width <= 0 || cand.height <= 0) return@filter false
            if (cand.width > 0.28 * displayW || cand.height > 0.20 * displayH) return@filter false
            val cx = cand.centerX
            val cy = cand.centerY
            if (cx >= popup.left - tol && cx <= popup.right + tol &&
                cy >= popup.top - tol && cy <= popup.bottom + tol
            ) {
                return@filter false
            }
            val below = abs(cand.bottom - popup.top) <= tol &&
                (abs(cand.right - popup.right) <= tol || abs(cand.left - popup.left) <= tol)
            val above = abs(cand.top - popup.bottom) <= tol &&
                (abs(cand.right - popup.right) <= tol || abs(cand.left - popup.left) <= tol)
            val rightOf = abs(cand.right - popup.left) <= tol &&
                (abs(cand.top - popup.top) <= tol || abs(cand.bottom - popup.bottom) <= tol)
            val leftOf = abs(cand.left - popup.right) <= tol &&
                (abs(cand.top - popup.top) <= tol || abs(cand.bottom - popup.bottom) <= tol)
            below || above || rightOf || leftOf
        }
        if (matches.isEmpty()) return MatchResult.NoMatch
        // Center-cluster dedupe: nested wrappers around one button share a
        // center. Group by distance to each cluster's first member.
        val clusterTol = maxOf(8.0, 0.015 * minOf(displayW, displayH))
        val clusters = ArrayList<MutableList<IntRect>>()
        for (rect in matches) {
            val cluster = clusters.firstOrNull { existing ->
                val rep = existing.first()
                val dx = rect.centerX - rep.centerX
                val dy = rect.centerY - rep.centerY
                dx * dx + dy * dy <= clusterTol * clusterTol
            }
            if (cluster != null) cluster.add(rect) else clusters.add(mutableListOf(rect))
        }
        return if (clusters.size == 1) {
            val smallest = clusters.single()
                .minByOrNull { it.width.toLong() * it.height.toLong() } ?: matches.first()
            MatchResult.Matched(smallest)
        } else {
            MatchResult.Ambiguous(clusters.size)
        }
    }
}

/**
 * Ordered multi-snapshot selection for popup-anchor inference.
 *
 * Candidates are never merged across snapshots. Eligible snapshots
 * (different window than the popup, finished within the age window) are
 * tried complete-first, then same-package first, then newest first —
 * within each group. The first unique match wins. A [PopupAnchorInference.MatchResult.NoMatch]
 * falls through to the next source (the node may be missing from a partial
 * or stale build); an [PopupAnchorInference.MatchResult.Ambiguous] from a
 * *complete* snapshot stops immediately — a stale snapshot with a single
 * match must never override genuine ambiguity in the exact current window.
 * Ambiguity from an incomplete snapshot is recorded but does not stop the
 * search, since its extra cluster may be an artifact of partial data while
 * every complete source already returned zero matches.
 *
 * Pure and generic over the snapshot type so it is unit-testable on the JVM.
 */
object PopupSnapshotSelector {

    sealed interface Selection<out T> {
        data class Matched<T>(
            val snapshot: T,
            val rect: PopupAnchorInference.IntRect,
            val tried: Int,
        ) : Selection<T>

        data class AmbiguousComplete<T>(
            val snapshot: T,
            val clusterCount: Int,
            val tried: Int,
        ) : Selection<T>

        data class Exhausted<T>(
            val tried: Int,
            val incompleteAmbiguous: Int,
        ) : Selection<T>
    }

    fun <T> select(
        snapshots: List<T>,
        popupWindowId: Int,
        popupPackage: String,
        atUptime: Long,
        maxAgeMs: Long,
        windowIdOf: (T) -> Int,
        packageOf: (T) -> String,
        finishedAtOf: (T) -> Long,
        completeOf: (T) -> Boolean,
        rectsOf: (T) -> List<PopupAnchorInference.IntRect>,
        popup: PopupAnchorInference.IntRect,
        displayW: Int,
        displayH: Int,
        density: Float,
    ): Selection<T> {
        val eligible = snapshots
            .filter { snap ->
                windowIdOf(snap) != popupWindowId &&
                    (atUptime - finishedAtOf(snap)) in 0L..maxAgeMs
            }
            .sortedWith(
                compareByDescending<T> { completeOf(it) }
                    .thenByDescending { packageOf(it) == popupPackage }
                    .thenByDescending { finishedAtOf(it) },
            )
        var incompleteAmbiguous = 0
        for ((index, snap) in eligible.withIndex()) {
            val tried = index + 1
            when (val result = PopupAnchorInference.findMatch(
                popup, rectsOf(snap), displayW, displayH, density,
            )) {
                is PopupAnchorInference.MatchResult.Matched -> {
                    return Selection.Matched(snap, result.rect, tried)
                }
                is PopupAnchorInference.MatchResult.Ambiguous -> {
                    if (completeOf(snap)) {
                        return Selection.AmbiguousComplete(snap, result.clusterCount, tried)
                    }
                    incompleteAmbiguous++
                }
                PopupAnchorInference.MatchResult.NoMatch -> Unit
            }
        }
        return Selection.Exhausted(eligible.size, incompleteAmbiguous)
    }
}

/**
 * Settle-refresh policy for launcher icon discovery on Home entry.
 *
 * The first refresh (140 ms) always runs — page switches change icon bounds
 * — but further attempts only continue while no icons have been found yet:
 * the window reported by a WIN_STATE event can lag the actually-active
 * window, the Home animation can hide every icon at the first read, and the
 * launcher-label cache can still be loading. One attempt is not enough.
 */
object HomeRefreshPolicy {

    val RETRY_DELAYS_MS: List<Long> = listOf(140L, 400L, 900L)

    /**
     * Delay before refresh [attempt], or null when no further refresh should
     * be scheduled. Attempt 0 is the unconditional settle refresh; later
     * attempts continue only while [iconCount] is still zero.
     */
    fun nextDelayMs(attempt: Int, iconCount: Int): Long? {
        if (attempt == 0) return RETRY_DELAYS_MS[0]
        if (iconCount > 0) return null
        return RETRY_DELAYS_MS.getOrNull(attempt)
    }
}

/**
 * Turns taps into the telemetry the renderer's auto-zoom already understands.
 *
 * The renderer's contract is `CursorTelemetryPoint[]` (see
 * `src/components/video-editor/types.ts`): `timeMs`, normalized `cx`/`cy`, and
 * an optional `interactionType`. Auto-zoom only builds a region from *explicit*
 * presses — a `click` paired with a matching `mouseup` via `mouseButton` — so a
 * bare list of positions is not enough (see `cursorInteractionCandidates.ts`).
 *
 * Android gives us no cursor. What it gives us, without taking the touch stream
 * from the recorded app, is the accessibility stream:
 *
 *   TYPE_TOUCH_INTERACTION_START  → press time
 *   TYPE_VIEW_CLICKED             → bounds of the view that was tapped
 *   TYPE_TOUCH_INTERACTION_END    → release time
 *
 * The tapped **view's center** is used as the focus, not a finger coordinate.
 * That is the better signal for a zoom target anyway: it is the thing the user
 * meant to hit, and it does not depend on where inside the target a thumb
 * landed. The cost is that a tap on a large surface resolves to its center —
 * acceptable for v1 and visible in the recordings.
 *
 * Observe-only, by design. `setMotionEventSources` would let us see real
 * coordinates, but it takes input away from the app being recorded.
 */
object TouchTelemetry {
    private const val TAG = "TouchTelemetry"

    /** A tap deeper than this into the past is not the press behind a click event. */
    private const val PRESS_MATCH_WINDOW_MS = 1200L

    /**
     * How long to wait for a real release (`TYPE_TOUCH_INTERACTION_END`) after a
     * click before synthesizing one.
     *
     * `TYPE_VIEW_CLICKED` confirms an activation where an app emits it.
     * `TYPE_TOUCH_INTERACTION_END` is emitted by
     * the input pipeline and is not guaranteed at all: on the API 37 emulator it
     * never arrives, for our own app or anyone else's. Waiting for it
     * unconditionally meant taps produced events but *no samples*, which is a
     * silent zero. So the release is a fallback, not a requirement.
     */
    private const val RELEASE_GRACE_MS = 220L

    /**
     * Duration given to a tap whose press we never saw. A view click fires on
     * release, so the button was down for *some* time before it; 80 ms is short
     * enough to read as a tap and long enough that the renderer's press
     * animation has a real interval to animate over.
     */
    private const val SYNTHETIC_HOLD_MS = 80L
    private const val SEMANTIC_DUPLICATE_MS = 150L
    // Without gesture boundaries, only coalesce near-simultaneous reports
    // after a semantic activation. A fast second press can arrive in 100 ms.
    private const val SEMANTIC_CONFIRMATION_MS = 60L
    private const val FOCUS_SUPPRESS_MS = 450L
    private const val SEMANTIC_PRESS_MATCH_WINDOW_MS = 600L
    private const val SCREEN_TRANSITION_MIN_MS = 60L
    private const val SCREEN_TRANSITION_MAX_MS = 700L

    /**
     * Uptime of a sample, kept alongside `timeMs` so the origin can be moved
     * once the first encoded frame's timestamp is known. Stripped from
     * [TouchTelemetry.samples].
     */
    private const val KEY_RAW_UPTIME = "_u"
    private const val KEY_PAUSED_TIME = "_p"

    private val lock = Any()
    private val samples = ArrayList<JSONObject>()

    // Per-take counts only. Don't retain event contents, view IDs or app names.
    private val signals = HashMap<String, Int>()

    fun countSignal(name: String) {
        if (!BuildConfig.DEBUG) return
        synchronized(lock) {
            if (started) signals[name] = (signals[name] ?: 0) + 1
        }
    }

    fun summary(): String = synchronized(lock) { "pairs=${samples.size / 2} signals=$signals" }

    private var sessionStartUptime = 0L
    private var collectingSinceUptime = 0L
    private var started = false
    @Volatile
    private var activeSegmentFast: Long? = null

    /**
     * Pause state. A recording pause removes a span from the video, so it has to
     * remove the same span from the telemetry or every sample after the resume
     * drifts late by the paused duration. Upstream does exactly this
     * (`ipc/cursor/telemetry.ts`: `elapsed = now - start - accumulatedPaused`),
     * and it is the reason pause/resume has an IPC method of its own.
     */
    private var paused = false
    private var pauseStartedUptime = 0L
    private var pausedTotalMs = 0L

    private var pressDownUptime = 0L
    private var pendingClick: PendingClick? = null
    private var lastAcceptedClick: PendingClick? = null
    private var lastAcceptedClickSample: JSONObject? = null

    /** Used to close a click when no release event ever shows up. Set by the service. */
    @Volatile
    private var handler: Handler? = null

    private val releaseGrace = Runnable { synchronized(lock) { flushLocked() } }

    /**
     * Current display size in the orientation taps are happening in now.
     * Accessibility bounds arrive in this space, so clipping and the tab /
     * icon heuristics — which compare raw rects — use it. A mid-take rotation
     * swaps it (see [setCurrentDisplaySize]); normalization must not.
     */
    private var screenWidth = 1
    private var screenHeight = 1

    /**
     * Locked capture size for the *current segment*: the raw display
     * dimensions (whose aspect is the segment's encoded frame aspect).
     * Set by [setScreenSize] via the capture service at take start and
     * again at every orientation segment boundary, so a tap inside a
     * landscape segment is normalized 1:1 against that segment's full
     * landscape frame instead of being squeezed into a letterbox strip of
     * the take-start frame. The capture service remaps segment-local
     * samples onto the final joined canvas at stop ([CaptureGeometry]).
     * A rotation with no segment boundary (the service notifies one on
     * every orientation change) still fits through [CaptureGeometry].
     */
    private var lockedCaptureWidth = 1
    private var lockedCaptureHeight = 1

    private class PendingClick(
        val cx: Double,
        val cy: Double,
        val targetWidth: Double,
        val targetHeight: Double,
        val atUptime: Long,
        val source: String?,
        var semantic: Boolean,
    )

    val lastEventAt = AtomicLong(0L)

    /** The handler the release fallback is posted on; the service's own looper. */
    fun attach(handler: Handler) {
        synchronized(lock) {
            this.handler = handler
            // If the telemetry process started for a capture before the system
            // rebound the accessibility service, close any click already seen.
            if (pendingClick != null) handler.postDelayed(releaseGrace, RELEASE_GRACE_MS)
        }
    }

    /**
     * Locks capture geometry for the segment that is about to record:
     * [width] x [height] is the raw display size (and aspect) the capture
     * service encodes this segment at. Called through the telemetry
     * provider at capture start and at every orientation segment boundary
     * (and on a resume into a rotated display), so each segment's taps
     * normalize against their own full frame. Rotation *detection* itself
     * still goes through [setCurrentDisplaySize], which leaves this lock
     * alone — only a segment boundary moves it, because only then does
     * the encoded frame change with it.
     */
    fun setScreenSize(width: Int, height: Int) = synchronized(lock) {
        if (width > 0 && height > 0) {
            screenWidth = width
            screenHeight = height
            lockedCaptureWidth = width
            lockedCaptureHeight = height
        }
    }

    /**
     * Tracks the display's current raw size after a rotation (or before any
     * take, when the lock simply follows the display). Returns true when the
     * size actually changed, so bounds cached in the previous orientation
     * can be dropped by the caller.
     */
    fun setCurrentDisplaySize(width: Int, height: Int): Boolean = synchronized(lock) {
        if (width <= 0 || height <= 0 || (width == screenWidth && height == screenHeight)) {
            return@synchronized false
        }
        screenWidth = width
        screenHeight = height
        if (lockedCaptureWidth <= 1 || lockedCaptureHeight <= 1) {
            lockedCaptureWidth = width
            lockedCaptureHeight = height
        }
        true
    }

    /** Begins a recording session when capture starts. */
    fun startSession() {
        handler?.removeCallbacks(releaseGrace)
        synchronized(lock) {
            samples.clear()
            signals.clear()
            sessionStartUptime = android.os.SystemClock.uptimeMillis()
            collectingSinceUptime = sessionStartUptime
            started = true
            paused = false
            pauseStartedUptime = 0L
            pausedTotalMs = 0L
            activeSegmentFast = collectingSinceUptime
            // The capture service re-locks this via setScreenSize right after
            // startSession; until then the lock follows the current display.
            lockedCaptureWidth = screenWidth
            lockedCaptureHeight = screenHeight
            pressDownUptime = 0L
            pendingClick = null
            lastAcceptedClick = null
            lastAcceptedClickSample = null
        }
        // The session origin is what a capture timestamp gets aligned against:
        // `screenrecord` starts at a known uptime, and sample times are relative
        // to this one, so printing it is what makes the two line up.
        Log.i(TAG, "session started at uptime $sessionStartUptime")
    }

    /** Stops and closes any tap still waiting for its release. */
    fun stopSession() = synchronized(lock) {
        flushLocked()
        started = false
        paused = false
        pauseStartedUptime = 0L
        activeSegmentFast = null
    }

    fun isStarted(): Boolean = synchronized(lock) { started }

    fun isPaused(): Boolean = synchronized(lock) { paused }

    fun sampleCount(): Int = synchronized(lock) { samples.size }

    /**
     * Ends the clock at [atUptime] and stops accepting samples.
     *
     * Idempotent, because both the pause control and `pause-cursor-capture`
     * arrive within the same tick and either may be the first to mean it. The
     * first caller wins the boundary, which is what keeps the video segment
     * offset and the telemetry offset derived from the same instant.
     *
     * A pending tap is closed first: a press that straddles the pause would
     * otherwise produce a `mouseup` after the resume, i.e. a hold spanning a
     * cut that the video no longer contains.
     */
    fun pauseClock(atUptime: Long = android.os.SystemClock.uptimeMillis()): Long =
        synchronized(lock) {
            if (!started || paused) return@synchronized pausedTotalMs
            countSignal("pause")
            flushLocked(releaseUptime = atUptime)
            pressDownUptime = 0L
            paused = true
            pauseStartedUptime = atUptime
            activeSegmentFast = null
            lastAcceptedClick = null
            lastAcceptedClickSample = null
            pausedTotalMs
        }

    /**
     * Restarts the clock at [atUptime] and returns the total paused time so far.
     *
     * The capture service uses the return value as the pause offset of the next
     * video segment, so telemetry and video are re-based by the same number
     * rather than by two independently measured ones.
     */
    fun resumeClock(atUptime: Long = android.os.SystemClock.uptimeMillis()): Long =
        synchronized(lock) {
            if (!started || !paused) return@synchronized pausedTotalMs
            countSignal("resume")
            pausedTotalMs += max(0L, atUptime - pauseStartedUptime)
            pauseStartedUptime = 0L
            collectingSinceUptime = atUptime
            paused = false
            activeSegmentFast = collectingSinceUptime
            pausedTotalMs
        }

    /**
     * Moves the session origin to the moment the first video frame was actually
     * captured.
     *
     * The session is opened when the encoder starts, but the first frame only
     * reaches it one compositor round later. Anything captured in that window
     * would sit `lag` ms early against the video, so the origin is corrected to
     * the frame's own timestamp once the encoder reports it. A warm-start pause
     * can finish before that frame arrives; each sample keeps its own pause
     * offset so rebasing remains valid across that boundary.
     */
    fun alignOriginTo(originUptime: Long) = synchronized(lock) {
        if (!started) return@synchronized
        sessionStartUptime = originUptime
        for (sample in samples) {
            val raw = sample.optLong(KEY_RAW_UPTIME, Long.MIN_VALUE)
            if (raw != Long.MIN_VALUE) {
                sample.put("timeMs", max(0L, raw - originUptime - sample.optLong(KEY_PAUSED_TIME, 0L)))
            }
        }
    }

    /** The samples collected so far, in the renderer's own shape. */
    fun samples(): JSONArray = synchronized(lock) {
        // The raw uptime is bookkeeping for [alignOriginTo] and is not part of
        // the renderer's `CursorTelemetryPoint`; it must not reach the sidecar.
        JSONArray().apply {
            // A delayed popup can be backdated across another tap. Keep each
            // pair together: a second down cannot precede the first release
            // on the single-button telemetry track.
            val pairs = samples.chunked(2).sortedBy { it[0].getLong("timeMs") }
            for ((index, pair) in pairs.withIndex()) {
                val nextDown = pairs.getOrNull(index + 1)?.first()?.getLong("timeMs")
                for (sample in pair) {
                    put(JSONObject(sample.toString()).apply {
                        remove(KEY_RAW_UPTIME)
                        remove(KEY_PAUSED_TIME)
                        if (nextDown != null && getLong("timeMs") > nextDown) put("timeMs", nextDown)
                    })
                }
            }
        }
    }

    /**
     * True while taps should be recorded: a session is open and not paused.
     */
    fun isCollecting(): Boolean = synchronized(lock) { started && !paused }

    /** True while a capture session exists, including its paused intervals. */
    fun hasSession(): Boolean = synchronized(lock) { started }

    /**
     * True when the most recent accepted tap came from [pkg] within the last
     * [windowMs] before [nowUptime]. [PendingClick.source] carries the tap's
     * package for both direct clicks and semantic activations.
     */
    fun hasRecentAcceptedClick(pkg: String, nowUptime: Long, windowMs: Long): Boolean =
        synchronized(lock) {
            val last = lastAcceptedClick ?: return@synchronized false
            if (last.source != pkg) return@synchronized false
            (nowUptime - last.atUptime) in 0L..windowMs
        }

    /** Distinguish delayed callbacks from different takes and pause segments. */
    fun activeSegment(): Long? = activeSegmentFast

    fun currentPausedTotalMs(): Long = synchronized(lock) { pausedTotalMs }

    /** Only accept a horizontal navigation/tab item inside a bounded bar strip. */
    fun isHorizontalNavigationTab(tab: Rect, bar: Rect): Boolean = synchronized(lock) {
        if (tab.isEmpty || bar.isEmpty) return@synchronized false
        val maxTabHeight = (screenHeight / 6).coerceAtLeast(24)
        val maxBarHeight = (screenHeight / 4).coerceAtLeast(1)
        val minBarWidth = (screenWidth * 0.42).toInt()
        bar.width() >= minBarWidth &&
            bar.height() in tab.height()..maxBarHeight &&
            tab.width() in 24..(screenWidth * 0.65).toInt() &&
            tab.height() in 24..maxTabHeight &&
            bar.width() >= (tab.width() * 1.55).toInt() &&
            tab.left >= bar.left - 12 && tab.right <= bar.right + 12 &&
            tab.top >= bar.top - 12 &&
            tab.bottom <= bar.bottom + 12
    }

    /** Backwards-compatible alias kept clear for bottom bar checks. */
    fun isBottomNavigationTab(tab: Rect, bar: Rect): Boolean = synchronized(lock) {
        bar.width() >= screenWidth * 0.8 &&
            bar.top >= screenHeight * 0.75 && bar.bottom >= screenHeight * 0.85 &&
            isHorizontalNavigationTab(tab, bar)
    }

    /**
     * Reject empty, mostly-offscreen slide-transition boxes, and giant root
     * containers that would zoom onto `(0.5, 0.5)` instead of a real control.
     */
    fun normalizeInteractiveBounds(raw: Rect): Rect? = synchronized(lock) {
        if (raw.isEmpty || screenWidth <= 1 || screenHeight <= 1) return@synchronized null
        val clipped = Rect(raw)
        if (!clipped.intersect(0, 0, screenWidth, screenHeight)) return@synchronized null
        val rawArea = raw.width().toLong() * raw.height().toLong()
        val clippedArea = clipped.width().toLong() * clipped.height().toLong()
        if (rawArea <= 0L || clippedArea * 4L < rawArea) return@synchronized null
        val oversizedContainer =
            clipped.width() >= (screenWidth * 0.90).toInt() &&
                clipped.height() >= (screenHeight * 0.72).toInt()
        if (oversizedContainer) return@synchronized null
        clipped
    }

    /** Accept real launcher app shortcuts/dock icons, never widgets or cards. */
    fun isLauncherIcon(icon: Rect): Boolean = synchronized(lock) {
        val clipped = normalizeInteractiveBounds(icon) ?: return@synchronized false
        clipped.top >= 40 &&
            clipped.width() in (screenWidth / 12).coerceAtLeast(36)..(screenWidth / 2) &&
            clipped.height() in (screenHeight / 20).coerceAtLeast(40)..(screenHeight / 4)
    }

    /** Limit legacy bottom-dock recognition to bounded dock icons. */
    fun isDockIcon(icon: Rect): Boolean = synchronized(lock) {
        isLauncherIcon(icon) &&
            icon.top >= screenHeight * 0.8 &&
            icon.width() <= screenWidth / 3 &&
            icon.height() <= screenHeight / 5
    }

    /**
     * Records one accessibility event. Called on the service thread; must stay
     * cheap because it runs for every event while recording.
     */
    fun onEvent(event: AccessibilityEvent, bounds: () -> Rect?) {
        if (!isCollecting()) return
        val at = event.eventTime.let { if (it > 0) it else android.os.SystemClock.uptimeMillis() }
        lastEventAt.set(at)

        when (event.eventType) {
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START ->
                synchronized(lock) {
                    if (started && !paused && at >= collectingSinceUptime) {
                        flushLocked()
                        pressDownUptime = at
                        lastAcceptedClick = null
                        lastAcceptedClickSample = null
                    }
                }

            AccessibilityEvent.TYPE_TOUCH_INTERACTION_END ->
                synchronized(lock) {
                    if (at >= collectingSinceUptime && at >= pressDownUptime) {
                        flushLocked(releaseUptime = at)
                        pressDownUptime = 0L
                    }
                }

            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            -> {
                acceptClick(at, event.packageName?.toString(), bounds() ?: return, semantic = false)
            }

            // A swipe is not an interaction. Touch framing is tap-anchored, and
            // emitting a scroll position used to look like cursor motion to the
            // dwell/camera heuristics. The scroll stays in the video; it adds no
            // telemetry.
        }
    }

    /**
     * An app-specific activation with verified bounds, but no physical down/up event.
     *
     * Returns true when the activation was accepted as a tap, false when it
     * was suppressed as a duplicate of a recent same-center tap (or rejected
     * as stale/outside a session). Callers that latch per-window evaluation
     * state (generic popup inference) use this to tell a real duplicate —
     * which must not re-fire — from a conclusive emission.
     */
    fun onSemanticActivation(
        event: AccessibilityEvent,
        rect: Rect,
        onlyIfNoRecentTap: Boolean = false,
    ): Boolean = onSemanticActivation(event.eventTime, event.packageName?.toString(), rect, onlyIfNoRecentTap)

    fun onSemanticActivation(
        atUptime: Long,
        source: String?,
        rect: Rect,
        onlyIfNoRecentTap: Boolean = false,
    ): Boolean {
        val at = atUptime.takeIf { it > 0 } ?: android.os.SystemClock.uptimeMillis()
        return acceptClick(at, source, rect, semantic = true, onlyIfNoRecentTap = onlyIfNoRecentTap)
    }

    private fun acceptClick(
        at: Long,
        source: String?,
        rect: Rect,
        semantic: Boolean,
        onlyIfNoRecentTap: Boolean = false,
    ): Boolean {
        if (rect.isEmpty) return false
        return synchronized(lock) {
            if (!started || paused) return@synchronized false
            val effectiveAt = if (at < collectingSinceUptime) {
                if (semantic && collectingSinceUptime - at <= 500L) collectingSinceUptime else {
                    countSignal("stale")
                    return@synchronized false
                }
            } else {
                at
            }
            // Bounds are in the current (possibly rotated) display space;
            // the renderer addresses taps in the exporting segment's frame,
            // so bounds fit into the current segment's locked size. Between
            // an orientation change and its segment boundary that is still
            // the previous segment's frame (the fit letterboxes instead of
            // renormalizing against swapped dimensions, which would clamp
            // the far half of the screen to 1.0); the boundary re-locks to
            // the new segment and later taps map 1:1 into it.
            val mapped = CaptureGeometry.mapPoint(
                centerXpx = rect.exactCenterX().toDouble(),
                centerYpx = rect.exactCenterY().toDouble(),
                rectWidthPx = rect.width(),
                rectHeightPx = rect.height(),
                currentWidth = screenWidth,
                currentHeight = screenHeight,
                lockedWidth = lockedCaptureWidth,
                lockedHeight = lockedCaptureHeight,
            )
            val cx = mapped.cx
            val cy = mapped.cy
            val targetWidth = mapped.targetWidth
            val targetHeight = mapped.targetHeight
            val previous = lastAcceptedClick
            // A row click and a nested switch's state change may identify the
            // same activation, in either order. Never suppress a different
            // control just because it was tapped within the same half-second.
            if (previous != null && (semantic || previous.semantic) && source == previous.source) {
                val delta = abs(effectiveAt - previous.atUptime)
                val dx = abs(cx - previous.cx)
                val dy = abs(cy - previous.cy)
                val sameCenter = dx < 0.03 && dy < 0.03
                val nested = dx <= abs(targetWidth - previous.targetWidth) / 2 + 0.005 &&
                    dy <= abs(targetHeight - previous.targetHeight) / 2 + 0.005 &&
                    (targetWidth - previous.targetWidth) * (targetHeight - previous.targetHeight) >= 0
                val window = when {
                    onlyIfNoRecentTap -> FOCUS_SUPPRESS_MS
                    previous.semantic -> SEMANTIC_CONFIRMATION_MS
                    else -> SEMANTIC_DUPLICATE_MS
                }
                if ((sameCenter || nested) && delta <= window) {
                    // A semantic signal followed by its real click is now
                    // confirmed. A second real click is a new tap, even here.
                    if (!semantic) previous.semantic = false
                    return@synchronized false
                }
            }
            flushLocked()
            val click = PendingClick(cx, cy, targetWidth, targetHeight, effectiveAt, source, semantic)
            lastAcceptedClick = click
            pendingClick = click
            if (semantic) flushLocked(releaseUptime = effectiveAt)
            else handler?.postDelayed(releaseGrace, RELEASE_GRACE_MS)
            true
        }
    }

    /**
     * Marks the most recent tap as having triggered a full-screen window or
     * activity transition so the zoom scheduler can release back to wide
     * instead of holding on the old button's corner after the new page opens.
     */
    fun onWindowTransition(atUptime: Long) = synchronized(lock) {
        if (!started || paused) return@synchronized
        val at = atUptime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
        // Navigation isn't a release: extending the hold to here would count
        // the transition delay twice in the renderer.
        flushLocked()
        val sample = lastAcceptedClickSample ?: return@synchronized
        if (sample.has("screenChangedAfterMs")) return@synchronized
        val delta = at - (samples.lastOrNull()?.getLong(KEY_RAW_UPTIME) ?: return@synchronized)
        if (delta in SCREEN_TRANSITION_MIN_MS..SCREEN_TRANSITION_MAX_MS) {
            sample.put("screenChangedAfterMs", delta)
        }
    }

    /**
     * Emits the press/release pair for the tap in hand.
     *
     * Called either when a real release arrives, or — far more often — from the
     * grace timeout, in which case the release time is the click itself and the
     * press is back-dated. The output is always a *pair*: an explicit click plus
     * its `mouseup`. That is what the renderer needs to build a zoom region
     * (`getCursorPressIntervals` → `detectInteractionCandidates`); a lone click
     * also works there, but pairing costs nothing and gives the press animation
     * a real interval.
     *
     * Caller holds [lock].
     */
    private fun flushLocked(releaseUptime: Long? = null) {
        if (!started || paused) return
        val pending = pendingClick ?: return
        pendingClick = null
        // The previous tap's grace timer must never close a later tap.
        handler?.removeCallbacks(releaseGrace)

        val clickAt = pending.atUptime
        val matchWindow = if (pending.semantic) SEMANTIC_PRESS_MATCH_WINDOW_MS else PRESS_MATCH_WINDOW_MS
        val press = if (
            pressDownUptime in 1..clickAt &&
            clickAt - pressDownUptime <= matchWindow
        ) pressDownUptime else clickAt - SYNTHETIC_HOLD_MS
        val down = press.coerceAtLeast(collectingSinceUptime)
        val up = (releaseUptime ?: clickAt).coerceAtLeast(down + 1)

        val clickSample = point(
            down,
            pending.cx,
            pending.cy,
            "click",
            button = 1,
            targetWidth = pending.targetWidth,
            targetHeight = pending.targetHeight,
        )
        samples.add(clickSample)
        samples.add(point(up, pending.cx, pending.cy, "mouseup", button = 1))
        lastAcceptedClickSample = clickSample
        pressDownUptime = 0L
    }

    private fun point(
        uptime: Long,
        cx: Double,
        cy: Double,
        kind: String,
        button: Int? = null,
        targetWidth: Double? = null,
        targetHeight: Double? = null,
    ): JSONObject = JSONObject().apply {
        // Session-relative, minus any paused span, clamped at zero: a stray
        // event from before the session began must not land before the first
        // frame. This is upstream's `getCursorCaptureElapsedMs` exactly.
        put("timeMs", elapsedForLocked(uptime))
        put(KEY_RAW_UPTIME, uptime)
        put(KEY_PAUSED_TIME, pausedTotalMs)
        put("cx", (cx * 10_000).toInt() / 10_000.0)
        put("cy", (cy * 10_000).toInt() / 10_000.0)
        put("interactionType", kind)
        if (button != null) put("mouseButton", button)
        if (targetWidth != null && targetWidth > 0.0) {
            put("targetWidth", (targetWidth * 10_000).toInt() / 10_000.0)
        }
        if (targetHeight != null && targetHeight > 0.0) {
            put("targetHeight", (targetHeight * 10_000).toInt() / 10_000.0)
        }
    }

    /**
     * Video time of a wall-clock instant, in ms.
     *
     * `now - origin - pausedSoFar`, where the pause in progress (if the instant
     * falls inside one) has not been added to [pausedTotalMs] yet.
     */
    private fun elapsedForLocked(uptime: Long): Long {
        val activePause =
            if (paused && uptime > pauseStartedUptime) uptime - pauseStartedUptime else 0L
        return max(0L, uptime - sessionStartUptime - pausedTotalMs - activePause)
    }

    fun clear() = synchronized(lock) { samples.clear() }
}

/**
 * The service itself is a thin adapter: it reads the event's source bounds and
 * hands the event to [TouchTelemetry], which owns all the state.
 */
class TelemetryAccessibilityService : AccessibilityService() {

    private data class DiagReset(val header: String)
    private object DiagFinish

    private data class ClickSnapshot(
        val startedAt: Long,
        val finishedAt: Long,
        val windowId: Int,
        val packageName: String,
        val windowType: Int,
        val bounds: Map<Long, Rect>,
        /**
         * Every visible interactive node's normalized rect, collected during
         * the BFS whether or not a node id could be read for it. Popup-anchor
         * inference runs on this list purely geometrically — the hidden
         * `getSourceNodeId` reflection must never be a single point of
         * failure for it. [bounds] remains the node-id lookup for clicks.
         */
        val rects: List<PopupAnchorInference.IntRect>,
        val chromeMenu: Rect?,
        /** True iff the BFS drained its queue without hitting any cap or the time budget. */
        val complete: Boolean,
    )

    /**
     * One interactive rect handed to us directly by a WINDOW_CONTENT event's
     * own source node (no tree walk). Buffered per window as a fallback
     * anchor source when no snapshot contains the tapped control.
     */
    private data class EventRect(
        val windowId: Int,
        val packageName: String,
        val atUptime: Long,
        val rect: PopupAnchorInference.IntRect,
    )

    private val boundsRect = Rect()
    private val handler = Handler(Looper.getMainLooper())

    // Real-display size cache for [currentDisplaySizePx]: the maximum
    // window metrics go through the window manager, and accessibility
    // events can arrive hundreds of times a second during a take, so the
    // per-event path reuses a reading for a few hundred ms (rotation is
    // still tracked promptly, and taps in between are fitted into the
    // locked capture frame regardless). Segment boundaries force a
    // fresh reading.
    @Volatile
    private var cachedDisplaySizePx: Pair<Int, Int>? = null

    @Volatile
    private var cachedDisplaySizeAtUptimeMs = 0L
    private var clickSnapshots: List<ClickSnapshot> = emptyList()
    // Small bounded ring of interactive rects from WIN_CONTENT event sources,
    // keyed by windowId (insertion order, eldest window evicted first).
    // Main-thread confined like [clickSnapshots]; cleared with the click cache.
    private val recentEventRects = LinkedHashMap<Int, ArrayDeque<EventRect>>()
    @Volatile
    private var clickCacheGeneration = 0
    private var clickSnapshotsInFlight = 0
    private var clickCacheDirtySince = 0L
    private var clickCacheNeedsPrime = false
    private var lastClickSnapshotAt = 0L
    // One worker: concurrent traversals flood the target app with node
    // requests and stall the very events we are trying to capture. Builds
    // are time-boxed instead, so one slow app cannot starve later builds.
    private val clickCacheExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tap-bounds-cache").apply { isDaemon = true }
    }
    // Chrome's cold-launch root query can wait seconds inside the app. Keep
    // bounded root-only lookups off the snapshot worker and let the current
    // popup probe proceed rather than queue behind a superseded toolbar probe.
    private val chromeProbeExecutor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "tap-chrome-probe").apply { isDaemon = true }
    }
    private val clickCacheRefresh = object : Runnable {
        override fun run() {
            val active = segment
            if (active == null || TouchTelemetry.activeSegment() != active) {
                clickCacheDirtySince = 0L
                return
            }
            if (clickSnapshotsInFlight >= MAX_CONCURRENT_CACHE_BUILDS) {
                handler.postDelayed(this, 100L)
                return
            }
            clickCacheDirtySince = 0L
            clickCacheNeedsPrime = false
            lastClickSnapshotAt = SystemClock.uptimeMillis()
            startClickCacheSnapshot(active)
        }
    }
    private var segment: Long? = null
    private var keyboardPackage: String? = null
    private var lastChromeMenuWindowId: Int? = null
    // Bounded FIFO of popup windowIds already evaluated by Heuristic A, so a
    // duplicate WIN_STATE for the same open popup never re-fires. Cleared with
    // the click cache (segment change and rotation both clear it), and capped
    // so a reused windowId cannot stay blocked forever.
    private val evaluatedPopupWindowIds = LinkedHashSet<Int>()
    private var chromeMenuAnchor: Rect? = null
    private var chromeToolbarWindowId: Int? = null
    private var chromeObservedWindowId: Int? = null
    private var lastChromeProbeAt = 0L
    private class ChromeProbe(val windowId: Int, val previousId: Int?, val segment: Long, val at: Long)
    private data class ChromeTarget(val anchor: Rect?, val popup: Boolean)
    @Volatile private var pendingChromeProbe: ChromeProbe? = null
    private var unanchoredMenu: ChromeProbe? = null
    private var homeGeneration = 0
    private var visibleHomeIcons = emptyMap<String, Rect>()
    private var homePackageName: String? = null
    private var homeWindowId = -1
    private var homeEnteredAt = 0L
    private var homeClickSeen = false
    private var lastHomeRefreshAttemptAt = 0L
    private var dockSplash: DockSplash? = null
    private var lastWindowPackage: String? = null
    private var lastActivityClass: String? = null
    private var lastExternalWindowOpenAt = 0L
    private var lastFocusedPackage: String? = null
    private var lastFocusedRect: Rect? = null
    private var lastFocusedAt = 0L
    private var cachedHomePackages: Set<String>? = null
    @Volatile private var cachedLaunchLabels: Map<String, String>? = null
    private var launchLabelsInFlight = false
    private val launchLabelExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tap-launch-labels").apply { isDaemon = true }
    }

    // DEBUG-only raw event dump (cache/touch-diag.txt) for diagnosing taps
    // that never became telemetry on a real device. Lines are built on the
    // service thread but written on [diagExecutor], mirroring
    // [clickCacheExecutor]: nothing here may block the accessibility main
    // thread or walk the node tree. Only lengths of text/contentDescription
    // are recorded, never the strings themselves. [diagActive] and
    // [diagSessionStartUptime] are main-thread confined (session changes
    // arrive via [updateSegment] on the handler); [diagQueue] and
    // [diagScheduled] are guarded by [diagLock]; [diagWriter] is only
    // touched by the diag thread.
    private val diagLock = Any()
    private val diagQueue = ArrayDeque<Any>()
    private var diagScheduled = false
    @Volatile private var diagActive = false
    private var diagSessionStartUptime = 0L
    @Volatile private var diagCapped = false
    private val diagOffered = AtomicInteger(0)
    private val diagRect = Rect()
    private val diagExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "touch-diag").apply { isDaemon = true }
    }
    private var diagWriter: java.io.BufferedWriter? = null

    private data class DockSplash(val target: String, val atUptime: Long)

    // Android 16 can bind twice when a pending process restart races a
    // Settings toggle. Both bindings use the same framework client. The losing
    // binding's reset clears the winning connection *after* onServiceConnected,
    // without calling onUnbind. Android then drops events before our callback.
    //
    // The framework dispatches initialization through this service's main
    // executor. Keep only the task that actually called onServiceConnected,
    // for one short startup check. Never retry events or change system settings.
    //
    // A reset can also arrive well after startup (the 00:26 Nord 5 take
    // passed the start check, then received almost no callbacks). Retain
    // that initialization task and let a watchdog re-check the live
    // subscription for the life of this binding, replaying it only while
    // the user still has this service enabled and Android still lists it
    // as bound. A heartbeat on the same handler lets a second thread log
    // the main thread's stack if event handling ever stalls silently.
    private var initializing: Runnable? = null
    private var startupCheck: Runnable? = null
    private var connecting: Runnable? = null
    @Volatile private var awaitingConnection = true
    @Volatile private var awaitingRecoveryEvent = false
    @Volatile private var recoveryRequestedAt = 0L
    @Volatile private var lastBeatUptime = 0L
    @Volatile private var beatRunning = false
    @Volatile private var serviceDestroyed = false
    private var stallLogged = false

    private val subscriptionWatch = object : Runnable {
        override fun run() {
            watchSubscription()
            val interval = if (segment != null) SUBSCRIPTION_WATCH_MS else SUBSCRIPTION_WATCH_IDLE_MS
            handler.postDelayed(this, interval)
        }
    }

    private val beat = object : Runnable {
        override fun run() {
            lastBeatUptime = SystemClock.uptimeMillis()
            if (beatRunning) handler.postDelayed(this, BEAT_MS)
        }
    }

    override fun getMainExecutor(): Executor {
        val main = super.getMainExecutor()
        if (Build.VERSION.SDK_INT != 36) return main
        return Executor { task ->
            // Label every framework task: a duplicate bind can deliver its
            // initialization after another connection already finished.
            main.execute {
                initializing = task
                try {
                    task.run()
                } catch (error: RuntimeException) {
                    // A dead server-side connection can throw out of the
                    // framework's init task. Contain it here: crashing this
                    // process would only mark Tap focus crashed for longer.
                    Log.w("TelemetryService", "framework task failed", error)
                    TouchTelemetry.countSignal("taskError")
                } finally {
                    initializing = null
                }
            }
        }
    }

    // A healthy fresh binding may be completely quiet until the first tap.
    // After a duplicate reset, require proof that dispatch actually resumed.
    internal fun canReceiveTaps(): Boolean = !awaitingRecoveryEvent && hasTapSubscription()

    private fun hasTapSubscription(): Boolean = try {
        val events = serviceInfo?.eventTypes ?: 0
        events and AccessibilityEvent.TYPE_VIEW_CLICKED != 0
    } catch (_: RuntimeException) {
        false
    }

    private fun watchSubscription() {
        if (awaitingConnection || hasTapSubscription()) return
        val connect = connecting ?: return
        if (!stillBound()) return
        val now = SystemClock.uptimeMillis()
        if (awaitingRecoveryEvent && now - recoveryRequestedAt < RECOVERY_RETRY_MS) return
        awaitingRecoveryEvent = true
        recoveryRequestedAt = now
        TouchTelemetry.countSignal("subscriptionLost")
        Log.w("TelemetryService", "tap subscription lost; retrying initialization")
        try {
            connect.run()
        } catch (error: RuntimeException) {
            Log.w("TelemetryService", "could not restore tap subscription", error)
        }
    }

    private fun stillBound(): Boolean = try {
        val target = ComponentName(this, TelemetryAccessibilityService::class.java)
        isEnabled(this) && getSystemService(AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_GENERIC)
            .any { ComponentName.unflattenFromString(it.id) == target }
    } catch (_: RuntimeException) {
        false
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        awaitingConnection = false
        startupCheck?.let(handler::removeCallbacks)
        startupCheck = null
        val connect = initializing
        if (connect != null) connecting = connect
        if (connect != null) {
            val check = Runnable {
                startupCheck = null
                if (hasTapSubscription()) {
                    publishConnection()
                } else if (stillBound()) {
                    // Only the original, still-enabled binding can be retried.
                    // This runs outside the executor wrapper, so a retry cannot
                    // schedule itself. Re-check the real subscription below.
                    Log.w("TelemetryService", "duplicate binding reset; retrying initialization")
                    awaitingRecoveryEvent = true
                    recoveryRequestedAt = SystemClock.uptimeMillis()
                    try {
                        connect.run()
                    } catch (error: RuntimeException) {
                        Log.w("TelemetryService", "could not restore tap subscription", error)
                    }
                }
            }
            startupCheck = check
            handler.postDelayed(check, 180L)
        } else if (hasTapSubscription()) {
            publishConnection()
        }
    }

    /**
     * The *real* display size in px, matching
     * `ScreenCaptureService.displayMetrics()`: `maximumWindowMetrics`
     * bounds on API 30+, then the default display's real metrics, then
     * `resources.displayMetrics` last. `resources.displayMetrics` follows
     * this service's window on API 30+ and can report a window size
     * instead of the display accessibility bounds live in, which made
     * rotation tracking compare apples to oranges.
     */
    private fun currentDisplaySizePx(forceRefresh: Boolean = false): Pair<Int, Int> {
        val cached = cachedDisplaySizePx
        val nowMs = SystemClock.uptimeMillis()
        if (!forceRefresh && cached != null &&
            nowMs - cachedDisplaySizeAtUptimeMs < DISPLAY_SIZE_CACHE_MS
        ) {
            return cached
        }
        val size = queryRealDisplaySizePx()
        cachedDisplaySizePx = size
        cachedDisplaySizeAtUptimeMs = nowMs
        return size
    }

    private fun queryRealDisplaySizePx(): Pair<Int, Int> {
        val bounds = try {
            val wm = getSystemService(WindowManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                wm?.maximumWindowMetrics?.bounds
            } else {
                null
            }
        } catch (error: Throwable) {
            Log.w("TelemetryService", "maximumWindowMetrics unavailable", error)
            null
        }
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            return bounds.width() to bounds.height()
        }
        val real = DisplayMetrics()
        @Suppress("DEPRECATION")
        val display: Display? = getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        display?.getRealMetrics(real)
        if (real.widthPixels > 0 && real.heightPixels > 0) {
            return real.widthPixels to real.heightPixels
        }
        val metrics = resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun publishConnection() {
        val displaySize = currentDisplaySizePx(forceRefresh = true)
        // Current size only: connecting is not a take, and must never clobber
        // a capture lock an in-flight session already holds. The capture
        // service locks geometry via setScreenSize at take start.
        TouchTelemetry.setCurrentDisplaySize(displaySize.first, displaySize.second)
        TouchTelemetry.attach(handler)
        TelemetryConnection.markConnected(this)
        // Warm the launcher-label cache now, on a background thread, so the
        // first Home event of a take never pays the loading cost inline.
        resolveLaunchLabels()
        beatRunning = false
        handler.removeCallbacks(beat)
        handler.removeCallbacks(subscriptionWatch)
        handler.postDelayed(subscriptionWatch, SUBSCRIPTION_WATCH_IDLE_MS)
        // The session boundary belongs to capture, not to this service: taps
        // only become telemetry while a recording is running, and their times
        // are relative to the first encoded frame. Connecting here used to open
        // a session so the spike could observe taps; that now produces a
        // timeline that no video is aligned to.
        Log.i("TelemetryService", "connected, screen ${displaySize.first}x${displaySize.second}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (awaitingRecoveryEvent) awaitingRecoveryEvent = false
        try {
            handleAccessibilityEvent(event)
        } catch (error: RuntimeException) {
            TouchTelemetry.countSignal("error")
            // One vendor view's stale or malformed node must not crash the
            // system-bound service and make Android mark tap tracking failed.
            Log.w("TelemetryService", "ignored accessibility event after error", error)
        }
    }

    internal fun refreshSegment() {
        handler.post {
            if (!awaitingConnection) updateSegment(TouchTelemetry.activeSegment())
        }
    }

    private fun updateSegment(active: Long?) {
        if (active != segment) {
            val previousSegment = segment
            segment = active
            clearClickCache()
            clearHome()
            clearChrome()
            lastFocusedPackage = null
            lastFocusedRect = null
            lastFocusedAt = 0L
            lastWindowPackage = null
            lastActivityClass = null
            lastExternalWindowOpenAt = 0L
            keyboardPackage = if (active == null) null else {
                runCatching {
                    Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
                        ?.substringBefore('/')
                }.getOrNull()
            }
            // Rebuild the visible controls if recording resumed or the system
            // rebound us while an app was already open on a static screen.
            if (active != null) {
                val displaySize = currentDisplaySizePx(forceRefresh = true)
                // Current size, not a new lock: a segment start (e.g. after a
                // pause during which the device rotated) must keep the take's
                // locked capture geometry. Bounds caches were just cleared
                // above for the segment change.
                TouchTelemetry.setCurrentDisplaySize(displaySize.first, displaySize.second)
                scheduleClickCacheRefresh()
                // Fresh take (or a direct segment switch): restart the DEBUG
                // dump. A resume after pause keeps the same file and header.
                if (!diagActive || previousSegment != null) {
                    resetDiagSession(active, displaySize)
                }
                if (!beatRunning) {
                    beatRunning = true
                    lastBeatUptime = SystemClock.uptimeMillis()
                    handler.removeCallbacks(beat)
                    handler.post(beat)
                }
            } else {
                beatRunning = false
                handler.removeCallbacks(beat)
                // A pause keeps the session (and its dump) open; only a real
                // stop flushes and closes touch-diag.txt.
                if (!TouchTelemetry.hasSession()) finishDiagSession()
            }
        }
    }

    private fun handleAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // Diag probe (see telemetry_accessibility.xml): count and log it,
            // then stop before updateSegment — no segment handling, rotation
            // tracking, or snapshot refresh may run off a windows-changed
            // notification. One bounded exception: a newly *added* panel
            // window while recording is probed for generic popup inference.
            // That catches popups 27–50 ms before their WIN_STATE and
            // non-focusable Compose popups that never emit one. Zero tree
            // walks: package/type/bounds come from the windows list.
            TouchTelemetry.countSignal("windowsChanged")
            offerDiagLine(event, "windowsDiag")
            val added = try {
                event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_ADDED != 0
            } catch (_: RuntimeException) {
                false
            }
            if (added && event.windowId >= 0 && TouchTelemetry.activeSegment() != null) {
                try {
                    val window = windows.firstOrNull { it.id == event.windowId }
                    val type = window?.type
                    // Panel/sub-panel a11y window types are not exposed in
                    // the compileSdk stub, so gate on "not a plain
                    // application window": IME/system/own/Chrome packages
                    // are excluded below, and isQualifyingPopup geometry
                    // inside observeGenericPopup rejects anything that is
                    // not popup-shaped.
                    if (type != null && type != AccessibilityWindowInfo.TYPE_APPLICATION) {
                        var pkg = event.packageName?.toString()
                        @Suppress("DEPRECATION")
                        val winRoot = try {
                            window?.root
                        } catch (_: RuntimeException) {
                            null
                        }
                        if (winRoot != null) {
                            try {
                                winRoot.packageName?.toString()?.let { pkg = it }
                            } catch (_: RuntimeException) {
                                // Keep the event package.
                            } finally {
                                @Suppress("DEPRECATION")
                                winRoot.recycle()
                            }
                        }
                        if (pkg != null && pkg != packageName && pkg != CHROME &&
                            pkg != keyboardPackage && pkg !in SYSTEM_PACKAGES
                        ) {
                            val atUptime = event.eventTime.takeIf { it > 0L }
                                ?: SystemClock.uptimeMillis()
                            val size = currentDisplaySizePx()
                            observeGenericPopup(
                                event, pkg, atUptime, size.first, size.second,
                                resources.displayMetrics.density,
                            )
                        }
                    }
                } catch (_: RuntimeException) {
                    // Popup probing must never break event handling.
                }
            }
            return
        }
        val active = TouchTelemetry.activeSegment()
        updateSegment(active)
        // The gate below must mirror the drop decisions further down: it is
        // both the aggregate counter source and the DEBUG dump annotation.
        // The SoftInputWindow branch is special-handled there, so it counts
        // as passed rather than filteredKb.
        var diagGate = "passed"
        val diagPkg = event.packageName?.toString()
        when {
            active == null -> diagGate = "inactive"
            event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START ||
                event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_END -> {
                diagGate = "touchShortcut"
                TouchTelemetry.countSignal("touchEvents")
            }
            diagPkg == null -> {
                diagGate = "nullPkg"
                TouchTelemetry.countSignal("nullPkg")
            }
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                event.className?.toString() == "android.inputmethodservice.SoftInputWindow" -> diagGate = "passed"
            diagPkg == keyboardPackage -> {
                diagGate = "filteredKb"
                TouchTelemetry.countSignal("filteredKb")
            }
            diagPkg == packageName -> {
                diagGate = "filteredOwn"
                TouchTelemetry.countSignal("filteredOwn")
            }
            diagPkg in SYSTEM_PACKAGES -> {
                diagGate = "filteredSys"
                TouchTelemetry.countSignal("filteredSys")
            }
        }
        offerDiagLine(event, diagGate)
        // Even bounds and control IDs are read only during active capture.
        if (active == null) return
        TouchTelemetry.countSignal("events")
        // Rotation changes the space every bound below is read in. Track the
        // current size on every event rather than only on window-state
        // changes: apps that handle configuration changes themselves may
        // never emit one. The locked capture size is untouched —
        // normalization fits current bounds into it — and bounds cached in
        // the previous orientation are stale. The size comes from the
        // real-display metrics (see [currentDisplaySizePx]), cached for a
        // few hundred ms because events can arrive far faster than the
        // display can rotate.
        val displaySize = currentDisplaySizePx()
        if (TouchTelemetry.setCurrentDisplaySize(displaySize.first, displaySize.second)) {
            Log.i(
                "TelemetryService",
                "display size now ${displaySize.first}x${displaySize.second}; dropped cached bounds",
            )
            clearClickCache()
            clearHome()
            clearChrome()
            lastFocusedPackage = null
            lastFocusedRect = null
            lastFocusedAt = 0L
        }
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START ||
            event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_END
        ) {
            TouchTelemetry.onEvent(event) { null }
            return
        }
        // Our own controls and the system UI are not part of the demo. The
        // notification's Pause/Stop taps used to become zoom regions at the end
        // of every take; they are recorded in the video, not as interactions.
        val source = event.packageName?.toString() ?: return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.className?.toString() == "android.inputmethodservice.SoftInputWindow"
        ) {
            // Opening an IME is not navigation. Preserve the focused field's
            // identity even when keyboard startup takes longer than a tap.
            keyboardPackage = source
            imeOpenedInputBounds(event, source)?.let { (at, targetPkg, rect) ->
                TouchTelemetry.onSemanticActivation(at, targetPkg, rect, onlyIfNoRecentTap = true)
            }
            return
        }
        if (source == keyboardPackage || source == packageName || source in SYSTEM_PACKAGES) return
        TouchTelemetry.countSignal("external")
        // Keep a small in-memory map of clickable node bounds for the active
        // external window. It lets a click with a stale/missing source recover
        // its bounds from the pre-click snapshot without reading touch input.
        // A scrolling list can invalidate the tree continuously. Only
        // coalesce background updates for a window we already covered.
        val current = clickSnapshots.firstOrNull()
        val paneChanged = event.contentChangeTypes and PANE_CHANGES != 0
        val contentOnly = event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            current != null && current.windowId == event.windowId && current.packageName == source &&
            event.contentChangeTypes and CONTROL_STATE_CHANGES == 0 && !paneChanged
        scheduleClickCacheRefresh(contentOnly)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            TouchTelemetry.countSignal("windows")
            handleHomeTransition(event, source)
            updateWindowTransitions(event, source)
            // Heuristic A: generic popup anchors for every app except Chrome,
            // whose verified id-based menu path must not double-emit.
            if (source != CHROME) {
                val atUptime = event.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
                observeGenericPopup(
                    event, source, atUptime, displaySize.first, displaySize.second,
                    resources.displayMetrics.density,
                )
            }
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            -> {
                TouchTelemetry.countSignal("clicks")
                val direct = boundsOf(event)
                if (direct != null) {
                    if (cachedClickBounds(event) != null) TouchTelemetry.countSignal("cacheMatch")
                    TouchTelemetry.onEvent(event) { direct }
                    TouchTelemetry.countSignal("bounded")
                    if (source in resolveHomePackages()) homeClickSeen = true
                } else {
                    val cached = cachedClickBounds(event)
                    if (cached != null) {
                        TouchTelemetry.countSignal("cachedSource")
                        TouchTelemetry.onEvent(event) { cached }
                        TouchTelemetry.countSignal("bounded")
                        if (source in resolveHomePackages()) homeClickSeen = true
                    } else {
                        TouchTelemetry.countSignal("clickPending")
                        scheduleClickCacheRetry(event, source)
                    }
                }
            }

            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                TouchTelemetry.countSignal("focused")
                focusedInputBounds(event, source)?.let { rect ->
                    TouchTelemetry.countSignal("focusedAccepted")
                    TouchTelemetry.onSemanticActivation(event, rect, onlyIfNoRecentTap = true)
                }
            }

            AccessibilityEvent.TYPE_VIEW_SELECTED -> {
                TouchTelemetry.countSignal("selections")
                selectedTabBounds(event)?.let {
                    TouchTelemetry.countSignal("tabs")
                    TouchTelemetry.onSemanticActivation(event, it)
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // Buffer this event's own interactive source rect (no tree
                // walk): a later popup may need it when every snapshot missed
                // the tapped control. Also gives a still-empty Home icon map
                // another chance to settle once Home content actually arrives.
                recordEventRect(event, source, displaySize.first, displaySize.second)
                if (homePackageName == source && visibleHomeIcons.isEmpty()) {
                    maybeRefreshHomeIcons(source)
                }
                if (source == CHROME) {
                    val now = SystemClock.uptimeMillis()
                    if (event.windowId != chromeObservedWindowId ||
                        (chromeMenuAnchor == null && now - lastChromeProbeAt >= 250L)
                    ) {
                        lastChromeProbeAt = now
                        observeChromeWindow(event)
                    }
                }
                toggledControlBounds(event)?.let { rect ->
                    TouchTelemetry.onSemanticActivation(event, rect)
                }
            }

            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> if (source == CHROME) observeChromeWindow(event)
        }
    }

    // --- DEBUG-only touch-diag.txt (see the field block above) ------------

    private fun resetDiagSession(segmentId: Long, displaySize: Pair<Int, Int>) {
        if (!BuildConfig.DEBUG) return
        diagSessionStartUptime = segmentId
        diagOffered.set(1)
        diagCapped = false
        diagActive = true
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "-"
        val eventTypes = try {
            serviceInfo?.eventTypes ?: 0
        } catch (_: RuntimeException) {
            0
        }
        val header = "# touch-diag v1 wallMs=${System.currentTimeMillis()} " +
            "uptimeMs=$segmentId pkg=$packageName version=$version " +
            "display=${displaySize.first}x${displaySize.second} " +
            "keyboardPkg=${keyboardPackage ?: "-"} " +
            "eventTypes=0x${eventTypes.toString(16)} taps=${hasTapSubscription()}"
        enqueueDiag(DiagReset(header))
    }

    private fun finishDiagSession() {
        if (!BuildConfig.DEBUG || !diagActive) return
        diagActive = false
        enqueueDiag(DiagFinish)
    }

    private fun enqueueDiag(item: Any) {
        var submit = false
        synchronized(diagLock) {
            diagQueue.addLast(item)
            if (!diagScheduled) {
                diagScheduled = true
                submit = true
            }
        }
        if (submit) {
            try {
                diagExecutor.execute(diagDrain)
            } catch (_: RuntimeException) {
                synchronized(diagLock) { diagScheduled = false }
            }
        }
    }

    private val diagDrain = Runnable {
        while (true) {
            val batch = synchronized(diagLock) {
                if (diagQueue.isEmpty()) {
                    diagScheduled = false
                    null
                } else {
                    val drained = diagQueue.toList()
                    diagQueue.clear()
                    drained
                }
            } ?: break
            for (item in batch) {
                try {
                    when (item) {
                        is DiagReset -> {
                            diagWriter?.close()
                            val file = java.io.File(cacheDir, DIAG_FILE)
                            diagWriter = java.io.BufferedWriter(java.io.FileWriter(file, false))
                            diagWriter?.write(item.header)
                            diagWriter?.newLine()
                        }
                        DiagFinish -> {
                            diagWriter?.write("# END offered=${diagOffered.get()} capped=$diagCapped")
                            diagWriter?.newLine()
                            diagWriter?.flush()
                            diagWriter?.close()
                            diagWriter = null
                        }
                        is String -> {
                            var writer = diagWriter
                            if (writer == null) {
                                val file = java.io.File(cacheDir, DIAG_FILE)
                                writer = java.io.BufferedWriter(java.io.FileWriter(file, true))
                                diagWriter = writer
                            }
                            writer.write(item)
                            writer.newLine()
                        }
                    }
                } catch (_: Exception) {
                    // Diagnostics must never break tap tracking.
                }
            }
            try {
                diagWriter?.flush()
            } catch (_: Exception) {
                // Diagnostics must never break tap tracking.
            }
        }
    }

    private fun offerDiagLine(event: AccessibilityEvent, gate: String) {
        if (!BuildConfig.DEBUG || !diagActive) return
        val line = buildDiagLine(event, gate) ?: return
        offerDiagText(line)
    }

    /**
     * Enqueues a pre-built DEBUG diag line under the same line cap as event
     * lines. Safe from any thread (snapshot builds run on the cache worker);
     * lengths/numbers/window ids only, never view content.
     */
    private fun offerDiagText(line: String) {
        if (!BuildConfig.DEBUG || !diagActive) return
        if (diagOffered.incrementAndGet() > DIAG_MAX_LINES) {
            if (!diagCapped) {
                diagCapped = true
                enqueueDiag("# CAPPED maxLines=$DIAG_MAX_LINES")
            }
            return
        }
        enqueueDiag(line)
    }

    private fun diagTypeName(type: Int): String = when (type) {
        AccessibilityEvent.TYPE_VIEW_CLICKED -> "CLICKED"
        AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "LONG_CLICKED"
        AccessibilityEvent.TYPE_VIEW_SELECTED -> "SELECTED"
        AccessibilityEvent.TYPE_VIEW_FOCUSED -> "FOCUSED"
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "WIN_STATE"
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "WIN_CONTENT"
        AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> "TOUCH_START"
        AccessibilityEvent.TYPE_TOUCH_INTERACTION_END -> "TOUCH_END"
        AccessibilityEvent.TYPE_VIEW_SCROLLED -> "SCROLLED"
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> "TEXT_CHANGED"
        AccessibilityEvent.TYPE_WINDOWS_CHANGED -> "WINDOWS"
        AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> "NOTIF"
        else -> "0x" + type.toString(16)
    }

    /**
     * One compact line per event. Reads only this event's own source node
     * (recycled below) — no child/parent walks — and never the text or
     * description strings, only their lengths.
     */
    private fun buildDiagLine(event: AccessibilityEvent, gate: String): String? {
        return try {
            val eventTime = event.eventTime
            val effective = eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
            val pkg = event.packageName?.toString()?.replace(' ', '_') ?: "-"
            val cls = event.className?.toString()?.replace(' ', '_') ?: "-"
            val textLen = try {
                event.text?.sumOf { it.length } ?: 0
            } catch (_: RuntimeException) {
                -1
            }
            val descLen = try {
                event.contentDescription?.length ?: 0
            } catch (_: RuntimeException) {
                -1
            }
            val act = try {
                event.action
            } catch (_: RuntimeException) {
                -1
            }
            val source = try {
                event.source
            } catch (_: RuntimeException) {
                null
            }
            var srcCls = "-"
            var srcId = "-"
            var srcBounds = "-"
            var srcFlags = "-"
            if (source != null) {
                try {
                    srcCls = source.className?.toString()?.replace(' ', '_') ?: "-"
                    srcId = source.viewIdResourceName?.replace(' ', '_') ?: "-"
                    source.getBoundsInScreen(diagRect)
                    srcBounds = "${diagRect.left},${diagRect.top},${diagRect.right},${diagRect.bottom}"
                    val flags = StringBuilder()
                    if (source.isClickable) flags.append('C')
                    if (source.isLongClickable) flags.append('L')
                    if (source.isFocusable) flags.append('F')
                    if (source.isSelected) flags.append('S')
                    if (source.isCheckable) flags.append('K')
                    if (source.isVisibleToUser) flags.append('V')
                    if (flags.isNotEmpty()) srcFlags = flags.toString()
                } catch (_: RuntimeException) {
                    // A stale source keeps the "-" placeholders above.
                } finally {
                    @Suppress("DEPRECATION")
                    source.recycle()
                }
            }
            // TYPE_WINDOWS_CHANGED carries its payload in windowChanges, not
            // contentChangeTypes (windowChanges needs API 28; minSdk is 29).
            val chg = if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                event.windowChanges
            } else {
                event.contentChangeTypes
            }
            "relMs=${effective - diagSessionStartUptime} eventTime=$eventTime " +
                "type=${diagTypeName(event.eventType)} pkg=$pkg cls=$cls " +
                "winId=${event.windowId} act=$act " +
                "chg=0x${chg.toString(16)} gate=$gate " +
                "textLen=$textLen descLen=$descLen srcNull=${source == null} " +
                "srcCls=$srcCls srcId=$srcId srcBounds=$srcBounds srcFlags=$srcFlags"
        } catch (_: RuntimeException) {
            null
        }
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        disconnect("unbound")
        return super.onUnbind(intent)
    }

    override fun onCreate() {
        super.onCreate()
        Thread({
            while (!serviceDestroyed) {
                try {
                    Thread.sleep(if (beatRunning) 1_000L else 2_500L)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (!beatRunning) {
                    stallLogged = false
                    continue
                }
                val age = SystemClock.uptimeMillis() - lastBeatUptime
                if (age > STALL_THRESHOLD_MS) {
                    if (!stallLogged) {
                        stallLogged = true
                        TouchTelemetry.countSignal("mainStall")
                        val stack = handler.looper.thread.stackTrace
                            .joinToString("\n") { "  at $it" }
                        Log.wtf(
                            "TelemetryService",
                            "telemetry main thread stalled ${age}ms\n$stack",
                        )
                        // Logcat rotates quickly on this device; keep the
                        // last stall on disk so it survives the take.
                        if (BuildConfig.DEBUG) runCatching {
                            java.io.File(cacheDir, "last-main-stall.txt")
                                .writeText("ageMs=$age\n$stack\n")
                        }
                    }
                } else {
                    stallLogged = false
                }
            }
        }, "tap-stall-watch").apply { isDaemon = true }.start()
    }

    override fun onDestroy() {
        serviceDestroyed = true
        disconnect("destroyed")
        finishDiagSession()
        diagExecutor.shutdown()
        clickCacheExecutor.shutdownNow()
        chromeProbeExecutor.shutdownNow()
        launchLabelExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun disconnect(reason: String) {
        startupCheck?.let(handler::removeCallbacks)
        startupCheck = null
        handler.removeCallbacks(subscriptionWatch)
        handler.removeCallbacks(beat)
        beatRunning = false
        connecting = null
        recoveryRequestedAt = 0L
        awaitingConnection = true
        awaitingRecoveryEvent = false
        TelemetryConnection.markDisconnected(this, reason)
        updateSegment(null)
    }

    private fun clearClickCache() {
        clickCacheGeneration++
        clickSnapshots = emptyList()
        recentEventRects.clear()
        // Segment changes and rotations both reach here; bounds cached in the
        // previous space are stale, and so is every evaluated popup windowId.
        evaluatedPopupWindowIds.clear()
        clickCacheDirtySince = 0L
        clickCacheNeedsPrime = false
        lastClickSnapshotAt = 0L
        handler.removeCallbacks(clickCacheRefresh)
    }

    private fun scheduleClickCacheRefresh(contentOnly: Boolean = false) {
        if (TouchTelemetry.activeSegment() == null) return
        val now = SystemClock.uptimeMillis()
        if (clickCacheDirtySince == 0L) clickCacheDirtySince = now
        // A content notification following a transition must not demote
        // its pending prime. Keep a bounded refresh even on a live feed.
        if (!contentOnly) clickCacheNeedsPrime = true
        val quiet = if (clickCacheNeedsPrime) CLICK_CACHE_QUIET_MS else CONTENT_QUIET_MS
        val maxWait = if (clickCacheNeedsPrime) CLICK_CACHE_MAX_WAIT_MS else CONTENT_MAX_WAIT_MS
        val interval = if (clickCacheNeedsPrime) CLICK_CACHE_MIN_INTERVAL_MS else CONTENT_MIN_INTERVAL_MS
        val due = minOf(clickCacheDirtySince + maxWait, maxOf(now + quiet, lastClickSnapshotAt + interval))
        handler.removeCallbacks(clickCacheRefresh)
        handler.postAtTime(clickCacheRefresh, due)
    }

    private fun startClickCacheSnapshot(active: Long) {
        val generation = clickCacheGeneration
        val keyboard = keyboardPackage
        clickSnapshotsInFlight++
        clickCacheExecutor.execute {
            val snapshot = try {
                buildClickSnapshot(active, generation, keyboard)
            } catch (_: RuntimeException) {
                TouchTelemetry.countSignal("cacheSnapshotError")
                null
            }
            // Publish on the service thread so a pause, stop or disconnect
            // cannot clear the cache between our generation check and write.
            handler.post {
                clickSnapshotsInFlight = (clickSnapshotsInFlight - 1).coerceAtLeast(0)
                if (snapshot == null || generation != clickCacheGeneration ||
                    active != TouchTelemetry.activeSegment()
                ) return@post
                // A popup-panel snapshot must never overwrite/evict the
                // underlying TYPE_APPLICATION snapshot: popup inference needs
                // the window *behind* the popup, and panel builds (triggered
                // by the popup's own WIN_CONTENT) would otherwise push it out
                // of the bounded list within a second of the popup opening.
                val hasAppSnapshot = clickSnapshots.any {
                    it.windowType == AccessibilityWindowInfo.TYPE_APPLICATION
                }
                if (snapshot.windowType != AccessibilityWindowInfo.TYPE_APPLICATION &&
                    hasAppSnapshot
                ) {
                    // Keep the underlying app snapshot; drop this panel build.
                } else {
                    clickSnapshots = (listOf(snapshot) + clickSnapshots).take(MAX_CLICK_SNAPSHOTS)
                }
                if (chromeMenuAnchor == null && snapshot.chromeMenu != null &&
                    (lastWindowPackage == null || lastWindowPackage == CHROME)
                ) {
                    rememberChromeToolbar(snapshot.windowId, snapshot.chromeMenu)
                }
                TouchTelemetry.countSignal("cacheSnapshots")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveExternalAppRoot(
        keyboard: String?,
    ): Triple<AccessibilityNodeInfo, String, Int>? {
        fun isExternal(pkg: String?): Boolean =
            pkg != null && pkg != this.packageName && pkg != keyboard && pkg !in SYSTEM_PACKAGES

        val active = rootInActiveWindow
        if (active != null) {
            val pkg = active.packageName?.toString()
            if (isExternal(pkg)) {
                // Record the window type so a panel snapshot can be told
                // apart from the underlying application window at publish
                // time. Graceful fallback: unknown type counts as an app.
                val type = try {
                    windows.firstOrNull { it.id == active.windowId }?.type
                        ?: AccessibilityWindowInfo.TYPE_APPLICATION
                } catch (_: RuntimeException) {
                    AccessibilityWindowInfo.TYPE_APPLICATION
                }
                return Triple(active, pkg!!, type)
            }
            active.recycle()
        }
        // When an IME (e.g. Gboard) or system overlay owns focus,
        // rootInActiveWindow returns it instead of the app behind it.
        // Fall back to the topmost visible external application window so
        // search results and suggestions keep getting cached while typing.
        val appWindows = windows
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { (if (it.isActive) 2 else 0) + (if (it.isFocused) 1 else 0) }
        for (window in appWindows) {
            val candidate = try {
                window.root
            } catch (_: RuntimeException) {
                null
            } ?: continue
            val pkg = candidate.packageName?.toString()
            if (isExternal(pkg)) {
                return Triple(candidate, pkg!!, AccessibilityWindowInfo.TYPE_APPLICATION)
            }
            candidate.recycle()
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun buildClickSnapshot(active: Long, generation: Int, keyboard: String?): ClickSnapshot? {
        fun isCurrent() = generation == clickCacheGeneration && active == TouchTelemetry.activeSegment()
        if (!isCurrent()) return null
        val startedAt = SystemClock.uptimeMillis()
        val (root, packageName, windowType) = resolveExternalAppRoot(keyboard) ?: return null
        val windowId = root.windowId
        val bounds = HashMap<Long, Rect>()
        val rects = ArrayList<PopupAnchorInference.IntRect>()
        var chromeMenu: Rect? = null
        // Breadth-first: toolbar and tab controls are shallow, while a
        // depth-first walk can spend the whole node budget inside one deep
        // loading subtree (cold Play Store) and capture nothing.
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(root)
        var visited = 0
        var timedOut = false
        var complete = false
        val deadline = startedAt + CLICK_CACHE_BUILD_BUDGET_MS
        try {
            while (queue.isNotEmpty() &&
                visited < MAX_CLICK_CACHE_NODES &&
                bounds.size < MAX_CLICK_CACHE_ENTRIES
            ) {
                if (!isCurrent()) return null
                if (SystemClock.uptimeMillis() >= deadline) {
                    timedOut = true
                    break
                }
                val node = queue.removeFirst()
                visited++
                try {
                    if (node.isVisibleToUser &&
                        (node.isClickable || node.isLongClickable || node.isCheckable)
                    ) {
                        val raw = Rect().also(node::getBoundsInScreen)
                        val normalized = TouchTelemetry.normalizeInteractiveBounds(raw)
                        if (normalized != null) {
                            // Reflection-free: every normalized rect is kept
                            // for popup inference even when no node id could
                            // be read for this node.
                            rects.add(
                                PopupAnchorInference.IntRect(
                                    normalized.left, normalized.top,
                                    normalized.right, normalized.bottom,
                                ),
                            )
                            nodeSourceNodeId(node)?.let { bounds[it] = normalized }
                            if (packageName == CHROME && node.isClickable &&
                                node.viewIdResourceName == "$CHROME:id/menu_button"
                            ) chromeMenu = normalized
                        }
                    }
                    // Charge queued nodes too. Fetching children is the costly
                    // part: one wide node used to issue up to 64 requests even
                    // after the time budget expired or capture was paused.
                    val remaining = MAX_CLICK_CACHE_NODES - visited - queue.size
                    val childCount = minOf(node.childCount, MAX_CLICK_CACHE_CHILDREN, remaining)
                    for (i in 0 until childCount) {
                        if (!isCurrent()) return null
                        if (SystemClock.uptimeMillis() >= deadline) {
                            timedOut = true
                            break
                        }
                        try {
                            val child = node.getChild(i) ?: continue
                            queue.addLast(child)
                        } catch (_: RuntimeException) {
                            // A vendor node can disappear during a content update.
                        }
                    }
                } catch (_: RuntimeException) {
                    // Keep the rest of the snapshot when one node is transient.
                } finally {
                    node.recycle()
                }
            }
            // Complete iff the queue drained on its own: no time-budget hit
            // and no node/entry cap left nodes unvisited behind us.
            complete = !timedOut && queue.isEmpty()
        } finally {
            while (queue.isNotEmpty()) queue.removeFirst().recycle()
        }
        if (bounds.isEmpty() && rects.isEmpty() && chromeMenu == null) {
            if (timedOut) TouchTelemetry.countSignal("cacheTimeout")
            return null
        }
        // Keep a time-boxed partial snapshot: some current bounds are far
        // better than none when the app is slow to answer node queries.
        if (timedOut) TouchTelemetry.countSignal("cachePartial")
        val finishedAt = SystemClock.uptimeMillis()
        offerDiagText(
            "# SNAPSHOT winId=$windowId pkg=$packageName complete=$complete " +
                "rects=${rects.size} nodes=$visited ms=${finishedAt - startedAt}",
        )
        return ClickSnapshot(
            startedAt, finishedAt, windowId, packageName, windowType,
            bounds, rects, chromeMenu, complete,
        )
    }

    private fun cachedClickBounds(event: AccessibilityEvent): Rect? {
        val nodeId = eventSourceNodeId(event) ?: return null
        val packageName = event.packageName?.toString() ?: return null
        val at = event.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
        for (snapshot in clickSnapshots) {
            // A recycled node ID on the next screen is not the tapped view.
            // Age is measured from when the build finished, not started.
            if (at - snapshot.finishedAt !in 0L..CLICK_CACHE_MAX_AGE_MS) continue
            if (snapshot.windowId != event.windowId || snapshot.packageName != packageName) continue
            val cached = snapshot.bounds[nodeId] ?: continue
            val normalized = TouchTelemetry.normalizeInteractiveBounds(Rect(cached))
            if (normalized != null) return normalized
        }
        return null
    }

    private fun scheduleClickCacheRetry(event: AccessibilityEvent, source: String?) {
        val observedSegment = segment ?: return
        val generation = clickCacheGeneration
        val copy = AccessibilityEvent.obtain(event)
        val attempts = object : Runnable {
            var count = 0
            var answered = false

            private fun recycle() {
                @Suppress("DEPRECATION")
                copy.recycle()
            }

            private fun answer(rect: Rect) {
                answered = true
                TouchTelemetry.countSignal("retryClick")
                TouchTelemetry.onEvent(copy) { rect }
                TouchTelemetry.countSignal("bounded")
                if (source != null && source in resolveHomePackages()) homeClickSeen = true
                scheduleClickCacheRefresh()
            }

            override fun run() {
                if (answered) {
                    recycle()
                    return
                }
                if (generation != clickCacheGeneration ||
                    TouchTelemetry.activeSegment() != observedSegment
                ) {
                    recycle()
                    return
                }
                count++
                // The source may only become resolvable once the click's
                // own transition settles; ask again before the cache.
                val rect = try {
                    boundsOf(copy) ?: cachedClickBounds(copy)
                } catch (_: RuntimeException) {
                    null
                }
                if (rect != null) {
                    answer(rect)
                    recycle()
                    return
                }
                if (count < 2) {
                    handler.postDelayed(this, CLICK_CACHE_RETRY2_MS)
                    return
                }
                // Last resort: the tapped node often still exists in its
                // (now underlying) window behind the panel it just opened.
                val nodeId = eventSourceNodeId(copy)
                val pkg = copy.packageName?.toString()
                val wid = copy.windowId
                if (nodeId == null || pkg == null) {
                    TouchTelemetry.countSignal("clickMissed")
                    recycle()
                    return
                }
                clickCacheExecutor.execute {
                    val found = try {
                        findNodeBoundsById(wid, pkg, nodeId, observedSegment, generation)
                    } catch (_: RuntimeException) {
                        null
                    }
                    handler.post {
                        if (!answered && found != null &&
                            generation == clickCacheGeneration &&
                            TouchTelemetry.activeSegment() == observedSegment
                        ) {
                            TouchTelemetry.countSignal("searchClick")
                            answer(found)
                        } else if (!answered) {
                            TouchTelemetry.countSignal("clickMissed")
                        }
                        recycle()
                    }
                }
            }
        }
        handler.postDelayed(attempts, CLICK_CACHE_RETRY_MS)
    }

    @Suppress("DEPRECATION")
    private fun findNodeBoundsById(
        targetWindowId: Int,
        packageName: String,
        nodeId: Long,
        active: Long,
        generation: Int,
    ): Rect? {
        val deadline = SystemClock.uptimeMillis() + CLICK_CACHE_SEARCH_BUDGET_MS
        fun canSearch() = generation == clickCacheGeneration &&
            active == TouchTelemetry.activeSegment() && SystemClock.uptimeMillis() < deadline
        // A last-resort search may have waited behind a snapshot on the
        // worker. Do not start or continue querying a paused/finished take.
        if (!canSearch()) return null
        val ordered = windows.sortedBy { if (it.id == targetWindowId) 0 else 1 }
        for (window in ordered) {
            if (!canSearch()) return null
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = window.root ?: continue
            if (root.packageName?.toString() != packageName) {
                root.recycle()
                continue
            }
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.addLast(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < MAX_CLICK_CACHE_SEARCH_NODES) {
                if (!canSearch()) {
                    while (queue.isNotEmpty()) queue.removeFirst().recycle()
                    return null
                }
                val node = queue.removeFirst()
                visited++
                try {
                    if (nodeSourceNodeId(node) == nodeId && node.isVisibleToUser) {
                        val rect = TouchTelemetry.normalizeInteractiveBounds(
                            Rect().also(node::getBoundsInScreen),
                        )
                        if (rect != null) {
                            while (queue.isNotEmpty()) queue.removeFirst().recycle()
                            return rect
                        }
                    }
                    val remaining = MAX_CLICK_CACHE_SEARCH_NODES - visited - queue.size
                    val childCount = minOf(node.childCount, MAX_CLICK_CACHE_CHILDREN, remaining)
                    for (i in 0 until childCount) {
                        if (!canSearch()) break
                        try {
                            node.getChild(i)?.let(queue::addLast)
                        } catch (_: RuntimeException) {
                            // A vendor node can disappear during a content update.
                        }
                    }
                } catch (_: RuntimeException) {
                    // Keep searching the rest of this window.
                } finally {
                    node.recycle()
                }
            }
            while (queue.isNotEmpty()) queue.removeFirst().recycle()
        }
        return null
    }

    private fun eventSourceNodeId(event: AccessibilityEvent): Long? {
        val method = SOURCE_NODE_ID_METHOD ?: return null
        return try {
            val id = method.invoke(event) as? Long ?: return null
            if (id == 0L || id == INVALID_NODE_ID) null else id
        } catch (_: Throwable) {
            null
        }
    }

    private fun nodeSourceNodeId(node: AccessibilityNodeInfo): Long? {
        val method = NODE_SOURCE_NODE_ID_METHOD ?: return null
        return try {
            val id = method.invoke(node) as? Long ?: return null
            if (id == 0L || id == INVALID_NODE_ID) null else id
        } catch (_: Throwable) {
            null
        }
    }

    private fun clearHome() {
        homeGeneration++
        visibleHomeIcons = emptyMap()
        homePackageName = null
        homeWindowId = -1
        homeEnteredAt = 0L
        homeClickSeen = false
        dockSplash = null
    }

    private fun updateWindowTransitions(event: AccessibilityEvent, source: String?) {
        val cls = event.className?.toString() ?: return
        if (source == null || source == packageName || source in SYSTEM_PACKAGES) return
        val looksLikeActivity = '.' in cls &&
            !cls.startsWith("android.widget.") &&
            !cls.startsWith("android.view.") &&
            !cls.startsWith("android.inputmethodservice.")
        if (source != lastWindowPackage || (looksLikeActivity && cls.endsWith("Activity") && cls != lastActivityClass)) {
            if (source != lastWindowPackage) {
                // A rebind can prime the toolbar before Chrome's first event
                // (often the popup itself). Keep that anchor until we leave.
                if (source != CHROME) clearChrome()
                lastFocusedPackage = null
                lastFocusedRect = null
                lastFocusedAt = 0L
            }
            lastWindowPackage = source
            if (looksLikeActivity) lastActivityClass = cls
            val at = event.eventTime
            if (at > 0L) {
                lastExternalWindowOpenAt = at
                TouchTelemetry.onWindowTransition(at)
            }
        }
    }

    private fun resolveHomePackages(): Set<String> {
        cachedHomePackages?.let { return it }
        val resolved = linkedSetOf<String>().apply {
            addAll(KNOWN_HOME_PACKAGES)
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            @Suppress("DEPRECATION")
            val entries = packageManager.queryIntentActivities(intent, 0)
            for (info in entries) {
                info.activityInfo?.packageName?.let(::add)
            }
        }
        cachedHomePackages = resolved
        return resolved
    }

    // Loading every launcher app's label on the service main thread blocks
    // event handling for seconds on a fresh process (native APK asset
    // loading per app). Load once on a background thread instead; callers
    // on the main thread get the cache or an empty map until it lands.
    private fun resolveLaunchLabels(): Map<String, String> {
        cachedLaunchLabels?.let { return it }
        if (!launchLabelsInFlight) {
            launchLabelsInFlight = true
            launchLabelExecutor.execute {
                val built = try {
                    buildLaunchLabels()
                } catch (_: RuntimeException) {
                    emptyMap()
                }
                handler.post {
                    launchLabelsInFlight = false
                    cachedLaunchLabels = built
                    val home = homePackageName
                    val wid = homeWindowId
                    if (home != null && wid >= 0 && visibleHomeIcons.isEmpty()) {
                        val refreshed = readHomeIcons(wid, home)
                        if (refreshed.isNotEmpty()) {
                            visibleHomeIcons = refreshed
                            offerDiagText(
                                "# HOME action=refresh pkg=$home winId=$wid " +
                                    "icons=${refreshed.size} reason=labelsReady",
                            )
                        }
                    }
                }
            }
        }
        return emptyMap()
    }

    private fun buildLaunchLabels(): Map<String, String> {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val entries = pm.queryIntentActivities(intent, 0)
        val map = HashMap<String, String>()
        val ambiguous = HashSet<String>()
        for (info in entries) {
            val pkg = info.activityInfo?.packageName ?: continue
            val label = info.loadLabel(pm)?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val existing = map[label]
            if (existing != null && existing != pkg) {
                ambiguous.add(label)
            } else {
                map[label] = pkg
            }
        }
        for (label in ambiguous) map.remove(label)
        return map
    }

    private fun isHomeActivityClass(source: String?, eventClass: String?): Boolean {
        if (source == null || eventClass == null) return false
        if (source !in resolveHomePackages()) return false
        if (eventClass == OXYGEN_HOME_ACTIVITY || eventClass == PIXEL_HOME_ACTIVITY) return true
        return (eventClass.endsWith(".Launcher") || eventClass.endsWith("LauncherActivity") ||
            eventClass.contains("Launcher", ignoreCase = false)) &&
            !eventClass.contains("Recents", ignoreCase = true)
    }

    /**
     * Launchers such as OxygenOS Home and Android 16 Pixel Launcher sometimes open
     * an app via gesture/touch hooks without emitting `TYPE_VIEW_CLICKED`. Remember
     * uniquely labeled Home/dock icon positions while Home is active and consume one
     * only when the target app opens directly from Home without a normal click.
     */
    private fun handleHomeTransition(event: AccessibilityEvent, source: String?) {
        val eventClass = event.className?.toString()
        // Ignore Home Google Search widget layout noise and outgoing Play Store pane updates.
        if ((source == GOOGLE_SEARCH && eventClass == "android.widget.FrameLayout") ||
            (source == PLAY_STORE && eventClass == "android.view.ViewGroup")
        ) return
        if (source != null && isHomeActivityClass(source, eventClass)) {
            clearHome()
            val generation = homeGeneration
            val windowId = event.windowId
            homePackageName = source
            homeWindowId = windowId
            homeEnteredAt = event.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
            visibleHomeIcons = readHomeIcons(windowId, source)
            TouchTelemetry.countSignal("home")
            if (visibleHomeIcons.isNotEmpty()) TouchTelemetry.countSignal("icons")
            offerDiagText(
                "# HOME action=enter pkg=$source winId=$windowId " +
                    "icons=${visibleHomeIcons.size} reason=winState",
            )
            // Settle refreshes so page switches and "Apps list" drawer
            // transitions update visible icon bounds cleanly — and, while the
            // map is still empty, bounded retries: the WIN_STATE-time read
            // races the active-window switch, the Home animation, and the
            // asynchronously-built label cache, and a single 140 ms attempt
            // was enough to leave every later Home visit icon-less.
            scheduleHomeIconRefresh(generation, windowId, source, segment, 0)
            return
        }
        // Recents / non-home windows or already-clicked launcher launches must not synthesize another tap.
        if (homePackageName == null || visibleHomeIcons.isEmpty()) {
            if (homePackageName != null && source != null && source != homePackageName) {
                offerDiagText(
                    "# HOME action=launchMiss pkg=$source homePkg=$homePackageName " +
                        "icons=${visibleHomeIcons.size} reason=noIcons",
                )
            }
            return
        }
        if (homeClickSeen) {
            clearHome()
            return
        }
        val splash = dockSplash
        val at = event.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
        if (source != null && source in visibleHomeIcons &&
            eventClass == "android.widget.FrameLayout" &&
            (splash == null || splash.target == source)
        ) {
            if (splash == null) dockSplash = DockSplash(source, at)
            return
        }
        val isSplashMatch = splash != null && splash.target == source &&
            at - splash.atUptime in 0L..DOCK_SPLASH_TIMEOUT_MS
        val isDirectLaunch = source != null && source in visibleHomeIcons &&
            eventClass != "android.widget.FrameLayout"
        val icon = if (isSplashMatch || isDirectLaunch) visibleHomeIcons[source] else null
        val launcherPkg = homePackageName
        val activationAt = if (splash != null && splash.target == source) {
            (splash.atUptime - 80L).coerceAtLeast(homeEnteredAt)
        } else {
            (at - LAUNCH_TRANSITION_DELAY_MS).coerceAtLeast(homeEnteredAt)
        }
        offerDiagText(
            "# HOME action=launch pkg=${source ?: "-"} homePkg=${launcherPkg ?: "-"} " +
                "icons=${visibleHomeIcons.size} matched=${icon != null}",
        )
        clearHome()
        if (icon != null && launcherPkg != null) {
            TouchTelemetry.countSignal("launch")
            TouchTelemetry.onSemanticActivation(activationAt, launcherPkg, icon)
        }
    }

    /**
     * Bounded settle-refresh chain for Home icons (see [HomeRefreshPolicy]):
     * attempt 0 always runs at +140 ms; later attempts run only while the
     * icon map is still empty. Guarded by home generation and recording
     * segment so a launch, segment change, or rotation abandons the chain.
     */
    private fun scheduleHomeIconRefresh(
        generation: Int,
        windowId: Int,
        homePkg: String,
        observedSegment: Long?,
        attempt: Int,
    ) {
        val delay = HomeRefreshPolicy.nextDelayMs(attempt, visibleHomeIcons.size) ?: return
        handler.postDelayed({
            if (generation != homeGeneration ||
                TouchTelemetry.activeSegment() != observedSegment
            ) {
                return@postDelayed
            }
            val refreshed = readHomeIcons(windowId, homePkg)
            if (refreshed.isNotEmpty()) {
                visibleHomeIcons = refreshed
                TouchTelemetry.countSignal("icons")
                offerDiagText(
                    "# HOME action=refresh pkg=$homePkg winId=$windowId " +
                        "icons=${refreshed.size} reason=settle attempt=$attempt",
                )
            } else {
                offerDiagText(
                    "# HOME action=refreshEmpty pkg=$homePkg winId=$windowId " +
                        "icons=0 reason=settle attempt=$attempt",
                )
                scheduleHomeIconRefresh(generation, windowId, homePkg, observedSegment, attempt + 1)
            }
        }, delay)
    }

    /**
     * Throttled re-read when Home content changes arrive while the icon map
     * is still empty (page settles, drawer opens). The bounded settle chain
     * covers the common case; this covers a Home that settles late.
     */
    private fun maybeRefreshHomeIcons(homePkg: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastHomeRefreshAttemptAt < 300L) return
        lastHomeRefreshAttemptAt = now
        val windowId = homeWindowId
        if (windowId < 0) return
        val refreshed = readHomeIcons(windowId, homePkg)
        if (refreshed.isNotEmpty()) {
            visibleHomeIcons = refreshed
            TouchTelemetry.countSignal("icons")
            offerDiagText(
                "# HOME action=refresh pkg=$homePkg winId=$windowId " +
                    "icons=${refreshed.size} reason=winContent",
            )
        }
    }

    private fun readHomeIcons(windowId: Int, homePkg: String): Map<String, Rect> {
        // Target the Home window directly: at WIN_STATE time (and briefly
        // after) rootInActiveWindow can still be the previous app, which
        // made every read on later Home visits come back empty. Fall back
        // to the active window only when the targeted root is unavailable.
        var root: AccessibilityNodeInfo? = null
        try {
            for (window in windows) {
                if (window.id != windowId) continue
                @Suppress("DEPRECATION")
                val candidate = window.root ?: continue
                if (candidate.packageName?.toString() == homePkg) {
                    root = candidate
                } else {
                    @Suppress("DEPRECATION")
                    candidate.recycle()
                }
                break
            }
        } catch (_: RuntimeException) {
            // Fall through to the active-window root below.
        }
        if (root == null) {
            val active = rootInActiveWindow
            if (active != null) {
                if (active.windowId == windowId &&
                    active.packageName?.toString() == homePkg
                ) {
                    root = active
                } else {
                    @Suppress("DEPRECATION")
                    active.recycle()
                }
            }
        }
        val homeRoot = root ?: return emptyMap()
        val labels = resolveLaunchLabels()
        if (labels.isEmpty()) {
            @Suppress("DEPRECATION")
            homeRoot.recycle()
            return emptyMap()
        }
        val matched = HashMap<String, Rect>()
        val duplicated = HashSet<String>()
        var visited = 0

        fun collectChildLabel(node: AccessibilityNodeInfo, depth: Int = 0): String? {
            val own = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: node.contentDescription?.toString()?.trim()
                    ?.removePrefix(PIXEL_PREDICTED_PREFIX)?.trim()?.takeIf { it.isNotEmpty() }
            if (own != null) return own
            if (depth >= 2) return null
            val childCount = node.childCount.coerceAtMost(6)
            for (i in 0 until childCount) {
                val child = node.getChild(i) ?: continue
                try {
                    val found = collectChildLabel(child, depth + 1)
                    if (found != null) return found
                } finally {
                    @Suppress("DEPRECATION")
                    child.recycle()
                }
            }
            return null
        }

        fun visit(node: AccessibilityNodeInfo) {
            if (visited++ >= MAX_HOME_ICON_NODES || !node.isVisibleToUser) return
            if (node.isClickable) {
                val rect = Rect().also(node::getBoundsInScreen)
                if (TouchTelemetry.isLauncherIcon(rect)) {
                    val directText = node.text?.toString()?.trim()
                    val directDesc = node.contentDescription?.toString()?.trim()
                        ?.removePrefix(PIXEL_PREDICTED_PREFIX)?.trim()
                    val labelCandidate = listOfNotNull(directText, directDesc)
                        .firstOrNull { it.isNotEmpty() }
                        ?: collectChildLabel(node)
                    val pkg = labelCandidate?.let { labels[it] }
                    if (pkg != null && pkg !in duplicated) {
                        val existing = matched[pkg]
                        if (existing != null && existing != rect) {
                            matched.remove(pkg)
                            duplicated.add(pkg)
                        } else {
                            matched[pkg] = rect
                        }
                    }
                }
            }
            val count = node.childCount
            for (i in 0 until count) {
                val child = node.getChild(i) ?: continue
                try {
                    visit(child)
                } finally {
                    @Suppress("DEPRECATION")
                    child.recycle()
                }
            }
        }

        try {
            visit(homeRoot)
        } finally {
            @Suppress("DEPRECATION")
            homeRoot.recycle()
        }
        return matched
    }

    /**
     * Recognize selected horizontal navigation tabs and segmented bars across apps
     * (bottom bars, Material `TabLayout`, Compose `NavigationBar`/`TabRow`), while
     * rejecting initial launch selections, sliders/progress indicators, and ViewPager swipes.
     */
    private fun selectedTabBounds(event: AccessibilityEvent): Rect? {
        val cls = event.className?.toString()
        if (cls != null && (
                cls == "androidx.viewpager.widget.ViewPager" ||
                    cls == "androidx.viewpager2.widget.ViewPager2" ||
                    cls.endsWith("ProgressBar") ||
                    cls.endsWith("SeekBar") ||
                    cls.endsWith("RatingBar")
                )
        ) {
            return null
        }
        val at = event.eventTime
        if (at > 0L && lastExternalWindowOpenAt > 0L &&
            at - lastExternalWindowOpenAt in 0L until TAB_SETTLE_AFTER_WINDOW_MS
        ) {
            TouchTelemetry.countSignal("settlingSelection")
            return null
        }
        val source = event.source ?: run {
            TouchTelemetry.countSignal("noSelectionSource")
            return null
        }
        var selectedNode: AccessibilityNodeInfo? = null
        val ancestors = ArrayList<AccessibilityNodeInfo>(3)
        return try {
            selectedNode = resolveSelectedTabNode(event, source) ?: return null
            val rawTab = Rect().also(selectedNode::getBoundsInScreen)
            val tab = TouchTelemetry.normalizeInteractiveBounds(rawTab) ?: return null
            var cur = selectedNode.parent
            repeat(3) {
                val parent = cur ?: return null
                ancestors.add(parent)
                val barRect = Rect().also(parent::getBoundsInScreen)
                if (TouchTelemetry.isHorizontalNavigationTab(tab, barRect)) {
                    if (selectedNode.isSelected) return tab
                    // The selection event can precede the view's selected flag.
                    // Only trust it on a real strip of side-by-side controls.
                    if (!parent.isScrollable && hasTabPeer(parent, tab)) {
                        TouchTelemetry.countSignal("eventTab")
                        return tab
                    }
                }
                cur = parent.parent
            }
            null
        } finally {
            for (node in ancestors) {
                @Suppress("DEPRECATION")
                node.recycle()
            }
            if (selectedNode != null && selectedNode !== source) {
                @Suppress("DEPRECATION")
                selectedNode.recycle()
            }
            @Suppress("DEPRECATION")
            source.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private fun hasTabPeer(bar: AccessibilityNodeInfo, tab: Rect): Boolean {
        if (bar.childCount !in 2..12) return false
        for (i in 0 until bar.childCount) {
            val peer = bar.getChild(i) ?: continue
            try {
                if (!peer.isVisibleToUser || peer.isScrollable || !(peer.isClickable || peer.isSelected)) continue
                val bounds = Rect().also(peer::getBoundsInScreen)
                if ((bounds.right <= tab.left || bounds.left >= tab.right) &&
                    abs(bounds.centerY() - tab.centerY()) <= tab.height() / 4 &&
                    bounds.height() in (tab.height() / 2)..(tab.height() * 2) &&
                    bounds.width() in (tab.width() / 2)..(tab.width() * 2)
                ) return true
            } finally {
                peer.recycle()
            }
        }
        return false
    }

    private fun resolveSelectedTabNode(
        event: AccessibilityEvent,
        source: AccessibilityNodeInfo,
    ): AccessibilityNodeInfo? {
        if (source.isScrollable) return null
        if (!source.isSelected || !source.isVisibleToUser) {
            // Accessibility caches nodes between events. Refresh just this
            // selection before consulting either the node or its children.
            if (source.refresh() && source.isSelected) TouchTelemetry.countSignal("refreshedTab")
        }
        if (source.isScrollable) return null
        if (source.isSelected && source.isVisibleToUser) return source
        // Compose often reports TYPE_VIEW_SELECTED on the cell itself
        // before recomposition. The caller checks the lane and its peers.
        val count = source.childCount
        val idx = event.currentItemIndex
        if (idx in 0 until count) {
            val child = source.getChild(idx)
            if (child != null) {
                val indexed = event.itemCount == count && child.isEnabled && child.isClickable
                if (child.isVisibleToUser && !child.isScrollable && (child.isSelected || indexed)) return child
                @Suppress("DEPRECATION")
                child.recycle()
            }
        }
        var found: AccessibilityNodeInfo? = null
        for (i in 0 until count.coerceAtMost(12)) {
            val child = source.getChild(i) ?: continue
            if (child.isSelected && child.isVisibleToUser && !child.isScrollable) {
                if (found != null) {
                    @Suppress("DEPRECATION")
                    found.recycle()
                    @Suppress("DEPRECATION")
                    child.recycle()
                    return null
                }
                found = child
            } else {
                @Suppress("DEPRECATION")
                child.recycle()
            }
        }
        return found ?: source.takeIf { it.isVisibleToUser && it.isEnabled && it.isClickable }
    }

    private fun isTextInputNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isEditable) return true
        val cls = node.className?.toString() ?: return false
        return cls == "android.widget.EditText" ||
            cls == "android.widget.AutoCompleteTextView" ||
            cls == "android.widget.MultiAutoCompleteTextView" ||
            cls == "androidx.appcompat.widget.SearchView"
    }

    private fun acceptFocusedInputRect(at: Long, pkg: String?, rect: Rect): Rect? {
        val previousRect = lastFocusedRect
        if (pkg == lastFocusedPackage && previousRect != null &&
            at - lastFocusedAt in 0L..FOCUS_REPEAT_WINDOW_MS &&
            abs(rect.centerX() - previousRect.centerX()) <= 24 &&
            abs(rect.centerY() - previousRect.centerY()) <= 24
        ) {
            return null
        }
        lastFocusedPackage = pkg
        lastFocusedRect = Rect(rect)
        lastFocusedAt = at
        return rect
    }

    private fun focusedInputBounds(event: AccessibilityEvent, sourcePkg: String?): Rect? {
        val at = event.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
        if (lastExternalWindowOpenAt > 0L && at - lastExternalWindowOpenAt in 0L..FOCUS_WINDOW_SETTLE_MS) {
            return null
        }
        val node = event.source ?: return null
        return try {
            if (!node.isFocused || !node.isVisibleToUser || !node.isEnabled || !isTextInputNode(node)) {
                return null
            }
            val raw = Rect().also(node::getBoundsInScreen)
            val rect = TouchTelemetry.normalizeInteractiveBounds(raw) ?: return null
            acceptFocusedInputRect(at, sourcePkg, rect)
        } finally {
            @Suppress("DEPRECATION")
            node.recycle()
        }
    }

    private fun imeOpenedInputBounds(
        event: AccessibilityEvent,
        sourcePkg: String?,
    ): Triple<Long, String, Rect>? {
        val cls = event.className?.toString() ?: return null
        if (cls != "android.inputmethodservice.SoftInputWindow") return null
        if (event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED != 0) {
            return null
        }
        val at = event.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
        val appWindows = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        for (window in appWindows) {
            val root = window.root ?: continue
            var focused: AccessibilityNodeInfo? = null
            try {
                focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: continue
                if (!focused.isVisibleToUser || !focused.isEnabled || !isTextInputNode(focused)) continue
                val focusedPkg = focused.packageName?.toString() ?: root.packageName?.toString() ?: continue
                if (focusedPkg == packageName || focusedPkg in SYSTEM_PACKAGES || focusedPkg == sourcePkg) continue
                val rect = TouchTelemetry.normalizeInteractiveBounds(Rect().also(focused::getBoundsInScreen))
                    ?: continue
                val accepted = acceptFocusedInputRect(at, focusedPkg, rect) ?: continue
                return Triple(at, focusedPkg, accepted)
            } finally {
                @Suppress("DEPRECATION")
                focused?.recycle()
                @Suppress("DEPRECATION")
                root.recycle()
            }
        }
        return null
    }

    private fun clearChrome() {
        pendingChromeProbe = null
        unanchoredMenu = null
        chromeObservedWindowId = null
        chromeToolbarWindowId = null
        lastChromeMenuWindowId = null
        chromeMenuAnchor = null
        lastChromeProbeAt = 0L
    }

    private fun markGenericPopupEvaluated(windowId: Int) {
        evaluatedPopupWindowIds.add(windowId)
        while (evaluatedPopupWindowIds.size > MAX_EVALUATED_POPUP_WINDOW_IDS) {
            val eldest = evaluatedPopupWindowIds.iterator().next()
            evaluatedPopupWindowIds.remove(eldest)
        }
    }

    /**
     * Bounds of popup window [windowId], from the windows list by id,
     * falling back to the originating event's source (first attempt only;
     * retries pass a null event). Zero tree walks; the source node is
     * recycled. Null when no bounds are readable yet.
     */
    @Suppress("DEPRECATION")
    private fun popupRectForWindow(windowId: Int, event: AccessibilityEvent?): Rect? {
        try {
            for (window in windows) {
                if (window.id != windowId) continue
                val rect = Rect()
                window.getBoundsInScreen(rect)
                if (!rect.isEmpty) return rect
                break
            }
        } catch (_: RuntimeException) {
            // Fall through to the event source below.
        }
        if (event == null) return null
        val source = eventSource(event) ?: return null
        return try {
            val rect = Rect()
            source.getBoundsInScreen(rect)
            if (rect.isEmpty) null else rect
        } catch (_: RuntimeException) {
            null
        } finally {
            source.recycle()
        }
    }

    /**
     * Heuristic A (generic popup-anchor inference): a qualifying popup window
     * flush against exactly one control cluster in a pre-popup snapshot (or,
     * failing that, in the WIN_CONTENT event-rect buffer) names the tap that
     * opened it. App-agnostic; Chrome is skipped by the caller so its
     * id-based menu path cannot double-emit.
     *
     * [evaluatedPopupWindowIds] is latched only on conclusive outcomes
     * (matched, ambiguous in a complete snapshot, suppressed as a spatial
     * duplicate). Inconclusive outcomes stay unlatched and retry twice
     * shortly after, guarded by segment and cache generation, so a late
     * snapshot or settled window bounds can still resolve the popup.
     */
    private fun observeGenericPopup(
        event: AccessibilityEvent,
        pkg: String,
        atUptime: Long,
        displayW: Int,
        displayH: Int,
        density: Float,
    ) {
        val windowId = event.windowId
        if (windowId < 0 || windowId in evaluatedPopupWindowIds) return
        evaluateGenericPopup(windowId, pkg, atUptime, displayW, displayH, density, 0, event)
    }

    private fun evaluateGenericPopup(
        windowId: Int,
        pkg: String,
        atUptime: Long,
        displayW: Int,
        displayH: Int,
        density: Float,
        attempt: Int,
        event: AccessibilityEvent?,
    ) {
        if (windowId < 0 || windowId in evaluatedPopupWindowIds) return
        val popupRect = popupRectForWindow(windowId, event)
        if (popupRect == null) {
            // Bounds not readable yet: inconclusive, retry shortly.
            offerPopupDiag(windowId, pkg, null, "none", 0, null, null, 0, "noBounds", -1, attempt)
            schedulePopupRetry(windowId, pkg, atUptime, displayW, displayH, density, attempt)
            return
        }
        val popup = PopupAnchorInference.IntRect(
            popupRect.left, popupRect.top, popupRect.right, popupRect.bottom,
        )
        if (!PopupAnchorInference.isQualifyingPopup(popup, displayW, displayH, density)) {
            // Not a popup-anchor-shaped window (full-screen activity, sheet,
            // drawer…). Stay unlatched without retrying: a settled duplicate
            // WIN_STATE re-evaluates it if the bounds were still animating.
            offerPopupDiag(windowId, pkg, popup, "none", 0, null, null, 0, "notQualifying", -1, attempt)
            return
        }
        if (attempt == 0) TouchTelemetry.countSignal("popupCandidate")
        // Never merge candidates across snapshots. Complete snapshots are
        // tried before partial ones; zero matches fall through, but genuine
        // ambiguity in a complete snapshot stops the search immediately.
        // No package-level recent-click gate: a real click on a *different*
        // control moments earlier must not suppress this popup's anchor —
        // only the same-center spatial dedupe inside onSemanticActivation
        // (450 ms, onlyIfNoRecentTap) may suppress the duplicate.
        val selection = PopupSnapshotSelector.select(
            snapshots = clickSnapshots,
            popupWindowId = windowId,
            popupPackage = pkg,
            atUptime = atUptime,
            maxAgeMs = POPUP_SNAPSHOT_MAX_AGE_MS,
            windowIdOf = { it.windowId },
            packageOf = { it.packageName },
            finishedAtOf = { it.finishedAt },
            completeOf = { it.complete },
            rectsOf = { it.rects },
            popup = popup,
            displayW = displayW,
            displayH = displayH,
            density = density,
        )
        when (selection) {
            is PopupSnapshotSelector.Selection.Matched -> {
                val snap = selection.snapshot
                val outcome = emitPopupAnchor(windowId, pkg, selection.rect, atUptime)
                offerPopupDiag(
                    windowId, pkg, popup,
                    if (snap.complete) "snapshotComplete" else "snapshotPartial",
                    selection.tried, snap.complete, atUptime - snap.finishedAt,
                    snap.rects.size, outcome, 1, attempt,
                )
            }
            is PopupSnapshotSelector.Selection.AmbiguousComplete -> {
                val snap = selection.snapshot
                markGenericPopupEvaluated(windowId)
                TouchTelemetry.countSignal("popupAmbiguous")
                offerPopupDiag(
                    windowId, pkg, popup, "snapshotComplete", selection.tried,
                    true, atUptime - snap.finishedAt, snap.rects.size,
                    "ambiguous", selection.clusterCount, attempt,
                )
            }
            is PopupSnapshotSelector.Selection.Exhausted -> {
                // Last resort: interactive rects WIN_CONTENT events handed us
                // directly for the underlying window (most recent one only).
                val candidates = recentEventRectCandidates(pkg, windowId, atUptime)
                when (val evResult = PopupAnchorInference.findMatch(
                    popup, candidates, displayW, displayH, density,
                )) {
                    is PopupAnchorInference.MatchResult.Matched -> {
                        val outcome = emitPopupAnchor(windowId, pkg, evResult.rect, atUptime)
                        offerPopupDiag(
                            windowId, pkg, popup, "eventRect", selection.tried,
                            null, null, candidates.size, outcome, 1, attempt,
                        )
                    }
                    is PopupAnchorInference.MatchResult.Ambiguous -> {
                        // Ambiguity outside a complete snapshot is not
                        // conclusive: an in-flight snapshot may still settle.
                        offerPopupDiag(
                            windowId, pkg, popup, "eventRect", selection.tried,
                            null, null, candidates.size, "ambiguousEventRect",
                            evResult.clusterCount, attempt,
                        )
                        schedulePopupRetry(windowId, pkg, atUptime, displayW, displayH, density, attempt)
                    }
                    PopupAnchorInference.MatchResult.NoMatch -> {
                        val outcome = when {
                            selection.tried == 0 -> {
                                TouchTelemetry.countSignal("popupNoSnapshot")
                                "noSnapshot"
                            }
                            selection.incompleteAmbiguous > 0 -> "incompleteAmbiguous"
                            else -> "zeroMatches"
                        }
                        offerPopupDiag(
                            windowId, pkg, popup, "none", selection.tried,
                            null, null, candidates.size, outcome, 0, attempt,
                        )
                        schedulePopupRetry(windowId, pkg, atUptime, displayW, displayH, density, attempt)
                    }
                }
            }
        }
    }

    /**
     * Emits the inferred anchor tap and latches the popup window as
     * evaluated. Returns the conclusive outcome: "matched", or
     * "suppressedSpatial" when the same-center dedupe recognised a real
     * click on this very control (e.g. the popup's own CLICKED event).
     */
    private fun emitPopupAnchor(
        windowId: Int,
        pkg: String,
        matched: PopupAnchorInference.IntRect,
        atUptime: Long,
    ): String {
        // Bounds are current-display pixels; onSemanticActivation maps them
        // into the locked capture frame exactly like a direct click.
        val rect = Rect(matched.left, matched.top, matched.right, matched.bottom)
        val tapAt = (atUptime - POPUP_OPEN_DELAY_MS).coerceAtLeast(0L)
        val accepted = TouchTelemetry.onSemanticActivation(
            tapAt, pkg, rect, onlyIfNoRecentTap = true,
        )
        markGenericPopupEvaluated(windowId)
        return if (accepted) {
            TouchTelemetry.countSignal("popupMatched")
            "matched"
        } else {
            TouchTelemetry.countSignal("popupSuppressedSpatial")
            "suppressedSpatial"
        }
    }

    private fun schedulePopupRetry(
        windowId: Int,
        pkg: String,
        atUptime: Long,
        displayW: Int,
        displayH: Int,
        density: Float,
        attempt: Int,
    ) {
        val delay = POPUP_RETRY_DELAYS_MS.getOrNull(attempt) ?: return
        val observedSegment = segment ?: return
        val generation = clickCacheGeneration
        handler.postDelayed({
            if (generation != clickCacheGeneration ||
                TouchTelemetry.activeSegment() != observedSegment ||
                windowId in evaluatedPopupWindowIds
            ) {
                return@postDelayed
            }
            evaluateGenericPopup(windowId, pkg, atUptime, displayW, displayH, density, attempt + 1, null)
        }, delay)
    }

    private fun offerPopupDiag(
        windowId: Int,
        pkg: String,
        popup: PopupAnchorInference.IntRect?,
        src: String,
        tried: Int,
        complete: Boolean?,
        ageMs: Long?,
        rects: Int,
        outcome: String,
        matches: Int,
        attempt: Int,
    ) {
        if (!BuildConfig.DEBUG) return
        val popupText = popup?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "-"
        offerDiagText(
            "# POPUP winId=$windowId pkg=$pkg rect=$popupText src=$src tried=$tried " +
                "complete=$complete ageMs=$ageMs rects=$rects " +
                "evRects=${recentEventRects.values.sumOf { it.size }} outcome=$outcome " +
                "matches=$matches attempt=$attempt",
        )
    }

    /**
     * Records the event's own source rect when it is a small visible
     * interactive control. One node read, no tree walk; the node is recycled.
     * The buffer is pruned on insert (age, per-window cap, window count).
     */
    @Suppress("DEPRECATION")
    private fun recordEventRect(
        event: AccessibilityEvent,
        pkg: String,
        displayW: Int,
        displayH: Int,
    ) {
        val at = event.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
        val node = try {
            event.source
        } catch (_: RuntimeException) {
            null
        } ?: return
        try {
            if (!node.isVisibleToUser) return
            if (!node.isClickable && !node.isLongClickable && !node.isCheckable) return
            val raw = Rect().also(node::getBoundsInScreen)
            if (raw.width() <= 0 || raw.height() <= 0) return
            if (raw.width() > 0.28 * displayW || raw.height() > 0.20 * displayH) return
            val normalized = TouchTelemetry.normalizeInteractiveBounds(raw) ?: return
            val entry = EventRect(
                event.windowId, pkg, at,
                PopupAnchorInference.IntRect(
                    normalized.left, normalized.top, normalized.right, normalized.bottom,
                ),
            )
            val deque = recentEventRects.getOrPut(entry.windowId) {
                if (recentEventRects.size >= EVENT_RECT_MAX_WINDOWS) {
                    val eldest = recentEventRects.keys.first()
                    recentEventRects.remove(eldest)
                }
                ArrayDeque()
            }
            while (deque.isNotEmpty() && at - deque.first().atUptime > EVENT_RECT_MAX_AGE_MS) {
                deque.removeFirst()
            }
            // Redraws re-report the same control constantly: keep only the
            // newest sighting of each rect.
            deque.removeAll { it.rect == entry.rect }
            deque.addLast(entry)
            while (deque.size > EVENT_RECT_MAX_PER_WINDOW) deque.removeFirst()
        } catch (_: RuntimeException) {
            // A stale source keeps nothing.
        } finally {
            node.recycle()
        }
    }

    /**
     * Buffered rects for the most recently seen underlying window for [pkg]
     * (never the popup window itself), within the age window.
     */
    private fun recentEventRectCandidates(
        pkg: String,
        popupWindowId: Int,
        atUptime: Long,
    ): List<PopupAnchorInference.IntRect> {
        var bestWindowId: Int? = null
        var bestAt = Long.MIN_VALUE
        for ((wid, deque) in recentEventRects) {
            if (wid == popupWindowId) continue
            for (entry in deque) {
                if (entry.packageName == pkg &&
                    (atUptime - entry.atUptime) in 0L..EVENT_RECT_MAX_AGE_MS &&
                    entry.atUptime > bestAt
                ) {
                    bestAt = entry.atUptime
                    bestWindowId = wid
                }
            }
        }
        val wid = bestWindowId ?: return emptyList()
        return recentEventRects[wid].orEmpty()
            .filter { (atUptime - it.atUptime) in 0L..EVENT_RECT_MAX_AGE_MS }
            .map { it.rect }
    }

    /**
     * Chrome's modal popup can be the *only* accessible application window.
     * Remember the real toolbar bounds before it opens. Only the menu list,
     * never a generic popup, confirms a press. Retry a partially inflated
     * window without retaining the event or moving the tap to the retry time.
     */
    private fun observeChromeWindow(event: AccessibilityEvent) {
        val id = event.windowId
        val now = SystemClock.uptimeMillis()
        if (unanchoredMenu?.let { now - it.at > CHROME_TOOLBAR_RECOVERY_MS } == true) {
            unanchoredMenu = null
        }
        val pending = pendingChromeProbe
        val at = event.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
        if (id < 0 || pending?.windowId == id || unanchoredMenu?.windowId == id) return
        // The obscured toolbar can still send content changes as the popup
        // opens. Don't let one replace the popup's original event time.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && pending?.previousId == id) return
        val probe = ChromeProbe(id, chromeObservedWindowId, segment ?: return, at)
        chromeObservedWindowId = id
        pendingChromeProbe = probe
        inspectChromeWindow(probe, 0)
    }

    private fun ChromeProbe.isCurrent() =
        pendingChromeProbe === this && TouchTelemetry.activeSegment() == this.segment

    // Even the root query can block for seconds on a cold Chrome launch.
    // Run root-only lookups on the bounded two-worker pool, separate from
    // snapshot builds, coalesce notifications for the same window, and
    // publish only if the window and recording segment are still current.
    private fun inspectChromeWindow(probe: ChromeProbe, attempt: Int) {
        if (!probe.isCurrent()) return
        val anchor = chromeMenuAnchor
        chromeProbeExecutor.execute {
            if (!probe.isCurrent()) return@execute
            val target = try {
                readChromeTarget(probe, anchor)
            } catch (_: RuntimeException) {
                null
            }
            handler.post {
                val sameSegment = TouchTelemetry.activeSegment() == probe.segment
                if (!probe.isCurrent()) {
                    // A new-window transition can supersede the toolbar result
                    // just as it lands. Its real bounds still belong to the
                    // overlapping window and are safe to keep for recovery.
                    if (sameSegment && target != null && !target.popup &&
                        pendingChromeProbe?.previousId == probe.windowId
                    ) {
                        target.anchor?.let { rememberChromeToolbar(probe.windowId, it) }
                    }
                    return@post
                }
                if (target == null && attempt < 2) {
                    handler.postDelayed({ inspectChromeWindow(probe, attempt + 1) }, if (attempt == 0) 100L else 350L)
                    return@post
                }
                pendingChromeProbe = null
                if (target == null) return@post
                if (!target.popup) {
                    target.anchor?.let { rememberChromeToolbar(probe.windowId, it) }
                } else if (lastChromeMenuWindowId != probe.windowId) {
                    val button = target.anchor ?: chromeMenuAnchor
                    if (button != null) recordChromeMenu(probe, button)
                    else unanchoredMenu = probe
                }
            }
        }
    }

    // A slow launch can hide the toolbar before its first bounds query
    // returns. Keep the confirmed menu's original tap time and match it
    // only to the very same underlying window, on a bounded recovery.
    // Never guess coordinates.
    private fun rememberChromeToolbar(windowId: Int, button: Rect) {
        chromeMenuAnchor = button
        chromeToolbarWindowId = windowId
        val menu = unanchoredMenu
        unanchoredMenu = null
        val recovered = menu != null && menu.previousId == windowId && menu.windowId != windowId &&
            menu.segment == TouchTelemetry.activeSegment() &&
            SystemClock.uptimeMillis() - menu.at in 0L..CHROME_TOOLBAR_RECOVERY_MS
        if (recovered && menu != null) {
            recordChromeMenu(menu, button)
        } else {
            lastChromeMenuWindowId = null
        }
    }

    private fun recordChromeMenu(menu: ChromeProbe, button: Rect) {
        unanchoredMenu = null
        lastChromeMenuWindowId = menu.windowId
        chromeMenuAnchor = button
        TouchTelemetry.countSignal("overflow")
        TouchTelemetry.onSemanticActivation(menu.at - CHROME_MENU_OPEN_DELAY_MS, CHROME, button)
    }

    @Suppress("DEPRECATION")
    private fun readChromeRoot(probe: ChromeProbe): AccessibilityNodeInfo? {
        if (!probe.isCurrent()) return null
        // Target the concrete window first. The active root may still report
        // the covered toolbar when a popup opens, or change while waiting.
        for (window in windows) {
            if (window.id != probe.windowId || window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = try {
                window.root
            } catch (_: RuntimeException) {
                null
            } ?: continue
            if (probe.isCurrent() && root.windowId == probe.windowId &&
                root.packageName?.toString() == CHROME
            ) return root
            root.recycle()
        }
        if (!probe.isCurrent()) return null
        val active = try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                getRootInActiveWindow(0)
            } else rootInActiveWindow
        } catch (_: RuntimeException) {
            null
        } ?: return null
        if (probe.isCurrent() && active.windowId == probe.windowId &&
            active.packageName?.toString() == CHROME
        ) return active
        active.recycle()
        return null
    }

    @Suppress("DEPRECATION")
    private fun readChromeTarget(probe: ChromeProbe, anchor: Rect?): ChromeTarget? {
        // Only two view IDs matter. Don't prefetch the page's descendants.
        val root = readChromeRoot(probe) ?: return null
        try {
            if (!probe.isCurrent() || root.windowId != probe.windowId ||
                root.packageName?.toString() != CHROME
            ) return null
            val knownToolbar = probe.windowId == chromeToolbarWindowId
            if (knownToolbar) {
                chromeMenuButton(root, visibleOnly = true)?.let {
                    return ChromeTarget(it, popup = false)
                }
            }
            if (!probe.isCurrent()) return null
            val lists = root.findAccessibilityNodeInfosByViewId("$CHROME:id/app_menu_list")
            if (lists.isNotEmpty()) {
                lists.forEach { it.recycle() }
                if (!probe.isCurrent()) return null
                return ChromeTarget(anchor, popup = true)
            }
            if (!knownToolbar) {
                chromeMenuButton(root, visibleOnly = true)?.let {
                    return ChromeTarget(it, popup = false)
                }
            }
            return null
        } finally {
            root.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private fun chromeMenuButton(root: AccessibilityNodeInfo, visibleOnly: Boolean): Rect? {
        val buttons = root.findAccessibilityNodeInfosByViewId("$CHROME:id/menu_button")
        try {
            val button = buttons.firstOrNull { it.isClickable && (!visibleOnly || it.isVisibleToUser) } ?: return null
            return TouchTelemetry.normalizeInteractiveBounds(Rect().also(button::getBoundsInScreen))
        } finally {
            buttons.forEach { it.recycle() }
        }
    }

    /**
     * Compose and Material 3 switches/checkboxes/chips often report a toggle via
     * `CONTENT_CHANGE_TYPE_STATE_DESCRIPTION` without emitting `TYPE_VIEW_CLICKED`.
     * Accept only checkable, visible, enabled controls outside the window-settle window.
     */
    private fun toggledControlBounds(event: AccessibilityEvent): Rect? {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return null
        if (event.contentChangeTypes and CONTROL_STATE_CHANGES == 0) {
            return null
        }
        val at = event.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
        if (lastExternalWindowOpenAt > 0L && at - lastExternalWindowOpenAt in 0L..FOCUS_WINDOW_SETTLE_MS) {
            return null
        }
        val node = event.source ?: return null
        return try {
            if (!node.isCheckable || !node.isVisibleToUser || !node.isEnabled || !node.isClickable) return null
            val raw = Rect().also(node::getBoundsInScreen)
            TouchTelemetry.normalizeInteractiveBounds(raw)
        } finally {
            @Suppress("DEPRECATION")
            node.recycle()
        }
    }

    private fun eventSource(event: AccessibilityEvent): AccessibilityNodeInfo? {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            val strategies = intArrayOf(0, AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE)
            for (strategy in strategies) {
                val node = try {
                    event.getSource(strategy)
                } catch (_: Throwable) {
                    null
                }
                if (node != null) return node
            }
        }
        return try {
            event.source
        } catch (_: Throwable) {
            null
        }
    }

    private fun boundsOf(event: AccessibilityEvent): Rect? {
        val node = eventSource(event) ?: run {
            TouchTelemetry.countSignal("noClickSource")
            return null
        }
        return try {
            node.getBoundsInScreen(boundsRect)
            val normalized = TouchTelemetry.normalizeInteractiveBounds(boundsRect)
            if (normalized != null) return normalized
            val count = node.childCount
            if (count == 1) {
                val child = node.getChild(0) ?: return null
                try {
                    if (child.isVisibleToUser && (child.isClickable || child.isFocusable)) {
                        child.getBoundsInScreen(boundsRect)
                        val candidate = TouchTelemetry.normalizeInteractiveBounds(boundsRect)
                        if (candidate != null) return candidate
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    child.recycle()
                }
            } else if (count in 2..6) {
                // An oversized clickable wrapper rejected above may still hold a
                // single active child (e.g. a toggled switch or focused field).
                var single: Rect? = null
                for (i in 0 until count) {
                    val child = node.getChild(i) ?: continue
                    try {
                        if (child.isVisibleToUser && (child.isCheckable || child.isFocused || child.isSelected)) {
                            child.getBoundsInScreen(boundsRect)
                            val candidate = TouchTelemetry.normalizeInteractiveBounds(boundsRect)
                            if (candidate != null) {
                                if (single != null) return null
                                single = Rect(candidate)
                            }
                        }
                    } finally {
                        @Suppress("DEPRECATION")
                        child.recycle()
                    }
                }
                if (single != null) return single
            }
            if (count in 2..12) {
                // Some Compose wrappers report a large clickable container;
                // accept its sole clickable child instead of dropping the tap.
                var clickableChild: Rect? = null
                var clickableCount = 0
                for (i in 0 until count) {
                    val child = node.getChild(i) ?: continue
                    try {
                        if (child.isVisibleToUser && child.isEnabled && child.isClickable) {
                            child.getBoundsInScreen(boundsRect)
                            val candidate = TouchTelemetry.normalizeInteractiveBounds(boundsRect)
                            if (candidate != null) {
                                clickableCount++
                                clickableChild = Rect(candidate)
                            }
                        }
                    } finally {
                        @Suppress("DEPRECATION")
                        child.recycle()
                    }
                }
                if (clickableCount == 1 && clickableChild != null) return clickableChild
            }
            // An inner label can report a click while its clickable row carries
            // the bounds. Walk up to four ancestors for nested Compose controls.
            var parent = node.parent
            repeat(4) {
                val current = parent ?: return null
                try {
                    if (current.isClickable && current.isEnabled && current.isVisibleToUser) {
                        current.getBoundsInScreen(boundsRect)
                        val candidate = TouchTelemetry.normalizeInteractiveBounds(boundsRect)
                        if (candidate != null) return candidate
                    }
                    parent = current.parent
                } finally {
                    @Suppress("DEPRECATION")
                    current.recycle()
                }
            }
            null
        } finally {
            @Suppress("DEPRECATION")
            node.recycle()
        }
    }

    override fun onInterrupt() = Unit

    companion object {
        // AccessibilityEvent.CONTENT_CHANGE_TYPE_CHECKED, added in API 36.
        // compileSdk 35 doesn't expose the name yet. Earlier releases never set it.
        private const val CONTENT_CHANGE_TYPE_CHECKED = 0x2000
        private const val CONTROL_STATE_CHANGES =
            AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION or CONTENT_CHANGE_TYPE_CHECKED
        private const val PANE_CHANGES =
            AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED or
                AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED or
                AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE
        private const val CHROME = "com.android.chrome"
        private const val PLAY_STORE = "com.android.vending"
        private const val OXYGEN_HOME = "com.android.launcher"
        private const val PIXEL_HOME = "com.google.android.apps.nexuslauncher"
        private const val AOSP_LAUNCHER = "com.android.launcher3"
        private const val GOOGLE_SEARCH = "com.google.android.googlequicksearchbox"
        private const val OXYGEN_HOME_ACTIVITY = "$OXYGEN_HOME.Launcher"
        private const val PIXEL_HOME_ACTIVITY = "$PIXEL_HOME.NexusLauncherActivity"
        private const val PIXEL_PREDICTED_PREFIX = "Predicted app:"
        private const val DOCK_SPLASH_TIMEOUT_MS = 3500L
        private const val SUBSCRIPTION_WATCH_MS = 1_000L
        private const val SUBSCRIPTION_WATCH_IDLE_MS = 5_000L
        private const val DISPLAY_SIZE_CACHE_MS = 250L
        private const val RECOVERY_RETRY_MS = 3_000L
        private const val BEAT_MS = 1_000L
        private const val STALL_THRESHOLD_MS = 2_500L
        private const val CLICK_CACHE_QUIET_MS = 180L
        private const val CLICK_CACHE_MIN_INTERVAL_MS = 650L
        private const val CLICK_CACHE_MAX_WAIT_MS = 850L
        private const val CONTENT_QUIET_MS = 300L
        private const val CONTENT_MIN_INTERVAL_MS = 1_000L
        private const val CONTENT_MAX_WAIT_MS = 2_000L
        private const val CLICK_CACHE_RETRY_MS = 100L
        private const val CLICK_CACHE_RETRY2_MS = 450L
        private const val CLICK_CACHE_MAX_AGE_MS = 15_000L
        private const val CLICK_CACHE_BUILD_BUDGET_MS = 700L
        private const val CLICK_CACHE_SEARCH_BUDGET_MS = 2_000L
        private const val MAX_CONCURRENT_CACHE_BUILDS = 1
        private const val MAX_CLICK_SNAPSHOTS = 5
        private const val MAX_CLICK_CACHE_NODES = 1_500
        private const val MAX_CLICK_CACHE_SEARCH_NODES = 3_000
        private const val MAX_CLICK_CACHE_ENTRIES = 240
        private const val MAX_CLICK_CACHE_CHILDREN = 64
        private const val DIAG_FILE = "touch-diag.txt"
        private const val DIAG_MAX_LINES = 3_500
        private const val INVALID_NODE_ID = 0x7fffffff7fffffffL
        private val SOURCE_NODE_ID_METHOD: Method? = try {
            AccessibilityRecord::class.java.getMethod("getSourceNodeId")
        } catch (_: Throwable) {
            null
        }
        private val NODE_SOURCE_NODE_ID_METHOD: Method? = try {
            AccessibilityNodeInfo::class.java.getMethod("getSourceNodeId")
        } catch (_: Throwable) {
            null
        }
        private const val LAUNCH_TRANSITION_DELAY_MS = 220L
        private const val CHROME_MENU_OPEN_DELAY_MS = 220L
        private const val POPUP_SNAPSHOT_MAX_AGE_MS = 12_000L
        private const val POPUP_OPEN_DELAY_MS = 220L
        // Inconclusive popup evaluations retry at +120 ms and +300 ms
        // (cumulative from the first evaluation), segment/generation-guarded.
        private val POPUP_RETRY_DELAYS_MS = listOf(120L, 180L)
        private const val EVENT_RECT_MAX_PER_WINDOW = 64
        private const val EVENT_RECT_MAX_WINDOWS = 4
        private const val EVENT_RECT_MAX_AGE_MS = 12_000L
        private const val MAX_EVALUATED_POPUP_WINDOW_IDS = 16
        private const val CHROME_TOOLBAR_RECOVERY_MS = 8_000L
        private const val TAB_SETTLE_AFTER_WINDOW_MS = 150L
        private const val FOCUS_WINDOW_SETTLE_MS = 350L
        private const val FOCUS_REPEAT_WINDOW_MS = 2000L
        private const val MAX_HOME_ICON_NODES = 500
        private val KNOWN_HOME_PACKAGES = setOf(OXYGEN_HOME, PIXEL_HOME, AOSP_LAUNCHER)

        /**
         * Windows that are chrome, not the demo: notification shade controls,
         * permission dialogs, and the system's own UI.
         */
        private val SYSTEM_PACKAGES = setOf(
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "android",
        )

        /**
         * True when the user has enabled this service in system settings.
         *
         * The renderer asks (`getAccessibilityPermissionStatus`) so it can tell
         * the user why auto-zoom will be empty, so the answer has to come from
         * the setting rather than from whether we happen to be connected: the
         * setting is what survives a force-stop, and it is also what the user
         * can observe.
         */
        fun isEnabled(context: Context): Boolean {
            val target = android.content.ComponentName(
                context,
                TelemetryAccessibilityService::class.java,
            )
            val enabled = android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            return enabled.split(':')
                .mapNotNull { android.content.ComponentName.unflattenFromString(it.trim()) }
                .any { it.packageName == target.packageName && it.className == target.className }
        }
    }
}
