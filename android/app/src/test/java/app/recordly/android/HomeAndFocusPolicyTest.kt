package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression policies for the 2026-12-19 forensic audit of
 * `recording-20261219-140314.mp4`:
 *
 * - HomeIconCache: a 2nd Home visit whose reads returned 0 icons wiped the
 *   20 icons read on the 1st visit, so launching Chrome missed with
 *   `reason=noIcons`. The last-known-good map must survive empty re-reads
 *   and ordinary Home returns, and only die on rotation/display-size
 *   change, session reset, or a different launcher.
 * - FocusedButtonPolicy: a tapped WebView `+` Button produced only
 *   `TYPE_VIEW_FOCUSED` (no CLICKED) and was discarded because only text
 *   inputs were accepted. Small clickable button-role nodes must pass;
 *   full-width rows and container classes must not.
 */
class HomeAndFocusPolicyTest {

    private val displayW = 1080
    private val displayH = 2378

    private fun rect(left: Int, top: Int, right: Int, bottom: Int) =
        PopupAnchorInference.IntRect(left, top, right, bottom)

    private fun icon(left: Int, top: Int) = rect(left, top, left + 144, top + 144)

    // --- HomeIconCache -----------------------------------------------------

    @Test
    fun homeCache_retainsLastGoodWhenSecondVisitReadsEmpty() {
        val cache = HomeIconCache()
        val firstVisit = mapOf(
            "com.android.chrome" to icon(100, 800),
            "com.example.maps" to icon(300, 800),
        ) + (0 until 18).associate { "com.example.app$it" to icon(10 + it, 1000 + it) }
        assertEquals(20, firstVisit.size)
        assertTrue(cache.record("com.android.launcher", firstVisit, displayW, displayH))

        // 2nd Home visit: every settle attempt reads 0 icons. That must
        // never wipe the last-known-good map.
        assertFalse(cache.record("com.android.launcher", emptyMap(), displayW, displayH))
        assertEquals(20, cache.size)
        assertEquals(
            firstVisit,
            cache.fallbackFor("com.android.launcher", displayW, displayH),
        )
    }

    @Test
    fun homeCache_replacesOnlyWhenNonEmptyReadArrives() {
        val cache = HomeIconCache()
        val first = mapOf("com.android.chrome" to icon(100, 800))
        val second = mapOf(
            "com.android.chrome" to icon(120, 820),
            "com.example.maps" to icon(340, 820),
        )
        assertTrue(cache.record("launcher.a", first, displayW, displayH))
        assertTrue(cache.record("launcher.a", second, displayW, displayH))
        assertEquals(second, cache.fallbackFor("launcher.a", displayW, displayH))
    }

    @Test
    fun homeCache_clearsOnRotationDisplaySizeChange() {
        val cache = HomeIconCache()
        val icons = mapOf("com.android.chrome" to icon(100, 800))
        assertTrue(cache.record("launcher.a", icons, displayW, displayH))

        // Same size: nothing dropped.
        assertFalse(cache.onDisplaySizeChanged(displayW, displayH))
        assertEquals(icons, cache.fallbackFor("launcher.a", displayW, displayH))

        // Even before any explicit clear, a size mismatch must refuse.
        assertNull(cache.fallbackFor("launcher.a", displayH, displayW))

        // Rotation (swapped dimensions): dropped for good.
        assertTrue(cache.onDisplaySizeChanged(displayH, displayW))
        assertEquals(0, cache.size)
        assertNull(cache.fallbackFor("launcher.a", displayW, displayH))
        assertNull(cache.fallbackFor("launcher.a", displayH, displayW))
    }

    @Test
    fun homeCache_clearsOnSessionReset() {
        val cache = HomeIconCache()
        val icons = mapOf("com.android.chrome" to icon(100, 800))
        assertTrue(cache.record("launcher.a", icons, displayW, displayH))

        cache.clear()

        assertEquals(0, cache.size)
        assertNull(cache.fallbackFor("launcher.a", displayW, displayH))
    }

