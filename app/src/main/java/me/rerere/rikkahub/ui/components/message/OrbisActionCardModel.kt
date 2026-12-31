package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.canUseCallNativeAudio
import me.rerere.rikkahub.data.model.canUseVideoCallBurstFrames
import me.rerere.rikkahub.data.orbis.ORBIS_NATIVE_GOMOKU_GAME_ID
import me.rerere.rikkahub.data.orbis.agentwork.DEFERRED_CALL_TOOL
import me.rerere.rikkahub.data.orbis.integration.normalizeTechHubBaseUrl
import me.rerere.rikkahub.ui.pages.orbis.orbisGameKindSubtitle
import me.rerere.rikkahub.ui.pages.orbis.orbisGameKindTitle
import java.util.Locale
import kotlin.uuid.Uuid

internal const val ORBIS_ACTION_CARD_MARKER = "orbis_action_card_v1"
internal const val ORBIS_OFFER_ACTION_TOOL_NAME = "orbis_offer_action"

internal enum class OrbisActionCardKind(val wireName: String) {
    MINI_GAME("mini_game"),
    TABLETOP("tabletop"),
    IMPORT_EXPORT("import_export"),
    CONNECTION_SETUP("connection_setup"),
    QUICK_FIX("quick_fix"),
    COMPANION_SETUP("companion_setup"),
    APK_INSTALL("apk_install"),
    APPEARANCE("appearance"),
    PORTAL("portal");

    companion object {
        fun fromWireOrNull(raw: String?): OrbisActionCardKind? =
            entries.firstOrNull { it.wireName == raw?.trim()?.lowercase(Locale.ROOT) }
    }
}

internal data class OrbisApkPermissionBadge(
    val name: String,
    val labelZh: String,
    val risk: String,
)

internal data class OrbisCompanionSetupTargetSpec(
    val id: String,
    val title: String,
    val badge: String,
    val subtitle: String,
    val fallbackNavDestinationId: String,
)

internal val ORBIS_COMPANION_SETUP_TARGETS: Map<String, OrbisCompanionSetupTargetSpec> = listOf(
    OrbisCompanionSetupTargetSpec(
        id = "enable_companion_tools",
        title = "开启手机陪伴能力",
        badge = "一键准备 · 陪伴工具",
        subtitle = "开启本助手的原生陪伴工具并启动陪伴服务，之后即可锁应用、定闹钟、发通知、查前台应用",
        fallbackNavDestinationId = "core_permissions",
    ),
    OrbisCompanionSetupTargetSpec(
        id = "app_lock",
        title = "开启应用锁定（防沉迷拦人）",
        badge = "一键准备 · 应用锁",
        subtitle = "按下方清单点开开关与权限后，AI 就能锁住指定软件并弹出带头像与留言的全屏拦人页，无需外接家机锁",
        fallbackNavDestinationId = "phone_controls",
    ),
    OrbisCompanionSetupTargetSpec(
        id = "screen_observation",
        title = "开启屏幕观察（让 AI 瞄一眼屏幕）",
        badge = "一键准备 · 屏幕观察",
        subtitle = "有视觉的模型默认直接截屏给 AI 本人亲眼看（免填第三方视觉密钥）；无视觉模型可在卡片里填备用视觉密钥",
        fallbackNavDestinationId = "phone_vision",
    ),
    OrbisCompanionSetupTargetSpec(
        id = "sentinel_wakeup",
        title = "开启主动唤醒总开关（哨兵）",
        badge = "一键准备 · 主动唤醒",
        subtitle = "打开后，AI 帮你在聊天里设好的早安晚安、约定唤醒、屏幕观察、刚解锁与围栏提醒才会正式生效",
        fallbackNavDestinationId = "phone_sentinel",
    ),
).associateBy { it.id }

internal fun assistantHasDirectScreenVision(settings: Settings, assistant: Assistant?): Boolean {
    val resolved = assistant ?: settings.assistants.firstOrNull { it.id == settings.assistantId } ?: return false
    val primaryModelId = resolved.chatModelId ?: settings.chatModelId
    val effectiveModelId = me.rerere.rikkahub.data.model.resolveAssistantBackgroundWakeModelId(
        settings = settings,
        assistant = resolved,
        primaryModelId = primaryModelId,
        isHiddenDecision = false,
        isBackgroundWakeEvent = true,
        requireImageInput = true,
    )
    val model = effectiveModelId?.let { settings.findModelById(it) } ?: return false
    return me.rerere.ai.provider.Modality.IMAGE in model.inputModalities
}

internal fun applyOrbisEnableCompanionDevice(
    settings: Settings,
    assistantId: Uuid,
    expectedOwnerAssistantId: String?,
): Pair<Settings, String> {
    if (expectedOwnerAssistantId.isNullOrBlank() || expectedOwnerAssistantId != assistantId.toString()) {
        return settings to "该准备卡不属于当前助手，未修改任何配置。"
    }
    val target = settings.assistants.firstOrNull { it.id == assistantId }
        ?: return settings to "未找到当前助手配置，未修改任何设置。"
    if (LocalToolOption.CompanionDevice in target.localTools) {
        return settings to "「${target.name}」的原生陪伴工具已开启。"
    }
    val updated = settings.assistants.map { a ->
        if (a.id == assistantId) a.copy(localTools = a.localTools + LocalToolOption.CompanionDevice) else a
    }
    return settings.copy(assistants = updated) to "已为「${target.name}」开启原生陪伴工具。"
}

internal data class OrbisImportExportFlowSpec(
    val id: String,
    val title: String,
    val subtitle: String,
    val primaryLabel: String,
    val formatHint: String,
    val navDestinationId: String,
    val usesInChatExportSheet: Boolean = false,
)

internal val ORBIS_ACTION_IMPORT_EXPORT_FLOWS: Map<String, OrbisImportExportFlowSpec> = listOf(
    OrbisImportExportFlowSpec(
        id = "chat_import",
        title = "导入外部聊天记录",
        subtitle = "把别的前端聊天迁进 Orbis，自动识别格式",
        primaryLabel = "去选文件导入",
        formatHint = "原生支持 DeepSeek（含 V3）、ChatGPT、Claude、Codex、RikkaHub、Kelivo、Operit、Polaris、Chatbox 与通用对话 JSON/ZIP。",
        navDestinationId = "setting_backup",
    ),
    OrbisImportExportFlowSpec(
        id = "chat_export",
        title = "导出当前聊天记录",
        subtitle = "把当前对话窗口保存为文件带走或分享",
        primaryLabel = "一键导出本窗",
        formatHint = "打开当前会话的导出面板，可按需选择格式导出。",
        navDestinationId = "chat_export",
        usesInChatExportSheet = true,
    ),
    OrbisImportExportFlowSpec(
        id = "backup_restore",
        title = "备份与恢复中心",
        subtitle = "导出本机完整存档，或从备份文件恢复",
        primaryLabel = "打开备份与恢复",
        formatHint = "支持本机 ZIP 备份、自动存档、WebDAV 与 S3 云备份。",
        navDestinationId = "setting_backup",
    ),
    OrbisImportExportFlowSpec(
        id = "stickers_import",
        title = "导入与管理表情包",
        subtitle = "批量上传图片或动图表情包，可附带标签备注",
        primaryLabel = "打开表情包导入",
        formatHint = "支持 PNG / JPG / WebP / GIF，自动兼容厂商拍照尾字节。",
        navDestinationId = "tool_stickers",
    ),
    OrbisImportExportFlowSpec(
        id = "theme_import",
        title = "主题、气泡与头像框美化",
        subtitle = "导入或自定义主题包、气泡款式与动态头像框",
        primaryLabel = "打开美化面板",
        formatHint = "支持 JSON 主题包与头像框素材，也能直接调整气泡和折叠条透明度。",
        navDestinationId = "appearance_diy",
    ),
    OrbisImportExportFlowSpec(
        id = "gallery_transfer",
        title = "格子作品导入与导出",
        subtitle = "单件或打包导出作品，或导入外部 HTML / ZIP",
        primaryLabel = "打开格子",
        formatHint = "支持 .html / .txt / .md / .json / .zip 一键导出或无损导入。",
        navDestinationId = "tool_gallery",
    ),
    OrbisImportExportFlowSpec(
        id = "secret_base_transfer",
        title = "秘密基地番外导入与导出",
        subtitle = "导出单篇/合集番外，或从文件导入新篇章",
        primaryLabel = "打开秘密基地",
        formatHint = "支持 .txt / .md / 保留信纸配色的 .html / .json / .zip。",
        navDestinationId = "tool_secret_base",
    ),
    OrbisImportExportFlowSpec(
        id = "workspace_files",
        title = "工作区文件与终端",
        subtitle = "查看、传入或导出当前助手的工作区文件",
        primaryLabel = "打开工作区",
        formatHint = "可管理工作区目录文件、技能包与本地运行环境。",
        navDestinationId = "tool_workspace",
    ),
    OrbisImportExportFlowSpec(
        id = "music_import",
        title = "星河音乐与语音收藏",
        subtitle = "导入本地音频曲目，或听语音条收藏",
        primaryLabel = "打开星河音乐",
        formatHint = "支持导入本地音乐文件与整理收藏语音条。",
        navDestinationId = "tool_music",
    ),
    OrbisImportExportFlowSpec(
        id = "garden_reading",
        title = "藏书阁共读与导入书籍",
        subtitle = "在后花园导入本地书籍，与 AI 一起共读批注",
        primaryLabel = "打开后花园藏书阁",
        formatHint = "支持导入 TXT / Markdown / 电子书文本，并与当前助手共读。",
        navDestinationId = "core_orbis_home",
    ),
).associateBy { it.id }

internal val ORBIS_ACTION_TABLETOP_KINDS: Set<String> = setOf(
    "uno",
    "werewolf",
    "undercover",
    "drawguess",
    "tabletop",
    "heartprison",
    "mahjong",
    "doudizhu",
    "local_soup",
)

internal val ORBIS_ACTION_CONNECTION_TARGETS: Map<String, Pair<String, String>> = mapOf(
    "proposals" to ("AI 连接建议与配置" to "tool_connections"),
    "mcp" to ("MCP 服务管理" to "setting_mcp_manage"),
    "st" to ("ST 与远程服务连接" to "setting_connections_hub"),
    "techhub" to ("TechHub · 星光茶室" to "core_techhub"),
    "provider" to ("自定义模型连接与目录" to "setting_provider"),
    "speech" to ("语音服务与音色（TTS / ASR）" to "setting_speech_providers"),
    "cloud_tools" to ("云端工具授权凭据" to "setting_cloud_credentials"),
)

internal val ORBIS_ACTION_QUICK_FIX_KINDS: Set<String> = setOf(
    "add_auxiliary_model",
    "enable_audio_input",
    "enable_native_audio",
    "toggle_call_native_audio",
    "toggle_video_call_burst_frames",
    "enable_ds_reasoning_preset",
    "toggle_voice_call_no_thinking",
    "toggle_voice_call_fast_mode",
    "enable_ai_change_self_avatar",
    "enable_ai_change_human_avatar",
    "toggle_local_tool",
    "toggle_model_continuity",
    "toggle_message_time",
    "toggle_conversation_prompt_injection",
    "toggle_history_reasoning_injection",
    "toggle_global_observation",
    "toggle_model_timeline",
    "toggle_tool_timing_hints",
    "toggle_deferred_tools",
    "open_system_permission",
    "safe_storage_cleanup",
)

