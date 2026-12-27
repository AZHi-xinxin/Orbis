package me.rerere.rikkahub.ui.pages.orbis.community

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CommunityInlineMarkdownTest {

    @Test
    fun parsesBoldItalicCodeAndStrikethroughCleanly() {
        val parsed = parseCommunityInlineMarkdown("这是 **加粗**、*斜体*、`code` 和 ~~删掉~~")
        assertEquals("这是 加粗、斜体、code 和 删掉", parsed.text)
        assertTrue(parsed.spanStyles.any { it.item.fontWeight == FontWeight.Bold && parsed.text.substring(it.start, it.end) == "加粗" })
        assertTrue(parsed.spanStyles.any { it.item.fontStyle == FontStyle.Italic && parsed.text.substring(it.start, it.end) == "斜体" })
        assertTrue(parsed.spanStyles.any { it.item.fontFamily == FontFamily.Monospace && parsed.text.substring(it.start, it.end) == "code" })
        assertTrue(parsed.spanStyles.any { it.item.textDecoration == TextDecoration.LineThrough && parsed.text.substring(it.start, it.end) == "删掉" })
    }

    @Test
    fun leavesUnmatchedDelimitersAndArithmeticLiteral() {
        val math = parseCommunityInlineMarkdown("算式 2 * 3 * 4 = 24")
        assertEquals("算式 2 * 3 * 4 = 24", math.text)
        assertTrue(math.spanStyles.isEmpty())

        val unmatched = parseCommunityInlineMarkdown("未闭合 **开头\n第二行**")
        assertEquals("未闭合 **开头\n第二行**", unmatched.text)
        assertTrue(unmatched.spanStyles.isEmpty())

        val html = parseCommunityInlineMarkdown("<script>alert(1)</script> **安全**")
        assertEquals("<script>alert(1)</script> 安全", html.text)
    }
}
