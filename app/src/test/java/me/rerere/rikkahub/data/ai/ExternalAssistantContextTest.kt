package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.orbis.observation.projectModelTimeline
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ExternalAssistantContextTest {
    private val literal = "  外部已生成的原文\n<think>这是正文，不重新变换</think>\n  "
    private fun external() = UIMessage.assistant(literal).copy(
        orbisExternalAssistant = ExternalAssistantMetadata("synthetic-vps", "append-1", 1000L))

    @Test fun nextHumanRequestKeepsExactTextAndAssistantRoleWithoutAGenerationReceipt() = runTest {
        val external = external()
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = listOf(
            UIMessage.user("previous human").toMessageNode(), external.toMessageNode(),
            UIMessage.user("next human").toMessageNode()))
        val selected = GenerationContextSelection(conversation.currentMessages, 0).requestMessages()
        val prepared = GenerationInputSnapshot().input { selected }
        val retained = prepared.single { it.id == external.id }
        assertEquals(MessageRole.ASSISTANT, retained.role)
        assertEquals(listOf(UIMessagePart.Text(literal)), retained.parts)
        assertEquals(external.orbisExternalAssistant, retained.orbisExternalAssistant)
        assertNull(retained.orbisEvent)
        assertNull(retained.configuredModelReceipt)
        assertNull(retained.usage)
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.USER), prepared.map { it.role })
        assertEquals("next human", prepared.last().toText())
    }

    @Test fun externalReplyUsesOnlyTheSelectedBranchAndRemainsAnUnknownConfiguredModel() {
        val external = external()
        val other = UIMessage.assistant("unselected alternative")
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = listOf(
            MessageNode(messages = listOf(other, external), selectIndex = 1),
            UIMessage.user("next").toMessageNode()))
        val selected = GenerationContextSelection(conversation.currentMessages, 0).requestMessages()
        assertEquals(listOf(external.id, conversation.currentMessages.last().id), selected.map { it.id })
        val timeline = projectModelTimeline(conversation.assistantId.toString(), conversation.id.toString(), selected, null)
        assertEquals(1, timeline.scope.unknownMessageCount)
        assertNull(timeline.segments.single().model)
        assertFalse(selected.any { it.id == other.id })
    }
}
