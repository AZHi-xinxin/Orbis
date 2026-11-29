package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.richtext.EmotionParagraphText
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.orbis.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ExpressiveTextDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun mixedHtmlInlineCodeKeepsLiteralEffectsWhileProseAndLinksStillWork() {
        val code = "[fx=focus]CODE[/fx]"
        val link = "https://example.invalid/page"
        val raw = "<b>正文</b> [fx=focus]生效[/fx] `$code` [网页]($link)"
        val effects = ThemeExpression(textStyle = ThemeExpressiveTextStyle(scale = 1.5f),
            textStyles = mapOf("focus" to ThemeExpressiveTextStyle(scale = 2f)),
            textVariation = ThemeTextVariation(minScale = 1.2f, maxScale = 1.2f))
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalSettings provides Settings(),
                LocalEmotionDisplay provides EmotionDisplay(true, effects = effects),
                LocalEmotionTextEnabled provides true, LocalEmotionAnimate provides false) {
                MarkdownBlock(raw, style = TextStyle(fontSize = 20.sp, color = Color.Black))
            }
        } }
        compose.waitUntil(5000) {
            compose.onAllNodesWithText("CODE", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        val rendered = compose.onNodeWithText("CODE", substring = true, useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsProperties.Text].single()
        assertTrue(rendered.text.contains(code))
        assertFalse(rendered.text.contains("[fx=focus]生效[/fx]"))
        val codeStart = rendered.text.indexOf(code)
        val codeEnd = codeStart + code.length
        val protected = rendered.getStringAnnotations("orbis-code", codeStart, codeEnd).single()
        assertTrue(protected.start <= codeStart && protected.end >= codeEnd)
        val sizes = rendered.spanStyles.filter { it.item.fontSize.isSp }
        assertTrue(sizes.none { it.start < codeEnd && it.end > codeStart })
        val prose = rendered.text.indexOf("生效")
        assertTrue(prose >= 0)
        assertEquals(48f, sizes.single { prose in it.start until it.end }.item.fontSize.value, .001f)
        assertEquals(link, (rendered.getLinkAnnotations(0, rendered.length).single().item as LinkAnnotation.Url).url)
        assertTrue(raw.contains("`$code`"))
    }

    @Test fun authoredLocalScaleOpacityAndVariationReachActualTextWithoutRewritingContent() {
        val raw = AnnotatedString("窗边 [fx=focus]星光[/fx] 还在")
        val enabled = mutableStateOf(true)
        val expression = ThemeExpression(textStyles = mapOf("focus" to
            ThemeExpressiveTextStyle(scale = 3.5f, opacity = .4f, color = "#FF3344")),
            textVariation = ThemeTextVariation(minScale = .8f, maxScale = 1.1f, seed = 12))
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalEmotionDisplay provides EmotionDisplay(enabled = enabled.value, effects = expression),
                LocalEmotionTextEnabled provides true, LocalEmotionAnimate provides true,
                LocalThemePreviewTime provides 0L) {
                Box(Modifier.width(320.dp).background(Color.Black)) {
                    EmotionParagraphText(raw, emptyMap(), MaterialTheme.typography.bodyLarge.copy(fontSize = 18.sp, color = Color.White),
                        Modifier.testTag("prose"))
                }
            }
        } }
        compose.onNodeWithText("窗边 星光 还在").assertExists()
        val rendered = compose.onNodeWithTag("prose").fetchSemanticsNode().config[SemanticsProperties.Text].single()
        val focus = rendered.spanStyles.single { it.item.color.alpha in .39f.. .41f }
        assertEquals("星光", rendered.text.substring(focus.start, focus.end))
        assertEquals(.4f, focus.item.color.alpha, .01f)
        val fontSpans = rendered.spanStyles.filter { it.item.fontSize.isSp }
        for (index in focus.start until focus.end) {
            assertTrue(fontSpans.single { index in it.start until it.end }.item.fontSize.value in 50.4f..69.31f)
        }
        assertTrue(fontSpans.any { it.item.fontSize.value in 14.4f..19.81f })
        assertEquals("窗边 [fx=focus]星光[/fx] 还在", raw.text)
        compose.runOnIdle { enabled.value = false }
        compose.onNodeWithText(raw.text).assertExists()
    }

    @Test fun finalFontSizesMatchNativeReferenceAndLargeLinesNeverOverlap() {
        val fontScale = mutableFloatStateOf(1f)
        val vary = mutableStateOf(false)
        val raw = AnnotatedString("MMMM\n[fx=focus]MMMM\n[fx=quiet]MMMM[/fx][/fx]\nMMMM")
        val plain = "MMMM\nMMMM\nMMMM\nMMMM"
        val base = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 20.sp,
            lineHeight = 10.sp, color = Color.Black,
            platformStyle = PlatformTextStyle(includeFontPadding = false))
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale.floatValue)) {
                val effects = ThemeExpression(textStyle = ThemeExpressiveTextStyle(scale = 1.8f),
                    textStyles = mapOf("focus" to ThemeExpressiveTextStyle(scale = 2.3f),
                        "quiet" to ThemeExpressiveTextStyle(scale = .65f)),
                    textVariation = if (vary.value) ThemeTextVariation(minScale = 1f, maxScale = 1f) else null)
                Column(Modifier.width(320.dp).background(Color.White)) {
                    CompositionLocalProvider(LocalEmotionDisplay provides EmotionDisplay(true, effects = effects),
                        LocalEmotionTextEnabled provides true, LocalEmotionAnimate provides false) {
                        EmotionParagraphText(raw, emptyMap(), base, Modifier.testTag("sized-prose"))
                    }
                    for (size in listOf(36, 46, 13)) Text("MMMM\nMMMM\nMMMM", Modifier.testTag("reference-$size"),
                        style = base.copy(fontSize = size.sp, lineHeight = androidx.compose.ui.unit.TextUnit.Unspecified))
                }
            }
        } }
        fun layout(tag: String): TextLayoutResult {
            val results = mutableListOf<TextLayoutResult>()
            compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            return results.single()
        }
        // Both normal and accessibility-size fonts, with/without a neutral variation layer.
        for (scale in listOf(1f, 1.5f)) for (variation in listOf(false, true)) {
            compose.runOnIdle { fontScale.floatValue = scale; vary.value = variation }
            val actual = layout("sized-prose")
            assertEquals(plain, actual.layoutInput.text.text)
            assertEquals(4, actual.lineCount)
            for ((line, size) in listOf(36, 46, 13, 36).withIndex()) {
                val start = actual.getLineStart(line)
                val glyph = actual.getBoundingBox(start)
                val nativeReference = layout("reference-$size")
                // Compare interior line metrics with matching padding, not a single line's outer bounds.
                val referenceGlyph = nativeReference.getBoundingBox(nativeReference.getLineStart(1))
                assertEquals("native width at line $line fontScale $scale variation $variation",
                    referenceGlyph.width, glyph.width, .6f)
                // Assert actual native layout, not only the declarative span values.
                val actualHeight = actual.getLineBottom(line) - actual.getLineTop(line)
                assertTrue("line $line fontScale $scale variation $variation reserves native height: $actualHeight vs ${referenceGlyph.height}",
                    actualHeight >= referenceGlyph.height - 1f)
                if (line < 3) {
                    val next = actual.getBoundingBox(actual.getLineStart(line + 1))
                    assertTrue("adjacent native glyph boxes do not overlap", glyph.bottom <= next.top + .5f)
                }
            }
            val finalSizes = actual.layoutInput.text.spanStyles.filter { it.item.fontSize.isSp }
            listOf(36f, 46f, 13f, 36f).forEachIndexed { line, expected ->
                assertEquals(expected, finalSizes.single { actual.getLineStart(line) in it.start until it.end }.item.fontSize.value, .001f)
            }
        }
        assertEquals("MMMM\n[fx=focus]MMMM\n[fx=quiet]MMMM[/fx][/fx]\nMMMM", raw.text)
    }
}
