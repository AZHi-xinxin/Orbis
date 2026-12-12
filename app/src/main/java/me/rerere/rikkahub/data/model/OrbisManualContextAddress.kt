package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER

/** Only the exact host-owned envelope changes in request copies; summary prose and storage do not. */
internal fun projectManualContextAddress(messages: List<UIMessage>, address: HostUserAddress): List<UIMessage> {
    if (address.value.isEmpty()) return messages
    return messages.map { message ->
        if (message.role != MessageRole.ASSISTANT) return@map message
        message.copy(parts = message.parts.map partMap@ { part ->
            if (part !is UIMessagePart.Text) return@partMap part
            val metadata = part.metadata ?: return@partMap part
            if (metadata[COMPACTION_SUMMARY_MARKER] != JsonPrimitive(true) ||
                metadata[ORBIS_MANUAL_CONTEXT_MARKER] != JsonPrimitive(true)) return@partMap part
            val generated = metadata["generated_summary"] == JsonPrimitive(true)
            val human = metadata["human_authored"] == JsonPrimitive(true)
            val prefixes = when {
                generated && !human && metadata["human_reviewed"] == JsonPrimitive(true) -> listOf(
                    "[Orbis 人类请求分段生成并确认的历史摘要；可能经人类编辑]\n",
                )
                !generated && human && metadata["orbis_message_batch_archive"] == JsonPrimitive(true) -> listOf(
                    "[Orbis 人工批量归档记录]\n人类已将本窗口的 ",
                    "[Orbis 人工批量归档记录；不是 AI 摘要]\n人类已将本窗口的 ",
                )
                !generated && human -> listOf(
                    "[Orbis 人工上下文整理说明；由人类提供]\n",
                    "[Orbis 人工上下文整理说明]\n人类已将本窗口开头的 ",
                    "[Orbis 人工上下文整理说明；以下内容由人类提供，不是 AI 自写摘要]\n",
                    "[Orbis 人工上下文整理说明；不是 AI 撰写的摘要]\n人类已将本窗口开头的 ",
                )
                else -> emptyList()
            }
            val prefix = prefixes.firstOrNull(part.text::startsWith) ?: return@partMap part
            part.copy(text = address.template(prefix) + part.text.removePrefix(prefix))
        })
    }
}
