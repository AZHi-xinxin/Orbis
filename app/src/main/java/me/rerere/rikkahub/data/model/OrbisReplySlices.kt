package me.rerere.rikkahub.data.model

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

/** A presentation-only, half-open range into the unchanged original reply. */
data class OrbisReplySlice(val start: Int, val endExclusive: Int, val action: Boolean = false)

/**
 * Split top-level Markdown blocks, never sentences or soft line breaks. Whitespace belongs to
 * the preceding block (leading whitespace to the first), so joining the ranges is lossless.
 * This does not create messages, change model context, infer semantics or rewrite Markdown.
 *
 * Only complete balanced user-selected delimiters in ordinary paragraphs are eligible for
 * action styling. Complete emphasis may live inside an action or wrap only that action; slice
 * boundaries never cut an emphasis span. Other Markdown constructs take precedence.
 * Ambiguous/unfinished input stays visible.
 * A parser belongs to this invocation: streaming/concurrent conversations do not share its state.
 */
fun splitOrbisReply(content: String, settings: OrbisChatFlowSettings): List<OrbisReplySlice> {
    val original = listOf(OrbisReplySlice(0, content.length))
    if (!settings.enabled || content.isBlank()) return original

    // Reference definitions may live in another block. Rendering pieces independently would
    // break their resolution. The renderer also preprocesses LaTeX delimiters before Markdown;
    // keep those messages together, including unfinished streaming formulas.
    if (hasDocumentLatexDelimiters(content)) return original
    val normalized = normalizeCrlfForParsing(content)
    val parseContent = normalized.text
    val tree = try {
        MarkdownParser(GFMFlavourDescriptor(makeHttpsAutoLinks = true, useSafeLinks = true))
            .buildMarkdownTreeFromString(parseContent)
    } catch (_: RuntimeException) {
        return original
    }
    if (containsLinkDefinition(tree)) return original

    val blocks = tree.children.filterNot {
        it.type == MarkdownTokenTypes.EOL || it.type == MarkdownTokenTypes.WHITE_SPACE ||
            it.startOffset == it.endOffset
    }
    if (blocks.isEmpty()) return original
    val segments = groupTopLevelBlocksWithDetails(parseContent, blocks) ?: return original
    val normResult = ArrayList<OrbisReplySlice>()
    segments.forEachIndexed { index, segment ->
        val start = if (index == 0) 0 else segment.startOffset
        val end = segments.getOrNull(index + 1)?.startOffset ?: parseContent.length
        when (segment) {
            is TopLevelSegment.ProtectedDetails -> normResult += OrbisReplySlice(start, end)
            is TopLevelSegment.Markdown -> {
                val block = segment.node
                if (block.type != MarkdownElementTypes.PARAGRAPH || !settings.distinguishActions ||
                    settings.markers.isEmpty()
                ) {
                    normResult += OrbisReplySlice(start, end)
                } else {
                    appendParagraphSlices(parseContent, block, start, end, settings.markers, normResult)
                }
            }
        }
    }
    if (normResult.isEmpty()) return original
    return if (normalized.isIdentity) normResult else normResult.map { slice ->
        OrbisReplySlice(
            start = normalized.toOriginalOffset(slice.start),
            endExclusive = normalized.toOriginalOffset(slice.endExclusive),
            action = slice.action,
        )
    }
}

private class NormalizedContent(
    val text: String,
    private val map: IntArray?,
) {
    val isIdentity: Boolean get() = map == null
    fun toOriginalOffset(offset: Int): Int = map?.get(offset) ?: offset
}

private fun normalizeCrlfForParsing(content: String): NormalizedContent {
    if ('\r' !in content) return NormalizedContent(content, null)
    val builder = StringBuilder(content.length)
    val map = IntArray(content.length + 1)
    var out = 0
    var i = 0
    while (i < content.length) {
        map[out] = i
        if (content[i] == '\r' && i + 1 < content.length && content[i + 1] == '\n') {
            builder.append('\n')
            i += 2
        } else {
            builder.append(content[i])
            i += 1
        }
        out++
    }
    map[out] = content.length
    return NormalizedContent(builder.toString(), map)
}

