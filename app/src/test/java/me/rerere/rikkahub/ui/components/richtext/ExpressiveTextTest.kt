package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.data.orbis.theme.ThemeExpression
import me.rerere.rikkahub.data.orbis.theme.ThemeExpressiveTextStyle
import me.rerere.rikkahub.data.orbis.theme.ThemeTextVariation
import org.junit.Assert.*
import org.junit.Test

class ExpressiveTextTest {
    @Test fun colorOnlyAndNeutralSizeDoNotReplaceOriginalSpacingOrFonts() {
        val parsed = emotionText(AnnotatedString("普通[fx=ink]文字[/fx]"), setOf("ink"))
        val effects = ThemeExpression(textStyle = ThemeExpressiveTextStyle(opacity = .5f),
            textStyles = mapOf("ink" to ThemeExpressiveTextStyle(color = "#AABBCC", glow = "#FFFFFF")),
            textVariation = ThemeTextVariation(minScale = 1f, maxScale = 1f))
        assertTrue(emotionFontSizeSpans(parsed, effects, 0, 20.sp).isEmpty())
    }
    @Test fun sizeResolutionAppliesVariationOnceAfterNestedAuthorPrecedence() {
        val parsed = emotionText(AnnotatedString("甲[fx=large]乙[fx=small]丙[/fx]丁[/fx]戊"), setOf("large", "small"))
        val effects = ThemeExpression(textStyle = ThemeExpressiveTextStyle(scale = 1.8f),
            textStyles = mapOf("large" to ThemeExpressiveTextStyle(scale = 2.3f),
                "small" to ThemeExpressiveTextStyle(scale = .65f)),
            textVariation = ThemeTextVariation(minScale = 1f, maxScale = 1f))
        val result = emotionFontSizeSpans(parsed, effects, 0, 20.sp)
        assertEquals(listOf(36f, 46f, 13f, 46f, 36f), (0 until parsed.text.length).map { index ->
            result.single { index in it.start until it.end }.item.fontSize.value
        })
        assertTrue(result.all { it.item.fontSize.isSp })
        assertEquals(result, emotionFontSizeSpans(parsed, effects.copy(textVariation = null), 0, 20.sp))
        val equalBounds = emotionText(AnnotatedString("[fx=large][fx=small]字[/fx][/fx]"), setOf("large", "small"))
        assertEquals(13f, emotionFontSizeSpans(equalBounds, effects, 0, 20.sp).single().item.fontSize.value, 0f)
        val capped = emotionFontSizeSpans(parsed, effects.copy(textStyle = ThemeExpressiveTextStyle(scale = 6f),
            textVariation = ThemeTextVariation(minScale = 3f, maxScale = 3f)), 0, 20.sp)
        assertEquals(120f, capped.first().item.fontSize.value, 0f)
        assertEquals(39f, capped.single { 2 in it.start until it.end }.item.fontSize.value, .001f)
    }
    @Test fun resolvedSizePreservesMarkdownFontAndProtectedCode() {
        val source = buildAnnotatedString {
            append("Heading CODE text")
            addStyle(SpanStyle(fontSize = 28.sp), 0, 7)
            addStringAnnotation("orbis-code", "literal", 8, 12)
            addStyle(SpanStyle(fontSize = 12.sp), 8, 12)
        }
        val spans = emotionFontSizeSpans(EmotionText(source, emptyList()),
            ThemeExpression(textStyle = ThemeExpressiveTextStyle(scale = 1.8f)), 0, 16.sp)
        assertEquals(50.4f, spans.single { it.start == 0 }.item.fontSize.value, .001f)
        assertTrue(spans.none { it.start < 12 && it.end > 8 })
        assertEquals(28.8f, spans.last().item.fontSize.value, .001f)
        assertEquals(12f, source.spanStyles.last().item.fontSize.value, 0f)
    }
    @Test fun namedNestedStylesPreserveLinksAndUnicode() {
        val raw = "前[fx=large]猫🐱[fx=mist]星[/fx][/fx]后"
        val input = buildAnnotatedString {
            append(raw)
            val start = raw.indexOf("猫")
            addLink(LinkAnnotation.Url("https://example.com"), start, start + 3)
        }
        val parsed = emotionText(input, setOf("large", "mist"))
        assertEquals("前猫🐱星后", parsed.text.text)
        assertEquals(setOf("fx=large", "fx=mist"), parsed.ranges.map { it.effect }.toSet())
        assertEquals(listOf("fx=large", "fx=mist"), parsed.ranges.map { it.effect })
        assertEquals("https://example.com", (parsed.text.getLinkAnnotations(1, 4).single().item as LinkAnnotation.Url).url)
    }
    @Test fun undefinedEscapedIncompleteAndCodeStylesStayLiteral() {
        for (raw in listOf("[fx=missing]字[/fx]", "\\[fx=large]字[/fx]", "[fx=large]字")) {
            assertEquals(raw, emotionText(AnnotatedString(raw), setOf("large")).text.text)
        }
        val code = buildAnnotatedString {
            append("[fx=large]字[/fx]"); addStringAnnotation("orbis-code", "literal", 0, length)
        }
        assertEquals(code, emotionText(code, setOf("large")).text)
    }
    @Test fun variationIsSeededBoundedAndNeverChangesTextOrSplitsSurrogates() {
        val text = AnnotatedString("看🐱星空 café")
        val spec = ThemeTextVariation(minScale = .5f, maxScale = 3f, seed = 7, refreshMs = 500)
        val a = themeTextVariationSpans(text, spec, 0)
        assertEquals(a, themeTextVariationSpans(text, spec, 499))
        assertNotEquals(a, themeTextVariationSpans(text, spec, 500))
        a.forEach {
            assertTrue(it.item.fontSize.value in .5f..3f)
            assertFalse(Character.isLowSurrogate(text.text[it.start]))
            assertFalse(Character.isHighSurrogate(text.text[it.end - 1]))
        }
        assertEquals("看🐱星空 café", text.text)
    }
    @Test fun wordVariationExcludesCodeAndStopsAtItsBudget() {
        val text = buildAnnotatedString {
            append("code words remain"); addStringAnnotation("orbis-code", "literal", 0, 4)
        }
        val ranges = themeTextVariationSpans(text, ThemeTextVariation(unit = "word"), 0)
        assertTrue(ranges.none { it.start < 4 })
        assertEquals(listOf("words", "remain"), ranges.map { text.text.substring(it.start, it.end) })
        assertEquals(512, themeTextVariationSpans(AnnotatedString("字".repeat(2000)), ThemeTextVariation(), 0).size)
    }
    @Test fun explicitOpacityAndLargeScaleAreIndependentOfBackground() {
        val style = expressiveSpan(ThemeExpressiveTextStyle(scale = 4f, opacity = .35f, color = "#FF0000"), Color.White, 0f)
        assertEquals(4f, style.fontSize.value, 0f)
        assertEquals(.35f, style.color.alpha, .005f)
        assertEquals(1f, style.color.red, 0f)
        val hidden = expressiveSpan(ThemeExpressiveTextStyle(opacity = 0f, glow = "#FF0000"), Color.White, 0f)
        assertEquals(0f, hidden.shadow!!.color.alpha, 0f)
    }
    @Test fun wrappedInlineCodeAndExistingLinksAreExcludedFromRevealTargets() {
        val raw = "[fx=large]before CODE link after[/fx]"
        val source = buildAnnotatedString {
            append(raw)
            addStringAnnotation("orbis-code", "literal", raw.indexOf("CODE"), raw.indexOf("CODE") + 4)
            addLink(LinkAnnotation.Url("https://example.com"), raw.indexOf("link"), raw.indexOf("link") + 4)
        }
        val text = emotionText(source, setOf("large")).text
        assertEquals(listOf("before ", " link after"), emotionProseSegments(text).map { text.text.substring(it) })
        assertEquals(listOf("before ", " ", " after"), emotionProseSegments(text, excludeLinks = true).map { text.text.substring(it) })
        assertEquals(source.text, raw)
    }
}
