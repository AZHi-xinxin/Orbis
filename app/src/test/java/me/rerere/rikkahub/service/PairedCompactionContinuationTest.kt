package me.rerere.rikkahub.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class PairedCompactionContinuationTest {
    private fun source(paired: Boolean = true): Conversation {
        val initial = Conversation(assistantId = Uuid.random(), title = "original title", workspaceCwd = "/original",
            orbisPrompt = OrbisConversationPrompt(text = "original prompt", enabled = true, worldBookText = "original world", pairedCompactionEnabled = paired),
            messageNodes = listOf(UIMessage.user("original input").toMessageNode(), UIMessage.assistant("original reply").toMessageNode()))
        return initial.copy(orbisPrompt = initial.orbisPrompt.copy(reasoningExperiment = requestReasoningExperiment(
            OrbisReasoningExperimentState(), OrbisReasoningExperimentRequest("request-1", 1, 100,
                initial.id.toString(), initial.assistantId.toString()))))
    }

    private fun committed(before: Conversation): Conversation = before.copy(
        messageNodes = listOf(UIMessage.assistant("summary").toMessageNode()),
        compactionEpoch = before.compactionEpoch + 1)

    @Test fun rebaseRetainsPersistentSwitchConcurrentInputAndOrdinaryPromptEdit() {
        val before = source(); val after = committed(before)
        val newInput = UIMessage.user("new input during local commit").toMessageNode()
        val live = before.copy(title = "live title", workspaceCwd = "/live", chatSuggestions = listOf("old suggestion"),
            messageNodes = before.messageNodes + newInput,
            orbisPrompt = before.orbisPrompt.copy(text = "edited ordinary prompt", worldBookText = "edited world", humanReadReceipts = true))
        val projected = ContinuationContextRebase(before, after).project(live)!!
        assertEquals(after.orbisPrompt.reasoningExperiment, projected.orbisPrompt.reasoningExperiment)
        assertTrue(projected.orbisPrompt.pairedCompactionEnabled)
        assertEquals(live.orbisPrompt.copy(reasoningExperiment = after.orbisPrompt.reasoningExperiment), projected.orbisPrompt)
        assertEquals(after.messageNodes + newInput, projected.messageNodes)
        assertEquals(live.title, projected.title)
        assertEquals(live.workspaceCwd, projected.workspaceCwd)
        assertTrue(projected.chatSuggestions.isEmpty())
    }

    @Test fun toolPromptOverlayKeepsPersistentSwitchAfterCompactionAndLateProducerProjection() = runTest {
        val before = source()
        val lane = HumanContinuationLane(before, backgroundScope, { false }, { fail(it.toString()) })
        val edited = before.orbisPrompt.copy(text = "saved tool preference", worldBookEnabled = true)
        lane.acceptPrompt(edited)
        val current = lane.state.value
        val after = committed(current)
        lane.acceptCompaction(current, after)
        assertEquals(after.orbisPrompt.reasoningExperiment, lane.state.value.orbisPrompt.reasoningExperiment)
        val oldProducer = before.copy(messageNodes = before.messageNodes + UIMessage.assistant("late suffix").toMessageNode())
        val projected = lane.projectContext(oldProducer)!!
        assertEquals(edited.copy(reasoningExperiment = after.orbisPrompt.reasoningExperiment), projected.orbisPrompt)
        assertTrue(projected.orbisPrompt.pairedCompactionEnabled)
        assertEquals("late suffix", projected.currentMessages.last().toText())
        var captured: Conversation? = null
        lane.send(UIMessage.user("next independent input")) { snapshot, _, _ -> captured = snapshot }
        runCurrent()
        assertNotNull(captured)
        assertTrue(captured!!.orbisPrompt.pairedCompactionEnabled)
        assertEquals("saved tool preference", captured!!.orbisPrompt.text)
    }

    @Test fun disabledSwitchAndLegacyStateRemainUnchangedAcrossTwoContinuationCompactions() = runTest {
        val before = source(paired = false)
        val lane = HumanContinuationLane(before, backgroundScope, { false }, { fail(it.toString()) })
        val edited = before.orbisPrompt.copy(text = "tool edit retained")
        lane.acceptPrompt(edited)
        repeat(2) {
            val current = lane.state.value
            lane.acceptCompaction(current, committed(current))
            assertFalse(lane.state.value.orbisPrompt.pairedCompactionEnabled)
            assertEquals(edited, lane.state.value.orbisPrompt)
        }
        assertEquals(2L, lane.state.value.compactionEpoch)
        val projected = lane.projectContext(before)!!
        assertEquals(edited, projected.orbisPrompt)
        assertEquals(2L, projected.compactionEpoch)
    }
}
