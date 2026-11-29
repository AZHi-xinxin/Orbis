package me.rerere.rikkahub.data.orbis.sentinel

import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.util.UUID
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant

/** Display preferences only. They never replace a stored message or its provider input. */
@Serializable
data class ExternalWakeDisplayRule(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "外部唤醒",
    val enabled: Boolean = true,
    val source: String = "",
    val pattern: String = "",
    val match: String = "contains",
) {
    fun validated(): ExternalWakeDisplayRule {
        require(source.isNotBlank() || pattern.isNotBlank()) { "请填写来源或消息特征。" }
        require(match in setOf("contains", "prefix", "exact")) { "匹配方式为 contains、prefix 或 exact。" }
        return copy(name = name.ifBlank { "外部唤醒" }, source = source.trim())
    }

    fun matches(message: UIMessage): Boolean {
        if (!enabled || message.role != MessageRole.USER || message.orbisRecalled ||
            message.orbisVoiceCallKind != null || (source.isBlank() && pattern.isBlank())) return false
        if (source.isNotBlank() && message.orbisEvent?.source?.contains(source, ignoreCase = true) != true) return false
        if (pattern.isBlank()) return true
        val text = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        return when (match) {
            "contains" -> text.contains(pattern)
            "prefix" -> text.trimStart().startsWith(pattern)
            "exact" -> text.trim() == pattern.trim()
            else -> false
        }
    }
}

/** No provenance is inferred or written back: this is a temporary timestamp-card projection. */
fun UIMessage.externalWakeDisplayEvent(rules: List<ExternalWakeDisplayRule>): OrbisEventMetadata? {
    orbisEvent?.let { return it }
    val rule = rules.firstOrNull { it.matches(this) } ?: return null
    return OrbisEventMetadata(recordId = "display:$id:${rule.id}", source = "display_rule:${rule.name}",
        eventId = id.toString(), receivedAt = createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds())
}
