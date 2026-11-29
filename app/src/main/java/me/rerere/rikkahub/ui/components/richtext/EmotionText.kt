package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.ui.pages.orbis.*
import me.rerere.rikkahub.data.orbis.theme.ThemeExpressiveTextStyle
import me.rerere.rikkahub.data.orbis.theme.ThemeExpression
import me.rerere.rikkahub.data.orbis.theme.ThemeTextVariation
import me.rerere.rikkahub.data.orbis.theme.themeArgb
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.sin

internal data class EmotionRange(val effect: String, val start: Int, val end: Int)
internal data class EmotionText(val text: AnnotatedString, val ranges: List<EmotionRange>)
private val effectTag = Regex("(?<!\\\\)\\[(/?)(glow|big|huge|whisper|red|shake|blur|glitch|fx(?:=[a-z][a-z0-9_-]{0,31})?)\\]")

/** Runs after Markdown parsing, retaining links/styles and leaving code and malformed tags literal. */
internal fun emotionText(input: AnnotatedString, styles: Set<String> = emptySet()): EmotionText {
    if (input.length > 65536 || '[' !in input.text) return EmotionText(input, emptyList())
    val stack = ArrayDeque<MatchResult>()
    val pairs = mutableListOf<Pair<MatchResult, MatchResult>>()
    for (tag in effectTag.findAll(input.text)) {
        if (input.getStringAnnotations("orbis-code", tag.range.first, tag.range.last + 1).isNotEmpty()) continue
        val kind = tag.groupValues[2]
        if (kind.startsWith("fx=") && tag.groupValues[1].isNotEmpty()) continue
        if (kind == "fx" && tag.groupValues[1].isEmpty()) continue
        if (tag.groupValues[1].isEmpty()) { if (stack.size < 16) stack.addLast(tag) }
        else if (stack.lastOrNull()?.groupValues?.get(2)?.substringBefore('=') == kind) {
            val open = stack.removeLast()
            if (!open.groupValues[2].startsWith("fx=") || open.groupValues[2].substringAfter('=') in styles)
                pairs.add(open to tag)
            if (pairs.size >= 64) break
        }
    }
    if (pairs.isEmpty()) return EmotionText(input, emptyList())
    val removed = pairs.flatMap { listOf(it.first.range, it.second.range) }.sortedBy { it.first }
    fun translated(index: Int) = index - removed.sumOf { (index - it.first).coerceIn(0, it.last - it.first + 1) }
    val text = buildAnnotatedString {
        var start=0
        removed.forEach { range -> append(input.subSequence(start, range.first)); start=range.last+1 }
        append(input.subSequence(start,input.length))
    }
    return EmotionText(text, pairs.sortedBy { it.first.range.first }.map { (open, close) -> EmotionRange(open.groupValues[2],
        translated(open.range.last+1), translated(close.range.first)) }.filter { it.end > it.start }
        .sortedWith(compareBy<EmotionRange> { it.start }.thenByDescending { it.end }))
}

/** Formatting never leaks into inline code; reveal links never replace existing web links. */
internal fun emotionProseSegments(text: AnnotatedString, start: Int = 0, end: Int = text.length,
    excludeLinks: Boolean = false): List<IntRange> {
    val blocked = text.getStringAnnotations("orbis-code", start, end).map { it.start to it.end } +
        if (excludeLinks) text.getLinkAnnotations(start, end).map { it.start to it.end } else emptyList()
    val out = mutableListOf<IntRange>()
    var cursor = start
    blocked.sortedBy { it.first }.forEach { (from, to) ->
        if (from > cursor) out += cursor until minOf(from, end)
        cursor = maxOf(cursor, to)
    }
    if (cursor < end) out += cursor until end
    return out.filterNot { it.isEmpty() }
}

/** Stable visual variation: original text, annotations and links are never rewritten. */
internal fun themeTextVariationSpans(text: AnnotatedString, variation: ThemeTextVariation,
    elapsedMs: Long, baseScale: Float = 1f): List<AnnotatedString.Range<SpanStyle>> {
    if (text.length > 65536) return emptyList()
    val boundary = if (variation.unit == "word") BreakIterator.getWordInstance(Locale.ROOT)
        else BreakIterator.getCharacterInstance(Locale.ROOT)
    boundary.setText(text.text)
    val bucket = if (variation.refreshMs > 0) elapsedMs.coerceAtLeast(0) / variation.refreshMs else 0
    val out = mutableListOf<AnnotatedString.Range<SpanStyle>>()
    var start = boundary.first()
    var end = boundary.next()
    while (end != BreakIterator.DONE && out.size < 512) {
        if (text.text.substring(start, end).any { !it.isWhitespace() } &&
            text.getStringAnnotations("orbis-code", start, end).isEmpty()) {
            var hash = variation.seed.toLong() xor text.text.hashCode().toLong() xor (start * 2654435761L) xor (bucket * 1597334677L)
            hash = (hash xor (hash ushr 16)) * 2246822519L
            val unit = ((hash xor (hash ushr 13)) and 0xffff).toFloat() / 65535f
            val scale = variation.minScale + (variation.maxScale - variation.minScale) * unit
            out += AnnotatedString.Range(SpanStyle(fontSize = (baseScale * scale).coerceIn(.25f, 6f).em), start, end)
        }
        start = end; end = boundary.next()
    }
    return out
}

