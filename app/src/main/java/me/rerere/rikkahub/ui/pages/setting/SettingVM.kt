package me.rerere.rikkahub.ui.pages.setting

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.model.OrbisChatFlowSettings
import me.rerere.rikkahub.data.model.withAudioAnalysisModel
import me.rerere.rikkahub.data.model.withAppearanceForStyle

class SettingVM(
    private val settingsStore: SettingsStore,
    private val mcpManager: McpManager
) :
    ViewModel() {
    val settings: StateFlow<Settings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Lazily, Settings(init = true, providers = emptyList()))

    fun updateSettings(settings: Settings) {
        viewModelScope.launch {
            settingsStore.update(settings)
        }
    }

    /** Selection only: no probing, generation or historical audio work. */
    fun setAudioAnalysisModel(modelId: kotlin.uuid.Uuid?, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    check(settingsStore.update { it.withAudioAnalysisModel(modelId) })
                }
                onResult(null)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { onResult("原声分析模型未保存，请确认模型仍可用后重试。") }
        }
    }

    /** Only changes the archive selector, never saves a stale full settings page snapshot. */
    fun setVoiceArchiveModel(modelId: kotlin.uuid.Uuid?, fallback: Boolean, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    settingsStore.update { current ->
                        require(modelId == null || current.providers.any { provider ->
                            provider.models.any { it.id == modelId }
                        }) { "这个模型已不存在，请重新选择。" }
                        require(modelId == null || modelId != if (fallback) current.orbisVoiceArchiveModelId
                            else current.orbisVoiceArchiveFallbackModelId) { "备用归档模型不能与主归档模型相同。" }
                        if (fallback) current.copy(orbisVoiceArchiveFallbackModelId = modelId)
                        else current.copy(orbisVoiceArchiveModelId = modelId)
                    }
                }
                onResult(null)
            } catch (_: Exception) { onResult("归档模型未保存，请确认模型仍存在且与另一归档模型不同后重试。") }
        }
    }

    fun setMessageUsageVisible(visible: Boolean) {
        viewModelScope.launch {
            settingsStore.update { current ->
                current.copy(displaySetting = current.displaySetting.copy(showTokenUsage = visible))
            }
        }
    }

    /** Merge only the changed color into the latest settings, not a page snapshot. */
    fun setChatTextColor(color: Int?, deepSeek: Boolean = false, onFailure: () -> Unit) {
        viewModelScope.launch {
            try {
                // A short local write must finish even when the user leaves this page.
                withContext(NonCancellable) {
                    settingsStore.update { current ->
                        current.copy(displaySetting = current.displaySetting.withAppearanceForStyle(deepSeek) {
                            it.copy(chatTextColor = color)
                        })
                    }
                }
            } catch (_: Exception) {
                onFailure()
            }
        }
    }

    /** Merge only the changed reasoning color into the latest settings, not a page snapshot. */
    fun setReasoningTextColor(color: Int?, deepSeek: Boolean = false, onFailure: () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    settingsStore.update { current ->
                        current.copy(displaySetting = current.displaySetting.withAppearanceForStyle(deepSeek) {
                            it.copy(reasoningTextColor = color)
                        })
                    }
                }
            } catch (_: Exception) {
                onFailure()
            }
        }
    }

    /** Merge only the changed reasoning text opacity/depth into the latest settings. */
    fun setReasoningTextAlpha(alpha: Float, deepSeek: Boolean = false, onFailure: () -> Unit) {
        val clamped = if (alpha.isFinite()) alpha.coerceIn(0.35f, 1f) else 0.72f
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    settingsStore.update { current ->
                        current.copy(displaySetting = current.displaySetting.withAppearanceForStyle(deepSeek) {
                            it.copy(reasoningTextAlpha = clamped)
                        })
                    }
                }
            } catch (_: Exception) {
                onFailure()
            }
        }
    }

    /** Atomically reset reasoning text color and opacity back to defaults. */
    fun resetReasoningTextStyle(deepSeek: Boolean = false, onFailure: () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    settingsStore.update { current ->
                        current.copy(displaySetting = current.displaySetting.withAppearanceForStyle(deepSeek) {
                            it.copy(reasoningTextColor = null, reasoningTextAlpha = 0.72f)
                        })
                    }
                }
            } catch (_: Exception) {
                onFailure()
            }
        }
    }

    /** Merge only the changed voice-note transcript text color into the latest settings. */
    fun setVoiceTranscriptTextColor(color: Int?, deepSeek: Boolean = false, onFailure: () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    settingsStore.update { current ->
                        current.copy(displaySetting = current.displaySetting.withAppearanceForStyle(deepSeek) {
                            it.copy(voiceTranscriptTextColor = color)
                        })
                    }
                }
            } catch (_: Exception) {
                onFailure()
            }
        }
    }

    /** Merge only the changed voice-note transcript backing card opacity into the latest settings. */
    fun setVoiceTranscriptCardOpacity(opacity: Float, deepSeek: Boolean = false, onFailure: () -> Unit) {
        val clamped = if (opacity.isFinite()) opacity.coerceIn(0f, 1f) else 0f
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    settingsStore.update { current ->
                        current.copy(displaySetting = current.displaySetting.withAppearanceForStyle(deepSeek) {
                            it.copy(voiceTranscriptCardOpacity = clamped)
                        })
                    }
                }
            } catch (_: Exception) {
                onFailure()
            }
        }
    }

    /** Merge only the changed voice-note transcript font size scale into the latest settings. */
    fun setVoiceTranscriptFontSizeRatio(ratio: Float, deepSeek: Boolean = false, onFailure: () -> Unit) {
        val clamped = me.rerere.rikkahub.data.model.normalizeVoiceTranscriptFontSizeRatio(ratio)
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    settingsStore.update { current ->
                        current.copy(displaySetting = current.displaySetting.withAppearanceForStyle(deepSeek) {
                            it.copy(voiceTranscriptFontSizeRatio = clamped)
                        })
                    }
                }
            } catch (_: Exception) {
                onFailure()
            }
        }
    }

    /** Atomically reset voice-note transcript font size, color and backing card opacity back to defaults. */
    fun resetVoiceTranscriptStyle(deepSeek: Boolean = false, onFailure: () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    settingsStore.update { current ->
                        current.copy(displaySetting = current.displaySetting.withAppearanceForStyle(deepSeek) {
                            it.copy(
                                voiceTranscriptTextColor = null,
                                voiceTranscriptCardOpacity = 0f,
                                voiceTranscriptFontSizeRatio = me.rerere.rikkahub.data.model.DEFAULT_VOICE_TRANSCRIPT_FONT_SIZE_RATIO,
                            )
                        })
                    }
                }
            } catch (_: Exception) {
                onFailure()
            }
        }
    }

    /** Merge only this editor's local presentation values, preserving newer color/background writes. */
    fun setChatFlow(value: OrbisChatFlowSettings, onFailure: () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    settingsStore.update { current ->
                        current.copy(displaySetting = current.displaySetting.copy(
                            orbisAppearance = current.displaySetting.orbisAppearance.copy(chatFlow = value),
                        ))
                    }
                }
            } catch (_: Exception) {
                onFailure()
            }
        }
    }
}
