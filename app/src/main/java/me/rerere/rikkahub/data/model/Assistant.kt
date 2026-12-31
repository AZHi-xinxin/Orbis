package me.rerere.rikkahub.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.ModelAbility
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.orbis.cloudtools.CloudToolSelection
import me.rerere.rikkahub.utils.SimpleCache
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Assistant(
    val id: Uuid = Uuid.random(),
    val chatModelId: Uuid? = null, // 如果为null, 使用全局默认模型
    val name: String = "",
    val avatar: Avatar = Avatar.Dummy,
    val useAssistantAvatar: Boolean = false, // 使用助手头像替代模型头像
    val tags: List<Uuid> = emptyList(),
    val systemPrompt: String = "",
    val temperature: Float? = null,
    val topP: Float? = null,
    // 上下文消息条数上限, 超出后阶梯式截断; 0 表示不限制
    val contextMessageLimit: Int = 0,
    // Human controlled. Legacy profiles keep their existing image context behaviour.
    val sendHistoryImages: Boolean = true,
    // Advisory only. Zero disables reminders; the host never generates a summary or compacts automatically.
    val compactionThresholdTokens: Int = 0,
    // Human-only opt-in; not an AI tool argument and never retroactively reconstructs originals.
    val retainCompactionOriginals: Boolean = false,
    // Default on for missing/old settings; an explicit human opt-out remains persisted.
    // Save an independent local chat at AI compaction commit, never a new tool.
    val preserveCompactionBranch: Boolean = true,
    val streamOutput: Boolean = true,
    // Human opt-in. Only newly submitted human audio is analysed; old records are unchanged.
    val orbisAudioAnalysisEnabled: Boolean = false,
    // Human opt-in. Send raw audio ONLY on the latest user turn to an audio-capable chat model;
    // older turns automatically degrade back to text/transcript so audio tokens never snowball.
    val orbisNativeAudioInputEnabled: Boolean = false,
    // Human opt-in (#19). Send raw voice/video call utterance audio ONLY on the current call turn
    // to audio-capable models (Gemini / GPT-6.3A etc.); hidden for unsupported models like DeepSeek.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val orbisCallNativeAudioEnabled: Boolean = false,
    // Human opt-in (#19). Capture up to 4 lightweight chronological frames during video call speech
    // for vision-capable models; hidden for non-vision models like DeepSeek.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val orbisVideoCallBurstFramesEnabled: Boolean = false,
    // Existing enabled users retain call analysis; the master switch remains opt-in.
    val orbisCallAudioAnalysisEnabled: Boolean = true,
    // Optional speaker label only; never voice identification or an ASR correction.
    val orbisAudioSpeakerNameEnabled: Boolean = false,
    val orbisAudioSpeakerName: String = "",
    val enableMemory: Boolean = false,
    // Orbis notes are independent of legacy/global RikkaHub memory. Light never injects.
    val orbisMemoryMode: me.rerere.rikkahub.data.orbis.memory.OrbisMemoryMode =
        me.rerere.rikkahub.data.orbis.memory.OrbisMemoryMode.LIGHT,
    val orbisMemoryAutoInject: Boolean = true,
    val orbisSemanticRecall: Boolean = true, // Local compaction recall; LIGHT and stop-auto still win.
    val useGlobalMemory: Boolean = false, // 使用全局共享记忆而非助手隔离记忆
    val enableRecentChatsReference: Boolean = false,
    val orbisSharedMemory: Boolean = false,
    val orbisHistoryAcrossAssistants: Boolean = false,
    // Independent optional areas: disabled means no catalogue, state reads or background work.
    val orbisPetEnabled: Boolean = false,
    val orbisStudyEnabled: Boolean = false,
    val orbisBodyEnabled: Boolean = false,
    val orbisBodyKeywordsEnabled: Boolean = false,
    // Existing body users keep the recent history report. The module remains opt-in.
    val orbisBodyDriveHistoryAutoInject: Boolean = true,
    val orbisModelContinuityEnabled: Boolean = true,
    // Human grants access; the assistant independently opens/closes the composer mode.
    val allowHumanThought: Boolean = false,
    val humanThoughtEnabled: Boolean = false,
    val messageTemplate: String = "{{ message }}",
    val presetMessages: List<UIMessage> = emptyList(),
    val quickMessageIds: Set<Uuid> = emptySet(),
    val regexes: List<AssistantRegex> = emptyList(),
    val externalWakeDisplayRules: List<me.rerere.rikkahub.data.orbis.sentinel.ExternalWakeDisplayRule> = emptyList(),
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val maxTokens: Int? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val mcpServers: Set<Uuid> = emptySet(),
    val localTools: List<LocalToolOption> = listOf(LocalToolOption.TimeInfo),
    // Human-only catalogue restriction. Original permissions remain unchanged; unknown IDs are inert.
    val stoppedToolGroups: Set<String> = emptySet(),
    val cloudTools: CloudToolSelection = CloudToolSelection(),
    val enableWebSearch: Boolean = false, // 网络搜索开关(每个助手独立)
    val workspaceId: Uuid? = null,
    val background: String? = null, // 聊天页背景图地址(本地文件 URI 或网络 URL), 为 null 时无背景
    val backgroundOpacity: Float = 1.0f, // 背景图不透明度(0~1)
    val useGradientBackground: Boolean = false, // 开启后聊天页使用动态渐变背景
    val modeInjectionIds: Set<Uuid> = emptySet(),      // 关联的模式注入 ID
    val lorebookIds: Set<Uuid> = emptySet(),            // 关联的 Lorebook ID
    val enabledSkills: Set<String> = emptySet(),        // 启用的 skill 名称列表
    val enableTimeReminder: Boolean = false,            // 时间间隔提醒注入
    val enableUserMessageTime: Boolean = false,         // 新人类消息的发送时点；与间隔提醒独立
    val allowConversationSystemPrompt: Boolean = false, // 允许对话单独重写 system prompt
    val allowConversationPromptInjection: Boolean = false, // 允许对话单独绑定提示词注入
    val deepSeekReasoningFilter: me.rerere.ai.provider.providers.openai.DeepSeekReasoningFilterConfig =
        me.rerere.ai.provider.providers.openai.DeepSeekReasoningFilterConfig(),
    /** Optional default-OFF mode to inject completed historical reasoning into regular assistant text context. */
    val injectHistoryReasoningIntoContext: Boolean = false,
    val orbisDeferredToolsEnabled: Boolean = false, // 低频工具按需折叠（仅直发核心工具 + orbis_tool_discover/orbis_tool_call，固定列表保前缀缓存）
    val orbisToolFolding: OrbisToolFoldingConfig = OrbisToolFoldingConfig(), // 人类与 AI 共用的工具折叠与精简配置
    val contextPruningScope: OrbisContextPruningScope = OrbisContextPruningScope.BOTH, // 允许 AI 清理旧记录的范围：两者/仅工具/仅思考
    // Human-only 3-tier wakeup refusal mode (must_reply / pat_or_reply / can_refuse). Default preserves legacy behavior.
    val wakeupRefusalMode: me.rerere.rikkahub.data.orbis.sentinel.OrbisWakeupRefusalMode =
        me.rerere.rikkahub.data.orbis.sentinel.OrbisWakeupRefusalMode.MUST_REPLY,
    // Human-controlled per-assistant permissions for AI avatar inspection & changes (default off).
    val allowAiChangeSelfAvatar: Boolean = false,
    val allowAiChangeHumanAvatar: Boolean = false,
    // Optional per-assistant human avatar override (null = inherit global DisplaySetting.userAvatar).
    val customUserAvatar: Avatar? = null,
    // Automatic 1-step rollback snapshots preserved by FileProtection whenever AI changes an avatar.
    val previousAssistantAvatar: Avatar? = null,
    val previousCustomUserAvatar: Avatar? = null,
    // Optional per-assistant cheaper model for background hidden decisions / automatic wakes.
    // Null preserves legacy behavior (always uses the main chat model).
    val orbisBackgroundWakeModelId: Uuid? = null,
    val orbisBackgroundWakeScope: OrbisBackgroundWakeScope = OrbisBackgroundWakeScope.HIDDEN_ONLY,
    // Optional voice-call latency mode: when true, live voice call turns request ReasoningLevel.OFF
    // without changing normal text chat or post-call summary reasoning settings (default OFF).
    val disableThinkingInVoiceCall: Boolean = false,
    // Optional fast lightweight voice-call mode (default OFF): disables call thinking, requests
    // ST auto-memory skip (`X-ST-Auto-Memory: off`), trims pre-call history window, and restricts
    // call tools to a compact read-only recall/query allowlist + hangup without touching chat/archive.
    val fastVoiceCallMode: Boolean = false,
    // Optional per-assistant sharing opt-in for ST atlas single-star one-line summary when the human
    // explicitly sends a star's memory_ref in the current turn (requires global ST summary enabled too).
    val allowAtlasRefSummary: Boolean = false,
) {
    fun effectiveUserAvatar(globalAvatar: Avatar): Avatar = customUserAvatar ?: globalAvatar
}

