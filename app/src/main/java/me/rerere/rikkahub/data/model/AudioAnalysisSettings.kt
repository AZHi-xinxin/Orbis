package me.rerere.rikkahub.data.model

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

/** Independent observation and native audio input allow audio attachments; video stays Google-only. */
internal fun canPickVideoAttachment(provider: ProviderSetting?): Boolean = provider is ProviderSetting.Google
internal fun canPickAudioAttachment(provider: ProviderSetting?, settings: Settings, assistant: Assistant): Boolean {
    val chatModel = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
    return canPickVideoAttachment(provider) ||
        (assistant.orbisAudioAnalysisEnabled && hasSupportedAudioAnalysisModel(settings)) ||
        (assistant.orbisNativeAudioInputEnabled && chatModel?.supportsAudioInput == true)
}
