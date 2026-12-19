package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the 2026-12-19 forensic reliability audit of
 * `recording-20261219-142414.mp4` and the TouchTelemetry code audit. Every
 * case replays an exact proven sequence against the pure policies the
 * production paths call — no Android types, no device.
 */
class TouchReliabilityTest {

    private fun pending(
        at: Long,
        pkg: String?,
        viewId: String?,
        className: String?,
        isTextInput: Boolean,
        centerX: Int,
        centerY: Int,
    ) = FocusArbitrator.Pending(
        atUptime = at,
        pkg = pkg,
        viewId = viewId,
        className = className,
        isTextInput = isTextInput,
        centerXPx = centerX,
        centerYPx = centerY,
        cx = centerX / 1080.0,
        cy = centerY / 2378.0,
        targetWidth = 0.05,
        targetHeight = 0.02,
    )

    private fun collectEmitted(
        outcome: FocusArbitrator.FocusOutcome,
        emitted: MutableList<FocusArbitrator.Pending>,
    ) {
        if (outcome is FocusArbitrator.FocusOutcome.DeferredWithFlushedPrevious) {
            emitted.add(outcome.flushed)
        }
    }

    // --- 1. Exact 142414 triple-burst replay ---------------------------------

    @Test
    fun tripleBurst_realClickCancelsDeferredFocusedAcrossDistance() {
        val arbitrator = FocusArbitrator()
        val emittedFocused = mutableListOf<FocusArbitrator.Pending>()
        val chrome = "com.android.chrome"
        val urlBar = "com.android.chrome:id/url_bar"
        val input = "android.widget.EditText"

        // FOCUSED 19662 url_bar [150,225,726,288] -> deferred, not emitted.
        val first = arbitrator.onFocused(
            pending(19_662L, chrome, urlBar, input, true, 438, 256),
        )
        collectEmitted(first, emittedFocused)
        assertTrue(first is FocusArbitrator.FocusOutcome.Deferred)

        // FOCUSED 19675 url_bar [192,120,768,288]: bar shifted 52 px while
        // expanding. Replaces the pending sighting (latest rect wins).
        val second = arbitrator.onFocused(
            pending(19_675L, chrome, urlBar, input, true, 480, 204),
        )
        collectEmitted(second, emittedFocused)
        assertTrue(second is FocusArbitrator.FocusOutcome.Replaced)

        // CLICKED 19718 at (132,648), 43 ms after the pending FOCUSED and
        // far across the screen: cancels it regardless of distance.
        val real = arbitrator.onRealClick(chrome, 19_718L)
        assertTrue(real is FocusArbitrator.RealClickOutcome.CancelledPending)
        assertEquals(1, arbitrator.suppressedByClick)
        assertNull(arbitrator.pending)

        // No grace expiry, no stop-flush: the phantom never emits. Exactly
        // one tap survives — the real click at (132,648) @ 19718.
        arbitrator.onGraceExpired(19_718L + 1_000L)?.let(emittedFocused::add)
        arbitrator.flushPending()?.let(emittedFocused::add)
        assertTrue(emittedFocused.isEmpty())
        assertEquals(0, arbitrator.emittedCount)
    }

    @Test
    fun realClickGraceBoundary_isInclusiveAt160ms() {
        val atBoundary = FocusArbitrator()
        atBoundary.onFocused(pending(1_000L, "pkg.a", null, "android.widget.Button", false, 10, 10))
        assertTrue(
            atBoundary.onRealClick("pkg.a", 1_160L) is
                FocusArbitrator.RealClickOutcome.CancelledPending,
        )

        val pastBoundary = FocusArbitrator()
        pastBoundary.onFocused(pending(1_000L, "pkg.a", null, "android.widget.Button", false, 10, 10))
        assertEquals(FocusArbitrator.RealClickOutcome.None, pastBoundary.onRealClick("pkg.a", 1_161L))
        assertEquals(0, pastBoundary.suppressedByClick)
    }

