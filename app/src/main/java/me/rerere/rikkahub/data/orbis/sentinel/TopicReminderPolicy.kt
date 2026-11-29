package me.rerere.rikkahub.data.orbis.sentinel

import java.time.Instant
import java.time.ZoneId
import java.util.UUID

const val TOPIC_REMINDER_PROMPT = "如果今天没什么话题，可以去话题市场看看，有没有什么好玩的，带回来和人类一起玩。你可以挑一张喜欢的，也可以先收藏，等想聊的时候再说。\n话题入口：orbis_topics(action=browse)，按需read；公共纸条只是参考素材。无需每天凑话题。"
fun topicReminderId(assistant: String): String = UUID.nameUUIDFromBytes("orbis-topic-reminder:$assistant".toByteArray()).toString()
fun topicReminderMarker(rule: OrbisSentinelRule) = "[话题提醒版本:${rule.topicRevision}]"

/** Persist a future minute, not an already elapsed random point in today's window. */
internal fun planTopicReminder(rule: OrbisSentinelRule, now: Long, random: (Long) -> Long): OrbisSentinelRule {
    val zone = sentinelZone(rule.timezone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val saved = rule.policy.dailyScheduledAtMs
    // Keep today's sampled occurrence even when paused, restarted or the zone changes.
    if (saved != null && (saved > now || rule.policy.dailyDate == today.toString())) return rule
    for (add in 0L..7L) {
        val day = today.plusDays(add)
        if (day.toString() == rule.policy.lastOccurrenceKey) continue
        val candidates = (0..1439).asSequence().map {
            day.atStartOfDay().plusMinutes(it.toLong()).atZone(zone).toInstant().toEpochMilli()
        }.filter { it > now && (rule.lastFiredAtMs == null || it - rule.lastFiredAtMs >= 20*60*60*1000L) &&
            sentinelInsideLocalWindow(it,rule.dailyAtLocal,rule.dailyWindowEndLocal,rule.timezone) &&
            !sentinelInsideLocalWindow(it,rule.quietStartLocal,rule.quietEndLocal,rule.timezone)
        }.toList()
        if (candidates.isNotEmpty()) {
            val index = random(candidates.size.toLong()).also { require(it in 0 until candidates.size) }.toInt()
            return rule.copy(policy=rule.policy.copy(dailyDate=day.toString(),dailyTimezone=zone.id,dailyScheduledAtMs=candidates[index]))
        }
    }
    return rule
}

internal fun topicReminderWithinWindow(rule: OrbisSentinelRule, now: Long): Boolean =
    sentinelInsideLocalWindow(now,rule.dailyAtLocal,rule.dailyWindowEndLocal,rule.timezone) &&
        !sentinelInsideLocalWindow(now,rule.quietStartLocal,rule.quietEndLocal,rule.timezone)

internal fun topicReminderEventValid(rule: OrbisSentinelRule, text: String, occurred: Long, now: Long): Boolean {
    val zone=sentinelZone(rule.timezone)
    return rule.enabled && text.contains(topicReminderMarker(rule)) && topicReminderWithinWindow(rule,now) &&
        Instant.ofEpochMilli(occurred).atZone(zone).toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
}