    @Test
    fun homeCache_rejectsCrossPackageFallback() {
        val cache = HomeIconCache()
        val iconsA = mapOf("com.android.chrome" to icon(100, 800))
        assertTrue(cache.record("launcher.a", iconsA, displayW, displayH))

        // Never projected onto a different launcher.
        assertNull(cache.fallbackFor("launcher.b", displayW, displayH))
        assertNull(cache.fallbackFor(null, displayW, displayH))

        // Recording the other launcher replaces the entry wholesale.
        val iconsB = mapOf("com.android.chrome" to icon(200, 900))
        assertTrue(cache.record("launcher.b", iconsB, displayW, displayH))
        assertNull(cache.fallbackFor("launcher.a", displayW, displayH))
        assertEquals(iconsB, cache.fallbackFor("launcher.b", displayW, displayH))
    }

    @Test
    fun homeCache_rejectsEmptyNullAndDegenerateRecords() {
        val cache = HomeIconCache()
        val icons = mapOf("com.android.chrome" to icon(100, 800))
        assertFalse(cache.record(null, icons, displayW, displayH))
        assertFalse(cache.record("  ", icons, displayW, displayH))
        assertFalse(cache.record("launcher.a", emptyMap(), displayW, displayH))
        assertFalse(cache.record("launcher.a", icons, 0, displayH))
        assertFalse(cache.record("launcher.a", icons, displayW, 0))
        assertEquals(0, cache.size)
        assertNull(cache.fallbackFor("launcher.a", displayW, displayH))
        // No recorded size yet: a display-change notification drops nothing.
        assertFalse(cache.onDisplaySizeChanged(displayH, displayW))
    }

    // --- FocusedButtonPolicy -------------------------------------------------

    private fun isCandidate(
        className: String?,
        r: PopupAnchorInference.IntRect,
        w: Int = displayW,
        h: Int = displayH,
        clickable: Boolean = true,
    ): Boolean = FocusedButtonPolicy.isFocusableButtonCandidate(className, r, w, h, clickable)

    @Test
    fun focusedButton_acceptsWebViewPlusAttachButton() {
        // The exact audit miss: 150x111 px Button at 57,2154,207,2265,
        // FOCUSED with zero CLICKED, on a 1080x2378 display.
        assertTrue(
            isCandidate("android.widget.Button", rect(57, 2154, 207, 2265)),
        )
    }

    @Test
    fun focusedButton_rejectsFullWidthSheetRow() {
        // The affordance right after that tap: a full-width focused row
        // (0,792,1080,939) — width 1080 > 0.35 * 1080. Autofocused sheet
        // rows must never become taps.
        assertFalse(
            isCandidate("android.widget.Button", rect(0, 792, 1080, 939)),
        )
    }

    @Test
    fun focusedButton_rejectsContainerAndNonButtonClasses() {
        val small = rect(100, 1000, 250, 1111)
        for (cls in listOf(
            "android.widget.FrameLayout",
            "android.widget.LinearLayout",
            "android.view.ViewGroup",
            "android.webkit.WebView",
            "android.widget.ScrollView",
            "androidx.recyclerview.widget.RecyclerView",
            "android.widget.EditText",
            null,
        )) {
            assertFalse("class=$cls", isCandidate(cls, small))
        }
    }

    @Test
    fun focusedButton_acceptsStandardButtonRoles() {
        val small = rect(100, 1000, 250, 1111)
        for (cls in listOf(
            "android.widget.Button",
            "android.widget.ImageButton",
            "android.widget.ToggleButton",
            "com.google.android.material.floatingactionbutton.FloatingActionButton",
            "com.google.android.material.chip.Chip",
        )) {
            assertTrue("class=$cls", isCandidate(cls, small))
        }
    }

    @Test
    fun focusedButton_rejectsNonClickableAndOversizeGeometry() {
        // Focus alone on a non-clickable button is navigation, not a tap.
        assertFalse(
            isCandidate("android.widget.Button", rect(57, 2154, 207, 2265), clickable = false),
        )
        // Taller than 16% of the display height (380 px at 2378) is a row,
        // not a button, even when narrow.
        assertFalse(
            isCandidate("android.widget.Button", rect(100, 1000, 250, 1500)),
        )
        // Wider than 35% of the display width (378 px at 1080).
        assertFalse(
            isCandidate("android.widget.Button", rect(100, 1000, 500, 1111)),
        )
    }