    @Test
    fun realClickJustAfterEmit_retractsEmittedFocused() {
        val arbitrator = FocusArbitrator()
        arbitrator.onFocused(pending(1_000L, "pkg.a", null, "android.widget.Button", false, 10, 10))
        // Grace expires with no real click: FOCUSED emits.
        assertEquals(1_000L, arbitrator.onGraceExpired(1_200L)?.atUptime)
        // Real click 150 ms after the emission (eventTime) retracts it.
        val outcome = arbitrator.onRealClick("pkg.a", 1_150L)
        assertTrue(outcome is FocusArbitrator.RealClickOutcome.RetractedEmitted)
        assertEquals(1_000L, (outcome as FocusArbitrator.RealClickOutcome.RetractedEmitted).pending.atUptime)
    }

    // --- 2. Standalone FOCUSED button (AI Mode +, relMs 32007) ----------------

    @Test
    fun standaloneFocusedButton_emitsAtOriginalTimeAfterGraceOrFlush() {
        // Exact audit geometry: 144x111 Button at 48,2190,192,2301 on a
        // 1080x2378 display, srcFlags=CV. FocusedButtonPolicy accepts it.
        val button = PopupAnchorInference.IntRect(48, 2190, 192, 2301)
        assertTrue(
            FocusedButtonPolicy.isFocusableButtonCandidate(
                "android.widget.Button", button, 1080, 2378, isClickable = true,
            ),
        )
        // Acceptance never requires the live isFocused flag (the opening
        // sheet stole it): visible + enabled + button candidate passes.
        assertTrue(
            FocusArbitration.isAcceptableFocusedWithoutLiveFocus(
                isVisibleToUser = true, isEnabled = true,
                isTextInput = false, isButtonCandidate = true,
            ),
        )
        assertFalse(
            FocusArbitration.isAcceptableFocusedWithoutLiveFocus(
                isVisibleToUser = false, isEnabled = true,
                isTextInput = false, isButtonCandidate = true,
            ),
        )

        val candidate = pending(
            32_007L, "com.android.chrome", null, "android.widget.Button", false, 120, 2245,
        )
        // Grace path: emits @32007 once 160 ms elapse with no real click.
        val byGrace = FocusArbitrator()
        byGrace.onFocused(candidate)
        assertNull(byGrace.onGraceExpired(32_007L + 159L))
        assertEquals(32_007L, byGrace.onGraceExpired(32_007L + 160L)?.atUptime)

        // Stop path: flushPending emits @32007 even inside the grace window.
        val byFlush = FocusArbitrator()
        byFlush.onFocused(candidate)
        assertEquals(32_007L, byFlush.flushPending()?.atUptime)
        assertEquals(1, byFlush.emittedCount)
    }

    // --- 3. Expanding-bar duplicate without a real click ----------------------

    @Test
    fun expandingBarDuplicateWithoutRealClick_emitsExactlyOnce() {
        val arbitrator = FocusArbitrator()
        val emitted = mutableListOf<FocusArbitrator.Pending>()
        val chrome = "com.android.chrome"
        val urlBar = "com.android.chrome:id/url_bar"
        val input = "android.widget.EditText"

        collectEmitted(
            arbitrator.onFocused(pending(19_662L, chrome, urlBar, input, true, 438, 256)),
            emitted,
        )
        collectEmitted(
            arbitrator.onFocused(pending(19_675L, chrome, urlBar, input, true, 480, 204)),
            emitted,
        )
        arbitrator.onGraceExpired(19_675L + 160L)?.let(emitted::add)

        // One tap, carrying the latest (settled) rect and its eventTime.
        assertEquals(1, emitted.size)
        assertEquals(19_675L, emitted.single().atUptime)
        assertEquals(480, emitted.single().centerXPx)

        // A further shifted duplicate inside 250 ms of the emission is
        // suppressed as an expanding-bar duplicate, position notwithstanding.
        val third = arbitrator.onFocused(
            pending(19_675L + 200L, chrome, urlBar, input, true, 520, 204),
        )
        assertEquals(FocusArbitrator.FocusOutcome.SuppressedExpanding, third)
    }

    // --- 4. FOCUS_REPEAT_WINDOW_MS = 450 ms ------------------------------------

