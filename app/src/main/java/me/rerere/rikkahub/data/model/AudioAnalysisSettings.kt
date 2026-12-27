package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.orbis.audioanalysis.hasSupportedAudioAnalysisModel
import kotlin.uuid.Uuid

/** Narrow, human-only settings updates. They never start audio work or change existing records. */
internal fun Settings.withAudioAnalysisModel(modelId: Uuid?): Settings {
    check(!init) { "audio_settings_not_ready" }
    val next = copy(orbisAudioAnalysisModelId = modelId)
    require(modelId == null || hasSupportedAudioAnalysisModel(next)) { "audio_model_unavailable" }
    return next
}

internal fun Settings.withAssistantAudioAnalysis(ownerId: Uuid, enabled: Boolean): Settings {
    check(!init && assistants.any { it.id == ownerId }) { "audio_assistant_unavailable" }
    return copy(assistants = assistants.map {
        if (it.id == ownerId) it.copy(orbisAudioAnalysisEnabled = enabled) else it
    })
}

internal fun Settings.withAssistantNativeAudioInput(ownerId: Uuid, enabled: Boolean): Settings {
    check(!init && assistants.any { it.id == ownerId }) { "audio_assistant_unavailable" }
    return copy(assistants = assistants.map {
        if (it.id == ownerId) it.copy(orbisNativeAudioInputEnabled = enabled) else it
    })
}

internal fun Settings.withAssistantCallAudioAnalysis(ownerId: Uuid, enabled: Boolean): Settings {
    check(!init && assistants.any { it.id == ownerId }) { "audio_assistant_unavailable" }
    return copy(assistants = assistants.map {
        if (it.id == ownerId) it.copy(orbisCallAudioAnalysisEnabled = enabled) else it
    })
}

internal fun Settings.withAssistantCallNativeAudio(ownerId: Uuid, enabled: Boolean): Settings {
    check(!init && assistants.any { it.id == ownerId }) { "audio_assistant_unavailable" }
    return copy(assistants = assistants.map {
        if (it.id == ownerId) it.copy(orbisCallNativeAudioEnabled = enabled) else it
    })
}

internal fun Settings.withAssistantVideoCallBurstFrames(ownerId: Uuid, enabled: Boolean): Settings {
    check(!init && assistants.any { it.id == ownerId }) { "audio_assistant_unavailable" }
    return copy(assistants = assistants.map {
        if (it.id == ownerId) it.copy(orbisVideoCallBurstFramesEnabled = enabled) else it
    })
}

internal fun Assistant.canUseCallNativeAudio(
    model: Model?,
    provider: ProviderSetting?,
    stAudioEnabled: Boolean? = null,
    isStRoute: Boolean = false,
): Boolean {
    if (model?.supportsAudioInput != true || model.type != ModelType.CHAT || provider?.enabled != true) return false
    val bodies = customBodies + model.customBodies
    return when (provider) {
        is ProviderSetting.Google -> bodies.none { it.key == "contents" }
        is ProviderSetting.OpenAI -> (if (isStRoute) stAudioEnabled == true else stAudioEnabled != false) &&
            !provider.useResponseApi && provider.chatGptAccountId == null &&
            bodies.none { it.key == "messages" } &&
            bodies.lastOrNull { it.key == "model" }?.let { it.value == JsonPrimitive(model.modelId) } != false
        else -> false
    }
}

internal fun Assistant.callNativeAudioActive(
    model: Model?,
    provider: ProviderSetting?,
    stAudioEnabled: Boolean? = null,
    isStRoute: Boolean = false,
): Boolean = orbisCallNativeAudioEnabled && canUseCallNativeAudio(model, provider, stAudioEnabled, isStRoute)

internal fun Assistant.canUseVideoCallBurstFrames(
    model: Model?,
    provider: ProviderSetting?,
): Boolean = model != null &&
    me.rerere.ai.provider.Modality.IMAGE in model.inputModalities &&
    model.type == ModelType.CHAT &&
    provider?.enabled == true

