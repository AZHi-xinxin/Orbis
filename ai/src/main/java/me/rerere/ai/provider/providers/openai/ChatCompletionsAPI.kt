package me.rerere.ai.provider.providers.openai

import me.rerere.ai.util.deepSeekFileId
import me.rerere.ai.util.deepSeekFileBlock
import me.rerere.ai.util.orbisSourceHeaders
import me.rerere.ai.util.AttachmentMaterialLayoutPolicy
import me.rerere.ai.util.chatCompletionsHostMemoryLayout
import me.rerere.ai.util.chatCompletionsHostMemoryLayoutWithAttachmentPolicy
import me.rerere.ai.util.isAttachmentMaterialHostData
import me.rerere.ai.util.isRequestHostDataMessage
import me.rerere.ai.ui.hasCompactionPairMarker
import me.rerere.ai.util.projectCompactionPairsForProvider
import me.rerere.ai.util.proHostNoticeDataLayout
import me.rerere.ai.util.observeOrbisGatewayRequest
import me.rerere.ai.util.observeOrbisGatewayResponse
import me.rerere.ai.util.StGatewayPeers
import me.rerere.ai.util.orbisGatewayControlHttpClient
import me.rerere.ai.util.rejectDuplicateControlKeys
import okhttp3.HttpUrl
import java.util.UUID

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.validateToolSchemaReferences
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.OpenRouterReasoningMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.GoogleChatCompletionsThoughtMetadata
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.embeddedHttp200ErrorOrNull
import me.rerere.ai.util.executeWithOrderedKeyFailover
import me.rerere.ai.util.streamWithOrderedKeyFailover
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.encodeWireAudio
import me.rerere.ai.util.encodeWireVideo
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.toHeaders
import me.rerere.common.http.awaitAndUse
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.sse.EventSources
import kotlin.time.Clock

private const val TAG = "ChatCompletionsAPI"