    @Test
    fun sameCenterRepeat_suppressedAt100ms_acceptedAt600ms() {
        assertEquals(450L, FocusArbitration.FOCUS_REPEAT_WINDOW_MS)
        assertTrue(FocusArbitration.isSameCenterRepeat(10_000L, 500, 500, 10_450L, 524, 476))
        assertFalse(FocusArbitration.isSameCenterRepeat(10_000L, 500, 500, 10_451L, 500, 500))
        assertFalse(FocusArbitration.isSameCenterRepeat(10_000L, 500, 500, 10_100L, 525, 500))

        val arbitrator = FocusArbitrator()
        arbitrator.onFocused(pending(10_000L, "pkg.a", null, "android.widget.Button", false, 500, 500))
        arbitrator.onGraceExpired(10_160L) // emitted

        // Repeat at +100 ms: suppressed.
        assertEquals(
            FocusArbitrator.FocusOutcome.SuppressedRepeat,
            arbitrator.onFocused(pending(10_100L, "pkg.a", null, "android.widget.Button", false, 500, 500)),
        )
        // Deliberate second tap at +600 ms: accepted (deferred).
        assertTrue(
            arbitrator.onFocused(pending(10_600L, "pkg.a", null, "android.widget.Button", false, 500, 500))
                is FocusArbitrator.FocusOutcome.Deferred,
        )
    }

    // --- 5. Out-of-order late acceptClick (T4) --------------------------------

    @Test
    fun lateOutOfOrderClick_insertsWithoutClobberingPendingRelease() {
        // Mirrors the production branch: a late click (eventTime before the
        // pending click's) inserts its own pair and leaves the pending
        // click — and its real release timestamp — untouched.
        var pendingClickAt: Long? = 5_000L
        var pendingReleaseAt = 5_220L
        val inserted = ArrayList<Long>()
        fun accept(at: Long) {
            if (ClickPairOrdering.isLateOutOfOrder(pendingClickAt, at)) {
                inserted.add(at)
            } else {
                pendingClickAt = at
                pendingReleaseAt = at + 220L
            }
        }

        accept(4_800L) // late retry for the earlier physical tap
        assertEquals(listOf(4_800L), inserted)
        assertEquals(5_000L, pendingClickAt)
        assertEquals(5_220L, pendingReleaseAt)

        accept(6_000L) // in-order: becomes the new pending click
        assertEquals(6_000L, pendingClickAt)
        assertFalse(ClickPairOrdering.isLateOutOfOrder(null, 1_000L))
        assertFalse(ClickPairOrdering.isLateOutOfOrder(5_000L, 5_000L))
    }

    // --- 6. Snapshot eligibility (B3) ------------------------------------------

    @Test
    fun preTapSnapshot_startedBeforeTap_finishedAfterTap_isEligible() {
        // Build ran 1000 -> 1400; the tap landed mid-build at 1200.
        assertTrue(SnapshotEligibility.isSnapshotEligible(1_000L, 1_400L, 1_200L, 15_000L))
        assertTrue(SnapshotEligibility.isSnapshotEligible(1_000L, 1_400L, 1_000L, 15_000L))
        assertTrue(SnapshotEligibility.isSnapshotEligible(1_000L, 1_400L, 1_400L, 15_000L))
        // Started after the tap (beyond clock tolerance): a different screen.
        assertFalse(SnapshotEligibility.isSnapshotEligible(1_000L, 1_400L, 949L, 15_000L))
        // Finished so long after the tap it cannot describe it.
        assertFalse(SnapshotEligibility.isSnapshotEligible(1_000L, 5_000L, 1_200L, 15_000L))
        // Ordinary ageing still applies from finishedAt.
        assertTrue(SnapshotEligibility.isSnapshotEligible(1_000L, 1_400L, 16_400L, 15_000L))
        assertFalse(SnapshotEligibility.isSnapshotEligible(1_000L, 1_400L, 16_401L, 15_000L))
        assertFalse(SnapshotEligibility.isSnapshotEligible(1_000L, 1_400L, 1_200L, -1L))
    }

