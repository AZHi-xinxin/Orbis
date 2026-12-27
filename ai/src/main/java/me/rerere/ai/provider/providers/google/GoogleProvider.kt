package me.rerere.ai.provider.providers.google

import me.rerere.ai.util.orbisSourceHeaders
import me.rerere.ai.util.projectCompactionPairsForProvider
import me.rerere.ai.core.validateToolSchemaReferences

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.provider.providers.openai.DeepSeekPrefixProbe
import me.rerere.ai.provider.providers.openai.PrefixObservation
import me.rerere.ai.provider.providers.openai.PrefixUsageSnapshot
import me.rerere.ai.provider.providers.openai.googleUsageSnapshot
import me.rerere.ai.provider.providers.openai.withStUsageId
import me.rerere.ai.provider.providers.openai.withTurnContext
import me.rerere.ai.provider.providers.openai.withUsage
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.google.vertex.ServiceAccountTokenProvider
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.singleSystemMessageWithHostNotices
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.encodeWireAudio
import me.rerere.ai.util.encodeWireVideo
import me.rerere.ai.util.executeWithOrderedKeyFailover
import me.rerere.ai.util.hasStGatewayHeader
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.parseBoundedStructuredError
import me.rerere.ai.util.parseRetryAfterSeconds
import me.rerere.ai.util.streamWithOrderedKeyFailover
import me.rerere.ai.util.toHeaders
import me.rerere.common.http.await
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import org.apache.commons.text.StringEscapeUtils
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "GoogleProvider"

class GoogleProvider(private val client: OkHttpClient, context: Context? = null) : Provider<ProviderSetting.Google> {
    private val keyRoulette = if (context != null) KeyRoulette.lru(context) else KeyRoulette.default()
    private val serviceAccountTokenProvider by lazy {
        ServiceAccountTokenProvider(client)
    }

    private fun buildUrl(providerSetting: ProviderSetting.Google, path: String): HttpUrl {
        return if (!providerSetting.vertexAI) {
            "${providerSetting.baseUrl}/$path".toHttpUrl()
        } else if (providerSetting.useServiceAccount) {
            "https://aiplatform.googleapis.com/v1/projects/${providerSetting.projectId}/locations/${providerSetting.location}/$path".toHttpUrl()
        } else {
            "https://aiplatform.googleapis.com/v1/$path".toHttpUrl()
        }
    }

