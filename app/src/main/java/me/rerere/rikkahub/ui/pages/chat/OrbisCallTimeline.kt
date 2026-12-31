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
    val segmentArchive: me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveRecord? = null,
) {
    val key get() = nodes.first().id
}

/**
 * Collapses each active, digest-verified segment archive span into one voice-call-style summary card
 * in the chat timeline. Fail-closed: if any entry in the span already belongs to a call/game archive
 * or carries a pending/unexecuted tool, the original messages stay individually visible.
 */
internal fun orbisSegmentArchiveTimeline(
    nodes: List<MessageNode>,
    entries: List<OrbisTimelineEntry>,
    state: me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveState?,
    enabled: Boolean,
): List<OrbisTimelineEntry> {
    if (!enabled || state == null || state.archives.none { !it.restored } || entries.isEmpty()) return entries
    val liveMessages = nodes.map { it.currentMessage }
    val activeRanges = state.archives.mapNotNull { record ->
        if (record.restored) return@mapNotNull null
        val range = me.rerere.rikkahub.data.ai.segmentarchive.segmentArchiveMatchRange(liveMessages, record)
            ?: return@mapNotNull null
        val hasUnsafeTool = range.any { idx ->
            nodes[idx].currentMessage.parts.any { part -> part is UIMessagePart.Tool && (part.isPending || !part.isExecuted) }
        }
        if (hasUnsafeTool) return@mapNotNull null
        range to record
    }.sortedBy { it.first.first }
    if (activeRanges.isEmpty()) return entries

    val validByStart = linkedMapOf<Int, Pair<IntRange, me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveRecord>>()
    val covered = mutableSetOf<Int>()
    for ((range, record) in activeRanges) {
        if (range.any { it in covered }) continue
        val overlapsSpecial = entries.any { entry ->
            (entry.callId != null || entry.gameArchive != null) && entry.sourceIndices.any { it in range }
        }
        if (overlapsSpecial) continue
        val spanNodes = range.map { nodes[it] }
        if (spanNodes.isEmpty()) continue
        validByStart[range.first] = range to record
        covered.addAll(range)
    }
    if (validByStart.isEmpty()) return entries

    val result = mutableListOf<OrbisTimelineEntry>()
    val emittedStarts = mutableSetOf<Int>()
    for (entry in entries) {
        val startIdx = entry.firstSourceIndex
        if (startIdx !in covered) {
            result += entry
            continue
        }
        val matched = validByStart.entries.firstOrNull { startIdx in it.value.first }
        if (matched == null) {
            result += entry
            continue
        }
        val (anchorStart, pair) = matched
        if (emittedStarts.add(anchorStart)) {
            val (range, record) = pair
            result += OrbisTimelineEntry(
                nodes = range.map { nodes[it] },
                firstSourceIndex = range.first,
                sourceIndices = range.toList(),
                segmentArchive = record,
            )
        }
    }
    return result
}

/** A verified saved summary owns the card; ordinary interleaved chat stays in place. */
internal fun orbisGameArchiveTimeline(nodes: List<MessageNode>, entries: List<OrbisTimelineEntry>,
    archives: List<me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveIndex>, enabled: Boolean): List<OrbisTimelineEntry> {
    if(!enabled || archives.isEmpty() || entries.isEmpty())return entries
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

internal fun orbisTimelineIndex(
    nodes: List<MessageNode>,
    sourceIndex: Int,
    enabled: Boolean = true,
    archives: List<me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveIndex> = emptyList(),
    segmentArchiveState: me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveState? = null,
): Int {
    if (sourceIndex < 0 || nodes.isEmpty()) return 0
    val withGames = orbisGameArchiveTimeline(nodes, orbisCallTimeline(nodes, enabled), archives, enabled)
    val entries = orbisSegmentArchiveTimeline(nodes, withGames, segmentArchiveState, enabled)
    val bounded = sourceIndex.coerceAtMost(nodes.lastIndex)
    return entries.indexOfFirst { bounded in it.sourceIndices }.coerceAtLeast(0)
}
