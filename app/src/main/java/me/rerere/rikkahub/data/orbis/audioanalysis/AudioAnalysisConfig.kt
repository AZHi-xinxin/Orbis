package me.rerere.rikkahub.data.orbis.audioanalysis

import android.content.Context
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import okhttp3.OkHttpClient
import org.koin.core.context.GlobalContext
import java.io.File
import kotlin.uuid.Uuid

const val AUDIO_OBSERVATION_KEY = "orbis_audio_observation_v1"
internal const val AUDIO_OBSERVATION_PROMPT_VERSION = "audio-observation-2-speaker-label"

/** In-memory send-time snapshot. Never serialize a config or print provider credentials. */
class AudioAnalysisConfig internal constructor(
    val assistantId: String,
    val modelId: String?,
    val modelName: String?,
    internal val endpoint: AudioAnalysisEndpoint?,
    val errorCode: String? = null,
    val speakerLabel: String = "说话者",
    internal val callObservation: Boolean = false,
) {
    internal fun forCall(): AudioAnalysisConfig = if (callObservation) this else AudioAnalysisConfig(
        assistantId, modelId, modelName, endpoint, errorCode, speakerLabel, callObservation = true)
    override fun toString(): String = "AudioAnalysisConfig(redacted)"
}

internal class AudioAnalysisEndpoint(
    val protocol: String,
    val url: String,
    val apiModel: String,
    val apiKey: String,
    val headers: List<Pair<String, String>>,
) {
    override fun toString(): String = "AudioAnalysisEndpoint(redacted)"
}

private fun supported(provider: ProviderSetting, model: Model): Boolean = provider.enabled &&
    model.type == ModelType.CHAT && when (provider) {
        is ProviderSetting.OpenAI -> !provider.useResponseApi && provider.chatGptAccountId == null &&
            model.modelId.startsWith("qwen3.8-omni", ignoreCase = true)
        is ProviderSetting.Google -> !provider.vertexAI && !provider.useServiceAccount &&
            model.modelId.removePrefix("models/").matches(Regex("gemini[-A-Za-z0-9._]+"))
        else -> false
    }

fun hasSupportedAudioAnalysisModel(settings: Settings): Boolean {
    val model = settings.findModelById(settings.orbisAudioAnalysisModelId) ?: return false
    val provider = model.findProvider(settings.providers) ?: return false
    return supported(provider, model)
}

/** A user-selected label, not a detected identity. Only new accepted audio captures this value. */
fun effectiveAudioSpeakerName(assistant: Assistant): String {
    if (!assistant.orbisAudioSpeakerNameEnabled) return "说话者"
    val label = assistant.orbisAudioSpeakerName.filterNot {
        it.isISOControl() || it == '\u2028' || it == '\u2029'
    }.trim().take(40).trimEnd { Character.isHighSurrogate(it) }
    return label.ifBlank { "说话者" }
}

object OrbisAudioAnalysis {
    fun captureCallConfig(settings: Settings, assistant: Assistant): AudioAnalysisConfig? =
        if (assistant.orbisCallAudioAnalysisEnabled) captureConfig(settings, assistant) else null

    fun captureConfig(settings: Settings, assistant: Assistant): AudioAnalysisConfig? {
        if (!assistant.orbisAudioAnalysisEnabled) return null
        val speakerLabel = effectiveAudioSpeakerName(assistant)
        val selectedId = settings.orbisAudioAnalysisModelId
        val model = settings.findModelById(selectedId)
        val provider = model?.findProvider(settings.providers)
        fun rejected(code: String) = AudioAnalysisConfig(assistant.id.toString(), selectedId?.toString(),
            model?.displayName?.ifBlank { model.modelId }, null, code, speakerLabel)
        if (selectedId == null || model == null || provider == null) return rejected("model_not_configured")
        if (!supported(provider, model)) return rejected("model_not_supported")
        // Use the selected provider's key only. Default roulette is memory-only (no key ledger).
        val keys = when (provider) {
            is ProviderSetting.OpenAI -> provider.apiKey
            is ProviderSetting.Google -> provider.apiKey
            else -> ""
        }
        val key = KeyRoulette.default().next(keys, provider.id.toString())
        val endpoint = when (provider) {
            is ProviderSetting.OpenAI -> AudioAnalysisEndpoint("qwen_omni",
                provider.baseUrl.trimEnd('/') + "/" + provider.chatCompletionsPath.trimStart('/'),
                model.modelId, key, model.customHeaders.map { it.name to it.value })
            is ProviderSetting.Google -> AudioAnalysisEndpoint("google",
                provider.baseUrl.trimEnd('/') + "/models/" + model.modelId.removePrefix("models/") + ":generateContent",
                model.modelId.removePrefix("models/"), key, model.customHeaders.map { it.name to it.value })
            else -> return rejected("model_not_supported")
        }
        return AudioAnalysisConfig(assistant.id.toString(), model.id.toString(),
            model.displayName.ifBlank { model.modelId }, endpoint, speakerLabel = speakerLabel)
    }

    /** New accepted USER input only. Callers must not invoke this while regenerating history. */
    suspend fun prepare(context: Context, config: AudioAnalysisConfig?, conversationId: Uuid, message: UIMessage): UIMessage {
        if (config == null) return message
        val coordinator = AudioAnalysisCoordinator(
            File(context.noBackupFilesDir, "audio-observation-tasks"),
            context.filesDir,
            HttpAudioAnalysisTransport(GlobalContext.get().get<OkHttpClient>()),
        )
        return coordinator.prepare(config, conversationId.toString(), message)
    }

    /** Current-turn non-native video original-audio analysis using the same durable ledger as voice notes. */
    internal suspend fun analyzeVideoAudio(
        context: Context,
        config: AudioAnalysisConfig?,
        conversationId: Uuid,
        messageId: Uuid,
        partIndex: Int,
        wavFile: File,
        truncatedByDurationCap: Boolean = false,
    ): me.rerere.rikkahub.data.orbis.video.ExtractedVideoAudioAnalysis? {
        if (config == null) return null
        val coordinator = AudioAnalysisCoordinator(
            File(context.noBackupFilesDir, "audio-observation-tasks"),
            context.filesDir,
            HttpAudioAnalysisTransport(GlobalContext.get().get<OkHttpClient>()),
        )
        return coordinator.analyzeManagedVideoAudio(
            capturedConfig = config,
            conversationId = conversationId.toString(),
            messageId = messageId.toString(),
            partIndex = partIndex,
            wavFile = wavFile,
            truncatedByDurationCap = truncatedByDurationCap,
        )
    }
}
