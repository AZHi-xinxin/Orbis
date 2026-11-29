package me.rerere.rikkahub.ui.components.message

import kotlinx.datetime.LocalDateTime
import org.junit.Assert.*
import org.junit.Test

class VoiceNoteFavoritePresentationTest {
    @Test fun titleUsesMessageTimeWithoutTranscriptOrCurrentTime() {
        assertEquals("语音条 2024-02-29 03:07", voiceNoteFavoriteTitle(LocalDateTime(2024, 2, 29, 3, 7, 58)))
        assertEquals("语音条 2026-11-29 23:59", voiceNoteFavoriteTitle(LocalDateTime(2026, 11, 29, 23, 59)))
    }

    @Test fun knownMissingFileIsActionableButArbitraryExceptionDataIsNeverDisplayed() {
        assertTrue(voiceNoteFavoriteError(IllegalStateException("voice_favorite_source_missing")).contains("原音频已不在本机"))
        val unsafe = "/private/synthetic/person-name.wav token=synthetic-secret"
        val result = voiceNoteFavoriteError(java.io.IOException(unsafe))
        assertFalse(result.contains(unsafe))
        assertFalse(result.contains("person-name"))
        assertFalse(result.contains("synthetic-secret"))
        assertEquals(result, voiceNoteFavoriteError(IllegalStateException()))
    }
}
