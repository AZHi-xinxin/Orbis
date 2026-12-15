package me.rerere.rikkahub.data.model

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

class OrbisBranchNewOnlyMergeTest {

    private val assistantId = Uuid.random()

    private fun msg(role: MessageRole, text: String, minute: Int, id: Uuid = Uuid.random()): UIMessage =
        UIMessage(
            id = id,
            role = role,
            parts = listOf(UIMessagePart.Text(text)),
            createdAt = LocalDateTime(2026, 12, 13, 10, minute, 0),
        )

    private fun node(m: UIMessage): MessageNode = MessageNode(id = Uuid.random(), messages = listOf(m), selectIndex = 0)

    @Test
    fun forkedWindowSkipsSharedPrefixAndMergesOnlyNewBranchTurns() {
        val m1 = msg(MessageRole.USER, "共同前文1", 1)
        val m2 = msg(MessageRole.ASSISTANT, "共同回复1", 2)
        val p3 = msg(MessageRole.USER, "主窗继续问", 3)
        val p4 = msg(MessageRole.ASSISTANT, "主窗继续答", 4)
        val s3 = msg(MessageRole.USER, "副窗新问题", 5)
        val s4 = msg(MessageRole.ASSISTANT, "副窗新回答", 6)

        val primary = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "主窗",
            messageNodes = listOf(node(m1), node(m2), node(p3), node(p4)),
        )
        // Forked secondary preserves UIMessage IDs of m1 and m2 on fresh MessageNodes
        val secondary = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "副窗分支",
            messageNodes = listOf(node(m1), node(m2), node(s3), node(s4)),
        )

        assertEquals(2, countSharedForkPrefixNodes(primary, secondary))

        val plan = buildMergedConversationNodes(
            primary = primary,
            secondary = secondary,
            now = Instant.parse("2026-12-13T10:10:00Z"),
            onlyNewBranchMessages = true,
        )
        assertEquals(2, plan.skippedSharedPrefixCount)
        assertEquals(2, plan.addedNodeCount)
        assertEquals(6, plan.mergedNodes.size)
        val texts = plan.mergedNodes.map { it.currentMessage.toText() }
        assertEquals(listOf("共同前文1", "共同回复1", "主窗继续问", "主窗继续答", "副窗新问题", "副窗新回答"), texts)
    }

    @Test
    fun secondaryWithoutNewMessagesAfterForkIsRejectedWhenOnlyNewEnabled() {
        val m1 = msg(MessageRole.USER, "共同前文", 1)
        val m2 = msg(MessageRole.ASSISTANT, "共同回复", 2)
        val primary = Conversation(id = Uuid.random(), assistantId = assistantId, messageNodes = listOf(node(m1), node(m2)))
        val secondary = Conversation(id = Uuid.random(), assistantId = assistantId, messageNodes = listOf(node(m1), node(m2)))

        assertEquals(2, countSharedForkPrefixNodes(primary, secondary))
        assertThrows(IllegalArgumentException::class.java) {
            buildMergedConversationNodes(primary, secondary, onlyNewBranchMessages = true)
        }
        // Full merge still works when onlyNewBranchMessages = false
        val fullPlan = buildMergedConversationNodes(primary, secondary, onlyNewBranchMessages = false)
        assertEquals(0, fullPlan.skippedSharedPrefixCount)
        assertEquals(2, fullPlan.addedNodeCount)
    }
}