    @Test
    fun focusedButton_geometryBoundariesAreInclusive() {
        // 1000x1000 display: limits are exactly 350 wide / 160 tall.
        assertTrue(isCandidate("android.widget.Button", rect(0, 0, 350, 160), 1000, 1000))
        assertFalse(isCandidate("android.widget.Button", rect(0, 0, 351, 160), 1000, 1000))
        assertFalse(isCandidate("android.widget.Button", rect(0, 0, 350, 161), 1000, 1000))
    }

    @Test
    fun focusedButton_rejectsDegenerateDisplayAndRect() {
        val button = "android.widget.Button"
        assertFalse(isCandidate(button, rect(57, 2154, 207, 2265), w = 0))
        assertFalse(isCandidate(button, rect(57, 2154, 207, 2265), h = 0))
        assertFalse(isCandidate(button, rect(57, 2154, 207, 2265), w = -1080, h = -2378))
        assertFalse(isCandidate(button, rect(500, 500, 500, 700))) // zero width
        assertFalse(isCandidate(button, rect(500, 500, 700, 500))) // zero height
        assertFalse(isCandidate(button, rect(700, 500, 500, 700))) // inverted
    }

    // --- HomeIconCache.merge (drawer/folder/partial reads) -------------------

    @Test
    fun homeCache_mergeAddsDrawerIconsWithoutWipingPageOne() {
        val cache = HomeIconCache()
        val pageOne = mapOf(
            "com.android.chrome" to icon(100, 800),
            "com.example.maps" to icon(300, 800),
        )
        assertTrue(cache.record("com.android.launcher", pageOne, displayW, displayH))

        // Opening the drawer reads a different page: Chrome refreshed,
        // Gallery newly seen. Page-1 Maps must survive.
        val drawer = mapOf(
            "com.android.chrome" to icon(120, 820),
            "com.example.gallery" to icon(500, 1200),
        )
        assertTrue(cache.merge("com.android.launcher", drawer, displayW, displayH))
        assertEquals(
            mapOf(
                "com.android.chrome" to icon(120, 820),
                "com.example.maps" to icon(300, 800),
                "com.example.gallery" to icon(500, 1200),
            ),
            cache.fallbackFor("com.android.launcher", displayW, displayH),
        )
    }

    @Test
    fun homeCache_mergePartialIncompleteReadNeverShrinksFullerMap() {
        val cache = HomeIconCache()
        val full = (0 until 20).associate { "com.example.app$it" to icon(10 + it, 1000 + it) }
        assertTrue(cache.record("launcher.a", full, displayW, displayH))

        // A capped walk (500-node/700 ms budget) sees only 2 icons: one
        // refreshed rect, one genuinely new package. Nothing is wiped.
        val partial = mapOf(
            "com.example.app0" to icon(999, 1999),
            "com.example.newapp" to icon(700, 1400),
        )
        assertTrue(cache.merge("launcher.a", partial, displayW, displayH, incomplete = true))
        val merged = cache.fallbackFor("launcher.a", displayW, displayH)!!
        assertEquals(21, merged.size)
        assertEquals(icon(999, 1999), merged["com.example.app0"])
        assertEquals(icon(700, 1400), merged["com.example.newapp"])
        assertEquals(full["com.example.app19"], merged["com.example.app19"])
        assertEquals(full["com.example.app7"], merged["com.example.app7"])

        // Empty and degenerate merges change nothing.
        assertFalse(cache.merge("launcher.a", emptyMap(), displayW, displayH, incomplete = true))
        assertFalse(cache.merge(null, partial, displayW, displayH))
        assertFalse(cache.merge("launcher.a", partial, 0, displayH))
        assertEquals(21, cache.size)
    }

    @Test
    fun homeCache_mergeReplacesOnDifferentLauncherOrDisplaySize() {
        val cache = HomeIconCache()
        val iconsA = mapOf(
            "com.android.chrome" to icon(100, 800),
            "com.example.maps" to icon(300, 800),
        )
        assertTrue(cache.record("launcher.a", iconsA, displayW, displayH))

        // A different launcher replaces wholesale (never merges across).
        val iconsB = mapOf("com.android.chrome" to icon(200, 900))
        assertTrue(cache.merge("launcher.b", iconsB, displayW, displayH))
        assertEquals(iconsB, cache.fallbackFor("launcher.b", displayW, displayH))
        assertNull(cache.fallbackFor("launcher.a", displayW, displayH))

        // A rotated display replaces wholesale as well.
        val rotated = mapOf("com.example.maps" to icon(50, 60))
        assertTrue(cache.merge("launcher.b", rotated, displayH, displayW))
        assertEquals(rotated, cache.fallbackFor("launcher.b", displayH, displayW))
        assertNull(cache.fallbackFor("launcher.b", displayW, displayH))
    }

