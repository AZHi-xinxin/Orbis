package me.rerere.rikkahub.data.orbis.wake

import java.util.UUID
import kotlinx.serialization.encodeToString
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.orbis.voice.*
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

class VoiceWakeTest {
    @Test fun oldBindingsKeepOriginalSensitivityAndNewLevelsAreIndependent() {
        val first = binding("阿止"); val second = binding("老公")
        val old = JsonInstant.encodeToString(VoiceWakeConfig(listOf(first, second)))
            .replace(Regex(",?\\s*\"sensitivity\"\\s*:\\s*3"), "")
        val loaded = JsonInstant.decodeFromString<VoiceWakeConfig>(old)
        assertTrue(loaded.bindings.all { it.sensitivity == 3 })
        val adjusted = loaded.copy(bindings = loaded.bindings.map { if(it.id == first.id) it.copy(sensitivity = 5) else it })
        validateWakeBindings(adjusted.bindings)
        assertEquals(adjusted, JsonInstant.decodeFromString<VoiceWakeConfig>(JsonInstant.encodeToString(adjusted)))
        assertEquals(second, adjusted.bindings[1])
        assertTrue(voiceWakeKeywordLine("a zhǐ", adjusted.bindings[0]).contains(":2.5 #0.12"))
        assertTrue(voiceWakeKeywordLine("l ǎo g ōng", adjusted.bindings[1]).contains(":1.5 #0.25"))
        for (level in listOf(0, 6)) assertTrue(runCatching { validateWakeBindings(listOf(first.copy(sensitivity = level))) }.isFailure)
    }
    @Test fun onlyOrdinaryHumanInputClosesWakeBatch() {
        val manual = UIMessage.user("手工消息")
        assertTrue(isManualWakeBoundary(manual))
        assertFalse(isManualWakeBoundary(manual.copy(isSynthetic = true)))
        assertFalse(isManualWakeBoundary(manual.copy(orbisVoiceCallId = "call", orbisVoiceCallKind = "wake")))
        assertFalse(isManualWakeBoundary(manual.copy(orbisVoiceCallId = "call", orbisVoiceCallKind = "turn")))
        assertFalse(isManualWakeBoundary(UIMessage.assistant("回复")))
    }
    @Test fun promptUsesLatestAliasAndRetainsDetectedNameAlongsideTranscript() {
        val record = OrbisVoiceCallRecord("batch",window,owner,1,wakePhrase="阿止在吗",wakeLocked=true,
            wakeEventId="event-1",wakeUntilManualMessage=true,
            wakeTurns=listOf(OrbisWakeTurn("event-1","阿止在吗",true,"first"),OrbisWakeTurn("event-2","沈止戈",false,"second")),
            transcript=listOf(OrbisVoiceTranscriptEntry("first","USER","第一次",1),OrbisVoiceTranscriptEntry("second","USER","第二次",2)))
        val prompt = voiceWakePrompt(record)
        assertTrue(prompt.contains("沈止戈"));assertTrue(prompt.contains("第二次"))
        assertFalse(prompt.contains("第一次"));assertFalse(prompt.contains("锁屏"))
    }
    @Test fun pinyinThirdTonesMatchTheAcousticLexicon() {
        assertEquals("zhǐ shěn kǎ suǒ fǎ nǚ", canonicalWakePinyin("zhĭ shĕn kă suŏ fă nǚ"))
        assertEquals("wén gē ma", canonicalWakePinyin("wén gē ma"))
    }

