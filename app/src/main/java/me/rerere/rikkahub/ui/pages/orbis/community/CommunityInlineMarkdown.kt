package me.rerere.rikkahub.ui.pages.orbis.community

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration

/**
 * Lightweight, strictly inline Markdown renderer for community chat bubbles.
 * Supports only `code`, **bold**, *italic*, and ~~strikethrough~~ on the same line.
 * Never interprets HTML, images, links, or block layouts; unmatched delimiters remain literal text.
 */
internal fun parseCommunityInlineMarkdown(
    text: String,
    codeBackground: Color = Color(0x14000000),
    codeColor: Color = Color.Unspecified,
): AnnotatedString {
    if (text.isEmpty()) return AnnotatedString("")
    if ('*' !in text && '`' !in text && '~' !in text) return AnnotatedString(text)
    return buildAnnotatedString {
        var i = 0
        val n = text.length
        while (i < n) {
            val ch = text[i]
            // 1. Inline code: `...` (no nesting, same line only)
            if (ch == '`') {
                val end = findClosingOnSameLine(text, i + 1, "`")
                if (end != null && end > i + 1) {
                    val inner = text.substring(i + 1, end)
                    pushStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            background = codeBackground,
                            color = codeColor,
                        )
                    )
                    append(inner)
                    pop()
                    i = end + 1
                    continue
                }
            }
            // 2. Bold: **...** (non-empty, same line, edge chars non-whitespace)
            if (ch == '*' && i + 1 < n && text[i + 1] == '*') {
                val end = findClosingOnSameLine(text, i + 2, "**")
                if (end != null && end > i + 2) {
                    val inner = text.substring(i + 2, end)
                    if (!inner.first().isWhitespace() && !inner.last().isWhitespace()) {
                        pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                        append(parseCommunityInlineMarkdown(inner, codeBackground, codeColor))
                        pop()
                        i = end + 2
                        continue
                    }
                }
            }
            // 3. Strikethrough: ~~...~~ (non-empty, same line, edge chars non-whitespace)
            if (ch == '~' && i + 1 < n && text[i + 1] == '~') {
                val end = findClosingOnSameLine(text, i + 2, "~~")
                if (end != null && end > i + 2) {
                    val inner = text.substring(i + 2, end)
                    if (!inner.first().isWhitespace() && !inner.last().isWhitespace()) {
                        pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough))
                        append(parseCommunityInlineMarkdown(inner, codeBackground, codeColor))
                        pop()
                        i = end + 2
                        continue
                    }
                }
            }
            // 4. Italic: *...* (non-empty, same line, not part of **, edge chars non-whitespace so `2 * 3 * 4` stays literal)
            if (ch == '*' && (i + 1 >= n || text[i + 1] != '*')) {
                val end = findSingleAsteriskClosingOnSameLine(text, i + 1)
                if (end != null && end > i + 1) {
                    val inner = text.substring(i + 1, end)
                    if (!inner.first().isWhitespace() && !inner.last().isWhitespace()) {
                        pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                        append(parseCommunityInlineMarkdown(inner, codeBackground, codeColor))
                        pop()
                        i = end + 1
                        continue
                    }
                }
            }
            append(ch)
            i++
        }
    }
}

private fun findClosingOnSameLine(text: String, fromIndex: Int, delimiter: String): Int? {
    val lineEnd = text.indexOf('\n', fromIndex).let { if (it < 0) text.length else it }
    val found = text.indexOf(delimiter, fromIndex)
    return if (found in fromIndex until lineEnd) found else null
}

private fun findSingleAsteriskClosingOnSameLine(text: String, fromIndex: Int): Int? {
    val lineEnd = text.indexOf('\n', fromIndex).let { if (it < 0) text.length else it }
    var idx = fromIndex
    while (idx < lineEnd) {
        if (text[idx] == '*') {
            val prevIsStar = idx > fromIndex && text[idx - 1] == '*'
            val nextIsStar = idx + 1 < lineEnd && text[idx + 1] == '*'
            if (!prevIsStar && !nextIsStar) return idx
        }
        idx++
    }
    return null
}
