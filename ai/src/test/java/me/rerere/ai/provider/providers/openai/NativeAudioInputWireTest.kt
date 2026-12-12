package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES
import me.rerere.ai.util.detectAudioFormatFromBytes
import me.rerere.ai.util.encodeWireAudio
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.PI
import kotlin.math.sin

/** Offline wire serialization tests for native current-turn audio input (synthetic audio only). */
class NativeAudioInputWireTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val client = OkHttpClient()
    private val stProvider = ProviderSetting.OpenAI(
        baseUrl = "https://st-gateway.example.invalid/v1",
        apiKey = "synthetic-redacted-key",
    )

    private fun writeSyntheticWav(name: String = "synthetic-tone.wav", durationMs: Int = 120): File {
        val sampleRate = 16_000
        val sampleCount = (sampleRate * durationMs) / 1000
        val pcm = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val angle = 2.0 * PI * 440.0 * i / sampleRate
            pcm.putShort((sin(angle) * 8000.0).toInt().toShort())
        }
        val pcmBytes = pcm.array()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcmBytes.size)
        header.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(1)
        header.putInt(sampleRate)
        header.putInt(sampleRate * 2)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcmBytes.size)
        return tempFolder.newFile(name).apply { writeBytes(header.array() + pcmBytes) }
    }

    private fun writeSyntheticMp3(name: String = "synthetic-frame.mp3"): File {
        // Minimal ID3v2 header + valid MPEG1 Layer3 frame sync bytes (pure synthetic fixture).
        val bytes = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
            0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64.toByte(),
            0x00, 0x00, 0x00, 0x00,
        )
        return tempFolder.newFile(name).apply { writeBytes(bytes) }
    }

    private fun buildOpenAiRequest(messages: List<UIMessage>, params: TextGenerationParams): JsonObject {
        val api = ChatCompletionsAPI(client, KeyRoulette.default())
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return method.invoke(api, messages, params, stProvider, true) as JsonObject
    }

    private fun buildGoogleRequest(messages: List<UIMessage>, params: TextGenerationParams): JsonObject {
        val provider = GoogleProvider(client)
        val method = GoogleProvider::class.java.getDeclaredMethod(
            "buildCompletionRequestBody",
            List::class.java,
            TextGenerationParams::class.java,
        ).apply { isAccessible = true }
        return method.invoke(provider, messages, params) as JsonObject
    }

    @Test
    fun modelSupportsAudioInputDefaultsToFalse() {
        val model = Model(modelId = "gemini-4-argon")
        assertFalse(model.supportsAudioInput)
    }

    @Test
    fun detectAudioFormatAndWireLimitGuardWorkAccurately() {
        val wav = writeSyntheticWav()
        val mp3 = writeSyntheticMp3()
        assertEquals("wav", detectAudioFormatFromBytes(wav.readBytes(), wav.name))
        assertEquals("mp3", detectAudioFormatFromBytes(mp3.readBytes(), mp3.name))

        val encodedWav = UIMessagePart.Audio(wav.toURI().toString()).encodeWireAudio().getOrThrow()
        assertEquals("wav", encodedWav.format)
        assertEquals("audio/wav", encodedWav.mimeType)
        assertEquals(Base64.getEncoder().encodeToString(wav.readBytes()), encodedWav.base64)
        assertFalse(encodedWav.base64.startsWith("data:"))

        val encodedMp3 = UIMessagePart.Audio(mp3.toURI().toString()).encodeWireAudio().getOrThrow()
        assertEquals("mp3", encodedMp3.format)
        assertEquals("audio/mpeg", encodedMp3.mimeType)

        // Exact 1.2 MiB (1,258,291 bytes) boundary check aligned with ST.
        assertEquals(1_258_291L, ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES)
        val exactLimit = tempFolder.newFile("exact-limit.wav").apply {
            val header = wav.readBytes().copyOf(44)
            writeBytes(header + ByteArray(ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES.toInt() - header.size))
        }
        assertEquals(1_258_291L, exactLimit.length())
        assertTrue(UIMessagePart.Audio(exactLimit.toURI().toString()).encodeWireAudio().isSuccess)

        val oversizedByOne = tempFolder.newFile("oversized.wav").apply {
            val header = wav.readBytes().copyOf(44)
            writeBytes(header + ByteArray(ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES.toInt() - header.size + 1))
        }
        assertEquals(1_258_292L, oversizedByOne.length())
        assertTrue(UIMessagePart.Audio(oversizedByOne.toURI().toString()).encodeWireAudio().isFailure)
    }

    @Test
    fun openAiChatCompletionsEmitsInputAudioOnlyWhenDualEnabledAndOnUserRole() {
        val wav = writeSyntheticWav("user-turn.wav")
        val mp3 = writeSyntheticMp3("assistant-must-never-send.mp3")
        val messages = listOf(
            UIMessage.system("system prompt"),
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text("[语音条转写] 合成测试语音"),
                    UIMessagePart.Audio(wav.toURI().toString()),
                ),
            ),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Text("assistant reply"),
                    UIMessagePart.Audio(mp3.toURI().toString()),
                ),
            ),
        )

        // Enabled: user message includes both text and input_audio; assistant never emits input_audio.
        val enabledParams = TextGenerationParams(
            model = Model(modelId = "gemini-4-argon", supportsAudioInput = true),
            enableNativeAudioInput = true,
        )
        val enabledBody = buildOpenAiRequest(messages, enabledParams)
        val wireMessages = enabledBody["messages"]!!.jsonArray
        val userContent = wireMessages[1].jsonObject["content"]!!.jsonArray
        assertEquals(2, userContent.size)
        assertEquals("text", userContent[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("[语音条转写] 合成测试语音", userContent[0].jsonObject["text"]!!.jsonPrimitive.content)
        val audioBlock = userContent[1].jsonObject
        assertEquals("input_audio", audioBlock["type"]!!.jsonPrimitive.content)
        val inputAudio = audioBlock["input_audio"]!!.jsonObject
        assertEquals("wav", inputAudio["format"]!!.jsonPrimitive.content)
        assertEquals(Base64.getEncoder().encodeToString(wav.readBytes()), inputAudio["data"]!!.jsonPrimitive.content)
        assertFalse(wireMessages[2].toString().contains("input_audio"))

        // Disabled via model flag: zero input_audio anywhere.
        val modelOffParams = TextGenerationParams(
            model = Model(modelId = "gemini-4-argon", supportsAudioInput = false),
            enableNativeAudioInput = true,
        )
        assertFalse(buildOpenAiRequest(messages, modelOffParams).toString().contains("input_audio"))

        // Disabled via assistant/request gate even when model supports audio: zero input_audio anywhere.
        val assistantOffParams = TextGenerationParams(
            model = Model(modelId = "gemini-4-argon", supportsAudioInput = true),
            enableNativeAudioInput = false,
        )
        assertFalse(buildOpenAiRequest(messages, assistantOffParams).toString().contains("input_audio"))
    }

    @Test
    fun googleProviderUsesDetectedMimeTypeForWavAndMp3() {
        val wav = writeSyntheticWav("google-wav.wav")
        val mp3 = writeSyntheticMp3("google-mp3.mp3")
        val params = TextGenerationParams(
            model = Model(modelId = "gemini-3.8-flash", supportsAudioInput = true),
            enableNativeAudioInput = true,
        )
        val body = buildGoogleRequest(
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(
                        UIMessagePart.Text("listen"),
                        UIMessagePart.Audio(wav.toURI().toString()),
                        UIMessagePart.Audio(mp3.toURI().toString()),
                    ),
                )
            ),
            params = params,
        )
        val parts = body["contents"]!!.jsonArray.single().jsonObject["parts"]!!.jsonArray
        assertEquals(3, parts.size)
        assertEquals("audio/wav", parts[1].jsonObject["inlineData"]!!.jsonObject["mimeType"]!!.jsonPrimitive.content)
        assertEquals("audio/mpeg", parts[2].jsonObject["inlineData"]!!.jsonObject["mimeType"]!!.jsonPrimitive.content)
    }

    @Test
    fun audioOnlyUserMessageDoesNotEmitEmptyContentArrayWhenDisabled() {
        val wav = writeSyntheticWav("audio-only.wav")
        val params = TextGenerationParams(
            model = Model(modelId = "deepseek-chat", supportsAudioInput = false),
            enableNativeAudioInput = false,
        )
        val body = buildOpenAiRequest(
            messages = listOf(
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Audio(wav.toURI().toString())))
            ),
            params = params,
        )
        val content = body["messages"]!!.jsonArray.single().jsonObject["content"]!!
        assertFalse(content is JsonArray && content.isEmpty())
    }
}
