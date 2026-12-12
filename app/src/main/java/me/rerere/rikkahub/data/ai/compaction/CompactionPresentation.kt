package me.rerere.rikkahub.data.ai.compaction

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.isAuthoredCompactionThought as isPairedCompactionThought
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/** Human presentation only. Stored parts and provider requests retain the authored material. */
internal fun UIMessagePart.isAuthoredCompactionThought(): Boolean {
    if (this !is UIMessagePart.Reasoning) return false
    val data = metadata ?: return false
    if (data["orbis_compaction_summary"] != JsonPrimitive(true)) return false
    return isPairedCompactionThought() ||
        (data[REASONING_EXPERIMENT_MARKER] == JsonPrimitive(true) &&
            data["reasoning_experiment_source"] == JsonPrimitive("assistant_authored_visible_summary") &&
            data["reasoning_experiment_section"] == JsonPrimitive("authored_example"))
}


/** Display rows only: original parts, order, message identity and persisted material stay intact. */
internal fun UIMessage.compactionDisplayRows(): List<List<UIMessagePart>>? {
    if (role != MessageRole.ASSISTANT || parts.none { it.isAuthoredCompactionThought() }) return null
    val rows = mutableListOf<List<UIMessagePart>>()
    var current = mutableListOf<UIMessagePart>()
    for (part in parts) {
        if (part.isAuthoredCompactionThought() && current.isNotEmpty()) {
            rows.add(current.toList())
            current = mutableListOf()
        }
        current.add(part)
    }
    if (current.isNotEmpty()) rows.add(current.toList())
    return rows
}