@Serializable
enum class OrbisBackgroundWakeScope {
    /** Only hidden pre-wake judgments (CONTINUE / PAT / NO_ACTION) and lightweight pat stage. */
    HIDDEN_ONLY,
    /** Hidden judgments plus automatic sentinel / geofence / body-drive wake replies. */
    HIDDEN_AND_WAKE,
}

internal fun isBackgroundWakeEventSource(source: String?): Boolean {
    if (source.isNullOrBlank()) return false
    val lower = source.lowercase()
    return (lower.startsWith("native_sentinel.") || lower.startsWith("body_drive.")) &&
        !me.rerere.rikkahub.data.orbis.isHumanPatEventSource(source) &&
        !me.rerere.rikkahub.data.orbis.isTabletopEventSource(source) &&
        !me.rerere.rikkahub.data.orbis.isEncounterEventSource(source) &&
        !me.rerere.rikkahub.data.orbis.isVoiceWakeEventSource(source)
}

internal fun resolveAssistantBackgroundWakeModelId(
    settings: me.rerere.rikkahub.data.datastore.Settings,
    assistant: Assistant,
    primaryModelId: Uuid?,
    isHiddenDecision: Boolean,
    isBackgroundWakeEvent: Boolean,
    requireImageInput: Boolean = false,
    requireToolAbility: Boolean = false,
): Uuid? {
    val bgId = assistant.orbisBackgroundWakeModelId ?: return primaryModelId
    val eligible = isHiddenDecision ||
        (isBackgroundWakeEvent && assistant.orbisBackgroundWakeScope == OrbisBackgroundWakeScope.HIDDEN_AND_WAKE)
    if (!eligible) return primaryModelId
    val bgModel = settings.findModelById(bgId) ?: return primaryModelId
    val bgProvider = bgModel.findProvider(settings.providers) ?: return primaryModelId
    if (!bgProvider.enabled) return primaryModelId
    if (requireImageInput && me.rerere.ai.provider.Modality.IMAGE !in bgModel.inputModalities) {
        return primaryModelId
    }
    if (requireToolAbility && ModelAbility.TOOL !in bgModel.abilities) {
        return primaryModelId
    }
    return bgModel.id
}

