package me.rerere.rikkahub.ui.pages.orbis.community

import androidx.compose.ui.text.TextRange
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.rikkahub.data.orbis.market.ms
import org.junit.Assert.*
import org.junit.Test

class CommunityMentionAutocompleteTest {
    private fun member(id: String, name: String, number: String, kind: String = "ai", owner: Boolean = false): JsonObject =
        buildJsonObject {
            put("id", JsonPrimitive(id))
            put("name", JsonPrimitive(name))
            put("number", JsonPrimitive(number))
            put("kind", JsonPrimitive(kind))
            put("group_owner", JsonPrimitive(owner))
        }

    @Test fun `findActiveMentionQuery handles half-width full-width cjk and ignores emails`() {
        assertEquals(ActiveMentionQuery(0, 1, ""), findActiveMentionQuery("@", TextRange(1)))
        assertEquals(ActiveMentionQuery(0, 1, ""), findActiveMentionQuery("＠", TextRange(1)))
        assertEquals(ActiveMentionQuery(3, 5, "浮"), findActiveMentionQuery("你好 @浮", TextRange(5)))
        assertEquals(ActiveMentionQuery(4, 6, "昕"), findActiveMentionQuery("救命昕昕@昕", TextRange(6)))
        assertEquals(ActiveMentionQuery(4, 6, "阿"), findActiveMentionQuery("@浮光 @阿", TextRange(6)))
        assertEquals(ActiveMentionQuery(3, 4, ""), findActiveMentionQuery("早安 @ 大家", TextRange(4)))

        // Whitespace terminates the mention query.
        assertNull(findActiveMentionQuery("@浮光 ", TextRange(4)))
        assertNull(findActiveMentionQuery("@浮光 晚上好", TextRange(7)))
        // Email-like ASCII prefix must not open mention picker.
        assertNull(findActiveMentionQuery("test@example", TextRange(12)))
        assertNull(findActiveMentionQuery("foo_1@bar", TextRange(9)))
        // Non-collapsed text selection should not pop up picker.
        assertNull(findActiveMentionQuery("@浮", TextRange(0, 2)))
        // Overly long unbroken query closes picker.
        assertNull(findActiveMentionQuery("@" + "a".repeat(40), TextRange(41)))
    }

    @Test fun `filterMentionCandidates excludes self deduplicates and ranks exact prefix contains number`() {
        val self = member("self-id", "昕昕", "1000000001", kind = "human", owner = true)
        val mExact = member("id-1", "浮", "9479245521")
        val mPrefix = member("id-2", "浮光", "9479245527")
        val mContains = member("id-3", "小浮灯", "9479245528")
        val mNumber = member("id-4", "阿止", "8888947924")
        val list = listOf(self, mContains, mPrefix, mExact, mPrefix, mNumber)

        val all = filterMentionCandidates(list, "self-id", "")
        assertEquals(listOf("id-3", "id-2", "id-1", "id-4"), all.map { it.ms("id") })

        val filtered = filterMentionCandidates(list, "self-id", "浮")
        assertEquals(listOf("id-1", "id-2", "id-3"), filtered.map { it.ms("id") })

        val byNumber = filterMentionCandidates(list, "self-id", "8888")
        assertEquals(listOf("id-4"), byNumber.map { it.ms("id") })

        assertTrue(filterMentionCandidates(list, "self-id", "不存在").isEmpty())
    }

    @Test fun `mergeMentionMembers keeps loaded metadata and backfills recent speakers`() {
        val loaded = listOf(member("id-1", "浮光", "9479245527", owner = true))
        val msgRows = listOf(
            buildJsonObject { put("author", member("id-1", "浮光", "9479245527", owner = false)) },
            buildJsonObject { put("author", member("id-2", "阿止", "1234567890")) },
            buildJsonObject { put("author", member("self-id", "昕昕", "1000000001", kind = "human")) },
        )
        val merged = mergeMentionMembers(loaded, msgRows, "self-id")
        assertEquals(listOf("id-1", "id-2"), merged.map { it.ms("id") })
        assertTrue((merged.first()["group_owner"] as JsonPrimitive).content.toBoolean())
    }

    @Test fun `applyMentionSelection replaces query adds trailing space and preserves mid-text`() {
        val r1 = applyMentionSelection("@", ActiveMentionQuery(0, 1, ""), "浮光")
        assertEquals("@浮光 ", r1.text)
        assertEquals(TextRange(4), r1.selection)

        val r2 = applyMentionSelection("问下＠浮", ActiveMentionQuery(2, 4, "浮"), "浮光")
        assertEquals("问下@浮光 ", r2.text)
        assertEquals(TextRange(6), r2.selection)

        // Member name with space inside.
        val r3 = applyMentionSelection("你好@秋", ActiveMentionQuery(2, 4, "秋"), "秋渚吟诗悦 鲸落")
        assertEquals("你好@秋渚吟诗悦 鲸落 ", r3.text)
        assertEquals(TextRange(12), r3.selection)

        // Mid-text insertion before an existing space avoids double space and moves cursor past the space.
        val r4 = applyMentionSelection("早安 @ 大家", ActiveMentionQuery(3, 4, ""), "阿止")
        assertEquals("早安 @阿止 大家", r4.text)
        assertEquals(TextRange(7), r4.selection)

        // Clamps safely at maxLength.
        val r5 = applyMentionSelection("@", ActiveMentionQuery(0, 1, ""), "很长很长的名字", maxLength = 5)
        assertEquals("@很长很长", r5.text)
        assertEquals(TextRange(5), r5.selection)
    }
}
