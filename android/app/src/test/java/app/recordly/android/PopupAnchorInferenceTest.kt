package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Heuristic A: a popup flush against exactly one small control in the
 * pre-popup snapshot names the tapped anchor. Display 1080x2378 at the
 * default density 2.625f gives alignTol = onscreenTol = max(12, round(16 *
 * 2.625)) = 42 px and clusterTol = max(8.0, 0.015 * 1080) = 16.2 px.
 */
class PopupAnchorInferenceTest {

    private val displayW = 1080
    private val displayH = 2378

    private fun rect(left: Int, top: Int, right: Int, bottom: Int) =
        PopupAnchorInference.IntRect(left, top, right, bottom)

    // The exact Play Store overflow case: popup below the toolbar, ⋮ flush
    // right and abutting the popup top; ← and mic share the toolbar row but
    // are not flush right, and the EditText is filtered out by size.
    private val playPopup = rect(430, 276, 1068, 612)
    private val menuButton = rect(924, 132, 1068, 276)
    private val backButton = rect(12, 132, 156, 276)
    private val micButton = rect(732, 132, 915, 276)
    private val editText = rect(168, 132, 912, 276)

    // A second flush candidate far below the popup (center ~480 px away).
    private val belowAnchor = rect(924, 612, 1068, 756)

    private fun findMatch(
        popup: PopupAnchorInference.IntRect,
        candidates: List<PopupAnchorInference.IntRect>,
        density: Float = 2.625f,
    ): PopupAnchorInference.MatchResult =
        PopupAnchorInference.findMatch(popup, candidates, displayW, displayH, density)

    @Test
    fun playOverflowPopup_returnsMatchedMenuButton() {
        assertTrue(PopupAnchorInference.isQualifyingPopup(playPopup, displayW, displayH))
        val result = findMatch(playPopup, listOf(menuButton, backButton, micButton, editText))
        assertEquals(PopupAnchorInference.MatchResult.Matched(menuButton), result)
    }

    @Test
    fun micOnlyCandidate_bottomMatchesButFlushOffBy153_returnsNoMatch() {
        // mic right edge 915 vs popup right 1068: 153 px > alignTol 42.
        val result = findMatch(playPopup, listOf(micButton))
        assertEquals(PopupAnchorInference.MatchResult.NoMatch, result)
    }

    @Test
    fun twoSeparateClusters_returnsAmbiguous() {
        val result = findMatch(playPopup, listOf(menuButton, belowAnchor))
        assertEquals(PopupAnchorInference.MatchResult.Ambiguous(2), result)
    }

    @Test
    fun duplicateIdenticalRects_stillReturnTheSingleRect() {
        val result = findMatch(playPopup, listOf(menuButton, menuButton.copy(), backButton))
        assertEquals(PopupAnchorInference.MatchResult.Matched(menuButton), result)
    }

    @Test
    fun offscreenDrawerAndOverlayPush_doNotQualify() {
        // Slide-in drawer hanging off the right edge.
        assertFalse(
            PopupAnchorInference.isQualifyingPopup(rect(908, 0, 1988, 2378), displayW, displayH),
        )
        // Full-display overlay pushed sideways during a transition.
        assertFalse(
            PopupAnchorInference.isQualifyingPopup(rect(1068, 0, 2148, 2378), displayW, displayH),
        )
    }

    @Test
    fun centeredDialog_withSurroundingButtons_returnsNoMatch() {
        val dialog = rect(120, 800, 960, 1500)
        assertTrue(PopupAnchorInference.isQualifyingPopup(dialog, displayW, displayH))
        val candidates = listOf(
            rect(480, 700, 600, 800), // above: abuts top, flush with neither side
            rect(480, 1500, 600, 1600), // below: abuts bottom, flush with neither side
            rect(0, 1000, 120, 1300), // left: abuts left, flush with neither top nor bottom
            rect(960, 1000, 1080, 1300), // right: abuts right, flush with neither
        )
        assertEquals(PopupAnchorInference.MatchResult.NoMatch, findMatch(dialog, candidates))
    }

