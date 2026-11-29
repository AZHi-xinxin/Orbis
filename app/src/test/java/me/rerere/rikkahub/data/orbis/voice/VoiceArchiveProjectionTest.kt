package me.rerere.rikkahub.data.orbis.voice

import kotlinx.serialization.encodeToString
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

class VoiceArchiveProjectionTest {
    private val user=UIMessage.user("CALL_RAW_SECRET").copy(orbisVoiceCallId="call",orbisVoiceCallKind="turn")
    private val reply=UIMessage.assistant("CALL_REPLY_SECRET").copy(orbisVoiceCallId="call",orbisVoiceCallKind="turn",parts=listOf(
        UIMessagePart.Tool("tool-id","example","{}",output=listOf(UIMessagePart.Text("CALL_TOOL_SECRET")),approvalState=ToolApprovalState.Auto),
        UIMessagePart.Text("CALL_REPLY_SECRET")))
    private val aside=UIMessage.user("独立聊天不能被吞掉")
    private val source=listOf(user,aside,reply)
    private val record=OrbisVoiceCallRecord("call","chat","ai",1,connectedAtMs=2,endedAtMs=3,
        status=OrbisVoiceCallStatus.ENDED,archiveStatus=OrbisVoiceArchiveStatus.READY,
        summary="我们约好了明天散步。",archiveAuthor=OrbisVoiceArchiveAuthor.ASSISTANT,
        sourceNodesJson=JsonInstant.encodeToString(listOf(user,reply).map {it.toMessageNode()}))
    @Test fun `disabled wake summary retains raw message and tools while ordinary calls still project`() {
        val wake = record.copy(wakePhrase="synthetic", wakeAutoSummarize=false)
        assertEquals(source,projectVoiceArchives(source,"ai","chat",listOf(wake)))
        assertNotEquals(source,projectVoiceArchives(source,"ai","chat",listOf(record.copy(wakeAutoSummarize=false))))
    }
    @Test fun `ready archive retains exact prose and removes call tools without editing original nodes`() {
        val projected=projectVoiceArchives(source,"ai","chat",listOf(record))
        assertEquals(2,projected.size);assertEquals(aside,projected.first())
        assertTrue(projected.last().toText().startsWith(record.summary!!))
        assertTrue(projected.last().getTools().isEmpty())
        assertFalse(JsonInstant.encodeToString(projected).contains("SECRET"))
        assertTrue(JsonInstant.encodeToString(source).contains("CALL_TOOL_SECRET"))
    }
    @Test fun `normal summary wake and tool reply fold once while raw tools remain queryable`() {
        val wake=UIMessage.user("请总结刚才通话").copy(orbisVoiceCallId="call",orbisVoiceCallKind="summary_wake")
        val summary=UIMessage.assistant(record.summary!!).copy(orbisVoiceCallId="call",orbisVoiceCallKind="summary_wake")
        val all=source+listOf(wake,summary)
        val saved=record.copy(sourceNodesJson=JsonInstant.encodeToString(listOf(user,reply,wake,summary).map {it.toMessageNode()}))
        val projected=projectVoiceArchives(all,"ai","chat",listOf(saved))
        assertEquals(2,projected.size)
        assertEquals(aside,projected.first())
        assertEquals(record.summary,projected.last().parts.filterIsInstance<UIMessagePart.Text>().first().text)
        assertFalse(JsonInstant.encodeToString(projected).contains("SECRET"))
        assertFalse(JsonInstant.encodeToString(projected).contains("请总结刚才通话"))
        assertTrue(saved.sourceNodesJson!!.contains("CALL_TOOL_SECRET"))
    }

    @Test fun `late final reply exposes incomplete coverage instead of claiming context was removed`() {
        val late=UIMessage.assistant("late reply secret").copy(orbisVoiceCallId="call",orbisVoiceCallKind="turn")
        assertTrue(voiceArchiveMatchesMessages(record,source))
        assertFalse(voiceArchiveMatchesMessages(record,source+late))
        assertEquals(source+late,projectVoiceArchives(source+late,"ai","chat",listOf(record)))
    }

    @Test fun `failed missing corrupt changed branch or wrong owner keeps raw call`() {
        for(bad in listOf(record.copy(archiveStatus=OrbisVoiceArchiveStatus.FAILED),record.copy(summary=null),
            record.copy(sourceNodesJson="broken"),record.copy(assistantId="other"),record.copy(conversationId="other"),
            record.copy(archiveAttemptSourceDigest="0".repeat(64))))assertEquals(source,projectVoiceArchives(source,"ai","chat",listOf(bad)))
        val edited=listOf(user.copy(parts=listOf(UIMessagePart.Text("编辑后的原文"))),aside,reply)
        assertEquals(edited,projectVoiceArchives(edited,"ai","chat",listOf(record)))
    }
    @Test fun `ready external summary uses identical projection and is labelled`() {
        val projected=projectVoiceArchives(source,"ai","chat",listOf(record.copy(archiveAuthor=OrbisVoiceArchiveAuthor.FALLBACK)))
        assertTrue(projected.last().toText().contains("外部模型兜底整理"))
    }
}