    // --- HomeLaunchPolicy: clear/keep, expiry, merging -----------------------

    @Test
    fun homeLaunch_unmatchedIntermediateStateKeepsHome_matchedAcceptedClears() {
        // Folder/drawer/search/unmapped-splash WIN_STATEs resolve to no icon
        // (or a rejected synth): Home state must survive them all.
        assertFalse(HomeLaunchPolicy.shouldClearHomeOnLaunch(iconPresent = false, activationAccepted = true))
        assertFalse(HomeLaunchPolicy.shouldClearHomeOnLaunch(iconPresent = true, activationAccepted = false))
        assertFalse(HomeLaunchPolicy.shouldClearHomeOnLaunch(iconPresent = false, activationAccepted = false))
        // Only a matched launch whose activation emitted consumes Home.
        assertTrue(HomeLaunchPolicy.shouldClearHomeOnLaunch(iconPresent = true, activationAccepted = true))
    }

    @Test
    fun homeLaunch_stateExpiryBoundaryIs30Seconds() {
        assertEquals(30_000L, HomeLaunchPolicy.HOME_STATE_EXPIRY_MS)
        assertFalse(HomeLaunchPolicy.isHomeStateExpired(1_000L, 1_000L))
        assertFalse(HomeLaunchPolicy.isHomeStateExpired(1_000L, 31_000L))
        assertTrue(HomeLaunchPolicy.isHomeStateExpired(1_000L, 31_001L))
        // No recorded entry is never "expired" (nothing to expire).
        assertFalse(HomeLaunchPolicy.isHomeStateExpired(0L, 999_999L))
    }

    @Test
    fun homeLaunch_effectiveIconsMergeLastGoodPlusVisible_visibleWinsPerKey() {
        val chromeOld = icon(100, 800)
        val chromeNew = icon(120, 820)
        val maps = icon(300, 800)
        val gallery = icon(500, 1200)
        val lastGood = mapOf("com.android.chrome" to chromeOld, "com.example.maps" to maps)
        val visible = mapOf("com.android.chrome" to chromeNew, "com.example.gallery" to gallery)

        assertEquals(
            mapOf(
                "com.android.chrome" to chromeNew,
                "com.example.maps" to maps,
                "com.example.gallery" to gallery,
            ),
            HomeLaunchPolicy.effectiveIcons(lastGood, visible),
        )
        assertEquals("merged", HomeLaunchPolicy.effectiveSource(visible.size, lastGood.size))
        assertEquals("visible", HomeLaunchPolicy.effectiveSource(2, 0))
        assertEquals("lastGood", HomeLaunchPolicy.effectiveSource(0, 2))
        assertEquals("none", HomeLaunchPolicy.effectiveSource(0, 0))
        // Neither side leaks into the other.
        assertEquals(lastGood, HomeLaunchPolicy.effectiveIcons(lastGood, emptyMap()))
        assertEquals(visible, HomeLaunchPolicy.effectiveIcons(emptyMap(), visible))
    }

    @Test
    fun homeIcons_duplicateDockAndWorkspaceKeepsFirstRect() {
        // The same app sits on the dock AND the workspace: the first valid
        // rect wins and the app is never banned (the old exclusion removed
        // dup + workspace, losing the launch entirely).
        val matched = HashMap<String, PopupAnchorInference.IntRect>()
        val dock = icon(100, 2100)
        val workspace = icon(100, 800)
        assertTrue(HomeLaunchPolicy.putFirstWins(matched, "com.android.chrome", dock))
        assertFalse(HomeLaunchPolicy.putFirstWins(matched, "com.android.chrome", workspace))
        assertEquals(dock, matched["com.android.chrome"])
        assertEquals(1, matched.size)
        // Other packages are unaffected.
        assertTrue(HomeLaunchPolicy.putFirstWins(matched, "com.example.maps", icon(300, 800)))
        assertEquals(2, matched.size)
    }

    // --- HomeLaunchPolicy: dock-splash timeout flush --------------------------