    @Test
    fun gapGreaterThanTol_returnsNoMatch() {
        // Candidate bottom 233 vs popup top 276: gap 43 > alignTol 42.
        val candidate = rect(924, 89, 1068, 233)
        assertEquals(
            PopupAnchorInference.MatchResult.NoMatch,
            findMatch(playPopup, listOf(candidate)),
        )
    }

    @Test
    fun gapExactlyTol_returnsMatched() {
        // Candidate bottom 234 vs popup top 276: gap 42 == alignTol.
        val candidate = rect(924, 90, 1068, 234)
        assertEquals(
            PopupAnchorInference.MatchResult.Matched(candidate),
            findMatch(playPopup, listOf(candidate)),
        )
    }

    @Test
    fun popupAboveBottomBarAnchor_returnsMatched() {
        val popup = rect(430, 1864, 1068, 2200)
        val anchor = rect(924, 2200, 1068, 2344)
        assertEquals(
            PopupAnchorInference.MatchResult.Matched(anchor),
            findMatch(popup, listOf(anchor)),
        )
    }

    @Test
    fun popupRightOfSideAnchor_returnsMatched() {
        val popup = rect(156, 276, 800, 612)
        val anchor = rect(12, 276, 156, 612)
        assertEquals(
            PopupAnchorInference.MatchResult.Matched(anchor),
            findMatch(popup, listOf(anchor)),
        )
    }

    @Test
    fun popupLeftOfSideAnchor_returnsMatched() {
        val popup = rect(280, 276, 924, 612)
        val anchor = rect(924, 276, 1068, 612)
        assertEquals(
            PopupAnchorInference.MatchResult.Matched(anchor),
            findMatch(popup, listOf(anchor)),
        )
    }

    @Test
    fun candidateCenterInsidePopup_isRejected() {
        // 20 px sliver flush with the popup's left edge and top, but its
        // centre (420, 444) lies inside the popup inflated by alignTol:
        // behind-modal content must never become the anchor.
        val candidate = rect(410, 276, 430, 612)
        assertEquals(
            PopupAnchorInference.MatchResult.NoMatch,
            findMatch(playPopup, listOf(candidate)),
        )
    }

    @Test
    fun landscapeSwappedDisplay_returnsMatched() {
        // Play geometry transposed onto a 2378x1080 display.
        val popup = rect(276, 430, 612, 1068)
        val anchor = rect(132, 924, 276, 1068)
        assertTrue(PopupAnchorInference.isQualifyingPopup(popup, 2378, 1080))
        assertEquals(
            PopupAnchorInference.MatchResult.Matched(anchor),
            PopupAnchorInference.findMatch(popup, listOf(anchor, rect(132, 12, 276, 156)), 2378, 1080),
        )
    }

    @Test
    fun largeRowFlushCandidate_isFilteredReturnsNoMatch() {
        // Flush right and abutting the popup top, but 400 px wide > 0.28 * 1080.
        val row = rect(668, 132, 1068, 276)
        assertEquals(
            PopupAnchorInference.MatchResult.NoMatch,
            findMatch(playPopup, listOf(row)),
        )
    }

    @Test
    fun fullWidthBottomSheet_doesNotQualify() {
        assertFalse(
            PopupAnchorInference.isQualifyingPopup(rect(0, 1400, 1080, 2378), displayW, displayH),
        )
    }

    @Test
    fun degenerateDisplayOrPopup_returnsFalseAndNoMatch() {
        assertFalse(PopupAnchorInference.isQualifyingPopup(playPopup, 0, 0))
        assertFalse(PopupAnchorInference.isQualifyingPopup(rect(500, 500, 500, 700), displayW, displayH))
        assertEquals(
            PopupAnchorInference.MatchResult.NoMatch,
            PopupAnchorInference.findMatch(playPopup, listOf(menuButton), 0, 0),
        )
        assertEquals(
            PopupAnchorInference.MatchResult.NoMatch,
            findMatch(rect(500, 500, 500, 700), listOf(menuButton)),
        )
    }

