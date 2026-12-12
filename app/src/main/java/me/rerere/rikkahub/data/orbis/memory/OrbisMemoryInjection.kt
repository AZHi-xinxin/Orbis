package me.rerere.rikkahub.data.orbis.memory

import me.rerere.ai.ui.HostUserAddress
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.estimateCompactionTextTokens
import java.util.Locale

internal const val LOCAL_MEMORY_PROJECTION = "orbis_local_memory_projection"

internal data class MemoryInjectionNote(
    val id: String, val state: String, val summary: String, val body: String?, val pinText: String?,
    val tags: List<String>, val keywords: List<String>, val important: Boolean,
    val minIntervalTurns: Int, val revision: Int,
    val matchedTerms: Int? = null,
)

@Serializable
data class OrbisMemorySelected(
    val id: String, val text: String, val revision: Int, val kind: String,
    val sourceEventId: String? = null, val sourceCreatedAt: Long? = null, val minIntervalTurns: Int = 0,
    val desire: String? = null,
    val sourceAssistantId: String? = null,
    val sourceAssistantName: String? = null,
    val sourceNoteId: String? = null,
)

@Serializable
data class OrbisMemorySelection(val entries: List<OrbisMemorySelected> = emptyList())

/** No semantic score, body-derived tag, forced quota, truncation, or model invocation. */
internal fun selectOrbisMemory(
    mode: OrbisMemoryMode, query: String, candidates: List<MemoryInjectionNote>,
    ordinal: Long = 1L, lastSurfaced: Map<String, Long> = emptyMap(),
): OrbisMemorySelection {
    if (mode == OrbisMemoryMode.LIGHT) return OrbisMemorySelection()
    val unique = candidates.sortedBy { if (it.state == "pinned") 0 else 1 }.distinctBy { it.id }
    val selected = mutableListOf<OrbisMemorySelected>()
    // Runtime candidates are ranked by the latest query, including pinned notes. Pins are
    // always included: their prefix order must not follow that changing lexical score.
    unique.filter { it.state == "pinned" }.sortedBy { it.id }.forEach { note ->
        note.pinText?.takeIf(String::isNotBlank)?.let { text ->
            selected += OrbisMemorySelected(note.id, text, note.revision, "pinned")
        }
    }
    // These are admission invariants too; fail closed on corruption, never slice pinned text.
    if (!OrbisMemoryBudget.pinsFit(selected.map { it.text })) return OrbisMemorySelection()
    val independent = mode == OrbisMemoryMode.INDEPENDENT
    val totalBudget = if (independent) 2000L else Long.MAX_VALUE
    val hitsBudget = if (independent) Long.MAX_VALUE else 900L
    val summaryLimit = if (independent) 5 else 3
    val originalLimit = if (independent) 3 else 1
    var summaries = 0
    var originals = 0
    val normalized = query.lowercase(Locale.ROOT)
    val hits = unique.filter { it.state == "conditional" }.mapNotNull { note ->
        val terms = (note.tags + note.keywords).map { it.trim().lowercase(Locale.ROOT) }
            .filter(String::isNotBlank).distinct()
        val matches = note.matchedTerms ?: terms.count { normalized.contains(it) }
        val last = lastSurfaced[note.id]
        if (matches == 0 || last != null && ordinal - last < note.minIntervalTurns.coerceAtLeast(1)) null
        else note to matches
    }.sortedWith(compareByDescending<Pair<MemoryInjectionNote, Int>> { it.second }
        .thenByDescending { it.first.important }.thenBy { it.first.id })
    fun fits(next: OrbisMemorySelected): Boolean {
        val trial = selected + next
        val trialHitCost = estimateCompactionTextTokens(renderMemoryHits(trial.filter { it.kind != "pinned" }))
        // Include the actual host envelope/IDs for the 2000 total ceiling.
        return trialHitCost <= hitsBudget && estimateCompactionTextTokens(renderOrbisMemory(trial)) <= totalBudget
    }
    for ((note, matches) in hits) {
        val original = note.body?.takeIf { it.isNotBlank() && it.codePointCount(0, it.length) <= 300 }
        val useOriginal = original != null && originals < originalLimit && (note.important || matches >= 2)
        val preferred = if (useOriginal) OrbisMemorySelected(note.id, original!!, note.revision, "original") else null
        val summary = note.summary.takeIf { it.isNotBlank() && summaries < summaryLimit }
            ?.let { OrbisMemorySelected(note.id, it, note.revision, "summary") }
        val entry = preferred?.takeIf(::fits) ?: summary?.takeIf(::fits) ?: continue
        selected += entry
        if (entry.kind == "original") originals++ else summaries++
    }
    return OrbisMemorySelection(selected)
}