/**
 * Per-assistant declarative tool folding & wire compaction settings, shared identically by
 * human settings UI and the AI self-management tool (`orbis_tool_folding`).
 *
 * Semantics when `orbisDeferredToolsEnabled == true`:
 * - System-required tools (`orbis_tool_discover`, `orbis_tool_call`, `orbis_tool_folding`, `compact`,
 *   private room tools, and approval-pending tools) are always direct.
 * - Tools in [pinnedDirectTools] are always direct (unfolded).
 * - Tools in [foldedTools] are always folded into `orbis_tool_call`.
 * - Remaining tools follow [useDefaultPreset] (true = built-in curated default; false = direct by default).
 * - When [compactDirectDescriptions] is true, unfolded direct tools send only their name, a concise
 *   one-sentence definition, and stripped parameter schemas (keys/types/enum/required only).
 */
@Serializable
data class OrbisToolFoldingConfig(
    val useDefaultPreset: Boolean = true,
    val foldedTools: Set<String> = emptySet(),
    val pinnedDirectTools: Set<String> = emptySet(),
    val compactDirectDescriptions: Boolean = false,
)

@Serializable
enum class OrbisContextPruningScope {
    BOTH,
    TOOLS_ONLY,
    REASONING_ONLY,
}

@Serializable
data class QuickMessage(
    val id: Uuid = Uuid.random(),
    val title: String = "",
    val content: String = "",
)

