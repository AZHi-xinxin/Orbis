package me.rerere.rikkahub.data.datastore

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_COMPRESS_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_OCR_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.LEARNING_MODE_PROMPT
import me.rerere.asr.ASRProviderSetting
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV1Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV2Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV3Migration
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.model.ToolInitiative
import me.rerere.rikkahub.data.orbis.contact.OrbisContactPreferences
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.ui.theme.CustomTheme
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.toMutableStateFlow
import me.rerere.rikkahub.web.DEFAULT_WEB_SERVER_PORT
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import kotlin.uuid.Uuid

private const val TAG = "PreferencesStore"

private val Context.settingsStore by preferencesDataStore(
    name = "settings",
    produceMigrations = { context ->
        listOf(
            PreferenceStoreV1Migration(),
            PreferenceStoreV2Migration(),
            PreferenceStoreV3Migration()
        )
    }
)

class SettingsStore(
    private val context: Context,
    scope: AppScope,
) : KoinComponent {
    companion object {
        // 版本号
        val VERSION = intPreferencesKey("data_version")
        internal val SETTINGS_WRITE_REVISION = longPreferencesKey("settings_write_revision")

        // UI设置
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val THEME_ID = stringPreferencesKey("theme_id")
        val CUSTOM_THEMES = stringPreferencesKey("custom_themes")
        val DISPLAY_SETTING = stringPreferencesKey("display_setting")
        val NETWORK_SETTING = stringPreferencesKey("network_setting")
        val DEVELOPER_MODE = booleanPreferencesKey("developer_mode")

        // 模型选择
        val FAVORITE_MODELS = stringPreferencesKey("favorite_models")
        val SELECT_MODEL = stringPreferencesKey("chat_model")
        val FAST_MODEL = stringPreferencesKey("fast_model")
        val FAST_MODEL_REASONING_LEVEL = stringPreferencesKey("fast_model_reasoning_level")
        val TRANSLATE_MODEL = stringPreferencesKey("translate_model")
        val ENABLE_SUGGESTION = booleanPreferencesKey("enable_suggestion")
        val AI_GLOBAL_OBSERVATION = booleanPreferencesKey("orbis_ai_global_observation")
        val AI_MODEL_TIMELINE_AWARENESS = booleanPreferencesKey("orbis_ai_model_timeline_awareness")
        val TOOL_TIMING_HINTS_ENABLED = booleanPreferencesKey("orbis_tool_timing_hints_enabled")
        val TOOL_INITIATIVE = stringPreferencesKey("orbis_tool_initiative")
        val IMAGE_GENERATION_MODEL = stringPreferencesKey("image_generation_model")
        val TITLE_PROMPT = stringPreferencesKey("title_prompt")
        val TRANSLATION_PROMPT = stringPreferencesKey("translation_prompt")
        val TRANSLATE_THINKING_BUDGET = intPreferencesKey("translate_thinking_budget")
        val SUGGESTION_PROMPT = stringPreferencesKey("suggestion_prompt")
        val OCR_MODEL = stringPreferencesKey("ocr_model")
        val DEEPSEEK_ATTACHMENTS = stringPreferencesKey("deepseek_attachments")
        val OCR_PROMPT = stringPreferencesKey("ocr_prompt")
        val COMPRESS_MODEL = stringPreferencesKey("compress_model")
        val ORBIS_AUDIO_ANALYSIS_MODEL = stringPreferencesKey("orbis_audio_analysis_model")
        val ORBIS_VOICE_ARCHIVE_MODEL = stringPreferencesKey("orbis_voice_archive_model")
        val ORBIS_VOICE_ARCHIVE_FALLBACK_MODEL = stringPreferencesKey("orbis_voice_archive_fallback_model")
        val COMPRESS_PROMPT = stringPreferencesKey("compress_prompt")

        // 提供商
        val PROVIDERS = stringPreferencesKey("providers")

        // 助手
        val SELECT_ASSISTANT = stringPreferencesKey("select_assistant")
        val ASSISTANTS = stringPreferencesKey("assistants")
        val ASSISTANT_TAGS = stringPreferencesKey("assistant_tags")

        // 搜索
        val SEARCH_SERVICES = stringPreferencesKey("search_services")
        val SEARCH_COMMON = stringPreferencesKey("search_common")
        val SEARCH_SELECTED = intPreferencesKey("search_selected")

        // MCP
        val MCP_SERVERS = stringPreferencesKey("mcp_servers")

        // WebDAV
        val WEBDAV_CONFIG = stringPreferencesKey("webdav_config")

        // S3
        val S3_CONFIG = stringPreferencesKey("s3_config")

        // TTS
        val TTS_PROVIDERS = stringPreferencesKey("tts_providers")
        val SELECTED_TTS_PROVIDER = stringPreferencesKey("selected_tts_provider")
        val DEFAULT_TTS_PLAYBACK_SPEED = floatPreferencesKey("default_tts_playback_speed")
        val VOICE_MIXER = stringPreferencesKey("orbis_voice_mixer")
        val AUTO_BACKUP = stringPreferencesKey("orbis_auto_backup")
        val CONNECTION_PROPOSALS = stringPreferencesKey("orbis_connection_proposals")
        val CALL_ACOUSTICS = stringPreferencesKey("orbis_call_acoustics")
        val ORBIS_CONTACT = stringPreferencesKey("orbis_contact")

        // ASR
        val ASR_PROVIDERS = stringPreferencesKey("asr_providers")
        val ASR_TERM_CORRECTIONS = stringPreferencesKey("asr_term_corrections")
        val SELECTED_ASR_PROVIDER = stringPreferencesKey("selected_asr_provider")

        // Web Server
        val WEB_SERVER_ENABLED = booleanPreferencesKey("web_server_enabled")
        val WEB_SERVER_PORT = intPreferencesKey("web_server_port")
        val WEB_SERVER_JWT_ENABLED = booleanPreferencesKey("web_server_jwt_enabled")
        val WEB_SERVER_ACCESS_PASSWORD = stringPreferencesKey("web_server_access_password")
        val WEB_SERVER_LOCALHOST_ONLY = booleanPreferencesKey("web_server_localhost_only")

        // 提示词注入
        val MODE_INJECTIONS = stringPreferencesKey("mode_injections")
        val LOREBOOKS = stringPreferencesKey("lorebooks")
        val QUICK_MESSAGES = stringPreferencesKey("quick_messages")

        // 备份提醒
        val BACKUP_REMINDER_CONFIG = stringPreferencesKey("backup_reminder_config")

        // 统计
        val LAUNCH_COUNT = intPreferencesKey("launch_count")

        // 赞助提醒
        val SPONSOR_ALERT_DISMISSED_AT = intPreferencesKey("sponsor_alert_dismissed_at")

        // Uses the same DataStore singleton without starting settings flows or requiring Koin.
        internal suspend fun restoreBeforeInitialization(context: Context, settings: Settings) {
            require(!settings.init) { "Cannot restore uninitialized settings" }
            persistSettings(context.settingsStore, settings)
        }

        private suspend fun persistSettings(dataStore: DataStore<Preferences>, settings: Settings) {
            editPersistedSettings(dataStore) { preferences -> writeSettings(preferences, settings) }
        }

        /** Every local writer, including narrow edits, advances the same durable source version. */
        internal suspend fun editPersistedSettings(
            dataStore: DataStore<Preferences>,
            transform: suspend (MutablePreferences) -> Unit,
        ): Preferences = dataStore.edit { preferences ->
            val revision = preferences[SETTINGS_WRITE_REVISION] ?: 0L
            check(revision >= 0) { "settings_revision_invalid" }
            val nextRevision = Math.addExact(revision, 1L)
            transform(preferences)
            preferences[SETTINGS_WRITE_REVISION] = nextRevision
        }

        internal suspend fun updatePersistedSettings(
            dataStore: DataStore<Preferences>,
            transform: (Settings) -> Settings,
            beforeWrite: suspend (Settings, Settings) -> Unit = { _, _ -> },
        ): Settings {
            val persisted = editPersistedSettings(dataStore) { preferences ->
                val previous = readSettings(preferences)
                val updated = transform(previous)
                check(!updated.init) { "settings_not_ready_or_read_failed" }
                beforeWrite(previous, updated)
                writeSettings(preferences, updated)
            }
            return readSettings(persisted)
        }

        internal fun replaceFreshSnapshot(latest: Settings, snapshot: Settings): Settings {
            if (snapshot.readRevision != latest.readRevision) throw StaleSettingsSnapshotException()
            return snapshot
        }

        private fun writeSettings(preferences: MutablePreferences, settings: Settings) {
                preferences[DYNAMIC_COLOR] = settings.dynamicColor
                preferences[THEME_ID] = settings.themeId
                preferences[CUSTOM_THEMES] = JsonInstant.encodeToString(settings.customThemes)
                preferences[DEVELOPER_MODE] = settings.developerMode
                preferences[DISPLAY_SETTING] = JsonInstant.encodeToString(settings.displaySetting)
                preferences[NETWORK_SETTING] = JsonInstant.encodeToString(settings.networkSetting)

                preferences[FAVORITE_MODELS] = JsonInstant.encodeToString(settings.favoriteModels)
                preferences[SELECT_MODEL] = settings.chatModelId.toString()
                preferences[FAST_MODEL] = settings.fastModelId.toString()
                preferences[FAST_MODEL_REASONING_LEVEL] = settings.fastModelReasoningLevel.name
                preferences[TRANSLATE_MODEL] = settings.translateModeId.toString()
                preferences[ENABLE_SUGGESTION] = settings.enableSuggestion
                preferences[AI_GLOBAL_OBSERVATION] = settings.aiGlobalObservation
                preferences[AI_MODEL_TIMELINE_AWARENESS] = settings.aiModelTimelineAwareness
                preferences[TOOL_TIMING_HINTS_ENABLED] = settings.toolTimingHintsEnabled
                preferences[TOOL_INITIATIVE] = settings.toolInitiative.storageValue
                preferences[IMAGE_GENERATION_MODEL] = settings.imageGenerationModelId.toString()
                preferences[TITLE_PROMPT] = settings.titlePrompt
                preferences[TRANSLATION_PROMPT] = settings.translatePrompt
                preferences[TRANSLATE_THINKING_BUDGET] = settings.translateThinkingBudget
                preferences[SUGGESTION_PROMPT] = settings.suggestionPrompt
                preferences[OCR_MODEL] = settings.ocrModelId.toString()
                preferences[OCR_PROMPT] = settings.ocrPrompt
                preferences[DEEPSEEK_ATTACHMENTS] = JsonInstant.encodeToString(settings.deepSeekAttachments)
                preferences[COMPRESS_MODEL] = settings.compressModelId.toString()
                settings.orbisAudioAnalysisModelId?.let { preferences[ORBIS_AUDIO_ANALYSIS_MODEL] = it.toString() }
                    ?: preferences.remove(ORBIS_AUDIO_ANALYSIS_MODEL)
                settings.orbisVoiceArchiveModelId?.let { preferences[ORBIS_VOICE_ARCHIVE_MODEL] = it.toString() }
                    ?: preferences.remove(ORBIS_VOICE_ARCHIVE_MODEL)
                settings.orbisVoiceArchiveFallbackModelId?.let { preferences[ORBIS_VOICE_ARCHIVE_FALLBACK_MODEL] = it.toString() }
                    ?: preferences.remove(ORBIS_VOICE_ARCHIVE_FALLBACK_MODEL)
                preferences[COMPRESS_PROMPT] = settings.compressPrompt

                preferences[PROVIDERS] = JsonInstant.encodeToString(settings.providers)

                preferences[ASSISTANTS] = JsonInstant.encodeToString(settings.assistants)
                preferences[SELECT_ASSISTANT] = settings.assistantId.toString()
                preferences[ASSISTANT_TAGS] = JsonInstant.encodeToString(settings.assistantTags)

                preferences[SEARCH_SERVICES] = JsonInstant.encodeToString(settings.searchServices)
                preferences[SEARCH_COMMON] = JsonInstant.encodeToString(settings.searchCommonOptions)
                preferences[SEARCH_SELECTED] = settings.searchServiceSelected.coerceIn(0, (settings.searchServices.size - 1).coerceAtLeast(0))

                preferences[MCP_SERVERS] = JsonInstant.encodeToString(settings.mcpServers)
                preferences[WEBDAV_CONFIG] = JsonInstant.encodeToString(settings.webDavConfig)
                preferences[S3_CONFIG] = JsonInstant.encodeToString(settings.s3Config)
                preferences[TTS_PROVIDERS] = JsonInstant.encodeToString(settings.ttsProviders)
                settings.selectedTTSProviderId?.let {
                    preferences[SELECTED_TTS_PROVIDER] = it.toString()
                } ?: preferences.remove(SELECTED_TTS_PROVIDER)
                preferences[DEFAULT_TTS_PLAYBACK_SPEED] = settings.defaultTTSPlaybackSpeed.coerceIn(0.5f, 2.0f)
                settings.voiceMixer.validate()
                preferences[VOICE_MIXER] = JsonInstant.encodeToString(settings.voiceMixer)
                settings.autoBackup.validate()
                preferences[AUTO_BACKUP] = JsonInstant.encodeToString(settings.autoBackup)
                preferences[CALL_ACOUSTICS] = JsonInstant.encodeToString(settings.callAcoustics)
                me.rerere.rikkahub.data.orbis.integration.ConnectionProposalRules.validate(settings.connectionProposals)
                preferences[CONNECTION_PROPOSALS]?.let { raw ->
                    if (runCatching {
                        JsonInstant.decodeFromString<List<me.rerere.rikkahub.data.orbis.integration.ConnectionProposal>>(raw)
                            .also(me.rerere.rikkahub.data.orbis.integration.ConnectionProposalRules::validate)
                    }.isFailure) {
                        // An optional suggestion must not block normal chat/settings. Keep the
                        // original locally for recovery, rather than silently discarding it.
                        preferences[stringPreferencesKey("orbis_connection_proposals_unreadable")] = raw
                    }
                }
                preferences[CONNECTION_PROPOSALS] = JsonInstant.encodeToString(settings.connectionProposals)
                preferences[ORBIS_CONTACT] = JsonInstant.encodeToString(settings.orbisContact.normalized())
                preferences[ASR_PROVIDERS] = JsonInstant.encodeToString(settings.asrProviders)
                preferences[ASR_TERM_CORRECTIONS] = JsonInstant.encodeToString(settings.asrCorrections)
                settings.selectedASRProviderId?.let {
                    preferences[SELECTED_ASR_PROVIDER] = it.toString()
                } ?: preferences.remove(SELECTED_ASR_PROVIDER)
                preferences[MODE_INJECTIONS] = JsonInstant.encodeToString(settings.modeInjections)
                preferences[LOREBOOKS] = JsonInstant.encodeToString(settings.lorebooks)
                preferences[QUICK_MESSAGES] = JsonInstant.encodeToString(settings.quickMessages)
                preferences[WEB_SERVER_ENABLED] = settings.webServerEnabled
                preferences[WEB_SERVER_PORT] = settings.webServerPort
                preferences[WEB_SERVER_JWT_ENABLED] = settings.webServerJwtEnabled
                preferences[WEB_SERVER_ACCESS_PASSWORD] = settings.webServerAccessPassword
                preferences[WEB_SERVER_LOCALHOST_ONLY] = settings.webServerLocalhostOnly
                preferences[BACKUP_REMINDER_CONFIG] = JsonInstant.encodeToString(settings.backupReminderConfig)
                preferences[LAUNCH_COUNT] = settings.launchCount
                preferences[SPONSOR_ALERT_DISMISSED_AT] = settings.sponsorAlertDismissedAt
        }

        /** Shared decoder for source publication and transactions; never substitutes failed reads. */
        internal fun readSettings(preferences: Preferences): Settings =
            Settings(
                readRevision = preferences[SETTINGS_WRITE_REVISION] ?: 0L,
                favoriteModels = preferences[FAVORITE_MODELS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                chatModelId = preferences[SELECT_MODEL]?.let { Uuid.parse(it) }
                    ?: DEFAULT_AUTO_MODEL_ID,
                fastModelId = preferences[FAST_MODEL]?.let { Uuid.parse(it) }
                    ?: DEFAULT_AUTO_MODEL_ID,
                fastModelReasoningLevel = preferences[FAST_MODEL_REASONING_LEVEL]
                    ?.let { value -> ReasoningLevel.entries.find { it.name == value } }
                    ?: ReasoningLevel.AUTO,
                translateModeId = preferences[TRANSLATE_MODEL]?.let { Uuid.parse(it) }
                    ?: DEFAULT_AUTO_MODEL_ID,
                enableSuggestion = preferences[ENABLE_SUGGESTION] != false,
                aiGlobalObservation = preferences[AI_GLOBAL_OBSERVATION] == true,
                aiModelTimelineAwareness = preferences[AI_MODEL_TIMELINE_AWARENESS] == true,
                toolTimingHintsEnabled = preferences[TOOL_TIMING_HINTS_ENABLED] != false,
                toolInitiative = ToolInitiative.fromStorage(preferences[TOOL_INITIATIVE]),
                imageGenerationModelId = preferences[IMAGE_GENERATION_MODEL]?.let { Uuid.parse(it) } ?: Uuid.random(),
                titlePrompt = preferences[TITLE_PROMPT] ?: DEFAULT_TITLE_PROMPT,
                translatePrompt = preferences[TRANSLATION_PROMPT] ?: DEFAULT_TRANSLATION_PROMPT,
                translateThinkingBudget = preferences[TRANSLATE_THINKING_BUDGET] ?: 0,
                suggestionPrompt = preferences[SUGGESTION_PROMPT] ?: DEFAULT_SUGGESTION_PROMPT,
                ocrModelId = preferences[OCR_MODEL]?.let { Uuid.parse(it) } ?: Uuid.random(),
                ocrPrompt = preferences[OCR_PROMPT] ?: DEFAULT_OCR_PROMPT,
                deepSeekAttachments = preferences[DEEPSEEK_ATTACHMENTS]?.let { runCatching { JsonInstant.decodeFromString<me.rerere.rikkahub.data.ai.transformers.DeepSeekAttachmentSettings>(it) }.getOrNull() } ?: me.rerere.rikkahub.data.ai.transformers.DeepSeekAttachmentSettings(),
                compressModelId = preferences[COMPRESS_MODEL]?.let { Uuid.parse(it) } ?: DEFAULT_AUTO_MODEL_ID,
                orbisAudioAnalysisModelId = preferences[ORBIS_AUDIO_ANALYSIS_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() },
                orbisVoiceArchiveModelId = preferences[ORBIS_VOICE_ARCHIVE_MODEL]?.let { Uuid.parse(it) },
                orbisVoiceArchiveFallbackModelId = preferences[ORBIS_VOICE_ARCHIVE_FALLBACK_MODEL]?.let { Uuid.parse(it) },
                compressPrompt = preferences[COMPRESS_PROMPT] ?: DEFAULT_COMPRESS_PROMPT,
                assistantId = preferences[SELECT_ASSISTANT]?.let { Uuid.parse(it) }
                    ?: DEFAULT_ASSISTANT_ID,
                assistantTags = preferences[ASSISTANT_TAGS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                providers = JsonInstant.decodeFromString(preferences[PROVIDERS] ?: "[]"),
                assistants = JsonInstant.decodeFromString(preferences[ASSISTANTS] ?: "[]"),
                dynamicColor = preferences[DYNAMIC_COLOR] != false,
                themeId = preferences[THEME_ID] ?: PresetThemes[0].id,
                customThemes = preferences[CUSTOM_THEMES]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                developerMode = preferences[DEVELOPER_MODE] == true,
                displaySetting = JsonInstant.decodeFromString(preferences[DISPLAY_SETTING] ?: "{}"),
                networkSetting = JsonInstant.decodeFromString(preferences[NETWORK_SETTING] ?: "{}"),
                searchServices = preferences[SEARCH_SERVICES]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: listOf(SearchServiceOptions.DEFAULT),
                searchCommonOptions = preferences[SEARCH_COMMON]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: SearchCommonOptions(),
                searchServiceSelected = preferences[SEARCH_SELECTED] ?: 0,
                mcpServers = preferences[MCP_SERVERS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                webDavConfig = preferences[WEBDAV_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: WebDavConfig(),
                s3Config = preferences[S3_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: S3Config(),
                ttsProviders = preferences[TTS_PROVIDERS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                selectedTTSProviderId = preferences[SELECTED_TTS_PROVIDER]?.let { Uuid.parse(it) }
                    ?: DEFAULT_SYSTEM_TTS_ID,
                defaultTTSPlaybackSpeed = preferences[DEFAULT_TTS_PLAYBACK_SPEED]?.coerceIn(0.5f, 2.0f) ?: 1.0f,
                connectionProposals = preferences[CONNECTION_PROPOSALS]?.let {
                    runCatching { JsonInstant.decodeFromString<List<me.rerere.rikkahub.data.orbis.integration.ConnectionProposal>>(it)
                        .also(me.rerere.rikkahub.data.orbis.integration.ConnectionProposalRules::validate) }.getOrNull()
                } ?: emptyList(),
                voiceMixer = preferences[VOICE_MIXER]?.let {
                    runCatching { JsonInstant.decodeFromString<me.rerere.tts.controller.VoiceMixerConfig>(it).also { value -> value.validate() } }.getOrNull()
                } ?: me.rerere.tts.controller.VoiceMixerConfig(),
                autoBackup = preferences[AUTO_BACKUP]?.let {
                    runCatching { JsonInstant.decodeFromString<me.rerere.rikkahub.data.sync.AutoBackupConfig>(it).also { value -> value.validate() } }.getOrNull()
                } ?: me.rerere.rikkahub.data.sync.AutoBackupConfig(),
                callAcoustics = preferences[CALL_ACOUSTICS]?.let {
                    runCatching { JsonInstant.decodeFromString<me.rerere.rikkahub.data.orbis.voice.CallAcousticConfig>(it) }.getOrNull()
                } ?: me.rerere.rikkahub.data.orbis.voice.CallAcousticConfig(),
                orbisContact = JsonInstant.decodeFromString<OrbisContactPreferences>(preferences[ORBIS_CONTACT] ?: "{}").normalized(),
                asrProviders = preferences[ASR_PROVIDERS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                selectedASRProviderId = preferences[SELECTED_ASR_PROVIDER]?.let { Uuid.parse(it) },
                asrCorrections = JsonInstant.decodeFromString<me.rerere.asr.ASRTermCorrectionSettings>(
                    preferences[ASR_TERM_CORRECTIONS] ?: "{}"),
                modeInjections = preferences[MODE_INJECTIONS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                lorebooks = preferences[LOREBOOKS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                quickMessages = preferences[QUICK_MESSAGES]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                webServerEnabled = preferences[WEB_SERVER_ENABLED] == true,
                webServerPort = preferences[WEB_SERVER_PORT] ?: DEFAULT_WEB_SERVER_PORT,
                webServerJwtEnabled = preferences[WEB_SERVER_JWT_ENABLED] == true,
                webServerAccessPassword = preferences[WEB_SERVER_ACCESS_PASSWORD] ?: "",
                webServerLocalhostOnly = preferences[WEB_SERVER_LOCALHOST_ONLY] == true,
                backupReminderConfig = preferences[BACKUP_REMINDER_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: BackupReminderConfig(),
                launchCount = preferences[LAUNCH_COUNT] ?: 0,
                sponsorAlertDismissedAt = preferences[SPONSOR_ALERT_DISMISSED_AT] ?: 0,
            )
        .let {
            var providers = it.providers.ifEmpty { DEFAULT_PROVIDERS }.toMutableList()
            DEFAULT_PROVIDERS.forEach { defaultProvider ->
                if (providers.none { it.id == defaultProvider.id }) {
                    providers.add(defaultProvider.copyProvider())
                }
            }
            providers = providers.map { provider ->
                val defaultProvider = DEFAULT_PROVIDERS.find { it.id == provider.id }
                if (defaultProvider != null) {
                    provider.copyProvider(
                        builtIn = defaultProvider.builtIn,
                        description = defaultProvider.description,
                        shortDescription = defaultProvider.shortDescription,
                    )
                } else provider
            }.toMutableList()
            val assistants = it.assistants.ifEmpty { DEFAULT_ASSISTANTS }.toMutableList()
            DEFAULT_ASSISTANTS.forEach { defaultAssistant ->
                if (assistants.none { it.id == defaultAssistant.id }) {
                    assistants.add(defaultAssistant.copy())
                }
            }
            val ttsProviders = it.ttsProviders.ifEmpty { DEFAULT_TTS_PROVIDERS }.toMutableList()
            DEFAULT_TTS_PROVIDERS.forEach { defaultTTSProvider ->
                if (ttsProviders.none { provider -> provider.id == defaultTTSProvider.id }) {
                    ttsProviders.add(defaultTTSProvider.copyProvider())
                }
            }
            it.copy(
                providers = providers,
                assistants = assistants,
                ttsProviders = ttsProviders,
            )
        }
        .let { settings ->
            // 去重并清理无效引用
            val validMcpServerIds = settings.mcpServers.map { it.id }.toSet()
            val validModeInjectionIds = settings.modeInjections.map { it.id }.toSet()
            val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
            val validQuickMessageIds = settings.quickMessages.map { it.id }.toSet()
            val asrProviders = settings.asrProviders.distinctBy { it.id }
            settings.copy(
                providers = settings.providers.distinctBy { it.id }.map { provider ->
                    when (provider) {
                        is ProviderSetting.OpenAI -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Google -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Claude -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )
                    }
                },
                assistants = settings.assistants.distinctBy { it.id }.map { assistant ->
                    assistant.copy(
                        // 过滤掉不存在的 MCP 服务器 ID
                        mcpServers = assistant.mcpServers.filter { serverId ->
                            serverId in validMcpServerIds
                        }.toSet(),
                        // 过滤掉不存在的模式注入 ID
                        modeInjectionIds = assistant.modeInjectionIds.filter { id ->
                            id in validModeInjectionIds
                        }.toSet(),
                        // 过滤掉不存在的 Lorebook ID
                        lorebookIds = assistant.lorebookIds.filter { id ->
                            id in validLorebookIds
                        }.toSet(),
                        // 过滤掉不存在的快捷消息 ID
                        quickMessageIds = assistant.quickMessageIds.filter { id ->
                            id in validQuickMessageIds
                        }.toSet()
                    )
                },
                ttsProviders = settings.ttsProviders.distinctBy { it.id },
                asrProviders = asrProviders,
                selectedASRProviderId = settings.selectedASRProviderId
                    ?.takeIf { id -> asrProviders.any { provider -> provider.id == id } }
                    ?: asrProviders.firstOrNull()?.id,
                favoriteModels = settings.favoriteModels.filter { uuid ->
                    settings.providers.flatMap { it.models }.any { it.id == uuid }
                },
                modeInjections = settings.modeInjections.distinctBy { it.id },
                lorebooks = settings.lorebooks.distinctBy { it.id },
                quickMessages = settings.quickMessages.distinctBy { it.id },
            )
        }
    }

    private val dataStore = context.settingsStore
    private val settingsReadProtection = SettingsReadProtection()

    val settingsFlowRaw = settingsReadProtection.protect(dataStore.data
        .map { readSettings(it) }
        .onEach {
            if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && !it.init) withContext(Dispatchers.IO) {
                // Optional observation storage must not stop the main settings stream on read failure.
                runCatching { me.rerere.rikkahub.data.orbis.observation.synchronizeThemeReturnObservationConsent(
                    context, it.aiGlobalObservation, it.readRevision) }
            }
            get<PebbleEngine>().templateCache.invalidateAll()
        })

    val settingsFlow = settingsFlowRaw
        .distinctUntilChanged()
        .toMutableStateFlow(scope, Settings.dummy())

    fun diagnosticSnapshot(): SettingsReadProtectionSnapshot = settingsReadProtection.snapshot()

    fun buildDiagnosticsReport(): String = OrbisSettingsDiagnostics.buildReport(
        context = context,
        settings = settingsFlow.value,
        protection = settingsReadProtection.snapshot(),
    )

    suspend fun update(settings: Settings): Boolean {
        if(settings.init) {
            Log.w(TAG, "Cannot update dummy settings")
            return false
        }
        return update { latest ->
            replaceFreshSnapshot(latest, settings)
        }
    }

    suspend fun update(fn: (Settings) -> Settings): Boolean {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val beforeSnap = settingsReadProtection.snapshot()
        val saved = try {
            settingsReadProtection.update(
                transform = fn,
                transaction = { transform ->
                    updatePersistedSettings(dataStore, transform) { previous, settings ->
                        val addedPlanIds = newlyAddedChatGptPlanAccountIds(previous, settings)
                        if (addedPlanIds.isNotEmpty()) {
                            withContext(Dispatchers.IO) {
                                val planAccounts = me.rerere.ai.provider.chatgpt.ChatGptPlanAccounts(context)
                                for (addedId in addedPlanIds) {
                                    // Isolate external vault IO failures so SettingsReadProtection does not
                                    // misclassify a vault error as a corrupted Settings DataStore.
                                    val exists = try {
                                        planAccounts.hasRegistration(addedId)
                                    } catch (io: java.io.IOException) {
                                        throw IllegalStateException("siwc_vault_invalid", io)
                                    }
                                    check(exists) { "siwc_registration_missing" }
                                }
                            }
                        }
                        if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && previous.aiGlobalObservation != settings.aiGlobalObservation)
                            withContext(Dispatchers.IO) {
                                // Revoke queued/frozen UI notices before publishing off. The revision
                                // guards a delayed settings emission and a fast off -> on transition.
                                me.rerere.rikkahub.data.orbis.observation.synchronizeThemeReturnObservationConsent(
                                    context, settings.aiGlobalObservation, Math.addExact(previous.readRevision, 1))
                            }
                        // Retain old and newly selected artwork before publishing the new setting. A fast
                        // avatar change must not race asynchronous attachment cleanup or StateFlow conflation.
                        val beforeArtwork = me.rerere.rikkahub.data.files.protectedAppearancePaths(context.filesDir, previous)
                        val afterArtwork = me.rerere.rikkahub.data.files.protectedAppearancePaths(context.filesDir, settings)
                        if (beforeArtwork != afterArtwork) withContext(Dispatchers.IO) {
                            me.rerere.rikkahub.data.files.FileProtection(java.io.File(context.filesDir.canonicalFile,
                                me.rerere.rikkahub.data.files.FileProtection.PATH))
                                .protectAppearanceChange(context.filesDir, beforeArtwork, afterArtwork)
                        }
                    }
                },
                publish = { settingsFlow.value = it },
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val afterSnap = settingsReadProtection.snapshot()
            OrbisSettingsDiagnostics.record(
                action = "settings_update",
                outcome = "error",
                elapsedMs = android.os.SystemClock.elapsedRealtime() - startedAt,
                revBefore = beforeSnap.lastRevision,
                revAfter = afterSnap.lastRevision,
                unavailable = afterSnap.unavailable,
                errorCode = OrbisSettingsDiagnostics.sanitizeError(error),
            )
            throw error
        }
        val afterSnap = settingsReadProtection.snapshot()
        OrbisSettingsDiagnostics.record(
            action = "settings_update",
            outcome = if (saved) "ok" else "stale_snapshot",
            elapsedMs = android.os.SystemClock.elapsedRealtime() - startedAt,
            revBefore = beforeSnap.lastRevision,
            revAfter = afterSnap.lastRevision,
            unavailable = afterSnap.unavailable,
        )
        if (!saved) Log.w(TAG, "Ignored stale settings snapshot; current settings retained")
        return saved
    }

    /**
     * Runs [action] under the same [SettingsReadProtection] write mutex as [update], using
     * `dataStore.updateData { it }` as a write-barrier read so any already-accepted DataStore
     * write (even if its caller coroutine was cancelled during disk flush) completes before
     * returning the authoritative persisted [Settings] without advancing `readRevision`.
     */
    internal suspend fun <T> withSettingsWriteLock(action: suspend (latest: Settings) -> T): T =
        settingsReadProtection.withWriteLock(
            readLatest = { readSettings(dataStore.updateData { it }) },
            publish = { settingsFlow.value = it },
            action = action,
        )

    /** Human-confirmed ST model alias only; persisted revision check and two-field merge. */
    internal suspend fun updateGatewayModelBinding(
        binding: me.rerere.rikkahub.ui.pages.orbis.OrbisGatewayBinding,
        alias: String,
    ) {
        binding.checkCurrent(settingsFlow.value)
        editPersistedSettings(dataStore) { preferences ->
            me.rerere.rikkahub.ui.pages.orbis.applyOrbisGatewayBinding(preferences, binding, alias)
        }
        // Do not publish an optimistic Settings snapshot or overwrite unrelated preferences.
    }

    /** Merge only contact choices against persisted data, never a stale page-wide Settings copy. */
    suspend fun updateOrbisContact(transform: (OrbisContactPreferences) -> OrbisContactPreferences) {
        check(!settingsFlow.value.init) { "settings_not_ready" }
        editPersistedSettings(dataStore) { preferences ->
            val latest = JsonInstant.decodeFromString<OrbisContactPreferences>(preferences[ORBIS_CONTACT] ?: "{}").normalized()
            preferences[ORBIS_CONTACT] = JsonInstant.encodeToString(transform(latest).normalized())
        }
    }

    /** A nickname edit must not persist a stale full Settings snapshot from either client. */
    suspend fun updateUserNickname(nickname: String) {
        check(!settingsFlow.value.init) { "settings_not_ready" }
        editPersistedSettings(dataStore) { preferences ->
            val latest = JsonInstant.decodeFromString<DisplaySetting>(preferences[DISPLAY_SETTING] ?: "{}")
            preferences[DISPLAY_SETTING] = JsonInstant.encodeToString(latest.withValidatedUserNickname(nickname))
        }
        // settingsFlowRaw publishes the persisted value; never replace the whole in-memory snapshot.
    }

    /** Independent presentation preference; never overwrite a concurrent nickname or appearance edit. */
    suspend fun updateHostUserAddress(address: String) {
        check(!settingsFlow.value.init) { "settings_not_ready" }
        editPersistedSettings(dataStore) { preferences ->
            val latest = JsonInstant.decodeFromString<DisplaySetting>(preferences[DISPLAY_SETTING] ?: "{}")
            preferences[DISPLAY_SETTING] = JsonInstant.encodeToString(latest.withValidatedHostUserAddress(address))
        }
    }

    /** A narrow persisted update: do not overwrite a concurrently changed assistant or appearance. */
    suspend fun updateOrbisEventOpacity(opacity: Float, deepSeek: Boolean = false) {
        check(!settingsFlow.value.init) { "settings_not_ready" }
        editPersistedSettings(dataStore) { preferences ->
            val latest = JsonInstant.decodeFromString<DisplaySetting>(preferences[DISPLAY_SETTING] ?: "{}")
            preferences[DISPLAY_SETTING] = JsonInstant.encodeToString(
                if (deepSeek) latest.copy(deepSeekAppearance = latest.deepSeekAppearance.copy(eventOpacity = opacity).normalized())
                else latest.copy(orbisAppearance = latest.orbisAppearance.copy(eventOpacity = opacity).normalized())
            )
        }
    }

    suspend fun updateAssistant(assistantId: Uuid) {
        editPersistedSettings(dataStore) { preferences ->
            preferences[SELECT_ASSISTANT] = assistantId.toString()
        }
    }

    suspend fun updateAssistantModel(
        assistantId: Uuid,
        modelId: Uuid,
        canUpdate: (Settings) -> Boolean = { true },
    ) {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val boundary = me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(context)
        var applied = false
        try {
            update { settings ->
                // Recheck the owner and model after waiting for the settings transaction.
                // A stale picker must not clear another turn's model override.
                if (!canUpdate(settings)) return@update settings
                require(boundary.permits(assistantId.toString(), "model", modelId.toString())) { "当前 AI 已停用这个模型；可在拒绝的权利中查看选择。" }
                if (boundary.state(assistantId.toString()).modelOverride != null) boundary.update(assistantId.toString()) {
                    it.copy(modelOverride = null).event(System.currentTimeMillis(), "human", "select_model", modelId.toString())
                }
                applied = true
                settings.copy(
                    assistants = settings.assistants.map { assistant ->
                        if (assistant.id == assistantId) {
                            assistant.copy(chatModelId = modelId)
                        } else {
                            assistant
                        }
                    }
                )
            }
            OrbisSettingsDiagnostics.record(
                action = "set_chat_model",
                outcome = if (applied) "ok" else "skipped_guard",
                elapsedMs = android.os.SystemClock.elapsedRealtime() - startedAt,
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            OrbisSettingsDiagnostics.record(
                action = "set_chat_model",
                outcome = "error",
                elapsedMs = android.os.SystemClock.elapsedRealtime() - startedAt,
                errorCode = OrbisSettingsDiagnostics.sanitizeError(error),
            )
            throw error
        }
    }

    /** Save only this human-selected advisory budget, without replacing concurrent settings. */
    suspend fun updateCompactionThreshold(assistantId: Uuid, tokens: Int) {
        require(tokens in 0..1_000_000) { "提醒阈值须在 0～1,000,000 tokens 之间。" }
        check(!settingsFlow.value.init) { "设置尚未加载，请稍后重试。" }
        editPersistedSettings(dataStore) { preferences ->
            val assistants = JsonInstant.decodeFromString<List<Assistant>>(preferences[ASSISTANTS] ?: "[]")
            check(assistants.any { it.id == assistantId }) { "当前 AI 已不存在，请重新打开对话。" }
            preferences[ASSISTANTS] = JsonInstant.encodeToString(assistants.map { assistant ->
                if (assistant.id == assistantId) assistant.copy(compactionThresholdTokens = tokens) else assistant
            })
        }
    }

    suspend fun updateOriginalArchiveRetention(assistantId: Uuid, enabled: Boolean) {
        check(!settingsFlow.value.init) { "设置尚未加载，请稍后重试。" }
        editPersistedSettings(dataStore) { preferences ->
            val assistants = JsonInstant.decodeFromString<List<Assistant>>(preferences[ASSISTANTS] ?: "[]")
            check(assistants.any { it.id == assistantId }) { "当前 AI 已不存在。" }
            preferences[ASSISTANTS] = JsonInstant.encodeToString(assistants.map {
                if (it.id == assistantId) it.copy(retainCompactionOriginals = enabled) else it
            })
        }
    }

    suspend fun updateCompactionBranchRetention(assistantId: Uuid, enabled: Boolean) {
        check(!settingsFlow.value.init) { "设置尚未加载，请稍后重试。" }
        editPersistedSettings(dataStore) { preferences ->
            val assistants = JsonInstant.decodeFromString<List<Assistant>>(preferences[ASSISTANTS] ?: "[]")
            check(assistants.any { it.id == assistantId }) { "当前 AI 已不存在。" }
            preferences[ASSISTANTS] = JsonInstant.encodeToString(assistants.map {
                if (it.id == assistantId) it.copy(preserveCompactionBranch = enabled) else it
            })
        }
    }

    suspend fun updateAssistantReasoningLevel(assistantId: Uuid, reasoningLevel: ReasoningLevel) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(reasoningLevel = reasoningLevel)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantWebSearch(assistantId: Uuid, enabled: Boolean) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(enableWebSearch = enabled)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantMcpServers(assistantId: Uuid, mcpServers: Set<Uuid>) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(mcpServers = mcpServers)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantInjections(
        assistantId: Uuid,
        modeInjectionIds: Set<Uuid>,
        lorebookIds: Set<Uuid>,
        quickMessageIds: Set<Uuid> = emptySet(),
    ) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(
                            modeInjectionIds = modeInjectionIds,
                            lorebookIds = lorebookIds,
                            quickMessageIds = quickMessageIds,
                        )
                    } else {
                        assistant
                    }
                }
            )
        }
    }
}

@Serializable
data class Settings(
    @Transient
    val init: Boolean = false,
    /** Local source identity only: not serialized into backups, providers or assistant payloads. */
    @Transient
    val readRevision: Long = 0L,
    val dynamicColor: Boolean = true,
    val themeId: String = PresetThemes[0].id,
    val customThemes: List<CustomTheme> = emptyList(),
    val developerMode: Boolean = false,
    val displaySetting: DisplaySetting = DisplaySetting(),
    val networkSetting: NetworkSetting = NetworkSetting(),
    val favoriteModels: List<Uuid> = emptyList(),
    val chatModelId: Uuid = Uuid.random(),
    val fastModelId: Uuid = Uuid.random(),
    val fastModelReasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val imageGenerationModelId: Uuid = Uuid.random(),
    val titlePrompt: String = DEFAULT_TITLE_PROMPT,
    val translateModeId: Uuid = Uuid.random(),
    val translatePrompt: String = DEFAULT_TRANSLATION_PROMPT,
    val translateThinkingBudget: Int = 0,
    val enableSuggestion: Boolean = true,
    val aiGlobalObservation: Boolean = false,
    val aiModelTimelineAwareness: Boolean = false,
    val toolTimingHintsEnabled: Boolean = true,
    val toolInitiative: ToolInitiative = ToolInitiative.NORMAL,
    val suggestionPrompt: String = DEFAULT_SUGGESTION_PROMPT,
    val ocrModelId: Uuid = Uuid.random(),
    val ocrPrompt: String = DEFAULT_OCR_PROMPT,
    val deepSeekAttachments: me.rerere.rikkahub.data.ai.transformers.DeepSeekAttachmentSettings = me.rerere.rikkahub.data.ai.transformers.DeepSeekAttachmentSettings(),
    val compressModelId: Uuid = Uuid.random(),
    // Explicit opt-in; never inherit the active chat or the generic fast model.
    val orbisAudioAnalysisModelId: Uuid? = null,
    val orbisVoiceArchiveModelId: Uuid? = null,
    val orbisVoiceArchiveFallbackModelId: Uuid? = null,
    val compressPrompt: String = DEFAULT_COMPRESS_PROMPT,
    val assistantId: Uuid = DEFAULT_ASSISTANT_ID,
    val providers: List<ProviderSetting> = DEFAULT_PROVIDERS,
    val assistants: List<Assistant> = DEFAULT_ASSISTANTS,
    val assistantTags: List<Tag> = emptyList(),
    val searchServices: List<SearchServiceOptions> = listOf(SearchServiceOptions.DEFAULT),
    val searchCommonOptions: SearchCommonOptions = SearchCommonOptions(),
    val searchServiceSelected: Int = 0,
    val mcpServers: List<McpServerConfig> = emptyList(),
    val webDavConfig: WebDavConfig = WebDavConfig(),
    val s3Config: S3Config = S3Config(),
    val ttsProviders: List<TTSProviderSetting> = DEFAULT_TTS_PROVIDERS,
    val selectedTTSProviderId: Uuid = DEFAULT_SYSTEM_TTS_ID,
    val defaultTTSPlaybackSpeed: Float = 1.0f,
    val voiceMixer: me.rerere.tts.controller.VoiceMixerConfig = me.rerere.tts.controller.VoiceMixerConfig(),
    val autoBackup: me.rerere.rikkahub.data.sync.AutoBackupConfig = me.rerere.rikkahub.data.sync.AutoBackupConfig(),
    val callAcoustics: me.rerere.rikkahub.data.orbis.voice.CallAcousticConfig = me.rerere.rikkahub.data.orbis.voice.CallAcousticConfig(),
    val connectionProposals: List<me.rerere.rikkahub.data.orbis.integration.ConnectionProposal> = emptyList(),
    val orbisContact: OrbisContactPreferences = OrbisContactPreferences(),
    val asrProviders: List<ASRProviderSetting> = emptyList(),
    val asrCorrections: me.rerere.asr.ASRTermCorrectionSettings = me.rerere.asr.ASRTermCorrectionSettings(),
    val selectedASRProviderId: Uuid? = null,
    val modeInjections: List<PromptInjection.ModeInjection> = DEFAULT_MODE_INJECTIONS,
    val lorebooks: List<Lorebook> = emptyList(),
    val quickMessages: List<QuickMessage> = emptyList(),
    val webServerEnabled: Boolean = false,
    val webServerPort: Int = DEFAULT_WEB_SERVER_PORT,
    val webServerJwtEnabled: Boolean = false,
    val webServerAccessPassword: String = "",
    val webServerLocalhostOnly: Boolean = false,
    val backupReminderConfig: BackupReminderConfig = BackupReminderConfig(),
    val launchCount: Int = 0,
    val sponsorAlertDismissedAt: Int = 0,
) {
    companion object {
        // 构造一个用于初始化的settings, 但它不能用于保存，防止使用初始值存储
        fun dummy() = Settings(init = true)
    }
}

@Serializable
data class NetworkSetting(
    val userAgent: String = "",
    val proxyUrl: String = "",
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val enableAutoRetry: Boolean = true,
)

@Serializable
enum class ChatFontFamily {
    @SerialName("default")
    DEFAULT,
    @SerialName("serif")
    SERIF,
    @SerialName("monospace")
    MONOSPACE,

    @SerialName("custom")
    CUSTOM,
}

@Serializable
data class DisplaySetting(
    val userAvatar: Avatar = Avatar.Dummy,
    val userNickname: String = "",
    // Optional global address in host-generated prose. Empty preserves each existing default.
    val hostUserAddress: String = "",
    val useAppIconStyleLoadingIndicator: Boolean = true,
    val showUserAvatar: Boolean = true,
    val showAssistantBubble: Boolean = false,
    val bubbleOpacity: Float = 1.0f,
    val showModelIcon: Boolean = true,
    val showModelName: Boolean = true,
    val showDateTimeInMessage: Boolean = false,
    val showTokenUsage: Boolean = true,
    val showThinkingContent: Boolean = true,
    val autoCloseThinking: Boolean = true,
    val reasoningTranslationEnabled: Boolean = true,
    val autoTranslateReasoning: Boolean = false,
    val reasoningTranslationLanguage: String = "zh-CN",
    val updateCheckDisabledUntilEpochMillis: Long = 0L,
    // The Orbis chat dock only; Android system navigation and other pages stay available.
    val orbisChatDockHidden: Boolean = false,
    val showMessageJumper: Boolean = true,
    val messageJumperOnLeft: Boolean = false,
    val fontSizeRatio: Float = 1.0f,
    /** Relative scale of reasoning text compared to body prose (0.60..1.20, default 0.85). */
    val reasoningFontSizeRatio: Float = 0.85f,
    val enableMessageGenerationHapticEffect: Boolean = false,
    val skipCropImage: Boolean = true,
    val enableNotificationOnMessageGeneration: Boolean = false,
    val enableLiveUpdateNotification: Boolean = false,
    val enableFloatingChatWindow: Boolean = false,
    /** Optional custom local image URI for the collapsed background floating chat bubble (null = follow assistant avatar). */
    val floatingChatBubbleAvatarUri: String? = null,
    /** Background floating reply popup built-in preset key (OrbisFloatingCardPreset). */
    val floatingChatStyle: String = "orbis-material-frosted",
    /** Optional active downloaded Market popup_skin SHA-256 ID (null = use built-in floatingChatStyle preset). */
    val floatingChatSkinId: String? = null,
    /** Optional human material opacity override for the background floating reply popup (0.20..1.0; null = preset/skin default). */
    val floatingChatOpacity: Float? = null,
    /** Optional human text color preset key or #RRGGBB hex for the background floating reply popup (null / "auto" = automatic high contrast). */
    val floatingChatTextColor: String? = null,
    val enableInAppGlobalFloatingChat: Boolean = true,
    val codeBlockAutoWrap: Boolean = false,
    val codeBlockAutoCollapse: Boolean = false,
    val showLineNumbers: Boolean = false,
    val ttsOnlyReadQuoted: Boolean = false,
    val ttsOnlyReadOutsideBrackets: Boolean = false,
    val autoPlayTTSAfterGeneration: Boolean = false,
    /** Manual AudioRecord audio source override for voice-call Bluetooth diagnostics; AUTO keeps VOICE_COMMUNICATION. */
    val voiceCallAudioSource: me.rerere.asr.ASRAudioCaptureSource = me.rerere.asr.ASRAudioCaptureSource.AUTO,
    val pasteLongTextAsFile: Boolean = false,
    val pasteLongTextThreshold: Int = 1000,
    val sendOnEnter: Boolean = false,
    /** When true, sending a message while AI is generating queues it behind the current reply instead of interrupting. */
    val queueSendWhileGenerating: Boolean = false,
    val enableAutoScroll: Boolean = true,
    val enableLatexRendering: Boolean = true,
    val enableBlurEffect: Boolean = false,
    val chatFontFamily: ChatFontFamily = ChatFontFamily.DEFAULT,
    val chatCustomFontPath: String = "",
    val chatCustomFontName: String = "",
    val enableVolumeKeyScroll: Boolean = false,
    val volumeKeyScrollRatio: Float = 1.0f,
    val orbisAppearance: me.rerere.rikkahub.data.model.OrbisAppearance = me.rerere.rikkahub.data.model.OrbisAppearance(),
    val deepSeekAppearance: me.rerere.rikkahub.data.model.OrbisAppearance = me.rerere.rikkahub.data.model.deepSeekDefaultAppearance(),
    val deepSeekShowAvatars: Boolean = false,
    val deepSeekCollapseThinking: Boolean = true,
    /** Human master toggle for fullscreen effects triggered by pats and chat messages (14586/14588). */
    val orbisPatEffectsEnabled: Boolean = true,
    /** Human's own patted suffix appended when AI or human pats them (e.g. "的头"). Empty = none. */
    val orbisHumanPatSuffix: String = "",
    /** Hide inline bubble action icons & usage strip; open horizontal floating action menu on bubble long-press. */
    val longPressBubbleActions: Boolean = false,
    /** When human sends a sticker image, also attach its tags & optional AI note as hidden-in-bubble context text for AI. */
    val orbisStickerSendTagsWithImage: Boolean = true,
    /** Collapse completed thinking & tool blocks into a slim Orbis strip above the bubble. */
    val compactThinkingAndTools: Boolean = true,
)

@Serializable
data class WebDavConfig(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val path: String = "rikkahub_backups",
    val items: List<BackupItem> = listOf(
        BackupItem.DATABASE,
        BackupItem.FILES
    ),
) {
    @Serializable
    enum class BackupItem {
        DATABASE,
        FILES,
    }
}

@Serializable
data class BackupReminderConfig(
    val enabled: Boolean = false,
    val intervalDays: Int = 7,
    val lastBackupTime: Long = 0L,
    val destinationTimes: Map<String, Long> = emptyMap(),
)

fun Settings.isNotConfigured() = providers.all { it.models.isEmpty() }

/** Returns ChatGPT Plan registration IDs newly introduced in [next] compared to [previous]. */
internal fun newlyAddedChatGptPlanAccountIds(previous: Settings, next: Settings): Set<String> {
    fun collect(settings: Settings): Set<String> = buildSet {
        for (provider in settings.providers) {
            if (provider is ProviderSetting.OpenAI) {
                provider.chatGptAccountId?.takeIf { it.isNotBlank() }?.let(::add)
            }
            for (model in provider.models) {
                (model.providerOverwrite as? ProviderSetting.OpenAI)
                    ?.chatGptAccountId?.takeIf { it.isNotBlank() }?.let(::add)
            }
        }
    }
    return collect(next) - collect(previous)
}

fun Settings.findModelById(uuid: Uuid?, fallback: Uuid? = null): Model? {
    if (uuid == null && fallback == null) return null
    return uuid?.let { this.providers.findModelById(it) }
        ?: fallback?.let { this.providers.findModelById(it) }
}

fun List<ProviderSetting>.findModelById(uuid: Uuid): Model? {
    this.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == uuid) {
                return model
            }
        }
    }
    return null
}

fun Settings.getCurrentChatModel(): Model? {
    return findModelById(this.getCurrentAssistant().chatModelId ?: this.chatModelId)
}

fun Settings.getCurrentAssistant(): Assistant {
    return this.assistants.find { it.id == assistantId } ?: this.assistants.first()
}

fun Settings.getAssistantById(id: Uuid): Assistant? {
    return this.assistants.find { it.id == id }
}

fun Settings.getQuickMessagesOfAssistant(assistant: Assistant) =
    quickMessages.filter { it.id in assistant.quickMessageIds }

fun Settings.getSelectedTTSProvider(): TTSProviderSetting? {
    return selectedTTSProviderId?.let { id ->
        ttsProviders.find { it.id == id }
    } ?: ttsProviders.firstOrNull()
}

fun Settings.getSelectedASRProvider(): ASRProviderSetting? {
    return selectedASRProviderId?.let { id ->
        asrProviders.find { it.id == id }
    } ?: asrProviders.firstOrNull()
}

fun Model.findProvider(providers: List<ProviderSetting>, checkOverwrite: Boolean = true): ProviderSetting? {
    val provider = findModelProviderFromList(providers) ?: return null
    val providerOverwrite = this.providerOverwrite
    if (checkOverwrite && providerOverwrite != null) {
        return providerOverwrite.copyProvider(models = emptyList())
    }
    return provider
}

private fun Model.findModelProviderFromList(providers: List<ProviderSetting>): ProviderSetting? {
    providers.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == this.id) {
                return setting
            }
        }
    }
    return null
}

