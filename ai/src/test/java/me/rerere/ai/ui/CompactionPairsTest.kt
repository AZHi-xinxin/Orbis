package me.rerere.ai.ui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import kotlin.time.Instant

class CompactionPairsTest {
    private val pairs = listOf(CompactionPair("想法\n\"A\"😀", " 完整摘要一\n第二行 "), CompactionPair("", "完整摘要二"))
    private fun message(values: List<CompactionPair> = pairs): UIMessage = UIMessage.assistant("").copy(
        parts = buildCompactionPairParts(values, buildJsonObject { put("custom_origin", "fixture") }, Instant.fromEpochMilliseconds(123)),
    )
    private fun sha(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun changedMetadata(source: UIMessage, index: Int, key: String, value: JsonPrimitive?): UIMessage = source.copy(
        parts = source.parts.mapIndexed { i, part ->
            if (i != index) part else {
                val map = part.metadata.orEmpty().toMutableMap().apply { if (value == null) remove(key) else put(key, value) }
                when (part) {
                    is UIMessagePart.Text -> part.copy(metadata = JsonObject(map))
                    is UIMessagePart.Reasoning -> part.copy(metadata = JsonObject(map))
                    else -> error("fixture")
                }
            }
        },
    )

    @Test fun completeGroupsRoundTripEmptyThoughtAndPreserveAllAuthoredText() {
        val source = message()
        assertEquals(pairs, source.compactionPairs())
        assertEquals(4, source.parts.size)
        assertEquals("", (source.parts[2] as UIMessagePart.Reasoning).reasoning)
        assertEquals("\n${pairs[0].summary}\n\n${pairs[1].summary}", source.toText())
        assertTrue(source.parts.all { it.metadata!!["custom_origin"] == JsonPrimitive("fixture") })
        val encoded = Json { encodeDefaults = true }.encodeToString(UIMessage.serializer(), source)
        val restored = Json.decodeFromString(UIMessage.serializer(), encoded)
        assertEquals(pairs, restored.compactionPairs())
    }

    @Test fun materialHashIncludesThoughtSummaryOrderAndExactUnicodeBytes() {
        val canonical = "[{\"thought\":\"one\",\"summary\":\"two\"},{\"thought\":\"\",\"summary\":\"three\"}]"
        val small = listOf(CompactionPair("one", "two"), CompactionPair("", "three"))
        assertEquals(sha(canonical), compactionPairMaterialHash(small))
        assertNotEquals(compactionPairMaterialHash(small), compactionPairMaterialHash(small.reversed()))
        assertNotEquals(compactionPairMaterialHash(small), compactionPairMaterialHash(small.map { it.copy(thought = it.thought + " ") }))
        val source = message()
        assertTrue(source.parts.all { it.metadata!!["summary_sha256"] == JsonPrimitive(sha(source.toText())) })
        assertTrue(source.parts.all { it.metadata!![COMPACTION_PAIR_MATERIAL_SHA256] == JsonPrimitive(compactionPairMaterialHash(pairs)) })
    }

    @Test fun everyPartMustMatchVersionSourceIndexCountSectionAndBothHashes() {
        val source = message()
        val changes = mapOf(
            COMPACTION_PAIRS_MARKER to JsonPrimitive(2),
            COMPACTION_PAIR_INDEX to JsonPrimitive(9),
            COMPACTION_PAIR_COUNT to JsonPrimitive("2"),
            COMPACTION_PAIR_SECTION to JsonPrimitive("other"),
            COMPACTION_PAIR_MATERIAL_SHA256 to JsonPrimitive("bad"),
            "summary_sha256" to JsonPrimitive("bad"),
            "summary_source" to JsonPrimitive("current_response"),
            "orbis_compaction_summary" to JsonPrimitive(false),
        )
        source.parts.indices.forEach { index -> changes.forEach { (key, value) ->
            assertNull("$index/$key", changedMetadata(source, index, key, value).compactionPairs())
            assertNull("missing:$index/$key", changedMetadata(source, index, key, null).compactionPairs())
        } }
        assertEquals(pairs, source.compactionPairs())
    }

    @Test fun alteredBodiesCannotKeepOldMaterialIdentity() {
        val source = message()
        val thought = source.parts[0] as UIMessagePart.Reasoning
        val summary = source.parts[1] as UIMessagePart.Text
        assertNull(source.copy(parts = listOf(thought.copy(reasoning = "different")) + source.parts.drop(1)).compactionPairs())
        assertNull(source.copy(parts = listOf(thought, summary.copy(text = summary.text + "x")) + source.parts.drop(2)).compactionPairs())
        assertNull(source.copy(parts = source.parts.drop(2) + source.parts.take(2)).compactionPairs())
        val edited = source.copy(parts = listOf(thought, summary.copy(text = "human edit")) + source.parts.drop(2))
        assertTrue(edited.hasCompactionPairMarker())
        assertTrue(edited.parts[0].isAuthoredCompactionThought())
        assertFalse(UIMessagePart.Reasoning("native provider thought").isAuthoredCompactionThought())
        assertEquals(listOf("human edit", pairs.last().summary), edited.parts.filterNot { it.isAuthoredCompactionThought() }
            .filterIsInstance<UIMessagePart.Text>().map { it.text })
    }

    @Test fun ordinaryNativeReasoningToolsPartialAndWrongRolesAreNotPairs() {
        val source = message()
        assertNull(UIMessage.assistant("ordinary").copy(parts = listOf(UIMessagePart.Reasoning("native"), UIMessagePart.Text("ordinary"))).compactionPairs())
        assertNull(source.copy(role = MessageRole.USER).compactionPairs())
        assertNull(source.copy(parts = source.parts.dropLast(1)).compactionPairs())
        assertNull(source.copy(parts = source.parts + UIMessagePart.Tool("id", "compact", "{}")).compactionPairs())
        assertNull(source.copy(parts = listOf(source.parts[1], source.parts[0]) + source.parts.drop(2)).compactionPairs())
        assertNull(source.copy(parts = emptyList()).compactionPairs())
    }

    @Test fun builderRequiresOnlyNonemptyGroupsAndNonblankSummaries() {
        assertTrue(runCatching { message(emptyList()) }.isFailure)
        assertTrue(runCatching { message(listOf(CompactionPair("anything", " \n"))) }.isFailure)
        val free = CompactionPair("", "正文".repeat(50_000))
        assertEquals(listOf(free), message(listOf(free)).compactionPairs())
    }
}
