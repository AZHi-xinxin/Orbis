package me.rerere.ai.provider.providers.openai

import me.rerere.ai.util.projectCompactionPairsForProvider
import me.rerere.ai.util.deepSeekFileId
import me.rerere.ai.util.deepSeekFileBlock
import me.rerere.ai.core.validateToolSchemaReferences

import me.rerere.ai.util.orbisSourceHeaders
import me.rerere.ai.util.observeOrbisGatewayRequest
import me.rerere.ai.util.observeOrbisGatewayResponse

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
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
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.OpenAiPromptCacheTtl
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.isHostContextNotice
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.singleSystemMessageWithHostNotices
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.embeddedHttp200ErrorOrNull
import me.rerere.ai.util.executeWithOrderedKeyFailover
import me.rerere.ai.util.streamWithOrderedKeyFailover
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.toHeaders
import me.rerere.common.http.awaitAndUse
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.sse.EventSources
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock

private const val TAG = "ResponseAPI"

class ResponseAPI(
    private val client: OkHttpClient,
    private val keyRoulette: KeyRoulette = KeyRoulette.default()
) : OpenAIImpl {
    private fun allowOrderedKeyFailover(
        providerSetting: ProviderSetting.OpenAI,
        params: TextGenerationParams,
    ): Boolean {
        val endpoint = "${providerSetting.baseUrl}${providerSetting.responsesPath}".toHttpUrl()
        if (me.rerere.ai.util.GatewayImagePeers.known(endpoint)) return false
        if (params.gatewayImageTurn?.hasStGatewaySignal == true) return false
        if (params.customHeaders.any {
                it.name.equals("X-ST-Source-Kind", ignoreCase = true) ||
                    it.name.equals("X-ST-Execution-Profile", ignoreCase = true)
            }) return false
        if (KeyRoulette.splitKeys(providerSetting.apiKey).any {
                me.rerere.ai.util.StGatewayPeers.known(endpoint, "Bearer $it")
            }) return false
        return true
    }

    private fun resolvePinnedStGatewayKey(
        providerSetting: ProviderSetting.OpenAI,
    ): String {
        val endpoint = "${providerSetting.baseUrl}${providerSetting.responsesPath}".toHttpUrl()
        val keys = KeyRoulette.splitKeys(providerSetting.apiKey)
        return keys.firstOrNull { me.rerere.ai.util.StGatewayPeers.known(endpoint, "Bearer $it") }
            ?: keys.firstOrNull()
            ?: providerSetting.apiKey.trim()
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        me.rerere.ai.provider.requireModelAccess(params.model)
        val requestBody = buildRequestBody(
            providerSetting = providerSetting,
            messages = messages,
            params = params,
            stream = false,
        )
        val prefixObservation = observePrefix(providerSetting, params, requestBody, messages)
        executeWithOrderedKeyFailover(
            keyPoolMode = providerSetting.keyPoolMode,
            apiKeys = providerSetting.apiKey,
            providerId = providerSetting.id.toString(),
            keyRoulette = keyRoulette,
            allowFailover = allowOrderedKeyFailover(providerSetting, params),
            pinnedKey = resolvePinnedStGatewayKey(providerSetting),
        ) { selectedKey ->
            val request = Request.Builder()
                .url("${providerSetting.baseUrl}${providerSetting.responsesPath}")
                .headers(params.orbisSourceHeaders())
                .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
                .addHeader("Authorization", "Bearer $selectedKey")
                .addHeader("Content-Type", "application/json")
                .configureReferHeaders(providerSetting.baseUrl)
                .build().observeOrbisGatewayRequest(params, requestBody["model"]?.jsonPrimitive?.contentOrNull)

            Log.i(TAG, "generateText: request prepared, messages=${messages.size}")

            // Cancellation owns both the request and its body read, not only the header wait.
            client.newCall(request).awaitAndUse { response ->
                request.observeOrbisGatewayResponse(response)
                val stUsageId = me.rerere.ai.util.parseStUsageIdHeader(response.header("X-ST-Usage-ID"))
                if (!response.isSuccessful) {
                    throw openAIStreamFailure(null, response)
                }

                val bodyStr = response.body.string()
                Log.i(TAG, "generateText: response received, chars=${bodyStr.length}")
                val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
                val hasOutput = (bodyJson["output"] as? JsonArray)?.isNotEmpty() == true
                bodyJson.embeddedHttp200ErrorOrNull(response, hasValidOutput = hasOutput)?.let { throw it }
                val result = parseResponseOutput(bodyJson)
                val rawUsage = bodyJson["usage"] as? JsonObject
                if (result.usage != null && rawUsage != null) {
                    reportPrefixUsage(params, prefixObservation, result.usage, listOf(prefixUsageSnapshot(rawUsage)), stUsageId)
                } else if (stUsageId != null && prefixObservation != null) {
                    try { params.onPrefixObservation?.invoke(prefixObservation.withStUsageId(stUsageId)) } catch (_: Exception) { }
                }
                result
            }
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<StreamChunk> {
        me.rerere.ai.provider.requireModelAccess(params.model)
        // Record source eligibility during the real projection. One flag per emitted
        // user item, independent of assistant/tool fan-out and dropped messages.
        val historyFlags = mutableListOf<Boolean>()
        var coldStartPrefix: Response56HistoryCache.ColdStartPrefixMeta? = null
        val captureColdStart = providerSetting.responses56HistoryBreakpoints &&
            providerSetting.openAi56CacheTtl == OpenAiPromptCacheTtl.HYBRID_12H_30M
        val requestBody = buildRequestBody(
            providerSetting = providerSetting,
            messages = messages,
            params = params,
            stream = true,
            historyFlags = if (providerSetting.responses56HistoryBreakpoints) historyFlags else null,
            onColdStartPrefix = if (captureColdStart) { meta -> coldStartPrefix = meta } else null,
        )
        return streamWithOrderedKeyFailover(
            keyPoolMode = providerSetting.keyPoolMode,
            apiKeys = providerSetting.apiKey,
            providerId = providerSetting.id.toString(),
            keyRoulette = keyRoulette,
            allowFailover = allowOrderedKeyFailover(providerSetting, params),
            pinnedKey = resolvePinnedStGatewayKey(providerSetting),
        ) { selectedKey ->
            streamTextOnce(providerSetting, messages, params, requestBody, selectedKey, historyFlags, coldStartPrefix)
        }
    }

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    private fun streamTextOnce(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        requestBody: JsonObject,
        selectedKey: String,
        historyFlags: List<Boolean>,
        coldStartPrefix: Response56HistoryCache.ColdStartPrefixMeta? = null,
    ): Flow<StreamChunk> = callbackFlow {
        val cancelled = AtomicBoolean(false)
        fun isStreamLive(): Boolean = !cancelled.get() && !isClosedForSend && isActive
        if (!isStreamLive()) {
            awaitClose { cancelled.set(true) }
            return@callbackFlow
        }
        val endpoint = "${providerSetting.baseUrl}${providerSetting.responsesPath}".toHttpUrl()
        val history = projectResponse56History(
            provider = providerSetting,
            params = params,
            body = requestBody,
            endpoint = endpoint,
            historyFlags = historyFlags,
            coldStartPrefix = coldStartPrefix,
        )
        val wireBody = applyResponse56CacheTtl(
            provider = providerSetting,
            params = params,
            body = history?.body ?: requestBody,
            endpoint = endpoint,
        )
        // Compare source items before our own string-to-block conversion and marker rotation.
        val prefixObservation = observePrefix(
            providerSetting, params, requestBody, messages, history?.indices.orEmpty()
        )
        if (!isStreamLive()) {
            awaitClose { cancelled.set(true) }
            return@callbackFlow
        }
        val request = Request.Builder()
            .url(endpoint)
            .headers(params.orbisSourceHeaders())
            .post(json.encodeToString(wireBody).toRequestBody("application/json".toMediaType()))
            .addHeader("Authorization", "Bearer $selectedKey")
            .configureReferHeaders(providerSetting.baseUrl)
            .build().observeOrbisGatewayRequest(params, requestBody["model"]?.jsonPrimitive?.contentOrNull)

        Log.i(TAG, "streamText: request prepared, messages=${messages.size}")

        var prefixUsage: TokenUsage? = null
        var stUsageId: String? = null
        val usageSnapshots = mutableListOf<PrefixUsageSnapshot>()
        val stagedUsages = mutableListOf<Pair<TokenUsage, JsonObject>>()
        val decoder = ResponseApiStreamDecoder(onUsage = if (prefixObservation == null) null else { usage, raw ->
            stagedUsages += usage to raw
        })

        fun sendChunks(chunks: Iterable<StreamChunk>) {
            if (cancelled.get() || isClosedForSend) {
                stagedUsages.clear()
                return
            }
            var finishDelivered = false
            for (chunk in chunks) {
                if (cancelled.get() || isClosedForSend) {
                    stagedUsages.clear()
                    return
                }
                val result = trySend(chunk)
                if (result.isSuccess) {
                    if (chunk is StreamChunk.Finish) finishDelivered = true
                } else {
                    Log.w(TAG, "onEvent: chunk dropped, error=${result.exceptionOrNull()?.javaClass?.simpleName}")
                }
            }
            if (finishDelivered && stagedUsages.isNotEmpty() && !cancelled.get() && !isClosedForSend && prefixObservation != null) {
                val verified = stagedUsages.toList()
                stagedUsages.clear()
                verified.forEach { (usage, raw) ->
                    if (!cancelled.get() && !isClosedForSend) {
                        prefixUsage = prefixUsage.merge(usage)
                        if (usageSnapshots.size == 8) usageSnapshots.removeAt(1)
                        usageSnapshots.add(prefixUsageSnapshot(raw))
                        reportPrefixUsage(params, prefixObservation, requireNotNull(prefixUsage), usageSnapshots, stUsageId)
                    }
                }
            } else {
                stagedUsages.clear()
            }
        }

        val listener = OpenAIStreamListener(decoder, ::sendChunks, observeResponse@{ response ->
            if (cancelled.get() || isClosedForSend) return@observeResponse
            request.observeOrbisGatewayResponse(response)
            val parsed = me.rerere.ai.util.parseStUsageIdHeader(response.header("X-ST-Usage-ID"))
            if (parsed != null) {
                stUsageId = parsed
                if (prefixObservation != null && !cancelled.get() && !isClosedForSend) {
                    try {
                        val updated = prefixUsage?.let { prefixObservation.withUsage(it, usageSnapshots, parsed) }
                            ?: prefixObservation.withStUsageId(parsed)
                        params.onPrefixObservation?.invoke(updated)
                    } catch (_: Exception) { }
                }
            }
        }) { error -> close(error) }

        val eventSource = EventSources.createFactory(client)
            .newEventSource(request, listener)
        if (cancelled.get() || isClosedForSend) eventSource.cancel()

        awaitClose {
            cancelled.set(true)
            println("[awaitClose] 关闭eventSource ")
            eventSource.cancel()
        }
        // trySend 在缓冲满时会静默丢弃 delta，导致回复中间缺字 (#1295)，因此缓冲必须无界
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    internal fun buildRequestBody(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean,
        historyFlags: MutableList<Boolean>? = null,
        onColdStartPrefix: ((Response56HistoryCache.ColdStartPrefixMeta) -> Unit)? = null,
    ): JsonObject {
        me.rerere.ai.util.checkDeepSeekFilesTarget(messages, providerSetting.baseUrl,
            params.customBody.lastOrNull { it.key == "model" }?.value?.let { (it as? JsonPrimitive)?.contentOrNull } ?: params.model.modelId)
        val host = providerSetting.baseUrl.toHttpUrl().host
        val capabilities = resolveResponseProviderCapabilities(host)
        return buildJsonObject {
            put("model", params.model.modelId)
            put("stream", stream)
            put("store", false)

            if (isModelAllowTemperature(params.model)) {
                if (params.temperature != null) put("temperature", params.temperature)
                if (params.topP != null) put("top_p", params.topP)
            }
            if (params.maxTokens != null) put("max_output_tokens", params.maxTokens)

            // system instructions
            messages.singleSystemMessageWithHostNotices()?.let { systemMessage ->
                val parts = systemMessage.parts
                put(
                    "instructions",
                    parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text })
            }

            // messages
            put(
                "input",
                buildMessages(
                    messages = messages,
                    includeHistoryReasoning = providerSetting.includeHistoryReasoning,
                    targetModelId = params.model.modelId,
                    targetModelUuid = params.model.id,
                    modelIdByUuid = params.modelIdByUuid,
                    historyFlags = historyFlags,
                    onColdStartPrefix = onColdStartPrefix,
                )
            )

            // reasoning
            if (params.model.abilities.contains(ModelAbility.REASONING)) {
                val level = params.reasoningLevel
                put("reasoning", buildJsonObject {
                    if (capabilities.supportsReasoningSummary) {
                        put("summary", "auto")
                    }
                    if (level != ReasoningLevel.AUTO) {
                        put("effort", level.effort)
                    }
                })
                if (capabilities.supportEncryptedContent) {
                    put("include", buildJsonArray {
                        add("reasoning.encrypted_content")
                    })
                }
            }

            // tools
            // Response API 的 tools 是扁平数组, 函数工具和内置工具可以共存, 必须写在同一个 key 下,
            // 否则后写入的会覆盖前者
            val useFunctionTools =
                params.model.abilities.contains(ModelAbility.TOOL) && params.tools.isNotEmpty()
            if (useFunctionTools || params.model.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    if (useFunctionTools) {
                        params.tools.sortedBy { it.name }.forEach { tool ->
                            add(buildJsonObject {
                                put("type", "function")
                                put("name", tool.name)
                                put("description", tool.description)
                                put(
                                    "parameters",
                                    me.rerere.ai.util.stableSchemaObjects(
                                        json.encodeToJsonElement(
                                            tool.parameters()
                                        ).validateToolSchemaReferences(tool.name)
                                    )
                                )
                            })
                        }
                    }
                    // built-in tools
                    params.model.tools.sortedBy { it::class.simpleName ?: it.toString() }.forEach { builtInTool ->
                        when (builtInTool) {
                            BuiltInTools.Search -> {
                                add(buildJsonObject {
                                    put("type", "web_search")
                                })
                            }

                            BuiltInTools.UrlContext -> {} // not supported

                            BuiltInTools.ImageGeneration -> {
                                add(buildJsonObject {
                                    put("type", "image_generation")
                                    put("model", "gpt-image-2")
                                })
                            }
                        }
                    }
                }
            }
        }.mergeCustomBody(params.customBody)
    }

    internal fun projectResponse56History(
        provider: ProviderSetting.OpenAI,
        params: TextGenerationParams,
        body: JsonObject,
        endpoint: okhttp3.HttpUrl,
        historyFlags: List<Boolean>,
        coldStartPrefix: Response56HistoryCache.ColdStartPrefixMeta? = null,
    ): Response56HistoryCache.Projection? {
        if (!provider.useResponseApi || !provider.responses56HistoryBreakpoints) return null
        return Response56HistoryCache.project(
            body = body,
            endpoint = endpoint,
            enabled = provider.responses56HistoryBreakpoints,
            isPlan = provider.chatGptAccountId != null,
            conversationId = params.orbisConversationId,
            customKeys = params.customBody.map { it.key },
            historyFlags = historyFlags,
            ttl = provider.openAi56CacheTtl,
            stepIndex = params.orbisStepIndex,
            coldStartPrefix = coldStartPrefix,
        )
    }

    internal fun applyResponse56CacheTtl(
        provider: ProviderSetting.OpenAI,
        params: TextGenerationParams,
        body: JsonObject,
        endpoint: okhttp3.HttpUrl,
    ): JsonObject = Response56HistoryCache.applyCacheTtlOption(
        body = body,
        endpoint = endpoint,
        ttl = provider.openAi56CacheTtl,
        isPlan = provider.chatGptAccountId != null,
        customKeys = params.customBody.map { it.key },
    )

    private fun observePrefix(
        provider: ProviderSetting.OpenAI,
        params: TextGenerationParams,
        body: JsonObject,
        messages: List<UIMessage>,
        historyIndices: List<Int> = emptyList(),
    ): PrefixObservation? = observeResponsesPrefix(
        provider = provider,
        params = params,
        body = body,
        messages = messages,
        protocol = "openai_responses",
        slotSuffix = if (provider.responses56HistoryBreakpoints) "responses_h56" else "responses",
        historyIndices = historyIndices,
    )

    private fun reportPrefixUsage(
        params: TextGenerationParams,
        observation: PrefixObservation?,
        usage: TokenUsage,
        snapshots: List<PrefixUsageSnapshot> = emptyList(),
        stUsageId: String? = null,
    ) = reportResponsesPrefixUsage(params, observation, usage, snapshots, stUsageId)

    internal fun buildMessages(messages: List<UIMessage>) = buildMessages(
        messages = messages,
        includeHistoryReasoning = true,
        targetModelId = null,
        targetModelUuid = null,
        modelIdByUuid = emptyMap(),
    )

    private fun isReplayableHumanTextPart(part: UIMessagePart.Text): Boolean =
        part.text.isNotBlank() &&
            part.metadata?.get("request_only") != JsonPrimitive(true) &&
            part.metadata?.get("human_authored") != JsonPrimitive(false) &&
            part.metadata?.get("source") != JsonPrimitive("orbis_prompt_injection")

    private fun isReplayableUserTimePart(part: UIMessagePart.Text): Boolean =
        part.text.isNotBlank() &&
            part.metadata?.get("orbis_user_message_time_projection") == JsonPrimitive(true) &&
            part.metadata?.get("source") == JsonPrimitive("orbis_user_message_time")

    private fun isKnownTransientUserTextPart(part: UIMessagePart.Text): Boolean =
        part.text.isNotBlank() &&
            !isReplayableUserTimePart(part) && (
                part.metadata?.get("request_only") == JsonPrimitive(true) ||
                    part.metadata?.get("human_authored") == JsonPrimitive(false) ||
                    part.metadata?.get("source") == JsonPrimitive("orbis_prompt_injection")
            )

    private fun extractColdStartPrefixMeta(message: UIMessage): Response56HistoryCache.ColdStartPrefixMeta? {
        if (message.role != MessageRole.USER || message.isSynthetic ||
            message.orbisRecalled || message.orbisEvent != null
        ) return null
        if (message.parts.isEmpty() || message.parts.any { it !is UIMessagePart.Text }) return null
        val textParts = message.parts.filterIsInstance<UIMessagePart.Text>()
        if (textParts.any { it.text.isBlank() }) return null
        var splitIndex = -1
        var hasHuman = false
        for ((index, part) in textParts.withIndex()) {
            val human = isReplayableHumanTextPart(part)
            val replayable = human || isReplayableUserTimePart(part)
            if (replayable) {
                splitIndex = index
                if (human) hasHuman = true
            } else {
                break
            }
        }
        if (splitIndex < 0 || !hasHuman) return null
        for (index in (splitIndex + 1) until textParts.size) {
            if (!isKnownTransientUserTextPart(textParts[index])) return null
        }
        return Response56HistoryCache.ColdStartPrefixMeta(
            blockTexts = textParts.map { it.text },
            splitBlockIndex = splitIndex,
        )
    }

    internal fun buildMessages(
        messages: List<UIMessage>,
        includeHistoryReasoning: Boolean = true,
        targetModelId: String? = null,
        targetModelUuid: kotlin.uuid.Uuid? = null,
        modelIdByUuid: Map<kotlin.uuid.Uuid, String> = emptyMap(),
        historyFlags: MutableList<Boolean>? = null,
        onColdStartPrefix: ((Response56HistoryCache.ColdStartPrefixMeta) -> Unit)? = null,
    ) = buildJsonArray {
        val filtered = messages.projectCompactionPairsForProvider(native = false)
            .filter { message ->
                message.role != MessageRole.SYSTEM && (
                    message.isValidToUpload() || message.parts.any { part ->
                        part is UIMessagePart.Reasoning &&
                            part.metadataAs<OpenAIReasoningMetadata>()?.encryptedContent != null
                    }
                )
            }
        val activeTurnUserIndex = me.rerere.ai.util.lastActiveTurnUserIndex(filtered)
        if (onColdStartPrefix != null && filtered.size == 1 && activeTurnUserIndex == 0) {
            extractColdStartPrefixMeta(filtered[0])?.let(onColdStartPrefix)
        }
        filtered.forEachIndexed { idx, message ->
            if (message.role == MessageRole.ASSISTANT) {
                val isHistorical = idx < activeTurnUserIndex
                val includeReasoning = if (!isHistorical) {
                    true
                } else {
                    includeHistoryReasoning && me.rerere.ai.util.shouldIncludeHistoricalReasoningForTarget(
                        message = message,
                        targetModelId = targetModelId,
                        targetModelUuid = targetModelUuid,
                        targetProviderHint = "openai",
                        modelIdLookup = modelIdByUuid::get,
                    )
                }
                addAssistantItems(
                    message = message,
                    includeReasoning = includeReasoning,
                    requireOpenAiMetadata = targetModelId != null && isHistorical,
                )
            } else {
                if (addUserItems(message) && message.role == MessageRole.USER) {
                    historyFlags?.add(
                        idx < activeTurnUserIndex && !message.isSynthetic && !message.orbisRecalled &&
                            message.orbisEvent == null &&
                            message.parts.any { part ->
                                part is UIMessagePart.Text && isReplayableHumanTextPart(part)
                            } &&
                            message.parts.all { part ->
                                part is UIMessagePart.Text &&
                                    (isReplayableUserTimePart(part) || isReplayableHumanTextPart(part))
                            }
                    )
                }
            }
        }
    }

    private fun JsonArrayBuilder.addAssistantItems(
        message: UIMessage,
        includeReasoning: Boolean = true,
        requireOpenAiMetadata: Boolean = false,
    ) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<UIMessagePart>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    val emittedReasoningIds = mutableSetOf<String>()
                    group.parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Reasoning -> {
                                if (!includeReasoning) return@forEach
                                val reasoningMetadata = part.metadataAs<OpenAIReasoningMetadata>()
                                if (requireOpenAiMetadata &&
                                    reasoningMetadata?.encryptedContent == null &&
                                    reasoningMetadata?.reasoningId == null
                                ) {
                                    return@forEach
                                }
                                val reasoningId = reasoningMetadata?.reasoningId
                                if (reasoningId != null && !emittedReasoningIds.add(reasoningId)) {
                                    return@forEach
                                }
                                // 先输出累积的文本/图片内容
                                if (contentBuffer.isNotEmpty()) {
                                    addContentItem(MessageRole.ASSISTANT, contentBuffer)
                                    contentBuffer.clear()
                                }
                                // 输出 reasoning item
                                val reasoningParts = if (reasoningId == null) {
                                    listOf(part)
                                } else {
                                    group.parts.filterIsInstance<UIMessagePart.Reasoning>().filter {
                                        it.metadataAs<OpenAIReasoningMetadata>()?.reasoningId == reasoningId
                                    }
                                }
                                add(buildJsonObject {
                                    put("type", "reasoning")
                                    reasoningId?.let { put("id", it) }
                                    put("summary", buildJsonArray {
                                        reasoningParts
                                            .filter { it.reasoningType == ReasoningType.SUMMARY_TEXT }
                                            .filter { it.reasoning.isNotEmpty() }
                                            .forEach {
                                                add(buildJsonObject {
                                                    put("type", "summary_text")
                                                    put("text", it.reasoning)
                                                })
                                            }
                                    })
                                    val encryptedContent = reasoningMetadata?.encryptedContent
                                    val content = reasoningParts
                                        .filter { it.reasoningType == ReasoningType.REASONING_TEXT }
                                        .filter { it.reasoning.isNotEmpty() }
                                    if (encryptedContent == null && content.isNotEmpty()) {
                                        put("content", buildJsonArray {
                                            content.forEach {
                                                add(buildJsonObject {
                                                    put("type", "reasoning_text")
                                                    put("text", it.reasoning)
                                                })
                                            }
                                        })
                                    }
                                    encryptedContent?.let {
                                        put("encrypted_content", it)
                                    }
                                })
                            }

                            is UIMessagePart.Image -> {
                                if (contentBuffer.isNotEmpty()) {
                                    addContentItem(MessageRole.ASSISTANT, contentBuffer)
                                    contentBuffer.clear()
                                }
                                addContentItem(MessageRole.USER, listOf(part))
                            }

                            is UIMessagePart.Text -> {
                                contentBuffer.add(part)
                            }

                            is UIMessagePart.ServerTool -> {
                                if (contentBuffer.isNotEmpty()) {
                                    addContentItem(MessageRole.ASSISTANT, contentBuffer)
                                    contentBuffer.clear()
                                }
                                addServerToolItem(part)
                            }

                            else -> {}
                        }
                    }
                }

                is PartGroup.Tools -> {
                    // 先输出累积的内容
                    if (contentBuffer.isNotEmpty()) {
                        addContentItem(MessageRole.ASSISTANT, contentBuffer)
                        contentBuffer.clear()
                    }

                    // 同一批并发工具调用需先输出全部 function_call，再输出对应结果。
                    group.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function_call")
                            put("call_id", tool.toolCallId)
                            put("name", tool.toolName)
                            // 使用 inputAsJson() 归一化，避免流式中断导致的残缺 JSON 被发送
                            put("arguments", tool.inputAsJson().toString())
                        })
                    }
                    group.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function_call_output")
                            put("call_id", tool.toolCallId)
                            val hasImage = tool.output.any { it is UIMessagePart.Image }
                            if (hasImage) {
                                putJsonArray("output") {
                                    tool.output.forEach { part ->
                                        when (part) {
                                            is UIMessagePart.Image -> add(buildJsonObject {
                                                part.encodeBase64().onSuccess { encoded ->
                                                    put("type", "input_image")
                                                    put("image_url", encoded.base64)
                                                }.onFailure {
                                                    Log.w(TAG, "tool result image encoding failed, error=${it.javaClass.simpleName}")
                                                    put("type", "input_text")
                                                    put("text", "图片编码为base64失败")
                                                }
                                            })
                                            is UIMessagePart.Text -> add(buildJsonObject {
                                                put("type", "input_text")
                                                put("text", part.text)
                                            })
                                            else -> {}
                                        }
                                    }
                                }
                            } else {
                                put(
                                    "output",
                                    tool.output.filterIsInstance<UIMessagePart.Text>()
                                        .joinToString("\n") { it.text }
                                )
                            }
                        })
                    }
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty()) {
            addContentItem(MessageRole.ASSISTANT, contentBuffer)
        }
    }

    private fun JsonArrayBuilder.addServerToolItem(tool: UIMessagePart.ServerTool) {
        val metadata = tool.metadataAs<ServerToolMetadata>()
        val protocol = metadata?.protocol
        if (protocol != null && protocol != ServerToolProtocol.OPENAI_RESPONSES) return

        val rawCall = metadata?.call.takeIf { protocol == ServerToolProtocol.OPENAI_RESPONSES }
        if (rawCall != null) {
            add(rawCall)
            return
        }

        add(buildJsonObject {
            put("type", "${tool.toolName.removeSuffix("_call")}_call")
            put("id", tool.toolCallId)
            put("status", tool.status.toOpenAIStatus())
            tool.input?.let { input ->
                if (tool.toolName.removeSuffix("_call") == "web_search") put("action", input)
                else if (input is JsonObject) input.forEach { (key, value) -> put(key, value) }
                else put("input", input)
            }
            tool.output?.let { put("output", it) }
        })
    }

    private fun JsonArrayBuilder.addUserItems(message: UIMessage): Boolean {
        val contentParts = message.parts.filter { it is UIMessagePart.Text || it is UIMessagePart.Image || it.deepSeekFileId() != null }
        if (contentParts.isEmpty()) return false
        addContentItem(message.role, contentParts)
        return true
    }

    private fun JsonArrayBuilder.addContentItem(role: MessageRole, parts: List<UIMessagePart>) {
        if (parts.isEmpty()) return

        add(buildJsonObject {
            put("role", JsonPrimitive(role.name.lowercase()))

            if (parts.isOnlyTextPart()) {
                put("content", (parts.first() as UIMessagePart.Text).text)
            } else {
                putJsonArray("content") {
                    parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", if (role == MessageRole.USER) "input_text" else "output_text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                add(buildJsonObject {
                                    part.encodeBase64().onSuccess { encodedImage ->
                                        put("type", "input_image")
                                        put("image_url", encodedImage.base64)
                                    }.onFailure {
                                        Log.w(TAG, "image encoding failed, error=${it.javaClass.simpleName}")
                                        put("type", "input_text")
                                        put("text", "图片编码为base64失败")
                                    }
                                })
                            }

                            is UIMessagePart.Document -> part.deepSeekFileBlock("responses")?.let { add(it) }
                            else -> {}
                        }
                    }
                }
            }
        })
    }

    internal fun parseResponseOutput(jsonObject: JsonObject): TextGenerationResult {
        val outputs = jsonObject["output"]?.jsonArray ?: error("output not found")
        val parts = arrayListOf<UIMessagePart>()

        outputs.forEach { outputItem ->
            val output = outputItem.jsonObject
            val type = output["type"]?.jsonPrimitive?.content ?: error("output type not found")
            when (type) {
                "reasoning" -> {
                    val reasoningMetadata = OpenAIReasoningMetadata(
                        reasoningId = output["id"]?.jsonPrimitive?.contentOrNull,
                        encryptedContent = output["encrypted_content"]?.jsonPrimitive?.contentOrNull,
                    ).toMetadata()
                    val reasoningPartStart = parts.size
                    output["summary"]?.jsonArray.orEmpty().map { it.jsonObject }.forEach { part ->
                        val partType = part["type"]?.jsonPrimitive?.content ?: error("part type not found")
                        when (partType) {
                            "summary_text" -> {
                                val text = part["text"]?.jsonPrimitive?.content ?: error("text not found")
                                parts.add(
                                    UIMessagePart.Reasoning(
                                        reasoning = text,
                                        createdAt = Clock.System.now(),
                                        finishedAt = Clock.System.now(),
                                        metadata = reasoningMetadata,
                                        reasoningType = ReasoningType.SUMMARY_TEXT,
                                    )
                                )
                            }
                        }
                    }
                    output["content"]?.jsonArray.orEmpty().map { it.jsonObject }.forEach { part ->
                        if (part["type"]?.jsonPrimitive?.contentOrNull == "reasoning_text") {
                            parts.add(
                                UIMessagePart.Reasoning(
                                    reasoning = part["text"]?.jsonPrimitive?.content ?: error("text not found"),
                                    createdAt = Clock.System.now(),
                                    finishedAt = Clock.System.now(),
                                    metadata = reasoningMetadata,
                                    reasoningType = ReasoningType.REASONING_TEXT,
                                )
                            )
                        }
                    }
                    if (parts.size == reasoningPartStart) {
                        parts.add(
                            UIMessagePart.Reasoning(
                                reasoning = "",
                                createdAt = Clock.System.now(),
                                finishedAt = Clock.System.now(),
                                metadata = reasoningMetadata,
                                reasoningType = ReasoningType.REASONING_TEXT,
                            )
                        )
                    }
                }

                "function_call" -> {
                    val callId = output["call_id"]?.jsonPrimitive?.content ?: error("call_id not found")
                    val name = output["name"]?.jsonPrimitive?.content ?: error("name not found")
                    val arguments =
                        output["arguments"]?.jsonPrimitive?.content ?: error("arguments not found")
                    parts.add(
                        UIMessagePart.Tool(
                            toolCallId = callId,
                            toolName = name,
                            input = arguments,
                            output = emptyList()
                        )
                    )
                }

                "message" -> {
                    val content = output["content"]?.jsonArray ?: error("content not found")
                    content.map { it.jsonObject }.forEach { part ->
                        val partType = part["type"]?.jsonPrimitive?.content ?: error("part type not found")
                        when (partType) {
                            "output_text" -> {
                                val text = part["text"]?.jsonPrimitive?.content ?: error("text not found")
                                parts.add(
                                    UIMessagePart.Text(
                                        text = text
                                    )
                                )
                            }

                            else -> error("unknown part type $partType")
                        }
                    }
                }

                else -> if (isOpenAIServerToolCall(type)) {
                    parts.add(output.toOpenAIServerTool())
                }
            }
        }

        val status = jsonObject["status"]?.jsonPrimitive?.contentOrNull
        val incompleteReason = jsonObject["incomplete_details"]?.jsonObjectOrNull
            ?.get("reason")?.jsonPrimitive?.contentOrNull
        val finishReason = if (status == "incomplete" && incompleteReason != null) {
            "$status:$incompleteReason"
        } else {
            status
        }

        return TextGenerationResult(
            id = jsonObject["id"]?.jsonPrimitive?.contentOrNull ?: "",
            model = jsonObject["model"]?.jsonPrimitive?.contentOrNull ?: "",
            message = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = parts,
            ),
            finishReason = finishReason,
            usage = parseTokenUsage(jsonObject["usage"]?.jsonObject)
        )
    }

    private fun parseTokenUsage(jsonObject: JsonObject?): TokenUsage? {
        if (jsonObject == null) return null
        val cachedTokens = jsonObject["input_tokens_details"]?.jsonObjectOrNull?.get("cached_tokens")?.jsonPrimitive?.intOrNull
        return TokenUsage(
            promptTokens = jsonObject["input_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            completionTokens = jsonObject["output_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            totalTokens = jsonObject["total_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            cachedTokens = cachedTokens ?: 0,
            cachedTokensReported = cachedTokens != null,
        )
    }
}

internal fun isOpenAIServerToolCall(type: String): Boolean =
    type.endsWith("_call") && type !in setOf(
        "function_call",
        "custom_tool_call",
        "computer_call",
        "local_shell_call",
        "shell_call",
        "image_generation_call",
    )

internal fun JsonObject.toOpenAIServerTool(): UIMessagePart.ServerTool {
    val type = get("type")?.jsonPrimitive?.contentOrNull ?: "server_tool_call"
    val protocolFields = setOf("type", "id", "status", "result", "output")
    val input = get("action") ?: JsonObject(filterKeys { it !in protocolFields })
        .takeUnless { it.isEmpty() }
    return UIMessagePart.ServerTool(
        toolCallId = get("id")?.jsonPrimitive?.contentOrNull ?: "",
        toolName = type.removeSuffix("_call"),
        input = input,
        output = get("output") ?: get("result"),
        status = get("status")?.jsonPrimitive?.contentOrNull.toServerToolStatus(),
        metadata = ServerToolMetadata(
            protocol = ServerToolProtocol.OPENAI_RESPONSES,
            call = this,
        ).toMetadata(),
    )
}

internal fun String?.toServerToolStatus(): ServerToolStatus = when (this) {
    "completed" -> ServerToolStatus.COMPLETED
    "failed", "incomplete", "cancelled" -> ServerToolStatus.FAILED
    else -> ServerToolStatus.IN_PROGRESS
}

private fun ServerToolStatus.toOpenAIStatus(): String = when (this) {
    ServerToolStatus.IN_PROGRESS -> "in_progress"
    ServerToolStatus.COMPLETED -> "completed"
    ServerToolStatus.FAILED -> "failed"
}

private fun isModelAllowTemperature(model: Model): Boolean {
    return !ModelRegistry.OPENAI_O_MODELS.match(model.modelId) && !ModelRegistry.GPT_5.match(model.modelId)
}

private fun List<UIMessagePart>.isOnlyTextPart(): Boolean {
    val gonnaSend = filter { it is UIMessagePart.Text || it is UIMessagePart.Image || it.deepSeekFileId() != null }.size
    val texts = filter { it is UIMessagePart.Text }.size
    return gonnaSend == texts && texts == 1
}

internal data class ResponseProviderCapabilities(
    val supportsReasoningSummary: Boolean = true,
    val supportEncryptedContent: Boolean = true
)

internal fun resolveResponseProviderCapabilities(host: String): ResponseProviderCapabilities {
    return when (host) {
        "ark.cn-beijing.volces.com" -> ResponseProviderCapabilities(
            supportsReasoningSummary = false,
            supportEncryptedContent = false
        )

        else -> ResponseProviderCapabilities()
    }
}

private fun normalizeResponsesInputElement(element: JsonElement): JsonObject {
    val obj = element as? JsonObject
    val role = when {
        obj?.get("role") is JsonPrimitive -> obj["role"]!!.jsonPrimitive.content
        obj?.get("type")?.jsonPrimitive?.contentOrNull == "function_call_output" -> "tool"
        obj?.get("type")?.jsonPrimitive?.contentOrNull in setOf("function_call", "reasoning") -> "assistant"
        else -> "unknown"
    }
    return buildJsonObject {
        put("role", role)
        put("content", element)
    }
}

internal fun observeResponsesPrefix(
    provider: ProviderSetting.OpenAI,
    params: TextGenerationParams,
    body: JsonObject,
    messages: List<UIMessage>,
    protocol: String = "openai_responses",
    slotSuffix: String = "responses",
    probe: DeepSeekPrefixProbe = DeepSeekPrefixProbe.shared,
    plan62Projected: Boolean = false,
    plan62Session: Boolean = false,
    historyIndices: List<Int> = emptyList(),
): PrefixObservation? {
    if (!provider.cacheDiagnostics) return null
    val callback = params.onPrefixObservation ?: return null
    val session = params.orbisConversationId ?: return null
    return try {
        val rawInstructions = body["instructions"]
        val instructionsText = (rawInstructions as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.content
        val rawInput = body["input"]
        val normalizedMessages = buildJsonArray {
            if (instructionsText != null) {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", instructionsText)
                })
            }
            when {
                rawInput is JsonArray -> rawInput.forEach { element ->
                    add(normalizeResponsesInputElement(element))
                }
                rawInput is JsonPrimitive && rawInput.isString -> add(buildJsonObject {
                    put("role", "user")
                    put("content", rawInput)
                })
                rawInput != null && rawInput !is JsonNull -> add(normalizeResponsesInputElement(rawInput))
            }
        }
        val stripInstructions = instructionsText != null || rawInstructions == null || rawInstructions is JsonNull ||
            ((rawInstructions as? JsonPrimitive)?.takeIf { it.isString }?.content?.isEmpty() == true)
        val normalizedBody = JsonObject(
            body.filterKeys { key -> key != "input" && (!stripInstructions || key != "instructions") } +
                ("messages" to normalizedMessages)
        )
        // A custom input array can swap two photos with identical text and part types.
        // Plan requests discard customBody when composing the wire request.
        val inputOverridden = protocol == "openai_responses" && params.customBody.any { it.key == "input" }
        val plan62 = protocol == "chatgpt_plan_responses" && Plan62.supported(body) &&
            rawInput is JsonArray
        val indexedSourceHints = if (plan62 && plan62Projected)
            Plan62.hints(messages, rawInput, instructionsText != null)
        else prefixResponsesSourceHints(messages, instructionsText, rawInput.takeUnless { inputOverridden })
        val layout = (if (plan62Projected) "_developer62" else "") +
            (if (plan62Session) "_session62" else "")
        val probeKey = "${provider.id}|$session|${body["model"]}|$slotSuffix$layout"
        val wire = if (plan62) probe.plan62.observe(probeKey, body, plan62Projected).copy(
            sessionHeader = plan62Session, prefixRequested = provider.plan62Prefix && Plan62.supportsPrefix(body),
            lowEffort = (body["reasoning"] as? JsonObject)?.get("effort") == JsonPrimitive("low"),
            astraVersion = when (body["model"]) {
                JsonPrimitive("gpt-6.2-astra") -> 62
                JsonPrimitive("gpt-6.3-astra") -> 63
                else -> null
            },
            nonNoticeSystems = messages.count { it.role == MessageRole.SYSTEM && !it.isHostContextNotice() }
        ) else null
        val observation = probe
            .observe(
                key = probeKey,
                body = normalizedBody,
                indexedSourceHints = indexedSourceHints,
            )
            .copy(protocol = protocol, plan62Wire = wire, responses56HistoryIndices = historyIndices)
            .withTurnContext(params)
        try {
            callback(observation)
        } catch (_: Exception) {
        }
        observation
    } catch (_: Exception) {
        null
    }
}

internal fun reportResponsesPrefixUsage(
    params: TextGenerationParams,
    observation: PrefixObservation?,
    usage: TokenUsage,
    snapshots: List<PrefixUsageSnapshot> = emptyList(),
    stUsageId: String? = null,
) {
    if (observation == null) return
    try {
        params.onPrefixObservation?.invoke(observation.withUsage(usage, snapshots, stUsageId))
    } catch (_: Exception) {
    }
}
