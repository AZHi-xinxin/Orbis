package me.rerere.rikkahub

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisChatAnimationVisibilityTest {
    @Test
    fun mainChatAnimationBecomesVisibleOnceStartupCoverClears() {
        assertFalse(
            resolveOrbisChatAnimationVisible(
                embeddedInFloatingWindow = false,
                isCurrentTopRoute = true,
                orbisVisible = false,
                hasFullscreenGame = false,
                startupVisible = true,
                drawerVisible = false,
            )
        )
        assertTrue(
            resolveOrbisChatAnimationVisible(
                embeddedInFloatingWindow = false,
                isCurrentTopRoute = true,
                orbisVisible = false,
                hasFullscreenGame = false,
                startupVisible = false,
                drawerVisible = false,
            )
        )
    }

    @Test
    fun mainChatAnimationHidesWhenCoveredByHomeGameDrawerOrNonTopRoute() {
        assertFalse(
            resolveOrbisChatAnimationVisible(
                embeddedInFloatingWindow = false,
                isCurrentTopRoute = true,
                orbisVisible = true,
                hasFullscreenGame = false,
                startupVisible = false,
                drawerVisible = false,
            )
        )
        assertFalse(
            resolveOrbisChatAnimationVisible(
                embeddedInFloatingWindow = false,
                isCurrentTopRoute = true,
                orbisVisible = false,
                hasFullscreenGame = true,
                startupVisible = false,
                drawerVisible = false,
            )
        )
        assertFalse(
            resolveOrbisChatAnimationVisible(
                embeddedInFloatingWindow = false,
                isCurrentTopRoute = true,
                orbisVisible = false,
                hasFullscreenGame = false,
                startupVisible = false,
                drawerVisible = true,
            )
        )
        assertFalse(
            resolveOrbisChatAnimationVisible(
                embeddedInFloatingWindow = false,
                isCurrentTopRoute = false,
                orbisVisible = false,
                hasFullscreenGame = false,
                startupVisible = false,
                drawerVisible = false,
            )
        )
    }

    @Test
    fun floatingChatAnimationTracksOnlyItsOwnTopRoute() {
        assertTrue(
            resolveOrbisChatAnimationVisible(
                embeddedInFloatingWindow = true,
                isCurrentTopRoute = true,
                orbisVisible = true,
                hasFullscreenGame = true,
                startupVisible = true,
                drawerVisible = true,
            )
        )
        assertFalse(
            resolveOrbisChatAnimationVisible(
                embeddedInFloatingWindow = true,
                isCurrentTopRoute = false,
                orbisVisible = false,
                hasFullscreenGame = false,
                startupVisible = false,
                drawerVisible = false,
            )
        )
    }

    @Test
    fun onlyMainChatIsSuspendedWhenCoveredByFullscreenGame() {
        assertTrue(
            resolveOrbisChatCoveredByFullscreenGame(
                embeddedInFloatingWindow = false,
                hasFullscreenGame = true,
            )
        )
        assertFalse(
            resolveOrbisChatCoveredByFullscreenGame(
                embeddedInFloatingWindow = false,
                hasFullscreenGame = false,
            )
        )
        assertFalse(
            resolveOrbisChatCoveredByFullscreenGame(
                embeddedInFloatingWindow = true,
                hasFullscreenGame = true,
            )
        )
        assertFalse(
            resolveOrbisChatCoveredByFullscreenGame(
                embeddedInFloatingWindow = true,
                hasFullscreenGame = false,
            )
        )
    }
}
