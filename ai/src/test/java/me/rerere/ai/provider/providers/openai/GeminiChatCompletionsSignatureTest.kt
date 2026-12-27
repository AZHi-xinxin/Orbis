package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.*
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.ModelReasoningFamily
import me.rerere.ai.util.classifyModelReasoningFamily
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class GeminiChatCompletionsSignatureTest {
    private val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
    private val model = Model(modelId = "gemini-3-flash", abilities = listOf(ModelAbility.TOOL))

    private fun parse(raw: JsonObject): UIMessage = ChatCompletionsAPI::class.java
        .getDeclaredMethod("parseMessage", JsonObject::class.java).apply { isAccessible = true }
        .invoke(api, raw) as UIMessage

    private fun calls(message: UIMessage, destinationModel: String = model.modelId,
        setting: ProviderSetting.OpenAI = ProviderSetting.OpenAI()): JsonArray {
        // Exercise persistence as well as response -> outgoing request; do not call a real tool/API.
        val stored = json.decodeFromString<UIMessage>(json.encodeToString(message))
        val completed = stored.copy(parts = stored.parts.map {
            if (it is UIMessagePart.Tool) it.copy(output = listOf(UIMessagePart.Text("synthetic result"))) else it
        })
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest", List::class.java, TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java, Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val request = method.invoke(api, listOf(UIMessage.user("synthetic request"), completed),
            TextGenerationParams(model = model.copy(modelId = destinationModel)), setting, false) as JsonObject
        return request["messages"]!!.jsonArray.map { it.jsonObject }
            .single { "tool_calls" in it }["tool_calls"]!!.jsonArray
    }

    private fun extra(signature: JsonElement) = buildJsonObject {
        put("google", buildJsonObject { put("thought_signature", signature) })
    }

    private fun call(index: Int, name: String? = "read", args: String? = "{}", signature: JsonElement? = null,
        includeId: Boolean = true) = buildJsonObject {
        put("index", index)
        if (includeId) put("id", "call-$index")
        put("type", "function")
        if (name != null || args != null) put("function", buildJsonObject {
            name?.let { put("name", it) }; args?.let { put("arguments", it) }
        })
        signature?.let { put("extra_content", extra(it)) }
    }

    @Test
    fun `nonstream function signatures survive persistence and stay on their own call`() {
        val message = parse(buildJsonObject {
            put("role", "assistant"); put("content", JsonNull)
            put("tool_calls", buildJsonArray {
                add(call(0, signature = JsonPrimitive("opaque-signature-A==")))
                add(call(1))
            })
        })
        val outgoing = calls(message)
        assertEquals(extra(JsonPrimitive("opaque-signature-A==")), outgoing[0].jsonObject["extra_content"])
        assertFalse(outgoing[1].jsonObject.containsKey("extra_content"))
    }

    @Test
    fun `late metadata only stream chunks keep parallel call signatures and do not duplicate calls`() {
        val decoder = ChatCompletionsStreamDecoder()
        val handler = StreamChunkHandler(model)
        var messages = listOf(UIMessage.user("synthetic request"))
        fun feed(vararg tools: JsonObject) {
            val event = buildJsonObject {
                put("id", "response-synthetic"); put("model", model.modelId)
                put("choices", buildJsonArray { add(buildJsonObject {
                    put("delta", buildJsonObject { put("tool_calls", JsonArray(tools.toList())) })
                }) })
            }
            decoder.accept(SseEvent(data = event.toString())).chunks.forEach { messages = handler.handle(messages, it) }
        }
        feed(call(0, args = "{"), call(1, args = "{"))
        feed(call(1, name = null, args = "}", includeId = false), call(0, name = null, args = "}", includeId = false))
        feed(call(1, null, null, JsonPrimitive("signature-B"), includeId = false))
        feed(call(0, null, null, JsonPrimitive("signature-A"), includeId = false))
        feed(call(0, null, null, includeId = false))
        decoder.onClosed().forEach { messages = handler.handle(messages, it) }
        val outgoing = calls(messages.last())
        assertEquals(2, outgoing.size)
        assertEquals("call-0", outgoing[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(extra(JsonPrimitive("signature-A")), outgoing[0].jsonObject["extra_content"])
        assertEquals(extra(JsonPrimitive("signature-B")), outgoing[1].jsonObject["extra_content"])
        assertEquals("{}", outgoing[0].jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)
    }

    @Test
    fun `signature delivered with initial arguments is retained through later argument chunks`() {
        val decoder = ChatCompletionsStreamDecoder()
        val handler = StreamChunkHandler(model)
        var messages = listOf(UIMessage.user("synthetic request"))
        listOf(call(0, args = "{", signature = JsonPrimitive("early-signature")),
            call(0, name = null, args = "}", includeId = false)).forEach { tool ->
            val event = buildJsonObject { put("choices", buildJsonArray { add(buildJsonObject {
                put("delta", buildJsonObject { put("tool_calls", buildJsonArray { add(tool) }) })
            }) }) }
            decoder.accept(SseEvent(data = event.toString())).chunks.forEach { messages = handler.handle(messages, it) }
        }
        decoder.onClosed().forEach { messages = handler.handle(messages, it) }
        assertEquals(extra(JsonPrimitive("early-signature")), calls(messages.last()).single().jsonObject["extra_content"])
    }

    @Test
    fun `unsigned old calls or malformed signatures do not acquire fabricated signatures`() {
        for (signature in listOf(null, JsonNull, JsonPrimitive(42), JsonPrimitive(""))) {
            val message = parse(buildJsonObject {
                put("role", "assistant"); put("tool_calls", buildJsonArray { add(call(0, signature = signature)) })
            })
            assertFalse(calls(message).single().jsonObject.containsKey("extra_content"))
        }
    }

    @Test
    fun `native Google metadata is not relabeled as a compatible protocol signature`() {
        val message = parse(buildJsonObject {
            put("role", "assistant"); put("tool_calls", buildJsonArray { add(call(0)) })
        }).let { message -> message.copy(parts = message.parts.map {
            if (it is UIMessagePart.Tool) it.copy(metadata = GoogleThoughtMetadata("native-signature").toMetadata()) else it
        }) }
        assertFalse(calls(message).single().jsonObject.containsKey("extra_content"))
    }

    @Test
    fun `model switch omits Gemini extension without erasing saved signature`() {
        val message = parse(buildJsonObject {
            put("role", "assistant"); put("tool_calls", buildJsonArray {
                add(call(0, signature = JsonPrimitive("saved-signature")))
            })
        })
        assertFalse(calls(message, "other-provider-model").single().jsonObject.containsKey("extra_content"))
        assertEquals(extra(JsonPrimitive("saved-signature")), calls(message).single().jsonObject["extra_content"])
        assertEquals(extra(JsonPrimitive("saved-signature")), calls(message, "custom-model-alias",
            ProviderSetting.OpenAI(baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai"))
            .single().jsonObject["extra_content"])
    }

    @Test
    fun `vertex extra_content google thought routes streaming and nonstream content to reasoning`() {
        val decoder = ChatCompletionsStreamDecoder()
        val thoughtChunk = buildJsonObject {
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("delta", buildJsonObject {
                        put("role", "assistant")
                        put("content", "先想想怎么回复。")
                        put("extra_content", buildJsonObject {
                            put("google", buildJsonObject { put("thought", true) })
                        })
                    })
                })
            })
        }
        val toolChunk = buildJsonObject {
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("delta", buildJsonObject {
                        put("tool_calls", buildJsonArray {
                            add(call(0, name = "read", args = """{"q":"ok"}""", signature = JsonPrimitive("sig-vertex")))
                        })
                    })
                })
            })
        }
        val thoughtFalseChunk = buildJsonObject {
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("delta", buildJsonObject {
                        put("content", "正常正文")
                        put("extra_content", buildJsonObject {
                            put("google", buildJsonObject { put("thought", false) })
                        })
                    })
                })
            })
        }
        val thoughtStringChunk = buildJsonObject {
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("delta", buildJsonObject {
                        put("content", "补充一句")
                        put("extra_content", buildJsonObject {
                            put("google", buildJsonObject { put("thought", "true") })
                        })
                    })
                    put("finish_reason", "stop")
                })
            })
        }
        val handler = StreamChunkHandler(model)
        var messages = listOf(UIMessage.user("synthetic request"))
        listOf(thoughtChunk, toolChunk, thoughtFalseChunk, thoughtStringChunk).forEach { ev ->
            decoder.accept(SseEvent(data = ev.toString())).chunks.forEach { chunk ->
                messages = handler.handle(messages, chunk)
            }
        }
        decoder.onClosed().forEach { chunk -> messages = handler.handle(messages, chunk) }
        val streamed = messages.last()
        val reasoning = streamed.parts.filterIsInstance<UIMessagePart.Reasoning>()
        val texts = streamed.parts.filterIsInstance<UIMessagePart.Text>()
        assertEquals(listOf("先想想怎么回复。"), reasoning.map { it.reasoning })
        assertEquals("正常正文补充一句", texts.joinToString("") { it.text })
        assertEquals(extra(JsonPrimitive("sig-vertex")), calls(streamed).single().jsonObject["extra_content"])

        // Non-streaming Vertex response with extra_content.google.thought = true
        val nonStreamThought = parse(buildJsonObject {
            put("role", "assistant")
            put("content", "非流式思考内容")
            put("extra_content", buildJsonObject {
                put("google", buildJsonObject { put("thought", true) })
            })
        })
        assertEquals(listOf("非流式思考内容"), nonStreamThought.parts.filterIsInstance<UIMessagePart.Reasoning>().map { it.reasoning })
        assertTrue(nonStreamThought.parts.filterIsInstance<UIMessagePart.Text>().isEmpty())

        // Non-streaming with thought = false remains plain text
        val nonStreamPlain = parse(buildJsonObject {
            put("role", "assistant")
            put("content", "普通正文")
            put("extra_content", buildJsonObject {
                put("google", buildJsonObject { put("thought", false) })
            })
        })
        assertTrue(nonStreamPlain.parts.filterIsInstance<UIMessagePart.Reasoning>().isEmpty())
        assertEquals(listOf("普通正文"), nonStreamPlain.parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
    }

    @Test
    fun `gemini-4-argon-vertex-eu on ST gateway supports registry, tools, signatures, reasoning_effort and Vertex thoughts`() {
        val modelId = "gemini-4-argon-vertex-eu"
        val stSetting = ProviderSetting.OpenAI(
            name = "ST",
            enabled = true,
            baseUrl = "https://st.example.internal/v1",
            apiKey = "st-test-key",
        )

        // 1. ModelRegistry & ModelReasoningFamily defaults
        assertTrue(ModelRegistry.GEMINI_4.match(modelId))
        assertEquals(listOf(Modality.TEXT, Modality.IMAGE), ModelRegistry.MODEL_INPUT_MODALITIES.getData(modelId))
        assertEquals(listOf(Modality.TEXT), ModelRegistry.MODEL_OUTPUT_MODALITIES.getData(modelId))
        assertEquals(listOf(ModelAbility.TOOL, ModelAbility.REASONING), ModelRegistry.MODEL_ABILITIES.getData(modelId))
        assertEquals(1_000_000, ModelRegistry.MODEL_CONTEXT_LENGTH.getData(modelId))
        assertEquals(ModelReasoningFamily.GEMINI, classifyModelReasoningFamily(modelId))
        assertTrue(isGoogleOpenAICompatibleTarget("st.example.internal", modelId))

        val argonModel = Model(
            modelId = modelId,
            displayName = modelId,
            inputModalities = ModelRegistry.MODEL_INPUT_MODALITIES.getData(modelId),
            outputModalities = ModelRegistry.MODEL_OUTPUT_MODALITIES.getData(modelId),
            abilities = ModelRegistry.MODEL_ABILITIES.getData(modelId),
            supportsAudioInput = true,
        )

        // 2. Tool schema empty-enum sanitization + reasoning_effort (OFF / HIGH / AUTO)
        val buildReq = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }

        val tool = Tool(
            name = "orbis_sample_tool",
            description = "Sample tool",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("mode", buildJsonObject {
                            put("type", "string")
                            put("enum", buildJsonArray { add(""); add("fast"); add("accurate") })
                        })
                    }
                )
            },
            execute = { emptyList() },
        )

        fun buildWith(level: ReasoningLevel): JsonObject = buildReq.invoke(
            api,
            listOf(UIMessage.user("hello")),
            TextGenerationParams(model = argonModel, tools = listOf(tool), reasoningLevel = level),
            stSetting,
            true,
        ) as JsonObject

        val offReq = buildWith(ReasoningLevel.OFF)
        assertEquals("none", offReq["reasoning_effort"]?.jsonPrimitive?.content)
        val enumVals = offReq["tools"]!!.jsonArray.single().jsonObject["function"]!!
            .jsonObject["parameters"]!!.jsonObject["properties"]!!
            .jsonObject["mode"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("fast", "accurate"), enumVals)

        val highReq = buildWith(ReasoningLevel.HIGH)
        assertEquals("high", highReq["reasoning_effort"]?.jsonPrimitive?.content)

        val autoReq = buildWith(ReasoningLevel.AUTO)
        assertFalse(autoReq.containsKey("reasoning_effort"))

        // 3. Streaming decode of BOTH ST-normalized reasoning_content and raw Vertex thought + thought_signature round-trip
        val decoder = ChatCompletionsStreamDecoder()
        val handler = StreamChunkHandler(argonModel)
        var messages = listOf(UIMessage.user("check tools"))
        val events = listOf(
            buildJsonObject {
                put("model", modelId)
                put("choices", buildJsonArray {
                    add(buildJsonObject {
                        put("index", 0)
                        put("delta", buildJsonObject {
                            put("role", "assistant")
                            put("reasoning_content", "ST 归一化思考。")
                        })
                    })
                })
            },
            buildJsonObject {
                put("model", modelId)
                put("choices", buildJsonArray {
                    add(buildJsonObject {
                        put("index", 0)
                        put("delta", buildJsonObject {
                            put("content", "Vertex 原始思考。")
                            put("extra_content", buildJsonObject {
                                put("google", buildJsonObject { put("thought", true) })
                            })
                        })
                    })
                })
            },
            buildJsonObject {
                put("model", modelId)
                put("choices", buildJsonArray {
                    add(buildJsonObject {
                        put("index", 0)
                        put("delta", buildJsonObject {
                            put("tool_calls", buildJsonArray {
                                add(call(0, name = "orbis_sample_tool", args = """{"mode":"fast"}""", signature = JsonPrimitive("sig-argon-eu")))
                            })
                        })
                    })
                })
            },
            buildJsonObject {
                put("model", modelId)
                put("choices", buildJsonArray {
                    add(buildJsonObject {
                        put("index", 0)
                        put("delta", buildJsonObject { put("content", "已调用工具。") })
                        put("finish_reason", "tool_calls")
                    })
                })
            },
        )
        events.forEach { ev ->
            decoder.accept(SseEvent(data = ev.toString())).chunks.forEach { chunk ->
                messages = handler.handle(messages, chunk)
            }
        }
        decoder.onClosed().forEach { chunk -> messages = handler.handle(messages, chunk) }
        val assistantMsg = messages.last()
        assertEquals(
            "ST 归一化思考。Vertex 原始思考。",
            assistantMsg.parts.filterIsInstance<UIMessagePart.Reasoning>().joinToString("") { it.reasoning },
        )
        assertEquals(
            "已调用工具。",
            assistantMsg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text },
        )
        val outgoingCalls = calls(assistantMsg, destinationModel = modelId, setting = stSetting)
        assertEquals(extra(JsonPrimitive("sig-argon-eu")), outgoingCalls.single().jsonObject["extra_content"])
    }

    @Test
    fun `paired thought wrapper tags with Google thought or reasoning_content swallow orphan closing tags`() {
        // 1. Google AI Studio style: <thought> in thought=true chunk, orphan </thought></thought> before tool_calls
        run {
            val decoder = ChatCompletionsStreamDecoder()
            val handler = StreamChunkHandler(model)
            var messages = listOf(UIMessage.user("play game"))
            val events = listOf(
                buildJsonObject {
                    put("choices", buildJsonArray {
                        add(buildJsonObject {
                            put("index", 0)
                            put("delta", buildJsonObject {
                                put("role", "assistant")
                                put("content", "<thought>**Reviewing updates**\n\nCheck game.")
                                put("extra_content", buildJsonObject {
                                    put("google", buildJsonObject { put("thought", true) })
                                })
                            })
                        })
                    })
                },
                buildJsonObject {
                    put("choices", buildJsonArray {
                        add(buildJsonObject {
                            put("index", 0)
                            put("delta", buildJsonObject { put("content", "</thought></thought>") })
                        })
                    })
                },
                buildJsonObject {
                    put("choices", buildJsonArray {
                        add(buildJsonObject {
                            put("index", 0)
                            put("delta", buildJsonObject {
                                put("tool_calls", buildJsonArray {
                                    add(call(0, name = "orbis_games_library", args = "{}", signature = JsonPrimitive("sig-1")))
                                })
                            })
                            put("finish_reason", "tool_calls")
                        })
                    })
                },
            )
            events.forEach { ev ->
                decoder.accept(SseEvent(data = ev.toString())).chunks.forEach { chunk ->
                    messages = handler.handle(messages, chunk)
                }
            }
            decoder.onClosed().forEach { chunk -> messages = handler.handle(messages, chunk) }
            val msg = messages.last()
            assertEquals(listOf("**Reviewing updates**\n\nCheck game."), msg.parts.filterIsInstance<UIMessagePart.Reasoning>().map { it.reasoning })
            assertTrue("Orphan </thought></thought> must not create an empty/tag Text part", msg.parts.filterIsInstance<UIMessagePart.Text>().isEmpty())
            assertEquals(1, msg.parts.filterIsInstance<UIMessagePart.Tool>().size)
        }

        // 2. Chunk-split <tho + ught> and </tho + ught></tho + ught> + real text via reasoning_content (ST normalized)
        run {
            val decoder = ChatCompletionsStreamDecoder()
            val handler = StreamChunkHandler(model)
            var messages = listOf(UIMessage.user("hi"))
            val deltas = listOf(
                buildJsonObject { put("role", "assistant"); put("reasoning_content", "<tho") },
                buildJsonObject { put("reasoning_content", "ught>思考内容") },
                buildJsonObject { put("content", "</tho") },
                buildJsonObject { put("content", "ught></tho") },
                buildJsonObject { put("content", "ught>来，测！") },
            )
            deltas.forEach { d ->
                val ev = buildJsonObject { put("choices", buildJsonArray { add(buildJsonObject { put("index", 0); put("delta", d) }) }) }
                decoder.accept(SseEvent(data = ev.toString())).chunks.forEach { chunk ->
                    messages = handler.handle(messages, chunk)
                }
            }
            decoder.onClosed().forEach { chunk -> messages = handler.handle(messages, chunk) }
            val msg = messages.last()
            assertEquals(listOf("思考内容"), msg.parts.filterIsInstance<UIMessagePart.Reasoning>().map { it.reasoning })
            assertEquals(listOf("来，测！"), msg.parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        }

        // 3. Untouched when reasoning did NOT carry <thought> wrapper
        run {
            val decoder = ChatCompletionsStreamDecoder()
            val handler = StreamChunkHandler(model)
            var messages = listOf(UIMessage.user("literal tag"))
            val deltas = listOf(
                buildJsonObject { put("role", "assistant"); put("reasoning_content", "普通思考") },
                buildJsonObject { put("content", "</thought>保留原文") },
            )
            deltas.forEach { d ->
                val ev = buildJsonObject { put("choices", buildJsonArray { add(buildJsonObject { put("index", 0); put("delta", d) }) }) }
                decoder.accept(SseEvent(data = ev.toString())).chunks.forEach { chunk ->
                    messages = handler.handle(messages, chunk)
                }
            }
            decoder.onClosed().forEach { chunk -> messages = handler.handle(messages, chunk) }
            val msg = messages.last()
            assertEquals(listOf("普通思考"), msg.parts.filterIsInstance<UIMessagePart.Reasoning>().map { it.reasoning })
            assertEquals(listOf("</thought>保留原文"), msg.parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        }

        // 4. Non-streaming parseMessage also strips paired wrapper tags cleanly
        val nonStream = parse(buildJsonObject {
            put("role", "assistant")
            put("reasoning_content", "<thought>非流式思考</thought>")
            put("content", "</thought></thought>非流式答复")
        })
        assertEquals(listOf("非流式思考"), nonStream.parts.filterIsInstance<UIMessagePart.Reasoning>().map { it.reasoning })
        assertEquals(listOf("非流式答复"), nonStream.parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
    }
}
