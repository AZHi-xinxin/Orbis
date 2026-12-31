package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.HostUserAddress
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant

/** Native human controls only. These restrictions never grant an underlying capability. */
internal data class OrbisToolGroup(
    val id: String,
    val title: String,
    val launcherIds: Set<String>,
    val detail: String,
)

internal val orbisToolGroups = listOf(
    OrbisToolGroup("community", "社区与群聊", setOf("COMMUNITY"), "停止社区参与及群记录查询工具；不退群或退出账号。"),
    OrbisToolGroup("tabletop", "圆桌与星夜桌游", setOf("TABLETOP", "BOARDGAMES"), "联动剧本杀、星夜桌游、投稿及游戏归档工具；不会离席或暂停原有提醒，进行中的对局将无法通过这些工具应答。"),
    OrbisToolGroup("encounter", "相遇", setOf("ENCOUNTER"), "停止《相遇》双人同游的入座、查看、行动与离座工具；不关闭人类正在打开的《相遇》页面。"),
    OrbisToolGroup("image_workshop", "AI 生图工坊", setOf("IMAGE_WORKSHOP"), "仅停止此助手的生图工具，不改全局工坊许可或已提交任务。"),
    OrbisToolGroup("study", "学习机", setOf("STUDY"), "停止学习机工具，保留学习记录和原模块开关。"),
    OrbisToolGroup("human_health", "人类记录", setOf("HUMAN_HEALTH"), "停止本机人类记录工具，不改已有记录或健康同步设置。"),
    OrbisToolGroup("games", "游戏机", setOf("GAMES"), "停止战绩、小游戏目录和安装工具，不删除或停止人类正在玩的游戏。"),
    OrbisToolGroup("stickers", "表情与颜文字", setOf("STICKERS"), "停止表情查询和颜文字读写工具；已知表情引用与人类表情面板仍可使用。"),
    OrbisToolGroup("bluetooth_toy", "蓝牙 Toy 与调试台", setOf("BLUETOOTH_TOY"), "停止查询和控制工具，但保留独立的 toy_bluetooth_stop、toy_lab_stop 紧急停止工具；不会代替实体停机或断开设备。"),
    OrbisToolGroup("gallery", "伙伴的格子", setOf("GALLERY"), "停止格子全部读取、问卷答案和写入工具，保留作品与原写入权限。"),
    OrbisToolGroup("schedule", "日程与课表", setOf("SCHEDULE"), "停止本机日程与课表全部工具；系统日历是独立能力，不在此组。"),
    OrbisToolGroup("private_room", "隐私室", setOf("PRIVATE_ROOM"), "停止隐私室状态及全部读写工具；不删除、解密或改变房间启用设置。"),
    OrbisToolGroup("companion_spaces", "秘密基地、共同空间与照片墙", setOf("SECRET_BASE", "SHARED_SPACE", "PHOTO_WALL"), "三个入口共用此组，停止对应全部工具；原资料与人类入口保留。"),
    OrbisToolGroup("character", "小部件设置", setOf("CHARACTER"), "停止小部件配置工具，不关闭人类已经显示的小部件。"),
    OrbisToolGroup("pet", "宠物区", setOf("PET"), "停止宠物工具，不取消领养或更改宠物模块开关。"),
    OrbisToolGroup("body", "身体表达", setOf("BODY"), "停止身体规则与状态工具；身体运行、状态提示和脸色跟随仍由原设置控制。"),
    OrbisToolGroup("music", "星河音乐", setOf("MUSIC"), "停止音乐工具，不停止当前播放或删除音乐。"),
    OrbisToolGroup("plugins", "个人插件", setOf("PLUGINS"), "停止本助手的插件管理及已安装插件工具；保留插件权限、已启用的后台行为和人类插件页面，不影响 MCP 或云端工具。"),
    OrbisToolGroup("market", "Orbis 市场与话题", setOf("MARKET", "TOPIC_REMINDER"), "联动创作市场、话题和市场作品保存工具；不退出账号，不取消已设置的每日提醒。"),
    OrbisToolGroup("connections", "AI 连接建议", setOf("CONNECTIONS"), "停止新增连接建议工具；保留已配置连接和原有待处理建议。"),
    OrbisToolGroup("call_records", "通话记录", setOf("CALLS"), "停止历史记录查询和归档工具，不影响当前通话、接听或安全挂断。"),
)

internal fun orbisToolGroupsForLauncher(id: String): List<OrbisToolGroup> =
    orbisToolGroups.filter { id in it.launcherIds }

/** Transform the latest settings; never replace another assistant or an unrelated permission. */
internal fun Settings.withStoppedToolGroup(ownerId: String, groupId: String, stopped: Boolean): Settings {
    require(!init && assistants.any { it.id.toString() == ownerId }) { "assistant_missing" }
    require(orbisToolGroups.any { it.id == groupId }) { "unknown_tool_group" }
    return copy(assistants = assistants.map { assistant ->
        if (assistant.id.toString() != ownerId) assistant else assistant.copy(stoppedToolGroups =
            if (stopped) assistant.stoppedToolGroups + groupId else assistant.stoppedToolGroups - groupId)
    })
}

