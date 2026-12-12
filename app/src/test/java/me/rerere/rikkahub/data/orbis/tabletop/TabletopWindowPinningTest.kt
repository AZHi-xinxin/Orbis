package me.rerere.rikkahub.data.orbis.tabletop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TabletopWindowPinningTest {
    @Test fun existingRoomBindingTakesPrecedenceOverNewlyOpenedWindow() {
        assertEquals(
            listOf("game-window", "main-window"),
            orderedTabletopConversationCandidates("game-window", "main-window"),
        )
    }

    @Test fun newRoomUsesPreferredWindowBroughtIntoGame() {
        assertEquals(
            listOf("game-window"),
            orderedTabletopConversationCandidates(null, "game-window"),
        )
        assertEquals(
            listOf("game-window"),
            orderedTabletopConversationCandidates("   ", "game-window"),
        )
    }

    @Test fun duplicateOrBlankCandidatesCollapseCleanly() {
        assertEquals(
            listOf("game-window"),
            orderedTabletopConversationCandidates("game-window", "game-window"),
        )
        assertEquals(
            emptyList<String>(),
            orderedTabletopConversationCandidates(null, ""),
        )
    }

    @Test fun liveGameToolsOnlyMatchPinnedWindow() {
        assertTrue(matchesPinnedTabletopConversation("game-window", "game-window"))
        assertFalse(matchesPinnedTabletopConversation("game-window", "main-window"))
        assertFalse(matchesPinnedTabletopConversation("game-window", null))
        assertFalse(matchesPinnedTabletopConversation(null, "game-window"))
        assertFalse(matchesPinnedTabletopConversation("", ""))
    }
}
