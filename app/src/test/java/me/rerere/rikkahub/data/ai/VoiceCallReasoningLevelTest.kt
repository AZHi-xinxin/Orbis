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
}