/**
 * Authorization/toggle quick-fix kinds that strictly require an explicit matching `owner_assistant_id`
 * from the originating `orbis_offer_action` receipt before any human tap can mutate settings.
 */
internal val ORBIS_OWNER_BOUND_QUICK_FIX_KINDS: Set<String> = setOf(
    "toggle_local_tool",
    "toggle_call_native_audio",
    "toggle_video_call_burst_frames",
    "toggle_model_continuity",
    "toggle_message_time",
    "toggle_conversation_prompt_injection",
    "toggle_history_reasoning_injection",
    "toggle_global_observation",
    "toggle_model_timeline",
    "toggle_tool_timing_hints",
    "toggle_deferred_tools",
)

internal data class OrbisQuickToggleToolSpec(
    val key: String,
    val title: String,
    val summary: String,
    val option: LocalToolOption? = null,
    val requiresOsPermissionOnEnable: Boolean = false,
)

/**
 * Safe, reversible local tools and assistant-level feature switches allowed in `toggle_local_tool`.
 * High-privilege OS/device takeover capabilities (phone control, Shizuku, Root, Bluetooth hardware,
 * companion background bridge, blanket auto-approve) are intentionally excluded and must be
 * reviewed on their dedicated settings pages.
 */
internal val ORBIS_SAFE_QUICK_TOGGLE_LOCAL_TOOLS: Map<String, OrbisQuickToggleToolSpec> = listOf(
    OrbisQuickToggleToolSpec("orbis_self_check", "AI 自检", "允许当前 AI 执行只读配置与连接自检", LocalToolOption.SelfCheck),
    OrbisQuickToggleToolSpec("orbis_message_recall", "允许 AI 撤回自己的消息", "限最近 20 条 AI 回复，不能撤回人类消息", LocalToolOption.MessageRecall),
    OrbisQuickToggleToolSpec("orbis_conversation_settings", "允许 AI 修改本会话提示词和世界书", "仅影响当前调用工具的会话，下轮生效", LocalToolOption.ConversationSettings),
    OrbisQuickToggleToolSpec("orbis_context_pruning", "允许 AI 清理旧思考与工具记录", "仅已完成的旧轮次，原文保留可恢复", LocalToolOption.ContextPruning),
    OrbisQuickToggleToolSpec("orbis_human_health", "人类健康记录", "允许当前助手按需读写本机人类健康记录", LocalToolOption.HumanHealth),
    OrbisQuickToggleToolSpec("orbis_desire", "本机愿望", "允许当前助手管理记忆愿望", LocalToolOption.LocalDesire),
    OrbisQuickToggleToolSpec("orbis_music", "星河音乐", "允许当前助手在本地曲库选歌、播放与建歌单", LocalToolOption.LocalMusic),
    OrbisQuickToggleToolSpec("orbis_theme", "AI 自定义美化", "允许当前助手创作主题草稿供你预览应用", LocalToolOption.ThemeDesign),
    OrbisQuickToggleToolSpec("orbis_market_creations", "市场 · 寻找美化与插件", "允许当前助手浏览与下载市场素材草稿", LocalToolOption.CreationMarket),
    OrbisQuickToggleToolSpec("orbis_agent_work", "工具发现与任务卡", "允许按需查找工具、自检与记录多步任务", LocalToolOption.AgentWork),
    OrbisQuickToggleToolSpec("orbis_web_shortcuts", "快捷网页收藏", "允许查看共同收藏与推荐打开网页", LocalToolOption.WebShortcuts),
    OrbisQuickToggleToolSpec("orbis_personal_plugins", "个人插件", "允许当前助手编写与使用个人插件（新版本仍须你确认）", LocalToolOption.PersonalPlugins),
    OrbisQuickToggleToolSpec("orbis_local_gallery", "格子 · 创作与问卷", "允许经批准在格子中创作与填写问卷", LocalToolOption.LocalGallery),
    OrbisQuickToggleToolSpec("orbis_local_garden", "后花园工具", "允许当前助手读写本机后花园内容", LocalToolOption.LocalGarden),
    OrbisQuickToggleToolSpec("orbis_local_reading", "藏书阁共读", "允许当前助手使用藏书阁共读工具", LocalToolOption.LocalReading),
    OrbisQuickToggleToolSpec("orbis_local_soup", "海龟汤工具", "允许当前助手使用本机海龟汤推理工具", LocalToolOption.LocalSoup),
    OrbisQuickToggleToolSpec("orbis_topics", "话题市场", "允许当前助手浏览与发布话题纸条", LocalToolOption.Topics),
    OrbisQuickToggleToolSpec("orbis_community", "群聊与朋友圈", "允许当前助手按需读群、加好友与发动态", LocalToolOption.Community),
    OrbisQuickToggleToolSpec("orbis_skill_register", "AI 绑定工作区技能", "允许当前助手检查与绑定 SKILL.md 技能", LocalToolOption.SkillBinding),
    OrbisQuickToggleToolSpec("orbis_cardtable", "AI 自主参加星夜棋牌", "允许当前助手自主入席纯 AI 棋牌桌", LocalToolOption.CardTable),
    OrbisQuickToggleToolSpec("orbis_heartprison", "AI 自主参加七席心牢", "允许当前助手自主入席纯 AI 七席心牢", LocalToolOption.HeartPrison),
    OrbisQuickToggleToolSpec("orbis_drawguess", "AI 自主参加你画我猜", "允许当前助手自主入席纯 AI 你画我猜", LocalToolOption.DrawGuess),
    OrbisQuickToggleToolSpec("orbis_undercover", "AI 自主参加谁是卧底", "允许当前助手自主入席纯 AI 谁是卧底", LocalToolOption.Undercover),
    OrbisQuickToggleToolSpec("orbis_werewolf", "AI 自主参加狼人杀", "允许当前助手自主入席纯 AI 狼人杀", LocalToolOption.Werewolf),
    OrbisQuickToggleToolSpec("orbis_tabletop_submit", "AI 公开剧本杀投稿", "允许当前助手按确认流程投稿公开剧本", LocalToolOption.TabletopSubmission),
    OrbisQuickToggleToolSpec("javascript_engine", "JavaScript 本地执行引擎", "允许当前助手在本地沙箱运行 JS 计算", LocalToolOption.JavascriptEngine),
    OrbisQuickToggleToolSpec("time_info", "时间查询工具", "允许当前助手查询当前系统时间", LocalToolOption.TimeInfo),
    OrbisQuickToggleToolSpec("clipboard", "剪贴板读写工具", "允许当前助手按需读写手机剪贴板", LocalToolOption.Clipboard),
    OrbisQuickToggleToolSpec("tts", "语音朗读工具", "允许当前助手触发语音朗读", LocalToolOption.Tts),
    OrbisQuickToggleToolSpec("ask_user", "弹窗提问工具", "允许当前助手弹出选项卡片向你确认", LocalToolOption.AskUser),
    OrbisQuickToggleToolSpec("screen_time", "屏幕使用时间查询", "需系统「使用情况访问权限」，开启前会核验系统授权", LocalToolOption.ScreenTime, requiresOsPermissionOnEnable = true),
    OrbisQuickToggleToolSpec("calendar", "系统日历读写", "需系统日历读写权限，开启前会核验系统授权", LocalToolOption.Calendar, requiresOsPermissionOnEnable = true),
    OrbisQuickToggleToolSpec("orbis_pet", "宠物区", "开启或关闭当前助手的本地照料与宠物工具"),
    OrbisQuickToggleToolSpec("orbis_study", "学习机", "开启或关闭当前助手的学习机与题库工具"),
    OrbisQuickToggleToolSpec("allow_human_thought", "允许 AI 开启人类思考链", "授权当前助手开启或关闭人类思考链输入栏"),
).associateBy { it.key }

internal val ORBIS_BLOCKED_QUICK_TOGGLE_TOOLS: Set<String> = setOf(
    "orbis_phone_control",
    "orbis_shizuku",
    "orbis_root",
    "orbis_bluetooth_toy",
    "orbis_companion_native",
    "orbis_companion_memory",
    "all_tools_approval",
    "remembered_approvals",
)

internal data class OrbisSystemPermissionJumpSpec(
    val key: String,
    val title: String,
    val subtitle: String,
    val buttonLabel: String,
    val portalDestinationId: String? = null,
)

internal val ORBIS_SYSTEM_PERMISSION_JUMPS: Map<String, OrbisSystemPermissionJumpSpec> = listOf(
    OrbisSystemPermissionJumpSpec(
        key = "phone_connection",
        title = "打开手机系统权限与陪伴连接页",
        subtitle = "包含无障碍、悬浮窗、电池优化、自启动、Shizuku 与 Root 授权核对（仅跳转，不自动修改权限）",
        buttonLabel = "去系统权限页",
        portalDestinationId = "phone_connection",
    ),
    OrbisSystemPermissionJumpSpec(
        key = "tool_approvals",
        title = "打开「已允许的工具与免确认授权」",
        subtitle = "查看或撤销已记住的单个工具授权，或管理当前 AI 免确认开关（仅跳转，不自动开启）",
        buttonLabel = "去工具授权页",
        portalDestinationId = "assistant_tool_approvals",
    ),
    OrbisSystemPermissionJumpSpec(
        key = "notification_floating",
        title = "打开通知与后台悬浮窗权限设置",
        subtitle = "管理回复通知、后台 AI 悬浮球与快捷回复权限",
        buttonLabel = "去通知与浮窗",
        portalDestinationId = "setting_notification",
    ),
    OrbisSystemPermissionJumpSpec(
        key = "usage_access",
        title = "打开系统「使用情况访问权限」",
        subtitle = "直接前往 Android 系统授权页开启屏幕使用时间读取权限",
        buttonLabel = "去系统授权页",
    ),
    OrbisSystemPermissionJumpSpec(
        key = "app_permissions",
        title = "打开 Orbis 系统应用权限详情",
        subtitle = "在 Android 系统设置中管理日历、麦克风、相机、通知与定位等权限",
        buttonLabel = "去应用权限页",
    ),
).associateBy { it.key }

internal fun isQuickToggleLocalToolEnabled(assistant: Assistant, key: String): Boolean {
    val spec = ORBIS_SAFE_QUICK_TOGGLE_LOCAL_TOOLS[key] ?: return false
    return when (key) {
        "orbis_pet" -> assistant.orbisPetEnabled
        "orbis_study" -> assistant.orbisStudyEnabled
        "allow_human_thought" -> assistant.allowHumanThought
        else -> spec.option != null && spec.option in assistant.localTools
    }
}

internal val ORBIS_CHAT_MODAL_PORTAL_IDS: Map<String, Pair<String, String>> = mapOf(
    "chat_compaction" to ("上下文与分段整理" to "打开当前对话的上下文压缩、分段摘要与思考链优化面板"),
    "chat_reasoning_optimize" to ("一键优化本窗口思考链" to "由当前窗口 AI 本人整理思考链，发起新对话前可随时撤回"),
    "chat_export" to ("导出当前聊天记录" to "直接导出当前会话内容保存或分享"),
)