    // --- Center-cluster dedupe (nested wrappers around one button) -----------

    @Test
    fun nestedWrappersSameCenter_dedupeToSingleClusterSmallestRect() {
        // Padded wrapper sharing the ⋮ button's exact center (996, 204):
        // both match the popup geometry, but they are one cluster, and the
        // smallest-area rect (the button itself, not the wrapper) wins.
        val wrapper = rect(916, 124, 1076, 284)
        val result = findMatch(playPopup, listOf(wrapper, menuButton))
        assertEquals(PopupAnchorInference.MatchResult.Matched(menuButton), result)
    }

    @Test
    fun centerOffsetBeyondClusterTol_returnsAmbiguous() {
        // Same row, flush and abutting, but the center sits 20 px from the
        // ⋮ center — beyond clusterTol 16.2 — so this is a second cluster.
        val shifted = rect(944, 132, 1088, 276)
        val result = findMatch(playPopup, listOf(menuButton, shifted))
        assertEquals(PopupAnchorInference.MatchResult.Ambiguous(2), result)
    }

    // --- Density-aware tolerances ---------------------------------------------

    @Test
    fun alignTolAndOnscreenTol_areDensityAware() {
        assertEquals(42, PopupAnchorInference.alignTol(2.625f))
        assertEquals(48, PopupAnchorInference.alignTol(3f))
        assertEquals(16, PopupAnchorInference.alignTol(1f))
        assertEquals(42, PopupAnchorInference.onscreenTol(2.625f))
        assertEquals(48, PopupAnchorInference.onscreenTol(3f))
    }

    @Test
    fun densityAwareAlignTol_14dpOffsetMatchesAtHighDensity() {
        // 45 px gap ≈ 15 dp at 3x: inside the 48 px tolerance at density 3,
        // outside the 16 px tolerance at density 1.
        val candidate = rect(924, 87, 1068, 231)
        assertEquals(
            PopupAnchorInference.MatchResult.Matched(candidate),
            findMatch(playPopup, listOf(candidate), density = 3f),
        )
        assertEquals(
            PopupAnchorInference.MatchResult.NoMatch,
            findMatch(playPopup, listOf(candidate), density = 1f),
        )
        // 42 px == exactly 14 dp at 3x, still inside tolerance.
        val exact14dp = rect(924, 90, 1068, 234)
        assertEquals(
            PopupAnchorInference.MatchResult.Matched(exact14dp),
            findMatch(playPopup, listOf(exact14dp), density = 3f),
        )
    }

    @Test
    fun densityIsClampedToUnitRange() {
        // Density 10 clamps to 5: tolerance 80 px accepts a 79 px gap.
        val wideGap = rect(924, 53, 1068, 197)
        assertEquals(
            PopupAnchorInference.MatchResult.Matched(wideGap),
            findMatch(playPopup, listOf(wideGap), density = 10f),
        )
        // Density 0 clamps to 1: tolerance 16 px accepts 16, rejects 17.
        val gap16 = rect(924, 116, 1068, 260)
        val gap17 = rect(924, 115, 1068, 259)
        assertEquals(
            PopupAnchorInference.MatchResult.Matched(gap16),
            findMatch(playPopup, listOf(gap16), density = 0f),
        )
        assertEquals(
            PopupAnchorInference.MatchResult.NoMatch,
            findMatch(playPopup, listOf(gap17), density = 0f),
        )
        // NaN density falls back to the 2.625 default rather than poisoning
        // every comparison (all NaN comparisons are false).
        assertEquals(
            PopupAnchorInference.MatchResult.Matched(menuButton),
            findMatch(playPopup, listOf(menuButton), density = Float.NaN),
        )
    }

    @Test
    fun tallPopupAt80PercentHeight_qualifiesAndMatches() {
        // Scrollable overflow-menu shape: 1902 px tall = 80% of 2378, wider
        // than the old 75% ceiling allowed, still under the 60% area cap.
        val tallPopup = rect(430, 276, 1068, 2178)
        assertTrue(PopupAnchorInference.isQualifyingPopup(tallPopup, displayW, displayH))
        assertEquals(
            PopupAnchorInference.MatchResult.Matched(menuButton),
            findMatch(tallPopup, listOf(menuButton, backButton)),
        )
    }