class ChatCompletionsAPI internal constructor(
    private val client: OkHttpClient,
    private val keyRoulette: KeyRoulette,
    private val explicitPrefixCache: OpenAiExplicitPrefixCache,
) : OpenAIImpl {
    constructor(
        client: OkHttpClient,
        keyRoulette: KeyRoulette,
    ) : this(client, keyRoulette, OpenAiExplicitPrefixCache.shared)
    private data class PreparedOutboundRequest(
        val endpoint: HttpUrl,
        val authorization: String,
        val body: JsonObject,
        val attachmentMaterialPolicy: AttachmentMaterialLayoutPolicy = AttachmentMaterialLayoutPolicy.KEEP_IN_USER,
        val callerOwnedMessages: Boolean = false,
    )

    private suspend fun prepareOutboundRequest(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean,
        keyOverride: String? = null,
    ): PreparedOutboundRequest {
        val endpoint = "${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}".toHttpUrl()
        val selectedKey = keyOverride ?: (params.gatewayImageTurn?.key(endpoint, providerSetting.id.toString()) {
            keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString())
        } ?: keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()))
        val authorization = "Bearer $selectedKey"
        val callerOwnedMessages = params.customBody.any { it.key == "messages" }
        val hasAttachmentMaterial = !callerOwnedMessages && messages.any { msg ->
            msg.role == MessageRole.USER && msg.parts.any { it.isAttachmentMaterialHostData() }
        }

        var requestBody = buildChatCompletionRequest(
            messages = messages,
            params = params,
            providerSetting = providerSetting,
            stream = stream,
            isStGatewayOverride = true, // Apply tool-image layout below after credential-bound ST resolution.
            attachmentMaterialPolicy = AttachmentMaterialLayoutPolicy.KEEP_IN_USER,
        )
        val effectiveModel = (requestBody["model"] as? JsonPrimitive)?.contentOrNull ?: params.model.modelId
        var resolvedStClassification: StGatewayClassification? = null
        suspend fun classifyStGateway(): StGatewayClassification =
            resolvedStClassification ?: resolveStGatewayClassification(endpoint, authorization, params, requestBody)
                .also { resolvedStClassification = it }

        val attachmentPolicy = if (!hasAttachmentMaterial) {
            AttachmentMaterialLayoutPolicy.KEEP_IN_USER
        } else {
            val scopeDigest = attachmentMaterialScopeDigest(endpoint, authorization, effectiveModel)
            val frozen = params.attachmentMaterialTurn?.frozenPolicyFor(scopeDigest)
            val frozenStillValid = frozen != null && (
                frozen != AttachmentMaterialLayoutPolicy.LIFT_TO_HOST_DATA ||
                    params.confirmedStAttachmentDataProjection ||
                    StGatewayPeers.knownNonSystemHostDataStatus(endpoint, authorization, effectiveModel) != false
                )
            if (frozen != null && frozenStillValid) {
                frozen
            } else {
                resolveAttachmentMaterialPolicy(
                    endpoint = endpoint,
                    authorization = authorization,
                    effectiveModel = effectiveModel,
                    params = params,
                    requestBody = requestBody,
                    onProbeClassification = { resolvedStClassification = it },
                ).also { policy ->
                    params.attachmentMaterialTurn?.freeze(scopeDigest, policy)
                }
            }
        }

        if (hasAttachmentMaterial && attachmentPolicy != AttachmentMaterialLayoutPolicy.KEEP_IN_USER) {
            requestBody = buildChatCompletionRequest(
                messages = messages,
                params = params,
                providerSetting = providerSetting,
                stream = stream,
                isStGatewayOverride = true,
                attachmentMaterialPolicy = attachmentPolicy,
                onSubtitlesOmittedLocally = params.attachmentMaterialTurn?.let { turn ->
                    { hasImages -> turn.notifySubtitlesOmittedLocally(hasImages) }
                },
            )
        }
        if (!callerOwnedMessages && hasToolImageInMessages(requestBody)) {
            // Only rewrite tool images to a trailing user carrier when non-ST is confirmed.
            // Both CONFIRMED_ST and UNCONFIRMED (e.g. 401/403/503/timeout/transient) keep role=tool intact.
            val useNonStLayout = classifyStGateway() == StGatewayClassification.CONFIRMED_NON_ST
            requestBody = chatCompletionsToolImageLayout(requestBody, isStGateway = !useNonStLayout)
        }
        if (!callerOwnedMessages) {
            val finalModel = (requestBody["model"] as? JsonPrimitive)?.contentOrNull ?: params.model.modelId
            val needsNameCheck = isXaiHost(endpoint.host) ||
                (isGrokModelId(finalModel) && hasNonUserMessageName(requestBody))
            if (needsNameCheck) {
                val stripNonUserNames = isXaiHost(endpoint.host) || endpoint.host == "openrouter.ai" ||
                    classifyStGateway() == StGatewayClassification.CONFIRMED_NON_ST
                if (stripNonUserNames) {
                    requestBody = stripNonUserMessageNames(requestBody)
                }
            }
        }
        params.gatewayImageTurn?.let { turn ->
            if (turn.supported == null && !me.rerere.ai.util.GatewayImagePeers.known(endpoint)) turn.supported = false
            if (turn.supported != false || turn.referencesUsed) requestBody = me.rerere.ai.util.GatewayImageFiles(client).project(
                requestBody, endpoint, authorization, turn)
        }
        return PreparedOutboundRequest(endpoint, authorization, requestBody, attachmentPolicy, callerOwnedMessages)
    }

    private fun allowOrderedKeyFailover(
        providerSetting: ProviderSetting.OpenAI,
        params: TextGenerationParams,
    ): Boolean {
        val endpoint = "${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}".toHttpUrl()
        if (me.rerere.ai.util.GatewayImagePeers.known(endpoint)) return false
        if (params.gatewayImageTurn?.hasStGatewaySignal == true) return false
        if (hasExplicitStHeaders(params)) return false
        val keys = KeyRoulette.splitKeys(providerSetting.apiKey)
        if (keys.any { StGatewayPeers.known(endpoint, "Bearer $it") }) return false
        return true
    }

    /**
     * On non-official/custom hosts (including loopback ST gateways), verify via the read-only
     * `/v1/turns/thread-status` probe BEFORE failing over to a second API key so an ST gateway
     * returning upstream 402/429 never has its valid gateway token swapped for an unrelated key.
     */
    private suspend fun isConfirmedStGatewayBeforeFailover(
        providerSetting: ProviderSetting.OpenAI,
        params: TextGenerationParams,
        selectedKey: String,
    ): Boolean {
        val endpoint = "${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}".toHttpUrl()
        if (isKnownDirectNonStProviderHost(endpoint.host)) return false
        val auth = "Bearer $selectedKey"
        if (StGatewayPeers.known(endpoint, auth)) return true
        if (StGatewayPeers.knownNonSt(endpoint, auth)) return false
        val effectiveModel = params.customBody.lastOrNull { it.key == "model" }?.value
            ?.let { (it as? JsonPrimitive)?.contentOrNull } ?: params.model.modelId
        val probeBody = buildJsonObject { put("model", effectiveModel) }
        return resolveStGatewayClassification(endpoint, auth, params, probeBody) == StGatewayClassification.CONFIRMED_ST
    }

    private fun resolvePinnedStGatewayKey(
        providerSetting: ProviderSetting.OpenAI,
    ): String {
        val endpoint = "${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}".toHttpUrl()
        val keys = KeyRoulette.splitKeys(providerSetting.apiKey)
        return keys.firstOrNull { StGatewayPeers.known(endpoint, "Bearer $it") }
            ?: keys.firstOrNull()
            ?: providerSetting.apiKey.trim()
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        me.rerere.ai.provider.requireModelAccess(params.model)
        if (providerSetting.keyPoolMode != me.rerere.ai.provider.ApiKeyPoolMode.ORDERED_FAILOVER) {
            return@withContext generateTextOnce(providerSetting, messages, params, keyOverride = null)
        }
        if (!allowOrderedKeyFailover(providerSetting, params)) {
            return@withContext generateTextOnce(
                providerSetting,
                messages,
                params,
                keyOverride = resolvePinnedStGatewayKey(providerSetting),
            )
        }
        executeWithOrderedKeyFailover(
            keyPoolMode = providerSetting.keyPoolMode,
            apiKeys = providerSetting.apiKey,
            providerId = providerSetting.id.toString(),
            keyRoulette = keyRoulette,
            allowFailover = true,
            pinnedKey = resolvePinnedStGatewayKey(providerSetting),
            shouldSuppressFailover = { selectedKey, _ ->
                isConfirmedStGatewayBeforeFailover(providerSetting, params, selectedKey)
            },
        ) { selectedKey ->
            generateTextOnce(providerSetting, messages, params, keyOverride = selectedKey)
        }
    }

    private suspend fun generateTextOnce(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        keyOverride: String?,
    ): TextGenerationResult {
        val prepared = prepareOutboundRequest(providerSetting, messages, params, stream = false, keyOverride = keyOverride)
        val requestBody = prepared.body
        val prefixObservation = observePrefix(providerSetting, params, requestBody, messages, prepared.attachmentMaterialPolicy)
        val request = Request.Builder()
            .url(prepared.endpoint)
            .headers(params.orbisSourceHeaders())
            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
            .addHeader("Authorization", prepared.authorization)
            .configureReferHeaders(providerSetting.baseUrl)
            .apply {
                if (prepared.endpoint.host == "opencode.ai") {
                    params.sessionId?.let { header("x-opencode-session", it) }
                }
            }
            .build().observeOrbisGatewayRequest(params, requestBody["model"]?.jsonPrimitive?.contentOrNull)

        Log.i(TAG, "generateText: request prepared, messages=${messages.size}")

        return client.newCall(request).awaitAndUse { response ->
            request.observeOrbisGatewayResponse(response)
            val stUsageId = me.rerere.ai.util.parseStUsageIdHeader(response.header("X-ST-Usage-ID"))
            if (!response.isSuccessful) throw openAIStreamFailure(null, response)

            val bodyStr = response.body.string()
            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
            val hasChoices = (bodyJson["choices"] as? JsonArray)?.isNotEmpty() == true
            bodyJson.embeddedHttp200ErrorOrNull(response, hasValidOutput = hasChoices)?.let { throw it }

            // 从 JsonObject 中提取必要的信息
            val id = bodyJson["id"]?.jsonPrimitive?.contentOrNull ?: ""
            val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: ""
            val choice = bodyJson["choices"]?.jsonArray?.get(0)?.jsonObject ?: error("choices is null")

            val message = choice["message"]?.jsonObject ?: throw Exception("message is null")
            val finishReason = choice["finish_reason"]
                ?.jsonPrimitive
                ?.content
                ?: "unknown"
            val usage = parseTokenUsage(bodyJson["usage"] as? JsonObject)
            if (usage != null) {
                reportPrefixUsage(params, prefixObservation, usage,
                    listOf(prefixUsageSnapshot(bodyJson["usage"] as JsonObject)), stUsageId)
            } else if (stUsageId != null && prefixObservation != null) {
                try { params.onPrefixObservation?.invoke(prefixObservation.withStUsageId(stUsageId)) } catch (_: Exception) { }
            }

            TextGenerationResult(
                id = id,
                model = model,
                message = parseMessage(message),
                finishReason = finishReason,
                usage = usage
            )
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        me.rerere.ai.provider.requireModelAccess(params.model)
        if (providerSetting.keyPoolMode != me.rerere.ai.provider.ApiKeyPoolMode.ORDERED_FAILOVER) {
            return streamTextOnce(providerSetting, messages, params, keyOverride = null)
        }
        if (!allowOrderedKeyFailover(providerSetting, params)) {
            return streamTextOnce(
                providerSetting,
                messages,
                params,
                keyOverride = resolvePinnedStGatewayKey(providerSetting),
            )
        }
        return streamWithOrderedKeyFailover(
            keyPoolMode = providerSetting.keyPoolMode,
            apiKeys = providerSetting.apiKey,
            providerId = providerSetting.id.toString(),
            keyRoulette = keyRoulette,
            allowFailover = true,
            pinnedKey = resolvePinnedStGatewayKey(providerSetting),
            shouldSuppressFailover = { selectedKey, _ ->
                isConfirmedStGatewayBeforeFailover(providerSetting, params, selectedKey)
            },
        ) { selectedKey ->
            streamTextOnce(providerSetting, messages, params, keyOverride = selectedKey)
        }
    }

    private fun streamTextOnce(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        keyOverride: String?,
    ): Flow<StreamChunk> = callbackFlow {
        val prepared = prepareOutboundRequest(providerSetting, messages, params, stream = true, keyOverride = keyOverride)
        val explicitPrefixAttempt = explicitPrefixCache.begin(
            endpoint = prepared.endpoint,
            authorization = prepared.authorization,
            providerId = providerSetting.id.toString(),
            conversationId = params.orbisConversationId,
            isChatGptPlan = providerSetting.chatGptAccountId != null,
            callerOwnedMessages = prepared.callerOwnedMessages,
            body = prepared.body,
        )
        val requestBody = Response56HistoryCache.applyCacheTtlOption(
            body = explicitPrefixAttempt?.body ?: prepared.body,
            endpoint = prepared.endpoint,
            ttl = providerSetting.openAi56CacheTtl,
            isPlan = providerSetting.chatGptAccountId != null,
            customKeys = params.customBody.map { it.key },
        )
        val prefixObservation = observePrefix(providerSetting, params, requestBody, messages, prepared.attachmentMaterialPolicy)
        val request = Request.Builder()
            .url(prepared.endpoint)
            .headers(params.orbisSourceHeaders())
            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
            .addHeader("Authorization", prepared.authorization)
            .addHeader("Content-Type", "application/json")
            .configureReferHeaders(providerSetting.baseUrl)
            .apply {
                if (prepared.endpoint.host == "opencode.ai") {
                    params.sessionId?.let { header("x-opencode-session", it) }
                }
            }
            .build().observeOrbisGatewayRequest(params, requestBody["model"]?.jsonPrimitive?.contentOrNull)

        Log.i(TAG, "streamText: request prepared, messages=${messages.size}")

        var prefixUsage: TokenUsage? = null
        var stUsageId: String? = null
        val usageSnapshots = mutableListOf<PrefixUsageSnapshot>()
        val decoder = ChatCompletionsStreamDecoder(onUsage = if(prefixObservation == null) null else { usage, raw ->
            prefixUsage = prefixUsage.merge(usage)
            // Preserve the first and the latest seven snapshots, without summing cumulative counts.
            if (usageSnapshots.size == 8) usageSnapshots.removeAt(1)
            usageSnapshots.add(prefixUsageSnapshot(raw))
            reportPrefixUsage(params, prefixObservation, requireNotNull(prefixUsage), usageSnapshots, stUsageId)
        }).also { it.explicitPrefixReceipt = explicitPrefixAttempt?.receipt }

        fun sendChunks(chunks: Iterable<StreamChunk>) {
            chunks.forEach { chunk ->
                trySend(chunk).onFailure { e ->
                    Log.w(TAG, "onEvent: chunk dropped, error=${e?.javaClass?.simpleName}")
                }
            }
        }

        val listener = OpenAIStreamListener(decoder, ::sendChunks, { response ->
            request.observeOrbisGatewayResponse(response)
            val parsed = me.rerere.ai.util.parseStUsageIdHeader(response.header("X-ST-Usage-ID"))
            if (parsed != null) {
                stUsageId = parsed
                if (prefixObservation != null) {
                    try {
                        val updated = prefixUsage?.let { prefixObservation.withUsage(it, usageSnapshots, parsed) }
                            ?: prefixObservation.withStUsageId(parsed)
                        params.onPrefixObservation?.invoke(updated)
                    } catch (_: Exception) { }
                }
            }
        }) { error ->
            // A cancelled channel is already closed, even if the last SSE frame arrives late.
            val closedHere = close(error)
            explicitPrefixAttempt?.finish(closedHere && error == null)
        }

        val eventSource = EventSources.createFactory(client).newEventSource(request, listener)

        awaitClose {
            println("[awaitClose] 关闭eventSource ")
            explicitPrefixAttempt?.finish(false)
            eventSource.cancel()
        }
        // trySend 在缓冲满时会静默丢弃 delta，导致回复中间缺字 (#1295)，因此缓冲必须无界
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    private fun observePrefix(provider: ProviderSetting.OpenAI, params: TextGenerationParams, body: JsonObject,
        messages: List<UIMessage>, attachmentMaterialPolicy: AttachmentMaterialLayoutPolicy = AttachmentMaterialLayoutPolicy.KEEP_IN_USER): PrefixObservation? {
        val callback=params.onPrefixObservation ?: return null
        val session=params.orbisConversationId ?: return null
        if(provider.baseUrl.toHttpUrl().host!="api.deepseek.com" && !provider.cacheDiagnostics) return null
        return try {
            val projected=if(provider.baseUrl.toHttpUrl().host=="api.deepseek.com" &&
                (body["model"] as? JsonPrimitive)?.contentOrNull=="deepseek-v4-pro")
                proHostNoticeDataLayout(messages) else chatCompletionsHostMemoryLayoutWithAttachmentPolicy(messages, attachmentMaterialPolicy)
            DeepSeekPrefixProbe.shared.observe("${provider.id}|$session|${body["model"]}",body,
                prefixSystemSourceHints(projected)).withTurnContext(params).also(callback)
        } catch(_: Exception) { null /* Diagnostics must never prevent a model request. */ }
    }

    private fun reportPrefixUsage(params: TextGenerationParams, observation: PrefixObservation?, usage: TokenUsage,
        snapshots: List<PrefixUsageSnapshot> = emptyList(), stUsageId: String? = null) {
        if (observation == null) return
        try { params.onPrefixObservation?.invoke(observation.withUsage(usage, snapshots, stUsageId)) } catch (_: Exception) { }
    }

    private fun buildChatCompletionRequest(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        providerSetting: ProviderSetting.OpenAI,
        stream: Boolean = false,
    ): JsonObject = buildChatCompletionRequest(
        messages = messages,
        params = params,
        providerSetting = providerSetting,
        stream = stream,
        isStGatewayOverride = null,
    )

    private fun buildChatCompletionRequest(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        providerSetting: ProviderSetting.OpenAI,
        stream: Boolean = false,
        isStGatewayOverride: Boolean? = null,
    ): JsonObject = buildChatCompletionRequest(
        messages = messages,
        params = params,
        providerSetting = providerSetting,
        stream = stream,
        isStGatewayOverride = isStGatewayOverride,
        attachmentMaterialPolicy = AttachmentMaterialLayoutPolicy.KEEP_IN_USER,
    )

    private fun buildChatCompletionRequest(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        providerSetting: ProviderSetting.OpenAI,
        stream: Boolean = false,
        isStGatewayOverride: Boolean? = null,
        attachmentMaterialPolicy: AttachmentMaterialLayoutPolicy = AttachmentMaterialLayoutPolicy.KEEP_IN_USER,
        onSubtitlesOmittedLocally: ((hasImages: Boolean) -> Unit)? = null,
    ): JsonObject {
        me.rerere.ai.util.checkDeepSeekFilesTarget(messages, providerSetting.baseUrl,
            params.customBody.lastOrNull { it.key == "model" }?.value?.let { (it as? JsonPrimitive)?.contentOrNull } ?: params.model.modelId)
        val endpoint = "${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}".toHttpUrl()
        val host = endpoint.host
        val isOpenRouter = host == "openrouter.ai"
        // Live V4 Pro probes lose the prefix cache with changing tail SYSTEM blocks.
        // Keep request-only host data on its human carrier for the official endpoint only.
        // Gateways (including ST) still need a separate SYSTEM block for source attribution.
        val effectiveModel = params.customBody.lastOrNull { it.key == "model" }?.value
            ?.let { (it as? JsonPrimitive)?.contentOrNull } ?: params.model.modelId
        val wireMessages = if (host == "api.deepseek.com" && effectiveModel == "deepseek-v4-pro")
            proHostNoticeDataLayout(messages) else chatCompletionsHostMemoryLayoutWithAttachmentPolicy(messages, attachmentMaterialPolicy, onSubtitlesOmittedLocally)
        val hasCompactionPairs = wireMessages.any { it.hasCompactionPairMarker() }
        val callerOwnedMessages = params.customBody.any { it.key == "messages" }
        val mightFilterHistoryReasoning = params.deepSeekReasoningFilter != null && (
            params.deepSeekReasoningFilter.mode != DeepSeekReasoningFilterMode.OFF ||
                wireMessages.any { it.hasManualReasoningScrubExclusion() }
            )
        val deferMessageBuild = !callerOwnedMessages && (hasCompactionPairs || mightFilterHistoryReasoning)
        val supportsGoogleSignatures = host == "generativelanguage.googleapis.com" ||
            host == "aiplatform.googleapis.com" || host.endsWith(".aiplatform.googleapis.com") ||
            effectiveModel.contains("gemini", ignoreCase = true) ||
            params.preserveGoogleToolSignaturesForEffectiveRoute
        val isGoogleSchemaTarget = isGoogleOpenAICompatibleTarget(host, effectiveModel) ||
            params.preserveGoogleToolSignaturesForEffectiveRoute
        val request = buildJsonObject {
            put("model", params.model.modelId)
            put(
                "messages",
                if (deferMessageBuild) JsonArray(emptyList()) else buildMessages(
                    // Keep saved metadata, but do not send a Gemini-only extension after a model switch.
                    messages = if (supportsGoogleSignatures) wireMessages else
                        wireMessages.map { it.withoutGoogleChatCompletionsToolSignatures() },
                    includeHistoryReasoning = providerSetting.includeHistoryReasoning,
                    includeOpenRouterReasoningDetails = isOpenRouter,
                    supportInputModalities = params.model.inputModalities,
                    supportAudioInput = params.enableNativeAudioInput && params.model.supportsAudioInput,
                    targetModelId = effectiveModel,
                    targetModelUuid = params.model.id,
                    modelIdByUuid = params.modelIdByUuid,
                )
            )

            if (isModelAllowTemperature(params.model)) {
                if (params.temperature != null) put("temperature", params.temperature)
                if (params.topP != null) put("top_p", params.topP)
            }
            if (params.maxTokens != null) put("max_tokens", params.maxTokens)

            put("stream", stream)
            if (stream) {
                if (host != "api.mistral.ai") { // mistral 不支持 stream_options
                    put("stream_options", buildJsonObject {
                        put("include_usage", true)
                    })
                }
            }

            // open router适配
            if(isOpenRouter) {
                params.sessionId?.let { put("session_id", it) }
                if(params.model.outputModalities.contains(Modality.IMAGE)) {
                    put("modalities", buildJsonArray {
                        add("image")
                        add("text")
                    })
                }
            }

            if (params.model.abilities.contains(ModelAbility.REASONING)) {
                val level = params.reasoningLevel
                when (host) {
                    "openrouter.ai" -> {
                        // https://openrouter.ai/docs/use-cases/reasoning-tokens
                        put("reasoning", buildJsonObject {
                            when (level) {
                                ReasoningLevel.OFF -> put("effort", "none")
                                ReasoningLevel.AUTO -> put("enabled", true)
                                else -> put("effort", level.effort)
                            }
                        })
                    }

                    "dashscope.aliyuncs.com" -> {
                        // 阿里云百炼
                        // https://bailian.console.aliyun.com/console?tab=doc#/doc/?type=model&url=https%3A%2F%2Fhelp.aliyun.com%2Fdocument_detail%2F2870973.html&renderType=iframe
                        put("enable_thinking", level.isEnabled)
                        if (level != ReasoningLevel.AUTO) put("thinking_budget", level.budgetTokens)
                    }

                    "ark.cn-beijing.volces.com" -> {
                        // 豆包 (火山)
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.mistral.ai" -> {
                        // Mistral 不支持
                    }

                    "chat.intern-ai.org.cn" -> {
                        // 书生
                        // https://internlm.intern-ai.org.cn/api/document?lang=zh
                        put("thinking_mode", level.isEnabled)
                    }

                    "api.siliconflow.cn" -> {
                        // https://docs.siliconflow.cn/cn/userguide/capabilities/reasoning#3-1-api-%E5%8F%82%E6%95%B0
                        val modelId = params.model.modelId
                        val siliconflowThinkingModels = setOf(
                            "Pro/moonshotai/Kimi-K2.5",
                            "Pro/zai-org/GLM-5",
                            "Pro/zai-org/GLM-5.1",
                            "Pro/zai-org/GLM-4.7",
                            "deepseek-ai/DeepSeek-V3.2",
                            "Pro/deepseek-ai/DeepSeek-V3.2",
                            "Qwen/Qwen3.5-397B-A17B",
                            "Qwen/Qwen3.5-122B-A10B",
                            "Qwen/Qwen3.5-35B-A3B",
                            "Qwen/Qwen3.5-27B",
                            "Qwen/Qwen3.5-9B",
                            "Qwen/Qwen3.5-4B",
                            "zai-org/GLM-4.6",
                            "Qwen/Qwen3-8B",
                            "Qwen/Qwen3-14B",
                            "Qwen/Qwen3-32B",
                            "Qwen/Qwen3-30B-A3B",
                            "tencent/Hunyuan-A13B-Instruct",
                            "zai-org/GLM-4.5V",
                            "deepseek-ai/DeepSeek-V3.1-Terminus",
                            "Pro/deepseek-ai/DeepSeek-V3.1-Terminus",
                            "deepseek-ai/DeepSeek-V4-Flash",
                            "Pro/deepseek-ai/DeepSeek-V4-Flash",
                            "deepseek-ai/DeepSeek-V4-Pro",
                            "Pro/deepseek-ai/DeepSeek-V4-Pro",
                        )
                        if (modelId in siliconflowThinkingModels) {
                            put("enable_thinking", level.isEnabled)
                        }
                    }

                    "aiping.cn" -> {
                        put("enable_thinking", level.isEnabled)
                    }

                    "open.bigmodel.cn" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.xiaomimimo.com", "token-plan-cn.xiaomimimo.com" -> {
                        // 小米 MiMo
                        // https://mimo.mi.com/docs/zh-CN/api/chat/openai-api
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.moonshot.cn" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                            // K2.6 的 thinking.keep 默认为 null（忽略历史思考），思考开启时
                            // 需显式传 "all" 才是保留式思考；文档推荐与 enabled 搭配（#1586）
                            if (level.isEnabled && ModelRegistry.KIMI_K2_6.match(params.model.modelId)) {
                                put("keep", "all")
                            }
                        })
                    }

                    "api.deepseek.com" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                        if (level.isEnabled && level != ReasoningLevel.AUTO) {
                            val effort = when (level) {
                                ReasoningLevel.MEDIUM, ReasoningLevel.HIGH -> "high"
                                ReasoningLevel.MAX -> "max"
                                else -> level.effort
                            }
                            put("reasoning_effort", effort)
                        }
                    }

                    "integrate.api.nvidia.com" -> {
                        if ("deepseek-v4" in params.model.modelId.lowercase()) {
                            if (level != ReasoningLevel.AUTO) {
                                val effort = when (level) {
                                    ReasoningLevel.XHIGH, ReasoningLevel.MAX -> "max"
                                    ReasoningLevel.OFF -> "none"
                                    else -> "high"
                                }
                                put("reasoning_effort", effort)
                            }
                        } else {
                            if (level != ReasoningLevel.AUTO) {
                                put("reasoning_effort", if (level.effort == "none") "low" else level.effort)
                            }
                        }
                    }

                    "opencode.ai" -> {
                        if (level != ReasoningLevel.AUTO) {
                            put("reasoning_effort", level.effort)
                        }
                    }

                    else -> {
                        // Generic OpenAI-compatible routes (including ST aliases) must
                        // preserve an explicit OFF. "low" still enables reasoning.
                        // Do not guess a native provider dialect from a public model
                        // alias; the relay knows its real upstream, customBody can
                        // supply provider-specific overrides, and AUTO stays unset.
                        // OpenAI GPT / Gemini models reject "max" on OpenAI-compatible
                        // gateways (valid ceiling is "xhigh"), so cap MAX -> xhigh there.
                        if (level != ReasoningLevel.AUTO) {
                            val family = me.rerere.ai.util.classifyModelReasoningFamily(params.model.modelId)
                            val effort = if (
                                level == ReasoningLevel.MAX && (
                                    host.equals("api.openai.com", ignoreCase = true) ||
                                        family == me.rerere.ai.util.ModelReasoningFamily.OPENAI_GPT ||
                                        family == me.rerere.ai.util.ModelReasoningFamily.GEMINI
                                    )
                            ) {
                                "xhigh"
                            } else {
                                level.effort
                            }
                            put("reasoning_effort", effort)
                        }
                    }
                }
            }

            if (params.model.abilities.contains(ModelAbility.TOOL) && params.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    // MCP reconnects may return the same catalogue in a different order.
                    // Keep the tool prefix deterministic across all OpenAI-compatible routes
                    // (ST, ZenMux, DeepSeek, etc.); explicit custom bodies still win below.
                    val orderedTools = params.tools.sortedBy { it.name }
                    orderedTools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tool.name)
                                put("description", tool.description)
                                put(
                                    "parameters",
                                    json.encodeToJsonElement(
                                        tool.parameters()
                                            ?: InputSchema.Obj(properties = JsonObject(emptyMap()))
                                    ).validateToolSchemaReferences(tool.name).let {
                                        if (isGoogleSchemaTarget) it.forGoogleOpenAICompatibleToolParameters() else it
                                    }.let {
                                        me.rerere.ai.util.stableSchemaObjects(it)
                                    }
                                )
                            })
                        })
                    }
                }
            }
        }.mergeCustomBody(params.customBody)
        // Decide from the final explicit request settings, including custom overrides.
        // A caller-provided messages array remains wholly caller-owned.
        val pairedRequest = if (deferMessageBuild) {
            val gate = evaluateDeepSeekRequestGate(
                host = host,
                mergedRequest = request,
                includeHistoryReasoning = providerSetting.includeHistoryReasoning,
                callerOwnedMessages = callerOwnedMessages,
            )
            val afterCompaction = if (hasCompactionPairs) {
                wireMessages.projectCompactionPairsForProvider(gate.nativeCompactionEnabled)
            } else {
                wireMessages
            }
            val filterConfig = params.deepSeekReasoningFilter
            val shouldFilter = filterConfig != null && gate.filterEligible && (
                filterConfig.mode != DeepSeekReasoningFilterMode.OFF ||
                    afterCompaction.any { it.hasManualReasoningScrubExclusion() }
                )
            val projected = if (shouldFilter) {
                evaluateAndProjectDeepSeekHistoryReasoning(afterCompaction, filterConfig).projectedMessages
            } else {
                afterCompaction
            }
            JsonObject(request + ("messages" to buildMessages(
                messages = if (supportsGoogleSignatures) projected else projected.map { it.withoutGoogleChatCompletionsToolSignatures() },
                includeHistoryReasoning = providerSetting.includeHistoryReasoning,
                includeOpenRouterReasoningDetails = isOpenRouter,
                supportInputModalities = params.model.inputModalities,
                supportAudioInput = params.enableNativeAudioInput && params.model.supportsAudioInput,
                targetModelId = gate.effectiveModel.ifBlank { effectiveModel },
                targetModelUuid = params.model.id,
                modelIdByUuid = params.modelIdByUuid,
            )))
        } else request
        val googleAdapted = googleChatImageLayout(
            googleChatThoughtSummary(
                withDeepSeekToolHistoryFields(pairedRequest, host, providerSetting.includeHistoryReasoning),
                providerSetting.baseUrl,
            ), host
        )
        val effectiveIsStGateway = isStGatewayOverride ?: hasParamsStGatewaySignal(endpoint, providerSetting, params)
        val toolImageAdapted = if (callerOwnedMessages) googleAdapted
        else chatCompletionsToolImageLayout(
            googleAdapted,
            isStGateway = effectiveIsStGateway,
        )
        val finalModel = (toolImageAdapted["model"] as? JsonPrimitive)?.contentOrNull ?: effectiveModel
        return if (!callerOwnedMessages && shouldStripNonUserMessageNames(host, finalModel, effectiveIsStGateway)) {
            stripNonUserMessageNames(toolImageAdapted)
        } else {
            toolImageAdapted
        }
    }

    private fun isXaiHost(host: String): Boolean {
        val normalized = host.lowercase()
        return normalized == "api.x.ai" || normalized.endsWith(".x.ai")
    }

    private val grokModelTokenRegex = Regex("""(?:^|[^a-z0-9])grok(?:$|[^a-z])""")

    private fun isGrokModelId(modelId: String): Boolean {
        val normalized = modelId.trim().lowercase()
        val tail = normalized.substringAfterLast('/')
        return normalized.startsWith("x-ai/") || normalized.startsWith("xai/") ||
            grokModelTokenRegex.containsMatchIn(tail)
    }

    private fun shouldStripNonUserMessageNames(host: String, modelId: String, isStGateway: Boolean): Boolean =
        !isStGateway && (isXaiHost(host) || isGrokModelId(modelId))

    private fun hasNonUserMessageName(body: JsonObject): Boolean {
        val msgs = body["messages"] as? JsonArray ?: return false
        return msgs.any { raw ->
            val msg = raw as? JsonObject ?: return@any false
            (msg["role"] as? JsonPrimitive)?.contentOrNull != "user" && "name" in msg
        }
    }

    /** xAI Grok rejects top-level message `name` on any non-user role (e.g. system `orbis_host_data_v1`
     * and tool `toolName`). Strip only top-level `name` on non-user messages; preserve `role == "user"`,
     * `tool_calls[].function.name`, `tools[].function.name`, and all other providers / ST gateways. */
    private fun stripNonUserMessageNames(body: JsonObject): JsonObject {
        val msgs = body["messages"] as? JsonArray ?: return body
        var changed = false
        val projected = msgs.map { raw ->
            val msg = raw as? JsonObject ?: return@map raw
            if ((msg["role"] as? JsonPrimitive)?.contentOrNull != "user" && "name" in msg) {
                changed = true
                JsonObject(msg.filterKeys { it != "name" })
            } else {
                raw
            }
        }
        return if (changed) JsonObject(body + ("messages" to JsonArray(projected))) else body
    }

    private fun hasToolImageInMessages(body: JsonObject): Boolean {
        val msgs = body["messages"] as? JsonArray ?: return false
        return msgs.any { raw ->
            val msg = raw as? JsonObject ?: return@any false
            (msg["role"] as? JsonPrimitive)?.contentOrNull == "tool" &&
                (msg["content"] as? JsonArray)?.any {
                    ((it as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull == "image_url"
                } == true
        }
    }

    private fun hasExplicitStHeaders(params: TextGenerationParams): Boolean =
        params.customHeaders.any {
            it.name.equals("X-ST-Source-Kind", ignoreCase = true) ||
                it.name.equals("X-ST-Execution-Profile", ignoreCase = true)
        }

    private fun hasParamsStGatewaySignal(
        endpoint: HttpUrl,
        providerSetting: ProviderSetting.OpenAI,
        params: TextGenerationParams,
    ): Boolean {
        if (hasExplicitStHeaders(params)) return true
        if (params.gatewayImageTurn?.supported == true || params.gatewayImageTurn?.referencesUsed == true) return true
        val singleKey = providerSetting.apiKey.split(Regex("[\\s,]+")).singleOrNull { it.isNotBlank() }
        return singleKey != null && StGatewayPeers.known(endpoint, "Bearer $singleKey")
    }

    private enum class StGatewayClassification {
        CONFIRMED_ST,
        CONFIRMED_NON_ST,
        UNCONFIRMED,
    }

    private fun attachmentMaterialScopeDigest(
        endpoint: HttpUrl,
        authorization: String,
        effectiveModel: String,
    ): String {
        val raw = "${endpoint}\u0000${authorization}\u0000${effectiveModel}"
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /**
     * Known direct official non-ST LLM API hosts. Custom, self-hosted, loopback, or reverse-proxy
     * hosts are NEVER assumed non-ST merely because `/v1/turns/thread-status` returns 404 (a
     * reverse proxy in front of ST may fail to forward that route).
     */
    private fun isKnownDirectNonStProviderHost(host: String): Boolean =
        me.rerere.ai.util.isKnownDirectNonStProviderHost(host)

    /**
     * Resolves attachment-material placement strictly by verified route capability:
     * - NEVER treats `X-ST-Source-Kind`, `X-ST-Execution-Profile`, or generic `st-thread-recovery/1`
     *   alone as proof that ST projects `orbis_host_data_v1` as non-system data.
     * - Known direct official non-ST hosts keep attachment material in `user` without probing.
     * - Custom/self-hosted/proxy endpoints ALWAYS re-check `/v1/turns/thread-status` once per fresh
     *   attachment turn (detecting both ST upgrades and ST rollbacks on the very first turn):
     *   - Enables `LIFT_TO_HOST_DATA` ONLY when this exact `(endpoint, authorization, effectiveModel)`
     *   - Every other endpoint MUST pass this turn's verified `/v1/turns/thread-status` probe
     *     (`CONFIRMED_ST` with matching `protocol`, `challenge`, `model`, `thread_id`) AND advertise
     *     single-value `X-ST-Attachment-Data-Projection: non-system-v1` to lift into `orbis_host_data_v1`.
     *   - Stale cached capability from an earlier turn NEVER promotes a new turn if the live probe
     *     fails (404/503/timeout/missing-header): rollback turns fail closed immediately to
     *     `OMIT_SUBTITLES_UNCONFIRMED_ST` (pure human prose + images only; omission notice stays local).
     */
    private data class StProbeOutcome(
        val classification: StGatewayClassification,
        val supportsNonSystemHostData: Boolean = false,
    )

    private suspend fun resolveAttachmentMaterialPolicy(
        endpoint: HttpUrl,
        authorization: String,
        effectiveModel: String,
        params: TextGenerationParams,
        requestBody: JsonObject,
        onProbeClassification: (StGatewayClassification) -> Unit,
    ): AttachmentMaterialLayoutPolicy {
        if (params.confirmedStAttachmentDataProjection) {
            return AttachmentMaterialLayoutPolicy.LIFT_TO_HOST_DATA
        }
        val explicitStHeaders = hasExplicitStHeaders(params)
        if (!explicitStHeaders && isKnownDirectNonStProviderHost(endpoint.host)) {
            return AttachmentMaterialLayoutPolicy.KEEP_IN_USER
        }

        val probed = probeStGateway(endpoint, authorization, params, requestBody)
        if (!explicitStHeaders) {
            onProbeClassification(probed.classification)
        }
        // Strictly use THIS probe's immutable return value — NEVER read back from shared
        // StGatewayPeers global cache where concurrent windows targeting different ST versions
        // behind the same endpoint/credential/model could overwrite each other.
        return if (probed.classification == StGatewayClassification.CONFIRMED_ST && probed.supportsNonSystemHostData) {
            AttachmentMaterialLayoutPolicy.LIFT_TO_HOST_DATA
        } else {
            AttachmentMaterialLayoutPolicy.OMIT_SUBTITLES_UNCONFIRMED_ST
        }
    }

    private suspend fun resolveStGatewayClassification(
        endpoint: HttpUrl,
        authorization: String,
        params: TextGenerationParams,
        requestBody: JsonObject,
    ): StGatewayClassification {
        if (hasExplicitStHeaders(params)) return StGatewayClassification.CONFIRMED_ST
        if (params.gatewayImageTurn?.supported == true || params.gatewayImageTurn?.referencesUsed == true) {
            return StGatewayClassification.CONFIRMED_ST
        }
        if (StGatewayPeers.known(endpoint, authorization)) return StGatewayClassification.CONFIRMED_ST
        if (StGatewayPeers.knownNonSt(endpoint, authorization)) return StGatewayClassification.CONFIRMED_NON_ST
        return probeStGateway(endpoint, authorization, params, requestBody).classification
    }

    private suspend fun probeStGateway(
        endpoint: HttpUrl,
        authorization: String,
        params: TextGenerationParams,
        requestBody: JsonObject,
    ): StProbeOutcome {
        if (endpoint.host == "api.deepseek.com" || endpoint.host == "generativelanguage.googleapis.com" ||
            isXaiHost(endpoint.host)) {
            return StProbeOutcome(StGatewayClassification.CONFIRMED_NON_ST)
        }
        if (endpoint.query != null || endpoint.fragment != null ||
            endpoint.username.isNotEmpty() || endpoint.password.isNotEmpty()) {
            return StProbeOutcome(StGatewayClassification.UNCONFIRMED)
        }
        val model = (requestBody["model"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl) }
            ?: return StProbeOutcome(StGatewayClassification.UNCONFIRMED)
        val challenge = UUID.randomUUID().toString().replace("-", "")
        val expectedThread = "orbis:${params.orbisConversationId ?: "probe"}"
        val probeUrl = endpoint.newBuilder()
            .encodedPath("/v1/turns/thread-status")
            .query(null)
            .fragment(null)
            .build()
        val probeReq = Request.Builder()
            .url(probeUrl)
            .header("Authorization", authorization)
            .header("X-ST-Thread-ID", expectedThread)
            .header("X-ST-Client-ID", "orbis-dev")
            .header("Cache-Control", "no-store")
            .header("Connection", "close")
            .post(
                buildJsonObject {
                    put("model", model)
                    put("challenge", challenge)
                }.toString().toRequestBody("application/json".toMediaType())
            )
            .build()
        return try {
            orbisGatewayControlHttpClient(client).newBuilder()
                .callTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .build()
                .newCall(probeReq)
                .awaitAndUse { response ->
                    if (response.priorResponse != null || response.request.url != probeUrl ||
                        response.request.headers.values("Authorization") != listOf(authorization) ||
                        response.request.headers.values("X-ST-Thread-ID") != listOf(expectedThread)) {
                        return@awaitAndUse StProbeOutcome(StGatewayClassification.UNCONFIRMED)
                    }
                    if (!response.isSuccessful) {
                        // Only route/method absence (404/405/410/501) classifies non-ST when the peer was NOT
                        // already positively verified as ST (e.g. a reverse proxy that forwards /v1/chat/completions
                        // ST headers but not /v1/turns/thread-status). Transient/auth errors stay UNCONFIRMED.
                        return@awaitAndUse if (response.code in setOf(404, 405, 410, 501)) {
                            if (StGatewayPeers.known(endpoint, authorization)) {
                                StProbeOutcome(StGatewayClassification.UNCONFIRMED)
                            } else {
                                StGatewayPeers.recordNonSt(endpoint, authorization)
                                StProbeOutcome(StGatewayClassification.CONFIRMED_NON_ST)
                            }
                        } else {
                            StProbeOutcome(StGatewayClassification.UNCONFIRMED)
                        }
                    }
                    if (!response.cacheControl.noStore) {
                        StGatewayPeers.recordNonSt(endpoint, authorization)
                        return@awaitAndUse StProbeOutcome(StGatewayClassification.CONFIRMED_NON_ST)
                    }
                    val source = response.body.source()
                    if (response.body.contentLength() > 16_384 || source.request(16_385)) {
                        StGatewayPeers.recordNonSt(endpoint, authorization)
                        return@awaitAndUse StProbeOutcome(StGatewayClassification.CONFIRMED_NON_ST)
                    }
                    val raw = source.buffer.readByteArray().decodeToString(throwOnInvalidSequence = true)
                    rejectDuplicateControlKeys(raw)
                    val payload = json.parseToJsonElement(raw).jsonObject
                    val matched = (payload["protocol"] as? JsonPrimitive)?.contentOrNull == "st-thread-recovery/1" &&
                        (payload["challenge"] as? JsonPrimitive)?.contentOrNull == challenge
                    if (matched) {
                        StGatewayPeers.recordVerified(endpoint, authorization)
                        // Thread recovery alone NEVER proves non-system attachment-data projection.
                        // Require matching model + thread_id AND single-value response header
                        // `X-ST-Attachment-Data-Projection: non-system-v1` (preserving exact recovery JSON keys).
                        val payloadModel = (payload["model"] as? JsonPrimitive)?.contentOrNull
                        val payloadThread = (payload["thread_id"] as? JsonPrimitive)?.contentOrNull
                        val projectionHeaders = response.headers.values("X-ST-Attachment-Data-Projection")
                        val nonSystemHostData = payloadModel == model &&
                            payloadThread == expectedThread &&
                            projectionHeaders.size == 1 &&
                            projectionHeaders.single().trim() == "non-system-v1"
                        StGatewayPeers.recordNonSystemHostData(endpoint, authorization, model, nonSystemHostData)
                        StProbeOutcome(StGatewayClassification.CONFIRMED_ST, nonSystemHostData)
                    } else {
                        StGatewayPeers.recordNonSt(endpoint, authorization)
                        StProbeOutcome(StGatewayClassification.CONFIRMED_NON_ST)
                    }
                }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            StProbeOutcome(StGatewayClassification.UNCONFIRMED)
        }
    }

    /** DeepSeek tool requests require a reasoning_content member on every assistant entry,
     * including prose-only compaction summaries and replies with no reasoning. An empty member
     * represents absent reasoning; never invent thoughts, drop an answer, or replay a tool.
     * Preserve explicit fields/custom bodies and the user's history opt-out. A relay model name
     * selects this wire compatibility only, not the relay's thinking-control dialect. */
    private fun withDeepSeekToolHistoryFields(request: JsonObject, host: String, includeHistory: Boolean): JsonObject {
        val model = (request["model"] as? JsonPrimitive)?.content.orEmpty()
        val isDeepSeekTarget = host.equals("api.deepseek.com", ignoreCase = true) ||
            me.rerere.ai.util.classifyModelReasoningFamily(model) == me.rerere.ai.util.ModelReasoningFamily.DEEPSEEK
        if (!includeHistory || host == "openrouter.ai" || !isDeepSeekTarget ||
            (request["tools"] as? JsonArray).isNullOrEmpty()) return request
        val messages = request["messages"] as? JsonArray ?: return request
        var changed = false
        val projected = messages.map { element ->
            val message = element as? JsonObject
            if ((message?.get("role") as? JsonPrimitive)?.content == "assistant" &&
                "reasoning_content" !in message && "reasoning_details" !in message) {
                changed = true
                JsonObject(message + ("reasoning_content" to JsonPrimitive("")))
            } else element
        }
        return if (changed) JsonObject(request + ("messages" to JsonArray(projected))) else request
    }

    private fun isModelAllowTemperature(model: Model): Boolean {
        val isMoonshotRestricted = ModelRegistry.KIMI_K2_5.match(model.modelId) ||
                ModelRegistry.KIMI_K2_6.match(model.modelId) ||
                ModelRegistry.KIMI_K3.match(model.modelId) ||
                ModelRegistry.KIMI_K3_ALIAS.match(model.modelId)
        return !ModelRegistry.OPENAI_O_MODELS.match(model.modelId) &&
               !ModelRegistry.GPT_5.match(model.modelId) &&
               !isMoonshotRestricted
    }

    private fun buildMessages(
        messages: List<UIMessage>,
        includeHistoryReasoning: Boolean = true,
        includeOpenRouterReasoningDetails: Boolean = false,
        supportInputModalities: List<Modality> = listOf(Modality.TEXT, Modality.IMAGE),
    ) = buildMessages(
        messages = messages,
        includeHistoryReasoning = includeHistoryReasoning,
        includeOpenRouterReasoningDetails = includeOpenRouterReasoningDetails,
        supportInputModalities = supportInputModalities,
        supportAudioInput = false,
    )

    private fun buildMessages(
        messages: List<UIMessage>,
        includeHistoryReasoning: Boolean = true,
        includeOpenRouterReasoningDetails: Boolean = false,
        supportInputModalities: List<Modality> = listOf(Modality.TEXT, Modality.IMAGE),
        supportAudioInput: Boolean = false,
    ) = buildMessages(
        messages = messages,
        includeHistoryReasoning = includeHistoryReasoning,
        includeOpenRouterReasoningDetails = includeOpenRouterReasoningDetails,
        supportInputModalities = supportInputModalities,
        supportAudioInput = supportAudioInput,
        targetModelId = null,
        targetModelUuid = null,
        modelIdByUuid = emptyMap(),
    )

    private fun buildMessages(
        messages: List<UIMessage>,
        includeHistoryReasoning: Boolean = true,
        includeOpenRouterReasoningDetails: Boolean = false,
        supportInputModalities: List<Modality> = listOf(Modality.TEXT, Modality.IMAGE),
        supportAudioInput: Boolean = false,
        targetModelId: String? = null,
        targetModelUuid: kotlin.uuid.Uuid? = null,
        modelIdByUuid: Map<kotlin.uuid.Uuid, String> = emptyMap(),
    ) = buildJsonArray {
        val filteredMessages = messages.filter { message ->
            message.isValidToUpload() || message.parts.any {
                it is UIMessagePart.Reasoning && it.isScrubbedEmptyReasoningPlaceholder()
            }
        }
        val activeTurnUserIndex = me.rerere.ai.util.lastActiveTurnUserIndex(filteredMessages)

        val lastRealHumanUserIndex = filteredMessages.indexOfLast { msg ->
            msg.role == MessageRole.USER &&
                msg.orbisEvent == null &&
                !msg.isSynthetic &&
                !msg.orbisRecalled &&
                !msg.isRequestHostDataMessage()
        }
        val eligibleStVideoIndex = if (
            lastRealHumanUserIndex >= 0 &&
            filteredMessages.drop(lastRealHumanUserIndex + 1).all { it.isRequestHostDataMessage() }
        ) {
            lastRealHumanUserIndex
        } else {
            -1
        }

        filteredMessages.forEachIndexed { idx, message ->
            if (message.role == MessageRole.ASSISTANT) {
                val includeForMessage = includeHistoryReasoning && (
                    idx >= activeTurnUserIndex ||
                        me.rerere.ai.util.shouldIncludeHistoricalReasoningForTarget(
                            message = message,
                            targetModelId = targetModelId,
                            targetModelUuid = targetModelUuid,
                            targetProviderHint = "openai",
                            modelIdLookup = modelIdByUuid::get,
                        )
                    )
                addAssistantMessages(
                    message = message,
                    includeReasoning = includeForMessage,
                    includeOpenRouterReasoningDetails = includeOpenRouterReasoningDetails,
                    supportInputModalities = supportInputModalities,
                )
            } else {
                addNonAssistantMessage(
                    message = message,
                    supportAudioInput = supportAudioInput,
                    allowStVideo = idx == eligibleStVideoIndex,
                )
            }
        }
    }

    private fun JsonArrayBuilder.addAssistantMessages(
        message: UIMessage,
        includeReasoning: Boolean,
        includeOpenRouterReasoningDetails: Boolean,
        supportInputModalities: List<Modality>,
    ) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<UIMessagePart>()
        var reasoningPart: UIMessagePart.Reasoning? = null

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    // 从当前 group 中提取 reasoning（保持顺序）
                    if (includeReasoning) {
                        group.parts.filterIsInstance<UIMessagePart.Reasoning>().firstOrNull()?.let {
                            reasoningPart = it
                        }
                    }
                    group.parts
                        .filter { it is UIMessagePart.Text || it is UIMessagePart.Image }
                        .forEach { contentBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 输出 assistant 消息（包含累积的内容 + tool_calls）
                    buildAssistantMessageJson(
                        contentParts = contentBuffer,
                        tools = group.tools,
                        reasoningPart = reasoningPart,
                        includeOpenRouterReasoningDetails = includeOpenRouterReasoningDetails,
                    )?.let { assistantMessage ->
                        add(assistantMessage)
                    }
                    contentBuffer.clear()
                    reasoningPart = null // 清空，下一个 group 可能有新的 reasoning

                    // 紧跟 tool 结果消息
                    group.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("role", "tool")
                            put("name", tool.toolName)
                            put("tool_call_id", tool.toolCallId)
                            put("content", tool.toToolResultContent(supportInputModalities))
                        })
                    }
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty() || reasoningPart != null) {
            buildAssistantMessageJson(
                contentParts = contentBuffer,
                tools = emptyList(),
                reasoningPart = reasoningPart,
                includeOpenRouterReasoningDetails = includeOpenRouterReasoningDetails,
            )?.let { assistantMessage ->
                add(assistantMessage)
            }
        }
    }

    private fun buildAssistantMessageJson(
        contentParts: List<UIMessagePart>,
        tools: List<UIMessagePart.Tool>,
        reasoningPart: UIMessagePart.Reasoning?,
        includeOpenRouterReasoningDetails: Boolean,
    ): JsonObject? {
        val hasUsableContent = contentParts.any { part ->
            when (part) {
                is UIMessagePart.Text -> part.text.isNotBlank()
                is UIMessagePart.Image -> part.url.isNotBlank()
                else -> false
            }
        }
        val reasoningDetails = if (includeOpenRouterReasoningDetails) {
            reasoningPart?.metadataAs<OpenRouterReasoningMetadata>()?.reasoningDetails
        } else {
            null
        }
        val hasReasoning = !reasoningPart?.reasoning.isNullOrBlank() || !reasoningDetails.isNullOrEmpty()
        val scrubbedEmpty = reasoningPart?.isScrubbedEmptyReasoningPlaceholder() == true
        if (!hasUsableContent && !hasReasoning && !scrubbedEmpty && tools.isEmpty()) {
            return null
        }

        return buildJsonObject {
            put("role", "assistant")

            // reasoning_content
            if (hasReasoning) {
                if (!reasoningDetails.isNullOrEmpty()) {
                    put("reasoning_details", reasoningDetails)
                } else {
                    put("reasoning_content", reasoningPart?.reasoning.orEmpty())
                }
            } else if (scrubbedEmpty) {
                put("reasoning_content", "")
            }

            // content
            if (contentParts.isEmpty()) {
                put("content", "")
            } else if (contentParts.size == 1 && contentParts[0] is UIMessagePart.Text) {
                put("content", (contentParts[0] as UIMessagePart.Text).text)
            } else {
                putJsonArray("content") {
                    contentParts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                add(buildJsonObject {
                                    part.encodeBase64().onSuccess { encodedImage ->
                                        put("type", "image_url")
                                        put("image_url", buildJsonObject {
                                            put("url", encodedImage.base64)
                                        })
                                    }.onFailure {
                                        Log.w(TAG, "image encoding failed, error=${it.javaClass.simpleName}")
                                        put("type", "text")
                                        put("text", "")
                                    }
                                })
                            }

                            else -> {}
                        }
                    }
                }
            }

            // tool_calls
            if (tools.isNotEmpty()) {
                put("tool_calls", buildJsonArray {
                    tools.forEach { tool ->
                        add(buildJsonObject {
                            put("id", tool.toolCallId)
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tool.toolName)
                                // 使用 inputAsJson() 归一化，避免流式中断导致的残缺 JSON 被发送
                                put("arguments", tool.inputAsJson().toString())
                            })
                            // Echo only an actually received signature on its original tool call.
                            // Do not manufacture signatures for old history or translate native ones.
                            tool.metadataAs<GoogleChatCompletionsThoughtMetadata>()?.thoughtSignature
                                ?.takeIf { it.isNotEmpty() }?.let { signature ->
                                    put("extra_content", buildJsonObject {
                                        put("google", buildJsonObject { put("thought_signature", signature) })
                                    })
                                }
                        })
                    }
                })
            }
        }
    }

    private fun JsonArrayBuilder.addNonAssistantMessage(
        message: UIMessage,
        supportAudioInput: Boolean = false,
        allowStVideo: Boolean = false,
    ) {
        add(buildJsonObject {
            if (message.isRequestHostDataMessage()) put("name", "orbis_host_data_v1")
            put("role", JsonPrimitive(message.role.name.lowercase()))

            val stVideoParts = if (message.role == MessageRole.USER) {
                message.parts.filterIsInstance<UIMessagePart.Video>().filter { it.isStVideoWirePart() }
            } else {
                emptyList()
            }
            var encodedStVideoBlock: JsonObject? = null
            if (allowStVideo && stVideoParts.isNotEmpty()) {
                val candidate = stVideoParts.first()
                val expectedMime = candidate.stVideoWireMimeType()
                val encoded = candidate.encodeWireVideo(maxBytes = candidate.stVideoWireMaxBytes())
                    .getOrElse { failure ->
                        Log.w(TAG, "st_video encoding failed, error=${failure.javaClass.simpleName}")
                        throw IllegalStateException(
                            "视频编码失败，已中止发送以免仅传 [视频]，请返回预览重新选择或改用本地抽帧。",
                            failure,
                        )
                    }
                if (expectedMime != null && !encoded.mimeType.equals(expectedMime, ignoreCase = true)) {
                    Log.w(TAG, "st_video mime mismatch, expected=$expectedMime actual=${encoded.mimeType}")
                    throw IllegalStateException(
                        "视频封装格式校验不一致（实际 ${encoded.mimeType}），已中止发送以免仅传 [视频]，请返回预览改用本地抽帧。",
                    )
                }
                encodedStVideoBlock = buildJsonObject {
                    put("type", "st_video")
                    put("st_video", buildJsonObject {
                        put("mime_type", encoded.mimeType)
                        put("data", encoded.base64)
                    })
                }
            }

            // Never mix independent input_audio with st_video in the same user message.
            val canSendAudio = message.role == MessageRole.USER && supportAudioInput && encodedStVideoBlock == null
            if (encodedStVideoBlock == null && message.parts.isOnlyTextPart(includeAudio = canSendAudio)) {
                val onlyText = message.parts.filterIsInstance<UIMessagePart.Text>().first().text
                put(
                    "content",
                    if (stVideoParts.isNotEmpty() && onlyText.isBlank()) ORBIS_ST_VIDEO_FALLBACK_CAPTION else onlyText,
                )
            } else {
                val blocks = buildList<JsonObject> {
                    message.parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                add(buildJsonObject {
                                    part.encodeBase64().onSuccess { encodedImage ->
                                        put("type", "image_url")
                                        put("image_url", buildJsonObject {
                                            put("url", encodedImage.base64)
                                        })
                                    }.onFailure {
                                        Log.w(TAG, "image encoding failed, error=${it.javaClass.simpleName}")
                                        put("type", "text")
                                        put("text", "")
                                    }
                                })
                            }

                            is UIMessagePart.Audio -> {
                                if (canSendAudio) {
                                    part.encodeWireAudio().onSuccess { encodedAudio ->
                                        if (encodedAudio.format in setOf("mp3", "wav")) {
                                            add(buildJsonObject {
                                                put("type", "input_audio")
                                                put("input_audio", buildJsonObject {
                                                    put("data", encodedAudio.base64)
                                                    put("format", encodedAudio.format)
                                                })
                                            })
                                        }
                                    }.onFailure {
                                        Log.w(TAG, "audio encoding failed, error=${it.javaClass.simpleName}")
                                    }
                                }
                            }

                            is UIMessagePart.Document -> part.deepSeekFileBlock("chat")?.let { add(it) }
                            else -> {}
                        }
                    }
                }.toMutableList()

                if (encodedStVideoBlock != null) {
                    val hasNonBlankText = blocks.any { block ->
                        block["type"] == JsonPrimitive("text") &&
                            (block["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.isNotBlank() == true
                    }
                    if (!hasNonBlankText) {
                        blocks.removeAll { it["type"] == JsonPrimitive("text") }
                        blocks.add(
                            0,
                            buildJsonObject {
                                put("type", "text")
                                put("text", ORBIS_ST_VIDEO_FALLBACK_CAPTION)
                            },
                        )
                    }
                    blocks.add(encodedStVideoBlock)
                    putJsonArray("content") {
                        blocks.forEach { add(it) }
                    }
                } else if (blocks.isEmpty() && stVideoParts.isNotEmpty()) {
                    put("content", ORBIS_ST_VIDEO_FALLBACK_CAPTION)
                } else if (blocks.isEmpty() && message.parts.any { it is UIMessagePart.Audio }) {
                    put("content", "[音频附件：原始音频未随本轮发送]")
                } else {
                    putJsonArray("content") {
                        blocks.forEach { add(it) }
                    }
                }
            }
        })
    }

    private fun UIMessagePart.Tool.toToolResultContent(supportInputModalities: List<Modality>): JsonElement {
        // 只考虑文字和图片;只有模型支持图片输入时,图片才作为多模态内容回传,否则以文本占位,避免发给不支持的模型报错
        val supportsImageInput = Modality.IMAGE in supportInputModalities
        val hasImageToSend = output.any { it is UIMessagePart.Image && supportsImageInput }
        return if (!hasImageToSend) {
            JsonPrimitive(output.mapNotNull { part ->
                when (part) {
                    is UIMessagePart.Text -> part.text
                    is UIMessagePart.Image -> "[Image output omitted: current model does not support image input]"
                    else -> null
                }
            }.joinToString("\n"))
        } else {
            buildJsonArray {
                output.forEach { part ->
                    when (part) {
                        is UIMessagePart.Text -> {
                            if (part.text.isNotBlank()) {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }
                        }

                        is UIMessagePart.Image -> {
                            add(buildJsonObject {
                                part.encodeBase64().onSuccess { encodedImage ->
                                    put("type", "image_url")
                                    put("image_url", buildJsonObject {
                                        put("url", encodedImage.base64)
                                    })
                                }.onFailure {
                                    Log.w(TAG, "tool result image encoding failed, error=${it.javaClass.simpleName}")
                                    put("type", "text")
                                    put("text", "图片编码为base64失败")
                                }
                            })
                        }

                        else -> {}
                    }
                }
            }
        }
    }

    private fun parseMessage(jsonObject: JsonObject): UIMessage {
        val role = MessageRole.valueOf(
            jsonObject["role"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: "ASSISTANT"
        )

        // 也许支持其他模态的输出content?
        val rawContent = jsonObject["content"]?.jsonPrimitiveOrNull?.contentOrNull ?: ""
        val isGoogleThought = jsonObject.isGoogleChatCompletionsThought()
        val explicitReasoning = jsonObject["reasoning_content"]?.jsonPrimitiveOrNull?.contentOrNull
            ?: jsonObject["reasoning"]?.jsonPrimitiveOrNull?.contentOrNull
            ?: jsonObject["content"]?.takeIf { it is JsonArray }?.let { arr ->
                // Mistral接口
                // {"id":"","object":"chat.completion.chunk","created":1772351733,"model":"magistral-medium-2509","choices":[{"index":0,"delta":{"content":[{"type":"thinking","thinking":[{"type":"text","text":"好的"}]}]},"finish_reason":null}]}
                arr.jsonArrayOrNull?.getOrNull(0)?.jsonObject?.get("thinking")?.jsonArrayOrNull?.getOrNull(0)?.jsonObjectOrNull?.get(
                    "text"
                )?.jsonPrimitiveOrNull?.contentOrNull
            }
        val rawReasoning = when {
            isGoogleThought && rawContent.isNotEmpty() ->
                if (explicitReasoning.isNullOrEmpty()) rawContent else explicitReasoning + rawContent
            else -> explicitReasoning
        }
        val (reasoning, content) = stripPairedThoughtWrapperTags(
            reasoning = rawReasoning,
            content = if (isGoogleThought) "" else rawContent,
        )
        val reasoningMetadata = jsonObject["reasoning_details"]?.jsonArrayOrNull?.let {
            OpenRouterReasoningMetadata(reasoningDetails = it).toMetadata()
        }
        val toolCalls = jsonObject["tool_calls"] as? JsonArray ?: JsonArray(emptyList())
        val images = jsonObject["images"] as? JsonArray ?: JsonArray(emptyList())

        return UIMessage(
            role = role,
            parts = buildList {
                if (!reasoning.isNullOrEmpty() || reasoningMetadata != null) {
                    add(
                        UIMessagePart.Reasoning(
                            reasoning = reasoning.orEmpty(),
                            createdAt = Clock.System.now(),
                            finishedAt = null,
                            metadata = reasoningMetadata,
                        )
                    )
                }
                // A non-streaming response is one assistant turn. Keep its content before
                // tools so the next request is A(content + tool_calls), T, not A, T, A.
                // Do not reorder stored history: only normalize this new response envelope.
                if (content.isNotEmpty()) add(UIMessagePart.Text(content))
                images.forEach { image ->
                    val imageObject = image.jsonObjectOrNull ?: return@forEach
                    val type = imageObject["type"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    if (type != "image_url") return@forEach
                    val url = imageObject["image_url"]?.jsonObjectOrNull?.get("url")?.jsonPrimitive?.contentOrNull ?: return@forEach
                    require(url.startsWith("data:image")) { "Only data uri is supported" }
                    add(UIMessagePart.Image(url))
                }
                toolCalls.forEach { toolCalls ->
                    val type = toolCalls.jsonObject["type"]?.jsonPrimitive?.contentOrNull
                    if (!type.isNullOrEmpty() && type != "function") error("tool call type not supported: $type")
                    val toolCallId = toolCalls.jsonObject["id"]?.jsonPrimitive?.contentOrNull
                    val toolName =
                        toolCalls.jsonObject["function"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                    val arguments =
                        toolCalls.jsonObject["function"]?.jsonObject?.get("arguments")?.jsonPrimitive?.contentOrNull
                    add(
                        UIMessagePart.Tool(
                            toolCallId = toolCallId ?: "",
                            toolName = toolName ?: "",
                            input = arguments ?: "",
                            output = emptyList(),
                            metadata = toolCalls.jsonObject.googleChatCompletionsSignatureMetadata(),
                        )
                    )
                }
            },
            annotations = parseAnnotations(
                jsonArray = jsonObject["annotations"]?.jsonArrayOrNull ?: JsonArray(
                    emptyList()
                )
            ),
        )
    }

    private fun parseAnnotations(jsonArray: JsonArray): List<UIMessageAnnotation> {
        return jsonArray.map { element ->
            val type =
                element.jsonObject["type"]?.jsonPrimitive?.contentOrNull ?: error("type is null")
            when (type) {
                "url_citation" -> {
                    UIMessageAnnotation.UrlCitation(
                        title = element.jsonObject["url_citation"]?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull
                            ?: "",
                        url = element.jsonObject["url_citation"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                            ?: "",
                    )
                }

                else -> error("unknown annotation type: $type")
            }
        }
    }

    private fun parseTokenUsage(jsonObject: JsonObject?): TokenUsage? {
        if (jsonObject == null) return null
        val cachedTokens = jsonObject["prompt_tokens_details"]?.jsonObjectOrNull?.get("cached_tokens")?.jsonPrimitive?.intOrNull
            ?: jsonObject["cached_tokens"]?.jsonPrimitive?.intOrNull
            ?: jsonObject["prompt_cache_hit_tokens"]?.jsonPrimitive?.intOrNull
        return TokenUsage(
            promptTokens = jsonObject["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            completionTokens = jsonObject["completion_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            totalTokens = jsonObject["total_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            // 各 provider 汇报缓存命中的字段形状不统一，按方言兜底解析（#1576）：
            // OpenAI 嵌套 -> Moonshot 顶层 cached_tokens -> DeepSeek prompt_cache_hit_tokens
            cachedTokens = cachedTokens ?: 0,
            cachedTokensReported = cachedTokens != null,
        )
    }

    private fun List<UIMessagePart>.isOnlyTextPart(includeAudio: Boolean = false): Boolean {
        val gonnaSend = filter {
            it is UIMessagePart.Text ||
                it is UIMessagePart.Image ||
                (includeAudio && it is UIMessagePart.Audio) ||
                it.deepSeekFileId() != null
        }.size
        val texts = filter { it is UIMessagePart.Text }.size
        return gonnaSend == texts && texts == 1
    }
}