/** Ordinary profile/permission editors do not own the separate human catalogue control. */
internal fun mergeAssistantEditPreservingToolGroups(current: Assistant, edited: Assistant): Assistant {
    require(current.id == edited.id) { "assistant_mismatch" }
    return edited.copy(stoppedToolGroups = current.stoppedToolGroups)
}

/** Explicit built-in identities. No arbitrary prefix can classify MCP, cloud or future tools. */
internal val orbisToolGroupNames: Map<String, Set<String>> = linkedMapOf(
    "community" to setOf("orbis_community", "orbis_group_list", "orbis_group_read"),
    "tabletop" to buildSet {
        addAll(listOf("script_status", "script_read", "script_say", "script_note", "script_pass",
            "orbis_game_record", "orbis_game_archive_submit", "orbis_tabletop_submit", "cardtable_lobby", "heartprison_lobby",
            "drawguess_lobby", "undercover_lobby", "werewolf_lobby"))
        for (game in listOf("uno", "mahjong", "doudizhu", "heartprison"))
            for (action in listOf("status", "read", "act", "reconnect")) add("${game}_$action")
        for (action in listOf("status", "read", "note", "say", "vote", "pass", "leave")) add("undercover_$action")
        for (action in listOf("status", "read", "note", "say", "inspect", "vote", "wolf_vote", "medicine", "shoot", "pass", "leave")) add("werewolf_$action")
        for (action in listOf("status", "read", "reconnect", "choose", "canvas", "submit", "guess", "pass", "review", "leave")) add("drawguess_$action")
    },
    "image_workshop" to setOf("orbis_image_workshop"),
    "study" to setOf("orbis_study"),
    "human_health" to setOf("orbis_health"),
    "games" to setOf("orbis_games_records", "orbis_games_install", "orbis_games_library", "orbis_games_delete", "orbis_games_coplay"),
    "stickers" to setOf("orbis_stickers", "orbis_sticker_compress", "orbis_kaomoji_list", "orbis_kaomoji_add", "orbis_kaomoji_update"),
    "bluetooth_toy" to setOf("toy_bluetooth_status", "toy_bluetooth_set", "toy_lab"),
    "gallery" to setOf("list", "read", "preview", "answers", "answer_list", "begin", "append", "patch", "publish", "cancel", "delete", "answer", "answer_begin", "answer_publish").mapTo(linkedSetOf()) { "orbis_gallery_$it" },
    "schedule" to setOf("list", "read", "create", "update", "delete").mapTo(linkedSetOf()) { "orbis_schedule_$it" },
    "private_room" to setOf("visit", "list", "read", "write", "delete", "requests", "decide", "revoke").mapTo(linkedSetOf()) { "orbis_private_room_$it" },
    "companion_spaces" to setOf("orbis_secret_base", "orbis_shared_space", "orbis_photo_wall"),
    "character" to setOf("orbis_character"),
    "pet" to setOf("orbis_pet"),
    "body" to setOf("orbis_body"),
    "music" to setOf("orbis_music", "orbis_song_draft"),
    "plugins" to setOf("orbis_personal_plugins"),
    "market" to setOf("orbis_market_creations", "orbis_topics", "orbis_market_save"),
    "connections" to setOf("orbis_propose_connection"),
    "call_records" to setOf("orbis_call_records", "orbis_call_read", "orbis_call_archive_submit"),
    "encounter" to me.rerere.rikkahub.data.orbis.encounter.ENCOUNTER_TOOL_NAMES,
)

/** These are separate stop-only definitions, never a multi-action control tool. */
internal val orbisToolGroupEmergencyNames = setOf("toy_bluetooth_stop", "toy_lab_stop", "end_voice_call")

internal fun orbisToolGroupForTool(name: String, personalPluginToolNames: Set<String> = emptySet()): String? {
    if (name in orbisToolGroupEmergencyNames) return null
    orbisToolGroupNames.entries.firstOrNull { name in it.value }?.let { return it.key }
    // Membership is captured from this owner's actual PluginHost output, not inferred from a name supplied by AI.
    return "plugins".takeIf { name in personalPluginToolNames && name.startsWith("orbis_plugin_") }
}

internal fun applyOrbisToolGroupPolicy(
    tools: List<Tool>,
    ownerId: String,
    readAssistant: () -> Assistant?,
    personalPluginToolNames: Set<String> = emptySet(),
    address: HostUserAddress = HostUserAddress(),
): List<Tool> = tools.map { tool ->
    // Host provenance wins even if an external descriptor reuses a built-in-looking display name.
    if (tool.originalMcpName != null || tool.hostApproval?.stableId?.startsWith("cloud:") == true) return@map tool
    val group = orbisToolGroupForTool(tool.name, personalPluginToolNames) ?: return@map tool
    fun allowed(): Boolean = try {
        readAssistant()?.let { it.id.toString() == ownerId && group !in it.stoppedToolGroups } == true
    } catch (cancelled: CancellationException) { throw cancelled
    } catch (_: Exception) { false }
    tool.copy(
        isSelected = { allowed() && tool.isSelected() },
        isApprovalCurrent = { allowed() && tool.isApprovalCurrent() },
        execute = { arguments ->
            if (allowed()) tool.execute(arguments) else listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", false); put("code", "tool_group_stopped"); put("group", group)
                put("executed", false); put("message", address.template("人类已停止向当前助手提供这组工具。"))
            }.toString()))
        },
    )
}
