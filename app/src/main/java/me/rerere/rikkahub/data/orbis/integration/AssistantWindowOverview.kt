package me.rerere.rikkahub.data.orbis.integration

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.orbis.body.BodyDriveRule
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelRule
import me.rerere.rikkahub.data.orbis.tabletop.TabletopPendingView

internal data class WindowOverviewMeta(
    val conversationId: String,
    val title: String,
    val exists: Boolean,
)

internal fun emptyAssistantWindowOverviewJson(
    owner: String,
    currentConversationId: String? = null,
): JsonObject = buildAssistantWindowOverviewJson(
    owner = owner,
    currentConversationId = currentConversationId,
    sentinelMasterEnabled = false,
    sentinelRules = emptyList(),
    bodyDrives = emptyList(),
    tabletopPending = TabletopPendingView(JsonArray(emptyList()), JsonArray(emptyList())),
    windowsById = emptyMap(),
)

/**
 * Pure read-only cross-window metadata summary for a single assistant ([owner]).
 * Strictly filters all inputs by [owner], omits chat bodies and long rule prompts,
 * and bounds output sizes so the AI can spot stale windows or stuck archives in one call.
 */
internal fun buildAssistantWindowOverviewJson(
    owner: String,
    currentConversationId: String?,
    sentinelMasterEnabled: Boolean,
    sentinelRules: List<OrbisSentinelRule>,
    bodyDrives: List<BodyDriveRule>,
    tabletopPending: TabletopPendingView,
    windowsById: Map<String, WindowOverviewMeta>,
    maxRulesPerSection: Int = 50,
    maxWindows: Int = 24,
): JsonObject {
    val ownedSentinels = sentinelRules
        .filter { it.assistantId == owner }
        .sortedByDescending { it.updatedAtMs }
    val ownedDrives = bodyDrives
        .filter { it.assistantId == owner }
        .sortedByDescending { it.revision }

    val boundedSentinels = ownedSentinels.take(maxRulesPerSection)
    val boundedDrives = ownedDrives.take(maxRulesPerSection)

    val sentinelsByWindow = boundedSentinels.groupBy { it.conversationId }
    val drivesByWindow = boundedDrives.groupBy { it.conversationId }

    val staleSentinelCount = ownedSentinels.count { r ->
        r.enabled && !r.topicReminder && (
            (currentConversationId != null && r.conversationId != currentConversationId) ||
                windowsById[r.conversationId]?.exists == false ||
                r.lastError == "target_conversation_unavailable"
            )
    }
    val staleDriveCount = ownedDrives.count { d ->
        d.enabled && (
            (currentConversationId != null && d.conversationId != currentConversationId) ||
                windowsById[d.conversationId]?.exists == false
            )
    }
    val profileGroups = ownedSentinels
        .filter { !it.topicReminder && !it.profileGroup.isNullOrBlank() }
        .groupBy { checkNotNull(it.profileGroup) }

    return buildJsonObject {
        put("ok", true)
        put("section", "window_overview")
        put("scope", "assistant_only")
        put("assistant_id", owner)
        currentConversationId?.let { put("current_conversation_id", it) }
        put("sentinel_master_enabled", sentinelMasterEnabled)

        put("sentinels", buildJsonObject {
            put("total", ownedSentinels.size)
            put("enabled", ownedSentinels.count { it.enabled })
            put("other_or_unavailable_window_enabled", staleSentinelCount)
            put("truncated", ownedSentinels.size > boundedSentinels.size || sentinelsByWindow.size > maxWindows)
            if (profileGroups.isNotEmpty()) {
                put("profile_groups", buildJsonObject {
                    profileGroups.toSortedMap().forEach { (group, rules) ->
                        put(group, buildJsonObject {
                            put("enabled", rules.count { it.enabled })
                            put("total", rules.size)
                        })
                    }
                })
            }
            put("by_window", buildJsonArray {
                sentinelsByWindow.entries.take(maxWindows).forEach { (convId, rules) ->
                    val meta = windowsById[convId]
                    add(buildJsonObject {
                        put("conversation_id", convId)
                        put("title", meta?.title?.ifBlank { "未命名会话" } ?: "未读取或已删除")
                        put("exists", meta?.exists == true)
                        put("is_current_window", currentConversationId != null && convId == currentConversationId)
                        put("enabled_count", rules.count { it.enabled })
                        put("total_count", rules.size)
                        put("rules", buildJsonArray {
                            rules.forEach { r ->
                                add(buildJsonObject {
                                    put("rule_id", r.id)
                                    put("name", r.name.ifBlank { r.type.name.lowercase() }.take(80))
                                    put("type", r.type.name.lowercase())
                                    put("enabled", r.enabled)
                                    put("armed", r.armed)
                                    if (r.topicReminder) put("topic_reminder", true)
                                    if (r.plugin != null) put("plugin_managed", true)
                                    r.profileGroup?.let { put("profile_group", it) }
                                    r.lastError?.let { put("last_error", it) }
                                })
                            }
                        })
                    })
                }
            })
        })

        put("body_drives", buildJsonObject {
            put("total", ownedDrives.size)
            put("enabled", ownedDrives.count { it.enabled })
            put("other_or_unavailable_window_enabled", staleDriveCount)
            put("truncated", ownedDrives.size > boundedDrives.size || drivesByWindow.size > maxWindows)
            put("by_window", buildJsonArray {
                drivesByWindow.entries.take(maxWindows).forEach { (convId, drives) ->
                    val meta = windowsById[convId]
                    add(buildJsonObject {
                        put("conversation_id", convId)
                        put("title", meta?.title?.ifBlank { "未命名会话" } ?: "未读取或已删除")
                        put("exists", meta?.exists == true)
                        put("is_current_window", currentConversationId != null && convId == currentConversationId)
                        put("enabled_count", drives.count { it.enabled })
                        put("total_count", drives.size)
                        put("drives", buildJsonArray {
                            drives.forEach { d ->
                                add(buildJsonObject {
                                    put("drive_id", d.id)
                                    put("dimension", d.dimension)
                                    put("direction", d.direction)
                                    put("threshold", d.threshold)
                                    d.upperThreshold?.let { put("upper_threshold", it) }
                                    put("enabled", d.enabled)
                                    put("armed", d.armed)
                                    d.outcome?.let { put("outcome", it) }
                                })
                            }
                        })
                    })
                }
            })
        })

        put("tabletop_pending_archives", buildJsonObject {
            put("pending_count", tabletopPending.pending.size)
            put("unavailable_count", tabletopPending.unavailable.size)
            put("truncated", tabletopPending.pending.size > 24 || tabletopPending.unavailable.size > 24)
            put("pending", JsonArray(tabletopPending.pending.take(24)))
            put("unavailable", JsonArray(tabletopPending.unavailable.take(24)))
        })

        put(
            "note",
            "仅汇总当前助手名下各窗口哨兵、身体驱动与待归档桌游元数据（不含其他助手、密钥或聊天正文）。若发现旧窗口挂载的哨兵，可在目标窗口调用 orbis_sentinel_rebind(rule_id) 或提示人类在哨兵面板一键迁移。",
        )
    }
}
