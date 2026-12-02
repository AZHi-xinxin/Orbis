package me.rerere.rikkahub.data.orbis.audioanalysis

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata
import me.rerere.rikkahub.data.model.pcm16MonoWav
import me.rerere.rikkahub.data.model.withVoiceNoteTranscripts
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.Collections
import java.util.UUID
import kotlin.concurrent.thread

/** Emulator-only, synthetic audio and loopback HTTP. No installed .dev state or paid endpoint. */
@RunWith(AndroidJUnit4::class)
class AudioAnalysisManagedWireDeviceTest {
    @Test fun managedAudioSettingsAndRealLoopbackStaySingleShot() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "org.orbis.agent.bodylab")
        check(android.os.Build.FINGERPRINT.startsWith("google/sdk_gphone") || android.os.Build.FINGERPRINT.startsWith("Android/sdk"))
        val fixture = File(context.noBackupFilesDir, "audio-analysis-test-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            for (google in listOf(false, true)) Peer(google).use { peer ->
                val root = File(fixture, if (google) "google" else "qwen").apply { mkdirs() }
                val wav = pcm16MonoWav(ByteArray(3200).also { it[2] = 4 }, 16000)
                val source = File(root, "upload/synthetic.wav").apply { parentFile.mkdirs(); writeBytes(wav) }
                val model = Model(modelId = if (google) "gemini-4-hydrogen" else "qwen3.8-omni-flash", displayName = "Synthetic audio model")
                val provider = if (google) ProviderSetting.Google(models = listOf(model), baseUrl = peer.url,
                    apiKey = "synthetic-google-key") else ProviderSetting.OpenAI(models = listOf(model), baseUrl = peer.url,
                    apiKey = "synthetic-qwen-key")
                val assistant = Assistant(orbisAudioAnalysisEnabled = true)
                val settings = Settings(providers = listOf(provider), orbisAudioAnalysisModelId = model.id)
                val config = OrbisAudioAnalysis.captureConfig(settings, assistant)
                assertNotNull(config); assertTrue(hasSupportedAudioAnalysisModel(settings))
                val message = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("synthetic user text"),
                    UIMessagePart.Audio(source.toURI().toString(), orbisVoiceNoteMetadata("人类已编辑", "原ASR", noteId = "synthetic-note"))))
                val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns { host ->
                    check(host == "127.0.0.1"); listOf(InetAddress.getByName("127.0.0.1"))
                }.addInterceptor { chain -> check(chain.request().url.host == "127.0.0.1"); chain.proceed(chain.request()) }.build()
                val transport = HttpAudioAnalysisTransport(client)
                val tasks = File(root, "tasks")
                val core = AudioAnalysisCoordinator(tasks, root, transport)
                assertSame(message, core.prepare(OrbisAudioAnalysis.captureConfig(settings, assistant.copy(orbisAudioAnalysisEnabled = false)), "c", message))
                assertEquals(0, peer.requests.size)
                val prepared = core.prepare(config, "c", message)
                assertEquals(1, peer.requests.size)
                val metadata = (prepared.parts[1] as UIMessagePart.Audio).metadata!![AUDIO_OBSERVATION_KEY]!!.jsonObject
                assertEquals("completed", metadata["status"]!!.jsonPrimitive.content)
                assertEquals(audioSha256(wav), metadata["source_sha256"]!!.jsonPrimitive.content)
                assertEquals(message.parts[0], prepared.parts[0]); assertArrayEquals(wav, source.readBytes())
                assertEquals("人类已编辑", (prepared.parts[1] as UIMessagePart.Audio).metadata!!["transcript"]!!.jsonPrimitive.content)
                assertEquals(prepared, AudioAnalysisCoordinator(tasks, root, transport).prepare(config, "c", message))
                repeat(4) {
                    val text = (prepared.withVoiceNoteTranscripts().parts[1] as UIMessagePart.Text).text
                    assertTrue(text.contains("人类已编辑")); assertTrue(text.contains("停顿一次，原因不明。")); assertTrue(text.contains("我、我是说……"))
                }
                assertEquals(1, peer.requests.size)
                val (headers, bodyText) = peer.requests.single()
                assertEquals(if (google) "synthetic-google-key" else "Bearer synthetic-qwen-key",
                    headers[if (google) "x-goog-api-key" else "authorization"])
                val body = Json.parseToJsonElement(bodyText).jsonObject
                assertFalse(bodyText.contains("人类已编辑")); assertFalse(bodyText.contains("原ASR")); assertFalse(bodyText.contains("synthetic user text"))
                val encoded = if (google) body["contents"]!!.jsonArray.single().jsonObject["parts"]!!.jsonArray[1]
                    .jsonObject["inlineData"]!!.jsonObject["data"]!!.jsonPrimitive.content
                    else body["messages"]!!.jsonArray.single().jsonObject["content"]!!.jsonArray[1]
                        .jsonObject["input_audio"]!!.jsonObject["data"]!!.jsonPrimitive.content.substringAfter("base64,")
                assertArrayEquals(wav, java.util.Base64.getDecoder().decode(encoded))
                // Simulate a process ending with a durable started receipt, never replay its request.
                val taskFile = tasks.listFiles()!!.single { it.extension == "json" }
                val prior = Json.parseToJsonElement(taskFile.readText()).jsonObject
                taskFile.writeText(JsonObject(prior + ("status" to JsonPrimitive("started"))).toString())
                val unknown = AudioAnalysisCoordinator(tasks, root, transport).prepare(config, "c", message)
                assertEquals("unconfirmed", (unknown.parts[1] as UIMessagePart.Audio).metadata!![AUDIO_OBSERVATION_KEY]!!.jsonObject["status"]!!.jsonPrimitive.content)
                assertEquals(1, peer.requests.size)
                peer.failure?.let { throw AssertionError("Loopback peer failed", it) }
            }
        } finally { fixture.deleteRecursively() }
    }

    private class Peer(google: Boolean) : Closeable {
        private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${server.localPort}/v1"
        val requests = Collections.synchronizedList(mutableListOf<Pair<Map<String, String>, String>>())
        @Volatile var failure: Throwable? = null
        @Volatile private var closed = false
        private val worker = thread(isDaemon = true, name = "audio-analysis-loopback") {
            try { while (!closed) server.accept().use { socket ->
                socket.soTimeout = 5000
                val input = socket.getInputStream().buffered()
                fun line(): String {
                    val out = java.io.ByteArrayOutputStream()
                    while (true) { val byte = input.read(); check(byte >= 0); if (byte == 10) break
                        check(out.size() < 16_384); if (byte != 13) out.write(byte) }
                    return out.toString("UTF-8")
                }
                check(line().startsWith("POST "))
                val headers = mutableMapOf<String, String>()
                while (true) { val line = line(); if (line.isEmpty()) break
                    headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim() }
                val length = headers.getValue("content-length").toInt(); check(length in 1..100_000)
                val bytes = ByteArray(length); var offset = 0
                while (offset < length) { val count = input.read(bytes, offset, length - offset); check(count > 0); offset += count }
                requests += headers.toMap() to String(bytes, Charsets.UTF_8)
                val answer = """{"observation":"停顿一次，原因不明。","transcript":"我、我是说……"}"""
                val response = buildJsonObject {
                    if (google) put("candidates", buildJsonArray { add(buildJsonObject { put("finishReason", "STOP")
                        put("content", buildJsonObject { put("parts", buildJsonArray { add(buildJsonObject { put("text", answer) }) }) }) }) })
                    else put("choices", buildJsonArray { add(buildJsonObject { put("finish_reason", "stop")
                        put("message", buildJsonObject { put("content", answer) }) }) })
                }.toString().toByteArray()
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${response.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(response); flush()
                }
            } } catch (e: Throwable) { if (!closed) failure = e }
        }
        override fun close() { closed = true; server.close(); worker.join(2000) }
    }
}