private sealed interface TopLevelSegment {
    val startOffset: Int
    val endOffset: Int

    data class Markdown(val node: ASTNode) : TopLevelSegment {
        override val startOffset: Int get() = node.startOffset
        override val endOffset: Int get() = node.endOffset
    }

    data class ProtectedDetails(override val startOffset: Int, override val endOffset: Int) : TopLevelSegment
}

private fun hasDocumentLatexDelimiters(content: String): Boolean {
    var index = 0
    while (index < content.length) {
        if (content[index] == '\\' && index + 1 < content.length) {
            if (content[index + 1] == '[' || content[index + 1] == '(') return true
            index += 2
        } else if (content[index] == '$' && index + 1 < content.length && content[index + 1] == '$') {
            return true
        } else {
            index++
        }
    }
    return false
}

private fun containsLinkDefinition(root: ASTNode): Boolean {
    val pending = ArrayDeque<ASTNode>()
    pending.add(root)
    while (pending.isNotEmpty()) {
        val node = pending.removeLast()
        if (node.type == MarkdownElementTypes.CODE_SPAN ||
            node.type == MarkdownElementTypes.CODE_BLOCK || node.type == MarkdownElementTypes.CODE_FENCE
        ) continue
        if (node.type == MarkdownElementTypes.LINK_DEFINITION) return true
        node.children.forEach(pending::add)
    }
    return false
}

private fun containsNonCodeHtml(root: ASTNode): Boolean {
    val pending = ArrayDeque<ASTNode>()
    pending.add(root)
    while (pending.isNotEmpty()) {
        val node = pending.removeLast()
        // The lexer can retain HTML_TAG leaves inside a CODE_SPAN. Those are literal code,
        // not document-wide markup. Code remains an indivisible protected slice below;
        // its contents must not prevent unrelated paragraphs from becoming action bubbles.
        if (node.type == MarkdownElementTypes.CODE_SPAN ||
            node.type == MarkdownElementTypes.CODE_BLOCK || node.type == MarkdownElementTypes.CODE_FENCE
        ) continue
        if (node.type == MarkdownElementTypes.HTML_BLOCK || node.type == MarkdownTokenTypes.HTML_TAG) return true
        node.children.forEach(pending::add)
    }
    return false
}

/**
 * Collects non-overlapping literal/attribute ranges inside [root] in strictly increasing
 * startOffset order whose raw source text (e.g. `</details>` inside code, image alt/src, link
 * destination/title, or autolinks) is never emitted as a raw HTML tag.
 */
private fun collectNonTagRanges(root: ASTNode): List<IntRange> {
    val ranges = ArrayList<IntRange>()
    val stack = ArrayDeque<ASTNode>()
    stack.addLast(root)
    while (stack.isNotEmpty()) {
        val node = stack.removeLast()
        if (node.type == MarkdownElementTypes.CODE_SPAN ||
            node.type == MarkdownElementTypes.CODE_BLOCK ||
            node.type == MarkdownElementTypes.CODE_FENCE ||
            (node.type == MarkdownElementTypes.IMAGE &&
                node.children.any { it.type == MarkdownElementTypes.INLINE_LINK }) ||
            node.type == MarkdownElementTypes.LINK_DESTINATION ||
            node.type == MarkdownElementTypes.LINK_TITLE ||
            node.type == MarkdownTokenTypes.AUTOLINK ||
            node.type == MarkdownTokenTypes.EMAIL_AUTOLINK ||
            node.type.toString().contains("AUTOLINK")
        ) {
            if (node.startOffset < node.endOffset) ranges += node.startOffset until node.endOffset
            continue
        }
        val children = node.children
        for (i in children.lastIndex downTo 0) stack.addLast(children[i])
    }
    return ranges
}

