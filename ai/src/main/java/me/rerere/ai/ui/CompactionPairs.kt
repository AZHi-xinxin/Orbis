package me.rerere.ai.ui

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import java.security.MessageDigest
import kotlin.time.Instant

const val COMPACTION_PAIRS_MARKER = "orbis_compaction_pairs"
const val COMPACTION_PAIR_INDEX = "orbis_compaction_pair_index"
const val COMPACTION_PAIR_COUNT = "orbis_compaction_pair_count"
const val COMPACTION_PAIR_SECTION = "orbis_compaction_pair_section"
const val COMPACTION_PAIR_MATERIAL_SHA256 = "orbis_compaction_material_sha256"

/** Authored compact arguments, distinct from a provider's original reasoning. */
data class CompactionPair(val thought: String, val summary: String)

/** Source recognition for disposable human/fallback views, even after a summary body is edited.
 * This does not validate the complete material for native field projection; use compactionPairs.
 */
fun UIMessagePart.isAuthoredCompactionThought(): Boolean = this is UIMessagePart.Reasoning &&
    metadata?.get("orbis_compaction_summary") == JsonPrimitive(true) &&
    metadata?.get("summary_source") == JsonPrimitive("explicit_segments") &&
    metadata?.get(COMPACTION_PAIRS_MARKER) == JsonPrimitive(1) &&
    metadata?.get(COMPACTION_PAIR_SECTION) == JsonPrimitive("thought")

fun UIMessage.hasCompactionPairMarker(): Boolean = role == MessageRole.ASSISTANT && parts.any {
    it.metadata?.get("orbis_compaction_summary") == JsonPrimitive(true) &&
        it.metadata?.get("summary_source") == JsonPrimitive("explicit_segments") &&
        it.metadata?.get(COMPACTION_PAIRS_MARKER) == JsonPrimitive(1)
}

private fun pairSha256(text: String): String = MessageDigest.getInstance("SHA-256")
    .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

/** Field order and UTF-8 encoding are part of this versioned local material contract. */
fun compactionPairMaterialHash(pairs: List<CompactionPair>): String = pairSha256(
    JsonArray(pairs.map { pair -> buildJsonObject {
        put("thought", pair.thought)
        put("summary", pair.summary)
    } }).toString(),
)

fun buildCompactionPairParts(
    pairs: List<CompactionPair>,
    baseMetadata: JsonObject,
    createdAt: Instant,
): List<UIMessagePart> {
    require(pairs.isNotEmpty() && pairs.all { it.summary.isNotBlank() }) { "compaction_pairs_invalid" }
    val materialHash = compactionPairMaterialHash(pairs)
    // UIMessage.toText keeps a separator for each non-Text part. Preserve its existing hash
    // semantics; the separate material hash includes every thought, summary and boundary.
    val summaryHash = pairSha256(pairs.flatMap { listOf("", it.summary) }.joinToString("\n"))
    fun metadata(index: Int, section: String) = buildJsonObject {
        baseMetadata.forEach { (key, value) -> put(key, value) }
        put("orbis_compaction_summary", true)
        put("summary_source", "explicit_segments")
        put("summary_sha256", summaryHash)
        put(COMPACTION_PAIRS_MARKER, 1)
        put(COMPACTION_PAIR_INDEX, index)
        put(COMPACTION_PAIR_COUNT, pairs.size)
        put(COMPACTION_PAIR_SECTION, section)
        put(COMPACTION_PAIR_MATERIAL_SHA256, materialHash)
    }
    return pairs.flatMapIndexed { index, pair -> listOf(
        UIMessagePart.Reasoning(pair.thought, createdAt = createdAt, finishedAt = createdAt,
            metadata = metadata(index, "thought")),
        UIMessagePart.Text(pair.summary, metadata(index, "summary")),
    ) }
}

/** Recognize only complete host-authored groups. Ordinary reasoning/tool history is untouched. */
fun UIMessage.compactionPairs(): List<CompactionPair>? {
    if (role != MessageRole.ASSISTANT || parts.isEmpty() || parts.size % 2 != 0) return null
    val count = parts.size / 2
    val pairs = ArrayList<CompactionPair>(count)
    for (index in 0 until count) {
        val thought = parts[index * 2] as? UIMessagePart.Reasoning ?: return null
        val summary = parts[index * 2 + 1] as? UIMessagePart.Text ?: return null
        if (summary.text.isBlank()) return null
        for ((part, section) in listOf(thought to "thought", summary to "summary")) {
            val metadata = part.metadata ?: return null
            if (metadata["orbis_compaction_summary"] != JsonPrimitive(true) ||
                metadata["summary_source"] != JsonPrimitive("explicit_segments") ||
                metadata[COMPACTION_PAIRS_MARKER] != JsonPrimitive(1) ||
                metadata[COMPACTION_PAIR_INDEX] != JsonPrimitive(index) ||
                metadata[COMPACTION_PAIR_COUNT] != JsonPrimitive(count) ||
                metadata[COMPACTION_PAIR_SECTION] != JsonPrimitive(section)) return null
        }
        pairs += CompactionPair(thought.reasoning, summary.text)
    }
    val materialHash = JsonPrimitive(compactionPairMaterialHash(pairs))
    val summaryHash = JsonPrimitive(pairSha256(pairs.flatMap { listOf("", it.summary) }.joinToString("\n")))
    if (parts.any { it.metadata?.get(COMPACTION_PAIR_MATERIAL_SHA256) != materialHash ||
            it.metadata?.get("summary_sha256") != summaryHash }) return null
    return pairs
}