    @Test
    fun popupSelector_preTapSnapshotFinishedAfterTap_stillMatches() {
        // Same eligibility through the selector: the snapshot finished
        // 200 ms after the popup-anchor tap time but started before it.
        data class FakeSnapshot(
            val windowId: Int,
            val pkg: String,
            val startedAt: Long,
            val finishedAt: Long,
            val complete: Boolean,
            val rects: List<PopupAnchorInference.IntRect>,
        )

        val popup = PopupAnchorInference.IntRect(430, 276, 1068, 612)
        val menuButton = PopupAnchorInference.IntRect(924, 132, 1068, 276)
        val snapshot = FakeSnapshot(7, "com.example.app", 1_000L, 1_400L, true, listOf(menuButton))
        val selection = PopupSnapshotSelector.select(
            snapshots = listOf(snapshot),
            popupWindowId = 99,
            popupPackage = "com.example.app",
            atUptime = 1_200L,
            maxAgeMs = 12_000L,
            windowIdOf = { it.windowId },
            packageOf = { it.pkg },
            finishedAtOf = { it.finishedAt },
            completeOf = { it.complete },
            startedAtOf = { it.startedAt },
            rectsOf = { it.rects },
            popup = popup,
            displayW = 1080,
            displayH = 2378,
            density = 2.625f,
        )
        val matched = selection as PopupSnapshotSelector.Selection.Matched
        assertEquals(menuButton, matched.rect)
    }

    // --- 7. Pre-origin drop (B5) -------------------------------------------------

    @Test
    fun preOriginPair_downBeforeAlignedOrigin_isDroppedNotClamped() {
        // Down at 900 against an aligned origin of 1000: encoder pre-roll.
        assertEquals(-100L, OriginAlignment.elapsedMs(900L, 1_000L, 0L))
        assertTrue(OriginAlignment.isPreOrigin(900L, 1_000L, 0L))
        assertTrue(OriginAlignment.shouldDropPair(900L, 1_000L, 0L))
        // Exactly at the origin is kept (strictly-precedes only).
        assertFalse(OriginAlignment.shouldDropPair(1_000L, 1_000L, 0L))
        // Paused offset counts: raw 1500 - origin 1000 - paused 600 < 0.
        assertTrue(OriginAlignment.shouldDropPair(1_500L, 1_000L, 600L))
        assertFalse(OriginAlignment.shouldDropPair(1_500L, 1_000L, 50L))
        assertEquals(450L, OriginAlignment.elapsedMs(1_500L, 1_000L, 50L))
    }

    // --- 8. I1 WIN_CONTENT source-read gating -------------------------------------

    @Test
    fun winContentGate_skipsUntilControlChangeOrThrottleElapses() {
        val controlMask = 0x2004 // STATE_DESCRIPTION | CHECKED (API 36 bit)
        // No control change, throttle not elapsed (249 ms): skip the read.
        assertFalse(WinContentSourceGate.shouldReadSource(0, controlMask, 1_000L, 1_249L))
        // Throttle elapsed (250 ms): read.
        assertTrue(WinContentSourceGate.shouldReadSource(0, controlMask, 1_000L, 1_250L))
        // Control-state change bit set: read immediately.
        assertTrue(WinContentSourceGate.shouldReadSource(controlMask, controlMask, 1_000L, 1_100L))
        // Unrelated change bits do not force a read.
        assertFalse(WinContentSourceGate.shouldReadSource(0x1, controlMask, 1_000L, 1_100L))
        // First sample for a window always reads.
        assertTrue(WinContentSourceGate.shouldReadSource(0, controlMask, 0L, 1_100L))
    }

    // --- Supporting policies ------------------------------------------------------

    @Test
    fun walkBudget_expiresAtDeadline() {
        assertEquals(1_700L, WalkBudget.deadline(1_000L, WalkBudget.HOME_ICON_BUDGET_MS))
        assertFalse(WalkBudget.isExpired(1_000L, 1_699L, WalkBudget.HOME_ICON_BUDGET_MS))
        assertTrue(WalkBudget.isExpired(1_000L, 1_700L, WalkBudget.HOME_ICON_BUDGET_MS))
        assertEquals(700L, WalkBudget.HOME_ICON_BUDGET_MS)
    }

