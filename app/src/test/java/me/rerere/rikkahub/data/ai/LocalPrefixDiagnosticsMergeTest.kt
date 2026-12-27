package me.rerere.rikkahub.data.ai

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.providers.openai.PrefixObservation
import me.rerere.ai.provider.providers.openai.PrefixUsageSnapshot
import org.junit.Assert.*
import org.junit.Test

class LocalPrefixDiagnosticsMergeTest {
    private fun observation(slot:String,seq:Int)=PrefixObservation(slot,seq,1,"gpt",true,true,true,1,20,null,null,2,40)
    @Test fun `late usage replaces only same slot and sequence and keeps parallel requests`() {
        val first=observation("a",1);val second=observation("a",2);val other=observation("b",1)
        val lines=listOf(first,second,other).map { Json.encodeToString(it) }
        val used=first.copy(phase="usage",promptTokens=100,cachedTokens=90)
        val merged=mergePrefixDiagnosticLines(lines,used).map { Json.decodeFromString<PrefixObservation>(it) }
        assertEquals(3,merged.size);assertTrue(merged.contains(second));assertTrue(merged.contains(other));assertTrue(merged.contains(used));assertFalse(merged.contains(first))
    }
    @Test fun `bounded journal tolerates old and malformed entries without leaking request content`() {
        val values=(1..130).map { Json.encodeToString(observation("a",it)) }
        assertEquals(120,mergePrefixDiagnosticLines(values,observation("a",131)).size)
        assertEquals(2,mergePrefixDiagnosticLines(listOf("legacy malformed"),observation("b",1)).size)
    }
    @Test fun `rich numeric evidence stays exportable and preserves the most recent request`() {
        val snapshot=PrefixUsageSnapshot(mapOf("prompt_tokens" to 60000,"completion_tokens" to 500,
            "total_tokens" to 60500,"cached_tokens" to 20,"prompt_cache_hit_tokens" to 20,
            "prompt_cache_miss_tokens" to 59980,"input_tokens" to 20,"output_tokens" to 500,
            "cache_read_input_tokens" to 59000,"cache_creation_input_tokens" to 980,
            "prompt_tokens_details.cached_tokens" to 20),"prompt_tokens_details.cached_tokens")
        var lines=emptyList<String>()
        for(seq in 1..150) lines=mergePrefixDiagnosticLines(lines,
            observation("a",seq).copy(usageSnapshots=List(8) { snapshot }))
        assertTrue(lines.size < 120)
        assertTrue(lines.joinToString("\n",postfix="\n").toByteArray().size < 256*1024)
        assertEquals(150,Json.decodeFromString<PrefixObservation>(lines.last()).sequence)
        assertEquals(List(8) { snapshot },Json.decodeFromString<PrefixObservation>(lines.last()).usageSnapshots)
    }
    @Test fun `chatgpt plan section bytes and cache write snapshots round-trip cleanly`() {
        val req = observation("plan", 1).copy(
            protocol = "chatgpt_plan_responses",
            instructionsBytes = 12000,
            toolsBytes = 8400,
            historyBytes = 3200,
            tailBytes = 640,
        )
        val usage = req.copy(
            phase = "usage",
            promptTokens = 19626,
            completionTokens = 5,
            cachedTokens = 0,
            usageSnapshots = listOf(
                PrefixUsageSnapshot(
                    fields = mapOf(
                        "input_tokens" to 19626,
                        "output_tokens" to 5,
                        "input_tokens_details.cached_tokens" to 0,
                        "input_tokens_details.cache_write_tokens" to 19000,
                    ),
                    cachedTokensSource = "input_tokens_details.cached_tokens",
                ),
            ),
        )
        val merged = mergePrefixDiagnosticLines(listOf(Json.encodeToString(req)), usage)
            .map { Json.decodeFromString<PrefixObservation>(it) }
        assertEquals(1, merged.size)
        val saved = merged.single()
        assertEquals("chatgpt_plan_responses", saved.protocol)
        assertEquals("usage", saved.phase)
        assertEquals(12000, saved.instructionsBytes)
        assertEquals(8400, saved.toolsBytes)
        assertEquals(3200, saved.historyBytes)
        assertEquals(640, saved.tailBytes)
        assertEquals(19000, saved.usageSnapshots.single().fields["input_tokens_details.cache_write_tokens"])
    }
}
