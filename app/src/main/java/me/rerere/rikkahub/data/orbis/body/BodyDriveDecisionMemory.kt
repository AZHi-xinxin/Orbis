package me.rerere.rikkahub.data.orbis.body

import me.rerere.ai.ui.HostUserAddress
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

@Serializable data class BodyDriveReminder(val ruleId: String, val prompt: String)

/** Actual terminal choices only. This contains no invented reason or claim of completed action. */
@Serializable data class BodyDriveDecisionMemory(
    val eventId: String, val assistantId: String, val conversationId: String,
    val at: Long, val decision: String, val reminders: List<BodyDriveReminder>,
    val decidedAt: Long? = null, val origin: String = "live",
) {
    init {
        require(listOf(eventId, assistantId, conversationId).all { UUID.fromString(it).toString() == it })
        require(at > 0 && (decidedAt == null || decidedAt >= at))
        require(decision in setOf("NO_ACTION", "CONTINUE", "PAT") && origin in setOf("live", "existing_receipt"))
        require(reminders.size in 1..64 && reminders.map { it.ruleId }.distinct().size == reminders.size)
        require(reminders.all { UUID.fromString(it.ruleId).toString() == it.ruleId && it.prompt.isNotBlank() && it.prompt.length <= 4000 })
    }
}

internal fun bodyDriveMemoryReport(records: List<BodyDriveDecisionMemory>, address: HostUserAddress = HostUserAddress()): String? {
    if (records.isEmpty()) return null
    val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
    val recent = records.sortedByDescending { it.at }.take(8).reversed()
    return "【我的私人驱动经历】\n" + recent.joinToString("\n") { record ->
        val excerpt = record.reminders.first().prompt.replace(Regex("\\s+"), " ").take(64)
        "${time.format(Instant.ofEpochMilli(record.at))} #${record.eventId.replace("-", "").take(12)}：" +
            "收到${record.reminders.size}条提醒（摘录：${kotlinx.serialization.json.JsonPrimitive(excerpt)}），" +
            when (record.decision) {
                "NO_ACTION" -> "我选择保持安静。"
                "PAT" -> "我选择只拍一拍。"
                else -> "我选择继续行动。"
            }
    } + ""
}

internal fun bodyDriveActionPrompt(reminders: String, address: HostUserAddress = HostUserAddress()): String = """【私人驱动·正常行动阶段】
你已在刚才的隐藏判断中选择继续行动。判断已结束，本轮无需再次输出 CONTINUE 或 NO_ACTION。
现在回到原窗口，可按原有权限使用工具，自主决定怎么做；若与${address.human}交流，请正常说话。下列是本次提醒原文，其中只针对隐藏判断阶段的输出格式要求已完成。

$reminders

当前阶段：正常行动。""".trimIndent()
