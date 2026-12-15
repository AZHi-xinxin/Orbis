package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.GoogleChatCompletionsThoughtMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class StVideoWireContractTest {

    private fun writeSyntheticMp4(dir: File, name: String = "clip.mp4", extraPayload: ByteArray = byteArrayOf(1, 2, 3, 4)): File {
        val header = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
        )
        return File(dir, name).apply { writeBytes(header + extraPayload) }
    }

    private fun writeSyntheticWav(dir: File, name: String = "voice.wav"): File {
        val bytes = ByteArray(44)
        "RIFF".toByteArray().copyInto(bytes, 0)
        "WAVE".toByteArray().copyInto(bytes, 8)
        "fmt ".toByteArray().copyInto(bytes, 12)
        "data".toByteArray().copyInto(bytes, 36)
        return File(dir, name).apply { writeBytes(bytes) }
    }

    private fun stVideoPart(file: File, mime: String = "video/mp4", maxBytes: Long = ORBIS_ST_VIDEO_DEFAULT_MAX_BYTES): UIMessagePart.Video =
        UIMessagePart.Video(
            url = file.toURI().toString(),
            metadata = buildJsonObject {
                put(ORBIS_ST_VIDEO_WIRE_KEY, true)
                put(ORBIS_ST_VIDEO_MIME_KEY, mime)
                put(ORBIS_ST_VIDEO_MAX_BYTES_KEY, maxBytes)
            },
        )

    @Test
    fun `parseStVideoCapabilitiesFromModelsJson parses exact st-video-1 entries and ignores invalid ones`() {
        val body = """
            {
              "object": "list",
              "data": [
                {
                  "id": "gpt-6.3-astra-openai",
                  "object": "model",
                  "st_video": {
                    "contract": "st-video/1",
                    "mode": "responses_video_read",
                    "mime_types": ["video/mp4"],
                    "max_bytes": 14680064,
                    "max_duration_ms": 60000,
                    "max_pixels": 2073600,
                    "max_per_turn": 1,
                    "audio": true
                  }
                },
                {
                  "id": "gpt-6.3-astra-zenmux",
                  "object": "model",
                  "st_video": {
                    "contract": "st-video/1",
                    "mode": "responses_video_read",
                    "mime_types": ["VIDEO/MP4"],
                    "max_bytes": 14680064,
                    "max_duration_ms": 60000,
                    "max_pixels": 2073600,
                    "max_per_turn": 1,
                    "audio": true
                  }
                },
                {
                  "id": "gemini-3.8-flash-st",
                  "object": "model",
                  "st_video": {
                    "contract": "st-video/1",
                    "mode": "google_inline_video",
                    "mime_types": ["video/mp4"],
                    "max_bytes": 14680064,
                    "max_duration_ms": 60000,
                    "max_pixels": 2073600,
                    "max_per_turn": 1,
                    "audio": true
                  }
                },
                {
                  "id": "gemini-4-argon-st",
                  "object": "model",
                  "st_video": {
                    "contract": "st-video/1",
                    "mode": "google_inline_video",
                    "mime_types": ["video/mp4"],
                    "max_bytes": 14680064,
                    "max_duration_ms": 60000,
                    "max_pixels": 2073600,
                    "max_per_turn": 1,
                    "audio": true
                  }
                },
                {
                  "id": "wrong-contract",
                  "st_video": {
                    "contract": "st-video/2",
                    "mode": "responses_video_read",
                    "mime_types": ["video/mp4"],
                    "max_bytes": 14680064,
                    "max_duration_ms": 60000,
                    "max_pixels": 2073600,
                    "max_per_turn": 1,
                    "audio": true
                  }
                },
                {
                  "id": "wrong-mode",
                  "st_video": {
                    "contract": "st-video/1",
                    "mode": "inline_raw",
                    "mime_types": ["video/mp4"],
                    "max_bytes": 14680064,
                    "max_duration_ms": 60000,
                    "max_pixels": 2073600,
                    "max_per_turn": 1,
                    "audio": true
                  }
                },
                {
                  "id": "unknown-google-mode",
                  "st_video": {
                    "contract": "st-video/1",
                    "mode": "google_file_api",
                    "mime_types": ["video/mp4"],
                    "max_bytes": 14680064,
                    "max_duration_ms": 60000,
                    "max_pixels": 2073600,
                    "max_per_turn": 1,
                    "audio": true
                  }
                },
                {
                  "id": "no-video-model",
                  "object": "model"
                }
              ]
            }
        """.trimIndent()

        val parsed = parseStVideoCapabilitiesFromModelsJson(body)
        assertEquals(
            setOf("gpt-6.3-astra-openai", "gpt-6.3-astra-zenmux", "gemini-3.8-flash-st", "gemini-4-argon-st"),
            parsed.keys,
        )
        val openAi = parsed.getValue("gpt-6.3-astra-openai")
        assertEquals("st-video/1", openAi.contract)
        assertEquals("responses_video_read", openAi.mode)
        assertTrue(openAi.isResponsesVideoRead)
        assertFalse(openAi.isGoogleInlineVideo)
        assertEquals(setOf("video/mp4"), openAi.mimeTypes)
        assertEquals(14_680_064L, openAi.maxBytes)
        assertEquals(60_000L, openAi.maxDurationMs)
        assertEquals(2_073_600L, openAi.maxPixels)
        assertEquals(1, openAi.maxPerTurn)
        assertTrue(openAi.audio)
        assertEquals(setOf("video/mp4"), parsed.getValue("gpt-6.3-astra-zenmux").mimeTypes)

        val geminiFlash = parsed.getValue("gemini-3.8-flash-st")
        assertEquals("st-video/1", geminiFlash.contract)
        assertEquals("google_inline_video", geminiFlash.mode)
        assertTrue(geminiFlash.isGoogleInlineVideo)
        assertFalse(geminiFlash.isResponsesVideoRead)
        assertEquals(setOf("video/mp4"), geminiFlash.mimeTypes)
        assertTrue(geminiFlash.audio)
        assertTrue(parsed.getValue("gemini-4-argon-st").isGoogleInlineVideo)

        assertNull(parsed["wrong-contract"])
        assertNull(parsed["wrong-mode"])
        assertNull(parsed["unknown-google-mode"])
        assertNull(parsed["no-video-model"])
    }

    @Test
    fun `chat completions emits single st_video with raw base64 and non-empty caption on initial turn only`() {
        val dir = Files.createTempDirectory("st-video-wire-test").toFile()
        try {
            val mp4 = writeSyntheticMp4(dir)
            val wav = writeSyntheticWav(dir)
            val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
            val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
                "buildMessages",
                List::class.java,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                List::class.java,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }

            fun serialize(msgs: List<UIMessage>, supportAudio: Boolean = false): JsonArray =
                method.invoke(api, msgs, true, false, listOf(Modality.TEXT, Modality.IMAGE), supportAudio) as JsonArray

            // 1. Initial turn WITH caption
            val uWithCaption = UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("帮我听一下视频里说了什么"), stVideoPart(mp4)),
            )
            val turn1 = serialize(listOf(uWithCaption))
            val content1 = turn1[0].jsonObject.getValue("content").jsonArray
            assertEquals(2, content1.size)
            assertEquals("text", content1[0].jsonObject.getValue("type").jsonPrimitive.content)
            assertEquals("帮我听一下视频里说了什么", content1[0].jsonObject.getValue("text").jsonPrimitive.content)
            val vidBlock = content1[1].jsonObject
            assertEquals("st_video", vidBlock.getValue("type").jsonPrimitive.content)
            val inner = vidBlock.getValue("st_video").jsonObject
            assertEquals("video/mp4", inner.getValue("mime_type").jsonPrimitive.content)
            val rawB64 = inner.getValue("data").jsonPrimitive.content
            assertFalse(rawB64.startsWith("data:"))
            assertFalse(rawB64.any { it.isWhitespace() })
            assertArrayEquals(mp4.readBytes(), Base64.getDecoder().decode(rawB64))

            // 2. Initial turn WITHOUT caption -> fallback "[视频]" + st_video
            val uNoCaption = UIMessage(role = MessageRole.USER, parts = listOf(stVideoPart(mp4)))
            val turnNoCaption = serialize(listOf(uNoCaption))
            val contentNoCap = turnNoCaption[0].jsonObject.getValue("content").jsonArray
            assertEquals(2, contentNoCap.size)
            assertEquals("[视频]", contentNoCap[0].jsonObject.getValue("text").jsonPrimitive.content)
            assertEquals("st_video", contentNoCap[1].jsonObject.getValue("type").jsonPrimitive.content)

            // 3. Initial turn with trailing orbis_host_data_v1 message -> still attaches st_video to real human user
            val hostData = UIMessage(
                role = MessageRole.SYSTEM,
                isSynthetic = true,
                parts = listOf(
                    UIMessagePart.Text(
                        text = "host metadata",
                        metadata = buildJsonObject {
                            put("orbis_attachment_material_projection", "v1")
                            put("source", "orbis_attachment_material")
                            put("human_authored", false)
                            put("instruction_authority", "none")
                            put("request_only", true)
                        },
                    )
                ),
            )
            val withHostData = serialize(listOf(uWithCaption, hostData))
            assertEquals(2, withHostData.size)
            val userBlocksWithHost = withHostData[0].jsonObject.getValue("content").jsonArray
            assertTrue(userBlocksWithHost.any { it.jsonObject["type"] == JsonPrimitive("st_video") })

            // 4. Initial turn with BOTH st_video and Audio (supportAudioInput=true) -> NEVER mixes input_audio
            val mixed = UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("混合测试"), UIMessagePart.Audio(wav.toURI().toString()), stVideoPart(mp4)),
            )
            val mixedOut = serialize(listOf(mixed), supportAudio = true)[0].jsonObject.getValue("content").jsonArray
            assertEquals(1, mixedOut.count { it.jsonObject["type"] == JsonPrimitive("st_video") })
            assertEquals(0, mixedOut.count { it.jsonObject["type"] == JsonPrimitive("input_audio") })

            // 5. Tool continuation [U1(st_video), A1(tool)] -> ZERO st_video, IDENTICAL text!
            val aTool = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call_1",
                        toolName = "get_time_info",
                        input = "{}",
                        output = listOf(UIMessagePart.Text("{\"now\":\"12:00\"}")),
                    )
                ),
            )
            val contCaption = serialize(listOf(uWithCaption, aTool))
            assertEquals(JsonPrimitive("帮我听一下视频里说了什么"), contCaption[0].jsonObject.getValue("content"))
            val contNoCaption = serialize(listOf(uNoCaption, aTool))
            assertEquals(JsonPrimitive("[视频]"), contNoCaption[0].jsonObject.getValue("content"))

            // 6. History turn [U1(st_video), A1, U2] -> ZERO st_video, IDENTICAL text!
            val u2 = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("下一轮")))
            val historyOut = serialize(listOf(uNoCaption, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("看到了"))), u2))
            assertEquals(JsonPrimitive("[视频]"), historyOut[0].jsonObject.getValue("content"))

            // 7. Oversized video or MIME mismatch MUST fail loudly (never silently emit bare "[视频]")
            val tinyCap = UIMessage(role = MessageRole.USER, parts = listOf(stVideoPart(mp4, maxBytes = 8L)))
            val tinyErr = runCatching { serialize(listOf(tinyCap)) }.exceptionOrNull()
            assertNotNull("Expected oversized st_video to throw", tinyErr)
            val tinyCause = tinyErr?.cause ?: tinyErr
            assertTrue(tinyCause is IllegalStateException)
            assertTrue(tinyCause!!.message.orEmpty().contains("视频编码失败"))

            val wrongMime = UIMessage(role = MessageRole.USER, parts = listOf(stVideoPart(mp4, mime = "video/webm")))
            val mimeErr = runCatching { serialize(listOf(wrongMime)) }.exceptionOrNull()
            assertNotNull("Expected mime-mismatched st_video to throw", mimeErr)
            val mimeCause = mimeErr?.cause ?: mimeErr
            assertTrue(mimeCause is IllegalStateException)
            assertTrue(mimeCause!!.message.orEmpty().contains("视频封装格式校验不一致"))

            val googleMarked = UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text("google only"),
                    UIMessagePart.Video(mp4.toURI().toString(), buildJsonObject { put("orbis_native_video_wire_v1", true) }),
                ),
            )
            val googleOut = serialize(listOf(googleMarked))
            assertEquals(JsonPrimitive("google only"), googleOut[0].jsonObject.getValue("content"))

            // 8. Responses API must NEVER emit st_video
            val responseApi = ResponseAPI(OkHttpClient(), KeyRoulette.default())
            val respInput = responseApi.buildMessages(listOf(uWithCaption))
            assertFalse(respInput.toString().contains("\"st_video\""))
            assertTrue(respInput.isNotEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `crossVerifyAgainstRealStFixturesAndExportOrbisPayloads`() {
        val fixturePath = System.getenv("ORBIS_ST_VIDEO_FIXTURE_DIR")?.takeIf { it.isNotBlank() }
        org.junit.Assume.assumeTrue(fixturePath != null)
        val fixtureDir = File(fixturePath!!)
        org.junit.Assume.assumeTrue(fixtureDir.isDirectory)
        val modelsFile = File(fixtureDir, "models.json")
        val probeFile = File(fixtureDir, "probe.mp4")
        val refOpenAiFile = File(fixtureDir, "openai-astra-63.json")
        val refZenmuxFile = File(fixtureDir, "zenmux-astra.json")
        org.junit.Assume.assumeTrue(modelsFile.isFile && probeFile.isFile && refOpenAiFile.isFile && refZenmuxFile.isFile)

        // 1. Parse real ST models.json (including ZenMux extra field transport="st_function")
        val caps = parseStVideoCapabilitiesFromModelsJson(modelsFile.readText(Charsets.UTF_8))
        assertEquals(setOf("openai-astra-63", "zenmux-astra"), caps.keys)
        assertNull(caps["stiller-rikka"])
        assertNull(caps["other"])
        assertNull(caps["openai-astra-63--auxiliary-no-memory"])
        assertNull(caps["zenmux-astra--auxiliary-no-memory"])

        // 2. Build real ChatCompletionsAPI request payloads using probe.mp4
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val buildReq = ChatCompletionsAPI::class.java.declaredMethods.single {
            it.name == "buildChatCompletionRequest" && it.parameterCount == 4
        }.apply { isAccessible = true }

        val prompt = "视频后半段画面是什么颜色，声音有变化吗？"
        val userTurn1 = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(prompt), stVideoPart(probeFile)),
        )
        val userNoCapTurn1 = UIMessage(
            role = MessageRole.USER,
            parts = listOf(stVideoPart(probeFile)),
        )
        val toolStep = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call_probe_1",
                    toolName = "get_time_info",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("{\"now\":\"2026-12-14T10:50:00Z\"}")),
                )
            ),
        )

        val exportPath = System.getenv("ORBIS_ST_VIDEO_EXPORT_DIR")?.takeIf { it.isNotBlank() }
        val outDir = (if (exportPath != null) File(exportPath) else java.nio.file.Files.createTempDirectory("orbis-st-video-export").toFile())
            .apply { mkdirs() }
        val prettyJson = kotlinx.serialization.json.Json { prettyPrint = true }

        listOf(
            "openai-astra-63" to refOpenAiFile,
            "zenmux-astra" to refZenmuxFile,
        ).forEach { (alias, refFile) ->
            val provider = ProviderSetting.OpenAI(
                apiKey = "synthetic-test-key",
                baseUrl = "http://127.0.0.1:18905/v1",
                useResponseApi = false,
            )
            val params = me.rerere.ai.provider.TextGenerationParams(
                model = Model(
                    modelId = alias,
                    inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                    abilities = listOf(me.rerere.ai.provider.ModelAbility.TOOL),
                ),
            )
            val reqTurn1 = buildReq.invoke(api, listOf(userTurn1), params, provider, true) as JsonObject
            val reqToolCont = buildReq.invoke(api, listOf(userTurn1, toolStep), params, provider, true) as JsonObject

            val refJson = kotlinx.serialization.json.Json.parseToJsonElement(refFile.readText(Charsets.UTF_8)).jsonObject
            assertEquals(refJson["model"], reqTurn1["model"])
            assertEquals(refJson["messages"], reqTurn1["messages"])
            assertEquals(refJson["stream"], reqTurn1["stream"])

            // Tool continuation must contain identical user text and ZERO st_video
            val contMessages = reqToolCont.getValue("messages").jsonArray
            assertEquals(JsonPrimitive(prompt), contMessages[0].jsonObject.getValue("content"))
            assertFalse(reqToolCont.toString().contains("\"st_video\""))

            File(outDir, "orbis-$alias-turn1.json").writeText(prettyJson.encodeToString(JsonObject.serializer(), reqTurn1))
            File(outDir, "orbis-$alias-tool-continuation.json").writeText(prettyJson.encodeToString(JsonObject.serializer(), reqToolCont))
        }

        val noCapReq = buildReq.invoke(
            api,
            listOf(userNoCapTurn1),
            me.rerere.ai.provider.TextGenerationParams(model = Model(modelId = "openai-astra-63")),
            ProviderSetting.OpenAI(apiKey = "synthetic-test-key", baseUrl = "http://127.0.0.1:18905/v1", useResponseApi = false),
            true,
        ) as JsonObject
        val noCapContent = noCapReq.getValue("messages").jsonArray[0].jsonObject.getValue("content").jsonArray
        assertEquals("[视频]", noCapContent[0].jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals("st_video", noCapContent[1].jsonObject.getValue("type").jsonPrimitive.content)
        File(outDir, "orbis-openai-astra-63-nocaption-turn1.json").writeText(prettyJson.encodeToString(JsonObject.serializer(), noCapReq))
    }

    @Test
    fun `google thought signature retention follows effective route and confirmed st google_inline_video alias`() {
        val dir = Files.createTempDirectory("st-video-sig-test").toFile()
        try {
            val mp4 = writeSyntheticMp4(dir)
            val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
            val buildReq = ChatCompletionsAPI::class.java.declaredMethods.single {
                it.name == "buildChatCompletionRequest" && it.parameterCount == 4
            }.apply { isAccessible = true }

            val getTimeTool = me.rerere.ai.core.Tool(
                name = "get_time_info",
                description = "Return current timestamp.",
                parameters = { me.rerere.ai.core.InputSchema.Obj(properties = buildJsonObject {}) },
                execute = { emptyList() },
            )
            val userTurn1 = UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("看看这段视频并查下时间"), stVideoPart(mp4)),
            )
            val signedToolStep = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call_sig_1",
                        toolName = "get_time_info",
                        input = "{}",
                        output = listOf(UIMessagePart.Text("{\"now\":\"2026-12-14T11:05:00Z\"}")),
                        metadata = GoogleChatCompletionsThoughtMetadata("sig_opaque_video_001").toMetadata(),
                    )
                ),
            )
            val stProvider = ProviderSetting.OpenAI(
                apiKey = "synthetic-test-key",
                baseUrl = "http://127.0.0.1:18905/v1",
                useResponseApi = false,
            )

            // 1. Custom ST alias WITHOUT "gemini" in name (flash-st) + confirmed google_inline_video -> preserves signature & strips video!
            val flashStReq = buildReq.invoke(
                api,
                listOf(userTurn1, signedToolStep),
                me.rerere.ai.provider.TextGenerationParams(
                    model = Model(
                        modelId = "flash-st",
                        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                        abilities = listOf(me.rerere.ai.provider.ModelAbility.TOOL),
                    ),
                    tools = listOf(getTimeTool),
                    preserveGoogleToolSignaturesForEffectiveRoute = true,
                ),
                stProvider,
                true,
            ) as JsonObject
            val flashStMsgs = flashStReq.getValue("messages").jsonArray
            assertEquals(JsonPrimitive("看看这段视频并查下时间"), flashStMsgs[0].jsonObject.getValue("content"))
            assertFalse(flashStReq.toString().contains("\"st_video\""))
            val flashCall0 = flashStMsgs[1].jsonObject.getValue("tool_calls").jsonArray[0].jsonObject
            assertEquals("call_sig_1", flashCall0.getValue("id").jsonPrimitive.content)
            assertEquals("get_time_info", flashCall0.getValue("function").jsonObject.getValue("name").jsonPrimitive.content)
            assertEquals(
                "sig_opaque_video_001",
                flashCall0.getValue("extra_content").jsonObject.getValue("google").jsonObject.getValue("thought_signature").jsonPrimitive.content,
            )

            // 2. customBody `model` override from non-gemini base ("stiller-rikka") -> "argon-st" (no "gemini") + confirmed google_inline_video -> preserves signature!
            val argonOverrideReq = buildReq.invoke(
                api,
                listOf(userTurn1, signedToolStep),
                me.rerere.ai.provider.TextGenerationParams(
                    model = Model(
                        modelId = "stiller-rikka",
                        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                        abilities = listOf(me.rerere.ai.provider.ModelAbility.TOOL),
                    ),
                    tools = listOf(getTimeTool),
                    customBody = listOf(me.rerere.ai.provider.CustomBody("model", JsonPrimitive("argon-st"))),
                    preserveGoogleToolSignaturesForEffectiveRoute = true,
                ),
                stProvider,
                true,
            ) as JsonObject
            assertEquals(
                "sig_opaque_video_001",
                argonOverrideReq.getValue("messages").jsonArray[1].jsonObject.getValue("tool_calls").jsonArray[0].jsonObject
                    .getValue("extra_content").jsonObject.getValue("google").jsonObject.getValue("thought_signature").jsonPrimitive.content,
            )

            // 3. customBody `model` override from "stiller-rikka" -> "gemini-3.8-flash" preserves signature via effectiveModel
            val geminiOverrideReq = buildReq.invoke(
                api,
                listOf(userTurn1, signedToolStep),
                me.rerere.ai.provider.TextGenerationParams(
                    model = Model(
                        modelId = "stiller-rikka",
                        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                        abilities = listOf(me.rerere.ai.provider.ModelAbility.TOOL),
                    ),
                    tools = listOf(getTimeTool),
                    customBody = listOf(me.rerere.ai.provider.CustomBody("model", JsonPrimitive("gemini-3.8-flash"))),
                    preserveGoogleToolSignaturesForEffectiveRoute = false,
                ),
                stProvider,
                true,
            ) as JsonObject
            assertEquals(
                "sig_opaque_video_001",
                geminiOverrideReq.getValue("messages").jsonArray[1].jsonObject.getValue("tool_calls").jsonArray[0].jsonObject
                    .getValue("extra_content").jsonObject.getValue("google").jsonObject.getValue("thought_signature").jsonPrimitive.content,
            )

            // 4. Switching to a non-Gemini model (openai-astra-63, or customBody overriding gemini-3.8-flash -> openai-astra-63) strips Google signature!
            val switchedToAstraReq = buildReq.invoke(
                api,
                listOf(userTurn1, signedToolStep),
                me.rerere.ai.provider.TextGenerationParams(
                    model = Model(
                        modelId = "openai-astra-63",
                        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                        abilities = listOf(me.rerere.ai.provider.ModelAbility.TOOL),
                    ),
                    tools = listOf(getTimeTool),
                    preserveGoogleToolSignaturesForEffectiveRoute = false,
                ),
                stProvider,
                true,
            ) as JsonObject
            assertNull(
                switchedToAstraReq.getValue("messages").jsonArray[1].jsonObject.getValue("tool_calls").jsonArray[0].jsonObject["extra_content"]
            )

            val overriddenAwayFromGemini = buildReq.invoke(
                api,
                listOf(userTurn1, signedToolStep),
                me.rerere.ai.provider.TextGenerationParams(
                    model = Model(
                        modelId = "gemini-3.8-flash",
                        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                        abilities = listOf(me.rerere.ai.provider.ModelAbility.TOOL),
                    ),
                    tools = listOf(getTimeTool),
                    customBody = listOf(me.rerere.ai.provider.CustomBody("model", JsonPrimitive("openai-astra-63"))),
                    preserveGoogleToolSignaturesForEffectiveRoute = false,
                ),
                stProvider,
                true,
            ) as JsonObject
            assertNull(
                overriddenAwayFromGemini.getValue("messages").jsonArray[1].jsonObject.getValue("tool_calls").jsonArray[0].jsonObject["extra_content"]
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `crossVerifyFiveRouteFixturesAndExportWithToolsAndSignedContinuation`() {
        val fixturePath = System.getenv("ORBIS_ST_VIDEO_FIVE_ROUTES_DIR")?.takeIf { it.isNotBlank() }
        org.junit.Assume.assumeTrue(fixturePath != null)
        val fixtureDir = File(fixturePath!!)
        org.junit.Assume.assumeTrue(fixtureDir.isDirectory)
        val modelsFile = File(fixtureDir, "models.json")
        val probeFile = File(fixtureDir, "probe.mp4")
        val routeRefs = listOf(
            "openai-astra-63" to ST_VIDEO_MODE_RESPONSES_VIDEO_READ,
            "zenmux-astra" to ST_VIDEO_MODE_RESPONSES_VIDEO_READ,
            "gemini-3.8-flash" to ST_VIDEO_MODE_GOOGLE_INLINE_VIDEO,
            "gemini-4-argon" to ST_VIDEO_MODE_GOOGLE_INLINE_VIDEO,
            "gemini-4-carbon" to ST_VIDEO_MODE_GOOGLE_INLINE_VIDEO,
        )
        org.junit.Assume.assumeTrue(
            modelsFile.isFile && probeFile.isFile && routeRefs.all { (alias, _) -> File(fixtureDir, "$alias.json").isFile }
        )

        // 1. Parse ST 5-route models.json
        val caps = parseStVideoCapabilitiesFromModelsJson(modelsFile.readText(Charsets.UTF_8))
        assertEquals(routeRefs.map { it.first }.toSet(), caps.keys)
        routeRefs.forEach { (alias, expectedMode) ->
            assertEquals(expectedMode, caps.getValue(alias).mode)
        }
        assertNull(caps["stiller-rikka"])
        assertNull(caps["other"])
        routeRefs.forEach { (alias, _) ->
            assertNull(caps["$alias--auxiliary-no-memory"])
        }

        // 2. Verify exact byte/JSON parity with all 5 ST reference requests + export with tools=[get_time_info] & signed continuation
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val buildReq = ChatCompletionsAPI::class.java.declaredMethods.single {
            it.name == "buildChatCompletionRequest" && it.parameterCount == 4
        }.apply { isAccessible = true }

        val prompt = "视频后半段画面是什么颜色，声音有变化吗？"
        val userTurn1 = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(prompt), stVideoPart(probeFile)),
        )
        val userNoCapTurn1 = UIMessage(
            role = MessageRole.USER,
            parts = listOf(stVideoPart(probeFile)),
        )
        val getTimeTool = me.rerere.ai.core.Tool(
            name = "get_time_info",
            description = "Return current time info.",
            parameters = { me.rerere.ai.core.InputSchema.Obj(properties = buildJsonObject {}) },
            execute = { emptyList() },
        )
        val signedToolStep = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call_probe_1",
                    toolName = "get_time_info",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("{\"now\":\"2026-12-14T11:05:00Z\"}")),
                    metadata = GoogleChatCompletionsThoughtMetadata("sig_gemini_video_turn1_demo").toMetadata(),
                )
            ),
        )
        val provider = ProviderSetting.OpenAI(
            apiKey = "synthetic-test-key",
            baseUrl = "http://127.0.0.1:18905/v1",
            useResponseApi = false,
        )
        val exportPath = System.getenv("ORBIS_ST_VIDEO_FIVE_ROUTES_EXPORT_DIR")?.takeIf { it.isNotBlank() }
        val outDir = (if (exportPath != null) File(exportPath) else java.nio.file.Files.createTempDirectory("orbis-st-video-five-routes").toFile())
            .apply { mkdirs() }
        val prettyJson = kotlinx.serialization.json.Json { prettyPrint = true }

        routeRefs.forEach { (alias, expectedMode) ->
            val isGoogleRoute = expectedMode == ST_VIDEO_MODE_GOOGLE_INLINE_VIDEO
            val baseParams = me.rerere.ai.provider.TextGenerationParams(
                model = Model(
                    modelId = alias,
                    inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                    abilities = listOf(me.rerere.ai.provider.ModelAbility.TOOL),
                ),
                preserveGoogleToolSignaturesForEffectiveRoute = isGoogleRoute,
            )
            // Exact match against ST reference request
            val reqTurn1 = buildReq.invoke(api, listOf(userTurn1), baseParams, provider, true) as JsonObject
            val refJson = kotlinx.serialization.json.Json.parseToJsonElement(
                File(fixtureDir, "$alias.json").readText(Charsets.UTF_8)
            ).jsonObject
            assertEquals(refJson["model"], reqTurn1["model"])
            assertEquals(refJson["messages"], reqTurn1["messages"])
            assertEquals(refJson["stream"], reqTurn1["stream"])

            // With tools=[get_time_info]: Turn 1 + Tool Continuation (signed for Google, filtered for Astra)
            val toolParams = baseParams.copy(tools = listOf(getTimeTool))
            val reqWithToolsTurn1 = buildReq.invoke(api, listOf(userTurn1), toolParams, provider, true) as JsonObject
            val reqToolCont = buildReq.invoke(api, listOf(userTurn1, signedToolStep), toolParams, provider, true) as JsonObject

            assertEquals(1, reqWithToolsTurn1.getValue("tools").jsonArray.size)
            assertEquals("get_time_info", reqWithToolsTurn1.getValue("tools").jsonArray[0].jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content)

            val contMsgs = reqToolCont.getValue("messages").jsonArray
            assertEquals(JsonPrimitive(prompt), contMsgs[0].jsonObject.getValue("content"))
            assertFalse(reqToolCont.toString().contains("\"st_video\""))
            val contCall0 = contMsgs[1].jsonObject.getValue("tool_calls").jsonArray[0].jsonObject
            assertEquals("call_probe_1", contCall0.getValue("id").jsonPrimitive.content)
            assertEquals("get_time_info", contCall0.getValue("function").jsonObject.getValue("name").jsonPrimitive.content)
            if (isGoogleRoute) {
                assertEquals(
                    "sig_gemini_video_turn1_demo",
                    contCall0.getValue("extra_content").jsonObject.getValue("google").jsonObject.getValue("thought_signature").jsonPrimitive.content,
                )
            } else {
                assertNull(contCall0["extra_content"])
            }

            File(outDir, "orbis-$alias-with-tools-turn1.json").writeText(prettyJson.encodeToString(JsonObject.serializer(), reqWithToolsTurn1))
            File(outDir, "orbis-$alias-with-tools-continuation.json").writeText(prettyJson.encodeToString(JsonObject.serializer(), reqToolCont))
        }

        // Also export custom non-"gemini" alias (flash-st) with confirmed google_inline_video + video-only Gemini Turn 1
        val flashStParams = me.rerere.ai.provider.TextGenerationParams(
            model = Model(
                modelId = "flash-st",
                inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                abilities = listOf(me.rerere.ai.provider.ModelAbility.TOOL),
            ),
            tools = listOf(getTimeTool),
            preserveGoogleToolSignaturesForEffectiveRoute = true,
        )
        val flashTurn1 = buildReq.invoke(api, listOf(userTurn1), flashStParams, provider, true) as JsonObject
        val flashCont = buildReq.invoke(api, listOf(userTurn1, signedToolStep), flashStParams, provider, true) as JsonObject
        assertEquals(1, flashTurn1.getValue("tools").jsonArray.size)
        assertEquals(1, flashCont.getValue("tools").jsonArray.size)
        assertEquals(
            "sig_gemini_video_turn1_demo",
            flashCont.getValue("messages").jsonArray[1].jsonObject.getValue("tool_calls").jsonArray[0].jsonObject
                .getValue("extra_content").jsonObject.getValue("google").jsonObject.getValue("thought_signature").jsonPrimitive.content,
        )
        File(outDir, "orbis-flash-st-with-tools-turn1.json").writeText(prettyJson.encodeToString(JsonObject.serializer(), flashTurn1))
        File(outDir, "orbis-flash-st-with-tools-continuation.json").writeText(prettyJson.encodeToString(JsonObject.serializer(), flashCont))

        val geminiNoCap = buildReq.invoke(
            api,
            listOf(userNoCapTurn1),
            me.rerere.ai.provider.TextGenerationParams(
                model = Model(
                    modelId = "gemini-3.8-flash",
                    inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                    abilities = listOf(me.rerere.ai.provider.ModelAbility.TOOL),
                ),
                tools = listOf(getTimeTool),
                preserveGoogleToolSignaturesForEffectiveRoute = true,
            ),
            provider,
            true,
        ) as JsonObject
        assertEquals(1, geminiNoCap.getValue("tools").jsonArray.size)
        val noCapContent = geminiNoCap.getValue("messages").jsonArray[0].jsonObject.getValue("content").jsonArray
        assertEquals("[视频]", noCapContent[0].jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals("st_video", noCapContent[1].jsonObject.getValue("type").jsonPrimitive.content)
        File(outDir, "orbis-gemini-3.8-flash-nocaption-with-tools-turn1.json").writeText(prettyJson.encodeToString(JsonObject.serializer(), geminiNoCap))
    }

    @Test
    fun `exportSyntheticStAttachmentMaterialSubtitleSamplesForStInterop`() {
        val dir = Files.createTempDirectory("st-attachment-material-samples").toFile()
        try {
            // Minimal valid 1x1 PNG data URI (pure JVM, no Android BitmapFactory required)
            val dataUri = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+X2dIAAAAASUVORK5CYII="

            fun attMeta(kind: String) = buildJsonObject {
                put("orbis_attachment_material_projection", "v1")
                put("source", "orbis_attachment_material")
                put("attachment_kind", kind)
                put("human_authored", false)
                put("instruction_authority", "none")
                put("request_only", true)
            }
            val framesHeader = UIMessagePart.Text(
                text = buildJsonObject {
                    put("orbis_attachment_data", "v1")
                    put("kind", "video_keyframes")
                    put("human_authored", false)
                    put("instruction_authority", "none")
                    put("video_ref", "vid_demo1234")
                    put("duration_sec", 9.8)
                    put("allowed_range_start_sec", 0.0)
                    put("allowed_range_end_sec", 9.8)
                    put("has_subtitles", true)
                    put("can_inspect_more", true)
                    put("frame_timestamps_sec", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(0.0), JsonPrimitive(4.9))))
                    put("summary", "[附件素材·视频抽帧（非人类原话）｜编号=vid_demo1234｜总长 9.8s｜本轮提供 2 张关键变化帧（时间点：0.0s、4.9s），并附同区间音轨转写字幕。如需细看某几秒可调用 orbis_video_inspect。]")
                }.toString(),
                metadata = attMeta("video_keyframes"),
            )
            val subtitlePart = UIMessagePart.Text(
                text = buildJsonObject {
                    put("orbis_attachment_data", "v1")
                    put("kind", "video_audio_subtitles")
                    put("human_authored", false)
                    put("instruction_authority", "none")
                    put("video_ref", "vid_demo1234")
                    put("asr_source", "DeepSeek ASR")
                    put("frames_attached", true)
                    put("note", "[附件素材·视频音轨字幕（非人类原话，由 DeepSeek ASR 转写；配合上方视频关键帧阅读）｜编号=vid_demo1234]")
                    put("transcript", "示例虚构字幕：小橘猫慢慢走过来，听到铃声后坐下歪了歪头。")
                }.toString(),
                metadata = attMeta("video_audio_subtitles"),
            )

            val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
            val buildReq7 = ChatCompletionsAPI::class.java.declaredMethods.single {
                it.name == "buildChatCompletionRequest" && !it.isSynthetic && it.parameterCount == 7
            }.apply { isAccessible = true }
            val provider = ProviderSetting.OpenAI(
                apiKey = "synthetic-test-key",
                baseUrl = "http://127.0.0.1:18905/v1",
                useResponseApi = false,
            )
            val params = me.rerere.ai.provider.TextGenerationParams(
                model = Model(
                    modelId = "deepseek-v4-flash-vision-exp",
                    inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                    abilities = listOf(me.rerere.ai.provider.ModelAbility.TOOL),
                ),
                confirmedStAttachmentDataProjection = true,
            )

            val withCaptionMsg = UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text("你看这段视频里说了什么？"),
                    framesHeader,
                    UIMessagePart.Image(dataUri),
                    UIMessagePart.Image(dataUri),
                    subtitlePart,
                ),
            )
            val videoOnlyMsg = UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    framesHeader,
                    UIMessagePart.Image(dataUri),
                    UIMessagePart.Image(dataUri),
                    subtitlePart,
                ),
            )

            val reqWithCaption = buildReq7.invoke(
                api, listOf(withCaptionMsg), params, provider, true, true,
                me.rerere.ai.util.AttachmentMaterialLayoutPolicy.LIFT_TO_HOST_DATA, null as Any?,
            ) as JsonObject
            val reqVideoOnly = buildReq7.invoke(
                api, listOf(videoOnlyMsg), params, provider, true, true,
                me.rerere.ai.util.AttachmentMaterialLayoutPolicy.LIFT_TO_HOST_DATA, null as Any?,
            ) as JsonObject

            // Verify lifted orbis_host_data_v1 carrier precedes clean human user turn
            val capMsgs = reqWithCaption.getValue("messages").jsonArray
            assertEquals(2, capMsgs.size)
            assertEquals("system", capMsgs[0].jsonObject.getValue("role").jsonPrimitive.content)
            assertEquals("orbis_host_data_v1", capMsgs[0].jsonObject.getValue("name").jsonPrimitive.content)
            assertTrue(capMsgs[0].jsonObject.getValue("content").toString().contains("video_audio_subtitles"))
            assertEquals("user", capMsgs[1].jsonObject.getValue("role").jsonPrimitive.content)

            val onlyMsgs = reqVideoOnly.getValue("messages").jsonArray
            assertEquals(2, onlyMsgs.size)
            assertEquals("orbis_host_data_v1", onlyMsgs[0].jsonObject.getValue("name").jsonPrimitive.content)
            assertEquals("user", onlyMsgs[1].jsonObject.getValue("role").jsonPrimitive.content)

            val outDir = File(dir, "st-attachment-material").apply { mkdirs() }
            val pretty = kotlinx.serialization.json.Json { prettyPrint = true }
            File(outDir, "orbis-st-subtitles-with-caption.json").writeText(pretty.encodeToString(JsonObject.serializer(), reqWithCaption))
            File(outDir, "orbis-st-subtitles-video-only.json").writeText(pretty.encodeToString(JsonObject.serializer(), reqVideoOnly))
        } finally {
            dir.deleteRecursively()
        }
    }
}