/**
 * Allows strictly balanced top-level `<details>...</details>` blocks to live alongside ordinary
 * segmented Markdown paragraphs as indivisible protected slices. Any unclosed `<details>`,
 * nested unclosed comment/raw-text tag, or non-`<details>` raw HTML outside code keeps the whole
 * message together (returns null).
 */
private fun groupTopLevelBlocksWithDetails(content: String, blocks: List<ASTNode>): List<TopLevelSegment>? {
    val segments = ArrayList<TopLevelSegment>(blocks.size)
    var detailsDepth = 0
    var tableDepth = 0
    var inHtmlComment = false
    var rawTextTag: String? = null
    var detailsStartOffset = -1

    for (block in blocks) {
        if (detailsDepth == 0 && !containsNonCodeHtml(block)) {
            segments += TopLevelSegment.Markdown(block)
            continue
        }
        if (detailsDepth == 0 &&
            block.type != MarkdownElementTypes.HTML_BLOCK &&
            block.type != MarkdownElementTypes.PARAGRAPH
        ) {
            return null
        }
        if (detailsDepth > 0 &&
            (block.type == MarkdownElementTypes.CODE_BLOCK || block.type == MarkdownElementTypes.CODE_FENCE)
        ) {
            continue
        }

        val isRawHtmlBlock = block.type == MarkdownElementTypes.HTML_BLOCK
        val nonTagRanges = collectNonTagRanges(block)
        var nonTagCursor = 0
        var pos = block.startOffset
        val limit = block.endOffset

        while (pos < limit) {
            while (nonTagCursor < nonTagRanges.size && nonTagRanges[nonTagCursor].last < pos) nonTagCursor++
            val activeNonTag = nonTagRanges.getOrNull(nonTagCursor)
            if (activeNonTag != null && pos in activeNonTag) {
                if (detailsDepth == 0) return null
                pos = activeNonTag.last + 1
                continue
            }

            if (inHtmlComment) {
                val searchLimit = activeNonTag?.first ?: limit
                val closeAt = indexOfWithin(content, "-->", pos, searchLimit)
                if (closeAt >= 0) {
                    inHtmlComment = false
                    pos = closeAt + 3
                } else {
                    pos = searchLimit
                }
                continue
            }

            val currentRawTag = rawTextTag
            if (currentRawTag != null) {
                val searchLimit = activeNonTag?.first ?: limit
                val closeEnd = findRawTextCloseTagEnd(
                    content = content,
                    lowerTag = currentRawTag,
                    start = pos,
                    limit = searchLimit,
                    allowMarkdownEscape = !isRawHtmlBlock,
                )
                if (closeEnd >= 0) {
                    rawTextTag = null
                    pos = closeEnd
                } else {
                    pos = searchLimit
                }
                continue
            }

            if (detailsDepth == 0) {
                if (content[pos].isHtmlSpace()) {
                    pos++
                    continue
                }
                val tagLimit = activeNonTag?.first ?: limit
                val openEnd = matchDetailsOpenTag(content, pos, tagLimit)
                if (openEnd < 0) return null
                if (detailsStartOffset < 0) {
                    detailsStartOffset = if (isRawHtmlBlock) pos else block.startOffset
                }
                detailsDepth = 1
                pos = openEnd
                continue
            }

            // Inside an open top-level <details> block (detailsDepth > 0).
            val tagLimit = activeNonTag?.first ?: limit
            // In ordinary Markdown blocks (PARAGRAPH, LIST, etc.), CommonMark backslash escapes
            // ASCII punctuation (so `\</details>` renders literally as `&lt;/details&gt;`).
            // In raw HTML blocks, backslashes do NOT escape HTML tags.
            if (!isRawHtmlBlock && content[pos] == '\\' &&
                pos + 1 < tagLimit && content[pos + 1].isCommonMarkAsciiPunctuation()
            ) {
                pos += 2
                continue
            }
            if (content[pos] != '<') {
                pos++
                continue
            }
            if (matchesLiteralAt(content, pos, tagLimit, "<!--")) {
                inHtmlComment = true
                pos += 4
                continue
            }
            // HTML5 bogus comments (`<![CDATA[`, `<!...>`, `<?...`) consume up to the next `>` and
            // can swallow `</details>`; fail closed whenever encountered inside `<details>`.
            if (pos + 1 < tagLimit && (content[pos + 1] == '!' || content[pos + 1] == '?')) {
                return null
            }
            val closeEnd = matchDetailsCloseTag(content, pos, tagLimit)
            if (closeEnd >= 0) {
                // HTML5 table scope blocks `</details>` from closing an outer `<details>` until `</table>`.
                if (tableDepth > 0) return null
                if (detailsDepth == 1 &&
                    !isRawHtmlBlock &&
                    block.type != MarkdownElementTypes.PARAGRAPH &&
                    !isAtLineStart(content, block.startOffset, pos)
                ) {
                    return null
                }
                detailsDepth--
                pos = closeEnd
                // Only emit mid-block splits inside a raw HTML_BLOCK so adjacent `<details>` blocks
                // keep the exact same CommonMark parsing context when re-parsed independently.
                // Non-HTML_BLOCK paragraphs (e.g. `甲</details><details>**乙**</details>`) stay
                // intact until block end so inline Markdown/escapes are never downgraded to raw HTML.
                if (detailsDepth == 0 && isRawHtmlBlock) {
                    segments += TopLevelSegment.ProtectedDetails(detailsStartOffset, closeEnd)
                    detailsStartOffset = -1
                }
                continue
            }
            if (startsAsciiTagName(content, pos, tagLimit, "details")) {
                val openEnd = matchDetailsOpenTag(content, pos, tagLimit)
                if (openEnd < 0) return null
                detailsDepth++
                pos = openEnd
                continue
            }
            // Track HTML5 `<table>` scope barriers so unclosed tables never allow `</details>` to split early.
            if (startsAsciiTagName(content, pos, tagLimit, "table")) {
                val tagEnd = scanOpenTagEnd(content, pos + 6, tagLimit)
                if (tagEnd < 0 || content[tagEnd - 2] == '/') return null
                tableDepth++
                pos = tagEnd
                continue
            }
            val tableCloseEnd = matchAsciiCloseTag(content, pos, tagLimit, "table")
            if (tableCloseEnd >= 0) {
                if (tableDepth > 0) tableDepth--
                pos = tableCloseEnd
                continue
            }
            // HTML5 plaintext, script (double-escaped hazards), and non-table scope barriers fail closed.
            if (FAIL_CLOSED_HTML_TAGS.any { startsAsciiTagName(content, pos, tagLimit, it) }) {
                return null
            }
            val matchedRawTag = RAW_TEXT_HTML_TAGS.firstOrNull { startsAsciiTagName(content, pos, tagLimit, it) }
            if (matchedRawTag != null) {
                val tagEnd = scanOpenTagEnd(content, pos + 1 + matchedRawTag.length, tagLimit)
                if (tagEnd < 0 || content[tagEnd - 2] == '/') return null
                rawTextTag = matchedRawTag
                pos = tagEnd
                continue
            }
            if (pos + 1 < tagLimit && content[pos + 1].isAsciiLetter()) {
                var nameEnd = pos + 2
                while (nameEnd < tagLimit && content[nameEnd].isHtmlTagNameChar()) nameEnd++
                if (nameEnd < tagLimit && (content[nameEnd] == '>' || content[nameEnd] == '/' || content[nameEnd].isHtmlSpace())) {
                    val tagEnd = scanOpenTagEnd(content, nameEnd, tagLimit)
                    if (tagEnd < 0) return null
                    pos = tagEnd
                    continue
                }
            }
            pos++
        }

        // An HTML comment that does not close within its own AST block spills into subsequent
        // Markdown blocks where `-->` is HTML-escaped to `--&gt;`. Fail closed to keep whole scope.
        if (inHtmlComment) return null

        if (detailsStartOffset >= 0 && detailsDepth == 0) {
            if (tableDepth != 0 || rawTextTag != null) return null
            segments += TopLevelSegment.ProtectedDetails(detailsStartOffset, block.endOffset)
            detailsStartOffset = -1
        }
    }

    if (detailsDepth != 0 || tableDepth != 0 || inHtmlComment || rawTextTag != null || detailsStartOffset >= 0) return null
    return segments
}