    @Test
    fun imeStamp_recentSamePackageFocus_wins() {
        assertEquals(1_000L, ImeTapStamping.stampAt(1_000L, 1_500L, samePackage = true))
        assertEquals(1_000L, ImeTapStamping.stampAt(1_000L, 2_200L, samePackage = true))
        assertEquals(2_201L, ImeTapStamping.stampAt(1_000L, 2_201L, samePackage = true))
        assertEquals(1_500L, ImeTapStamping.stampAt(1_000L, 1_500L, samePackage = false))
        assertEquals(1_500L, ImeTapStamping.stampAt(null, 1_500L, samePackage = true))
    }

    @Test
    fun arbitrationConstants_matchAuditContract() {
        assertEquals(160L, FocusArbitration.FOCUSED_REAL_CLICK_GRACE_MS)
        assertEquals(300L, FocusArbitration.FOCUSED_PENDING_REPLACE_WINDOW_MS)
        assertEquals(250L, FocusArbitration.EXPANDING_BAR_DEDUPE_MS)
    }

    // --- 9. Ask-bar phantom duplicate (145139 taps #11/#12) ----------------------
    //
    // tap #11 FOCUSED rel19398 cy=0.5077 (layout-shifted mid-screen rect)
    // tap #12 CLICKED rel19399 cy=0.9468 (settled Ask bar), 1 ms later.
    // Exactly one tap must survive: the real CLICKED at cy=0.9468 @19399.

    @Test
    fun askBarPhantom_focusedThenClickOneMsLater_exactlyOneRealTapSurvives() {
        val arbitrator = FocusArbitrator()
        val emittedFocused = mutableListOf<FocusArbitrator.Pending>()
        val chrome = "com.android.chrome"

        // FOCUSED rel19398 at cy=0.5077 (mid-screen, pre-shift rect).
        val focused = arbitrator.onFocused(
            pending(19_398L, chrome, "com.android.chrome:id/omnibox", "android.widget.EditText", true, 540, 1207),
        )
        collectEmitted(focused, emittedFocused)
        assertTrue(focused is FocusArbitrator.FocusOutcome.Deferred)
        assertEquals(0.5077, arbitrator.pending!!.cy, 0.001)

        // CLICKED rel19399 at cy=0.9468: 1 ms later, ~1045 px away. The
        // temporal arbitration cancels the pending FOCUSED regardless of
        // distance; the spatial same-center dedupe alone missed this.
        val real = arbitrator.onRealClick(chrome, 19_399L)
        assertTrue(real is FocusArbitrator.RealClickOutcome.CancelledPending)
        assertEquals(1, arbitrator.suppressedByClick)
        assertNull(arbitrator.pending)

        // Grace expiry and stop-flush emit nothing: zero phantoms, and the
        // Clicked pair (cy=0.9468 @19399) is the only tap.
        arbitrator.onGraceExpired(19_399L + 1_000L)?.let(emittedFocused::add)
        arbitrator.flushPending()?.let(emittedFocused::add)
        assertTrue(emittedFocused.isEmpty())
        assertEquals(0, arbitrator.emittedCount)
    }

