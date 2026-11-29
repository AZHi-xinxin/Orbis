package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.text.*
import androidx.compose.ui.graphics.Color
import org.junit.Assert.*
import org.junit.Test

class EmotionTextTest {
    @Test fun nestedEffectsKeepWordsLinksAndExistingStyles() {
        val raw="[big]Hello [glow]star[/glow][/big] end"
        val input=buildAnnotatedString {
            append(raw); addStyle(SpanStyle(color=Color.Blue),0,raw.length)
            addLink(LinkAnnotation.Url("https://example.com"),raw.indexOf("star"),raw.indexOf("star")+4)
        }
        val result=emotionText(input)
        assertEquals("Hello star end",result.text.text)
        assertEquals(setOf("big","glow"), result.ranges.map { it.effect }.toSet())
        assertEquals("https://example.com",(result.text.getLinkAnnotations(6,10).single().item as LinkAnnotation.Url).url)
        assertTrue(result.text.spanStyles.isNotEmpty())
    }
    @Test fun codeEscapesAndIncompleteTagsRemainLiteral() {
        val raw="[glow]code[/glow] \\[big]literal[/big] [blur]unfinished"
        val input=buildAnnotatedString { append(raw);addStringAnnotation("orbis-code","literal",0,17) }
        assertEquals(raw,emotionText(input).text.text)
    }
    @Test fun allEightEffectsAndUnicodeOffsets() {
        val effects=listOf("glow","big","huge","whisper","red","shake","blur","glitch")
        effects.forEach { effect ->
            val result=emotionText(AnnotatedString("前[$effect]猫🐱[/$effect]后"))
            assertEquals("前猫🐱后",result.text.text)
            assertEquals("猫🐱",result.text.text.substring(result.ranges.single().start,result.ranges.single().end))
        }
    }
    @Test fun hugeOrUnknownContentRemainsUntouched() {
        val raw=AnnotatedString("[unknown]A[/unknown]"+"x".repeat(65536))
        assertEquals(raw,emotionText(raw).text)
    }
}
