package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.data.orbis.encounter.EncounterCompanionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisEncounterLandscapeChromeTest {

    @Test
    fun landscapeFullscreenCollapsesHeaderHidesStatusBarAndAppliesSafeAreaOnce() {
        val state = resolveEncounterViewportChrome(
            isLandscape = true,
            floatingMode = false,
            hostVisible = true,
        )
        assertEquals(EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY, state.mode)
        assertTrue(state.hideStatusBar)
        assertTrue(state.applyRootSafeAreaOnce)
        assertFalse(state.applyPortraitHeaderInsets)
        assertFalse(state.applyPortraitWebSlotInsets)
        assertTrue(state.stripWebViewSafeAreaInsets)
        assertFalse(state.renderHeaderChrome)
        assertTrue(state.renderErrorBanner)
    }

    @Test
    fun portraitFullscreenRestoresFullHeaderAndVisibleStatusBarWithoutDoubleSafeArea() {
        val state = resolveEncounterViewportChrome(
            isLandscape = false,
            floatingMode = false,
            hostVisible = true,
        )
        assertEquals(EncounterChromeMode.PORTRAIT_FULL_HEADER, state.mode)
        assertFalse(state.hideStatusBar)
        assertFalse(state.applyRootSafeAreaOnce)
        assertTrue(state.applyPortraitHeaderInsets)
        assertTrue(state.applyPortraitWebSlotInsets)
        assertTrue(state.stripWebViewSafeAreaInsets)
        assertTrue(state.renderHeaderChrome)
        assertTrue(state.renderErrorBanner)
    }

    @Test
    fun floatingModeAndBackgroundKeepAliveRestoreStatusBarAndAvoidSafeAreaDoubleSubscription() {
        for (landscape in listOf(false, true)) {
            val floating = resolveEncounterViewportChrome(
                isLandscape = landscape,
                floatingMode = true,
                hostVisible = true,
            )
            assertEquals(EncounterChromeMode.FLOATING_STRIP, floating.mode)
            assertFalse(floating.hideStatusBar)
            assertFalse(floating.applyRootSafeAreaOnce)
            assertFalse(floating.applyPortraitHeaderInsets)
            assertFalse(floating.applyPortraitWebSlotInsets)
            assertTrue(floating.stripWebViewSafeAreaInsets)
            assertTrue(floating.renderHeaderChrome)
            assertTrue(floating.renderErrorBanner)

            val hidden = resolveEncounterViewportChrome(
                isLandscape = landscape,
                floatingMode = false,
                hostVisible = false,
            )
            assertFalse(hidden.hideStatusBar)
            assertFalse(hidden.applyRootSafeAreaOnce)
            assertFalse(hidden.applyPortraitHeaderInsets)
            assertFalse(hidden.applyPortraitWebSlotInsets)
            assertTrue(hidden.stripWebViewSafeAreaInsets)
            // Background keep-alive MUST collapse header and error banner to 0dp so the 64x64dp WebView never shrinks to 0px height.
            assertFalse(hidden.renderHeaderChrome)
            assertFalse(hidden.renderErrorBanner)

            val hiddenFloating = resolveEncounterViewportChrome(
                isLandscape = landscape,
                floatingMode = true,
                hostVisible = false,
            )
            assertFalse(hiddenFloating.renderHeaderChrome)
            assertFalse(hiddenFloating.renderErrorBanner)
        }
    }

    @Test
    fun landscapeExpandedControlsAutoCollapseOnPortraitFloatOrLeave() {
        assertTrue(
            resolveLandscapeControlsExpanded(
                currentlyExpanded = true,
                chromeMode = EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY,
                hostVisible = true,
            )
        )
        assertFalse(
            resolveLandscapeControlsExpanded(
                currentlyExpanded = false,
                chromeMode = EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY,
                hostVisible = true,
            )
        )
        assertFalse(
            resolveLandscapeControlsExpanded(
                currentlyExpanded = true,
                chromeMode = EncounterChromeMode.PORTRAIT_FULL_HEADER,
                hostVisible = true,
            )
        )
        assertFalse(
            resolveLandscapeControlsExpanded(
                currentlyExpanded = true,
                chromeMode = EncounterChromeMode.FLOATING_STRIP,
                hostVisible = true,
            )
        )
        assertFalse(
            resolveLandscapeControlsExpanded(
                currentlyExpanded = true,
                chromeMode = EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY,
                hostVisible = false,
            )
        )
    }

    @Test
    fun compactLeftHandleDimensionsDescriptionAndNarrowPanelWrappingRules() {
        assertTrue(ENCOUNTER_LANDSCAPE_HANDLE_WIDTH_DP in 20..24)
        assertTrue(ENCOUNTER_LANDSCAPE_HANDLE_HEIGHT_DP >= 44)
        assertEquals(
            "展开《相遇》控制栏（自由）",
            formatLandscapeCompactEntryLabel(
                companionMode = EncounterCompanionMode.FREE,
                seated = true,
                pageReady = true,
            ),
        )
        assertEquals(
            "展开《相遇》控制栏（跟随）",
            formatLandscapeCompactEntryLabel(
                companionMode = EncounterCompanionMode.FOLLOW,
                seated = true,
                pageReady = true,
            ),
        )
        assertEquals(
            "展开《相遇》控制栏（待接回）",
            formatLandscapeCompactEntryLabel(
                companionMode = EncounterCompanionMode.FREE,
                seated = false,
                pageReady = true,
            ),
        )
        assertEquals(
            "展开《相遇》控制栏（轻量）",
            formatLandscapeCompactEntryLabel(
                companionMode = EncounterCompanionMode.LIGHT,
                seated = false,
                pageReady = false,
            ),
        )
        // Narrow landscape viewports switch to 2-row expanded panel so no chip wraps or clips.
        assertTrue(shouldUseTwoRowLandscapePanel(availableWidthDp = 520f, showReconnect = false))
        assertFalse(shouldUseTwoRowLandscapePanel(availableWidthDp = 600f, showReconnect = false))
        assertTrue(shouldUseTwoRowLandscapePanel(availableWidthDp = 600f, showReconnect = true))
        assertFalse(shouldUseTwoRowLandscapePanel(availableWidthDp = 680f, showReconnect = true))
    }

    @Test
    fun chromeModeRotationOrVisibilityChangeDismissesBothMenus() {
        // Portrait menu open -> rotate into visible landscape MUST dismiss both menus so first landscape expand stays clean.
        val portraitToLandscape = reconcileEncounterOverlayStateOnViewportChange(
            previousMode = EncounterChromeMode.PORTRAIT_FULL_HEADER,
            currentMode = EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY,
            hostVisible = true,
            landscapeControlsExpanded = false,
            menuExpanded = true,
            modeMenuExpanded = true,
        )
        assertFalse(portraitToLandscape.landscapeControlsExpanded)
        assertFalse(portraitToLandscape.menuExpanded)
        assertFalse(portraitToLandscape.modeMenuExpanded)

        // Landscape expanded with menus -> rotate back to portrait dismisses panel + both menus.
        val landscapeToPortrait = reconcileEncounterOverlayStateOnViewportChange(
            previousMode = EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY,
            currentMode = EncounterChromeMode.PORTRAIT_FULL_HEADER,
            hostVisible = true,
            landscapeControlsExpanded = true,
            menuExpanded = true,
            modeMenuExpanded = true,
        )
        assertFalse(landscapeToPortrait.landscapeControlsExpanded)
        assertFalse(landscapeToPortrait.menuExpanded)
        assertFalse(landscapeToPortrait.modeMenuExpanded)

        // Landscape -> floating strip dismisses panel + both menus.
        val landscapeToFloat = reconcileEncounterOverlayStateOnViewportChange(
            previousMode = EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY,
            currentMode = EncounterChromeMode.FLOATING_STRIP,
            hostVisible = true,
            landscapeControlsExpanded = true,
            menuExpanded = true,
            modeMenuExpanded = true,
        )
        assertFalse(landscapeToFloat.landscapeControlsExpanded)
        assertFalse(landscapeToFloat.menuExpanded)
        assertFalse(landscapeToFloat.modeMenuExpanded)

        // Staying in visible landscape preserves open menus/panel; hiding host dismisses all.
        val sameLandscape = reconcileEncounterOverlayStateOnViewportChange(
            previousMode = EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY,
            currentMode = EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY,
            hostVisible = true,
            landscapeControlsExpanded = true,
            menuExpanded = true,
            modeMenuExpanded = false,
        )
        assertTrue(sameLandscape.landscapeControlsExpanded)
        assertTrue(sameLandscape.menuExpanded)
        assertFalse(sameLandscape.modeMenuExpanded)

        val hiddenLandscape = reconcileEncounterOverlayStateOnViewportChange(
            previousMode = EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY,
            currentMode = EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY,
            hostVisible = false,
            landscapeControlsExpanded = true,
            menuExpanded = true,
            modeMenuExpanded = true,
        )
        assertFalse(hiddenLandscape.landscapeControlsExpanded)
        assertFalse(hiddenLandscape.menuExpanded)
        assertFalse(hiddenLandscape.modeMenuExpanded)
    }
}
