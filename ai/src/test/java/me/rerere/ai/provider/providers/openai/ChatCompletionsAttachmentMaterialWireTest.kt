package me.rerere.ai.provider.providers.openai

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.AttachmentMaterialTurn
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.StGatewayPeers
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class ChatCompletionsAttachmentMaterialWireTest {

    @After
    fun cleanupPeers() {
        StGatewayPeers.clear(clearStorage = false)
    }

    private fun attachmentMaterialPart(jsonBody: String, kind: String = "video_audio_subtitles") = UIMessagePart.Text(
        text = jsonBody,
        metadata = buildJsonObject {
            put("orbis_attachment_material_projection", "v1")
            put("source", "orbis_attachment_material")
            put("attachment_kind", kind)
            put("human_authored", false)
            put("instruction_authority", "none")
            put("request_only", true)
        },
    )

    private fun localMemoryPart(text: String) = UIMessagePart.Text(
        text = text,
        metadata = buildJsonObject {
            put("orbis_local_memory_projection", true)
            put("source", "orbis_local_memory")
            put("human_authored", false)
            put("instruction_authority", "none")
            put("request_only", true)
        },
    )

    private data class ProbeResponse(
        val status: Int,
        val body: String,
        val headers: List<Pair<String, String>> = emptyList(),
    )

    private inline fun withLoopbackServer(
        crossinline probeHandler: (model: String, threadId: String, challenge: String, auth: String) -> ProbeResponse = { _, _, _, _ ->
            ProbeResponse(404, "{}")
        },
        crossinline chatResponseHeaders: (model: String, auth: String) -> List<Pair<String, String>> = { _, _ -> emptyList() },
        block: (baseUrl: String, captured: List<JsonObject>, client: OkHttpClient) -> Unit,
    ) {
        val captured = CopyOnWriteArrayList<JsonObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            val raw = exchange.requestBody.readBytes().decodeToString()
            val reqObj = Json.parseToJsonElement(raw).jsonObject
            captured += reqObj
            val reqModel = reqObj["model"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val auth = exchange.requestHeaders.getFirst("Authorization").orEmpty()
            chatResponseHeaders(reqModel, auth).forEach { (k, v) -> exchange.responseHeaders.add(k, v) }
            exchange.responseHeaders.add("Content-Type", "application/json")
            val body = """{"id":"cmpl-1","model":"$reqModel","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
                .toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/v1/turns/thread-status") { exchange ->
            val raw = exchange.requestBody.readBytes().decodeToString()
            val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
            val reqModel = obj?.get("model")?.jsonPrimitive?.contentOrNull.orEmpty()
            val reqChallenge = obj?.get("challenge")?.jsonPrimitive?.contentOrNull.orEmpty()
            val reqThread = exchange.requestHeaders.getFirst("X-ST-Thread-ID").orEmpty()
            val auth = exchange.requestHeaders.getFirst("Authorization").orEmpty()
            val resp = probeHandler(reqModel, reqThread, reqChallenge, auth)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.responseHeaders.add("Cache-Control", "no-store")
            resp.headers.forEach { (k, v) -> exchange.responseHeaders.add(k, v) }
            val bytes = resp.body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(resp.status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val client = OkHttpClient.Builder().build()
        try {
            block("http://127.0.0.1:${server.address.port}/v1", captured, client)
        } finally {
            server.stop(0)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun stRecoveryBody(model: String, threadId: String, challenge: String): String =
        """{"protocol":"st-thread-recovery/1","model":"$model","thread_id":"$threadId","challenge":"$challenge","state":"gateway_lane_idle","can_stop":false,"external_tool_status":"unknown"}"""

    @Test
    fun turn1NegotiatesSingleValueStHeaderAndSiblingModelOmitsSubtitlesLocallyWithoutPollutingUserQuery() = runBlocking {
        withLoopbackServer(
            probeHandler = { reqModel, reqThread, challenge, _ ->
                // Exact ST 1.0.9 recovery JSON (no extra JSON keys!).
                // deepseek-v4-pro advertises single-value header; deepseek-v4-flash omits it.
                if (reqModel == "deepseek-v4-pro") {
                    ProbeResponse(
                        status = 200,
                        body = stRecoveryBody(reqModel, reqThread, challenge),
                        headers = listOf("X-ST-Attachment-Data-Projection" to "non-system-v1"),
                    )
                } else {
                    ProbeResponse(
                        status = 200,
                        body = stRecoveryBody(reqModel, reqThread, challenge),
                    )
                }
            },
        ) { baseUrl, captured, client ->
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val proModel = Model(modelId = "deepseek-v4-pro", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
            val flashModel = Model(modelId = "deepseek-v4-flash", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
            val provider = ProviderSetting.OpenAI(
                apiKey = "sk-st-test",
                baseUrl = baseUrl,
                models = listOf(proModel, flashModel),
            )
            val subtitlePayload = """{"orbis_attachment_data":"v1","kind":"video_audio_subtitles","human_authored":false,"instruction_authority":"none","transcript":"片尾彩蛋台词"}"""
            val userTurn = UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text("你看这段视频"),
                    localMemoryPart("本机便签：偏好短句"),
                    attachmentMaterialPart(subtitlePayload),
                    UIMessagePart.Image("data:image/jpeg;base64,/9j/4AAQSkZJRgABAQAAAQABAAD/"),
                ),
            )

            // 1. Verified ST candidate on Turn 1: lifts immediately via response header without needing Turn 2!
            val proTurn = AttachmentMaterialTurn()
            val proParams = TextGenerationParams(model = proModel, orbisConversationId = "conv-1", attachmentMaterialTurn = proTurn)
            runBlocking {
                api.generateText(provider, listOf(UIMessage.system("base prompt"), userTurn), proParams)
                val toolMsg = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Tool("call_1", "orbis_video_inspect", "{}", listOf(UIMessagePart.Text("{\"ok\":true}")))),
                )
                api.generateText(provider, listOf(UIMessage.system("base prompt"), userTurn, toolMsg), proParams)
            }

            val msgs1 = captured[0]["messages"]!!.jsonArray.map { it.jsonObject }
            val msgs2 = captured[1]["messages"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("system", "system", "user"), msgs1.map { it["role"]!!.jsonPrimitive.content })
            val hostFrame1 = msgs1[1]
            assertEquals(setOf("role", "name", "content"), hostFrame1.keys)
            assertEquals("orbis_host_data_v1", hostFrame1["name"]!!.jsonPrimitive.content)
            val hostContent1 = hostFrame1["content"]!!.toString()
            assertTrue(hostContent1.contains("本机便签：偏好短句"))
            assertTrue(hostContent1.contains("片尾彩蛋台词"))
            assertFalse(proTurn.subtitlesOmittedLocally)
            // User keeps ONLY human prose + image
            val userContent1 = msgs1[2]["content"]!!.jsonArray
            assertEquals(2, userContent1.size)
            assertEquals("你看这段视频", userContent1[0].jsonObject["text"]!!.jsonPrimitive.content)
            assertEquals("image_url", userContent1[1].jsonObject["type"]!!.jsonPrimitive.content)
            // Tool continuation stays byte-identical
            assertEquals(hostFrame1, msgs2[1])
            assertEquals(msgs1[2], msgs2[2])

            // 2. Sibling legacy ST model on SAME server:
            // Must NOT put subtitles in system, must NOT leak subtitles into user, AND must NOT pollute user with omission notice!
            val localNotices = mutableListOf<String>()
            val flashTurn = AttachmentMaterialTurn { localNotices += it }
            val flashParams = TextGenerationParams(model = flashModel, orbisConversationId = "conv-1", attachmentMaterialTurn = flashTurn)
            runBlocking {
                api.generateText(provider, listOf(UIMessage.system("base prompt"), userTurn), flashParams)
            }

            val flashMsgs = captured[2]["messages"]!!.jsonArray.map { it.jsonObject }
            assertFalse("Subtitles must never leak into system", flashMsgs[1].toString().contains("片尾彩蛋台词"))
            assertFalse("Raw subtitles must never leak into user recall/capture", flashMsgs[2].toString().contains("片尾彩蛋台词"))
            assertFalse("Omission notice must NEVER pollute user query_text", flashMsgs[2].toString().contains("省略视频"))
            val flashUserParts = flashMsgs[2]["content"]!!.jsonArray
            assertEquals("User content must contain pure human text + image only", 2, flashUserParts.size)
            assertEquals("你看这段视频", flashUserParts[0].jsonObject["text"]!!.jsonPrimitive.content)
            assertEquals("image_url", flashUserParts[1].jsonObject["type"]!!.jsonPrimitive.content)
            assertTrue("Local omission flag set", flashTurn.subtitlesOmittedLocally)
            assertEquals(1, localNotices.size)
            assertTrue(localNotices.single().contains("已省略视频音轨字幕"))
        }
    }

    @Test
    fun duplicateHeaderOrMismatchedProbeModelOrThreadFailsClosed() = runBlocking {
        var caseIndex = 0
        withLoopbackServer(
            probeHandler = { reqModel, reqThread, challenge, _ ->
                when (caseIndex) {
                    0 -> ProbeResponse(
                        status = 200,
                        body = stRecoveryBody(reqModel, reqThread, challenge),
                        headers = listOf(
                            "X-ST-Attachment-Data-Projection" to "non-system-v1",
                            "X-ST-Attachment-Data-Projection" to "non-system-v1",
                        ),
                    )
                    1 -> ProbeResponse(
                        status = 200,
                        body = stRecoveryBody("other-model", reqThread, challenge),
                        headers = listOf("X-ST-Attachment-Data-Projection" to "non-system-v1"),
                    )
                    else -> ProbeResponse(
                        status = 200,
                        body = stRecoveryBody(reqModel, "orbis:wrong-thread", challenge),
                        headers = listOf("X-ST-Attachment-Data-Projection" to "non-system-v1"),
                    )
                }
            },
        ) { baseUrl, captured, client ->
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val model = Model(modelId = "deepseek-v4-pro", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
            val provider = ProviderSetting.OpenAI(apiKey = "sk-st-strict", baseUrl = baseUrl, models = listOf(model))
            val subtitlePayload = """{"orbis_attachment_data":"v1","kind":"video_audio_subtitles","human_authored":false,"instruction_authority":"none","transcript":"严格校验字幕"}"""
            val userTurn = UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("你好"), attachmentMaterialPart(subtitlePayload)),
            )

            for (i in 0..2) {
                caseIndex = i
                StGatewayPeers.clear(clearStorage = false)
                val turn = AttachmentMaterialTurn()
                runBlocking {
                    api.generateText(
                        provider,
                        listOf(UIMessage.system("base"), userTurn),
                        TextGenerationParams(model = model, orbisConversationId = "conv-strict", attachmentMaterialTurn = turn),
                    )
                }
                val wire = captured[i]["messages"]!!.jsonArray.map { it.jsonObject }
                assertEquals(listOf("system", "user"), wire.map { it["role"]!!.jsonPrimitive.content })
                assertFalse("Case $i must not leak subtitles", wire.toString().contains("严格校验字幕"))
                assertFalse("Case $i must not pollute user query_text", wire[1].toString().contains("省略"))
                assertTrue("Case $i must report omission locally", turn.subtitlesOmittedLocally)
            }
        }
    }

    @Test
    fun reverseProxy404WithoutVerifiedStHeaderFailsClosedWhileOfficialDirectHostKeepsInUser() = runBlocking {
        val subtitlePayload = """{"orbis_attachment_data":"v1","kind":"video_audio_subtitles","human_authored":false,"instruction_authority":"none","transcript":"不要放进system或反代user的字幕"}"""
        val userTurn = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("帮我总结视频"),
                attachmentMaterialPart(subtitlePayload),
                UIMessagePart.Image("data:image/jpeg;base64,/9j/4AAQSkZJRgABAQAAAQABAAD/"),
            ),
        )
        val model = Model(modelId = "gpt-vision", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))

        // 1. Custom/loopback/reverse-proxy host returning 404 on /v1/turns/thread-status CANNOT prove non-ST:
        //    must fail closed (OMIT_SUBTITLES_UNCONFIRMED_ST) with pure human prose + image only!
        withLoopbackServer(probeHandler = { _, _, _, _ -> ProbeResponse(404, "{}") }) { baseUrl, captured, client ->
            val provider = ProviderSetting.OpenAI(apiKey = "sk-proxy-404", baseUrl = baseUrl, models = listOf(model))
            val turn = AttachmentMaterialTurn()
            runBlocking {
                ChatCompletionsAPI(client, KeyRoulette.default()).generateText(
                    provider,
                    listOf(UIMessage.system("base prompt"), userTurn),
                    TextGenerationParams(model = model, attachmentMaterialTurn = turn),
                )
            }
            val proxyMsgs = captured.single()["messages"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("system", "user"), proxyMsgs.map { it["role"]!!.jsonPrimitive.content })
            assertFalse("Proxy 404 must NOT dump subtitles into user", proxyMsgs.toString().contains("不要放进system或反代user的字幕"))
            assertFalse("Proxy 404 must NOT pollute user with omission notice", proxyMsgs[1].toString().contains("省略"))
            assertTrue(proxyMsgs[1].toString().contains("帮我总结视频"))
            assertTrue(proxyMsgs[1].toString().contains("image_url"))
            assertTrue(turn.subtitlesOmittedLocally)
        }

        // 2. Rolling back from patched ST to legacy ST on the SAME endpoint:
        //    Turn 1 succeeds via live probe -> lifts into orbis_host_data_v1.
        //    On the VERY NEXT rollback turn, whether /v1/turns/thread-status returns:
        //      (a) legacy 200 without X-ST-Attachment-Data-Projection,
        //      (b) reverse-proxy 404, OR
        //      (c) reverse-proxy 503,
        //    the rollback turn ITSELF must immediately omit subtitles (NEVER leak into old ST's system)!
        for (rollbackMode in listOf("legacy_200", "proxy_404", "proxy_503")) {
            StGatewayPeers.clear(clearStorage = false)
            var rolledBack = false
            withLoopbackServer(
                probeHandler = { reqModel, reqThread, challenge, _ ->
                    if (!rolledBack) {
                        ProbeResponse(
                            status = 200,
                            body = stRecoveryBody(reqModel, reqThread, challenge),
                            headers = listOf("X-ST-Attachment-Data-Projection" to "non-system-v1"),
                        )
                    } else when (rollbackMode) {
                        "legacy_200" -> ProbeResponse(status = 200, body = stRecoveryBody(reqModel, reqThread, challenge))
                        "proxy_404" -> ProbeResponse(status = 404, body = "{}")
                        else -> ProbeResponse(status = 503, body = "{}")
                    }
                },
                chatResponseHeaders = { _, _ ->
                    if (!rolledBack) {
                        listOf(
                            "X-ST-Turn-Control" to "st-turn-control/1",
                            "X-ST-Attachment-Data-Projection" to "non-system-v1",
                        )
                    } else {
                        listOf("X-ST-Turn-Control" to "st-turn-control/1")
                    }
                },
            ) { baseUrl, captured, client ->
                val api = ChatCompletionsAPI(client, KeyRoulette.default())
                val provider = ProviderSetting.OpenAI(apiKey = "sk-rollback-$rollbackMode", baseUrl = baseUrl, models = listOf(model))
                // Turn 1 (patched ST): verified live probe lifts safely into orbis_host_data_v1
                val turn1 = AttachmentMaterialTurn()
                runBlocking {
                    api.generateText(provider, listOf(UIMessage.system("base"), userTurn), TextGenerationParams(model = model, orbisConversationId = "conv-rb", attachmentMaterialTurn = turn1))
                }
                val turn1Msgs = captured[0]["messages"]!!.jsonArray.map { it.jsonObject }
                assertEquals("orbis_host_data_v1", turn1Msgs[1]["name"]!!.jsonPrimitive.content)
                assertTrue(turn1Msgs[1].toString().contains("不要放进system或反代user的字幕"))

                // Turn 2 (THE ROLLBACK TURN ITSELF): must omit subtitles immediately — NEVER send orbis_host_data_v1 to rolled-back ST!
                rolledBack = true
                val turn2 = AttachmentMaterialTurn()
                runBlocking {
                    api.generateText(provider, listOf(UIMessage.system("base"), userTurn), TextGenerationParams(model = model, orbisConversationId = "conv-rb", attachmentMaterialTurn = turn2))
                }
                val turn2Msgs = captured[1]["messages"]!!.jsonArray.map { it.jsonObject }
                assertEquals("Rollback mode=$rollbackMode must omit host_data on rollback turn itself", listOf("system", "user"), turn2Msgs.map { it["role"]!!.jsonPrimitive.content })
                assertFalse("Rollback mode=$rollbackMode must NEVER leak subtitles on rollback turn", turn2Msgs.toString().contains("不要放进system或反代user的字幕"))
                assertFalse("Rollback mode=$rollbackMode must NEVER pollute user query_text", turn2Msgs[1].toString().contains("省略"))
                assertTrue("Rollback mode=$rollbackMode must report omission locally", turn2.subtitlesOmittedLocally)
            }
        }
    }

    @Test
    fun rollbackAndCredentialRotationReevaluateFrozenPolicyImmediately() = runBlocking {
        var serverSupportsProjection = true
        withLoopbackServer(
            probeHandler = { reqModel, reqThread, challenge, auth ->
                val allow = serverSupportsProjection && auth == "Bearer sk-key-a"
                ProbeResponse(
                    status = 200,
                    body = stRecoveryBody(reqModel, reqThread, challenge),
                    headers = if (allow) listOf("X-ST-Attachment-Data-Projection" to "non-system-v1") else emptyList(),
                )
            },
        ) { baseUrl, captured, client ->
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val model = Model(modelId = "deepseek-v4-pro", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
            val providerA = ProviderSetting.OpenAI(apiKey = "sk-key-a", baseUrl = baseUrl, models = listOf(model))
            val providerB = ProviderSetting.OpenAI(apiKey = "sk-key-b", baseUrl = baseUrl, models = listOf(model))
            val subtitlePayload = """{"orbis_attachment_data":"v1","kind":"video_audio_subtitles","human_authored":false,"instruction_authority":"none","transcript":"轮换与回滚字幕"}"""
            val userTurn = UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("看片"), attachmentMaterialPart(subtitlePayload)),
            )

            // 1. Key A lifts on Turn 1
            val sharedTurn = AttachmentMaterialTurn()
            runBlocking {
                api.generateText(
                    providerA,
                    listOf(UIMessage.system("base"), userTurn),
                    TextGenerationParams(model = model, orbisConversationId = "conv-rot", attachmentMaterialTurn = sharedTurn),
                )
            }
            val msgsA = captured[0]["messages"]!!.jsonArray.map { it.jsonObject }
            assertEquals("orbis_host_data_v1", msgsA[1]["name"]!!.jsonPrimitive.content)

            // 2. Same AttachmentMaterialTurn object, credential rotated to Key B (which lacks projection):
            //    scope digest mismatch forces immediate re-probe -> omits subtitles cleanly!
            runBlocking {
                api.generateText(
                    providerB,
                    listOf(UIMessage.system("base"), userTurn),
                    TextGenerationParams(model = model, orbisConversationId = "conv-rot", attachmentMaterialTurn = sharedTurn),
                )
            }
            val msgsB = captured[1]["messages"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("system", "user"), msgsB.map { it["role"]!!.jsonPrimitive.content })
            assertFalse(msgsB.toString().contains("轮换与回滚字幕"))
            assertNotNull(sharedTurn.localOmissionNotice)

            // 3. Server rolls back 1.0.9 -> 1.0.8 on Key A: fresh turn re-probes /v1/turns/thread-status BEFORE chat and fails closed on Turn 1!
            serverSupportsProjection = false
            runBlocking {
                api.generateText(
                    providerA,
                    listOf(UIMessage.system("base"), userTurn),
                    TextGenerationParams(model = model, orbisConversationId = "conv-rot", attachmentMaterialTurn = AttachmentMaterialTurn()),
                )
            }
            val msgsRollback = captured[2]["messages"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("system", "user"), msgsRollback.map { it["role"]!!.jsonPrimitive.content })
            assertFalse("Rollback must be caught before first post-rollback chat", msgsRollback.toString().contains("轮换与回滚字幕"))
        }
    }

    @Test
    fun transientProbeFailureFollowedByRecoveryNeverRearrangesAttachmentsMidTurn() = runBlocking {
        var probeCount = 0
        withLoopbackServer(
            probeHandler = { reqModel, reqThread, challenge, _ ->
                probeCount++
                if (probeCount == 1) {
                    ProbeResponse(503, "{}")
                } else {
                    ProbeResponse(
                        status = 200,
                        body = stRecoveryBody(reqModel, reqThread, challenge),
                        headers = listOf("X-ST-Attachment-Data-Projection" to "non-system-v1"),
                    )
                }
            },
            chatResponseHeaders = { _, _ ->
                listOf(
                    "X-ST-Turn-Control" to "st-turn-control/1",
                    "X-ST-Attachment-Data-Projection" to "non-system-v1",
                )
            },
        ) { baseUrl, captured, client ->
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val model = Model(modelId = "deepseek-v4-pro", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
            val provider = ProviderSetting.OpenAI(
                apiKey = "sk-st-flaky",
                baseUrl = baseUrl,
                models = listOf(model),
            )
            val subtitlePayload = """{"orbis_attachment_data":"v1","kind":"video_audio_subtitles","human_authored":false,"instruction_authority":"none","transcript":"恢复后也不应中途重排"}"""
            val userTurn = UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text("看看这段"),
                    attachmentMaterialPart(subtitlePayload),
                    UIMessagePart.Image("data:image/jpeg;base64,/9j/4AAQSkZJRgABAQAAAQABAAD/"),
                ),
            )
            val turn = AttachmentMaterialTurn()
            val params = TextGenerationParams(model = model, orbisConversationId = "conv-flaky", attachmentMaterialTurn = turn)

            // Step 0: probe fails with 503 -> frozen as OMIT_SUBTITLES_UNCONFIRMED_ST
            runBlocking {
                api.generateText(provider, listOf(UIMessage.system("base prompt"), userTurn), params)
                // Step 1 (tool continuation in same turn): must NOT rearrange even though response advertised non-system-v1!
                val toolMsg = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Tool("call_1", "orbis_video_inspect", "{}", listOf(UIMessagePart.Text("{\"ok\":true}")))),
                )
                api.generateText(provider, listOf(UIMessage.system("base prompt"), userTurn, toolMsg), params)
            }

            val step0Msgs = captured[0]["messages"]!!.jsonArray.map { it.jsonObject }
            val step1Msgs = captured[1]["messages"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("system", "user"), step0Msgs.map { it["role"]!!.jsonPrimitive.content })
            assertEquals(step0Msgs[0], step1Msgs[0])
            assertEquals(step0Msgs[1], step1Msgs[1])
            assertFalse(step1Msgs.toString().contains("恢复后也不应中途重排"))

            // Next turn (fresh AttachmentMaterialTurn): now cleanly uses verified capability!
            runBlocking {
                api.generateText(
                    provider,
                    listOf(UIMessage.system("base prompt"), userTurn),
                    TextGenerationParams(model = model, orbisConversationId = "conv-flaky", attachmentMaterialTurn = AttachmentMaterialTurn()),
                )
            }
            val nextTurnMsgs = captured[2]["messages"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("system", "system", "user"), nextTurnMsgs.map { it["role"]!!.jsonPrimitive.content })
            assertEquals("orbis_host_data_v1", nextTurnMsgs[1]["name"]!!.jsonPrimitive.content)
            assertTrue(nextTurnMsgs[1].toString().contains("恢复后也不应中途重排"))
        }
    }

    @Test
    fun concurrentWindowsProbingDifferentStVersionsOnSameEndpointNeverCrossContaminateCapability() = runBlocking {
        val model = Model(modelId = "stiller-rikka", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
        val byThread = java.util.concurrent.ConcurrentHashMap<String, MutableList<JsonObject>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newFixedThreadPool(8)
        server.createContext("/v1/chat/completions") { exchange ->
            val raw = exchange.requestBody.readBytes().decodeToString()
            val reqObj = Json.parseToJsonElement(raw).jsonObject
            val thread = exchange.requestHeaders.getFirst("X-ST-Thread-ID").orEmpty()
            byThread.computeIfAbsent(thread) { java.util.Collections.synchronizedList(mutableListOf()) }.add(reqObj)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.responseHeaders.add("X-ST-Turn-Control", "st-turn-control/1")
            if (thread.endsWith("new")) {
                exchange.responseHeaders.add("X-ST-Attachment-Data-Projection", "non-system-v1")
            }
            val body = """{"id":"cmpl-conc","model":"stiller-rikka","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
                .toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/v1/turns/thread-status") { exchange ->
            val raw = exchange.requestBody.readBytes().decodeToString()
            val obj = Json.parseToJsonElement(raw).jsonObject
            val reqModel = obj["model"]!!.jsonPrimitive.content
            val reqChallenge = obj["challenge"]!!.jsonPrimitive.content
            val reqThread = exchange.requestHeaders.getFirst("X-ST-Thread-ID").orEmpty()
            val body = stRecoveryBody(reqModel, reqThread, reqChallenge).toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.responseHeaders.add("Cache-Control", "no-store")
            if (reqThread.endsWith("new")) {
                exchange.responseHeaders.add("X-ST-Attachment-Data-Projection", "non-system-v1")
            }
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val client = OkHttpClient.Builder().build()
        try {
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val provider = ProviderSetting.OpenAI(
                apiKey = "sk-concurrent-same-endpoint",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                models = listOf(model),
            )
            val newTurnMsg = UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text("新窗看视频"),
                    attachmentMaterialPart("""{"orbis_attachment_data":"v1","kind":"video_audio_subtitles","human_authored":false,"instruction_authority":"none","transcript":"新版本字幕"}"""),
                ),
            )
            val oldTurnMsg = UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text("旧窗看视频"),
                    attachmentMaterialPart("""{"orbis_attachment_data":"v1","kind":"video_audio_subtitles","human_authored":false,"instruction_authority":"none","transcript":"旧版本字幕"}"""),
                ),
            )
            coroutineScope {
                repeat(24) {
                    val dNew = async(Dispatchers.IO) {
                        api.generateText(
                            provider,
                            listOf(UIMessage.system("base"), newTurnMsg),
                            TextGenerationParams(model = model, orbisConversationId = "win-new", attachmentMaterialTurn = AttachmentMaterialTurn()),
                        )
                    }
                    val dOld = async(Dispatchers.IO) {
                        api.generateText(
                            provider,
                            listOf(UIMessage.system("base"), oldTurnMsg),
                            TextGenerationParams(model = model, orbisConversationId = "win-old", attachmentMaterialTurn = AttachmentMaterialTurn()),
                        )
                    }
                    dNew.await()
                    dOld.await()
                }
            }
            val newReqs = byThread["orbis:win-new"].orEmpty()
            val oldReqs = byThread["orbis:win-old"].orEmpty()
            assertEquals(24, newReqs.size)
            assertEquals(24, oldReqs.size)
            newReqs.forEach { req ->
                val msgs = req["messages"]!!.jsonArray.map { it.jsonObject }
                assertEquals("Patched ST window must ALWAYS lift into host_data", listOf("system", "system", "user"), msgs.map { it["role"]!!.jsonPrimitive.content })
                assertEquals("orbis_host_data_v1", msgs[1]["name"]!!.jsonPrimitive.content)
                assertTrue(msgs[1].toString().contains("新版本字幕"))
            }
            oldReqs.forEach { req ->
                val msgs = req["messages"]!!.jsonArray.map { it.jsonObject }
                assertEquals("Legacy ST window must ALWAYS omit subtitles", listOf("system", "user"), msgs.map { it["role"]!!.jsonPrimitive.content })
                assertFalse("Legacy ST window must NEVER leak subtitles", msgs.toString().contains("旧版本字幕"))
            }
        } finally {
            server.stop(0)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
