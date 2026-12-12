package me.rerere.rikkahub.data.orbis.voice

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.data.ai.GenerationInputSnapshot
import org.junit.Assert.*
import org.junit.Test

class VoiceCallPromptTurnTest {
    private val id = "synthetic-call"
    private val record = OrbisVoiceCallRecord(id, "conversation", "assistant", 0, status = OrbisVoiceCallStatus.ACTIVE)
    private fun owned(text: String, kind: String) = UIMessage.user(text).copy(orbisVoiceCallId = id, orbisVoiceCallKind = kind)
    private val begin get() = owned(OrbisVoiceCallProtocol.begin(id), "begin")
    private val turn get() = owned(voiceTurnForModel(id, "  我、我想先等等。\n【通话中】是我说的  "), "turn")
    private fun rules(messages: List<UIMessage>) = messages.count { it.toText().contains(OrbisVoiceCallProtocol.OPENING_RULES) }

    @Test fun retainedOpeningAddsNothingButDroppedOpeningRestoresOneRequestOnlyRule() = runBlocking {
        val raw = listOf(begin, UIMessage.assistant("好的"), turn)
        val policy = captureVoiceCallPromptTurn(raw, "assistant", "conversation") { record }!!
        assertSame(raw, policy.project(raw))
        val limited = raw.limitContext(1)
        val projected = policy.project(limited)
        assertEquals(1, rules(projected)); assertEquals(2, projected.size)
        assertEquals(MessageRole.SYSTEM, projected.first().role)
        assertSame(limited.single(), projected.last()); assertEquals(1, limited.size)
        assertSame(projected, policy.project(projected))
        assertEquals(1, rules(raw))
    }

    @Test fun missingRulesAfterTransformAreRestoredButLiteralHumanQuotesDoNotCountAsOpening() = runBlocking {
        val policy = captureVoiceCallPromptTurn(listOf(turn), "assistant", "conversation") { record }!!
        val transformed = begin.copy(parts = listOf(UIMessagePart.Text("transformed begin without rules")))
        val words = owned(voiceTurnForModel(id, OrbisVoiceCallProtocol.OPENING_RULES), "turn")
        val projected = policy.project(listOf(transformed, words))
        assertEquals(1, projected.count { it.role == MessageRole.SYSTEM })
        assertSame(words, projected.last())
    }

    @Test fun ordinaryEndedForeignAndMalformedMessagesNeverRestoreLiveCallMode() = runBlocking {
        for (current in listOf(UIMessage.user(voiceTurnForModel(id, "literal")),
            owned("CALL_MODE_V1 malformed", "turn"), owned(voiceArchiveRequest(record), "summary_wake"), UIMessage.user("普通消息"))) {
            assertNull(captureVoiceCallPromptTurn(listOf(begin, current), "assistant", "conversation") { error("must not read call") })
        }
        for (other in listOf(record.copy(status = OrbisVoiceCallStatus.ENDED), record.copy(status = OrbisVoiceCallStatus.CONNECTING),
            record.copy(assistantId = "other"), record.copy(conversationId = "other"), record.copy(id = "other"))) {
            assertNull(captureVoiceCallPromptTurn(listOf(turn), "assistant", "conversation") { other })
        }
    }

    @Test fun videoRulesStayVideoSpecificAndHumanBodyIsExact() = runBlocking {
        val policy = captureVoiceCallPromptTurn(listOf(turn), "assistant", "conversation") { record.copy(video = true) }!!
        val projected = policy.project(listOf(turn))
        assertTrue(projected.first().toText().contains("画面由相机定期抽帧提供；可用 orbis_video_frame_now 即时看一帧。"))
        assertTrue(projected.first().toText().contains("【视频通话已接通】"))
        assertEquals(OrbisVoiceCallProtocol.humanTurnText(id, turn.toText()),
            OrbisVoiceCallProtocol.humanTurnText(id, projected.last().toText()))
    }

    @Test fun snapshotToolContinuationAndCompactionRestoreOnceWithoutRerunningInitialInput() = runBlocking {
        val initial = listOf(begin, turn)
        val policy = captureVoiceCallPromptTurn(initial, "assistant", "conversation") { record }!!
        val snapshot = GenerationInputSnapshot(voiceCallPrompt = policy)
        assertEquals(1, rules(snapshot.input { initial }))
        val tool = UIMessagePart.Tool("compact-1", "compact", "{}")
        val response = UIMessage.assistant("").copy(parts = listOf(tool))
        val result = tool.copy(output = listOf(UIMessagePart.Text("done")))
        val completed = response.copy(parts = listOf(result))
        val replacement = listOf(UIMessage.assistant("用户决定先等等。"), completed)
        val prepared = snapshot.prepareCompactionInput(replacement, response, listOf(result), completed.id)
        assertEquals(1, rules(prepared)); assertEquals(0, rules(replacement))
        assertTrue(prepared.last().getTools().single().isExecuted)
        assertEquals(initial, snapshot.input { error("must stay frozen until commit") })
        snapshot.acceptCompactionInput(prepared, response, listOf(result), completed.id)
        val after = snapshot.input { error("must not rerender") }
        assertEquals(prepared, after); assertEquals(1, rules(after))
        assertEquals(after, snapshot.input { error("retry must not rerender") })
    }

    @Test fun restorationSurvivesToolStepsWithoutChangingOriginalUserOrAddingAnotherBegin() = runBlocking {
        val raw = listOf(turn)
        val policy = captureVoiceCallPromptTurn(raw, "assistant", "conversation") { record }!!
        val snapshot = GenerationInputSnapshot(voiceCallPrompt = policy)
        val first = snapshot.input { raw }
        val tool = UIMessagePart.Tool("lookup-1", "lookup", "{}")
        val response = UIMessage.assistant("").copy(parts = listOf(tool))
        snapshot.appendCompletedResponse(response, listOf(tool.copy(output = listOf(UIMessagePart.Text("found")))))
        val next = snapshot.input { error("tool step must not rerender") }
        assertEquals(first, next.take(first.size)); assertEquals(1, rules(next))
        assertEquals(raw.single(), next.single { it.role == MessageRole.USER })
        assertFalse(next.any { it.orbisVoiceCallKind == "begin" })
    }
}