private fun renderMemoryEntry(entry: OrbisMemorySelected): String = buildJsonObject {
    entry.desire?.let { put("desire",it) }
    put("id", entry.sourceNoteId ?: entry.id); put("kind", entry.kind); put("text", entry.text)
    entry.sourceAssistantId?.let { put("source_assistant_id", it) }
    entry.sourceAssistantName?.let { put("source_assistant_name", it) }
    if (entry.kind == "compaction_excerpt") {
        put("source", "压缩摘要片段")
        put("event_id", entry.sourceEventId); put("revision", entry.revision)
        entry.sourceCreatedAt?.let { put("saved_at", java.time.Instant.ofEpochMilli(it).toString()) }
    }
}.toString()

// Canonicalize at rendering too, so saved selections from earlier versions remain stable.
internal fun renderOrbisMemory(entries: List<OrbisMemorySelected>, address: HostUserAddress = HostUserAddress()): String =
    listOf(OrbisMemoryBudget.renderPinned(entries.filter { it.kind == "pinned" }.sortedBy { it.id }.map { it.text }),
        renderMemoryHits(entries.filter { it.kind != "pinned" }, address)).filter(String::isNotEmpty).joinToString("\n")

private fun renderMemoryHits(entries: List<OrbisMemorySelected>, address: HostUserAddress = HostUserAddress()): String = if (entries.isEmpty()) "" else
    "[本机历史资料；可能不完整或已过时]\n" +
        entries.joinToString("\n", transform = ::renderMemoryEntry)

/** Explicit human mode changes may narrow a frozen selection, never rescore or add fresh notes. */
internal fun limitFrozenMemory(selection: OrbisMemorySelection, mode: OrbisMemoryMode): OrbisMemorySelection {
    if (mode == OrbisMemoryMode.LIGHT) return OrbisMemorySelection()
    val pins = selection.entries.filter { it.kind == "pinned" }.distinctBy { it.id }
    if (!OrbisMemoryBudget.pinsFit(pins.map { it.text })) return OrbisMemorySelection()
    val entries = pins.toMutableList()
    var summaries = 0
    var originals = 0
    val independent = mode == OrbisMemoryMode.INDEPENDENT
    for (entry in selection.entries.filter { it.kind != "pinned" }.distinctBy { it.id }) {
        if (entry.kind in setOf("summary", "compaction_excerpt") && summaries >= if (independent) 5 else 3) continue
        if (entry.kind == "original" && originals >= if (independent) 3 else 1) continue
        val trial = entries + entry
        if (independent) {
            if (estimateCompactionTextTokens(renderOrbisMemory(trial)) > 2000) continue
        } else if (estimateCompactionTextTokens(renderMemoryHits(trial.filter { it.kind != "pinned" })) > 900) continue
        entries += entry
        if (entry.kind in setOf("summary", "compaction_excerpt")) summaries++ else if (entry.kind == "original") originals++
    }
    return OrbisMemorySelection(entries)
}

/** Replace only our host-owned text, including a compact tool's request-only output. */
private fun removeMemoryProjection(messages: List<UIMessage>): List<UIMessage> {
    fun cleanParts(parts: List<UIMessagePart>): List<UIMessagePart> = parts.mapNotNull { part ->
        if (part is UIMessagePart.Text &&
            (part.metadata?.get(LOCAL_MEMORY_PROJECTION) as? JsonPrimitive)?.booleanOrNull == true &&
            (part.metadata?.get("source") as? JsonPrimitive)?.contentOrNull == "orbis_local_memory" &&
            (part.metadata?.get("human_authored") as? JsonPrimitive)?.booleanOrNull == false &&
            (part.metadata?.get("instruction_authority") as? JsonPrimitive)?.contentOrNull == "none") null
        else if (part is UIMessagePart.Tool) part.copy(output = cleanParts(part.output))
        else part
    }
    return messages.mapNotNull { message ->
        val parts = cleanParts(message.parts)
        if (parts == message.parts) message
        else if (message.role == MessageRole.SYSTEM && parts.isEmpty()) null
        else message.copy(parts = parts)
    }
}

