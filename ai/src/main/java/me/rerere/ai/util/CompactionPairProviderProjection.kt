package me.rerere.ai.util

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.compactionPairs
import me.rerere.ai.ui.hasCompactionPairMarker
import me.rerere.ai.ui.isAuthoredCompactionThought

/** Only validated authored compaction pairs are projected; saved messages are untouched. */
internal fun List<UIMessage>.projectCompactionPairsForProvider(native: Boolean): List<UIMessage> = flatMap { message ->
    val pairs = message.compactionPairs()
    if (!message.hasCompactionPairMarker()) listOf(message)
    else if (pairs == null) {
        // Editing summary text invalidates its material binding. Keep every edited Text and
        // ordinary native reasoning/tool part; authored example thoughts remain local.
        val parts = message.parts.filterNot { it.isAuthoredCompactionThought() }
        listOf(if (parts.size == message.parts.size) message else message.copy(parts = parts))
    }
    else if (native) pairs.mapIndexed { index, pair ->
        val original = message.parts[index * 2] as UIMessagePart.Reasoning
        message.copy(parts = listOf(original.copy(reasoning = pair.thought), UIMessagePart.Text(pair.summary)))
    } else listOf(message.copy(parts = listOf(UIMessagePart.Text(pairs.joinToString("\n\n") { it.summary }))))
}