    @Test
    fun askBarPhantom_clickProcessedFirst_focusedEmitSuppressedTemporally() {
        // Reverse processing order (retry/out-of-order/main-thread lag): the
        // real CLICKED @19399 was accepted first, then the FOCUSED @19398
        // tries to emit. Arbitrator cancellation never sees it (the click
        // came first), so emitFocusedLocked's temporal arm must suppress it
        // distance-free — this is the escaped-phantom mechanism.
        assertTrue(FocusArbitration.shouldSuppressFocusedEmitForRealClick(
            previousSource = "com.android.chrome", previousSemantic = false,
            previousAtUptime = 19_399L,
            pendingSource = "com.android.chrome", pendingAtUptime = 19_398L,
        ))
        // Same-package real click 201 ms away: outside the window, focused emits.
        assertFalse(FocusArbitration.shouldSuppressFocusedEmitForRealClick(
            previousSource = "com.android.chrome", previousSemantic = false,
            previousAtUptime = 19_599L,
            pendingSource = "com.android.chrome", pendingAtUptime = 19_398L,
        ))
        // A previous *semantic* tap never suppresses via this arm (spatial
        // dedupe still applies there).
        assertFalse(FocusArbitration.shouldSuppressFocusedEmitForRealClick(
            previousSource = "com.android.chrome", previousSemantic = true,
            previousAtUptime = 19_399L,
            pendingSource = "com.android.chrome", pendingAtUptime = 19_398L,
        ))
        // Different package or no previous tap: focused emits normally.
        assertFalse(FocusArbitration.shouldSuppressFocusedEmitForRealClick(
            previousSource = "com.example.other", previousSemantic = false,
            previousAtUptime = 19_399L,
            pendingSource = "com.android.chrome", pendingAtUptime = 19_398L,
        ))
        assertFalse(FocusArbitration.shouldSuppressFocusedEmitForRealClick(
            previousSource = null, previousSemantic = false, previousAtUptime = null,
            pendingSource = "com.android.chrome", pendingAtUptime = 19_398L,
        ))
    }

    @Test
    fun askBarPhantom_semanticPairRetractWindow_isDistanceFreeAndBounded() {
        assertEquals(200L, FocusArbitration.REAL_CLICK_RETRACT_AFTER_EMIT_MS)
        // PendingClick/tail retract decision: semantic FOCUSED @19398,
        // real CLICKED @19399 (1 ms, far rect) retracts.
        assertTrue(FocusArbitration.shouldRetractSemanticForRealClick(
            semanticSource = "com.android.chrome", semanticAtUptime = 19_398L,
            semantic = true,
            realSource = "com.android.chrome", realAtUptime = 19_399L,
        ))
        // Boundary inclusive at exactly 200 ms, either order.
        assertTrue(FocusArbitration.isWithinRealClickRetractWindow(19_398L, 19_598L))
        assertTrue(FocusArbitration.isWithinRealClickRetractWindow(19_598L, 19_398L))
        assertTrue(FocusArbitration.isWithinRealClickRetractWindow(19_399L, 19_398L))
        assertFalse(FocusArbitration.isWithinRealClickRetractWindow(19_398L, 19_599L))
        // Wrong package, non-semantic previous, or missing stamp: no retract.
        assertFalse(FocusArbitration.shouldRetractSemanticForRealClick(
            semanticSource = "com.android.chrome", semanticAtUptime = 19_398L,
            semantic = true,
            realSource = "com.example.other", realAtUptime = 19_399L,
        ))
        assertFalse(FocusArbitration.shouldRetractSemanticForRealClick(
            semanticSource = "com.android.chrome", semanticAtUptime = 19_398L,
            semantic = false,
            realSource = "com.android.chrome", realAtUptime = 19_399L,
        ))
        assertFalse(FocusArbitration.shouldRetractSemanticForRealClick(
            semanticSource = null, semanticAtUptime = null, semantic = true,
            realSource = "com.android.chrome", realAtUptime = 19_399L,
        ))
    }

    @Test
    fun askBarPhantom_standaloneFocusedStillEmitsWithoutRecentRealClick() {
        // Guard the new temporal arm: a genuine FOCUSED-only tap (no real
        // click inside 200 ms for the package) must still emit once.
        assertFalse(FocusArbitration.shouldSuppressFocusedEmitForRealClick(
            previousSource = "com.android.chrome", previousSemantic = false,
            previousAtUptime = 10_000L,
            pendingSource = "com.android.chrome", pendingAtUptime = 32_007L,
        ))
        val arbitrator = FocusArbitrator()
        arbitrator.onFocused(
            pending(32_007L, "com.android.chrome", null, "android.widget.Button", false, 120, 2245),
        )
        assertEquals(32_007L, arbitrator.onGraceExpired(32_007L + 160L)?.atUptime)
        assertEquals(1, arbitrator.emittedCount)
    }
}
