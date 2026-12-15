package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.isOrbisInternalInput
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.isCompactionSummary
import me.rerere.rikkahub.data.model.MessageNode

/** Display projection only. Never use this list for persistence, model input, export or deletion. */
internal data class OrbisTimelineEntry(
    val nodes: List<MessageNode>,
    val firstSourceIndex: Int,
    val callId: String? = null,
    /** A call may span independent messages. Never infer these positions from an offset. */
    val sourceIndices: List<Int> = nodes.indices.map { firstSourceIndex + it },
    val gameArchive: me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveIndex? = null,
) {
    val key get() = nodes.first().id
}

/** A verified saved summary owns the card; ordinary interleaved chat stays in place. */
internal fun orbisGameArchiveTimeline(nodes: List<MessageNode>, entries: List<OrbisTimelineEntry>,
    archives: List<me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveIndex>, enabled: Boolean): List<OrbisTimelineEntry> {
    if(!enabled)return entries
    val messages=nodes.map {it.currentMessage}
    val valid=archives.filter {me.rerere.rikkahub.data.orbis.tabletop.archiveProjectionReason(messages,it)=="ready_to_exclude"}
    val summaries=valid.associateBy {it.anchorId ?: it.summaryId}
    val hidden=valid.flatMap {it.sourceDigests.keys}.toSet()-summaries.keys
    return entries.mapNotNull {entry ->
        if(entry.callId!=null)return@mapNotNull entry
        val id=entry.nodes.single().currentMessage.id.toString()
        if(id in hidden)null else summaries[id]?.let {archive -> entry.copy(gameArchive=archive,
            sourceIndices=(entry.sourceIndices+nodes.indices.filter {nodes[it].currentMessage.id.toString() in archive.sourceDigests}).distinct())} ?: entry
    }
}

internal fun orbisCallTimeline(nodes: List<MessageNode>, enabled: Boolean = true): List<OrbisTimelineEntry> {
    data class Group(val callId: String?, val nodes: MutableList<MessageNode>, val indices: MutableList<Int>)
    val result = mutableListOf<Group>()
    val calls = mutableMapOf<String, Group>()
    nodes.forEachIndexed { index, node ->
        val message = node.currentMessage
        if (message.isOrbisInternalInput()) return@forEachIndexed
        // Human pat already renders a clean centered pat line; fold its internal wake trigger event
        // so the chat does not show a duplicate sentinel card beneath the pat line.
        if (enabled &&
            message.orbisEvent?.source?.let { me.rerere.rikkahub.data.orbis.isHumanPatEventSource(it) } == true &&
            message.parts.none { part -> part is UIMessagePart.Tool && part.isPending }
        ) return@forEachIndexed
        // Ownership metadata is written by the host. Plain text resembling CALL_MODE is not ownership.
        // An approval/question must remain actionable; folding must not silently approve/hide it.
        val callId = message.orbisVoiceCallId?.takeIf {
            enabled && it.isNotBlank() && message.orbisVoiceCallKind != null && !message.isCompactionSummary() &&
                message.parts.none { part -> part is UIMessagePart.Tool && part.isPending }
        }
        val existing = callId?.let(calls::get)
        if (existing != null) {
            existing.nodes.add(node)
            existing.indices.add(index)
        } else {
            val group = Group(callId, mutableListOf(node), mutableListOf(index))
            result += group
            if (callId != null) calls[callId] = group
        }
    }
    // Anchor each call at its first foldable source node. Independent messages and actionable
    // approvals retain their own positions relative to each other, with no duplicate call cards.
    return result.map { OrbisTimelineEntry(it.nodes.toList(), it.indices.first(), it.callId, it.indices.toList()) }
}

internal fun orbisTimelineIndex(nodes: List<MessageNode>, sourceIndex: Int, enabled: Boolean = true,
    archives:List<me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveIndex> = emptyList()): Int {
    if (sourceIndex < 0 || nodes.isEmpty()) return 0
    val entries = orbisGameArchiveTimeline(nodes,orbisCallTimeline(nodes, enabled),archives,enabled)
    val bounded = sourceIndex.coerceAtMost(nodes.lastIndex)
    return entries.indexOfFirst { bounded in it.sourceIndices }.coerceAtLeast(0)
}
