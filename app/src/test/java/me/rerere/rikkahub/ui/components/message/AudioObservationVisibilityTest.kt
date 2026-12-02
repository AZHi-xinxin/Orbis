package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata
import me.rerere.rikkahub.data.model.withVoiceNoteTranscripts
import me.rerere.rikkahub.ui.pages.chat.forChatExport
import org.junit.Assert.*
import org.junit.Test

class AudioObservationVisibilityTest {
    private val key = "orbis_audio_observation_only"
    private fun audio(marker: JsonElement? = null, status: String = "completed") =
        UIMessagePart.Audio("file:///synthetic/voice.wav", buildJsonObject {
            orbisVoiceNoteMetadata("原始 ASR", durationMs = 2200, noteId = "synthetic-hidden-audio")
                .forEach { (name, value) -> put(name, value) }
            if (marker != null) put(key, marker)
            put("orbis_audio_observation_v1", buildJsonObject {
                put("schema", 1); put("status", status); put("model_name", "合成模型名")
                put("observation", "合成声音观察"); put("transcript", "模型另行转写")
            })
        })

    @Test fun onlyStrictBooleanMarkedAudioIsHidden() {
        assertTrue(audio(JsonPrimitive(true)).isHiddenAudioObservation())
        for (marker in listOf(null, JsonNull, JsonPrimitive(false), JsonPrimitive("true"),
            JsonPrimitive(1), buildJsonObject { put(key, true) })) {
            assertFalse(audio(marker).isHiddenAudioObservation())
        }
        assertFalse(UIMessagePart.Text("原声观察是用户自己写的普通文字", buildJsonObject {
            put(key, true)
        }).isHiddenAudioObservation())
        assertFalse(UIMessagePart.Image("file:///synthetic/picture.png", buildJsonObject {
            put(key, true)
        }).isHiddenAudioObservation())
    }

    @Test fun callAudioNeverAppearsWhileOrdinaryAudioAndLiteralTextKeepTheirExactObjects() {
        for (status in listOf("completed", "failed", "started", "unconfirmed", "unknown")) {
            val text = UIMessagePart.Text("  人类原文\r\n不改写  ")
            val voice = audio(status = status)
            val hidden = audio(JsonPrimitive(true), status)
            val source = listOf(text, hidden, voice)
            val before = source.toList()
            val visible = source.humanVisibleAudioParts()
            assertEquals(listOf(text, voice), visible)
            assertSame(text, visible[0]); assertSame(voice, visible[1])
            assertEquals(before, source)
            assertTrue(listOf(hidden).humanVisibleAudioParts().isEmpty())
        }
    }

    @Test fun imageShareOmitsOnlyCallAttachmentAndKeepsOriginalAudioMetadata() {
        val text = UIMessagePart.Text("人类通话的原始文字")
        val voice = audio()
        val hidden = audio(JsonPrimitive(true))
        val message = UIMessage(role = MessageRole.USER, parts = listOf(text, voice, hidden))
        for (reasoning in listOf(false, true)) {
            val exported = message.forChatExport(reasoning)
            assertEquals(listOf(text, voice), exported.parts)
            assertSame(voice, exported.parts[1])
            assertEquals(message.id, exported.id)
        }
        assertEquals(listOf(text, voice, hidden), message.parts)
        assertEquals(JsonPrimitive(true), hidden.metadata!![key])
    }

    @Test fun humanViewsDoNotRemoveStoredObservationOrTheNextModelProjection() {
        val message = UIMessage(role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("原文"), audio(), audio(JsonPrimitive(true))))
        val before = Json.encodeToString(UIMessage.serializer(), message)
        val modelBefore = message.withVoiceNoteTranscripts()
        message.parts.humanVisibleAudioParts()
        message.forChatExport()
        assertEquals(before, Json.encodeToString(UIMessage.serializer(), message))
        assertEquals(modelBefore, message.withVoiceNoteTranscripts())
        assertTrue(modelBefore.toText().contains("合成声音观察"))
        assertTrue(modelBefore.toText().contains("原始 ASR"))
        assertTrue(modelBefore.toText().contains("模型另行转写"))
        assertFalse(message.toText().contains("合成声音观察"))
    }
}