internal fun expressiveSpan(value: ThemeExpressiveTextStyle, foreground: Color, seconds: Float): SpanStyle {
    val ink = value.color?.let { Color(themeArgb(it)) } ?: foreground
    val shadow = when {
        value.blur > 0f -> Shadow(ink.copy(alpha = ink.alpha * value.opacity), Offset.Zero, value.blur)
        value.glow != null -> Shadow(Color(themeArgb(value.glow)).copy(alpha = value.glowStrength * value.opacity), Offset.Zero, 8f)
        else -> null
    }
    return SpanStyle(fontSize = value.scale.em,
        color = if (value.blur > 0f) Color.Transparent else ink.copy(alpha = ink.alpha * value.opacity),
        shadow = shadow, baselineShift = BaselineShift(value.shake * sin(seconds * 12f)))
}

/** Android multiplies overlapping em spans. Resolve author precedence and variation first,
 * then give each run one absolute size; nested named styles replace, rather than multiply. */
internal fun emotionFontSizeSpans(parsed: EmotionText, effects: ThemeExpression?, elapsedMs: Long,
    baseSize: TextUnit): List<AnnotatedString.Range<SpanStyle>> {
    val text = parsed.text
    val explicit = parsed.ranges.mapNotNull { range ->
        val scale = when (range.effect) {
            "big" -> 1.2f
            "huge" -> 1.55f
            "whisper" -> .85f
            else -> if (range.effect.startsWith("fx=")) effects?.textStyles?.get(range.effect.removePrefix("fx="))?.scale else null
        }
        scale?.let { AnnotatedString.Range(it, range.start, range.end) }
    }
    val variation = effects?.textVariation?.let { themeTextVariationSpans(text, it, elapsedMs) }.orEmpty()
    val baseScale = effects?.textStyle?.scale
    if (explicit.isEmpty() && variation.isEmpty() && baseScale == null) return emptyList()
    val boundaries = sortedSetOf(0, text.length)
    val prose = emotionProseSegments(text)
    prose.forEach { boundaries += it.first; boundaries += it.last + 1 }
    explicit.forEach { boundaries += it.start; boundaries += it.end }
    variation.forEach { boundaries += it.start; boundaries += it.end }
    text.spanStyles.filter { it.item.fontSize != TextUnit.Unspecified }.forEach {
        boundaries += it.start; boundaries += it.end
    }
    val size = if (baseSize.isSp) baseSize.value else 16f
    val out = mutableListOf<AnnotatedString.Range<SpanStyle>>()
    boundaries.zipWithNext().forEach { (start, end) ->
        if (start == end || prose.none { start in it }) return@forEach
        val authored = explicit.lastOrNull { start >= it.start && start < it.end }?.item ?: baseScale
        val varied = variation.firstOrNull { start >= it.start && start < it.end }?.item?.fontSize?.value
        if (authored == null && varied == null) return@forEach
        val finalScale = ((authored ?: 1f) * (varied ?: 1f)).coerceIn(.25f, 6f)
        if (finalScale == 1f) return@forEach
        // Preserve the original Markdown size before applying the one resolved effect.
        val originalSize = text.spanStyles.filter { start >= it.start && start < it.end }
            .fold(size) { current, range ->
                val font = range.item.fontSize
                when { font.isSp -> font.value; font.isEm -> current * font.value; else -> current }
            }
        val span = SpanStyle(fontSize = (originalSize * finalScale).sp)
        val last = out.lastOrNull()
        if (last != null && last.end == start && last.item == span)
            out[out.lastIndex] = last.copy(end = end)
        else out += AnnotatedString.Range(span, start, end)
    }
    return out
}