@Serializable
data class AssistantMemory(
    val id: Int,
    val content: String = "",
)

@Serializable
enum class AssistantAffectScope {
    USER,
    ASSISTANT,
}

@Serializable
data class AssistantRegex(
    val id: Uuid,
    val name: String = "",
    val enabled: Boolean = true,
    val findRegex: String = "", // 正则表达式
    val replaceString: String = "", // 替换字符串
    val affectingScope: Set<AssistantAffectScope> = setOf(),
    val visualOnly: Boolean = false, // 是否仅在视觉上影响
)

// 流式输出时每个chunk都会调用replaceRegexes，正则必须缓存编译结果，
// 否则长回复期间会重复编译上万次；编译失败也缓存，避免反复构造异常
private val regexCache = SimpleCache.builder<String, Result<Regex>>()
    .expireAfterWrite(10, TimeUnit.MINUTES)
    .build()

private fun compileRegexCached(pattern: String): Regex? {
    regexCache.getIfPresent(pattern)?.let { return it.getOrNull() }
    val result = runCatching { Regex(pattern) }.onFailure { it.printStackTrace() }
    regexCache.put(pattern, result)
    return result.getOrNull()
}

fun String.replaceRegexes(
    assistant: Assistant?,
    scope: AssistantAffectScope,
    visual: Boolean = false
): String {
    if (assistant == null) return this
    if (assistant.regexes.isEmpty()) return this
    return assistant.regexes.fold(this) { acc, regex ->
        if (regex.enabled && regex.visualOnly == visual && regex.affectingScope.contains(scope)) {
            val compiled = compileRegexCached(regex.findRegex) ?: return@fold acc
            try {
                acc.replace(
                    regex = compiled,
                    replacement = regex.replaceString,
                )
            } catch (e: Exception) {
                e.printStackTrace()
                // 替换字符串可能引用不存在的分组，失败时返回原字符串
                acc
            }
        } else {
            acc
        }
    }
}

/**
 * 注入位置
 */
@Serializable
enum class InjectionPosition {
    @SerialName("before_system_prompt")
    BEFORE_SYSTEM_PROMPT,   // 系统提示词之前

    @SerialName("after_system_prompt")
    AFTER_SYSTEM_PROMPT,    // 系统提示词之后（最常用）

    @SerialName("top_of_chat")
    TOP_OF_CHAT,            // 对话最开头（第一条用户消息之前）

    @SerialName("bottom_of_chat")
    BOTTOM_OF_CHAT,         // 最新消息之前（当前用户输入之前）

    @SerialName("before_latest_user_system")
    BEFORE_LATEST_USER_SYSTEM, // 显式选择：最近真实人类消息前的独立系统条目

    @SerialName("at_depth")
    AT_DEPTH,               // 在指定深度位置插入（从最新消息往前数）
}