private val FAIL_CLOSED_HTML_TAGS = listOf(
    "plaintext", "script", "select", "template", "svg", "math", "object", "marquee", "applet",
)
private val RAW_TEXT_HTML_TAGS = listOf("style", "textarea", "title", "xmp", "iframe", "noembed", "noframes")

private fun Char.isCommonMarkAsciiPunctuation(): Boolean =
    this in '!'..'/' || this in ':'..'@' || this in '['..'`' || this in '{'..'~'

private fun Char.isHtmlSpace(): Boolean =
    this == ' ' || this == '\t' || this == '\n' || this == '\r' || this == '\u000C'

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

private fun Char.isHtmlTagNameChar(): Boolean = isAsciiLetter() || this in '0'..'9' || this == '-'

private fun matchesLiteralAt(content: String, pos: Int, limit: Int, literal: String): Boolean {
    if (pos + literal.length > limit) return false
    for (i in literal.indices) if (content[pos + i] != literal[i]) return false
    return true
}

private fun matchesAsciiIgnoreCaseAt(content: String, pos: Int, limit: Int, lower: String): Boolean {
    if (pos + lower.length > limit) return false
    for (i in lower.indices) {
        val c = content[pos + i]
        val normalized = if (c in 'A'..'Z') (c.code + 32).toChar() else c
        if (normalized != lower[i]) return false
    }
    return true
}

