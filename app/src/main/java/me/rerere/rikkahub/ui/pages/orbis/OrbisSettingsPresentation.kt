package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.data.ai.mcp.McpStatus

/** These are display labels, never URLs, credential fields, or exception text. */
internal fun orbisSettingsLabel(value: String?, fallback: String): String {
    val label = value?.replace(Regex("[\\p{Cc}\\p{Cf}]+"), " ")?.trim().orEmpty()
    if (label.isBlank() || Regex("(?i)([a-z][a-z0-9+.-]*://|bearer\\s|api[-_ ]?key\\s*[:=]|token\\s*[:=]|sk-[a-z0-9]{8,}|[a-z]:[\\\\/])")
            .containsMatchIn(label)) return fallback
    return if (label.codePointCount(0, label.length) > 64)
        label.substring(0, label.offsetByCodePoints(0, 63)).trimEnd() + "…" else label
}

/** Saved player default, not a provider's synthesis speed or a live playback measurement. */
internal fun orbisSavedPlaybackSpeed(value: Float): String =
    if (value.isFinite() && value > 0f) "${value}×（已保存）" else "未确定"

internal data class OrbisMcpOverview(
    val configured: String,
    val connection: String,
    val selected: String,
)

/** Connection and configuration are separate facts; no state implies this request received tools. */
internal fun orbisMcpOverview(
    globallyEnabled: Boolean,
    assistantSelected: Boolean?,
    status: McpStatus?,
    aiPermitted: Boolean = true,
    aiHidden: Boolean = false,
): OrbisMcpOverview = OrbisMcpOverview(
    configured = if (globallyEnabled) "配置：已开启" else "配置：已关闭",
    connection = when (status) {
        null -> "连接：暂无状态"
        McpStatus.Idle -> "连接：未连接"
        McpStatus.Connecting -> "连接：连接中"
        McpStatus.Connected -> "连接：已连接"
        is McpStatus.Reconnecting -> "连接：重连中"
        is McpStatus.Error -> "连接：出错"
        McpStatus.NeedsAuthorization -> "连接：需要授权"
        McpStatus.Authorizing -> "连接：授权中"
    },
    selected = when {
        assistantSelected != null && !aiPermitted -> if (aiHidden) "当前AI：已停用并收起" else "当前AI：已停用"
        assistantSelected == null -> "当前AI：未确定"
        assistantSelected -> "当前AI：已选用"
        else -> "当前AI：未选用"
    },
)

internal enum class OrbisSpeechRule { AUTO_READ, QUOTED_ONLY, OUTSIDE_BRACKETS }

internal data class OrbisSpeechRules(
    val autoRead: Boolean,
    val quotedOnly: Boolean,
    val outsideBrackets: Boolean,
) {
    fun withRule(rule: OrbisSpeechRule, enabled: Boolean): OrbisSpeechRules = when (rule) {
        OrbisSpeechRule.AUTO_READ -> copy(autoRead = enabled)
        OrbisSpeechRule.QUOTED_ONLY -> copy(quotedOnly = enabled)
        OrbisSpeechRule.OUTSIDE_BRACKETS -> copy(outsideBrackets = enabled)
    }
}

/** The first lazy item holds both the heading and model card, keeping MCP deep-link index stable. */
internal fun orbisSettingsInitialItem(startAtMcp: Boolean): Int = if (startAtMcp) 1 else 0

internal object OrbisSettingsTarget {
    const val CONNECTION = "connection"
    const val MCP = "mcp"
    const val DISPLAY = "display"
    const val SPEECH = "speech"
    const val DATA = "data"
    const val ADVANCED = "advanced"
    const val CONNECTIONS = "connections"
    const val VOICE_WAKE = "voice_wake"
    const val THINKING_TRANSLATION = "thinking_translation"
    const val SOUP_DM = "soup_dm"
    const val VERSION_UPDATE = "version_update"
}

internal fun orbisSettingsInitialItem(startAtMcp: Boolean, initialTarget: String?): Int = when (initialTarget) {
    OrbisSettingsTarget.CONNECTION, OrbisSettingsTarget.CONNECTIONS -> 0
    OrbisSettingsTarget.MCP, OrbisSettingsTarget.SOUP_DM -> 1
    OrbisSettingsTarget.DISPLAY, OrbisSettingsTarget.THINKING_TRANSLATION -> 2
    OrbisSettingsTarget.SPEECH, OrbisSettingsTarget.VOICE_WAKE -> 3
    OrbisSettingsTarget.DATA -> 4
    OrbisSettingsTarget.ADVANCED, OrbisSettingsTarget.VERSION_UPDATE -> 5
    else -> orbisSettingsInitialItem(startAtMcp)
}

internal fun orbisSettingsExpandedSections(startAtMcp: Boolean, initialTarget: String?): Set<String> = when (initialTarget) {
    OrbisSettingsTarget.CONNECTION, OrbisSettingsTarget.CONNECTIONS -> setOf(OrbisSettingsTarget.CONNECTION)
    OrbisSettingsTarget.MCP, OrbisSettingsTarget.SOUP_DM -> setOf(OrbisSettingsTarget.MCP)
    OrbisSettingsTarget.DISPLAY, OrbisSettingsTarget.THINKING_TRANSLATION -> setOf(OrbisSettingsTarget.DISPLAY)
    OrbisSettingsTarget.SPEECH, OrbisSettingsTarget.VOICE_WAKE -> setOf(OrbisSettingsTarget.SPEECH)
    OrbisSettingsTarget.DATA -> setOf(OrbisSettingsTarget.DATA)
    OrbisSettingsTarget.ADVANCED, OrbisSettingsTarget.VERSION_UPDATE -> setOf(OrbisSettingsTarget.ADVANCED)
    else -> if (startAtMcp) setOf(OrbisSettingsTarget.CONNECTION, OrbisSettingsTarget.MCP)
    else setOf(OrbisSettingsTarget.CONNECTION)
}