    @Test
    fun dockSplashFlush_firesAtPlus500MsOnlyWhenUncovered() {
        assertEquals(500L, HomeLaunchPolicy.DOCK_SPLASH_FLUSH_MS)
        val splashAt = 10_000L
        val target = "com.example.target"
        val home = "com.android.launcher"
        assertFalse(HomeLaunchPolicy.shouldFlushDockSplash(
            nowUptime = splashAt + 499L, splashAtUptime = splashAt,
            splashTarget = target, homePackage = home,
            homeClickSeen = false, hasAcceptedLauncherTap = false,
        ))
        assertTrue(HomeLaunchPolicy.shouldFlushDockSplash(
            nowUptime = splashAt + 500L, splashAtUptime = splashAt,
            splashTarget = target, homePackage = home,
            homeClickSeen = false, hasAcceptedLauncherTap = false,
        ))
        // A latched real launcher click already covers the launch.
        assertFalse(HomeLaunchPolicy.shouldFlushDockSplash(
            nowUptime = splashAt + 5_000L, splashAtUptime = splashAt,
            splashTarget = target, homePackage = home,
            homeClickSeen = true, hasAcceptedLauncherTap = false,
        ))
        // So does any other accepted launcher tap since Home entry.
        assertFalse(HomeLaunchPolicy.shouldFlushDockSplash(
            nowUptime = splashAt + 5_000L, splashAtUptime = splashAt,
            splashTarget = target, homePackage = home,
            homeClickSeen = false, hasAcceptedLauncherTap = true,
        ))
        assertFalse(HomeLaunchPolicy.shouldFlushDockSplash(
            nowUptime = splashAt + 5_000L, splashAtUptime = splashAt,
            splashTarget = null, homePackage = home,
            homeClickSeen = false, hasAcceptedLauncherTap = false,
        ))
        assertFalse(HomeLaunchPolicy.shouldFlushDockSplash(
            nowUptime = splashAt + 5_000L, splashAtUptime = splashAt,
            splashTarget = target, homePackage = null,
            homeClickSeen = false, hasAcceptedLauncherTap = false,
        ))
    }

    @Test
    fun dockSplashFlush_mainActivityArrivingFirstPreventsDoubleEmit() {
        // Mirrors the production wrapper: the timeout flush and the
        // main-activity WIN_STATE race for the same launch; whichever
        // consumes Home (generation bump) makes the other a no-op.
        var homeActive = true
        var emissions = 0
        fun tryFlushDue() {
            if (!homeActive) return // generation no longer matches
            emissions++
            homeActive = false // clearHome() after a successful synth
        }
        fun tryMainActivityWinState() {
            if (!homeActive) return // Home already consumed
            emissions++
            homeActive = false
        }

        // Main activity first (+300 ms), timeout later (+500 ms): one tap.
        tryMainActivityWinState()
        tryFlushDue()
        assertEquals(1, emissions)

        // Timeout first, main activity later: still exactly one tap.
        homeActive = true
        emissions = 0
        tryFlushDue()
        tryMainActivityWinState()
        assertEquals(1, emissions)
    }

    // --- HomeLaunchPolicy: entry, latch, window/datatype helpers --------------

    @Test
    fun homeEntry_anyHomePackageExceptRecentsRegardlessOfClassName() {
        val homes = setOf("com.android.launcher", "io.niagaralauncher", "com.teslacoilsw.launcher")
        // Null class (some launchers omit it) still enters for Home packages.
        assertTrue(HomeLaunchPolicy.isHomeEntry("io.niagaralauncher", null, homes))
        // Third-party launcher activity classes without "Launcher" count.
        assertTrue(HomeLaunchPolicy.isHomeEntry("com.teslacoilsw.launcher", "com.example.MainActivity", homes))
        assertTrue(HomeLaunchPolicy.isHomeEntry("com.android.launcher", "com.android.launcher.Launcher", homes))
        // Recents is the task switcher, never Home.
        assertFalse(HomeLaunchPolicy.isHomeEntry("com.android.launcher", "com.android.launcher.RecentsActivity", homes))
        assertFalse(HomeLaunchPolicy.isHomeEntry("com.android.launcher", "com.example.recents.Switcher", homes))
        // Non-Home packages and null sources never enter.
        assertFalse(HomeLaunchPolicy.isHomeEntry("com.android.chrome", "com.android.launcher.Launcher", homes))
        assertFalse(HomeLaunchPolicy.isHomeEntry(null, null, homes))
        assertFalse(HomeLaunchPolicy.isHomeEntry("com.android.launcher", null, emptySet()))
    }