    private suspend fun transformRequest(
        providerSetting: ProviderSetting.Google,
        request: Request,
        keyOverride: String? = null,
    ): Request {
        return if (providerSetting.vertexAI && providerSetting.useServiceAccount) {
            val accessToken = serviceAccountTokenProvider.fetchAccessToken(
                serviceAccountEmail = providerSetting.serviceAccountEmail.trim(),
                privateKeyPem = StringEscapeUtils.unescapeJson(providerSetting.privateKey.trim()),
            )
            request.newBuilder()
                .addHeader("Authorization", "Bearer $accessToken")
                .build()
        } else {
            val key = keyOverride ?: keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString())
            if (providerSetting.vertexAI) {
                request.newBuilder()
                    .url(request.url.newBuilder().addQueryParameter("key", key).build())
                    .build()
            } else {
                request.newBuilder()
                    .addHeader("x-goog-api-key", key)
                    .build()
            }
        }
    }

    override suspend fun listModels(providerSetting: ProviderSetting.Google): List<Model> =
        withContext(Dispatchers.IO) {
            val url = buildUrl(providerSetting = providerSetting, path = "models?pageSize=100")
            val request = transformRequest(
                providerSetting = providerSetting,
                request = Request.Builder()
                    .url(url)
                    .get()
                    .build()
            )
            val response = client.newCall(request).await()
            if (response.isSuccessful) {
                val body = response.body?.string() ?: error("empty body")
                Log.d(TAG, "listModels: response received, chars=${body.length}")
                val bodyObject = json.parseToJsonElement(body).jsonObject
                val models = bodyObject["models"]?.jsonArray ?: return@withContext emptyList()

                models.mapNotNull {
                    val modelObject = it.jsonObject

                    // 忽略非chat/embedding模型
                    val supportedGenerationMethods =
                        modelObject["supportedGenerationMethods"]!!.jsonArray
                            .map { method -> method.jsonPrimitive.content }
                    if ("generateContent" !in supportedGenerationMethods && "embedContent" !in supportedGenerationMethods) {
                        return@mapNotNull null
                    }

                    Model(
                        modelId = modelObject["name"]!!.jsonPrimitive.content.substringAfter("/"),
                        displayName = modelObject["displayName"]!!.jsonPrimitive.content,
                        type = if ("generateContent" in supportedGenerationMethods) ModelType.CHAT else ModelType.EMBEDDING,
                    )
                }
            } else {
                emptyList()
            }
        }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        me.rerere.ai.provider.requireModelAccess(params.model)
        val requestBody = buildCompletionRequestBody(messages, params)

        val url = buildUrl(
            providerSetting = providerSetting,
            path = if (providerSetting.vertexAI) {
                "publishers/google/models/${params.model.modelId}:generateContent"
            } else {
                "models/${params.model.modelId}:generateContent"
            }
        )
        val allowFailover = !(providerSetting.vertexAI && providerSetting.useServiceAccount)
        val observation = observePrefix(providerSetting, params, requestBody)
        executeWithOrderedKeyFailover(
            keyPoolMode = providerSetting.keyPoolMode,
            apiKeys = providerSetting.apiKey,
            providerId = providerSetting.id.toString(),
            keyRoulette = keyRoulette,
            allowFailover = allowFailover,
        ) { selectedKey ->
            val request = transformRequest(
                providerSetting = providerSetting,
                request = Request.Builder()
                    .url(url)
                    .headers(params.orbisSourceHeaders())
                    .post(
                        json.encodeToString(requestBody).toRequestBody("application/json".toMediaType())
                    )
                    .configureReferHeaders(providerSetting.baseUrl)
                    .build(),
                keyOverride = selectedKey,
            )

            val response = client.newCall(request).await()
            val stUsageId = me.rerere.ai.util.parseStUsageIdHeader(response.header("X-ST-Usage-ID"))
            if (!response.isSuccessful) {
                response.use {
                    val detail = parseBoundedStructuredError(it)
                    throw HttpException(
                        message = "Google 接口请求失败（HTTP ${it.code}）。",
                        code = detail?.code ?: it.code.toString(),
                        errorType = detail?.errorType ?: "google_http_error",
                        httpStatus = it.code,
                        rejectedParameter = detail?.rejectedParameter,
                        blocksKeyFailover = detail?.blocksKeyFailover == true,
                        gatewayBusyBeforeGeneration = detail?.gatewayBusyBeforeGeneration == true,
                        retryAfterSeconds = parseRetryAfterSeconds(it.header("Retry-After")),
                        isStGatewayResponse = it.hasStGatewayHeader(),
                    )
                }
            }

            val bodyStr = response.body?.string() ?: ""
            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject

            val candidate = bodyJson["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                ?: error("No candidates in response")
            val rawUsage = bodyJson["usageMetadata"] as? JsonObject
            val usage = parseUsageMeta(rawUsage)
            if (usage != null) {
                reportPrefixUsage(params, observation, usage, listOfNotNull(rawUsage?.let(::googleUsageSnapshot)), stUsageId)
            } else if (stUsageId != null && observation != null) {
                try { params.onPrefixObservation?.invoke(observation.withStUsageId(stUsageId)) } catch (_: Exception) { }
            }
            TextGenerationResult(
                id = Uuid.random().toString(),
                model = params.model.modelId,
                message = parseMessage(candidate),
                finishReason = candidate["finishReason"]?.jsonPrimitive?.contentOrNull,
                usage = usage,
            )
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        me.rerere.ai.provider.requireModelAccess(params.model)
        val requestBody = buildCompletionRequestBody(messages, params)
        val url = buildUrl(
            providerSetting = providerSetting,
            path = if (providerSetting.vertexAI) {
                "publishers/google/models/${params.model.modelId}:streamGenerateContent"
            } else {
                "models/${params.model.modelId}:streamGenerateContent"
            }
        ).newBuilder().addQueryParameter("alt", "sse").build()
        val allowFailover = !(providerSetting.vertexAI && providerSetting.useServiceAccount)
        return streamWithOrderedKeyFailover(
            keyPoolMode = providerSetting.keyPoolMode,
            apiKeys = providerSetting.apiKey,
            providerId = providerSetting.id.toString(),
            keyRoulette = keyRoulette,
            allowFailover = allowFailover,
        ) { selectedKey ->
            streamTextOnce(providerSetting, messages, params, requestBody, url, selectedKey)
        }
    }

    private fun streamTextOnce(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        requestBody: JsonObject,
        url: HttpUrl,
        selectedKey: String,
    ): Flow<StreamChunk> = callbackFlow {
        val request = transformRequest(
            providerSetting = providerSetting,
            request = Request.Builder()
                .url(url)
                .headers(params.orbisSourceHeaders())
                .post(
                    json.encodeToString(requestBody).toRequestBody("application/json".toMediaType())
                )
                .configureReferHeaders(providerSetting.baseUrl)
                .build(),
            keyOverride = selectedKey,
        )

        Log.i(TAG, "streamText: request prepared, messages=${messages.size}")

        val observation = observePrefix(providerSetting, params, requestBody)
        var recordedUsage: TokenUsage? = null
        var stUsageId: String? = null
        val snapshots = mutableListOf<PrefixUsageSnapshot>()
        val responseId = Uuid.random().toString()
        val decoder = GoogleStreamDecoder(
            responseId = responseId,
            model = params.model.modelId,
            onUsage = if (observation == null) null else { usage, raw ->
                recordedUsage = recordedUsage.merge(usage)
                if (snapshots.size == 8) snapshots.removeAt(1)
                snapshots.add(googleUsageSnapshot(raw))
                reportPrefixUsage(params, observation, requireNotNull(recordedUsage), snapshots, stUsageId)
            },
        )

        fun sendChunks(chunks: Iterable<StreamChunk>) {
            chunks.forEach { chunk ->
                trySend(chunk).onFailure { e ->
                    Log.w(TAG, "onEvent: chunk dropped, error=${e?.javaClass?.simpleName}")
                }
            }
        }

        val listener = object : EventSourceListener() {
            override fun onOpen(eventSource: EventSource, response: Response) {
                val parsed = me.rerere.ai.util.parseStUsageIdHeader(response.header("X-ST-Usage-ID"))
                if (parsed != null) {
                    stUsageId = parsed
                    if (observation != null) {
                        try {
                            val updated = recordedUsage?.let { observation.withUsage(it, snapshots, parsed) }
                                ?: observation.withStUsageId(parsed)
                            params.onPrefixObservation?.invoke(updated)
                        } catch (_: Exception) { }
                    }
                }
            }

            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String
            ) {
                Log.d(TAG, "onEvent: received chars=${data.length}")

                try {
                    val result = decoder.accept(SseEvent(id = id, event = type, data = data))
                    sendChunks(result.chunks)
                    if (result.completed) close()
                } catch (e: Throwable) {
                    Log.e(TAG, "Failed to parse stream event, error=${e.javaClass.simpleName}")
                    close(e)
                }
            }

            override fun onFailure(
                eventSource: EventSource,
                t: Throwable?,
                response: Response?
            ) {
                val status = response?.code
                Log.w(TAG, "onFailure: status=$status, error=${t?.javaClass?.simpleName}")
                when {
                    status != null && status !in 200..299 -> {
                        val detail = parseBoundedStructuredError(response)
                        close(
                            HttpException(
                                message = "Google 流式请求失败（HTTP $status）。",
                                code = detail?.code ?: status.toString(),
                                errorType = detail?.errorType ?: "google_http_error",
                                httpStatus = status,
                                rejectedParameter = detail?.rejectedParameter,
                                blocksKeyFailover = detail?.blocksKeyFailover == true,
                                gatewayBusyBeforeGeneration = detail?.gatewayBusyBeforeGeneration == true,
                                retryAfterSeconds = parseRetryAfterSeconds(response.header("Retry-After")),
                                isStGatewayResponse = response.hasStGatewayHeader(),
                            )
                        )
                    }
                    else -> close(t ?: IllegalStateException("Google 流式连接中断。"))
                }
            }

            override fun onClosed(eventSource: EventSource) {
                println("[onClosed] 连接已关闭")
                try {
                    sendChunks(decoder.onClosed())
                    close()
                } catch (e: IllegalStateException) {
                    close(e)
                }
            }
        }

        val eventSource = EventSources.createFactory(client)
                .newEventSource(request, listener)

        awaitClose {
            println("[awaitClose] 关闭eventSource")
            eventSource.cancel()
        }
        // trySend 在缓冲满时会静默丢弃 delta，导致回复中间缺字 (#1295)，因此缓冲必须无界
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    private fun buildCompletionRequestBody(
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): JsonObject = buildJsonObject {
        // System message if available
        val systemMessage = messages.singleSystemMessageWithHostNotices()
        if (systemMessage != null && !params.model.outputModalities.contains(Modality.IMAGE)) {
            put("systemInstruction", buildJsonObject {
                putJsonArray("parts") {
                    add(buildJsonObject {
                        put(
                            "text",
                            systemMessage.parts.filterIsInstance<UIMessagePart.Text>()
                                .joinToString { it.text })
                    })
                }
            })
        }

        // Generation config
        put("generationConfig", buildJsonObject {
            if (params.temperature != null) put("temperature", params.temperature)
            if (params.topP != null) put("topP", params.topP)
            if (params.maxTokens != null) put("maxOutputTokens", params.maxTokens)
            if (params.model.outputModalities.contains(Modality.IMAGE)) {
                put("responseModalities", buildJsonArray {
                    add(JsonPrimitive("TEXT"))
                    add(JsonPrimitive("IMAGE"))
                })
            }
            if (params.model.abilities.contains(ModelAbility.REASONING)) {
                put("thinkingConfig", buildJsonObject {
                    put("includeThoughts", true)

                    val isGeminiPro =
                        params.model.modelId.contains(Regex("2\\.5.*pro", RegexOption.IGNORE_CASE))

                    when (params.reasoningLevel) {
                        ReasoningLevel.AUTO -> {} // 自动模式，不设置参数

                        ReasoningLevel.OFF -> {
                            if (ModelRegistry.GEMINI_THINKING_LEVEL_SERIES.match(modelId = params.model.modelId)) {
                                put("thinkingLevel", "minimal")
                            } else if (!isGeminiPro) {
                                put("thinkingBudget", 0)
                                put("includeThoughts", false)
                            }
                        }

                        else -> {
                            if (ModelRegistry.GEMINI_THINKING_LEVEL_SERIES.match(modelId = params.model.modelId)) {
                                when (params.reasoningLevel) {
                                    ReasoningLevel.LOW -> put("thinkingLevel", "low")
                                    ReasoningLevel.MEDIUM -> put("thinkingLevel", "medium")
                                    else -> put("thinkingLevel", "high") // HIGH, XHIGH
                                }
                            } else {
                                put("thinkingBudget", params.reasoningLevel.budgetTokens)
                            }
                        }
                    }
                })
            }
        })

        // Contents (user messages)
        put(
            "contents",
            buildContents(
                messages = messages,
                targetModelId = params.model.modelId,
                targetModelUuid = params.model.id,
                modelIdByUuid = params.modelIdByUuid,
            )
        )

        // Client function tools and model built-in tools share the same array.
        val useFunctionTools =
            params.tools.isNotEmpty() && params.model.abilities.contains(ModelAbility.TOOL)
        val useBuiltInTools = params.model.tools.any {
            it == BuiltInTools.Search || it == BuiltInTools.UrlContext
        }
        if (useFunctionTools || useBuiltInTools) {
            putJsonArray("tools") {
                if (useFunctionTools) {
                    add(buildJsonObject {
                        putJsonArray("functionDeclarations") {
                            params.tools.sortedBy { it.name }.forEach { tool ->
                                add(buildJsonObject {
                                    put("name", JsonPrimitive(tool.name))
                                    put("description", JsonPrimitive(tool.description))
                                    put(
                                        key = "parameters",
                                        element = me.rerere.ai.util.stableSchemaObjects(
                                            json.encodeToJsonElement(tool.parameters())
                                                .validateToolSchemaReferences(tool.name)
                                                .forGoogleToolParameters()
                                        )
                                    )
                                })
                            }
                        }
                    })
                }
                params.model.tools.sortedBy { it::class.simpleName ?: it.toString() }.forEach { builtInTool ->
                    when (builtInTool) {
                        BuiltInTools.Search -> {
                            add(buildJsonObject {
                                put("googleSearch", buildJsonObject {})
                            })
                        }

                        BuiltInTools.UrlContext -> {
                            add(buildJsonObject {
                                put("urlContext", buildJsonObject {})
                            })
                        }

                        else -> {}
                    }
                }
            }
        }
        if (useFunctionTools && useBuiltInTools) {
            put("toolConfig", buildJsonObject {
                put("includeServerSideToolInvocations", true)
            })
        }

        // Safety Settings
        putJsonArray("safetySettings") {
            add(buildJsonObject {
                put("category", "HARM_CATEGORY_HARASSMENT")
                put("threshold", "OFF")
            })
            add(buildJsonObject {
                put("category", "HARM_CATEGORY_HATE_SPEECH")
                put("threshold", "OFF")
            })
            add(buildJsonObject {
                put("category", "HARM_CATEGORY_SEXUALLY_EXPLICIT")
                put("threshold", "OFF")
            })
            add(buildJsonObject {
                put("category", "HARM_CATEGORY_DANGEROUS_CONTENT")
                put("threshold", "OFF")
            })
            add(buildJsonObject {
                put("category", "HARM_CATEGORY_CIVIC_INTEGRITY")
                put("threshold", "OFF")
            })
        }
    }.mergeCustomBody(params.customBody)

    private fun commonRoleToGoogleRole(role: MessageRole): String {
        return when (role) {
            MessageRole.USER -> "user"
            MessageRole.SYSTEM -> "system"
            MessageRole.ASSISTANT -> "model"
            MessageRole.TOOL -> "user" // google api中, tool结果是用户role发送的
        }
    }

    private fun googleRoleToCommonRole(role: String): MessageRole {
        return when (role) {
            "user" -> MessageRole.USER
            "system" -> MessageRole.SYSTEM
            "model" -> MessageRole.ASSISTANT
            else -> error("Unknown role $role")
        }
    }

    private fun parseMessage(message: JsonObject): UIMessage {
        val role = googleRoleToCommonRole(
            message["role"]?.jsonPrimitive?.contentOrNull ?: "model"
        )
        val content = message["content"]?.jsonObject ?: error("No content")
        val parts = parseMessageParts(content["parts"]?.jsonArray)

        val groundingMetadata = message["groundingMetadata"]?.jsonObject
        Log.d(TAG, "parseMessage: grounding metadata present=${groundingMetadata != null}")
        val annotations = parseSearchGroundingMetadata(groundingMetadata)

        return UIMessage(
            role = role,
            parts = parts,
            annotations = annotations
        )
    }

    private fun parseSearchGroundingMetadata(jsonObject: JsonObject?): List<UIMessageAnnotation> {
        if (jsonObject == null) return emptyList()
        val groundingChunks = jsonObject["groundingChunks"]?.jsonArray ?: emptyList()
        val chunks = groundingChunks.mapNotNull { chunk ->
            val web = chunk.jsonObject["web"]?.jsonObject ?: return@mapNotNull null
            val uri = web["uri"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val title = web["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            UIMessageAnnotation.UrlCitation(
                title = title,
                url = uri
            )
        }
        Log.d(TAG, "parseSearchGroundingMetadata: citations=${chunks.size}")
        return chunks
    }

    private fun parseMessageParts(parts: JsonArray?): List<UIMessagePart> = buildList {
        parts.orEmpty().forEachIndexed { index, element ->
            val part = parseMessagePart(element.jsonObject, index) ?: return@forEachIndexed
            if (part is UIMessagePart.Text && part.text.isEmpty() && part.metadata != null) {
                val previous = lastOrNull()
                val updated = when (previous) {
                    is UIMessagePart.Text -> previous.copy(metadata = part.metadata)
                    is UIMessagePart.Reasoning -> previous.copy(metadata = part.metadata)
                    else -> null
                }
                if (updated != null && previous?.metadata == null) {
                    set(lastIndex, updated)
                    return@forEachIndexed
                }
            }
            if (part !is UIMessagePart.ServerTool) {
                add(part)
                return@forEachIndexed
            }

            val existingIndex = indexOfFirst {
                it is UIMessagePart.ServerTool && it.toolCallId == part.toolCallId
            }
            if (existingIndex < 0) {
                add(part)
            } else {
                val existing = get(existingIndex) as UIMessagePart.ServerTool
                set(
                    existingIndex, existing.copy(
                        toolName = part.toolName.ifBlank { existing.toolName },
                        input = part.input ?: existing.input,
                        output = part.output ?: existing.output,
                        status = if (part.isFinished) part.status else existing.status,
                        metadata = mergeGoogleMetadata(existing.metadata, part.metadata),
                    )
                )
            }
        }
        if (isEmpty() && !parts.isNullOrEmpty()) error("Google 回复只包含暂不支持的内容类型。")
    }

    private fun parseMessagePart(jsonObject: JsonObject, index: Int): UIMessagePart? {
        return when {
            jsonObject.containsKey("text") -> {
                val thought = jsonObject["thought"]?.jsonPrimitive?.booleanOrNull ?: false
                val text = jsonObject["text"]?.jsonPrimitive?.content ?: ""
                if (thought) UIMessagePart.Reasoning(
                    reasoning = text,
                    createdAt = Clock.System.now(),
                    finishedAt = null,
                    metadata = jsonObject.toGoogleThoughtMetadata(),
                ) else UIMessagePart.Text(
                    text = text,
                    metadata = jsonObject.toGoogleThoughtMetadata(),
                )
            }

            jsonObject.containsKey("functionCall") -> {
                val functionCall = jsonObject["functionCall"]!!.jsonObject
                val toolCallId = functionCall["id"]?.jsonPrimitive?.contentOrNull
                    ?: Uuid.random().toString()
                UIMessagePart.Tool(
                    toolCallId = toolCallId,
                    toolName = functionCall["name"]!!.jsonPrimitive.content,
                    input = json.encodeToString(functionCall["args"]),
                    output = emptyList(),
                    metadata = GoogleThoughtMetadata(
                        thoughtSignature = jsonObject["thoughtSignature"]?.jsonPrimitive?.contentOrNull,
                    ).toMetadata()
                )
            }

            jsonObject.containsKey("toolCall") -> {
                val toolCall = jsonObject["toolCall"]!!.jsonObject
                UIMessagePart.ServerTool(
                    toolCallId = toolCall["id"]?.jsonPrimitive?.contentOrNull
                        ?: Uuid.random().toString(),
                    toolName = toolCall["toolType"]?.jsonPrimitive?.contentOrNull ?: "",
                    input = toolCall["args"],
                    status = ServerToolStatus.IN_PROGRESS,
                    metadata = ServerToolMetadata(
                        protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT,
                        call = jsonObject,
                        callIndex = index,
                    ).toMetadata(),
                )
            }

            jsonObject.containsKey("toolResponse") -> {
                val toolResponse = jsonObject["toolResponse"]!!.jsonObject
                UIMessagePart.ServerTool(
                    toolCallId = toolResponse["id"]?.jsonPrimitive?.contentOrNull
                        ?: Uuid.random().toString(),
                    toolName = toolResponse["toolType"]?.jsonPrimitive?.contentOrNull ?: "",
                    output = toolResponse["response"],
                    status = ServerToolStatus.COMPLETED,
                    metadata = ServerToolMetadata(
                        protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT,
                        result = jsonObject,
                        resultIndex = index,
                    ).toMetadata(),
                )
            }

            jsonObject.containsKey("inlineData") -> {
                val inlineData = jsonObject["inlineData"]!!.jsonObject
                val mime = inlineData["mimeType"]?.jsonPrimitive?.content ?: "image/png"
                val data = inlineData["data"]?.jsonPrimitive?.content ?: ""
                val thought = jsonObject["thought"]?.jsonPrimitive?.booleanOrNull ?: false
                val thoughtSignature = jsonObject["thoughtSignature"]?.jsonPrimitive?.contentOrNull
                require(mime.startsWith("image/")) {
                    "Only image mime type is supported"
                }
                // 如果是思考过程中的草稿图，直接忽略
                if (thought) {
                    return UIMessagePart.Reasoning(
                        reasoning = "[Draft Image]\n",
                        createdAt = Clock.System.now(),
                        finishedAt = null
                    )
                }
                UIMessagePart.Image(
                    url = "data:$mime;base64,$data",
                    metadata = GoogleThoughtMetadata(thoughtSignature = thoughtSignature)
                        .takeIf { thoughtSignature != null }
                        ?.toMetadata()
                )
            }

            jsonObject.containsKey("error") -> error("Google 回复包含错误片段。")
            else -> jsonObject.toGoogleThoughtMetadata()?.let { UIMessagePart.Text("", it) }
        }
    }

    private fun buildContents(messages: List<UIMessage>): JsonArray =
        buildContents(messages, targetModelId = null, targetModelUuid = null, modelIdByUuid = emptyMap())

    private fun buildContents(
        messages: List<UIMessage>,
        targetModelId: String?,
        targetModelUuid: kotlin.uuid.Uuid?,
        modelIdByUuid: Map<kotlin.uuid.Uuid, String>,
    ): JsonArray {
        val filtered = messages.projectCompactionPairsForProvider(native = false)
            .filter { it.role != MessageRole.SYSTEM && it.isValidToUpload() }
        val activeTurnUserIndex = me.rerere.ai.util.lastActiveTurnUserIndex(filtered)
        return buildJsonArray {
            filtered.forEachIndexed { idx, message ->
                if (message.role == MessageRole.ASSISTANT) {
                    val includeReasoning = idx >= activeTurnUserIndex ||
                        me.rerere.ai.util.shouldIncludeHistoricalReasoningForTarget(
                            message = message,
                            targetModelId = targetModelId,
                            targetModelUuid = targetModelUuid,
                            targetProviderHint = "google",
                            modelIdLookup = modelIdByUuid::get,
                        )
                    addModelMessage(message, includeReasoning = includeReasoning)
                } else {
                    addUserMessage(message)
                }
            }
        }
    }

    private fun JsonArrayBuilder.addModelMessage(
        message: UIMessage,
        includeReasoning: Boolean = true,
    ) {
        val groups = groupPartsByToolBoundary(message.parts)
        val partsBuffer = mutableListOf<JsonObject>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    group.parts
                        .filter { part ->
                            if (part !is UIMessagePart.Reasoning) return@filter true
                            if (!includeReasoning) return@filter false
                            val isEditedWithoutSignature =
                                part.metadata?.get("orbis_reasoning_edited") == JsonPrimitive(true) &&
                                    part.metadataAs<GoogleThoughtMetadata>()?.thoughtSignature.isNullOrBlank()
                            !isEditedWithoutSignature
                        }
                        .flatMap { it.toGoogleParts() }
                        .forEach { partsBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 添加 functionCall 到 parts 缓冲
                    group.tools.forEach { partsBuffer.add(it.toFunctionCallPart()) }

                    // 输出 model 消息
                    add(buildJsonObject {
                        put("role", "model")
                        putJsonArray("parts") { partsBuffer.forEach { add(it) } }
                    })
                    partsBuffer.clear()

                    // 紧跟 functionResponse
                    add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("parts") {
                            group.tools.forEach { add(it.toFunctionResponsePart()) }
                        }
                    })
                }
            }
        }

        // 输出剩余内容
        if (partsBuffer.isNotEmpty()) {
            add(buildJsonObject {
                put("role", "model")
                putJsonArray("parts") { partsBuffer.forEach { add(it) } }
            })
        }
    }

    private fun JsonArrayBuilder.addUserMessage(message: UIMessage) {
        add(buildJsonObject {
            put("role", commonRoleToGoogleRole(message.role))
            putJsonArray("parts") {
                message.parts.flatMap { it.toGoogleParts() }.forEach { add(it) }
            }
        })
    }

    private fun UIMessagePart.toGoogleParts(): List<JsonObject> = when (this) {
        is UIMessagePart.ServerTool -> toGoogleServerToolParts()
        else -> listOfNotNull(toGooglePart())
    }

    private fun UIMessagePart.toGooglePart(): JsonObject? = when (this) {
        is UIMessagePart.Text -> {
            val thoughtSignature = metadataAs<GoogleThoughtMetadata>()?.thoughtSignature
            buildJsonObject {
                put("text", text)
                thoughtSignature?.let { put("thoughtSignature", it) }
            }
        }

        is UIMessagePart.Reasoning -> {
            val thoughtSignature = metadataAs<GoogleThoughtMetadata>()?.thoughtSignature
            buildJsonObject {
                put("text", reasoning)
                put("thought", true)
                thoughtSignature?.let { put("thoughtSignature", it) }
            }
        }

        is UIMessagePart.Image -> {
            encodeBase64(false).getOrNull()?.let { encoded ->
                buildJsonObject {
                    put("inlineData", buildJsonObject {
                        put("mimeType", encoded.mimeType)
                        put("data", encoded.base64)
                    })
                    metadataAs<GoogleThoughtMetadata>()?.thoughtSignature?.let {
                        put("thoughtSignature", it)
                    }
                }
            }
        }

        is UIMessagePart.Video -> {
            encodeWireVideo().getOrNull()?.let { wireVideo ->
                buildJsonObject {
                    put("inlineData", buildJsonObject {
                        put("mimeType", wireVideo.mimeType)
                        put("data", wireVideo.base64)
                    })
                }
            }
        }

        is UIMessagePart.Audio -> {
            val wireAudio = encodeWireAudio(maxBytes = null).getOrNull()
            if (wireAudio != null) {
                buildJsonObject {
                    put("inlineData", buildJsonObject {
                        put("mimeType", wireAudio.mimeType)
                        put("data", wireAudio.base64)
                    })
                }
            } else {
                encodeBase64(false).getOrNull()?.let { base64Data ->
                    buildJsonObject {
                        put("inlineData", buildJsonObject {
                            put("mimeType", "audio/mpeg")
                            put("data", base64Data)
                        })
                    }
                }
            }
        }

        else -> null
    }

    private fun UIMessagePart.Tool.toFunctionCallPart() = buildJsonObject {
        put("functionCall", buildJsonObject {
            put("name", toolName)
            put("args", inputAsJson())
            put("id", toolCallId)
        })
        metadataAs<GoogleThoughtMetadata>()?.thoughtSignature?.let {
            put("thoughtSignature", it)
        }
    }

    private fun UIMessagePart.Tool.toFunctionResponsePart() = buildJsonObject {
            put("functionResponse", buildJsonObject {
                put("name", toolName)
                put("id", toolCallId)

                // 1. 拆分出纯文本部分
                val textParts = output.filterIsInstance<UIMessagePart.Text>()
                
                // 2. 提取所有的多模态(图片/视频/音频)，并直接转为 Google 要求的格式
                // 过滤出最终包含 inlineData 的数据块
                val mediaGoogleParts = output
                    .filter { it !is UIMessagePart.Text }
                    .mapNotNull { it.toGooglePart() }
                    .filter { it.containsKey("inlineData") } 

                // 3. 构建给模型看的结构化 response 节点
                put("response", buildJsonObject {
                    // 处理文本结果
                    if (textParts.isNotEmpty()) {
                        put(
                            "result", 
                            textParts.joinToString("\n") { it.text }
                        )
                    } else if (mediaGoogleParts.isEmpty()) {
                        // 如果工具啥都没返回，给个兜底成功状态
                        put("result", " ")
                    }

                    // 处理媒体数据（图片、音频、视频），打上 $ref 标签
                    mediaGoogleParts.forEachIndexed { index, _ ->
                        val refName = "media_ref_$index"
                        put(refName, buildJsonObject {
                            put("\$ref", refName)
                        })
                    }
                })

                // 4. 将真实的 Base64 多媒体数据挂载到 parts 中，并建立指针绑定
                if (mediaGoogleParts.isNotEmpty()) {
                    putJsonArray("parts") {
                        mediaGoogleParts.forEachIndexed { index, googlePart ->
                            val refName = "media_ref_$index"
                            val inlineData = googlePart["inlineData"]!!.jsonObject

                            add(buildJsonObject {
                                // 重新组装 inlineData，并在内部注入 displayName
                                put("inlineData", buildJsonObject {
                                    // 复制原有的 mimeType 和 data
                                    inlineData.forEach { (k, v) -> put(k, v) }
                                    // 添加能够让 $ref 认出它的唯一名称
                                    put("displayName", refName)
                                })
                                
                                // 保留可能存在的其他字段
                                googlePart.forEach { (k, v) ->
                                    if (k != "inlineData") put(k, v)
                                }
                            })
                        }
                    }
                }
            })
        }

    private fun UIMessagePart.ServerTool.toGoogleServerToolParts(): List<JsonObject> {
        val metadata = metadataAs<ServerToolMetadata>()
        val protocol = metadata?.protocol
        if (protocol != null && protocol != ServerToolProtocol.GOOGLE_GENERATE_CONTENT) {
            return emptyList()
        }

        return buildList {
            metadata?.call?.let(::add)
            metadata?.result?.let(::add)
        }
    }

    private fun JsonObject.toGoogleThoughtMetadata() =
        this["thoughtSignature"]?.jsonPrimitive?.contentOrNull?.let {
            GoogleThoughtMetadata(thoughtSignature = it).toMetadata()
        }

    private fun mergeGoogleMetadata(first: JsonObject?, second: JsonObject?): JsonObject? = when {
        first == null -> second
        second == null -> first
        else -> JsonObject(first + second)
    }

    private fun parseUsageMeta(jsonObject: JsonObject?): TokenUsage? {
        if (jsonObject == null) {
            return null
        }
        val promptTokens = jsonObject["promptTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val thoughtTokens = jsonObject["thoughtsTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val cachedTokens = jsonObject["cachedContentTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val candidatesTokens = jsonObject["candidatesTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val totalTokens = jsonObject["totalTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        return TokenUsage(
            promptTokens = promptTokens,
            completionTokens = candidatesTokens + thoughtTokens,
            totalTokens = totalTokens,
            cachedTokens = cachedTokens,
            cachedTokensReported = jsonObject["cachedContentTokenCount"]?.jsonPrimitiveOrNull?.intOrNull != null,
        )
    }

    private fun observePrefix(
        provider: ProviderSetting.Google,
        params: TextGenerationParams,
        body: JsonObject,
    ): PrefixObservation? {
        if (!provider.cacheDiagnostics) return null
        val callback = params.onPrefixObservation ?: return null
        val session = params.orbisConversationId ?: return null
        return try {
            val normalizedMessages = buildJsonArray {
                body["systemInstruction"]?.let { sys ->
                    add(buildJsonObject { put("role", "system"); put("content", sys) })
                }
                (body["contents"] as? JsonArray).orEmpty().forEach { content ->
                    val obj = content as? JsonObject ?: return@forEach
                    val role = when (obj["role"]?.jsonPrimitive?.contentOrNull) {
                        "model" -> "assistant"
                        else -> "user"
                    }
                    add(buildJsonObject { put("role", role); put("content", obj["parts"] ?: JsonArray(emptyList())) })
                }
            }
            val syntheticBody = buildJsonObject {
                put("model", params.model.modelId)
                put("messages", normalizedMessages)
                body["tools"]?.let { put("tools", it) }
                body["generationConfig"]?.let { put("generationConfig", it) }
                body["cachedContent"]?.let { put("cachedContent", it) }
            }
            DeepSeekPrefixProbe.shared.observe("${provider.id}|$session|${params.model.modelId}", syntheticBody)
                .copy(protocol = "google_generate_content")
                .withTurnContext(params)
                .also(callback)
        } catch (_: Exception) { null }
    }

    private fun reportPrefixUsage(
        params: TextGenerationParams,
        observation: PrefixObservation?,
        usage: TokenUsage,
        snapshots: List<PrefixUsageSnapshot>,
        stUsageId: String? = null,
    ) {
        if (observation == null) return
        try { params.onPrefixObservation?.invoke(observation.withUsage(usage, snapshots, stUsageId)) }
        catch (_: Exception) { }
    }
}