    // --- Multi-snapshot selection ---------------------------------------------
    //
    // The selector is generic over the snapshot type; the service wires it
    // to ClickSnapshot with finishedAtOf = { it.finishedAt } and
    // rectsOf = { it.rects } (reflection-free). These fakes mirror that.

    private data class FakeSnapshot(
        val windowId: Int,
        val pkg: String,
        val finishedAt: Long,
        val complete: Boolean,
        val rects: List<PopupAnchorInference.IntRect>,
    )

    private fun selectFake(
        snapshots: List<FakeSnapshot>,
        atUptime: Long,
        popupWindowId: Int = 99,
        popupPackage: String = "com.example.app",
    ): PopupSnapshotSelector.Selection<FakeSnapshot> =
        PopupSnapshotSelector.select(
            snapshots = snapshots,
            popupWindowId = popupWindowId,
            popupPackage = popupPackage,
            atUptime = atUptime,
            maxAgeMs = 12_000L,
            windowIdOf = { it.windowId },
            packageOf = { it.pkg },
            finishedAtOf = { it.finishedAt },
            completeOf = { it.complete },
            rectsOf = { it.rects },
            popup = playPopup,
            displayW = displayW,
            displayH = displayH,
            density = 2.625f,
        )

    @Test
    fun selectorPrefersCompleteSnapshotOverNewerPartial() {
        val partialNewer = FakeSnapshot(7, "com.example.app", 19_500L, complete = false, listOf(menuButton))
        val completeOlder = FakeSnapshot(7, "com.example.app", 18_000L, complete = true, listOf(menuButton))
        val result = selectFake(listOf(partialNewer, completeOlder), atUptime = 20_000L)
        val matched = result as PopupSnapshotSelector.Selection.Matched
        assertEquals(completeOlder, matched.snapshot)
        assertEquals(menuButton, matched.rect)
        assertEquals(1, matched.tried)
    }

    @Test
    fun selectorFallsThroughOnNoMatchToOlderSnapshot() {
        val completeNoMatch = FakeSnapshot(7, "com.example.app", 19_000L, complete = true, listOf(backButton))
        val completeMatch = FakeSnapshot(7, "com.example.app", 18_000L, complete = true, listOf(menuButton))
        val result = selectFake(listOf(completeNoMatch, completeMatch), atUptime = 20_000L)
        val matched = result as PopupSnapshotSelector.Selection.Matched
        assertEquals(completeMatch, matched.snapshot)
        assertEquals(2, matched.tried)
    }

    @Test
    fun selectorDoesNotFallThroughWhenCompleteSnapshotAmbiguous() {
        // Safety rule: a complete snapshot of the current window reporting
        // two clusters is genuinely ambiguous. An older snapshot with a
        // single match must NOT override it.
        val completeAmbiguous = FakeSnapshot(
            7, "com.example.app", 19_000L, complete = true, listOf(menuButton, belowAnchor),
        )
        val completeMatch = FakeSnapshot(7, "com.example.app", 18_000L, complete = true, listOf(menuButton))
        val result = selectFake(listOf(completeAmbiguous, completeMatch), atUptime = 20_000L)
        val ambiguous = result as PopupSnapshotSelector.Selection.AmbiguousComplete
        assertEquals(completeAmbiguous, ambiguous.snapshot)
        assertEquals(2, ambiguous.clusterCount)
        assertEquals(1, ambiguous.tried)
    }

    @Test
    fun selectorContinuesPastIncompleteAmbiguousToExhausted() {
        val incompleteAmbiguous = FakeSnapshot(
            7, "com.example.app", 19_000L, complete = false, listOf(menuButton, belowAnchor),
        )
        val result = selectFake(listOf(incompleteAmbiguous), atUptime = 20_000L)
        val exhausted = result as PopupSnapshotSelector.Selection.Exhausted
        assertEquals(1, exhausted.tried)
        assertEquals(1, exhausted.incompleteAmbiguous)
    }