    @Test
    fun homePackages_transientEmptyQueryIsNeverCached() {
        assertFalse(HomeLaunchPolicy.shouldCacheHomePackages(0))
        assertTrue(HomeLaunchPolicy.shouldCacheHomePackages(1))
        assertTrue(HomeLaunchPolicy.shouldCacheHomePackages(7))
    }

    @Test
    fun homeClickLatch_onlyAcceptedActiveHomeTapAtOrAfterEntry() {
        val home = "com.android.launcher"
        val entered = 5_000L
        // Accepted launcher tap stamped exactly at entry: latches.
        assertTrue(HomeLaunchPolicy.shouldLatchHomeClick(true, home, home, entered, entered))
        assertTrue(HomeLaunchPolicy.shouldLatchHomeClick(true, home, home, entered + 300L, entered))
        // Rejected/suppressed taps never latch.
        assertFalse(HomeLaunchPolicy.shouldLatchHomeClick(false, home, home, entered + 300L, entered))
        // Other packages and inactive Home never latch.
        assertFalse(HomeLaunchPolicy.shouldLatchHomeClick(true, "com.android.chrome", home, entered + 300L, entered))
        assertFalse(HomeLaunchPolicy.shouldLatchHomeClick(true, home, null, entered + 300L, entered))
        assertFalse(HomeLaunchPolicy.shouldLatchHomeClick(true, null, home, entered + 300L, entered))
        // A tap stamped before Home entry (stale retry) never poisons.
        assertFalse(HomeLaunchPolicy.shouldLatchHomeClick(true, home, home, entered - 1L, entered))
        assertFalse(HomeLaunchPolicy.shouldLatchHomeClick(true, home, home, entered + 300L, 0L))
    }

    @Test
    fun homeRefresh_incompleteReadKeepsChainOpenWithIconsPresent() {
        assertEquals(140L, HomeRefreshPolicy.nextDelayMs(attempt = 0, iconCount = 5))
        assertEquals(140L, HomeRefreshPolicy.nextDelayMs(attempt = 0, iconCount = 5, incomplete = true))
        // Complete non-empty read: chain stops (existing contract).
        assertNull(HomeRefreshPolicy.nextDelayMs(attempt = 1, iconCount = 3))
        assertNull(HomeRefreshPolicy.nextDelayMs(attempt = 1, iconCount = 3, incomplete = false))
        // Incomplete (capped) read with icons in hand: chain stays open.
        assertEquals(400L, HomeRefreshPolicy.nextDelayMs(attempt = 1, iconCount = 3, incomplete = true))
        assertEquals(900L, HomeRefreshPolicy.nextDelayMs(attempt = 2, iconCount = 1, incomplete = true))
        // Empty reads keep retrying either way; the ladder still ends.
        assertEquals(400L, HomeRefreshPolicy.nextDelayMs(attempt = 1, iconCount = 0))
        assertNull(HomeRefreshPolicy.nextDelayMs(attempt = 3, iconCount = 0, incomplete = true))
    }

    // --- Label matching ---------------------------------------------------------

    @Test
    fun launchLabels_firstResolvingCandidateWins_numericBadgesSkipped() {
        val labels = mapOf(
            "Gallery" to "com.example.gallery",
            "Chrome" to "com.android.chrome",
            "Maps" to "com.example.maps",
        )
        // Badge "3" first, then the real child label: Gallery resolves.
        assertEquals(
            "com.example.gallery",
            HomeLaunchPolicy.firstMatchingPackage(listOf("3", null, "", "Gallery", "Chrome"), labels),
        )
        // Text that does not resolve falls through to contentDescription.
        assertEquals(
            "com.android.chrome",
            HomeLaunchPolicy.firstMatchingPackage(listOf("unrelated", "Chrome"), labels),
        )
        // Pixel predicted prefix is stripped before matching.
        assertEquals(
            "com.example.maps",
            HomeLaunchPolicy.firstMatchingPackage(listOf("Predicted app: Maps"), labels),
        )
        // Numeric-only and blank candidates never match anything.
        assertNull(HomeLaunchPolicy.firstMatchingPackage(listOf("3", "12", " ", null), labels))
        assertTrue(HomeLaunchPolicy.isPurelyNumericBadge("3"))
        assertTrue(HomeLaunchPolicy.isPurelyNumericBadge(" 12 "))
        assertFalse(HomeLaunchPolicy.isPurelyNumericBadge("A3"))
        assertFalse(HomeLaunchPolicy.isPurelyNumericBadge(""))
        assertFalse(HomeLaunchPolicy.isPurelyNumericBadge(null))
        // Nothing resolves: null (icon simply unreadable this read).
        assertNull(HomeLaunchPolicy.firstMatchingPackage(listOf("Unknown", "Nowhere"), labels))
        assertNull(HomeLaunchPolicy.firstMatchingPackage(emptyList(), labels))
    }