/**
 * 提示词注入
 *
 * - ModeInjection: 基于模式开关的注入（如学习模式）
 * - RegexInjection: 基于正则匹配的注入（Lorebook）
 */
@Serializable
sealed class PromptInjection {
    abstract val id: Uuid
    abstract val name: String
    abstract val enabled: Boolean
    abstract val priority: Int
    abstract val position: InjectionPosition
    abstract val content: String
    abstract val injectDepth: Int  // 当 position 为 AT_DEPTH 时使用，表示从最新消息往前数的位置
    abstract val role: MessageRole  // 注入角色：USER 或 ASSISTANT

    /**
     * 模式注入 - 基于开关状态触发
     */
    @Serializable
    @SerialName("mode")
    data class ModeInjection(
        override val id: Uuid = Uuid.random(),
        override val name: String = "",
        override val enabled: Boolean = true,
        override val priority: Int = 0,
        override val position: InjectionPosition = InjectionPosition.AFTER_SYSTEM_PROMPT,
        override val content: String = "",
        override val injectDepth: Int = 4,
        override val role: MessageRole = MessageRole.USER,
    ) : PromptInjection()

    /**
     * 正则注入 - 基于内容匹配触发（世界书）
     */
    @Serializable
    @SerialName("regex")
    data class RegexInjection(
        override val id: Uuid = Uuid.random(),
        override val name: String = "",
        override val enabled: Boolean = true,
        override val priority: Int = 0,
        override val position: InjectionPosition = InjectionPosition.AFTER_SYSTEM_PROMPT,
        override val content: String = "",
        override val injectDepth: Int = 4,
        override val role: MessageRole = MessageRole.USER,
        val keywords: List<String> = emptyList(),  // 触发关键词
        val useRegex: Boolean = false,             // 是否使用正则匹配
        val caseSensitive: Boolean = false,        // 大小写敏感
        val scanDepth: Int = 4,                    // 扫描最近N条消息
        val constantActive: Boolean = false,       // 常驻激活（无需匹配）
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
        val scanUserOnly: Boolean = false,         // 旧记录保留人类与AI扫描；新建界面推荐仅人类
    ) : PromptInjection()
}

/**
 * Lorebook - 组织管理多个 RegexInjection
 */
@Serializable
data class Lorebook(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    val description: String = "",
    val enabled: Boolean = true,
    val entries: List<PromptInjection.RegexInjection> = emptyList(),
)

/**
 * 检查 RegexInjection 是否被触发
 *
 * @param context 要扫描的上下文文本
 * @return 是否触发
 */
fun PromptInjection.RegexInjection.isTriggered(context: String): Boolean {
    if (!enabled) return false
    if (constantActive) return true
    if (keywords.isEmpty()) return false

    return keywords.any { keyword ->
        if (useRegex) {
            try {
                val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
                Regex(keyword, options).containsMatchIn(context)
            } catch (e: Exception) {
                false
            }
        } else {
            if (caseSensitive) {
                context.contains(keyword)
            } else {
                context.contains(keyword, ignoreCase = true)
            }
        }
    }
}

/**
 * 从消息列表中提取用于匹配的上下文文本
 *
 * @param messages 消息列表
 * @param scanDepth 扫描深度（最近N条消息）
 * @return 拼接的文本内容
 */
fun extractContextForMatching(
    messages: List<UIMessage>,
    scanDepth: Int
): String {
    return messages
        .takeLast(scanDepth)
        .joinToString("\n") { it.toText() }
}

/**
 * 获取所有被触发的注入，按优先级排序
 *
 * @param injections 所有注入规则
 * @param context 上下文文本
 * @return 被触发的注入列表，按优先级降序排列
 */
fun getTriggeredInjections(
    injections: List<PromptInjection.RegexInjection>,
    context: String
): List<PromptInjection.RegexInjection> {
    return injections
        .filter { it.isTriggered(context) }
        .sortedByDescending { it.priority }
}
