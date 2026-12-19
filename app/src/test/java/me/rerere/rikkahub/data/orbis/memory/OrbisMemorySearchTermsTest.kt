package me.rerere.rikkahub.data.orbis.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisMemorySearchTermsTest {
    private fun sampleNote(
        body: String = "",
        summary: String = "",
        tags: List<String> = emptyList(),
        keywords: List<String> = emptyList(),
    ) = OrbisMemoryNote(
        id = "n1",
        assistantId = "00000000-0000-0000-0000-000000000001",
        body = body,
        summary = summary,
        state = "static",
        previousState = "static",
        tags = tags,
        keywords = keywords,
        important = false,
        minIntervalTurns = 0,
        createdAt = 1L,
        updatedAt = 1L,
        revision = 1,
        deleted = false,
        emotion = null,
    )

    @Test
    fun splitsWhitespaceTermsDeduplicatesCaseInsensitivelyAndCapsCount() {
        assertEquals(emptyList<String>(), splitOrbisMemorySearchTerms("   "))
        assertEquals(listOf("工作区"), splitOrbisMemorySearchTerms("  工作区  "))
        assertEquals(listOf("工作区", "权限", "dns"), splitOrbisMemorySearchTerms("工作区   权限  dns  DNS"))
        assertEquals(8, splitOrbisMemorySearchTerms("t1 t2 t3 t4 t5 t6 t7 t8 t9 t10").size)
    }

    @Test
    fun matchesAcrossBodySummaryTagsAndKeywordsWithAndSemantics() {
        val note = sampleNote(
            body = "今天在 Orbis 里测试了本地工作区和 DNS 刷新",
            summary = "工作区网络排错记录",
            tags = listOf("排错", "Linux"),
            keywords = listOf("resolv.conf"),
        )
        assertTrue(matchesAllOrbisMemoryTerms(note, splitOrbisMemorySearchTerms("工作区 resolv.conf")))
        assertTrue(matchesAllOrbisMemoryTerms(note, splitOrbisMemorySearchTerms("orbis linux 排错")))
        assertFalse(matchesAllOrbisMemoryTerms(note, splitOrbisMemorySearchTerms("工作区 星海")))
    }
}