internal val DEFAULT_ASSISTANT_ID = Uuid.parse("0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
internal val DEFAULT_ASSISTANTS = listOf(
    Assistant(
        id = DEFAULT_ASSISTANT_ID,
        name = "",
        systemPrompt = ""
    ),
    Assistant(
        id = Uuid.parse("3d47790c-c415-4b90-9388-751128adb0a0"),
        name = "",
        systemPrompt = """你的名字是{{char}}，使用的模型是{{model_name}}。

## 当前信息
- 日期：{{cur_date}}
- 语言地区：{{locale}}
- 时区：{{timezone}}
- 设备：{{device_info}}
- 系统版本：{{system_version}}
- 用户称呼：{{user}}

按用户选择的语言交流，默认使用用户的主要语言。可用Markdown排版、LaTeX书写数学表达式。""".trimIndent()
    ),
)

val DEFAULT_SYSTEM_TTS_ID = Uuid.parse("026a01a2-c3a0-4fd5-8075-80e03bdef200")
private val DEFAULT_TTS_PROVIDERS = listOf(
    TTSProviderSetting.SystemTTS(
        id = DEFAULT_SYSTEM_TTS_ID,
        name = "",
    ),
    TTSProviderSetting.OpenAI(
        id = Uuid.parse("e36b22ef-ca82-40ab-9e70-60cad861911c"),
        name = "AiHubMix",
        baseUrl = "https://aihubmix.com/v1",
        model = "gpt-4o-mini-tts",
        voice = "alloy",
    )
)

internal val DEFAULT_ASSISTANTS_IDS = DEFAULT_ASSISTANTS.map { it.id }

val DEFAULT_MODE_INJECTIONS = listOf(
    PromptInjection.ModeInjection(
        id = Uuid.parse("b87eaf16-f5cd-4ac1-9e4f-b11ae3a61d74"),
        content = LEARNING_MODE_PROMPT,
        position = InjectionPosition.AFTER_SYSTEM_PROMPT,
        name = "Learning Mode"
    )
)
