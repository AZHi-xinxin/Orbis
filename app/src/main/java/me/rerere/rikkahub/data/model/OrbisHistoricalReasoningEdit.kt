package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

internal const val ORBIS_ORIGINAL_REASONING_KEY = "orbis_original_reasoning"
internal const val ORBIS_ORIGINAL_REASONING_METADATA_KEY = "orbis_original_reasoning_metadata"
internal const val ORBIS_REASONING_EDITED_KEY = "orbis_reasoning_edited"
internal const val ORBIS_REASONING_EDITED_BY_KEY = "orbis_reasoning_edited_by"
internal const val ORBIS_REASONING_EDIT_REASON_KEY = "orbis_reasoning_edit_reason"
internal const val ORBIS_REASONING_EDIT_REVISION_KEY = "orbis_reasoning_edit_revision"
internal const val ORBIS_REASONING_OPTIMIZE_RUN_ID_KEY = "orbis_reasoning_optimize_run_id"

/**
 * Monotonically increasing revision for historical reasoning edits on a single [UIMessagePart.Reasoning].
 * Increments on both `replace` and `restore` so newer edits AND restorations strictly outrank stale
 * pre-edit snapshots captured before an in-turn tool call.
 *
 * Legacy edited parts persisted before revision tracking carried `orbis_reasoning_edited = true`
 * without an explicit revision key and are treated as revision `1L`.
 */
internal fun UIMessagePart.Reasoning.reasoningEditRevision(): Long {
    val meta = metadata ?: return 0L
    val explicit = (meta[ORBIS_REASONING_EDIT_REVISION_KEY] as? JsonPrimitive)?.longOrNull
    if (explicit != null && explicit > 0L) return explicit
    return if (meta[ORBIS_REASONING_EDITED_KEY] == JsonPrimitive(true)) 1L else 0L
}

internal fun UIMessagePart.Reasoning.hasHistoricalReasoningEditOverlay(): Boolean {
    val meta = metadata ?: return false
    return ORBIS_REASONING_EDIT_REVISION_KEY in meta ||
        ORBIS_REASONING_EDITED_KEY in meta ||
        ORBIS_ORIGINAL_REASONING_KEY in meta ||
        ORBIS_ORIGINAL_REASONING_METADATA_KEY in meta ||
        ORBIS_REASONING_OPTIMIZE_RUN_ID_KEY in meta
}

internal fun UIMessage.hasHistoricalReasoningEditOverlay(): Boolean =
    parts.any { it is UIMessagePart.Reasoning && it.hasHistoricalReasoningEditOverlay() }

internal fun MessageNode.hasHistoricalReasoningEditOverlay(): Boolean =
    messages.any { it.hasHistoricalReasoningEditOverlay() }

/**
 * Projects a historical reasoning part back to its exact pre-edit text and metadata so durable
 * checkpoint prefix hashes and continuation proofs remain invariant across authorized in-turn
 * `orbis_history_reasoning` `replace` / `restore` calls without weakening tampering protection.
 *
 * Unedited parts (no Orbis reasoning edit overlay keys) are returned verbatim by identity, so any
 * unauthorized mutation of raw reasoning text or non-reasoning content still fails proof checks.
 */
