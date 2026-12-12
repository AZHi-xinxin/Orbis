package me.rerere.rikkahub.data.ai.compaction

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.CompactionPair
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.buildCompactionPairParts
import me.rerere.rikkahub.data.model.orbisCompactionSummaryHash

/** Parse the selected explicit input in full before any context replacement is prepared. */
internal fun parseCompactionPairs(value: JsonElement): List<CompactionPair> {
    val segments = value as? JsonArray ?: error("segments必须是数组。")
    require(segments.isNotEmpty()) { "segments至少包含一组。" }
    return segments.mapIndexed { index, item ->
        val pair = item as? JsonObject ?: error("segments[$index]必须是对象。")
        require(pair.keys == setOf("thought", "summary")) { "segments[$index]需包含thought和summary。" }
        fun text(key: String): String {
            val field = pair[key] as? JsonPrimitive
            require(field != null && field.isString) { "segments[$index].${key}必须是文本。" }
            return field.content
        }
        val thought = text("thought")
        val summary = text("summary")
        require(summary.isNotBlank()) { "segments[$index].summary不能为空。" }
        CompactionPair(thought, summary)
    }
}

internal fun pairedCompactionSummary(pairs: List<CompactionPair>, messages: List<UIMessage>): UIMessage {
    val summary = UIMessage.assistant("").copy(modelId = messages.lastOrNull()?.modelId)
    return summary.copy(parts = buildCompactionPairParts(pairs, buildJsonObject {
        put(COMPACTION_SUMMARY_MARKER, true)
        put("summary_source", "explicit_segments")
    }, summary.createdAt.toInstant(TimeZone.currentSystemDefault())))
}

/** Authored ordinary text can supply multiple pairs; an unrecognised format stays complete. */
internal fun ordinarySummaryAsCompactionPair(summary: UIMessage): UIMessage {
    val text = summary.parts.filterIsInstance<UIMessagePart.Text>().single()
    val parsed = parseCompactionTextPairs(text.text)
    val metadata = buildJsonObject {
        text.metadata?.forEach { (key, value) -> put(key, value) }
        put("summary_input_source", text.metadata?.get("summary_source") ?: JsonPrimitive("explicit_argument"))
        put("summary_input_sha256", orbisCompactionSummaryHash(text.text))
        put("summary_pair_parse_status", if (parsed == null) "plain_text" else "paired_text")
    }
    return summary.copy(parts = buildCompactionPairParts(parsed ?: listOf(CompactionPair("", text.text)), metadata,
        summary.createdAt.toInstant(TimeZone.currentSystemDefault())))
}
