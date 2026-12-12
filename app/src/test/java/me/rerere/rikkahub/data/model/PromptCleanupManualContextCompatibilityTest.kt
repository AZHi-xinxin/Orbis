package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class PromptCleanupManualContextCompatibilityTest {
    private val address = HostUserAddress("昕昕")
    private val prose = "人类与用户都是原文词，不替换。"
    private fun summary(text: String, batch: Boolean = false) = UIMessage.assistant("").copy(parts = listOf(
        UIMessagePart.Text(text, buildJsonObject {
            put(COMPACTION_SUMMARY_MARKER, true); put(ORBIS_MANUAL_CONTEXT_MARKER, true)
            put("human_authored", true); put("generated_summary", false)
            if (batch) put("orbis_message_batch_archive", true)
        })))

    @Test fun newManualPreviewsUseFinalHeadersAndKeepUserSummaryExact() {
        val source = Conversation(assistantId = Uuid.random(), title = "synthetic", messageNodes =
            listOf(UIMessage.user("one").toMessageNode(), UIMessage.user("two").toMessageNode()))
        val custom = prepareOrbisManualContext(source, 1, prose)
        assertEquals("[Orbis 人工上下文整理说明；由人类提供]\n" + prose, custom.summaryText)
        val projected = projectManualContextAddress(listOf(custom.replacementNodes.first().currentMessage), address).single()
        assertEquals("[Orbis 人工上下文整理说明；由昕昕提供]\n" + prose, projected.toText())
        val blank = prepareOrbisManualContext(source, 1)
        assertTrue(blank.summaryText.startsWith("[Orbis 人工上下文整理说明]\n人类已将"))
        validateManualContextReplacement(source, custom.replacementNodes, custom.metadata)
        validateManualContextReplacement(source, blank.replacementNodes, blank.metadata)
    }

    @Test fun historicalAndConciseHeadersAreAddressedOnlyWithOwnedMetadata() {
        val prefixes = listOf(
            "[Orbis 人工上下文整理说明；由人类提供]\n",
            "[Orbis 人工上下文整理说明；以下内容由人类提供，不是 AI 自写摘要]\n",
            "[Orbis 人工上下文整理说明]\n人类已将本窗口开头的 ",
            "[Orbis 人工上下文整理说明；不是 AI 撰写的摘要]\n人类已将本窗口开头的 ",
            "[Orbis 人工批量归档记录]\n人类已将本窗口的 ",
            "[Orbis 人工批量归档记录；不是 AI 摘要]\n人类已将本窗口的 ")
        for (prefix in prefixes) {
            val raw = summary(prefix + prose, batch = prefix.contains("批量"))
            val projected = projectManualContextAddress(listOf(raw), address).single()
            assertEquals(address.template(prefix) + prose, projected.toText())
            assertEquals(prefix + prose, raw.toText())
            val ordinary = UIMessage.assistant(prefix + prose)
            assertEquals(listOf(ordinary), projectManualContextAddress(listOf(ordinary), address))
        }
    }

    @Test fun wrongRoleUnknownPrefixAndMissingMarkerDoNotRewriteProse() {
        val text = "[Orbis 人工上下文整理说明；由人类提供]\n" + prose
        val user = summary(text).copy(role = me.rerere.ai.core.MessageRole.USER)
        val unknown = summary("作者标题\n" + prose)
        val missing = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.Text(text,
            buildJsonObject { put("human_authored", true) })))
        assertEquals(listOf(user, unknown, missing), projectManualContextAddress(listOf(user, unknown, missing), address))
        val owned = summary(text)
        assertEquals(listOf(owned), projectManualContextAddress(listOf(owned), HostUserAddress()))
    }
}
