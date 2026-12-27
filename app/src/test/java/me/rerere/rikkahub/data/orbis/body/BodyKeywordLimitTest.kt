package me.rerere.rikkahub.data.orbis.body

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BodyKeywordLimitTest {

    private fun baseDefinition(keywords: List<String>, synonyms: List<String>) = BodyDefinition(
        triggerMode = "auto",
        dimensions = listOf(BodyDimension("energy", "活力", "session", 50.0, 0.0, 100.0, 10.0, 30.0)),
        rules = listOf(BodyRule("rest", mapOf("energy" to 5.0), keywords = keywords, synonyms = synonyms)),
    )

    @Test
    fun relaxedKeywordAndSynonymCapsAllowUpTo32And96() {
        val keywords = (1..BodyRules.MAX_RULE_KEYWORDS).map { "主词$it" }
        val synonyms = (1..BodyRules.MAX_RULE_SYNONYMS).map { "近义词$it" }
        val def = baseDefinition(keywords, synonyms)
        BodyRules.validate(def)

        val decision = BodyAutoTrigger.evaluate(
            definition = def,
            previous = BodyAutoState(),
            conversation = "chat-1",
            text = "今天试试近义词96能不能命中",
            now = 1_000L,
            running = true,
        )
        assertEquals(listOf("rest"), decision.events.map { it.event })
    }

    @Test
    fun exceedingRelaxedCapsStillFailsWithBodyKeywordLimit() {
        val tooManyKeywords = (1..(BodyRules.MAX_RULE_KEYWORDS + 1)).map { "主词$it" }
        try {
            BodyRules.validate(baseDefinition(tooManyKeywords, emptyList()))
            fail("Expected body_keyword_limit for 33 keywords")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message == "body_keyword_limit")
        }

        val tooManySynonyms = (1..(BodyRules.MAX_RULE_SYNONYMS + 1)).map { "近义词$it" }
        try {
            BodyRules.validate(baseDefinition(emptyList(), tooManySynonyms))
            fail("Expected body_keyword_limit for 97 synonyms")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message == "body_keyword_limit")
        }
    }
}
