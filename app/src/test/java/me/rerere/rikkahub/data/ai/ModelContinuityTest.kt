package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.*
import org.junit.Assert.*
import org.junit.Test

class ModelContinuityTest {
    private val first = ConfiguredModelReceipt("owner", "window", "provider", "model-a", "OpenAI compatible")
    @Test fun sameChangedUnknownAndWindowIsolation() {
        assertTrue(ModelContinuity.notice(first, null)!!.contains("unknown"))
        assertTrue(ModelContinuity.notice(first, first)!!.contains("same"))
        assertTrue(ModelContinuity.notice(first.copy(modelId="model-b"), first)!!.contains("changed"))
        assertTrue(ModelContinuity.notice(first.copy(providerId="other"), first)!!.contains("changed"))
        assertTrue(ModelContinuity.notice(first.copy(conversationId="other"), first)!!.contains("unknown"))
        assertNull(ModelContinuity.notice(null, first))
        assertNull(ModelContinuity.safeModelId("https://secret.example/api?key=x"))
    }
    @Test fun onlySuccessfulTerminalAdvancesAndSurvivesRestart() {
        val history = listOf(UIMessage(role=MessageRole.ASSISTANT, parts=listOf(UIMessagePart.Text("ok"))))
        assertNull(ModelContinuity.previous(ModelContinuity.attachSuccess(history, first, false), first))
        val completed = ModelContinuity.attachSuccess(history, first, true)
        val restored = Json.decodeFromString<List<UIMessage>>(Json.encodeToString(completed))
        assertEquals(first, ModelContinuity.previous(restored, first))
        assertEquals(first, ModelContinuity.previous(restored + UIMessage(role=MessageRole.USER, parts=listOf(UIMessagePart.Text("next"))), first))
        assertNull(ModelContinuity.previous(restored, first.copy(assistantId="different")))
    }
    @Test fun snapshotDoesNotRerenderOrRewriteHistoryForTools() = runTest {
        val original = listOf(UIMessage(role=MessageRole.USER, parts=listOf(UIMessagePart.Text("hello"))))
        val notice = ModelContinuity.notice(first, null)
        val snapshot = GenerationInputSnapshot(modelNotice = notice)
        val initial = snapshot.input { original }
        assertEquals(1, original.single().parts.size); assertEquals(2, initial.single().parts.size)
        assertEquals(initial, snapshot.input { error("must not re-evaluate on continuation") })
        assertEquals(original, GenerationInputSnapshot().input { original })
    }

    @Test fun relayModelIdsWithBracketsAndCjkAreAcceptedWhileSecretsAndControlCharsRemainRejected() {
        assertEquals("[限时]gemini-helium-high", ModelContinuity.safeModelId("[限时]gemini-helium-high"))
        assertEquals("【VIP】claude-opus-4-5 (官转)", ModelContinuity.safeModelId(" 【VIP】claude-opus-4-5 (官转) "))
        assertEquals("【常规】 正常模型-v2", ModelContinuity.safeModelId("【常规】 正常模型-v2"))
        assertEquals("中文分组/deepseek-r1:free", ModelContinuity.safeModelId("中文分组/deepseek-r1:free"))
        assertEquals("task-planner-v1", ModelContinuity.safeModelId("task-planner-v1"))
        assertNull(ModelContinuity.rejectionReason("[限时]gemini-helium-high"))

        val relayReceipt = first.copy(modelId = "[限时]gemini-helium-high")
        val notice = ModelContinuity.notice(relayReceipt, relayReceipt)
        assertNotNull(notice)
        assertTrue(notice!!.contains("[限时]gemini-helium-high"))
        assertTrue(notice.contains("same"))

        val timeline = me.rerere.rikkahub.data.orbis.observation.projectModelTimeline(
            assistantId = "owner",
            conversationId = "window",
            preparedMessages = listOf(UIMessage.assistant("ok").copy(configuredModelReceipt = relayReceipt)),
            currentRequest = relayReceipt,
        )
        assertTrue(timeline.compactHint().contains("M1=[限时]gemini-helium-high"))
        assertEquals(0, timeline.scope.unknownMessageCount)

        assertNull(ModelContinuity.safeModelId("sk-live-secret"))
        assertEquals("sensitive_or_url", ModelContinuity.rejectionReason("sk-live-secret"))
        assertNull(ModelContinuity.safeModelId("[限时]sk-test-example"))
        assertEquals("sensitive_or_url", ModelContinuity.rejectionReason("[限时]sk-test-example"))
        assertNull(ModelContinuity.safeModelId("【VIP】 sk-test-example"))
        assertEquals("sensitive_or_url", ModelContinuity.rejectionReason("【VIP】 sk-test-example"))
        assertNull(ModelContinuity.safeModelId("model\ninject"))
        assertEquals("control_character", ModelContinuity.rejectionReason("model\ninject"))
        assertNull(ModelContinuity.safeModelId("<script>alert(1)</script>"))
        assertEquals("unsupported_characters", ModelContinuity.rejectionReason("<script>alert(1)</script>"))

        val rejectedTimeline = me.rerere.rikkahub.data.orbis.observation.projectModelTimeline(
            assistantId = "owner",
            conversationId = "window",
            preparedMessages = emptyList(),
            currentRequest = null,
            currentRequestRejectionReason = "sensitive_or_url",
        )
        assertTrue(rejectedTimeline.compactHint().contains("安全校验"))
        assertEquals("sensitive_or_url", rejectedTimeline.toJson()["current_request_unknown_reason"]?.toString()?.trim('"'))

        val obs = me.rerere.rikkahub.data.orbis.observation.observationReport(
            me.rerere.rikkahub.data.orbis.observation.ObservationFacts(
                window = "w",
                assistant = "a",
                model = "[限时]sk-test-example",
                modelChanged = null,
                tts = "none",
                toolModels = mapOf("快速" to "fast-ok-model", "压缩" to "【VIP】 sk-tool-secret"),
                modelIdRejectionReason = "sensitive_or_url",
            )
        )
        assertTrue(obs.contains("未通过安全校验"))
        assertTrue(obs.contains("fast-ok-model"))
        assertFalse("Rejected main model must not leak into observation report", obs.contains("sk-test-example"))
        assertFalse("Rejected tool model must not leak into observation report", obs.contains("sk-tool-secret"))
    }
}