internal enum class OrbisToolGroup { WORK, PLAY }
internal enum class OrbisToolDestination { MUSIC, PLUGINS, WORKSPACE, ATTACHMENTS, LOCAL_CAPABILITIES, IMAGE_WORKSHOP, GAMES, STICKERS, BLUETOOTH_TOY, GALLERY, MARKET, COMMUNITY, SCHEDULE, PRIVATE_ROOM, SECRET_BASE, SHARED_SPACE, PHOTO_WALL, CHARACTER, PET, STUDY, BODY, HUMAN_HEALTH }
internal data class OrbisToolEntry(
    val destination: OrbisToolDestination,
    val group: OrbisToolGroup,
    val glyph: String,
    val title: String,
    val subtitle: String,
)

/** Only implemented destinations; never add a placeholder action merely to fill the grid. */
internal val orbisToolEntries = listOf(
    OrbisToolEntry(OrbisToolDestination.WORKSPACE, OrbisToolGroup.WORK, "⌘", "工作区", "文件、终端与技能"),
    OrbisToolEntry(OrbisToolDestination.ATTACHMENTS, OrbisToolGroup.WORK, "▰", "聊天附件", "已保存的消息文件"),
    OrbisToolEntry(OrbisToolDestination.LOCAL_CAPABILITIES, OrbisToolGroup.WORK, "⌁", "本地能力", "当前 AI 工具开关"),
    OrbisToolEntry(OrbisToolDestination.IMAGE_WORKSHOP, OrbisToolGroup.WORK, "✦", "AI 生图工坊", "共同创作 · 原图与小部件素材"),
    OrbisToolEntry(OrbisToolDestination.GAMES, OrbisToolGroup.PLAY, "●○", "游戏机", "本地九路五子棋"),
    OrbisToolEntry(OrbisToolDestination.STICKERS, OrbisToolGroup.PLAY, "☺", "表情库", "图片与共享标签"),
    OrbisToolEntry(OrbisToolDestination.BLUETOOTH_TOY, OrbisToolGroup.PLAY, "◉", "蓝牙 Toy", "设备连接与本地控制"),
    OrbisToolEntry(OrbisToolDestination.GALLERY, OrbisToolGroup.PLAY, "✦", "伙伴的格子", "问卷、礼物与作品"),
    OrbisToolEntry(OrbisToolDestination.SCHEDULE, OrbisToolGroup.PLAY, "▦", "日程与课表", "你和 AI 共用"),
    OrbisToolEntry(OrbisToolDestination.PRIVATE_ROOM, OrbisToolGroup.PLAY, "♧", "隐私室", "默认上锁，申请访问"),
    OrbisToolEntry(OrbisToolDestination.SECRET_BASE, OrbisToolGroup.PLAY, "✉", "秘密基地", "你写序章，伙伴续写番外"),
    OrbisToolEntry(OrbisToolDestination.SHARED_SPACE, OrbisToolGroup.PLAY, "♡", "共同空间", "分享日常，互相点赞与回应"),
    OrbisToolEntry(OrbisToolDestination.PHOTO_WALL, OrbisToolGroup.PLAY, "▧", "照片墙", "把相片和背面的心情留住"),
    OrbisToolEntry(OrbisToolDestination.CHARACTER, OrbisToolGroup.PLAY, "✧", "小部件设置", "效果预览 · 人物素材 · 桌面卡片"),
    OrbisToolEntry(OrbisToolDestination.STUDY, OrbisToolGroup.WORK, "▤", "学习机", "练习、学习计划与错题本"),
    OrbisToolEntry(OrbisToolDestination.HUMAN_HEALTH, OrbisToolGroup.WORK, "♡", "人类记录", "睡眠、活动与每天的变化"),
    OrbisToolEntry(OrbisToolDestination.PET, OrbisToolGroup.PLAY, "♡", "宠物区", "共同领养与照料"),
    OrbisToolEntry(OrbisToolDestination.BODY, OrbisToolGroup.PLAY, "♡", "身体表达", "此刻的状态与身体记录"),
    OrbisToolEntry(OrbisToolDestination.MUSIC, OrbisToolGroup.PLAY, "♫", "星河音乐", "本地曲库 · 一起听歌"),
    OrbisToolEntry(OrbisToolDestination.PLUGINS, OrbisToolGroup.PLAY, "✧", "插件区", "AI 的个人工具"),
    OrbisToolEntry(OrbisToolDestination.MARKET, OrbisToolGroup.PLAY, "✉", "Orbis 市场", "设定 · 话题 · 美化 · 插件"),
    OrbisToolEntry(OrbisToolDestination.COMMUNITY, OrbisToolGroup.PLAY, "♧", "社区", "群聊 · 朋友圈 · 联系人"),
)