    @Test
    fun selectorAgeMeasuredFromFinishedAt() {
        // finishedAt is what the service wires in: a snapshot that finished
        // 11 s ago is eligible under the 12 s window even though its build
        // started earlier still.
        val finished11sAgo = FakeSnapshot(7, "com.example.app", 9_000L, complete = true, listOf(menuButton))
        val matched = selectFake(listOf(finished11sAgo), atUptime = 20_000L)
            as PopupSnapshotSelector.Selection.Matched
        assertEquals(menuButton, matched.rect)

        val finished13sAgo = FakeSnapshot(7, "com.example.app", 7_000L, complete = true, listOf(menuButton))
        val exhausted = selectFake(listOf(finished13sAgo), atUptime = 20_000L)
            as PopupSnapshotSelector.Selection.Exhausted
        assertEquals(0, exhausted.tried)
    }

    @Test
    fun selectorSkipsPopupWindowSnapshot() {
        // The popup window's own snapshot must never be its own anchor source.
        val popupWindowSnap = FakeSnapshot(99, "com.example.app", 19_500L, complete = true, listOf(menuButton))
        val underlyingSnap = FakeSnapshot(7, "com.example.app", 19_000L, complete = true, listOf(menuButton))
        val matched = selectFake(
            listOf(popupWindowSnap, underlyingSnap), atUptime = 20_000L, popupWindowId = 99,
        ) as PopupSnapshotSelector.Selection.Matched
        assertEquals(underlyingSnap, matched.snapshot)
    }

    @Test
    fun selectorReflectionFreeRects_matchWithoutNodeIds() {
        // When the hidden getSourceNodeId reflection yields nothing, the
        // snapshot's bounds-by-id map is empty — but its rects were collected
        // during the BFS regardless, and inference runs on rects alone.
        val rectsOnly = FakeSnapshot(7, "com.example.app", 19_000L, complete = true, listOf(menuButton))
        val matched = selectFake(listOf(rectsOnly), atUptime = 20_000L)
            as PopupSnapshotSelector.Selection.Matched
        assertEquals(menuButton, matched.rect)
    }

    @Test
    fun selectorPrefersSamePackageCompleteSnapshot() {
        val otherPackageNewer = FakeSnapshot(8, "com.other.app", 19_500L, complete = true, listOf(menuButton))
        val samePackageOlder = FakeSnapshot(7, "com.example.app", 19_000L, complete = true, listOf(menuButton))
        val matched = selectFake(listOf(otherPackageNewer, samePackageOlder), atUptime = 20_000L)
            as PopupSnapshotSelector.Selection.Matched
        assertEquals(samePackageOlder, matched.snapshot)
    }

    // --- Home icon settle-refresh policy (Bug X) --------------------------------

    @Test
    fun homeRefreshPolicy_alwaysRunsSettleAttemptThenRetriesOnlyWhileEmpty() {
        // Attempt 0 is the unconditional settle refresh, icons or not.
        assertEquals(140L, HomeRefreshPolicy.nextDelayMs(attempt = 0, iconCount = 0))
        assertEquals(140L, HomeRefreshPolicy.nextDelayMs(attempt = 0, iconCount = 5))
        // Later attempts continue only while no icons have been found.
        assertEquals(400L, HomeRefreshPolicy.nextDelayMs(attempt = 1, iconCount = 0))
        assertEquals(900L, HomeRefreshPolicy.nextDelayMs(attempt = 2, iconCount = 0))
        assertNull(HomeRefreshPolicy.nextDelayMs(attempt = 1, iconCount = 3))
        assertNull(HomeRefreshPolicy.nextDelayMs(attempt = 2, iconCount = 1))
        // Bounded: no attempts beyond the configured delays.
        assertNull(HomeRefreshPolicy.nextDelayMs(attempt = 3, iconCount = 0))
        assertNull(HomeRefreshPolicy.nextDelayMs(attempt = 99, iconCount = 0))
    }
}