private fun startsAsciiTagName(content: String, pos: Int, limit: Int, lowerName: String): Boolean {
    if (pos >= limit || content[pos] != '<') return false
    val afterName = pos + 1 + lowerName.length
    if (!matchesAsciiIgnoreCaseAt(content, pos + 1, limit, lowerName)) return false
    if (afterName >= limit) return false
    val next = content[afterName]
    return next == '>' || next == '/' || next.isHtmlSpace()
}

/** Matches `<details>` or `<details ...>` (never self-closing `<details/>`), returning index after `>` or -1. */
private fun matchDetailsOpenTag(content: String, pos: Int, limit: Int): Int {
    if (pos >= limit || content[pos] != '<') return -1
    if (!matchesAsciiIgnoreCaseAt(content, pos + 1, limit, "details")) return -1
    val afterName = pos + 8
    if (afterName >= limit) return -1
    val boundary = content[afterName]
    if (boundary != '>' && !boundary.isHtmlSpace()) return -1
    val tagEnd = scanOpenTagEnd(content, afterName, limit)
    if (tagEnd < 0 || content[tagEnd - 2] == '/') return -1
    return tagEnd
}

/** Matches `</details>` (with optional ASCII whitespace before `>`), returning index after `>` or -1. */
private fun matchDetailsCloseTag(content: String, pos: Int, limit: Int): Int =
    matchAsciiCloseTag(content, pos, limit, "details")

private fun matchAsciiCloseTag(content: String, pos: Int, limit: Int, lowerTag: String): Int {
    if (pos + 2 > limit || content[pos] != '<' || content[pos + 1] != '/') return -1
    if (!matchesAsciiIgnoreCaseAt(content, pos + 2, limit, lowerTag)) return -1
    var i = pos + 2 + lowerTag.length
    while (i < limit && content[i].isHtmlSpace()) i++
    return if (i < limit && content[i] == '>') i + 1 else -1
}

/** Scans attributes from [start] to the closing `>`, handling single/double quotes; returns index after `>` or -1. */
private fun scanOpenTagEnd(content: String, start: Int, limit: Int): Int {
    var quote = '\u0000'
    var i = start
    while (i < limit) {
        val c = content[i]
        if (quote != '\u0000') {
            if (c == quote) quote = '\u0000'
        } else when (c) {
            '"', '\'' -> quote = c
            '<' -> return -1
            '>' -> return i + 1
        }
        i++
    }
    return -1
}

