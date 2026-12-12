package me.rerere.tts.provider.providers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.provider.TTSProviderSetting
import org.junit.Assert.*
import org.junit.Test

class VolcengineTTS3ProviderTest {
    private val setting = TTSProviderSetting.Volcengine3(
        apiKey = "test-v3-key",
        voiceId = "multi_female_tuanzi_v3_uranus_bigtts",
    )

    @Test fun requestUsesOfficialEndpointHeadersAndMp3Body() {
        val request = volcengineTts3Request(setting, "[开心]你好，豆包 3.0！")
        assertEquals("https://voice.cn-beijing.volces.com/api/v3/text-to-speech/multi_female_tuanzi_v3_uranus_bigtts/streaming", request.url.toString())
        assertEquals("test-v3-key", request.header("X-Api-Key"))
        assertNotNull(request.header("X-Request-Id"))
        assertNull(request.header("X-Api-Resource-Id"))

        val buf = okio.Buffer()
        request.body!!.writeTo(buf)
        val body = Json.parseToJsonElement(buf.readUtf8()).jsonObject
        assertEquals("[开心]你好，豆包 3.0！", body.getValue("text").jsonPrimitive.content)
        assertEquals("doubao-seed-tts-3.0", body.getValue("model_id").jsonPrimitive.content)
        assertEquals("auto", body.getValue("language_code").jsonPrimitive.content)
        assertTrue(body.getValue("enable_inline_tag").jsonPrimitive.boolean)
        assertFalse(body.getValue("enable_subtitle").jsonPrimitive.boolean)

        val out = body.getValue("output_format").jsonObject
        assertEquals("mp3", out.getValue("format").jsonPrimitive.content)
        assertEquals(24000, out.getValue("sample_rate").jsonPrimitive.int)
        assertEquals(64000, out.getValue("bit_rate").jsonPrimitive.int)

        val vs = body.getValue("voice_settings").jsonObject
        assertEquals(1.0, vs.getValue("speed").jsonPrimitive.double, 1e-6)
        assertEquals(1.0, vs.getValue("volume").jsonPrimitive.double, 1e-6)
        assertEquals(0, vs.getValue("pitch").jsonPrimitive.int)
        assertFalse(vs.getValue("fidelity_boost").jsonPrimitive.boolean)
        assertFalse(vs.containsKey("similarity_boost"))
        assertFalse(vs.containsKey("instructions"))
    }

