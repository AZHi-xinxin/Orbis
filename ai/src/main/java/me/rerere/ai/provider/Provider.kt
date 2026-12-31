package me.rerere.ai.provider

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.ImageGenSize
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage

// 提供商实现
// 采用无状态设计，使用时除了需要传入需要的参数外，还需要传入provider setting作为参数
interface Provider<T : ProviderSetting> {
    suspend fun listModels(providerSetting: T): List<Model>

    suspend fun getBalance(providerSetting: T): String {
        return "TODO"
    }

    suspend fun generateText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult

    suspend fun streamText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk>

    suspend fun generateEmbedding(
        providerSetting: T,
        params: EmbeddingGenerationParams,
    ): EmbeddingGenerationResult {
        error("Embedding generation is not supported")
    }

    suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> {
        error("Image generation is not supported")
    }

    suspend fun editImage(
        providerSetting: ProviderSetting,
        params: ImageEditParams,
    ): Flow<ImageGenerationItem> {
        error("Image edit is not supported")
    }
}

@Serializable
data class TextGenerationResult(
    val id: String,
    val model: String,
    val message: UIMessage,
    val finishReason: String? = null,
    val usage: TokenUsage? = null,
)

@Serializable
data class TextGenerationParams(
    val model: Model,
    val temperature: Float? = null,
    val topP: Float? = null,
    val maxTokens: Int? = null,
    val tools: List<Tool> = emptyList(),
    val reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
    val sessionId: String? = null,
    // Set only by the interactive conversation pipeline, never titles/suggestions or other helpers.
    val orbisConversationId: String? = null,
    // Optional non-body routing metadata for ST/diagnostic reconciliation across tool continuations.
    @kotlinx.serialization.Transient
    val orbisTurnId: String? = null,
    @kotlinx.serialization.Transient
    val orbisStepIndex: Int? = null,
    @kotlinx.serialization.Transient
    val orbisWakeSource: String? = null,
    // Opt-in for active fast voice call turns only: asks ST gateway to skip per-turn auto-memory
    // injection (`X-ST-Auto-Memory: off`) while preserving thread identity and on-demand tools.
    @kotlinx.serialization.Transient
    val skipStAutoMemory: Boolean = false,
    // Normal chat retains the existing server pause-turn continuation budget;
    // isolated metered tasks can explicitly require exactly one provider request.
    val maxAutomaticContinuations: Int = 5,
    @kotlinx.serialization.Transient
    val gatewayImageTurn: me.rerere.ai.util.GatewayImageTurn? = null,
    // Application-only callback; the handle contains the exact in-memory transport credentials.
    @kotlinx.serialization.Transient
    val onGatewayRequest: ((me.rerere.ai.util.OrbisGatewayRequest) -> Unit)? = null,
    @kotlinx.serialization.Transient
    val onPrefixObservation: ((me.rerere.ai.provider.providers.openai.PrefixObservation) -> Unit)? = null,
    // Main chat only (assistant-scoped); titles, summaries and background helpers stay null.
    @kotlinx.serialization.Transient
    val deepSeekReasoningFilter: me.rerere.ai.provider.providers.openai.DeepSeekReasoningFilterConfig? = null,
    // Dual-gated in GenerationLoop (assistant opt-in + model.supportsAudioInput); direct :ai callers follow model capability.
    @kotlinx.serialization.Transient
    val enableNativeAudioInput: Boolean = model.supportsAudioInput,
    // Per-turn frozen attachment-material wire layout (keeps tool continuations byte-identical).
    @kotlinx.serialization.Transient
    val attachmentMaterialTurn: me.rerere.ai.util.AttachmentMaterialTurn? = null,
    // Opt-in only when the route is explicitly verified to project orbis_host_data_v1 as non-system data.
    @kotlinx.serialization.Transient
    val confirmedStAttachmentDataProjection: Boolean = false,
    // Opt-in only for a current turn whose effective ST route is explicitly verified as google_inline_video
    // (covers custom ST aliases without "gemini" in their name while keeping filtering for other models).
    @kotlinx.serialization.Transient
    val preserveGoogleToolSignaturesForEffectiveRoute: Boolean = false,
    // Configured model UUID -> wire modelId lookup for cross-model historical reasoning isolation.
    @kotlinx.serialization.Transient
    val modelIdByUuid: Map<kotlin.uuid.Uuid, String> = emptyMap(),
) {
    init { require(maxAutomaticContinuations in 0..5) { "invalid_automatic_continuation_limit" } }
}

@Serializable
data class ImageGenerationParams(
    val model: Model,
    val prompt: String,
    val numOfImages: Int = 1,
    val size: String = ImageGenSize.AUTO.value,
    val partialImages: Int = 2,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class ImageEditParams(
    val model: Model,
    val prompt: String,
    val images: List<String>,
    val numOfImages: Int = 1,
    val size: String = ImageGenSize.AUTO.value,
    val partialImages: Int = 2,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class EmbeddingGenerationParams(
    val model: Model,
    val input: List<String>,
    val dimensions: Int? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class EmbeddingGenerationResult(
    val model: String,
    val embeddings: List<List<Float>>,
)

@Serializable
data class CustomHeader(
    val name: String,
    val value: String
)

@Serializable
data class CustomBody(
    val key: String,
    val value: JsonElement
)
