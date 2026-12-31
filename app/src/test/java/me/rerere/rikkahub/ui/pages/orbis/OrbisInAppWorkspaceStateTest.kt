package me.rerere.rikkahub.ui.pages.orbis

import org.junit.Assert.*
import org.junit.Test

class OrbisInAppWorkspaceStateTest {
    @Test fun defaultAndClampedGeometryStayWithinSafeScreenAndAvoidIme() {
        val initial = defaultFloatingWindowGeometry(
            screenWidthDp = 412f,
            screenHeightDp = 915f,
            safeTopDp = 36f,
            safeBottomDp = 24f,
        )
        assertTrue(initial.widthDp in 252f..400f)
        assertTrue(initial.heightDp in 290f..640f)
        assertTrue(initial.xDp >= ORBIS_FLOATING_MARGIN_DP)
        assertTrue(initial.yDp >= 36f + ORBIS_FLOATING_MARGIN_DP)

        val pushedOffScreen = clampFloatingWindowGeometry(
            geometry = initial.copy(xDp = 999f, yDp = 999f),
            screenWidthDp = 412f,
            screenHeightDp = 915f,
            safeTopDp = 36f,
            safeBottomDp = 24f,
            imeBottomDp = 320f,
        )
        assertTrue(pushedOffScreen.xDp + pushedOffScreen.widthDp <= 412f - ORBIS_FLOATING_MARGIN_DP + 0.01f)
        assertTrue(pushedOffScreen.yDp + pushedOffScreen.heightDp <= 915f - 320f - ORBIS_FLOATING_MARGIN_DP + 0.01f)
        assertTrue(pushedOffScreen.yDp >= 36f + ORBIS_FLOATING_MARGIN_DP - 0.01f)
    }

    @Test fun resizeFromLeftAndRightEdgesHonorsMinAndMaxBounds() {
        val base = OrbisFloatingWindowGeometry(xDp = 40f, yDp = 80f, widthDp = 320f, heightDp = 440f)
        val shrunk = resizeFloatingWindowGeometry(
            geometry = base,
            deltaWidthDp = -200f,
            deltaHeightDp = -300f,
            fromLeftEdge = false,
            screenWidthDp = 412f,
            screenHeightDp = 915f,
            safeTopDp = 36f,
            safeBottomDp = 24f,
        )
        assertEquals(ORBIS_FLOATING_MIN_WIDTH_DP, shrunk.widthDp, 0.01f)
        assertEquals(ORBIS_FLOATING_MIN_HEIGHT_DP, shrunk.heightDp, 0.01f)

        val expandedLeft = resizeFloatingWindowGeometry(
            geometry = base,
            deltaWidthDp = -30f,
            deltaHeightDp = 20f,
            fromLeftEdge = true,
            screenWidthDp = 412f,
            screenHeightDp = 915f,
            safeTopDp = 36f,
            safeBottomDp = 24f,
        )
        assertEquals(350f, expandedLeft.widthDp, 0.01f)
        assertEquals(10f, expandedLeft.xDp, 0.01f)
        assertEquals(460f, expandedLeft.heightDp, 0.01f)
    }

    @Test fun controllerTransitionsGameBetweenFullscreenFloatingMinimizedAndChatSmoothly() {
        val controller = OrbisInAppWorkspaceController()
        val game = OrbisActiveGameSession.Tabletop(
            sessionId = OrbisActiveGameSession.tabletopSessionId("a1", "werewolf"),
            assistantId = "a1",
            originConversationId = "c1",
            gameKind = "werewolf",
        )

        // Open fullscreen game
        controller.openFullscreenGame(game)
        assertEquals(game.sessionId, controller.fullscreenGameId)
        assertEquals(1, controller.mountedGames.size)
        assertNull(controller.floatingTarget)

        // Open floating chat over fullscreen game and forward conversation hook
        var boundConversation: String? = null
        controller.registerConversationHook(game.sessionId) { id, _ -> boundConversation = id }
        controller.openFloatingChat("c2", "a1", "深夜聊天")
        assertEquals(OrbisFloatingTarget.Chat("c2", "a1", "深夜聊天"), controller.floatingTarget)
        assertEquals("c2", boundConversation)
        assertEquals(OrbisFloatingPresentation.EXPANDED, controller.floatingPresentation)

        // Minimize floating chat to pill and restore
        controller.minimizeFloatingWindow()
        assertEquals(OrbisFloatingPresentation.MINIMIZED, controller.floatingPresentation)
        controller.restoreFloatingWindow()
        assertEquals(OrbisFloatingPresentation.EXPANDED, controller.floatingPresentation)

        // Float game over main chat (keeps same mounted game instance without removing it)
        controller.floatGame(game)
        assertNull(controller.fullscreenGameId)
        assertEquals(OrbisFloatingTarget.Game(game.sessionId), controller.floatingTarget)
        assertEquals(1, controller.mountedGames.size)

        // Expand floating game back to fullscreen
        assertTrue(controller.expandFloatingGameToFullscreen(game.sessionId))
        assertEquals(game.sessionId, controller.fullscreenGameId)
        assertNull(controller.floatingTarget)
        assertEquals(1, controller.mountedGames.size)

        // Closing game cleans up session completely
        controller.closeGameSession(game.sessionId)
        assertNull(controller.fullscreenGameId)
        assertTrue(controller.mountedGames.isEmpty())
    }

    @Test fun controllerKeepsEncounterMountedAcrossFullscreenFloatAndBackground() {
        val controller = OrbisInAppWorkspaceController()
        val encounter = OrbisActiveGameSession.Encounter(
            sessionId = OrbisActiveGameSession.encounterSessionId("a1"),
            assistantId = "a1",
            originConversationId = "c1",
        )
        controller.openFullscreenGame(encounter)
        assertEquals(encounter.sessionId, controller.fullscreenGameId)
        assertEquals(1, controller.mountedGames.size)

        // Exit fullscreen to background without unmounting WebView
        controller.leaveFullscreenKeepingAlive(encounter.sessionId)
        assertNull(controller.fullscreenGameId)
        assertEquals(1, controller.mountedGames.size)

        // Float over chat and expand back to fullscreen
        controller.floatGame(encounter)
        assertEquals(OrbisFloatingTarget.Game(encounter.sessionId), controller.floatingTarget)
        assertTrue(controller.expandFloatingGameToFullscreen(encounter.sessionId))
        assertEquals(encounter.sessionId, controller.fullscreenGameId)

        // Permanent close unmounts cleanly
        controller.closeGameSession(encounter.sessionId)
        assertNull(controller.fullscreenGameId)
        assertTrue(controller.mountedGames.isEmpty())
    }
}