private fun indexOfWithin(content: String, needle: String, start: Int, limit: Int): Int {
    val maxStart = limit - needle.length
    var i = start
    while (i <= maxStart) {
        if (matchesLiteralAt(content, i, limit, needle)) return i
        i++
    }
    return -1
}

private fun findRawTextCloseTagEnd(
    content: String,
    lowerTag: String,
    start: Int,
    limit: Int,
    allowMarkdownEscape: Boolean,
): Int {
    var i = start
    val minCloseLen = 2 + lowerTag.length + 1
    while (i < limit) {
        if (allowMarkdownEscape && content[i] == '\\' &&
            i + 1 < limit && content[i + 1].isCommonMarkAsciiPunctuation()
        ) {
            i += 2
            continue
        }
        if (i + minCloseLen <= limit) {
            val closeEnd = matchAsciiCloseTag(content, i, limit, lowerTag)
            if (closeEnd >= 0) return closeEnd
        }
        i++
    }
    return -1
}

private fun isAtLineStart(content: String, blockStart: Int, pos: Int): Boolean {
    var i = pos - 1
    while (i >= blockStart) {
        val c = content[i]
        if (c == '\n' || c == '\r') return true
        if (c != ' ' && c != '\t') return false
        i--
    }
    return true
}

private fun appendParagraphSlices(
    content: String,
    paragraph: ASTNode,
    start: Int,
    end: Int,
    markers: Set<OrbisActionMarker>,
    result: MutableList<OrbisReplySlice>,
) {
    // Stickers are interpreted by their existing renderer together with the optional immutable
    // tag snapshot. Never split them into an action and JSON or hide malformed snapshot data.
    val paragraphText = content.substring(paragraph.startOffset, paragraph.endOffset)
    if (paragraphText.contains("(表情包:") || paragraphText.contains("[表情标签]")) {
        result += OrbisReplySlice(start, end)
        return
    }

    val protected = BooleanArray(paragraph.endOffset - paragraph.startOffset)
    // A boundary strictly inside emphasis cannot be a slice edge. Keep a difference array so
    // checking many actions remains linear, including replies with deeply nested formatting.
    val formattingCuts = IntArray(protected.size + 1)
    val formattingWrappers = HashMap<Pair<Int, Int>, Pair<Int, Int>>()
    val pending = ArrayDeque<ASTNode>()
    paragraph.children.forEach(pending::add)
    while (pending.isNotEmpty()) {
        val node = pending.removeLast()
        if (node.type == MarkdownTokenTypes.HTML_TAG) {
            // An opening and closing inline HTML tag can enclose several plain-text AST nodes.
            result += OrbisReplySlice(start, end)
            return
        }
        val bareSquareLabel = node.type == MarkdownElementTypes.SHORT_REFERENCE_LINK ||
            node.type == MarkdownElementTypes.LINK_LABEL
        val emphasisSize = when (node.type) {
            MarkdownElementTypes.EMPH -> 1
            MarkdownElementTypes.STRONG -> 2
            else -> 0
        }
        val emphasisMarker = content.getOrNull(node.startOffset)
        val completeEmphasis = emphasisSize > 0 && node.endOffset - node.startOffset > emphasisSize * 2 &&
            (emphasisMarker == '*' || emphasisMarker == '_') &&
            (0 until emphasisSize).all {
                content[node.startOffset + it] == emphasisMarker &&
                    content[node.endOffset - 1 - it] == emphasisMarker
            }
        if (completeEmphasis) {
            formattingCuts[node.startOffset - paragraph.startOffset + 1]++
            formattingCuts[node.endOffset - paragraph.startOffset]--
            formattingWrappers[node.startOffset + emphasisSize to node.endOffset - emphasisSize] =
                node.startOffset to node.endOffset
            // Only formatting becomes transparent to recognition. Links/code/etc nested in
            // emphasis are still visited and protected by their original rules below.
            node.children.forEach(pending::add)
        } else if (node.children.isNotEmpty() && !bareSquareLabel ||
            node.type == MarkdownTokenTypes.AUTOLINK ||
            node.type == MarkdownTokenTypes.EMAIL_AUTOLINK ||
            node.type == MarkdownTokenTypes.URL || node.type.toString().contains("AUTOLINK")
        ) {
            protected.fill(true, node.startOffset - paragraph.startOffset,
                node.endOffset - paragraph.startOffset)
        } else {
            node.children.forEach(pending::add)
        }
    }
    for (offset in 1 until formattingCuts.size) formattingCuts[offset] += formattingCuts[offset - 1]

    fun formattedActionRange(from: Int, until: Int): Pair<Int, Int>? {
        var range = from to until
        // Expand only a wrapper whose entire content is exactly this action. Never take
        // surrounding dialogue into an action, or leave orphan ** / _ around a new bubble.
        while (true) range = formattingWrappers[range] ?: break
        return range.takeIf {
            formattingCuts[it.first - paragraph.startOffset] == 0 &&
                formattingCuts[it.second - paragraph.startOffset] == 0
        }
    }

    val selectedOpeners = markers.associateBy { it.open }
    val allOpeners = OrbisActionMarker.entries.associateBy { it.open }
    val allClosers = OrbisActionMarker.entries.mapTo(HashSet()) { it.close }
    val closers = ArrayDeque<Char>()
    var actionStart = -1
    var invalidAction = false
    var textStart = start
    var index = paragraph.startOffset
    while (index < paragraph.endOffset) {
        if (protected[index - paragraph.startOffset]) {
            if (actionStart >= 0) invalidAction = true
            index++
            continue
        }
        val character = content[index]
        if (character == '\\') {
            // Escaped opening/closing brackets are literal, as are escaped backticks/dollars.
            index = (index + 2).coerceAtMost(paragraph.endOffset)
            continue
        }
        if (character == '$' || character == '`') {
            // An unmatched inline-math/code opener during streaming must not hide its tail.
            // Complete forms are already protected by the Markdown AST above.
            break
        }
        if (actionStart < 0) {
            val marker = selectedOpeners[character]
            if (marker != null) {
                actionStart = index
                invalidAction = index > paragraph.startOffset && content[index - 1] == '!'
                closers.addLast(marker.close)
            }
        } else {
            val nested = allOpeners[character]
            if (nested != null) {
                closers.addLast(nested.close)
            } else if (character in allClosers) {
                if (closers.last() != character) {
                    // Mismatched delimiters are not a completed action. Keep this entire tail.
                    break
                }
                closers.removeLast()
                if (closers.isEmpty()) {
                    val after = index + 1
                    // The AST may see a not-yet-complete Markdown link as just [its label].
                    // Do not briefly collapse it while the destination/reference is streaming.
                    val pendingLink = character == ']' && after < paragraph.endOffset &&
                        (content[after] == '(' || content[after] == '[')
                    if (pendingLink) break
                    val range = if (!invalidAction && !isCitation(content, actionStart, after))
                        formattedActionRange(actionStart, after) else null
                    if (range != null) {
                        if (textStart < range.first) result += OrbisReplySlice(textStart, range.first)
                        result += OrbisReplySlice(range.first, range.second, action = true)
                        textStart = range.second
                        index = range.second - 1
                    }
                    actionStart = -1
                }
            }
        }
        index++
    }
    // Incomplete/mismatched candidates and all trailing whitespace survive exactly as written.
    if (textStart < end) result += OrbisReplySlice(textStart, end)
}

private fun isCitation(content: String, start: Int, end: Int): Boolean {
    if (content[start] != '[' && content[start] != '【') return false
    val inside = content.substring(start + 1, end - 1)
    return inside.contains('†') || inside.startsWith("citation", ignoreCase = true) ||
        inside.startsWith('^') || inside.isNotEmpty() && inside.all {
            it.isDigit() || it.isWhitespace() || it in ",;，、-"
        }
}
