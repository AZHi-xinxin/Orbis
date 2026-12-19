package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.openai.DeepSeekReasoningFilterConfig
import me.rerere.ai.provider.providers.openai.withManualReasoningScrubExcluded
import me.rerere.ai.ui.COMPACTION_PAIRS_MARKER
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.OrbisPatMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryReasoningContextProjectionTest {

    @Test
    fun disabledFlagIsStrictZeroChangeNoOp() {
        val messages = listOf(
            UIMessage.user("上一轮"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Reasoning("我先想想"),
                    UIMessagePart.Text("这是回答"),
                ),
            ),
            UIMessage.user("这一轮"),
        )
        assertSame(messages, projectHistoryReasoningIntoContext(messages, enabled = false))
    }

    @Test
    fun injectsCompletedHistoricalReasoningAndProtectsCurrentTurnAndExclusions() {
        val toolCall = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "get_time_info",
            input = "{}",
            output = listOf(UIMessagePart.Text("10:00")),
        )
        val histUser = UIMessage.user("先帮我查个时间")
        val histAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("步骤一思考"),
                toolCall,
                UIMessagePart.Reasoning("步骤二思考"),
                UIMessagePart.Text("现在是十点。"),
            ),
        )
        val histExcludedAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("这条被人类手动排除了"),
                UIMessagePart.Text("第二条回答"),
            ),
        ).withManualReasoningScrubExcluded(true)
        val compactedSummary = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("压缩摘要内部思考"),
                UIMessagePart.Text(
                    text = "摘要正文",
                    metadata = buildJsonObject {
                        put("orbis_compaction_summary", true)
                        put("summary_source", "explicit_segments")
                        put(COMPACTION_PAIRS_MARKER, 1)
                    },
                ),
            ),
        )
        val currentUser = UIMessage.user("继续聊")
        val currentTurnAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("本轮工具循环实时思考"),
                toolCall,
            ),
        )
        val patMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("不应动"), UIMessagePart.Text("pat")),
            orbisPat = OrbisPatMetadata("p1", "ai", "human", createdAtMs = 1L),
        )

        val input = listOf(
            histUser,
            histAssistant,
            histExcludedAssistant,
            compactedSummary,
            patMsg,
            currentUser,
            currentTurnAssistant,
        )

        val firstRun = projectHistoryReasoningIntoContext(input, enabled = true)
        val secondRun = projectHistoryReasoningIntoContext(input, enabled = true)
        // Prefix-cache stability: identical deterministic output
        assertEquals(firstRun, secondRun)

        // 1. Historical tool-bearing assistant injects reasoning inline and drops raw Reasoning parts
        val projHist = firstRun[1]
        assertTrue(projHist.parts.none { it is UIMessagePart.Reasoning })
        assertEquals(3, projHist.parts.size)
        assertEquals("$ORBIS_HISTORICAL_REASONING_OPEN_TAG\n步骤一思考\n$ORBIS_HISTORICAL_REASONING_CLOSE_TAG", (projHist.parts[0] as UIMessagePart.Text).text)
        assertEquals(toolCall, projHist.parts[1])
        assertEquals(
            "$ORBIS_HISTORICAL_REASONING_OPEN_TAG\n步骤二思考\n$ORBIS_HISTORICAL_REASONING_CLOSE_TAG\n\n现在是十点。",
            (projHist.parts[2] as UIMessagePart.Text).text,
        )

        // 2. Manually excluded historical reasoning is never injected
        assertEquals(histExcludedAssistant, firstRun[2])
        assertFalse(firstRun[2].toText().contains(ORBIS_HISTORICAL_REASONING_OPEN_TAG))

        // 3. Compaction pair and pat records stay untouched
        assertEquals(compactedSummary, firstRun[3])
        assertEquals(patMsg, firstRun[4])

        // 4. Current-turn assistant preserves native Reasoning part intact for active tool loops
        assertEquals(currentTurnAssistant, firstRun[6])
        assertTrue(firstRun[6].parts.any { it is UIMessagePart.Reasoning && it.reasoning == "本轮工具循环实时思考" })

        // 5. Original input list was never mutated
        assertTrue(histAssistant.parts.first() is UIMessagePart.Reasoning)
    }

    @Test
    fun respectsDeepSeekSustainedOptimizationFilterWhenBothSwitchesAreEnabled() {
        val toolCall = UIMessagePart.Tool(
            toolCallId = "call-ds-1",
            toolName = "get_time_info",
            input = "{}",
            output = listOf(UIMessagePart.Text("10:00")),
        )
        val naturalUser = UIMessage.user("中午吃什么")
        val naturalAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("她问中午吃什么，挑个热乎的"),
                UIMessagePart.Text("喝点热粥吧。"),
            ),
        )
        val toolUser = UIMessage.user("帮我查个时间")
        val toolAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("先调个工具查时间"),
                toolCall,
                UIMessagePart.Text("现在十点。"),
            ),
        )
        val wakeUser = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("[哨兵唤醒] 定时检查")),
            orbisEvent = OrbisEventMetadata(
                recordId = "rec-1",
                source = "sentinel.timer",
                eventId = "ev-1",
                receivedAt = 1_000L,
            ),
        )
        val wakeAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("哨兵唤醒，检查一下状态"),
                UIMessagePart.Text("一切正常。"),
            ),
        )
        val currentUser = UIMessage.user("继续聊")
        val input = listOf(naturalUser, naturalAssistant, toolUser, toolAssistant, wakeUser, wakeAssistant, currentUser)
        val sustainedFilter = DeepSeekReasoningFilterConfig().withSustainedOptimization(true)

        val deepSeekProjected = projectHistoryReasoningIntoContext(
            messages = input,
            enabled = true,
            targetModelId = "deepseek-v4-pro",
            targetProviderHint = "openai",
            deepSeekReasoningFilter = sustainedFilter,
        )
        // Natural dialogue turn still gets injected
        assertTrue(deepSeekProjected[1].toText().contains("挑个热乎的"))
        // Tool turn & sentinel wake turn must NOT leak into [历史思考] text or remain non-blank
        assertFalse(deepSeekProjected[3].toText().contains("先调个工具查时间"))
        assertTrue(deepSeekProjected[3].parts.filterIsInstance<UIMessagePart.Reasoning>().all { it.reasoning.isBlank() })
        assertFalse(deepSeekProjected[5].toText().contains("哨兵唤醒，检查一下状态"))
        assertTrue(deepSeekProjected[5].parts.filterIsInstance<UIMessagePart.Reasoning>().all { it.reasoning.isBlank() })

        // Non-DeepSeek models ignore DeepSeek-only filter config for their own same-family history
        val geminiUuid = kotlin.uuid.Uuid.random()
        val geminiInput = input.map { msg ->
            if (msg.role == MessageRole.ASSISTANT) msg.copy(modelId = geminiUuid) else msg
        }
        val geminiProjected = projectHistoryReasoningIntoContext(
            messages = geminiInput,
            enabled = true,
            targetModelId = "gemini-3.1-pro",
            targetModelUuid = geminiUuid,
            targetProviderHint = "google",
            modelIdLookup = { if (it == geminiUuid) "gemini-3.1-pro" else null },
            deepSeekReasoningFilter = sustainedFilter,
        )
        assertTrue(geminiProjected[3].toText().contains("先调个工具查时间"))
    }
}
