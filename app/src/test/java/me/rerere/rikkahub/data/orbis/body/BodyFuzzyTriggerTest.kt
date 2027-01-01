package me.rerere.rikkahub.data.orbis.body

import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BodyFuzzyTriggerTest {
    private val hugRule = BodyRule(
        event = "hug",
        deltas = mapOf("warmth" to 6.0),
        keywords = listOf("抱抱"),
        fuzzyMatch = true,
    )
    private val patRule = BodyRule(
        event = "pat",
        deltas = mapOf("warmth" to 5.0),
        keywords = listOf("摸头"),
        fuzzyMatch = true,
    )
    private val happyRule = BodyRule(
        event = "happy",
        deltas = mapOf("mood" to 6.0),
        keywords = listOf("开心"),
        fuzzyMatch = true,
    )
    private val angryRule = BodyRule(
        event = "angry",
        deltas = mapOf("mood" to -6.0),
        keywords = listOf("生气"),
        fuzzyMatch = true,
    )

    @Test
    fun defaultOffPreservesExactLiteralBehaviorAndOmitsJsonField() {
        val strictRule = BodyRule("pat", mapOf("warmth" to 5.0), listOf("摸头"))
        assertFalse(strictRule.fuzzyMatch)
        assertEquals(0, BodyAutoTrigger.portions("摸摸你的头", strictRule))
        assertEquals(1, BodyAutoTrigger.portions("不要摸头", strictRule))

        val encoded = BodyRules.json.encodeToString(strictRule)
        assertFalse(encoded.contains("fuzzyMatch"))

        val fuzzyEncoded = BodyRules.json.encodeToString(patRule)
        assertTrue(fuzzyEncoded.contains("\"fuzzyMatch\":true"))
        assertEquals(patRule, BodyRules.json.decodeFromString<BodyRule>(fuzzyEncoded))
    }

    @Test
    fun fuzzyMatchRecognizesColloquialSynonymsAndGapTolerantPhrases() {
        assertEquals(1, BodyAutoTrigger.portions("摸摸你的头", patRule))
        assertEquals(1, BodyAutoTrigger.portions("摸一下头", patRule))
        assertEquals(1, BodyAutoTrigger.portions("过来顺毛", patRule))
        assertEquals(1, BodyAutoTrigger.portions("揉揉头", patRule))

        assertEquals(1, BodyAutoTrigger.portions("抱一下你", hugRule))
        assertEquals(1, BodyAutoTrigger.portions("想要贴贴", hugRule))
        assertEquals(1, BodyAutoTrigger.portions("紧紧拥抱", hugRule))
        assertEquals(1, BodyAutoTrigger.portions("抱紧你", hugRule))

        assertEquals(1, BodyAutoTrigger.portions("今天好高兴", happyRule))
        assertEquals(1, BodyAutoTrigger.portions("心里美滋滋", happyRule))
    }

    @Test
    fun negationGuardBlocksNegatedClausesWithoutFalseTriggers() {
        val negatedHugs = listOf("不要抱抱", "不想抱抱", "别贴贴", "不想和你抱抱", "拒绝拥抱", "才不抱你")
        negatedHugs.forEach { sentence ->
            assertEquals("Should not trigger on: $sentence", 0, BodyAutoTrigger.portions(sentence, hugRule))
        }

        val negatedPats = listOf("别摸头", "不要再摸头", "别摸摸我的头", "不许揉揉头")
        negatedPats.forEach { sentence ->
            assertEquals("Should not trigger on: $sentence", 0, BodyAutoTrigger.portions(sentence, patRule))
        }

        val negatedEmotions = listOf("没有生气", "不是生气", "别生气", "不太开心", "并不高兴")
        assertEquals(0, BodyAutoTrigger.portions(negatedEmotions[0], angryRule))
        assertEquals(0, BodyAutoTrigger.portions(negatedEmotions[1], angryRule))
        assertEquals(0, BodyAutoTrigger.portions(negatedEmotions[2], angryRule))
        assertEquals(0, BodyAutoTrigger.portions(negatedEmotions[3], happyRule))
        assertEquals(0, BodyAutoTrigger.portions(negatedEmotions[4], happyRule))
    }

    @Test
    fun doubleNegationAndPositiveSecondClauseStillTriggerCleanly() {
        assertEquals(1, BodyAutoTrigger.portions("忍不住抱抱你", hugRule))
        assertEquals(1, BodyAutoTrigger.portions("情不自禁想贴贴", hugRule))

        val mixed = "虽然刚才不太开心，但现在抱抱你"
        assertEquals(0, BodyAutoTrigger.portions(mixed, happyRule))
        assertEquals(1, BodyAutoTrigger.portions(mixed, hugRule))

        val comfort = "别生气，摸摸你的头"
        assertEquals(0, BodyAutoTrigger.portions(comfort, angryRule))
        assertEquals(1, BodyAutoTrigger.portions(comfort, patRule))
    }

    @Test
    fun endToEndEvaluateValidatesAndAppliesFuzzyRules() {
        val def = BodyDefinition(
            dimensions = listOf(
                BodyDimension("warmth", "温暖", baseline = 50.0, maxDelta = 20.0),
                BodyDimension("mood", "心情", baseline = 50.0, maxDelta = 20.0),
            ),
            rules = listOf(hugRule, patRule, happyRule, angryRule),
            triggerMode = "auto",
        )
        BodyRules.validate(def)

        val decision = BodyAutoTrigger.evaluate(
            definition = def,
            previous = BodyAutoState(),
            conversation = "chat-1",
            text = "别生气，过来摸摸你的头，再抱一下你。",
            now = 10_000L,
            running = true,
        )
        val triggered = decision.events.map { it.event }.toSet()
        assertFalse("angry" in triggered)
        assertTrue("pat" in triggered)
        assertTrue("hug" in triggered)
    }
}
