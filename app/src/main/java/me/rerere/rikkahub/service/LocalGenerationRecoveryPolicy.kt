package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.containsHistoricalReasoningEditsOf
import me.rerere.rikkahub.data.model.containsRecallFlagsOf
import me.rerere.rikkahub.data.model.withoutHistoricalReasoningEdits
import me.rerere.rikkahub.data.model.withoutRecallFlags

/** Use only after local producers joined, under the history mutex, with durable old-tool
 * holds still in force. Favorite is separate; stored recall flags and historical reasoning edit
 * revisions may only advance.
 */
internal fun sameDurableGenerationSnapshot(visible: Conversation, stored: Conversation): Boolean =
    visible.id == stored.id && visible.assistantId == stored.assistantId &&
        visible.compactionEpoch == stored.compactionEpoch && visible.consultation == stored.consultation &&
        visible.messageNodes.size == stored.messageNodes.size &&
        visible.messageNodes.zip(stored.messageNodes).all { (a, b) ->
            a.id == b.id && a.selectIndex == b.selectIndex &&
                a.withoutRecallFlags().withoutHistoricalReasoningEdits().messages ==
                    b.withoutRecallFlags().withoutHistoricalReasoningEdits().messages &&
                b.containsRecallFlagsOf(a) &&
                b.containsHistoricalReasoningEditsOf(a)
        }