@Composable internal fun EmotionParagraphText(
    text: AnnotatedString, inlineContent: Map<String, InlineTextContent>, style: TextStyle,
    modifier: Modifier = Modifier,
) {
    val display = LocalEmotionDisplay.current
    val enabled = LocalEmotionTextEnabled.current && display.enabled
    val effects = display.effects?.takeIf { enabled }
    val styles = effects?.textStyles.orEmpty()
    val parsed = remember(text, enabled, styles.keys) {
        if(enabled) emotionText(text, styles.keys) else EmotionText(text, emptyList())
    }
    val animated = enabled && LocalEmotionAnimate.current && effects?.animate != false &&
        (parsed.ranges.any { it.effect in setOf("shake","glitch","glow") } || effects?.breathe == true ||
            effects?.textStyle?.shake?.let { it > 0f } == true || styles.values.any { it.shake > 0f } ||
            effects?.textVariation?.refreshMs?.let { it > 0 } == true)
    val elapsedMs = expressionElapsedMillis(effects, eligible = animated)
    val seconds = elapsedMs / 1000f
    var revealed by rememberSaveable(text.text) { mutableStateOf(emptyList<Int>()) }
    val foreground = LocalContentColor.current
    val accent = MaterialTheme.colorScheme.primary
    val errorColor = MaterialTheme.colorScheme.error
    val inheritedSize = LocalTextStyle.current.fontSize.takeIf { it.isSp } ?: 16.sp
    val baseSize = when {
        style.fontSize.isSp -> style.fontSize
        style.fontSize.isEm -> (inheritedSize.value * style.fontSize.value).sp
        else -> inheritedSize
    }
    val fontBucket = effects?.textVariation?.refreshMs?.takeIf { it > 0 }?.let { elapsedMs / it } ?: 0L
    val fontSizes = remember(parsed, effects, fontBucket, baseSize) {
        emotionFontSizeSpans(parsed, effects, elapsedMs, baseSize)
    }
    val decorated = remember(parsed, revealed, seconds, foreground, accent, errorColor, effects, fontSizes) {
        buildAnnotatedString {
            append(parsed.text)
            effects?.textStyle?.let { treatment ->
                val span = expressiveSpan(if (-1 in revealed) treatment.copy(blur = 0f) else treatment, foreground, seconds)
                    .copy(fontSize = TextUnit.Unspecified)
                emotionProseSegments(parsed.text).forEach { addStyle(span, it.first, it.last + 1) }
                if (treatment.blur > 0f && -1 !in revealed) {
                    emotionProseSegments(parsed.text, excludeLinks = true).forEach { segment ->
                        addLink(LinkAnnotation.Clickable("reveal-default", TextLinkStyles()) {
                            revealed = (revealed + -1).distinct()
                        }, segment.first, segment.last + 1)
                    }
                }
            }
            parsed.ranges.forEach { range ->
                val span = when(range.effect) {
                    "big", "huge" -> SpanStyle()
                    "whisper" -> SpanStyle(color=foreground.copy(alpha=.8f))
                    "red" -> SpanStyle(color=errorColor)
                    "glow" -> SpanStyle(shadow=Shadow(accent.copy(alpha=.6f),Offset.Zero,5f+2f*sin(seconds*.8f)))
                    "shake" -> SpanStyle(baselineShift=BaselineShift(.065f*sin(seconds*12f)))
                    "glitch" -> SpanStyle(shadow=Shadow(Color(0xFFE27BBF).copy(alpha=.75f),
                        Offset(1.5f+sin(seconds*6f),.5f),.3f),baselineShift=BaselineShift(.025f*sin(seconds*9f)))
                    "blur" -> if(range.start in revealed) SpanStyle() else
                        SpanStyle(color=Color.Transparent,shadow=Shadow(foreground,Offset.Zero,5f))
                    else -> styles[range.effect.removePrefix("fx=")]?.let {
                        expressiveSpan(if (range.start in revealed) it.copy(blur = 0f) else it, foreground, seconds)
                            .copy(fontSize = TextUnit.Unspecified)
                    } ?: SpanStyle()
                }
                emotionProseSegments(parsed.text, range.start, range.end).forEach {
                    addStyle(span, it.first, it.last + 1)
                }
                val obscured = range.effect == "blur" || styles[range.effect.removePrefix("fx=")]?.blur?.let { it > 0f } == true
                if(obscured && range.start !in revealed)
                    emotionProseSegments(parsed.text, range.start, range.end, excludeLinks = true).forEach {
                        addLink(LinkAnnotation.Clickable("reveal-${range.start}", TextLinkStyles()) {
                            revealed = (revealed + range.start).distinct()
                        }, it.first, it.last + 1)
                    }
            }
            fontSizes.forEach { addStyle(it.item, it.start, it.end) }
        }
    }
    val moodStyle = effects?.textGlow?.let { glow -> style.copy(shadow = Shadow(
        Color(me.rerere.rikkahub.data.orbis.theme.themeArgb(glow)).copy(alpha = effects.glowStrength),
        Offset.Zero, 3f + if(animated && effects.breathe) (sin(seconds*.7f)+1)*2f else 0f)) } ?: style
    // Android's LineHeightStyleSpan also caches the first line's metrics in Minimum mode.
    // Mixed sizes therefore need native per-line metrics; unchanged sizes keep authored spacing.
    val layoutStyle = if (fontSizes.isEmpty()) moodStyle else moodStyle.copy(
        fontSize = baseSize,
        lineHeight = TextUnit.Unspecified,
        lineHeightStyle = null)
    Text(decorated, modifier=modifier, inlineContent=inlineContent, softWrap=true,
        overflow=TextOverflow.Visible, style=layoutStyle)
}