private fun memoryProjectionPart(text: String, pinned: Boolean = false) = UIMessagePart.Text(text, buildJsonObject {
    put(LOCAL_MEMORY_PROJECTION, true); put("source", "orbis_local_memory")
    if (pinned) put("memory_layer", "pinned")
    put("human_authored", false); put("instruction_authority", "none"); put("request_only", true)
})

private fun UIMessage.isRequestOnlyHostDataSystem(): Boolean = role == MessageRole.SYSTEM &&
    isSynthetic && parts.isNotEmpty() && parts.all { part ->
        part is UIMessagePart.Text && part.metadata?.let { tag ->
            (tag["human_authored"] as? JsonPrimitive)?.booleanOrNull == false &&
                (tag["instruction_authority"] as? JsonPrimitive)?.contentOrNull == "none" &&
                (tag["request_only"] as? JsonPrimitive)?.booleanOrNull == true
        } == true
    }

/** Pins stay in the stable prefix; changing recall belongs to this wake's existing input tail.
 * Only request copies change. Never create another human wake or split a tool call/result pair.
 */
internal fun projectOrbisMemory(messages: List<UIMessage>, selection: OrbisMemorySelection, address: HostUserAddress = HostUserAddress()): List<UIMessage> {
    val clean = removeMemoryProjection(messages)
    if (selection.entries.isEmpty()) return clean
    val pins = selection.entries.filter { it.kind == "pinned" }
    val pinned = if (pins.isEmpty()) clean else {
        val part = memoryProjectionPart(renderOrbisMemory(pins, address), pinned = true)
        // Attach pinned memory only to a leading (prefix) genuine SYSTEM message, never to a
        // trailing/mid-conversation SYSTEM message (e.g. compaction reminder) or a request-only
        // host-data SYSTEM frame whose `orbis_host_data_v1` identity must stay intact.
        val firstNonSystem = clean.indexOfFirst { it.role != MessageRole.SYSTEM }.let { if (it < 0) clean.size else it }
        val index = (0 until firstNonSystem).firstOrNull { i -> !clean[i].isRequestOnlyHostDataSystem() } ?: -1
        if (index >= 0) clean.mapIndexed { i, message ->
            if (i == index) message.copy(parts = message.parts + part) else message
        } else listOf(UIMessage.system("").copy(isSynthetic = true, parts = listOf(part))) + clean
    }
    val hits = selection.entries.filter { it.kind != "pinned" }
    if (hits.isEmpty()) return pinned
    val part = memoryProjectionPart(renderMemoryHits(hits, address))
    val userIndex = pinned.indexOfLast { it.role == MessageRole.USER }
    if (userIndex >= 0) return pinned.mapIndexed { index, message ->
        if (index == userIndex) message.copy(parts = message.parts + part) else message
    }
    // Compaction may have kept no user turn. Use the completed result as the data carrier.
    for (index in pinned.indices.reversed()) {
        val message = pinned[index]
        if (message.role != MessageRole.ASSISTANT) continue
        val toolIndex = message.parts.indexOfLast { it is UIMessagePart.Tool && it.isExecuted }
        if (toolIndex < 0) continue
        return pinned.mapIndexed { i, original ->
            if (i != index) original else original.copy(parts = original.parts.mapIndexed { j, originalPart ->
                if (j != toolIndex) originalPart else {
                    val tool = originalPart as UIMessagePart.Tool
                    tool.copy(output = tool.output + part)
                }
            })
        }
    }
    return pinned
}

/** Run on original history, before templates, source markers, compaction or injected notes. */
internal fun latestMemoryHuman(messages: List<UIMessage>): UIMessage? = messages.lastOrNull { message ->
    message.role == MessageRole.USER && !message.isSynthetic && message.orbisEvent == null &&
        message.orbisVoiceCallKind in setOf(null, "turn") && message.getTools().isEmpty() &&
        message.parts.none { (it.metadata?.get("human_authored") as? JsonPrimitive)?.booleanOrNull == false }
}
