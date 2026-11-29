package me.rerere.rikkahub.data.orbis.text

import org.junit.Assert.*
import org.junit.Test

class ExactTextEditTest {
    private fun rejects(code: String, body: String, old: String, new: String) {
        assertEquals(code, assertThrows(IllegalArgumentException::class.java) { replaceUniqueText(body, old, new) }.message)
    }
    @Test fun changesOneCharacterAndPreservesUnicodeWhitespaceAndLineEndings() {
        assertEquals("🌙第一句。\r\n  月色很美。\n末尾 ", replaceUniqueText("🌙第一句。\r\n  月色很莓。\n末尾 ", "莓", "美"))
    }
    @Test fun deletionAndInsertionUseANonemptyAnchor() {
        assertEquals("前后", replaceUniqueText("前中后", "中", ""))
        assertEquals("前中后", replaceUniqueText("前后", "前", "前中"))
    }
    @Test fun literalMetacharactersAreNotPatterns() {
        assertEquals("keep done keep", replaceUniqueText("keep .*[$] keep", ".*[$]", "done"))
    }
    @Test fun repeatedAndOverlappingMatchesRequireMoreContext() {
        rejects("text_edit_ambiguous", "月亮和月亮", "月亮", "太阳")
        rejects("text_edit_ambiguous", "aaa", "aa", "b")
        assertEquals("月亮和太阳", replaceUniqueText("月亮和月亮", "和月亮", "和太阳"))
    }
    @Test fun missingEmptyAndNoopAreExplicitlyRejected() {
        rejects("text_edit_not_found", "a b", "a  b", "x")
        rejects("text_edit_empty_match", "abc", "", "x")
        rejects("text_edit_no_change", "abc", "b", "b")
    }
    @Test fun limitsAreUtf8BytesAndBrokenEmojiAreRejected() {
        rejects("text_edit_too_large", "x", "x", "字".repeat(11000))
        rejects("text_edit_too_large", "x", "x", "a".repeat(32768))
        rejects("text_edit_invalid_unicode", "🌙", "\uD83C", "x")
        rejects("text_edit_invalid_unicode", "x", "x", "\uDF19")
    }
}
