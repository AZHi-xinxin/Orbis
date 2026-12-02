package me.rerere.rikkahub.data.orbis.audioanalysis

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.withVoiceNoteTranscripts
import me.rerere.rikkahub.data.orbis.voice.*
import org.junit.Assert.*
import org.junit.Test

class CallAudioObservationTest {
    private val id = "synthetic-call"
    private fun audio(note: String, status: String = "completed") = UIMessagePart.Audio("file:///synthetic.wav", buildJsonObject {
        put("orbis_audio_observation_only", true)
        put(AUDIO_OBSERVATION_KEY, buildJsonObject {
            put("schema", 1); put("status", status); put("observation", note); put("transcript", "另一份不得混入的转写")
        })
    })
    private fun message(note: String, status: String = "completed") = UIMessage.user(voiceTurnForModel(id, "  好呀。\n【声音补充】是我举的例子  "))
        .copy(orbisVoiceCallId = id, orbisVoiceCallKind = "turn").let { it.copy(parts = it.parts + audio(note, status)) }

    @Test fun shortObservationPreservesHumanWordsLabelAndHistoricalSource() {
        val original = message("昕昕尾音上扬，末尾有轻笑。")
        val before = Json.encodeToString(UIMessage.serializer(), original)
        val projected = original.withVoiceNoteTranscripts()
        assertEquals(original.parts[0], projected.parts[0])
        assertEquals("【声音补充】昕昕尾音上扬，末尾有轻笑。", (projected.parts[1] as UIMessagePart.Text).text)
        assertFalse(projected.toText().contains("另一份不得混入"))
        assertEquals(before, Json.encodeToString(UIMessage.serializer(), original))
        assertEquals(projected, original.withVoiceNoteTranscripts())
    }

    @Test fun requestProjectionSurvivesTimeTemplatePrefixWithoutRepeatingTranscription() {
        val original = message("说话者有轻笑。")
        val transformed = original.copy(parts = listOf(UIMessagePart.Text("[时间]\n" + original.toText())) + original.parts.drop(1))
        val projected = transformed.withVoiceNoteTranscripts()
        assertEquals(transformed.parts[0], projected.parts[0])
        assertEquals("【声音补充】说话者有轻笑。", (projected.parts[1] as UIMessagePart.Text).text)
    }

    @Test fun emptyFailedAndUnconfirmedObservationsAddNoParagraphOrBlankAudio() {
        for (status in listOf("failed", "unconfirmed", "started", "completed")) {
            val source = message("", status)
            assertEquals(listOf(source.parts[0]), source.withVoiceNoteTranscripts().parts)
            assertEquals(2, source.parts.size)
        }
    }

    @Test fun oldLongNotesKeepOnlyWholeShortSentenceNeverCutNegationAndRawRemains() {
        val long = "声音偏低，原因不明。" + "其余观察".repeat(30)
        assertEquals("声音偏低，原因不明。", compactCallObservation(long))
        assertNull(compactCallObservation("不确定的长句".repeat(30)))
        val source = message(long)
        assertEquals("【声音补充】声音偏低，原因不明。", (source.withVoiceNoteTranscripts().parts[1] as UIMessagePart.Text).text)
        assertEquals(long, (source.parts[1] as UIMessagePart.Audio).metadata!![AUDIO_OBSERVATION_KEY]!!.jsonObject["observation"]!!.jsonPrimitive.content)
    }

    @Test fun decimalAbbreviationAndLineWrapAreNotReliableSentenceBoundaries() {
        val noReliableBoundary = listOf(
            "声音在1.5秒处有短暂停顿，" + "后续原因无法确定".repeat(15),
            "语速较慢\n但" + "原因无法确定".repeat(20),
            "Mr. Speaker has a slight pause and " + "the reason is unknown ".repeat(8),
            "A long English observation with no reliable sentence boundary ".repeat(4),
        )
        noReliableBoundary.forEach { assertNull(it, compactCallObservation(it)) }
        assertEquals("声音在1.5秒处有停顿，原因不明。", compactCallObservation(
            "声音在1.5秒处有停顿，原因不明。" + "后续补充".repeat(20)))
    }

    @Test fun usableExternalNoteSuppressesLocalDuplicateButFailureLeavesLocalFallback() = runBlocking {
        val active = OrbisVoiceCallRecord(id, "conversation", "assistant", 0, status = OrbisVoiceCallStatus.ACTIVE)
        val external = listOf(message("说话者声音较轻。"))
        assertSame(external, projectActiveVoiceCallAcoustics(external, "assistant", { error("external note already usable") },
            { _, _ -> error("must not claim duplicate local note") }))
        var claims = 0
        val failure = listOf(message("", "failed"))
        val fallback = projectActiveVoiceCallAcoustics(failure, "assistant", { active }, { _, _ -> claims++; "[通话测量] 合成音量线索" })
        assertEquals(1, claims); assertEquals(3, fallback.single().parts.size)
        assertEquals(2, fallback.single().withVoiceNoteTranscripts().parts.size)
    }
}