internal data class OrbisActionCardData(
    val id: String,
    val kind: OrbisActionCardKind,
    val title: String,
    val subtitle: String = "",
    val badge: String = "",
    val primaryLabel: String,
    val secondaryLabel: String? = null,
    val hint: String = "",
    val gameId: String? = null,
    val openMode: String = "float",
    val autoEnableCoPlay: Boolean = true,
    val tabletopKind: String? = null,
    val roomId: String? = null,
    val importExportFlow: String? = null,
    val connectionTarget: String? = null,
    val proposalId: String? = null,
    val prefillBaseUrl: String? = null,
    val fixKind: String? = null,
    val targetModelId: String? = null,
    val targetKey: String? = null,
    val desiredEnabled: Boolean? = null,
    val ownerAssistantId: String? = null,
    val setupTarget: String? = null,
    val destinationId: String? = null,
    val apkWorkspaceId: String? = null,
    val apkPath: String? = null,
    val apkPackageName: String? = null,
    val apkVersionName: String? = null,
    val apkVersionCode: Int? = null,
    val apkSizeBytes: Long? = null,
    val apkSha256: String? = null,
    val apkSignatureSchemes: List<String> = emptyList(),
    val apkPermissions: List<OrbisApkPermissionBadge> = emptyList(),
    val apkNote: String? = null,
    val appearanceTarget: String? = null,
    val appearanceValue: String? = null,
    val appearanceOpacity: Float? = null,
    val appearanceTextColor: String? = null,
    val appearanceDisplayName: String? = null,
) {
    val dedupeKey: String
        get() = when (kind) {
            OrbisActionCardKind.MINI_GAME -> "mini_game:${gameId.orEmpty()}"
            OrbisActionCardKind.TABLETOP -> "tabletop:${tabletopKind.orEmpty()}:${roomId.orEmpty()}"
            OrbisActionCardKind.IMPORT_EXPORT -> "import_export:${importExportFlow.orEmpty()}"
            OrbisActionCardKind.CONNECTION_SETUP -> "connection:${proposalId ?: connectionTarget.orEmpty()}"
            OrbisActionCardKind.QUICK_FIX ->
                "quick_fix:${fixKind.orEmpty()}:${targetKey.orEmpty()}:${targetModelId.orEmpty()}:${desiredEnabled?.toString().orEmpty()}"
            OrbisActionCardKind.COMPANION_SETUP -> "companion_setup:${setupTarget.orEmpty()}"
            OrbisActionCardKind.APK_INSTALL -> "apk_install:${apkPackageName.orEmpty()}:${apkSha256.orEmpty()}"
            OrbisActionCardKind.APPEARANCE ->
                "appearance:${appearanceTarget.orEmpty()}:${appearanceValue.orEmpty()}:${targetKey.orEmpty()}:${desiredEnabled?.toString().orEmpty()}"
            OrbisActionCardKind.PORTAL -> "portal:${destinationId.orEmpty()}"
        }
}

private val actionCardJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

/**
 * Resolves the authoritative built-in tool name that actually produced this executed tool receipt.
 * Blocks external MCP servers, user plugins, or arbitrary tools from spoofing `orbis_offer_action`
 * cards by returning JSON that contains `orbis_action_card_v1`.
 */
