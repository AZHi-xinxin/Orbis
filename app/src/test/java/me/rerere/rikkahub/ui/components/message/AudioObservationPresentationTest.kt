package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.audioanalysis.AUDIO_OBSERVATION_KEY
import org.junit.Assert.*
import org.junit.Test

class AudioObservationPresentationTest {
    private fun audio(status: String = "completed", extra: JsonObjectBuilder.() -> Unit = {}) =
        UIMessagePart.Audio("file:///synthetic/voice.wav", buildJsonObject {
            put("transcript", "原识别，不覆盖。")
            put("acoustic_v1", buildJsonObject { put("source", "existing") })
            put(AUDIO_OBSERVATION_KEY, buildJsonObject {
                put("schema", 1); put("status", status); put("model_name", "合成原声模型")
                put("observation", "听到停顿；不能确认原因。")
                put("transcript", "我、我…不，先等等。")
                extra()
            })
        })

    @Test fun readOnlyViewPreservesOriginalTranscriptMetadataAndLiteralText() {
        val part = audio { put("observation", "<script>literal</script>\n[不确定]") }
        val before = part.metadata.toString()
        val view = part.audioObservationPresentation()!!
        assertEquals("<script>literal</script>\n[不确定]", view.observation)
        assertEquals("我、我…不，先等等。", view.transcript)
        assertEquals("合成原声模型", view.source)
        assertEquals(before, part.metadata.toString())
        assertEquals("原识别，不覆盖。", part.metadata!!["transcript"]!!.jsonPrimitive.content)
    }

    @Test fun failureAndUnconfirmedNeverPresentPrivateErrorOrInventObservation() {
        for (status in listOf("failed", "unconfirmed")) {
            val view = audio(status) { put("error_code", "synthetic_key_or_private_path") }.audioObservationPresentation()!!
            assertNull(view.observation); assertNull(view.transcript)
            assertFalse(view.statusText.contains("synthetic_key_or_private_path"))
            assertTrue(view.statusText.contains("原文字"))
        }
    }

    @Test fun oldOrUnknownMetadataHasNoViewAndOversizedFieldsAreNotRendered() {
        assertNull(UIMessagePart.Audio("synthetic").audioObservationPresentation())
        assertNull(audio { put("schema", 2) }.audioObservationPresentation())
        assertNull(audio("unknown").audioObservationPresentation())
        val view = audio { put("observation", "x".repeat(1201)); put("transcript", "x".repeat(32001)) }.audioObservationPresentation()!!
        assertNull(view.observation); assertNull(view.transcript)
    }

    @Test fun localDigitalSilenceIsNotAttributedToModelInference() {
        val view = audio { put("origin", "pcm_zero_test") }.audioObservationPresentation()!!
        assertEquals("本机数字静音检测", view.source)
        assertFalse(view.statusText.contains("合成原声模型"))
    }
}