    @Test fun pcmOmitsBitRateAndClonedOptionsAndInstructionsIncluded() {
        val custom = setting.copy(
            voiceId = "clone/voice id?x=1",
            format = "pcm",
            sampleRate = 16000,
            bitRate = 160000,
            speed = 1.25f,
            volume = 0.9f,
            pitch = -3,
            fidelityBoost = true,
            similarityBoost = true,
            instructions = "温柔自然\n语调轻快",
            dialectBoost = true,
            languageCode = "zh-CN-x-sichuan",
            enableInlineTag = false,
        )
        val request = volcengineTts3Request(custom, "测试一下")
        // voice_id must be encoded as a single path segment (no traversal or query injection)
        assertEquals(listOf("api", "v3", "text-to-speech", "clone/voice id?x=1", "streaming"), request.url.pathSegments)
        assertNull(request.url.query)

        val buf = okio.Buffer()
        request.body!!.writeTo(buf)
        val body = Json.parseToJsonElement(buf.readUtf8()).jsonObject
        val out = body.getValue("output_format").jsonObject
        assertEquals("pcm", out.getValue("format").jsonPrimitive.content)
        assertEquals(16000, out.getValue("sample_rate").jsonPrimitive.int)
        assertFalse(out.containsKey("bit_rate"))

        val vs = body.getValue("voice_settings").jsonObject
        assertEquals(-3, vs.getValue("pitch").jsonPrimitive.int)
        assertTrue(vs.getValue("fidelity_boost").jsonPrimitive.boolean)
        assertTrue(vs.getValue("similarity_boost").jsonPrimitive.boolean)
        assertTrue(vs.getValue("dialect_boost").jsonPrimitive.boolean)
        assertEquals(listOf("温柔自然", "语调轻快"), vs.getValue("instructions").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("zh-CN-x-sichuan", body.getValue("language_code").jsonPrimitive.content)
        assertFalse(body.getValue("enable_inline_tag").jsonPrimitive.boolean)
    }

    @Test fun mp3At8kHzForces64kBitRate() {
        val request = volcengineTts3Request(setting.copy(format = "mp3", sampleRate = 8000, bitRate = 160000), "hello")
        val buf = okio.Buffer()
        request.body!!.writeTo(buf)
        val out = Json.parseToJsonElement(buf.readUtf8()).jsonObject.getValue("output_format").jsonObject
        assertEquals(64000, out.getValue("bit_rate").jsonPrimitive.int)
    }

    @Test fun decoderParsesJsonlEventsAndCompletesCleanly() {
        val decoder = VolcengineTts3Decoder(setting.copy(format = "pcm"))
        assertNull(decoder.decodeLine(""))
        assertNull(decoder.decodeLine("""{"event":"ready","session_id":"sess-1"}"""))
        val chunk1 = decoder.decodeLine("""{"event":"audio","audio":"AQI="}""")
        assertNotNull(chunk1)
        assertArrayEquals(byteArrayOf(1, 2), chunk1!!.data)
        assertEquals(AudioFormat.PCM, chunk1.format)
        assertFalse(chunk1.isLast)
        assertNull(decoder.decodeLine("""{"event":"alignment","text":"hi","words":[]}"""))
        val finalChunk = decoder.decodeLine("""{"event":"final","is_final":true,"reason":"TTS_STREAM_FINAL_REASON_CLOSED"}""")
        assertNotNull(finalChunk)
        assertTrue(finalChunk!!.isLast)
        assertTrue(decoder.finished)
    }

    @Test fun decoderFailsClosedOnErrorsEmptyAudioOddPcmAndMalformedJson() {
        val cases = listOf(
            "not-json",
            """{"event":"audio","audio":"%%%"}""",
            """{"event":"final","is_final":true,"reason":"TTS_STREAM_FINAL_REASON_CLOSED"}""",
            """{"event":"error","error":{"type":"authentication_error","code":"invalid_api_key","message":"secret_leak_xyz"}}""",
        )
        for (line in cases) {
            val err = runCatching { VolcengineTts3Decoder(setting).decodeLine(line) }.exceptionOrNull()
            assertNotNull("Expected failure for: $line", err)
            assertFalse(err!!.message.orEmpty().contains("secret_leak_xyz"))
        }

        val oddPcm = VolcengineTts3Decoder(setting.copy(format = "pcm"))
        assertNotNull(oddPcm.decodeLine("""{"event":"audio","audio":"AQ=="}"""))
        assertTrue(runCatching { oddPcm.decodeLine("""{"event":"final","is_final":true,"reason":"TTS_STREAM_FINAL_REASON_CLOSED"}""") }.isFailure)
    }

    @Test fun rejectsInsecureUrlsBlankCredsAndInvalidRanges() {
        assertTrue(runCatching { volcengineTts3Request(setting.copy(baseUrl = "http://voice.cn-beijing.volces.com"), "hi") }.isFailure)
        assertTrue(runCatching { volcengineTts3Request(setting.copy(baseUrl = "https://u:p@voice.cn-beijing.volces.com"), "hi") }.isFailure)
        assertTrue(runCatching { volcengineTts3Request(setting.copy(apiKey = ""), "hi") }.isFailure)
        assertTrue(runCatching { volcengineTts3Request(setting.copy(voiceId = ""), "hi") }.isFailure)
        assertTrue(runCatching { volcengineTts3Request(setting, "a".repeat(10_001)) }.isFailure)
        assertTrue(runCatching { volcengineTts3Request(setting.copy(speed = 2.5f), "hi") }.isFailure)
        assertTrue(runCatching { volcengineTts3Request(setting.copy(pitch = 13), "hi") }.isFailure)
    }

    @Test fun promptGuidanceMatchesInlineTagAndFidelityMode() {
        val provider = VolcengineTTS3Provider()
        assertEquals("", provider.promptGuidanceFor(setting.copy(enableInlineTag = false)))
        val g82 = provider.promptGuidanceFor(setting.copy(enableInlineTag = true, fidelityBoost = false))
        assertTrue(g82.contains("82") && g82.contains("[轻柔发声]") && g82.contains("[开心]"))
        val g36 = provider.promptGuidanceFor(setting.copy(enableInlineTag = true, fidelityBoost = true))
        assertTrue(g36.contains("36") && g36.contains("[开心]") && !g36.contains("[轻柔发声]"))
    }

    @Test fun serializationRoundTripAndTypesRegistration() {
        assertTrue(TTSProviderSetting.Types.contains(TTSProviderSetting.Volcengine3::class))
        val encoded = Json.encodeToString(TTSProviderSetting.serializer(), setting)
        assertTrue(encoded.contains("volcengine-tts-3.0"))
        val decoded = Json.decodeFromString(TTSProviderSetting.serializer(), encoded) as TTSProviderSetting.Volcengine3
        assertEquals(setting, decoded)
    }
}