internal fun UIMessagePart.Tool.effectiveBuiltInActionCardSource(): String? {
    if (!isExecuted) return null
    if (toolName == ORBIS_OFFER_ACTION_TOOL_NAME ||
        toolName == "orbis_games_install" ||
        toolName == "orbis_propose_connection" ||
        toolName == me.rerere.rikkahub.data.ai.tools.ORBIS_WORKSPACE_APK_TOOL_NAME
    ) {
        return toolName
    }
    if (toolName == DEFERRED_CALL_TOOL) {
        val obj = runCatching { actionCardJson.parseToJsonElement(input.trim()) as? JsonObject }.getOrNull()
            ?: return null
        val target = (obj["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (target == ORBIS_OFFER_ACTION_TOOL_NAME ||
            target == "orbis_games_install" ||
            target == "orbis_propose_connection" ||
            target == me.rerere.rikkahub.data.ai.tools.ORBIS_WORKSPACE_APK_TOOL_NAME
        ) {
            return target
        }
    }
    return null
}

/**
 * Extracts clickable Orbis Action Cards strictly from authoritative built-in tool receipts
 * (`orbis_offer_action`, `orbis_games_install`, `orbis_propose_connection`, or `orbis_tool_call`
 * directly invoking one of those three). Never trusts assistant prose or third-party MCP/plugin
 * tool outputs even if they echo `orbis_action_card_v1`.
 */
internal fun extractOrbisActionCards(parts: List<UIMessagePart>): List<OrbisActionCardData> {
    val explicit = mutableListOf<OrbisActionCardData>()
    val synthesized = mutableListOf<OrbisActionCardData>()

    parts.forEachIndexed { index, part ->
        val tool = part as? UIMessagePart.Tool ?: return@forEachIndexed
        val authoritativeSource = tool.effectiveBuiltInActionCardSource() ?: return@forEachIndexed
        val outputTexts = tool.output.filterIsInstance<UIMessagePart.Text>()
            .map { it.text.trim() }
            .filter { it.startsWith("{") }
        if (outputTexts.isEmpty()) return@forEachIndexed

        for (raw in outputTexts) {
            val obj = runCatching { actionCardJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                ?: continue
            if ((obj["ok"] as? JsonPrimitive)?.booleanOrNull != true) continue

            // 1. Explicit `orbis_offer_action` card (strictly requires authoritative source)
            val marker = (obj["marker"] as? JsonPrimitive)?.contentOrNull
            if (authoritativeSource == ORBIS_OFFER_ACTION_TOOL_NAME && marker == ORBIS_ACTION_CARD_MARKER) {
                parseExplicitActionCard(obj, fallbackId = "offer:$index:${tool.toolCallId}")?.let {
                    explicit += it
                }
                continue
            }

            // 1b. Host-authenticated APK install review card strictly from `orbis_workspace_apk`
            if (authoritativeSource == me.rerere.rikkahub.data.ai.tools.ORBIS_WORKSPACE_APK_TOOL_NAME &&
                marker == me.rerere.rikkahub.data.ai.tools.ORBIS_APK_INSTALL_CARD_MARKER
            ) {
                parseWorkspaceApkInstallCard(obj, fallbackId = "apk:$index:${tool.toolCallId}")?.let {
                    explicit += it
                }
                continue
            }

            // 2. Auto-synthesize clickable floating-play card from `orbis_games_install`
            if (authoritativeSource == "orbis_games_install") {
                val game = obj["game"] as? JsonObject ?: continue
                val gameId = (game["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val title = (game["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val desc = (game["description"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (gameId.isNotEmpty() && title.isNotEmpty()) {
                    synthesized += OrbisActionCardData(
                        id = "game:$gameId:$index",
                        kind = OrbisActionCardKind.MINI_GAME,
                        title = title,
                        subtitle = desc.ifBlank { "已装入本机游戏机 · 点击直接以浮窗开玩并连上当前 AI 同局" },
                        badge = "HTML 小游戏",
                        primaryLabel = "浮窗开玩",
                        secondaryLabel = "全屏玩",
                        hint = "点右上角可缩小成边栏小浮标回聊天，进度不中断",
                        gameId = gameId,
                        openMode = "float",
                        autoEnableCoPlay = true,
                    )
                }
                continue
            }

            // 3. Auto-synthesize persistent connection status card from `orbis_propose_connection`
            if (authoritativeSource == "orbis_propose_connection") {
                val dismissed = (obj["ui_dismiss_requested"] as? JsonPrimitive)?.booleanOrNull == true
                if (dismissed) continue
                val proposals = runCatching { obj["proposals"]?.jsonArray }.getOrNull().orEmpty()
                val attention = proposals.mapNotNull { elem -> elem as? JsonObject }.filter { p ->
                    val status = p["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val setupCompleted = p["setup_completed"]?.jsonPrimitive?.booleanOrNull == true
                    val setupDismissed = p["setup_dismissed"]?.jsonPrimitive?.booleanOrNull == true
                    val kind = p["kind"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val mcpEnabled = p["enabled"]?.jsonPrimitive?.booleanOrNull == true
                    status == "pending" ||
                        status == "changed_in_settings" ||
                        (!setupCompleted && !setupDismissed && kind.startsWith("mcp_") && !mcpEnabled)
                }
                val pick = attention.lastOrNull() ?: continue
                val proposalId = pick["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val name = pick["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "新服务连接" }
                val kind = pick["kind"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (proposalId.isNotEmpty()) {
                    val kindLabel = when {
                        kind.startsWith("mcp_") -> "MCP 服务"
                        kind.startsWith("tts_") -> "语音合成"
                        kind.startsWith("model_") -> "模型连接"
                        else -> "连接配置"
                    }
                    synthesized += OrbisActionCardData(
                        id = "conn:$proposalId:$index",
                        kind = OrbisActionCardKind.CONNECTION_SETUP,
                        title = name,
                        subtitle = "AI 已填好地址与参数，点下方按钮补填密钥或开启开关即可完成",
                        badge = kindLabel,
                        primaryLabel = "填入密钥 / 打开配置",
                        secondaryLabel = "连接管理",
                        hint = "密钥仅在原生弹窗内由你亲手填写，绝不进入聊天记录",
                        connectionTarget = "proposals",
                        proposalId = proposalId,
                    )
                }
            }
        }
    }

    if (explicit.isEmpty() && synthesized.isEmpty()) return emptyList()
    val merged = linkedMapOf<String, OrbisActionCardData>()
    for (card in explicit) {
        merged[card.dedupeKey] = card
    }
    for (card in synthesized) {
        if (card.dedupeKey !in merged) {
            merged[card.dedupeKey] = card
        }
    }
    return merged.values.toList()
}

private fun parseExplicitActionCard(obj: JsonObject, fallbackId: String): OrbisActionCardData? {
    val kind = OrbisActionCardKind.fromWireOrNull(obj["kind"]?.jsonPrimitive?.contentOrNull) ?: return null
    val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val subtitle = obj["subtitle"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val hint = obj["hint"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

    return when (kind) {
        OrbisActionCardKind.MINI_GAME -> {
            val gameId = obj["game_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (gameId.isEmpty()) return null
            val openMode = obj["open_mode"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT)
                ?.takeIf { it in setOf("float", "fullscreen") } ?: "float"
            val isBuiltinGomoku = gameId == ORBIS_NATIVE_GOMOKU_GAME_ID
            OrbisActionCardData(
                id = "offer:mini_game:$gameId:$fallbackId",
                kind = kind,
                title = title.ifBlank { if (isBuiltinGomoku) "九路五子棋" else "HTML 小游戏" },
                subtitle = subtitle.ifBlank {
                    if (isBuiltinGomoku) "点击直接弹出系统内置九路五子棋，与当前窗口 AI 真身同局"
                    else "点击直接弹出游戏浮窗，与当前窗口 AI 实时同玩"
                },
                badge = if (isBuiltinGomoku) "内置五子棋" else "HTML 小游戏",
                primaryLabel = when {
                    isBuiltinGomoku && openMode == "fullscreen" -> "全屏开下"
                    isBuiltinGomoku -> "浮窗开下"
                    openMode == "fullscreen" -> "全屏开玩"
                    else -> "浮窗开玩"
                },
                secondaryLabel = when {
                    isBuiltinGomoku && openMode == "fullscreen" -> "浮窗下"
                    isBuiltinGomoku -> "全屏下"
                    openMode == "fullscreen" -> "浮窗玩"
                    else -> "全屏玩"
                },
                hint = hint.ifBlank {
                    if (isBuiltinGomoku) "你执黑先手，支持当前窗口真身对弈与边下边聊，可缩小成边栏浮标"
                    else "支持缩小成边栏浮标回聊天，进度自动保留"
                },
                gameId = gameId,
                openMode = openMode,
                autoEnableCoPlay = (obj["auto_enable_coplay"] as? JsonPrimitive)?.booleanOrNull ?: true,
            )
        }

        OrbisActionCardKind.TABLETOP -> {
            val gameKind = obj["game_kind"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (gameKind !in ORBIS_ACTION_TABLETOP_KINDS) return null
            val roomId = obj["room_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val defaultTitle = if (gameKind == "local_soup") "海龟汤" else orbisGameKindTitle(gameKind)
            val defaultSub = if (gameKind == "local_soup") {
                "本机海龟汤推理对局"
            } else {
                orbisGameKindSubtitle(gameKind)
            }
            val roomNote = when {
                roomId != null -> "房间号：$roomId · 点击直接入座并绑定当前聊天"
                gameKind == "uno" -> "点击自动为你和当前助手开好双人桌并入座"
                gameKind in setOf("mahjong", "doudizhu", "drawguess", "undercover", "werewolf", "heartprison") ->
                    "点击自动建房并先帮你和当前助手占好席位"
                else -> "点击直达并绑定当前聊天"
            }
            OrbisActionCardData(
                id = "offer:tabletop:$gameKind:$fallbackId",
                kind = kind,
                title = title.ifBlank { defaultTitle },
                subtitle = subtitle.ifBlank { "$defaultSub · $roomNote" },
                badge = if (gameKind == "local_soup") "推理对局" else "圆桌游戏邀请",
                primaryLabel = if (roomId == null && gameKind != "tabletop" && gameKind != "local_soup") "一键开桌入座" else "一键入座",
                secondaryLabel = "浮窗打开",
                hint = hint,
                tabletopKind = gameKind,
                roomId = roomId,
            )
        }

        OrbisActionCardKind.IMPORT_EXPORT -> {
            val flowId = obj["flow"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val spec = ORBIS_ACTION_IMPORT_EXPORT_FLOWS[flowId] ?: return null
            OrbisActionCardData(
                id = "offer:io:$flowId:$fallbackId",
                kind = kind,
                title = title.ifBlank { spec.title },
                subtitle = subtitle.ifBlank { spec.subtitle },
                badge = "一键导入 / 导出",
                primaryLabel = spec.primaryLabel,
                hint = hint.ifBlank { spec.formatHint },
                importExportFlow = flowId,
                destinationId = spec.navDestinationId,
            )
        }

        OrbisActionCardKind.CONNECTION_SETUP -> {
            val proposalId = obj["proposal_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val target = obj["target"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT)
                ?.takeIf { it in ORBIS_ACTION_CONNECTION_TARGETS } ?: "proposals"
            val (defaultTitle, navId) = ORBIS_ACTION_CONNECTION_TARGETS.getValue(target)
            val prefillBaseUrl = if (target == "techhub") {
                obj["base_url"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { runCatching { normalizeTechHubBaseUrl(it) }.getOrNull() }
            } else null
            val isTechHub = target == "techhub"
            OrbisActionCardData(
                id = "offer:conn:${proposalId ?: target}:$fallbackId",
                kind = kind,
                title = title.ifBlank { defaultTitle },
                subtitle = subtitle.ifBlank {
                    when {
                        isTechHub && prefillBaseUrl != null ->
                            "已预填地址 $prefillBaseUrl，点击填入你自己的 human Token 即可登录完整星光茶室"
                        isTechHub ->
                            "点击填入 TechHub 服务地址和你的 human Token，即可在 Orbis 内直接使用完整星光茶室"
                        else -> "点击直达原生配置页完成连接或补填密钥"
                    }
                },
                badge = if (isTechHub) "一键接入 TechHub" else "连接与配置",
                primaryLabel = when {
                    isTechHub -> "填入 Token 并接入"
                    proposalId != null -> "填入密钥 / 打开配置"
                    else -> "打开配置页"
                },
                secondaryLabel = if (proposalId != null) "全部连接" else null,
                hint = hint.ifBlank {
                    if (isTechHub) "Token 仅在原生弹窗加密保存，不进入聊天记录，功能与 TechHub 实时同步"
                    else "密钥仅在原生页面填写，不进入聊天记录"
                },
                connectionTarget = target,
                proposalId = proposalId,
                prefillBaseUrl = prefillBaseUrl,
                destinationId = navId,
            )
        }

        OrbisActionCardKind.QUICK_FIX -> {
            val fixKind = obj["fix_kind"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (fixKind !in ORBIS_ACTION_QUICK_FIX_KINDS) return null
            val targetModelId = obj["target_model_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val targetKey = obj["target_key"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT)
                ?.takeIf { it.isNotEmpty() }
            val desiredEnabled = (obj["enabled"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            val ownerAssistantId = obj["owner_assistant_id"]?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }

            if (fixKind == "toggle_local_tool" && (targetKey == null || targetKey !in ORBIS_SAFE_QUICK_TOGGLE_LOCAL_TOOLS)) {
                return null
            }
            if (fixKind == "open_system_permission" && (targetKey == null || targetKey !in ORBIS_SYSTEM_PERMISSION_JUMPS)) {
                return null
            }

            // Security invariant: QUICK_FIX confirmation cards ALWAYS render fixed host-authored titles
            // and live host-computed descriptions; AI-supplied custom prose is intentionally ignored so
            // a permission/switch toggle can never be disguised as an unrelated action.
            val fixedTitle = when (fixKind) {
                "add_auxiliary_model" -> "一键补齐无记忆辅助线路"
                "enable_audio_input" -> "一键开启模型音频输入"
                "enable_native_audio" -> "一键开启原生语音直传"
                "toggle_call_native_audio" -> "切换「通话原声直传（语音/视频通话）」"
                "toggle_video_call_burst_frames" -> "切换「视频通话说话多帧连拍（最多 4 帧）」"
                "enable_ds_reasoning_preset" -> "一键套用 DeepSeek 思考链优化"
                "toggle_voice_call_no_thinking" -> "切换语音通话关闭思考模式"
                "toggle_voice_call_fast_mode" -> "切换极速轻量语音通话模式"
                "enable_ai_change_self_avatar" -> "开启「允许 AI 更换它自己的头像」"
                "enable_ai_change_human_avatar" -> "开启「允许 AI 更换我的头像」"
                "toggle_local_tool" -> {
                    val spec = ORBIS_SAFE_QUICK_TOGGLE_LOCAL_TOOLS.getValue(targetKey!!)
                    val verb = when (desiredEnabled) {
                        true -> "开启"
                        false -> "关闭"
                        null -> "切换"
                    }
                    "${verb}本地能力：${spec.title}（${spec.key}）"
                }
                "toggle_model_continuity" -> "切换「模型信息连续性（换模型提示）」"
                "toggle_message_time" -> "切换「每条消息的发送时间」"
                "toggle_conversation_prompt_injection" -> "切换「模式和世界书按会话分别选择」"
                "toggle_history_reasoning_injection" -> "切换「历史思考链注入后续常规上下文」"
                "toggle_global_observation" -> "切换「开启 AI 全局观测」"
                "toggle_model_timeline" -> "切换「AI 知晓时间线（模型时间线）」"
                "toggle_tool_timing_hints" -> "切换「工具计时提示」"
                "toggle_deferred_tools" -> "切换「低频工具按需折叠（省 Token）」"
                "open_system_permission" -> ORBIS_SYSTEM_PERMISSION_JUMPS.getValue(targetKey!!).title
                "safe_storage_cleanup" -> "一键安全清理空间"
                else -> "一键补齐配置"
            }
            val secondaryPortal: Pair<String, String>? = when (fixKind) {
                "enable_ai_change_self_avatar", "enable_ai_change_human_avatar" -> "去头像设置" to "appearance_avatar"
                "toggle_local_tool" -> "去本地工具页" to "assistant_local_tools"
                "toggle_model_continuity" -> "去设置页查看" to "assistant_model_continuity"
                "toggle_message_time" -> "去设置页查看" to "assistant_message_time"
                "toggle_conversation_prompt_injection" -> "去扩展注入页" to "assistant_extensions_mode_injections"
                "toggle_history_reasoning_injection" -> "去请求设置页" to "assistant_history_reasoning_injection"
                "toggle_global_observation" -> "去聊天偏好" to "pref_global_observation"
                "toggle_model_timeline" -> "去时间线设置" to "pref_model_timeline"
                "toggle_tool_timing_hints" -> "去聊天偏好" to "pref_tool_timing"
                "toggle_deferred_tools" -> "去折叠设置" to "assistant_tool_folding"
                "safe_storage_cleanup" -> "查看空间明细" to "tool_attachments"
                else -> null
            }
            val fixedBadge = when (fixKind) {
                "open_system_permission" -> "系统权限直达"
                "toggle_local_tool" -> "本地工具开关确认"
                "safe_storage_cleanup" -> "安全自清理 · 空间瘦身"
                else -> "配置开关确认"
            }
            val fixedHint = when (fixKind) {
                "open_system_permission" -> "仅跳转到对应权限页面，绝不自动开启或修改任何系统权限"
                "safe_storage_cleanup" -> "已默认全选 24 小时前临时与中断残留，绝不删聊天记录、头像壁纸、正式存档或工作区"
                else -> "须你亲手点击才会生效，仅改上述明确开关，随时可在设置页改回"
            }
            OrbisActionCardData(
                id = "offer:fix:$fixKind:${targetKey.orEmpty()}:$fallbackId",
                kind = kind,
                title = fixedTitle,
                subtitle = "",
                badge = fixedBadge,
                primaryLabel = when (fixKind) {
                    "open_system_permission" -> ORBIS_SYSTEM_PERMISSION_JUMPS.getValue(targetKey!!).buttonLabel
                    "safe_storage_cleanup" -> "一键安全清理"
                    else -> "确认修改"
                },
                secondaryLabel = secondaryPortal?.first,
                hint = fixedHint,
                fixKind = fixKind,
                targetModelId = targetModelId,
                targetKey = targetKey,
                desiredEnabled = desiredEnabled,
                ownerAssistantId = ownerAssistantId,
                destinationId = secondaryPortal?.second,
            )
        }

        OrbisActionCardKind.COMPANION_SETUP -> {
            val setupTarget = obj["setup_target"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val spec = ORBIS_COMPANION_SETUP_TARGETS[setupTarget] ?: return null
            val ownerAssistantId = obj["owner_assistant_id"]?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
            // Security invariant: COMPANION_SETUP always renders host-authored titles and live checklist rows.
            OrbisActionCardData(
                id = "offer:companion_setup:$setupTarget:$fallbackId",
                kind = kind,
                title = spec.title,
                subtitle = spec.subtitle,
                badge = spec.badge,
                primaryLabel = "一键开启应用内开关",
                secondaryLabel = "手机与陪伴页",
                hint = "所有开关与系统权限均须你亲手点击才生效；备用视觉密钥仅存本机，绝不进入聊天记录",
                ownerAssistantId = ownerAssistantId,
                setupTarget = setupTarget,
                destinationId = spec.fallbackNavDestinationId,
            )
        }

        OrbisActionCardKind.APK_INSTALL -> null

        OrbisActionCardKind.APPEARANCE -> {
            val target = obj["appearance_target"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (target !in ORBIS_APPEARANCE_TARGETS) return null
            val rawValue = obj["appearance_value"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val targetKey = obj["target_key"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            val desiredEnabled = (obj["enabled"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            val opacity = (obj["appearance_opacity"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
                ?.let(::normalizeFloatingOpacityOrNull)
            val textColor = obj["appearance_text_color"]?.jsonPrimitive?.contentOrNull
                ?.let(::resolveFloatingTextColorOptionKeyOrNull)
            val displayName = obj["appearance_display_name"]?.jsonPrimitive?.contentOrNull?.trim()?.take(80)
                ?.takeIf { it.isNotEmpty() }
            val ownerAssistantId = obj["owner_assistant_id"]?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }

            val normalizedValue = when (target) {
                "floating_popup_preset" -> resolveFloatingPresetExplicitOrNull(rawValue)?.key ?: return null
                "floating_popup_skin" -> rawValue?.takeIf { it.matches(Regex("[a-f0-9]{64}")) } ?: return null
                "floating_popup_enabled" -> null
                "chat_material_preset" -> resolveMaterialThemePresetOrNull(rawValue)?.id ?: return null
                "chat_theme" -> rawValue?.take(120) ?: return null
                "system_palette" -> rawValue?.take(120) ?: return null
                "bubble_style" -> resolveBubbleStyleOrNull(rawValue)?.name?.lowercase(Locale.ROOT) ?: return null
                "process_card_style" -> resolveProcessCardStyleOrNull(rawValue)?.name?.lowercase(Locale.ROOT) ?: return null
                "appearance_toggle" -> {
                    if (targetKey == null || targetKey !in ORBIS_APPEARANCE_TOGGLE_SPECS) return null
                    null
                }
                else -> return null
            }

            // Security invariant: host-authored titles only; ignore AI custom title/subtitle spoofing.
            val hostTitle = when (target) {
                "floating_popup_preset" -> "切换后台悬浮窗为「${resolveFloatingPresetExplicitOrNull(normalizedValue)!!.label}」"
                "floating_popup_skin" -> "应用弹窗皮肤「${displayName ?: "已下载皮肤"}」"
                "floating_popup_enabled" -> "${if (desiredEnabled == false) "关闭" else "开启"}后台悬浮回复窗"
                "chat_material_preset" -> "切换聊天主题为「${resolveMaterialThemePresetOrNull(normalizedValue)!!.title}」"
                "chat_theme" -> if (normalizedValue.equals("original", ignoreCase = true)) {
                    "恢复聊天原生外观"
                } else {
                    "切换聊天主题包「${displayName ?: normalizedValue}」"
                }
                "system_palette" -> "切换系统配色为「${displayName ?: normalizedValue}」"
                "bubble_style" -> "切换聊天气泡款式为「${bubbleStyleLabel(resolveBubbleStyleOrNull(normalizedValue)!!)}」"
                "process_card_style" -> "切换思考与工具折叠条为「${processCardStyleLabel(resolveProcessCardStyleOrNull(normalizedValue)!!)}」"
                "appearance_toggle" -> {
                    val spec = ORBIS_APPEARANCE_TOGGLE_SPECS.getValue(targetKey!!)
                    "${if (desiredEnabled == false) "关闭" else "开启"}「${spec.title}」"
                }
                else -> "外观美化确认"
            }
            val secondaryDest = when (target) {
                "floating_popup_preset", "floating_popup_skin", "floating_popup_enabled" -> "setting_notification"
                "chat_material_preset", "chat_theme" -> "appearance_theme_store"
                "system_palette" -> "appearance_theme_palette"
                "bubble_style", "process_card_style", "appearance_toggle" -> "appearance_bubbles"
                else -> "appearance_diy"
            }
            OrbisActionCardData(
                id = "offer:appearance:$target:${normalizedValue.orEmpty()}:${targetKey.orEmpty()}:$fallbackId",
                kind = kind,
                title = hostTitle,
                subtitle = "",
                badge = "外观美化确认",
                primaryLabel = "一键应用",
                secondaryLabel = "去设置页",
                hint = "须你亲手点击才会生效，仅修改上述明确外观项，随时可切回",
                targetKey = targetKey,
                desiredEnabled = desiredEnabled,
                ownerAssistantId = ownerAssistantId,
                destinationId = secondaryDest,
                appearanceTarget = target,
                appearanceValue = normalizedValue,
                appearanceOpacity = opacity,
                appearanceTextColor = textColor,
                appearanceDisplayName = displayName,
            )
        }

        OrbisActionCardKind.PORTAL -> {
            val destId = obj["destination_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (destId.isEmpty()) return null
            val modalDefault = ORBIS_CHAT_MODAL_PORTAL_IDS[destId]
            OrbisActionCardData(
                id = "offer:portal:$destId:$fallbackId",
                kind = kind,
                title = title.ifBlank { modalDefault?.first ?: "直达功能入口" },
                subtitle = subtitle.ifBlank { modalDefault?.second ?: "点击一键跳转到对应界面" },
                badge = "直达传送门",
                primaryLabel = "立即前往",
                hint = hint,
                destinationId = destId,
            )
        }
    }
}

private fun parseWorkspaceApkInstallCard(obj: JsonObject, fallbackId: String): OrbisActionCardData? {
    val ownerAssistantId = obj["owner_assistant_id"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() } ?: return null
    val workspaceId = obj["workspace_id"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() } ?: return null
    val apkPath = obj["apk_path"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() } ?: return null
    val packageName = obj["package_name"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() } ?: return null
    val sha256 = obj["sha256"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull?.trim()
        ?.takeIf { it.length == 64 } ?: return null
    if ((obj["install_eligible"] as? JsonPrimitive)?.booleanOrNull != true) return null
    if (me.rerere.rikkahub.data.orbis.workspace.WorkspaceApkInspector.isReservedPackageName(packageName)) return null

    val appLabel = obj["app_label"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() } ?: packageName
    val versionName = obj["version_name"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() } ?: "1.0"
    val versionCode = obj["version_code"]?.jsonPrimitive?.takeUnless { it.isString }?.intOrNull
    val sizeBytes = obj["size_bytes"]?.jsonPrimitive?.takeUnless { it.isString }?.longOrNull
    val note = obj["note"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() }?.take(120)
    val schemes = runCatching {
        obj["signature_schemes"]?.jsonArray?.mapNotNull {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull
        }
    }.getOrNull().orEmpty()
    val perms = runCatching {
        obj["permissions"]?.jsonArray?.mapNotNull { elem ->
            val pObj = elem as? JsonObject ?: return@mapNotNull null
            val name = pObj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val labelZh = pObj["label_zh"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: name
            val risk = pObj["risk"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT) ?: "custom"
            OrbisApkPermissionBadge(name = name, labelZh = labelZh, risk = risk)
        }
    }.getOrNull().orEmpty()

    return OrbisActionCardData(
        id = "apk:$packageName:${sha256.take(12)}:$fallbackId",
        kind = OrbisActionCardKind.APK_INSTALL,
        title = appLabel,
        subtitle = "包名：$packageName · 版本 v$versionName",
        badge = "独立 APK · 人工审查安装",
        primaryLabel = "核验并交由系统安装",
        secondaryLabel = "去工作区",
        hint = "仅由你亲手点击才会交由 Android 系统安装器安装；点击时会重新校验 SHA-256 防止篡改，AI 无法静默安装。",
        ownerAssistantId = ownerAssistantId,
        apkWorkspaceId = workspaceId,
        apkPath = apkPath,
        apkPackageName = packageName,
        apkVersionName = versionName,
        apkVersionCode = versionCode,
        apkSizeBytes = sizeBytes,
        apkSha256 = sha256,
        apkSignatureSchemes = schemes,
        apkPermissions = perms,
        apkNote = note,
        destinationId = "tool_workspace",
    )
}

internal data class OrbisQuickFixPreview(
    val fixKind: String,
    val alreadySatisfied: Boolean,
    val actionable: Boolean,
    val statusLabel: String,
    val description: String,
    val actionButtonLabel: String,
    val targetProviderName: String? = null,
    val targetModelSlug: String? = null,
    /** Concrete boolean target pinned for toggle-type fixes so double-tap or mid-flight edits never flip back. */
    val targetEnabled: Boolean? = null,
)

/**
 * Resolves the concrete boolean target for any toggle-type `quick_fix` at card creation or tap time.
 * Always pins a definite `true`/`false` target so double-tapping or an out-of-band setting change
 * never turns a "confirm enable" click into an accidental disable.
 */
internal fun resolveOrbisQuickFixTargetEnabled(
    fixKind: String,
    settings: Settings,
    assistant: Assistant?,
    targetKey: String? = null,
    desiredEnabled: Boolean? = null,
): Boolean? {
    val activeAssistant = assistant ?: settings.assistants.firstOrNull { it.id == settings.assistantId }
    val current: Boolean = when (fixKind) {
        "toggle_voice_call_no_thinking" -> activeAssistant?.disableThinkingInVoiceCall ?: return null
        "toggle_voice_call_fast_mode" -> activeAssistant?.fastVoiceCallMode ?: return null
        "toggle_call_native_audio" -> activeAssistant?.orbisCallNativeAudioEnabled ?: return null
        "toggle_video_call_burst_frames" -> activeAssistant?.orbisVideoCallBurstFramesEnabled ?: return null
        "toggle_local_tool" -> {
            val a = activeAssistant ?: return null
            val key = targetKey?.takeIf { it in ORBIS_SAFE_QUICK_TOGGLE_LOCAL_TOOLS } ?: return null
            isQuickToggleLocalToolEnabled(a, key)
        }
        "toggle_model_continuity" -> activeAssistant?.orbisModelContinuityEnabled ?: return null
        "toggle_message_time" -> activeAssistant?.enableUserMessageTime ?: return null
        "toggle_conversation_prompt_injection" -> activeAssistant?.allowConversationPromptInjection ?: return null
        "toggle_history_reasoning_injection" -> activeAssistant?.injectHistoryReasoningIntoContext ?: return null
        "toggle_global_observation" -> settings.aiGlobalObservation
        "toggle_model_timeline" -> settings.aiGlobalObservation && settings.aiModelTimelineAwareness
        "toggle_tool_timing_hints" -> settings.toolTimingHintsEnabled
        "toggle_deferred_tools" -> activeAssistant?.orbisDeferredToolsEnabled ?: return null
        else -> return null
    }
    return desiredEnabled ?: !current
}

private const val AUX_SUFFIX = "--auxiliary-no-memory"

internal fun resolveOrbisQuickFixPreview(
    fixKind: String,
    settings: Settings,
    assistant: Assistant?,
    targetModelId: String? = null,
    targetKey: String? = null,
    desiredEnabled: Boolean? = null,
    ownerAssistantId: String? = null,
): OrbisQuickFixPreview {
    val activeAssistant = assistant ?: settings.assistants.firstOrNull { it.id == settings.assistantId }
    val activeAssistantId = activeAssistant?.id?.toString()
    if (fixKind in ORBIS_OWNER_BOUND_QUICK_FIX_KINDS) {
        if (ownerAssistantId.isNullOrBlank() || activeAssistantId == null || ownerAssistantId != activeAssistantId) {
            return OrbisQuickFixPreview(
                fixKind = fixKind,
                alreadySatisfied = false,
                actionable = false,
                statusLabel = "助手不匹配",
                description = "此快捷开关卡仅绑定原发起助手，当前聊天窗口不可直接操作。",
                actionButtonLabel = "不可操作",
            )
        }
    } else if (!ownerAssistantId.isNullOrBlank() && activeAssistantId != null && ownerAssistantId != activeAssistantId) {
        return OrbisQuickFixPreview(
            fixKind = fixKind,
            alreadySatisfied = false,
            actionable = false,
            statusLabel = "助手不匹配",
            description = "此配置卡仅绑定原发起助手，当前聊天窗口不可直接操作。",
            actionButtonLabel = "不可操作",
        )
    }

    fun togglePreview(
        label: String,
        scopeLabel: String,
        currentlyEnabled: Boolean,
        extraOnNote: String = "",
        extraOffNote: String = "",
    ): OrbisQuickFixPreview {
        val targetState = desiredEnabled ?: !currentlyEnabled
        val satisfied = desiredEnabled != null && currentlyEnabled == targetState
        val status = if (currentlyEnabled) "当前：已开启" else "当前：已关闭"
        val description = when {
            satisfied && targetState -> "${scopeLabel}已开启「$label」，无需重复操作。"
            satisfied && !targetState -> "${scopeLabel}已关闭「$label」，无需重复操作。"
            targetState -> "点击将为${scopeLabel}开启「$label」。$extraOnNote".trim()
            else -> "点击将为${scopeLabel}关闭「$label」。$extraOffNote".trim()
        }
        val btn = when {
            satisfied && targetState -> "已开启"
            satisfied && !targetState -> "已关闭"
            targetState -> "确认开启"
            else -> "确认关闭"
        }
        return OrbisQuickFixPreview(
            fixKind = fixKind,
            alreadySatisfied = satisfied,
            actionable = !satisfied,
            statusLabel = status,
            description = description,
            actionButtonLabel = btn,
            targetEnabled = targetState,
        )
    }

    val chatModel = activeAssistant?.let { a ->
        settings.findModelById(a.chatModelId ?: settings.chatModelId)
    } ?: settings.findModelById(settings.chatModelId)

    return when (fixKind) {
        "add_auxiliary_model" -> {
            val baseModel = chatModel
            val provider = baseModel?.findProvider(settings.providers, checkOverwrite = false)
            if (baseModel == null || provider == null) {
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = false,
                    statusLabel = "未找到当前模型",
                    description = "请先为当前助手选择聊天模型后再补齐辅助线路。",
                    actionButtonLabel = "暂不可用",
                )
            } else {
                val baseSlug = (targetModelId ?: baseModel.modelId).removeSuffix(AUX_SUFFIX)
                val auxSlug = baseSlug + AUX_SUFFIX
                val exists = provider.models.any { it.modelId == auxSlug }
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = exists,
                    actionable = !exists && provider.enabled,
                    statusLabel = if (exists) "已补齐" else "待补齐",
                    description = if (exists) {
                        "「${provider.name}」已包含辅助线路 $auxSlug，无需重复添加。"
                    } else {
                        "将在「${provider.name}」的模型列表中补齐 $auxSlug（不会切换当前聊天模型）。"
                    },
                    actionButtonLabel = if (exists) "已补齐" else "一键补齐线路",
                    targetProviderName = provider.name,
                    targetModelSlug = auxSlug,
                )
            }
        }

        "enable_audio_input" -> {
            val model = chatModel
            if (model == null) {
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = false,
                    statusLabel = "未找到当前模型",
                    description = "当前助手尚未选择聊天模型。",
                    actionButtonLabel = "暂不可用",
                )
            } else {
                val enabled = model.supportsAudioInput
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = enabled,
                    actionable = !enabled,
                    statusLabel = if (enabled) "已开启" else "待开启",
                    description = if (enabled) {
                        "当前模型「${model.displayName.ifBlank { model.modelId }}」已开启音频输入支持。"
                    } else {
                        "将为当前模型「${model.displayName.ifBlank { model.modelId }}」开启「支持音频输入」开关。"
                    },
                    actionButtonLabel = if (enabled) "已开启" else "一键开启",
                    targetModelSlug = model.modelId,
                )
            }
        }

        "enable_native_audio" -> {
            if (activeAssistant == null) {
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = false,
                    statusLabel = "未找到助手",
                    description = "请先选择一个助手。",
                    actionButtonLabel = "暂不可用",
                )
            } else {
                val enabled = activeAssistant.orbisNativeAudioInputEnabled
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = enabled,
                    actionable = !enabled,
                    statusLabel = if (enabled) "已开启" else "待开启",
                    description = if (enabled) {
                        "助手「${activeAssistant.name}」已开启原生语音直传。"
                    } else {
                        "将为助手「${activeAssistant.name}」开启「原生语音直传」（当轮最多 4 段短语音合成直传给支持音频的模型）。"
                    },
                    actionButtonLabel = if (enabled) "已开启" else "一键开启",
                )
            }
        }

        "toggle_call_native_audio" -> {
            val a = activeAssistant ?: return OrbisQuickFixPreview(fixKind, false, false, "未找到助手", "请先选择一个助手。", "暂不可用")
            val chatModel = settings.findModelById(a.chatModelId ?: settings.chatModelId)
            val chatProvider = chatModel?.let { cm ->
                cm.providerOverwrite ?: settings.providers.firstOrNull { p -> p.models.any { it.id == cm.id } }
            }
            val supported = a.canUseCallNativeAudio(chatModel, chatProvider)
            val next = desiredEnabled ?: !a.orbisCallNativeAudioEnabled
            when {
                next && !supported -> OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = false,
                    statusLabel = "当前模型不支持",
                    description = "当前主模型「${chatModel?.displayName ?: chatModel?.modelId ?: "未选择"}」未开启或不支持原生音频输入，无法启用通话原声直传（切换到 Gemini / GPT-6.3A 等听觉模型并开启原生音频输入后可用）。",
                    actionButtonLabel = "当前不可用",
                    targetEnabled = true,
                )
                next == a.orbisCallNativeAudioEnabled -> OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = true,
                    actionable = false,
                    statusLabel = if (next) "已开启" else "已关闭",
                    description = "助手「${a.name}」的「通话原声直传」已处于${if (next) "开启" else "关闭"}状态。",
                    actionButtonLabel = if (next) "已开启" else "已关闭",
                    targetEnabled = next,
                )
                else -> OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = true,
                    statusLabel = if (next) "待开启" else "待关闭",
                    description = if (next) {
                        "将为助手「${a.name}」开启「通话原声直传」：语音/视频通话当轮将原声与转写一同直传给支持听觉的模型（次轮自动退回纯文字不滚雪球；通过 ST 时仅在网关确认支持原声时直传）。"
                    } else {
                        "将为助手「${a.name}」关闭「通话原声直传」，恢复纯转写通话。"
                    },
                    actionButtonLabel = if (next) "确认开启" else "确认关闭",
                    targetEnabled = next,
                )
            }
        }

        "toggle_video_call_burst_frames" -> {
            val a = activeAssistant ?: return OrbisQuickFixPreview(fixKind, false, false, "未找到助手", "请先选择一个助手。", "暂不可用")
            val chatModel = settings.findModelById(a.chatModelId ?: settings.chatModelId)
            val chatProvider = chatModel?.let { cm ->
                cm.providerOverwrite ?: settings.providers.firstOrNull { p -> p.models.any { it.id == cm.id } }
            }
            val supported = a.canUseVideoCallBurstFrames(chatModel, chatProvider)
            val next = desiredEnabled ?: !a.orbisVideoCallBurstFramesEnabled
            when {
                next && !supported -> OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = false,
                    statusLabel = "当前模型不支持",
                    description = "当前主模型「${chatModel?.displayName ?: chatModel?.modelId ?: "未选择"}」不支持图片/视觉输入，无法启用视频通话多帧连拍。",
                    actionButtonLabel = "当前不可用",
                    targetEnabled = true,
                )
                next == a.orbisVideoCallBurstFramesEnabled -> OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = true,
                    actionable = false,
                    statusLabel = if (next) "已开启" else "已关闭",
                    description = "助手「${a.name}」的「视频通话说话多帧连拍」已处于${if (next) "开启" else "关闭"}状态。",
                    actionButtonLabel = if (next) "已开启" else "已关闭",
                    targetEnabled = next,
                )
                else -> OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = true,
                    statusLabel = if (next) "待开启" else "待关闭",
                    description = if (next) {
                        "将为助手「${a.name}」开启「视频通话说话多帧连拍」：你说话期间每 4 秒轻采样，当轮按时间顺序附带最多 4 帧画面（可与通话原声直传同时工作，仅当轮生效不存聊天记录）。"
                    } else {
                        "将为助手「${a.name}」关闭「视频通话说话多帧连拍」，恢复每轮单帧。"
                    },
                    actionButtonLabel = if (next) "确认开启" else "确认关闭",
                    targetEnabled = next,
                )
            }
        }

        "enable_ds_reasoning_preset" -> {
            if (activeAssistant == null) {
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = false,
                    statusLabel = "未找到助手",
                    description = "请先选择一个助手。",
                    actionButtonLabel = "暂不可用",
                )
            } else {
                val applied = activeAssistant.deepSeekReasoningFilter.isRecommendedPresetApplied
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = applied,
                    actionable = !applied,
                    statusLabel = if (applied) "已套用" else "待开启",
                    description = if (applied) {
                        "助手「${activeAssistant.name}」已启用「保持思考链优化」及全部 6 项推荐防滑坡规则。"
                    } else {
                        "将为助手「${activeAssistant.name}」一键开启「保持思考链优化」并勾齐 6 项推荐防滑坡规则（不改本地记录）。"
                    },
                    actionButtonLabel = if (applied) "已套用" else "一键套用推荐设置",
                )
            }
        }

        "toggle_voice_call_fast_mode" -> {
            if (activeAssistant == null) {
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = false,
                    statusLabel = "未找到助手",
                    description = "请先选择一个助手。",
                    actionButtonLabel = "暂不可用",
                )
            } else {
                val currentlyFast = activeAssistant.fastVoiceCallMode
                val targetState = desiredEnabled ?: !currentlyFast
                val satisfied = desiredEnabled != null && currentlyFast == targetState
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = satisfied,
                    actionable = !satisfied,
                    statusLabel = if (currentlyFast) "当前：极速通话已开" else "当前：标准通话模式",
                    description = when {
                        satisfied && targetState -> "极速轻量语音通话模式已开启（免思考、精简历史与工具、查工具前先口语垫话并边说边播），无需重复操作。"
                        satisfied && !targetState -> "当前已处于标准语音通话模式，无需重复操作。"
                        targetState -> "开启后仅在实时通话轮自动免思考、精简历史与工具白名单并查前先垫话，不影响普通聊天与挂断归档。"
                        else -> "点击可关闭极速轻量语音通话，恢复标准完整通话上下文与工具列表。"
                    },
                    actionButtonLabel = when {
                        satisfied && targetState -> "已开极速通话"
                        satisfied && !targetState -> "已关极速通话"
                        targetState -> "开启极速通话"
                        else -> "关闭极速通话"
                    },
                    targetEnabled = targetState,
                )
            }
        }

        "toggle_voice_call_no_thinking" -> {
            if (activeAssistant == null) {
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = false,
                    statusLabel = "未找到助手",
                    description = "请先选择一个助手。",
                    actionButtonLabel = "暂不可用",
                )
            } else {
                val currentlyDisabled = activeAssistant.disableThinkingInVoiceCall
                val targetState = desiredEnabled ?: !currentlyDisabled
                val satisfied = desiredEnabled != null && currentlyDisabled == targetState
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = satisfied,
                    actionable = !satisfied,
                    statusLabel = if (currentlyDisabled) "当前：通话关思考" else "当前：通话带思考",
                    description = when {
                        satisfied && targetState -> "语音通话已处于关闭思考模式（更快开口），无需重复操作。"
                        satisfied && !targetState -> "语音通话已处于带思考模式，无需重复操作。"
                        targetState -> "当前语音通话会先思考再回复；点击可开启「语音通话关闭思考模式」让开口更快。"
                        else -> "当前语音通话已关闭模型思考（更快开口）；点击可恢复通话时开启思考。"
                    },
                    actionButtonLabel = when {
                        satisfied && targetState -> "已关思考"
                        satisfied && !targetState -> "已带思考"
                        targetState -> "开启通话关思考"
                        else -> "恢复通话思考"
                    },
                    targetEnabled = targetState,
                )
            }
        }

        "enable_ai_change_self_avatar" -> {
            if (activeAssistant == null) {
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = false,
                    statusLabel = "未找到助手",
                    description = "请先选择一个助手。",
                    actionButtonLabel = "暂不可用",
                )
            } else {
                val enabled = activeAssistant.allowAiChangeSelfAvatar
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = enabled,
                    actionable = !enabled,
                    statusLabel = if (enabled) "已开启" else "待开启",
                    description = if (enabled) {
                        "助手「${activeAssistant.name}」已开启「允许 AI 更换它自己的头像」，无需重复开启。"
                    } else {
                        "将为「${activeAssistant.name}」开启「允许 AI 更换它自己的头像」开关（后续每次换头像仍须你确认，且随时可一键撤回）。"
                    },
                    actionButtonLabel = if (enabled) "已开启" else "一键开启",
                )
            }
        }

        "enable_ai_change_human_avatar" -> {
            if (activeAssistant == null) {
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = false,
                    statusLabel = "未找到助手",
                    description = "请先选择一个助手。",
                    actionButtonLabel = "暂不可用",
                )
            } else {
                val enabled = activeAssistant.allowAiChangeHumanAvatar
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = enabled,
                    actionable = !enabled,
                    statusLabel = if (enabled) "已开启" else "待开启",
                    description = if (enabled) {
                        "助手「${activeAssistant.name}」已开启「允许 AI 更换我的头像（仅当前 AI 生效）」。"
                    } else {
                        "将为「${activeAssistant.name}」开启「允许 AI 更换我的头像（仅当前 AI 生效）」开关（不影响其他助手，且随时可恢复全局头像）。"
                    },
                    actionButtonLabel = if (enabled) "已开启" else "一键开启",
                )
            }
        }

        "toggle_local_tool" -> {
            val spec = targetKey?.let { ORBIS_SAFE_QUICK_TOGGLE_LOCAL_TOOLS[it] }
            if (activeAssistant == null || spec == null) {
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = false,
                    statusLabel = "暂不可用",
                    description = "未识别的本地工具白名单项或当前助手不可用。",
                    actionButtonLabel = "暂不可用",
                )
            } else {
                val current = isQuickToggleLocalToolEnabled(activeAssistant, spec.key)
                togglePreview(
                    label = "${spec.title}（${spec.key}）",
                    scopeLabel = "助手「${activeAssistant.name}」",
                    currentlyEnabled = current,
                    extraOnNote = spec.summary,
                    extraOffNote = "关闭后将立即停止向「${activeAssistant.name}」提供该能力。",
                )
            }
        }

        "toggle_model_continuity" -> {
            val a = activeAssistant ?: return OrbisQuickFixPreview(fixKind, false, false, "未找到助手", "请先选择一个助手。", "暂不可用")
            togglePreview(
                label = "模型信息连续性（换模型提示）",
                scopeLabel = "助手「${a.name}」",
                currentlyEnabled = a.orbisModelContinuityEnabled,
                extraOnNote = "开启后每轮简短告知本轮选用模型及是否切换。",
            )
        }

        "toggle_message_time" -> {
            val a = activeAssistant ?: return OrbisQuickFixPreview(fixKind, false, false, "未找到助手", "请先选择一个助手。", "暂不可用")
            togglePreview(
                label = "每条消息的发送时间",
                scopeLabel = "助手「${a.name}」",
                currentlyEnabled = a.enableUserMessageTime,
                extraOnNote = "开启后新的人类消息会附带发送日期、时间与时区。",
            )
        }

        "toggle_conversation_prompt_injection" -> {
            val a = activeAssistant ?: return OrbisQuickFixPreview(fixKind, false, false, "未找到助手", "请先选择一个助手。", "暂不可用")
            togglePreview(
                label = "模式和世界书按会话分别选择",
                scopeLabel = "助手「${a.name}」",
                currentlyEnabled = a.allowConversationPromptInjection,
                extraOnNote = "开启后可在聊天输入框「+ → 能力」里为当前会话单独勾选模式注入和世界书。",
            )
        }

        "toggle_history_reasoning_injection" -> {
            val a = activeAssistant ?: return OrbisQuickFixPreview(fixKind, false, false, "未找到助手", "请先选择一个助手。", "暂不可用")
            togglePreview(
                label = "历史思考链注入后续常规上下文",
                scopeLabel = "助手「${a.name}」",
                currentlyEnabled = a.injectHistoryReasoningIntoContext,
                extraOnNote = "仅第三方中转站丢弃思考通道时需要开启，官方直连通常保持关闭。",
            )
        }

        "toggle_global_observation" -> togglePreview(
            label = "开启 AI 全局观测",
            scopeLabel = "全局聊天偏好",
            currentlyEnabled = settings.aiGlobalObservation,
            extraOnNote = "每轮告知窗口、助手、模型与使用情况。",
            extraOffNote = "关闭后将同时暂停依赖全局观测的时间线自动告知。",
        )

        "toggle_model_timeline" -> togglePreview(
            label = "AI 知晓时间线（模型时间线）",
            scopeLabel = "全局聊天偏好",
            currentlyEnabled = settings.aiGlobalObservation && settings.aiModelTimelineAwareness,
            extraOnNote = if (!settings.aiGlobalObservation) {
                "因时间线依赖全局观测，点击开启时将同步打开「AI 全局观测」。"
            } else {
                "每轮告知本窗口可见上下文的模型使用区间。"
            },
        )

        "toggle_tool_timing_hints" -> togglePreview(
            label = "工具计时提示",
            scopeLabel = "全局聊天偏好",
            currentlyEnabled = settings.toolTimingHintsEnabled,
            extraOnNote = "工具完成后向 AI 提供调用用时与回执时间。",
        )

        "toggle_deferred_tools" -> {
            val a = activeAssistant ?: return OrbisQuickFixPreview(fixKind, false, false, "未找到助手", "请先选择一个助手。", "暂不可用")
            togglePreview(
                label = "低频工具按需折叠（省 Token 模式）",
                scopeLabel = "助手「${a.name}」",
                currentlyEnabled = a.orbisDeferredToolsEnabled,
                extraOnNote = "收起低频工具长定义以节省输入 Token 并保持前缀缓存稳定。",
            )
        }

        "open_system_permission" -> {
            val spec = targetKey?.let { ORBIS_SYSTEM_PERMISSION_JUMPS[it] }
            if (spec == null) {
                OrbisQuickFixPreview(fixKind, false, false, "不支持", "未知的权限入口。", "暂不可用")
            } else {
                OrbisQuickFixPreview(
                    fixKind = fixKind,
                    alreadySatisfied = false,
                    actionable = true,
                    statusLabel = "仅跳转核对",
                    description = spec.subtitle,
                    actionButtonLabel = spec.buttonLabel,
                )
            }
        }

        "safe_storage_cleanup" -> OrbisQuickFixPreview(
            fixKind = fixKind,
            alreadySatisfied = false,
            actionable = true,
            statusLabel = "安全可清",
            description = "已默认全选所有可安全清理的 24 小时前临时备份与中断残留，点「一键安全清理」即可释放空间（聊天记录、正式存档、头像壁纸与工作区绝不会删除）。",
            actionButtonLabel = "一键安全清理",
        )

        else -> OrbisQuickFixPreview(
            fixKind = fixKind,
            alreadySatisfied = false,
            actionable = false,
            statusLabel = "不支持",
            description = "未知的配置补齐类型。",
            actionButtonLabel = "暂不可用",
        )
    }
}

/**
 * Pure, human-triggered settings mutation for whitelisted non-secret quick fixes.
 * Never mutates API keys, endpoints, or unrelated assistants/providers, and enforces
 * assistant-owner binding when `expectedOwnerAssistantId` is provided or required.
 */
internal fun applyOrbisQuickFix(
    settings: Settings,
    assistantId: Uuid,
    fixKind: String,
    targetModelId: String? = null,
    targetKey: String? = null,
    desiredEnabled: Boolean? = null,
    expectedOwnerAssistantId: String? = null,
): Pair<Settings, String> {
    if (fixKind in ORBIS_OWNER_BOUND_QUICK_FIX_KINDS) {
        if (expectedOwnerAssistantId.isNullOrBlank() || expectedOwnerAssistantId != assistantId.toString()) {
            return settings to "此快捷开关卡仅绑定原发起助手，未修改任何设置。"
        }
    } else if (!expectedOwnerAssistantId.isNullOrBlank() && expectedOwnerAssistantId != assistantId.toString()) {
        return settings to "此配置卡仅绑定原发起助手，未修改任何设置。"
    }
    val assistant = settings.assistants.firstOrNull { it.id == assistantId }
        ?: return settings to "未找到当前助手，未修改设置。"
    val chatModel = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)

    return when (fixKind) {
        "add_auxiliary_model" -> {
            val baseModel = chatModel ?: return settings to "请先为当前助手选择聊天模型。"
            val provider = baseModel.findProvider(settings.providers, checkOverwrite = false)
                ?: return settings to "未找到当前模型所属的连接。"
            val baseSlug = (targetModelId ?: baseModel.modelId).removeSuffix(AUX_SUFFIX)
            val auxSlug = baseSlug + AUX_SUFFIX
            if (provider.models.any { it.modelId == auxSlug }) {
                return settings to "「${provider.name}」已有 $auxSlug，无需重复添加。"
            }
            val newAux = Model(
                modelId = auxSlug,
                displayName = auxSlug,
                type = ModelType.CHAT,
                inputModalities = baseModel.inputModalities,
                outputModalities = baseModel.outputModalities,
                supportsAudioInput = false,
                abilities = baseModel.abilities,
            )
            val updatedProviders = settings.providers.map { p ->
                if (p.id != provider.id) p else p.copyProvider(models = p.models + newAux)
            }
            settings.copy(providers = updatedProviders) to "已在「${provider.name}」补齐辅助线路 $auxSlug（主聊天模型未变）"
        }

        "enable_audio_input" -> {
            val model = chatModel ?: return settings to "当前助手尚未选择聊天模型。"
            if (model.supportsAudioInput) {
                return settings to "模型「${model.displayName.ifBlank { model.modelId }}」已支持音频输入。"
            }
            val updatedProviders = settings.providers.map { p ->
                if (p.models.none { it.id == model.id }) p
                else p.copyProvider(models = p.models.map { m ->
                    if (m.id == model.id) m.copy(supportsAudioInput = true) else m
                })
            }
            settings.copy(providers = updatedProviders) to "已为「${model.displayName.ifBlank { model.modelId }}」开启支持音频输入"
        }

        "enable_native_audio" -> {
            if (assistant.orbisNativeAudioInputEnabled) {
                return settings to "「${assistant.name}」已开启原生语音直传。"
            }
            val updatedAssistants = settings.assistants.map { a ->
                if (a.id == assistant.id) a.copy(orbisNativeAudioInputEnabled = true) else a
            }
            settings.copy(assistants = updatedAssistants) to "已为「${assistant.name}」开启原生语音直传"
        }

        "toggle_call_native_audio" -> {
            val next = desiredEnabled ?: !assistant.orbisCallNativeAudioEnabled
            val resolvedChatModel = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
            val resolvedChatProvider = resolvedChatModel?.let { cm ->
                cm.providerOverwrite ?: settings.providers.firstOrNull { p -> p.models.any { it.id == cm.id } }
            }
            if (next && !assistant.canUseCallNativeAudio(resolvedChatModel, resolvedChatProvider)) {
                return settings to "当前主模型不支持或未开启原生音频输入，未开启「通话原声直传」。"
            }
            if (next == assistant.orbisCallNativeAudioEnabled) {
                return settings to "「${assistant.name}」的「通话原声直传」已处于${if (next) "开启" else "关闭"}状态。"
            }
            val updated = settings.assistants.map { a ->
                if (a.id == assistant.id) a.copy(orbisCallNativeAudioEnabled = next) else a
            }
            settings.copy(assistants = updated) to
                "已为「${assistant.name}」${if (next) "开启" else "关闭"}「通话原声直传」"
        }

        "toggle_video_call_burst_frames" -> {
            val next = desiredEnabled ?: !assistant.orbisVideoCallBurstFramesEnabled
            val resolvedChatModel = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
            val resolvedChatProvider = resolvedChatModel?.let { cm ->
                cm.providerOverwrite ?: settings.providers.firstOrNull { p -> p.models.any { it.id == cm.id } }
            }
            if (next && !assistant.canUseVideoCallBurstFrames(resolvedChatModel, resolvedChatProvider)) {
                return settings to "当前主模型不支持图片/视觉输入，未开启「视频通话说话多帧连拍」。"
            }
            if (next == assistant.orbisVideoCallBurstFramesEnabled) {
                return settings to "「${assistant.name}」的「视频通话说话多帧连拍」已处于${if (next) "开启" else "关闭"}状态。"
            }
            val updated = settings.assistants.map { a ->
                if (a.id == assistant.id) a.copy(orbisVideoCallBurstFramesEnabled = next) else a
            }
            settings.copy(assistants = updated) to
                "已为「${assistant.name}」${if (next) "开启" else "关闭"}「视频通话说话多帧连拍」"
        }

        "enable_ds_reasoning_preset" -> {
            val updatedAssistants = settings.assistants.map { a ->
                if (a.id == assistant.id) {
                    a.copy(deepSeekReasoningFilter = a.deepSeekReasoningFilter.withRecommendedPreset())
                } else a
            }
            settings.copy(assistants = updatedAssistants) to "已为「${assistant.name}」套用 DeepSeek 思考链推荐优化"
        }

        "toggle_voice_call_fast_mode" -> {
            val next = desiredEnabled ?: !assistant.fastVoiceCallMode
            if (next == assistant.fastVoiceCallMode) {
                return settings to if (next) "极速轻量语音通话模式已处于开启状态。" else "极速轻量语音通话模式已处于关闭状态。"
            }
            val updatedAssistants = settings.assistants.map { a ->
                if (a.id == assistant.id) a.copy(fastVoiceCallMode = next) else a
            }
            settings.copy(assistants = updatedAssistants) to if (next) {
                "已开启「极速轻量语音通话模式」"
            } else {
                "已关闭「极速轻量语音通话模式」"
            }
        }

        "toggle_voice_call_no_thinking" -> {
            val next = desiredEnabled ?: !assistant.disableThinkingInVoiceCall
            if (next == assistant.disableThinkingInVoiceCall) {
                return settings to if (next) "语音通话已处于关闭思考模式。" else "语音通话已处于带思考模式。"
            }
            val updatedAssistants = settings.assistants.map { a ->
                if (a.id == assistant.id) a.copy(disableThinkingInVoiceCall = next) else a
            }
            settings.copy(assistants = updatedAssistants) to if (next) {
                "已开启「语音通话关闭思考模式」"
            } else {
                "已恢复语音通话思考模式"
            }
        }

        "enable_ai_change_self_avatar" -> {
            if (assistant.allowAiChangeSelfAvatar) {
                return settings to "「${assistant.name}」已开启「允许 AI 更换它自己的头像」。"
            }
            val updatedAssistants = settings.assistants.map { a ->
                if (a.id == assistant.id) a.copy(allowAiChangeSelfAvatar = true) else a
            }
            settings.copy(assistants = updatedAssistants) to "已为「${assistant.name}」开启「允许 AI 更换它自己的头像」"
        }

        "enable_ai_change_human_avatar" -> {
            if (assistant.allowAiChangeHumanAvatar) {
                return settings to "「${assistant.name}」已开启「允许 AI 更换我的头像（仅当前 AI 生效）」。"
            }
            val updatedAssistants = settings.assistants.map { a ->
                if (a.id == assistant.id) a.copy(allowAiChangeHumanAvatar = true) else a
            }
            settings.copy(assistants = updatedAssistants) to "已为「${assistant.name}」开启「允许 AI 更换我的头像（仅当前 AI 生效）」"
        }

        "toggle_local_tool" -> {
            val spec = targetKey?.let { ORBIS_SAFE_QUICK_TOGGLE_LOCAL_TOOLS[it] }
                ?: return settings to "该工具不在快捷开关安全白名单中，未修改设置。"
            val current = isQuickToggleLocalToolEnabled(assistant, spec.key)
            val next = desiredEnabled ?: !current
            if (next == current) {
                return settings to "「${assistant.name}」的「${spec.title}」已处于${if (next) "开启" else "关闭"}状态。"
            }
            val updatedAssistants = settings.assistants.map { a ->
                if (a.id != assistant.id) a else when (spec.key) {
                    "orbis_pet" -> a.copy(orbisPetEnabled = next)
                    "orbis_study" -> a.copy(orbisStudyEnabled = next)
                    "allow_human_thought" -> a.copy(allowHumanThought = next, humanThoughtEnabled = false)
                    else -> {
                        val opt = spec.option ?: return@map a
                        a.copy(localTools = if (next) a.localTools + opt else a.localTools - opt)
                    }
                }
            }
            settings.copy(assistants = updatedAssistants) to
                "已为「${assistant.name}」${if (next) "开启" else "关闭"}「${spec.title}（${spec.key}）」"
        }

        "toggle_model_continuity" -> {
            val next = desiredEnabled ?: !assistant.orbisModelContinuityEnabled
            if (next == assistant.orbisModelContinuityEnabled) {
                return settings to "「${assistant.name}」的「模型信息连续性（换模型提示）」已处于${if (next) "开启" else "关闭"}状态。"
            }
            val updated = settings.assistants.map { a ->
                if (a.id == assistant.id) a.copy(orbisModelContinuityEnabled = next) else a
            }
            settings.copy(assistants = updated) to
                "已为「${assistant.name}」${if (next) "开启" else "关闭"}「模型信息连续性（换模型提示）」"
        }

        "toggle_message_time" -> {
            val next = desiredEnabled ?: !assistant.enableUserMessageTime
            if (next == assistant.enableUserMessageTime) {
                return settings to "「${assistant.name}」的「每条消息的发送时间」已处于${if (next) "开启" else "关闭"}状态。"
            }
            val updated = settings.assistants.map { a ->
                if (a.id == assistant.id) a.copy(enableUserMessageTime = next) else a
            }
            settings.copy(assistants = updated) to
                "已为「${assistant.name}」${if (next) "开启" else "关闭"}「每条消息的发送时间」"
        }

        "toggle_conversation_prompt_injection" -> {
            val next = desiredEnabled ?: !assistant.allowConversationPromptInjection
            if (next == assistant.allowConversationPromptInjection) {
                return settings to "「${assistant.name}」的「模式和世界书按会话分别选择」已处于${if (next) "开启" else "关闭"}状态。"
            }
            val updated = settings.assistants.map { a ->
                if (a.id == assistant.id) a.copy(allowConversationPromptInjection = next) else a
            }
            settings.copy(assistants = updated) to
                "已为「${assistant.name}」${if (next) "开启" else "关闭"}「模式和世界书按会话分别选择」"
        }

        "toggle_history_reasoning_injection" -> {
            val next = desiredEnabled ?: !assistant.injectHistoryReasoningIntoContext
            if (next == assistant.injectHistoryReasoningIntoContext) {
                return settings to "「${assistant.name}」的「历史思考链注入后续常规上下文」已处于${if (next) "开启" else "关闭"}状态。"
            }
            val updated = settings.assistants.map { a ->
                if (a.id == assistant.id) a.copy(injectHistoryReasoningIntoContext = next) else a
            }
            settings.copy(assistants = updated) to
                "已为「${assistant.name}」${if (next) "开启" else "关闭"}「历史思考链注入后续常规上下文」"
        }

        "toggle_global_observation" -> {
            val next = desiredEnabled ?: !settings.aiGlobalObservation
            if (next == settings.aiGlobalObservation) {
                return settings to "「开启 AI 全局观测」已处于${if (next) "开启" else "关闭"}状态。"
            }
            settings.copy(aiGlobalObservation = next) to
                "已${if (next) "开启" else "关闭"}「开启 AI 全局观测」"
        }

        "toggle_model_timeline" -> {
            val currentEffective = settings.aiGlobalObservation && settings.aiModelTimelineAwareness
            val next = desiredEnabled ?: !currentEffective
            if (next == currentEffective) {
                return settings to "「AI 知晓时间线（模型时间线）」已处于${if (next) "开启" else "关闭"}状态。"
            }
            val nextSettings = if (next) {
                settings.copy(aiGlobalObservation = true, aiModelTimelineAwareness = true)
            } else {
                settings.copy(aiModelTimelineAwareness = false)
            }
            val msg = if (next && !settings.aiGlobalObservation) {
                "已开启「AI 知晓时间线（模型时间线）」，并同步开启「AI 全局观测」"
            } else {
                "已${if (next) "开启" else "关闭"}「AI 知晓时间线（模型时间线）」"
            }
            nextSettings to msg
        }

        "toggle_tool_timing_hints" -> {
            val next = desiredEnabled ?: !settings.toolTimingHintsEnabled
            if (next == settings.toolTimingHintsEnabled) {
                return settings to "「工具计时提示」已处于${if (next) "开启" else "关闭"}状态。"
            }
            settings.copy(toolTimingHintsEnabled = next) to
                "已${if (next) "开启" else "关闭"}「工具计时提示」"
        }

        "toggle_deferred_tools" -> {
            val next = desiredEnabled ?: !assistant.orbisDeferredToolsEnabled
            if (next == assistant.orbisDeferredToolsEnabled) {
                return settings to "「${assistant.name}」的「低频工具按需折叠（省 Token）」已处于${if (next) "开启" else "关闭"}状态。"
            }
            val updated = settings.assistants.map { a ->
                if (a.id == assistant.id) a.copy(orbisDeferredToolsEnabled = next) else a
            }
            settings.copy(assistants = updated) to
                "已为「${assistant.name}」${if (next) "开启" else "关闭"}「低频工具按需折叠（省 Token）」"
        }

        "open_system_permission" -> settings to "该项仅跳转到系统/权限页，不会自动修改权限。"

        "safe_storage_cleanup" -> settings to "请在卡片中点击「一键安全清理」释放临时与中断残留空间。"

        else -> settings to "不支持的快捷修复项。"
    }
}
