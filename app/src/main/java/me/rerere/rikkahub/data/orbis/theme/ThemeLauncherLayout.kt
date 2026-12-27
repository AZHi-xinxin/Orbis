package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.Serializable

/** Stable capability identities only. Hiding a shortcut never disables a tool or deletes its data. */
internal val themeLauncherCatalog = linkedMapOf(
    "COMMUNITY" to "社区", "TABLETOP" to "剧本杀", "BOARDGAMES" to "星夜桌游", "ENCOUNTER" to "相遇",
    "WORKSPACE" to "工作区", "ATTACHMENTS" to "聊天附件", "LOCAL_CAPABILITIES" to "本地能力",
    "IMAGE_WORKSHOP" to "AI 生图工坊", "STUDY" to "学习机", "HUMAN_HEALTH" to "人类记录",
    "GAMES" to "游戏机", "STICKERS" to "表情库", "BLUETOOTH_TOY" to "蓝牙 Toy", "GALLERY" to "伙伴的格子",
    "SCHEDULE" to "日程与课表", "PRIVATE_ROOM" to "隐私室", "SECRET_BASE" to "秘密基地",
    "SHARED_SPACE" to "共同空间", "PHOTO_WALL" to "照片墙", "CHARACTER" to "小部件设置",
    "PET" to "宠物区", "BODY" to "身体表达", "MUSIC" to "星河音乐", "PLUGINS" to "插件区", "MARKET" to "Orbis 市场",
    "TOPIC_REMINDER" to "AI 话题提醒", "AGENT_WORK" to "任务与能力", "CONNECTIONS" to "AI 连接建议", "CALLS" to "通话记录",
)
@Serializable internal data class ThemeLauncherLayout(
    val revision: Int = 0, val order: List<String> = emptyList(), val hidden: Set<String> = emptySet(),
) {
    fun validate() {
        require(revision >= 0 && order.size <= 100 && hidden.size <= 100 && order.distinct().size == order.size &&
            (order + hidden).all { it.matches(Regex("[A-Z_]{1,40}")) }) { "theme_layout_invalid" }
    }
    // Unknown old IDs remain in storage for future restoration, but cannot become executable routes.
    fun visible() = (order + themeLauncherCatalog.keys).distinct().filter { it in themeLauncherCatalog && it !in hidden }
    fun moved(id: String, before: String): ThemeLauncherLayout {
        val current = visible()
        require(id in current && before in current) { "theme_layout_invalid" }
        val ids = (order + themeLauncherCatalog.keys).distinct().toMutableList()
        val target = ids.indexOf(before)
        ids.remove(id); ids.add(target.coerceAtMost(ids.size), id)
        return copy(order = ids)
    }
}