internal fun Settings.callNativeAudioEligible(assistantId: String): Boolean {
    if (init) return false
    val assistant = assistants.firstOrNull { it.id.toString() == assistantId } ?: return false
    if (!assistant.orbisCallNativeAudioEnabled) return false
    val model = findModelById(assistant.chatModelId ?: chatModelId) ?: return false
    val provider = model.providerOverwrite ?: providers.firstOrNull { p -> p.models.any { it.id == model.id } }
    return assistant.canUseCallNativeAudio(model, provider)
}

internal fun Settings.callAudioAnalysisEnabled(assistantId: String): Boolean = !init &&
    assistants.any { it.id.toString() == assistantId && it.orbisAudioAnalysisEnabled && it.orbisCallAudioAnalysisEnabled }

/** Each writer changes just its own field against the latest persisted settings. */
internal fun Settings.withAssistantAudioSpeakerNameEnabled(ownerId: Uuid, enabled: Boolean): Settings {
    check(!init && assistants.any { it.id == ownerId }) { "audio_assistant_unavailable" }
    return copy(assistants = assistants.map {
        if (it.id == ownerId) it.copy(orbisAudioSpeakerNameEnabled = enabled) else it
    })
}

internal fun Settings.withAssistantAudioSpeakerName(ownerId: Uuid, name: String): Settings {
    check(!init && assistants.any { it.id == ownerId }) { "audio_assistant_unavailable" }
    val trimmed = name.trim()
    require(trimmed.length <= 40) { "audio_speaker_name_too_long" }
    return copy(assistants = assistants.map {
        if (it.id == ownerId) it.copy(orbisAudioSpeakerName = trimmed) else it
    })
}

internal fun Settings.audioAnalysisProviders(): List<ProviderSetting> = providers.mapNotNull { provider ->
    val models = provider.models.filter { model ->
        hasSupportedAudioAnalysisModel(copy(orbisAudioAnalysisModelId = model.id))
    }
    if (models.isEmpty()) null else provider.copyProvider(models = models)
}

internal enum class ChatAudioRoute { NATIVE, ANALYSIS, TEXT }

/** Use the resolved route, including per-model overrides. Calls have their own capture policy. */
internal fun Assistant.chatAudioRoute(
    model: Model?,
    provider: ProviderSetting?,
    stAudioEnabled: Boolean? = null,
): ChatAudioRoute {
    val fallback = if (orbisAudioAnalysisEnabled) ChatAudioRoute.ANALYSIS else ChatAudioRoute.TEXT
    if (!orbisNativeAudioInputEnabled || model?.supportsAudioInput != true ||
        model.type != ModelType.CHAT || provider?.enabled != true) return fallback

    // Only these serializers write native audio. Apply the same override order as GenerationLoop.
    val bodies = customBodies + model.customBodies
    val canAttach = when (provider) {
        is ProviderSetting.Google -> bodies.none { it.key == "contents" }
        is ProviderSetting.OpenAI -> stAudioEnabled != false &&
            !provider.useResponseApi && provider.chatGptAccountId == null &&
            bodies.none { it.key == "messages" } &&
            bodies.lastOrNull { it.key == "model" }?.let { it.value == JsonPrimitive(model.modelId) } != false
        else -> false
    }
    return if (canAttach) ChatAudioRoute.NATIVE else fallback
}

/**
 * Chat video is now available across models (Gemini native passthrough, local keyframes for vision
 * models, or optional ASR subtitles for text models). Audio attachment stays strictly decoupled so
 * enabling video never implicitly opens raw audio for non-Google chat models.
 */
internal fun canPickVideoAttachment(provider: ProviderSetting?): Boolean = provider != null && provider.enabled
internal fun canPickAudioAttachment(
    provider: ProviderSetting?,
    settings: Settings,
    assistant: Assistant,
    stAudioEnabled: Boolean? = null,
): Boolean {
    val chatModel = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
    return provider is ProviderSetting.Google ||
        (assistant.orbisAudioAnalysisEnabled && hasSupportedAudioAnalysisModel(settings)) ||
        (assistant.chatAudioRoute(chatModel, chatModel?.providerOverwrite ?: provider, stAudioEnabled = stAudioEnabled) == ChatAudioRoute.NATIVE)
}