    @Test
    fun launchLabels_ambiguousCollisionKeepsFirstPackage() {
        val map = HashMap<String, String>()
        assertTrue(HomeLaunchPolicy.putLabelFirstWins(map, "Photos", "com.example.photos.a"))
        // A second app with the same label never deletes the first.
        assertFalse(HomeLaunchPolicy.putLabelFirstWins(map, "Photos", "com.example.photos.b"))
        assertEquals("com.example.photos.a", map["Photos"])
        // The same package re-asserting its own label is a harmless no-op.
        assertFalse(HomeLaunchPolicy.putLabelFirstWins(map, "Photos", "com.example.photos.a"))
        assertEquals(1, map.size)
    }

    // --- Window re-resolution and transitions ------------------------------------

    @Test
    fun homeWindowResolution_preferredIdWinsElseFirstByPackage() {
        val windows = listOf(
            7 to "com.android.chrome",
            11 to "com.android.launcher",
            12 to "com.android.launcher",
        )
        // Entry id still carries Home: keep it.
        assertEquals(11, HomeLaunchPolicy.windowIdForPackage(windows, 11, "com.android.launcher"))
        assertEquals(12, HomeLaunchPolicy.windowIdForPackage(windows, 12, "com.android.launcher"))
        // Entry id remapped to another app (launcher recreate): first Home window.
        assertEquals(11, HomeLaunchPolicy.windowIdForPackage(windows, 7, "com.android.launcher"))
        assertEquals(11, HomeLaunchPolicy.windowIdForPackage(windows, 99, "com.android.launcher"))
        // No Home window at all: null (caller falls back to the active window).
        assertNull(HomeLaunchPolicy.windowIdForPackage(windows, 11, "io.niagaralauncher"))
        assertNull(HomeLaunchPolicy.windowIdForPackage(emptyList(), 11, "com.android.launcher"))
    }

    @Test
    fun windowTransitions_nullClassPackageChangeFires_leavingHomeFires() {
        val home = "com.android.launcher"
        val app = "com.android.chrome"
        // Null-class WIN_STATE leaving Home: package change fires regardless.
        assertTrue(HomeLaunchPolicy.shouldFireWindowTransition(home, app, "com.android.launcher.Launcher", null, looksLikeActivity = false))
        // Null-class package change anywhere fires.
        assertTrue(HomeLaunchPolicy.shouldFireWindowTransition(app, "com.example.maps", null, null, looksLikeActivity = false))
        // First window ever (no previous package) fires.
        assertTrue(HomeLaunchPolicy.shouldFireWindowTransition(null, app, null, null, looksLikeActivity = false))
        // Same package, same class: no fire.
        assertFalse(HomeLaunchPolicy.shouldFireWindowTransition(app, app, "com.android.chrome.MainActivity", "com.android.chrome.MainActivity", looksLikeActivity = true))
        // Same package, new Activity class: fires.
        assertTrue(HomeLaunchPolicy.shouldFireWindowTransition(app, app, "com.android.chrome.MainActivity", "com.android.chrome.SettingsActivity", looksLikeActivity = true))
        // Same package, non-Activity class change: no fire.
        assertFalse(HomeLaunchPolicy.shouldFireWindowTransition(app, app, "android.widget.FrameLayout", "android.view.ViewGroup", looksLikeActivity = false))
        // Null new package never fires.
        assertFalse(HomeLaunchPolicy.shouldFireWindowTransition(app, null, null, null, looksLikeActivity = false))
    }
}