internal fun UIMessagePart.Reasoning.withoutHistoricalReasoningEdits(): UIMessagePart.Reasoning {
    val meta = metadata ?: return this
    if (!hasHistoricalReasoningEditOverlay()) return this
    val originalReasoning = (meta[ORBIS_ORIGINAL_REASONING_KEY] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
        ?: reasoning
    val savedOriginalMeta = meta[ORBIS_ORIGINAL_REASONING_METADATA_KEY] as? JsonObject
    val restoredMeta = if (savedOriginalMeta != null) {
        savedOriginalMeta.takeIf { it.isNotEmpty() }
    } else {
        val cleaned = meta.toMutableMap().apply {
            remove(ORBIS_ORIGINAL_REASONING_KEY)
            remove(ORBIS_ORIGINAL_REASONING_METADATA_KEY)
            remove(ORBIS_REASONING_EDITED_KEY)
            remove(ORBIS_REASONING_EDITED_BY_KEY)
            remove(ORBIS_REASONING_EDIT_REASON_KEY)
            remove(ORBIS_REASONING_EDIT_REVISION_KEY)
            remove(ORBIS_REASONING_OPTIMIZE_RUN_ID_KEY)
        }
        cleaned.takeIf { it.isNotEmpty() }?.let(::JsonObject)
    }
    return copy(reasoning = originalReasoning, metadata = restoredMeta)
}

internal fun UIMessage.withoutHistoricalReasoningEdits(): UIMessage =
    if (!hasHistoricalReasoningEditOverlay()) this
    else copy(parts = parts.mapPreservingIdentity { part ->
        if (part is UIMessagePart.Reasoning) part.withoutHistoricalReasoningEdits() else part
    })

internal fun MessageNode.withoutHistoricalReasoningEdits(): MessageNode =
    if (!hasHistoricalReasoningEditOverlay()) this
    else copy(messages = messages.mapPreservingIdentity { it.withoutHistoricalReasoningEdits() })

/**
 * Returns true iff every reasoning part in `this` (stored) is at least as recent as the
 * corresponding reasoning part in [expected], with byte-exact equality at identical revisions.
 */
internal fun UIMessage.containsHistoricalReasoningEditsOf(expected: UIMessage): Boolean {
    if (this === expected) return true
    if (id != expected.id || parts.size != expected.parts.size) return false
    for (i in parts.indices) {
        val storedPart = parts[i]
        val expectedPart = expected.parts[i]
        if (storedPart is UIMessagePart.Reasoning && expectedPart is UIMessagePart.Reasoning) {
            val storedRev = storedPart.reasoningEditRevision()
            val expectedRev = expectedPart.reasoningEditRevision()
            when {
                storedRev < expectedRev -> return false
                storedRev == expectedRev -> if (storedPart != expectedPart) return false
                else -> if (storedPart.withoutHistoricalReasoningEdits() != expectedPart.withoutHistoricalReasoningEdits()) {
                    return false
                }
            }
        }
    }
    return true
}

internal fun MessageNode.containsHistoricalReasoningEditsOf(other: MessageNode): Boolean =
    messages.size == other.messages.size && messages.zip(other.messages).all { (stored, expected) ->
        stored.containsHistoricalReasoningEditsOf(expected)
    }

/**
 * Joins committed historical reasoning edits into [candidate] per reasoning part by selecting the
 * strictly higher [reasoningEditRevision] whenever both parts share the same underlying original
 * reasoning identity. Unrelated fields (prose, tools, recalls, event flags, timestamps) stay intact.
 */
internal fun preserveHistoricalReasoningEdits(candidate: UIMessage, committed: UIMessage): UIMessage {
    if (candidate === committed || candidate.id != committed.id || candidate.role != committed.role) return candidate
    if (!committed.hasHistoricalReasoningEditOverlay()) return candidate
    val committedReasonings = committed.parts.filterIsInstance<UIMessagePart.Reasoning>()
    val candidateReasonings = candidate.parts.filterIsInstance<UIMessagePart.Reasoning>()
    if (committedReasonings.isEmpty() || committedReasonings.size != candidateReasonings.size) return candidate
    var reasoningIndex = 0
    val mergedParts = candidate.parts.mapPreservingIdentity { part ->
        if (part !is UIMessagePart.Reasoning) return@mapPreservingIdentity part
        val committedPart = committedReasonings[reasoningIndex++]
        if (committedPart.reasoningEditRevision() > part.reasoningEditRevision() &&
            part.withoutHistoricalReasoningEdits() == committedPart.withoutHistoricalReasoningEdits()
        ) {
            committedPart
        } else {
            part
        }
    }
    return if (mergedParts === candidate.parts) candidate else candidate.copy(parts = mergedParts)
}

internal fun preserveHistoricalReasoningEdits(incoming: MessageNode, committed: MessageNode): MessageNode {
    if (incoming.id != committed.id || incoming === committed || incoming.messages === committed.messages ||
        !committed.hasHistoricalReasoningEditOverlay()
    ) {
        return incoming
    }
    val known = committed.messages.associateBy { it.id }
    val merged = incoming.messages.mapPreservingIdentity { candidate ->
        val previous = known[candidate.id] ?: return@mapPreservingIdentity candidate
        preserveHistoricalReasoningEdits(candidate, previous)
    }
    return if (merged === incoming.messages) incoming else incoming.copy(messages = merged)
}

internal fun withCommittedHistoricalReasoningEdits(snapshot: Conversation, current: Conversation): Conversation {
    if (snapshot.id != current.id || snapshot.assistantId != current.assistantId) return snapshot
    if (snapshot === current || snapshot.messageNodes === current.messageNodes ||
        current.messageNodes.none { it.hasHistoricalReasoningEditOverlay() }
    ) {
        return snapshot
    }
    val known = current.messageNodes.associateBy { it.id }
    val merged = snapshot.messageNodes.mapPreservingIdentity { node ->
        known[node.id]?.let { preserveHistoricalReasoningEdits(node, it) } ?: node
    }
    return if (merged === snapshot.messageNodes) snapshot else snapshot.copy(messageNodes = merged)
}
