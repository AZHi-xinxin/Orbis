package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationBatchSelectionTest {
    private val owner = Uuid.parse("11111111-1111-1111-1111-111111111111")
    private val c1 = Conversation.ofId(Uuid.parse("00000000-0000-0000-0000-000000000001"), owner).copy(title = "主窗A", isPinned = true)
    private val c2 = Conversation.ofId(Uuid.parse("00000000-0000-0000-0000-000000000002"), owner).copy(title = "压缩窗B", isPinned = false)
    private val c3 = Conversation.ofId(Uuid.parse("00000000-0000-0000-0000-000000000003"), owner).copy(title = "压缩窗C", isPinned = false)
    private val c4 = Conversation.ofId(Uuid.parse("00000000-0000-0000-0000-000000000004"), owner).copy(title = "旧置顶D", isPinned = true)

    @Test
    fun selectionLifecycle_enterToggleSelectAllSyncRetainAndExit() {
        val entered = ConversationBatchSelectionState().enter(c1)
        assertTrue(entered.active)
        assertEquals(1, entered.count)
        assertTrue(entered.isSelected(c1.id))

        val toggledOn = entered.toggle(c2)
        assertEquals(setOf(c1.id, c2.id), toggledOn.selectedIds)

        val toggledOff = toggledOn.toggle(c1)
        assertEquals(setOf(c2.id), toggledOff.selectedIds)
        assertTrue(toggledOff.active)

        // Select all visible adds remaining visible items while keeping already selected ones
        val visible = listOf(c2, c3)
        val allSelected = toggledOff.toggleSelectAll(visible)
        assertTrue(allSelected.isAllVisibleSelected(visible))
        assertEquals(setOf(c2.id, c3.id), allSelected.selectedIds)

        // Off-page selection (c4) survives syncWithVisible and toggling off only visible items
        val withOffPage = allSelected.toggle(c4)
        val synced = withOffPage.syncWithVisible(listOf(c2.copy(title = "新标题B", isPinned = true)))
        assertEquals("新标题B", synced.selected[c2.id]?.title)
        assertTrue(synced.selected[c2.id]?.isPinned == true)
        assertTrue(synced.isSelected(c4.id))

        val unselectVisible = synced.toggleSelectAll(visible)
        assertFalse(unselectVisible.isSelected(c2.id))
        assertFalse(unselectVisible.isSelected(c3.id))
        assertTrue(unselectVisible.isSelected(c4.id))

        // Partial failure retainOnly keeps only failed IDs; empty retain exits
        val retained = synced.retainOnly(setOf(c3.id))
        assertTrue(retained.active)
        assertEquals(setOf(c3.id), retained.selectedIds)

        val cleared = retained.retainOnly(emptySet())
        assertFalse(cleared.active)
        assertTrue(cleared.isEmpty)

        val exited = synced.exit()
        assertFalse(exited.active)
        assertTrue(exited.isEmpty)
    }

    @Test
    fun resolveBatchPinAction_unpinsAllPinnedOrMixed_andPinsWhenNonePinned() {
        assertEquals(ConversationBatchPinAction.UNPIN, resolveBatchPinAction(listOf(c1, c4)))
        assertEquals(ConversationBatchPinAction.UNPIN, resolveBatchPinAction(listOf(c1, c2, c3)))
        assertEquals(ConversationBatchPinAction.PIN, resolveBatchPinAction(listOf(c2, c3)))
        assertEquals(ConversationBatchPinAction.PIN, resolveBatchPinAction(emptyList()))
    }

    @Test
    fun planBatchDelete_protectsGeneratingConversationsAndDeduplicates() {
        val plan = planBatchDelete(
            selected = listOf(c1, c2, c2, c3),
            generatingIds = setOf(c2.id),
        )
        assertEquals(listOf(c1.id, c3.id), plan.deletable.map { it.id })
        assertEquals(listOf(c2.id), plan.skippedGenerating.map { it.id })
    }
}
