package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceCallSpokenTextTest {

    @Test
    fun stripsBracketedAsidesWhenSpeechRemainsOutsideBrackets() {
        assertEquals(
            "你好呀，我在这儿。",
            prepareVoiceCallSpokenText(
                reply = "（轻轻笑了一声）你好呀，我在这儿。",
                onlyReadQuoted = false,
                onlyReadOutsideBrackets = true,
            ),
        )
    }

    @Test
    fun fallsBackInsteadOfSilencingMarkdownWrappedBracketOnlyReply() {
        assertEquals(
            "（轻轻点头）",
            prepareVoiceCallSpokenText(
                reply = "*（轻轻点头）*",
                onlyReadQuoted = false,
                onlyReadOutsideBrackets = true,
            ),
        )
    }

    @Test
    fun fallsBackInsteadOfSendingPunctuationOnlyAfterBracketRemoval() {
        assertEquals(
            "（叹了口气）……",
            prepareVoiceCallSpokenText(
                reply = "（叹了口气）……",
                onlyReadQuoted = false,
                onlyReadOutsideBrackets = true,
            ),
        )
    }

    @Test
    fun preservesQuotedSpeechAndHandlesBlankInput() {
        assertEquals(
            "慢点走",
            prepareVoiceCallSpokenText(
                reply = "他笑着说「慢点走」",
                onlyReadQuoted = true,
                onlyReadOutsideBrackets = false,
            ),
        )
        assertEquals(
            "",
            prepareVoiceCallSpokenText(
                reply = "   ",
                onlyReadQuoted = true,
                onlyReadOutsideBrackets = true,
            ),
        )
    }

    @Test
    fun quotedOnlyFallbackStaysInsideQuotedSliceAndNeverLeaksNarration() {
        assertEquals(
            "……",
            prepareVoiceCallSpokenText(
                reply = "旁白「……」",
                onlyReadQuoted = true,
                onlyReadOutsideBrackets = false,
            ),
        )
        assertEquals(
            "……",
            prepareVoiceCallSpokenText(
                reply = "旁白「……」",
                onlyReadQuoted = true,
                onlyReadOutsideBrackets = true,
            ),
        )
        assertEquals(
            "（轻声叹气）",
            prepareVoiceCallSpokenText(
                reply = "旁白「*（轻声叹气）*」",
                onlyReadQuoted = true,
                onlyReadOutsideBrackets = true,
            ),
        )
        assertEquals(
            "晚安",
            prepareVoiceCallSpokenText(
                reply = "旁白「晚安」",
                onlyReadQuoted = true,
                onlyReadOutsideBrackets = true,
            ),
        )
    }
}
