package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VoiceCallReasoningLevelTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `disableThinkingInVoiceCall defaults to false and leaves all turns unchanged`() {
        val assistant = Assistant(reasoningLevel = ReasoningLevel.HIGH)
        assertFalse(assistant.disableThinkingInVoiceCall)

        val liveTurn = listOf(
            UIMessage.user("喂，听得到吗？").copy(orbisVoiceCallId = "call-1", orbisVoiceCallKind = "turn"),
        )
        assertEquals(
            ReasoningLevel.HIGH,
            resolveEffectiveTurnReasoningLevel(assistant, voiceCallActive = true, messages = liveTurn),
        )

        // Legacy serialized Assistant JSON without disableThinkingInVoiceCall defaults cleanly to false.
        val decoded = json.decodeFromString(Assistant.serializer(), """{"name":"旧助手"}""")
        assertFalse(decoded.disableThinkingInVoiceCall)
    }

    @Test
    fun `opt-in disables thinking only for live voice call turns and preserves text chat and call summaries`() {
        val assistant = Assistant(
            reasoningLevel = ReasoningLevel.HIGH,
            disableThinkingInVoiceCall = true,
        )

        // 1. Live voice call begin & turn -> ReasoningLevel.OFF
        val beginTurn = listOf(
            UIMessage.user("[语音通话开始]").copy(orbisVoiceCallId = "call-1", orbisVoiceCallKind = "begin"),
        )
        val spokenTurn = listOf(
            UIMessage.user("帮我看看今天降温没").copy(orbisVoiceCallId = "call-1", orbisVoiceCallKind = "turn"),
        )
        assertEquals(
            ReasoningLevel.OFF,
            resolveEffectiveTurnReasoningLevel(assistant, voiceCallActive = true, messages = beginTurn),
        )
        assertEquals(
            ReasoningLevel.OFF,
            resolveEffectiveTurnReasoningLevel(assistant, voiceCallActive = true, messages = spokenTurn),
        )
        // Post-hangup retry / unverified call (voiceCallActive = false) keeps HIGH
        assertEquals(
            ReasoningLevel.HIGH,
            resolveEffectiveTurnReasoningLevel(assistant, voiceCallActive = false, messages = spokenTurn),
        )

        // 2. Normal text chat turn -> keeps Assistant.reasoningLevel (HIGH)
        val normalChat = listOf(UIMessage.user("普通文字聊天"))
        assertEquals(
            ReasoningLevel.HIGH,
            resolveEffectiveTurnReasoningLevel(assistant, voiceCallActive = false, messages = normalChat),
        )

        // 3. Post-call archive / summary turn -> keeps Assistant.reasoningLevel (HIGH)
        val summaryTurn = listOf(
            UIMessage.user("整理通话摘要").copy(
                orbisVoiceCallId = "call-1",
                orbisVoiceCallKind = "summary",
                orbisEvent = OrbisEventMetadata("ev-1", "voice_archive.summary", "call-1", 1000L),
            ),
        )
        assertEquals(
            ReasoningLevel.HIGH,
            resolveEffectiveTurnReasoningLevel(assistant, voiceCallActive = false, messages = summaryTurn),
        )
    }

    @Test
    fun `fastVoiceCallMode defaults to false and automatically disables thinking only on live voice turns`() {
        val decoded = json.decodeFromString(Assistant.serializer(), """{"name":"旧助手"}""")
        assertFalse(decoded.fastVoiceCallMode)

        val fastAssistant = Assistant(
            reasoningLevel = ReasoningLevel.HIGH,
            disableThinkingInVoiceCall = false,
            fastVoiceCallMode = true,
        )
        val openingTurn = listOf(
            UIMessage.user("来电开场").copy(orbisVoiceCallId = "call-2", orbisVoiceCallKind = "opening"),
        )
        val visualTurn = listOf(
            UIMessage.user("[视频画面已更新]").copy(orbisVoiceCallId = "call-2", orbisVoiceCallKind = "visual"),
        )
        val summaryWake = listOf(
            UIMessage.user("总结唤醒").copy(orbisVoiceCallId = "call-2", orbisVoiceCallKind = "summary_wake"),
        )
        val normalChat = listOf(UIMessage.user("挂断后普通聊天"))

        assertEquals(ReasoningLevel.OFF, resolveEffectiveTurnReasoningLevel(fastAssistant, true, openingTurn))
        assertEquals(ReasoningLevel.OFF, resolveEffectiveTurnReasoningLevel(fastAssistant, true, visualTurn))
        assertEquals(ReasoningLevel.HIGH, resolveEffectiveTurnReasoningLevel(fastAssistant, false, openingTurn))
        assertEquals(ReasoningLevel.HIGH, resolveEffectiveTurnReasoningLevel(fastAssistant, false, visualTurn))
        assertEquals(ReasoningLevel.HIGH, resolveEffectiveTurnReasoningLevel(fastAssistant, true, summaryWake))
        assertEquals(ReasoningLevel.HIGH, resolveEffectiveTurnReasoningLevel(fastAssistant, false, normalChat))
    }
}
