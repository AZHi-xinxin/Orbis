package me.rerere.rikkahub.data.orbis.sentinel

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal val anchoredSentinelTypes = setOf(OrbisSentinelType.INTERVAL, OrbisSentinelType.SCREEN_OBSERVATION)
private const val MAX_SENTINEL_TIME = 253402300799999L

/** Resume/configuration establishes the anchor. Delivery acknowledgements never move it. */
internal fun sentinelIntervalNext(rule: OrbisSentinelRule, resumedAtMs: Long? = null): Long {
    val anchor = maxOf(rule.scheduleSinceMs, resumedAtMs ?: 0)
    val interval = checkNotNull(rule.intervalMs)
    val consumed = rule.policy.intervalConsumedThroughMs ?: maxOf(rule.lastFiredAtMs ?: 0, rule.policy.lastEvaluatedAtMs ?: 0)
    val steps = (maxOf(anchor, consumed) - anchor) / interval + 1
    return if (steps > (MAX_SENTINEL_TIME - anchor) / interval) MAX_SENTINEL_TIME else anchor + steps * interval
}

internal fun sentinelTimestamp(time: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX '['VV']'").format(Instant.ofEpochMilli(time).atZone(zone))

internal fun sentinelDelayText(delay: Long): String {
    val seconds = delay.coerceAtLeast(0) / 1000
    return when {
        seconds >= 3600 -> "${seconds / 3600}小时${seconds % 3600 / 60}分${seconds % 60}秒"
        seconds >= 60 -> "${seconds / 60}分${seconds % 60}秒"
        else -> "${seconds}秒"
    }
}

internal fun OrbisSentinelExecution.timingSummary(): String {
    if (status == OrbisSentinelExecutionStatus.SKIPPED)
        return "跳过 ${skippedCount} 个计划点 · ${sentinelTimestamp(scheduledAtMs ?: createdAtMs)} 至 ${sentinelTimestamp(scheduledUntilMs ?: createdAtMs)}"
    val planned = scheduledAtMs
    val received = receivedAtMs ?: updatedAtMs.takeIf { status == OrbisSentinelExecutionStatus.ACCEPTED }
    val delay = received?.let { (it - (planned ?: createdAtMs)).coerceAtLeast(0) }
    return buildString {
        append(if (planned != null) "原定 ${sentinelTimestamp(planned)}" else "生成 ${sentinelTimestamp(createdAtMs)}（旧记录未保存计划时刻）")
        if (received != null) append("；收件箱接收 ${sentinelTimestamp(received)}；延迟 ${sentinelDelayText(delay!!)}")
        observedAtMs?.let { append("；实际观察 ${sentinelTimestamp(it)}") }
    }
}

/** Keep synthesized receipts within the same persisted event-ID limit as original events. */
internal fun sentinelSkippedEventId(eventId: String): String =
    ("skipped:" + eventId).takeIf { it.length <= 180 }
        ?: "skipped:" + java.util.UUID.nameUUIDFromBytes(eventId.toByteArray(Charsets.UTF_8))