    private val owner = UUID.randomUUID().toString()
    private val window = UUID.randomUUID().toString()
    private fun binding(word: String) = VoiceWakeBinding(phrase = word, assistantId = owner, conversationId = window, windowName = "原窗口")
    @Test fun aliasesCanShareWindowAndFourthOrDuplicatePhraseIsRejected() {
        val aliases = listOf(binding("阿止在吗"), binding("阿止"), binding("沈止戈"))
        validateWakeBindings(aliases)
        validateWakeBindings(aliases.mapIndexed { i, v -> if (i == 2) v.copy(conversationId = UUID.randomUUID().toString()) else v })
        assertTrue(runCatching { validateWakeBindings(aliases + binding("你好阿止")) }.isFailure)
        assertTrue(runCatching { validateWakeBindings(listOf(binding("阿止在吗"), binding(" 阿止在吗？"))) }.isFailure)
    }
    @Test fun boundedCaptureKeepsRecentPcmAndClearsPreviousUtterance() {
        val buffer = WakePcmBuffer(4)
        buffer.append(shortArrayOf(1,2,3),3); buffer.append(shortArrayOf(4,-5,6),3)
        assertArrayEquals(byteArrayOf(3,0,4,0,-5,-1,6,0), buffer.bytes())
        buffer.clear(); assertTrue(buffer.bytes().isEmpty())
    }
    @Test fun completedWakeKeepsOriginalSummaryOnlyAndLeavesQueryableTools() {
        val id = UUID.randomUUID().toString()
        val base = OrbisVoiceCallRecord(id,window,owner,1,connectedAtMs=1,wakePhrase="阿止在吗",
            wakeEventId=UUID.randomUUID().toString(),wakeLocked=true,status=OrbisVoiceCallStatus.ACTIVE,
            transcript=listOf(OrbisVoiceTranscriptEntry("spoken","USER","HUMAN_WAKE_SECRET",1)))
        val prompt=voiceWakePrompt(base)
        assertTrue(prompt.contains("锁屏")); assertTrue(prompt.contains("text_to_speech")); assertTrue(prompt.contains("HUMAN_WAKE_SECRET"))
        assertFalse(voiceWakePrompt(base.copy(wakeLocked=false)).contains("锁屏"))
        val user=UIMessage.user(prompt).copy(orbisVoiceCallId=id,orbisVoiceCallKind="wake")
        val reply=UIMessage.assistant("REPLY_SECRET").copy(orbisVoiceCallId=id,orbisVoiceCallKind="wake",parts=listOf(
            UIMessagePart.Tool("spoken-tool","text_to_speech","{\"text\":\"REPLY_SECRET\"}",output=listOf(UIMessagePart.Text("{\"playback_completed\":true,\"receipt\":\"TOOL_SECRET\"}")),approvalState=ToolApprovalState.Auto),
            UIMessagePart.Text("REPLY_SECRET")))
        val other=UIMessage.user("独立打字聊天保留")
        val summary="我们刚才说好了明天见面。"
        val request=UIMessage.user(voiceArchiveRequest(base,OrbisVoiceArchiveAuthor.ASSISTANT)).copy(orbisVoiceCallId=id,orbisVoiceCallKind="summary_wake")
        val final=UIMessage.assistant(summary).copy(orbisVoiceCallId=id,orbisVoiceCallKind="summary_wake")
        val messages=listOf(user,other,reply,request,final)
        val ready=base.copy(status=OrbisVoiceCallStatus.ENDED,endedAtMs=5,archiveStatus=OrbisVoiceArchiveStatus.READY,
            archiveAuthor=OrbisVoiceArchiveAuthor.ASSISTANT,summary=summary,
            sourceNodesJson=JsonInstant.encodeToString(listOf(user,reply,request,final).map {it.toMessageNode()}))
        val projected=projectVoiceArchives(messages,owner,window,listOf(ready))
        assertEquals(2,projected.size);assertEquals(other,projected.first())
        assertEquals(summary,projected.last().parts.filterIsInstance<UIMessagePart.Text>().first().text)
        assertFalse(JsonInstant.encodeToString(projected).contains("SECRET"))
        assertFalse(JsonInstant.encodeToString(projected).contains("text_to_speech"))
        assertTrue(ready.sourceNodesJson!!.contains("TOOL_SECRET"))
        val raw=voiceCallReadableTranscript(ready)
        assertEquals("HUMAN_WAKE_SECRET",raw.first().content)
        assertTrue(raw.any {it.role == "ASSISTANT" && it.content == "REPLY_SECRET"})
        assertFalse(raw.any {it.content.contains("调用 text_to_speech")})
        assertEquals(messages,projectVoiceArchives(messages,owner,window,listOf(ready.copy(archiveStatus=OrbisVoiceArchiveStatus.FAILED))))
        val late=UIMessage.assistant("new late detail").copy(orbisVoiceCallId=id,orbisVoiceCallKind="wake")
        assertEquals(messages+late,projectVoiceArchives(messages+late,owner,window,listOf(ready)))
    }
}
