package me.rerere.rikkahub.data.orbis.sentinel

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.orbis.body.BodyDeviceCondition
import me.rerere.rikkahub.data.orbis.body.BodyDeviceScreen
import me.rerere.rikkahub.data.orbis.body.BodyDeviceTimeline
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Per-assistant human-controlled wakeup refusal policy (14588).
 * AI can read this mode, never modify it.
 * Applies to agreement, screen_unlock, and human_pat; body_drive keeps its own refusable flow.
 */
@Serializable
enum class OrbisWakeupRefusalMode {
    /** Tier 1 (default): preserve existing behavior — always act normally, no hidden judgment. */
    @SerialName("must_reply") MUST_REPLY,
    /** Tier 2: hidden judgment with CONTINUE or PAT only (no silent NO_ACTION). */
    @SerialName("pat_or_reply") PAT_OR_REPLY,
    /** Tier 3: hidden judgment with CONTINUE, PAT, or NO_ACTION; AI-authored deadlines apply here. */
    @SerialName("can_refuse") CAN_REFUSE,
}

internal enum class HiddenWakeupChoice {
    CONTINUE,
    PAT,
    NO_ACTION,
}

/**
 * AI-authored optional refusal, forced-wake deadline, conflict protection, and stale-rule alert
 * parameters (14581). Host provides zero default numeric thresholds — every threshold is set by AI.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class SentinelRefusalConfig(
    /** Null follows assistant human mode; explicit false forces direct wake for this specific rule. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val refusable: Boolean? = null,
    /** Force wake (skip hidden judgment) when continuous silence reaches X hours (tier 3 only). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val deadlineMaxSilenceHours: Double? = null,
    /** Force wake after N consecutive NO_ACTION choices (tier 3 only). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val deadlineMaxConsecutiveQuiet: Int? = null,
    /** Force wake if zero qualifying AI actions occurred during this daytime HH:mm..HH:mm window. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val deadlineDaytimeWindowStart: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val deadlineDaytimeWindowEnd: String? = null,
    /** Optional conflict protection delay (minutes) before disabling or relaxing deadlines takes effect. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val conflictProtectionDelayMinutes: Int? = null,
    /** Optional self-check alert when this rule stays disabled or unarmed longer than X hours. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val staleAlertHours: Double? = null,
) {
    fun hasAnyDeadline(): Boolean =
        deadlineMaxSilenceHours != null ||
            deadlineMaxConsecutiveQuiet != null ||
            (deadlineDaytimeWindowStart != null && deadlineDaytimeWindowEnd != null)
}

/** Pending delayed change scheduled by conflict protection (14581). Can be withdrawn before [effectiveAtMs]. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class PendingSentinelRelaxation(
    val requestedAtMs: Long,
    val effectiveAtMs: Long,
    /** "disable" | "relax" | "delete" */
    val action: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val targetEnabled: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val targetRefusalConfig: SentinelRefusalConfig? = null,
)

internal fun validateSentinelRefusalConfig(config: SentinelRefusalConfig?) {
    if (config == null) return
    config.deadlineMaxSilenceHours?.let {
        require(it.isFinite() && it in 0.25..720.0) { "invalid_sentinel_deadline_silence" }
    }
    config.deadlineMaxConsecutiveQuiet?.let {
        require(it in 1..200) { "invalid_sentinel_deadline_quiet_count" }
    }
    require((config.deadlineDaytimeWindowStart == null) == (config.deadlineDaytimeWindowEnd == null)) {
        "invalid_sentinel_deadline_window"
    }
    if (config.deadlineDaytimeWindowStart != null && config.deadlineDaytimeWindowEnd != null) {
        val start = sentinelMinute(config.deadlineDaytimeWindowStart)
        val end = sentinelMinute(config.deadlineDaytimeWindowEnd, allowEndOfDay = true)
        require(end > start) { "invalid_sentinel_deadline_window" }
    }
    config.conflictProtectionDelayMinutes?.let {
        require(it in 1..10080) { "invalid_sentinel_conflict_delay" }
    }
    config.staleAlertHours?.let {
        require(it.isFinite() && it in 0.5..720.0) { "invalid_sentinel_stale_alert_hours" }
    }
}

/**
 * Returns true if changing [oldRule] to [candidate] disables the rule, loosens any deadline,
 * or removes/shortens conflict protection itself.
 */
internal fun isSentinelRelaxationEdit(oldRule: OrbisSentinelRule, candidate: OrbisSentinelRule): Boolean {
    val oldCfg = oldRule.refusalConfig ?: return false
    val delay = oldCfg.conflictProtectionDelayMinutes ?: return false
    if (delay <= 0) return false
    if (oldRule.enabled && !candidate.enabled) return true
    val newCfg = candidate.refusalConfig
    if (newCfg == null) {
        return oldCfg.hasAnyDeadline() || delay > 0
    }
    val newDelay = newCfg.conflictProtectionDelayMinutes
    if (newDelay == null || newDelay < delay) return true
    oldCfg.deadlineMaxSilenceHours?.let { oldH ->
        val newH = newCfg.deadlineMaxSilenceHours
        if (newH == null || newH > oldH) return true
    }
    oldCfg.deadlineMaxConsecutiveQuiet?.let { oldN ->
        val newN = newCfg.deadlineMaxConsecutiveQuiet
        if (newN == null || newN > oldN) return true
    }
    if (oldCfg.deadlineDaytimeWindowStart != null && oldCfg.deadlineDaytimeWindowEnd != null) {
        if (newCfg.deadlineDaytimeWindowStart == null || newCfg.deadlineDaytimeWindowEnd == null) return true
        val oldSpan = sentinelMinute(oldCfg.deadlineDaytimeWindowEnd, true) - sentinelMinute(oldCfg.deadlineDaytimeWindowStart)
        val newSpan = sentinelMinute(newCfg.deadlineDaytimeWindowEnd, true) - sentinelMinute(newCfg.deadlineDaytimeWindowStart)
        if (newSpan < oldSpan) return true
    }
    return false
}

internal data class WakeupDeadlineHit(
    val code: String,
    val description: String,
    val dateKey: String,
)

/**
 * Evaluates AI-authored forced-wake deadlines (14581).
 * Only called when the assistant's human tier is [OrbisWakeupRefusalMode.CAN_REFUSE].
 */
internal fun evaluateWakeupDeadline(
    config: SentinelRefusalConfig?,
    nowMs: Long,
    zone: ZoneId,
    lastAiSpokeAtMs: Long,
    lastAiPatAtMs: Long,
    consecutiveQuietCount: Int,
    patCountsForDeadline: Boolean,
    lastForcedDaytimeDate: String?,
): WakeupDeadlineHit? {
    if (config == null || !config.hasAnyDeadline()) return null
    val effectiveLastActionMs = if (patCountsForDeadline) maxOf(lastAiSpokeAtMs, lastAiPatAtMs) else lastAiSpokeAtMs
    val todayKey = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().toString()

    config.deadlineMaxConsecutiveQuiet?.let { limit ->
        if (consecutiveQuietCount >= limit) {
            return WakeupDeadlineHit(
                code = "max_consecutive_quiet",
                description = "已连续安静 $consecutiveQuietCount 次（达到自设底线 $limit 次）",
                dateKey = todayKey,
            )
        }
    }

    config.deadlineMaxSilenceHours?.let { maxHours ->
        val thresholdMs = (maxHours * 3_600_000.0).roundToLong().coerceAtLeast(1L)
        if (effectiveLastActionMs > 0L && nowMs >= effectiveLastActionMs && nowMs - effectiveLastActionMs >= thresholdMs) {
            val actualHours = ((nowMs - effectiveLastActionMs) / 360_000L) / 10.0
            return WakeupDeadlineHit(
                code = "max_silence_hours",
                description = "已连续沉默约 ${actualHours} 小时（达到自设底线 ${maxHours} 小时）",
                dateKey = todayKey,
            )
        }
    }

    val startStr = config.deadlineDaytimeWindowStart
    val endStr = config.deadlineDaytimeWindowEnd
    if (startStr != null && endStr != null) {
        val slot = sentinelDailySlot(nowMs, startStr, endStr, zone.id)
        if (lastForcedDaytimeDate != slot.date && nowMs >= slot.endMs) {
            val hadActionInWindow = effectiveLastActionMs in slot.startMs..nowMs
            if (!hadActionInWindow) {
                return WakeupDeadlineHit(
                    code = "daytime_window_empty",
                    description = "今日 $startStr–$endStr 时段内尚无有效发言（达到自设时段底线）",
                    dateKey = slot.date,
                )
            }
        }
    }
    return null
}

/**
 * Pure detector for [OrbisSentinelType.SCREEN_UNLOCK] ("刚解锁", 14581):
 * matches when phone is currently unlocked after an uninterrupted [BodyDeviceScreen.SCREEN_OFF]
 * streak of at least [minScreenOffMs] (allowing intermediate [BodyDeviceScreen.SCREEN_ON_LOCKED]).
 * Returns the exact unlock epoch ms, or null if not freshly unlocked.
 */
internal fun detectRecentScreenUnlock(
    timeline: BodyDeviceTimeline?,
    minScreenOffMs: Long,
    baselineMs: Long,
    lastOccurrenceKey: String?,
    nowMs: Long,
    maxFreshnessMs: Long = 10 * 60_000L,
): Long? {
    if (timeline == null || timeline.segments.isEmpty() || minScreenOffMs <= 0L) return null
    val unlockedCond = BodyDeviceCondition(states = listOf(BodyDeviceScreen.UNLOCKED_ORBIS, BodyDeviceScreen.UNLOCKED_OTHER))
    val unlockAt = timeline.matchStreakStart(unlockedCond, nowMs) ?: return null
    if (unlockAt < baselineMs || unlockAt > nowMs) return null
    if (nowMs - unlockAt > maxFreshnessMs) return null
    val occKey = "unlock:$unlockAt"
    if (lastOccurrenceKey == occKey) return null

    // Walk backward from unlockAt through optional SCREEN_ON_LOCKED hops to locate the immediately preceding SCREEN_OFF streak.
    val segs = timeline.segments
    var idx = -1
    for (i in segs.indices) {
        if (segs[i].startAt < unlockAt) idx = i else break
    }
    if (idx < 0) return null
    // Skip any intermediate SCREEN_ON_LOCKED immediately before unlock
    while (idx >= 0 && segs[idx].snapshot.screen == BodyDeviceScreen.SCREEN_ON_LOCKED) {
        idx--
    }
    if (idx < 0 || segs[idx].snapshot.screen != BodyDeviceScreen.SCREEN_OFF) return null
    val offEnd = segs.getOrNull(idx + 1)?.startAt?.coerceAtMost(unlockAt) ?: unlockAt
    var offStart = segs[idx].startAt
    var j = idx - 1
    while (j >= 0 && segs[j].snapshot.screen == BodyDeviceScreen.SCREEN_OFF) {
        offStart = segs[j].startAt
        j--
    }
    val screenOffDurationMs = (offEnd - offStart).coerceAtLeast(0L)
    return if (screenOffDurationMs >= minScreenOffMs) unlockAt else null
}

internal data class RecentAiPatSnippet(
    val atMs: Long,
    val target: String,
    val note: String?,
)

/** Objective host facts attached to hidden judgment (14581 + 14586 + 14588). */
internal data class HiddenJudgmentFacts(
    val nowMs: Long,
    val zone: ZoneId = ZoneId.systemDefault(),
    val screenState: String? = null,
    val charging: Boolean? = null,
    val lastHumanMessageMs: Long? = null,
    val inQuietHours: Boolean? = null,
    val consecutiveQuietCount: Int = 0,
    val recentAiPats: List<RecentAiPatSnippet> = emptyList(),
    val spokeSinceLastHuman: Int = 0,
    val patSinceLastHuman: Int = 0,
    val quietSinceLastHuman: Int = 0,
    val humanWakeupMode: OrbisWakeupRefusalMode = OrbisWakeupRefusalMode.CAN_REFUSE,
    val allowedChoices: Set<HiddenWakeupChoice> = setOf(HiddenWakeupChoice.CONTINUE, HiddenWakeupChoice.PAT, HiddenWakeupChoice.NO_ACTION),
    val sourceKind: String = "agreement", // "body_drive" | "agreement" | "screen_unlock" | "human_pat"
)

internal fun screenStateChineseLabel(screen: String?): String = when (screen) {
    BodyDeviceScreen.SCREEN_OFF -> "息屏"
    BodyDeviceScreen.SCREEN_ON_LOCKED -> "亮屏（锁屏中）"
    BodyDeviceScreen.UNLOCKED_ORBIS -> "已解锁（正在 Orbis 中）"
    BodyDeviceScreen.UNLOCKED_OTHER -> "已解锁（在别的应用中）"
    else -> "未知"
}

internal fun wakeupRefusalModeLabel(mode: OrbisWakeupRefusalMode): String = when (mode) {
    OrbisWakeupRefusalMode.MUST_REPLY -> "必须回复"
    OrbisWakeupRefusalMode.PAT_OR_REPLY -> "可以只拍一拍"
    OrbisWakeupRefusalMode.CAN_REFUSE -> "可以拒绝"
}

internal fun formatRelativeElapsedMinutes(nowMs: Long, pastMs: Long?): String {
    if (pastMs == null || pastMs <= 0L || nowMs < pastMs) return "未知"
    val totalMinutes = (nowMs - pastMs) / 60_000L
    return when {
        totalMinutes < 1L -> "刚刚（不足 1 分钟）"
        totalMinutes < 60L -> "${totalMinutes} 分钟前"
        else -> {
            val hours = totalMinutes / 60L
            val mins = totalMinutes % 60L
            if (mins == 0L) "${hours} 小时前" else "${hours} 小时 ${mins} 分钟前"
        }
    }
}

internal fun formatHiddenJudgmentFactsBlock(facts: HiddenJudgmentFacts): String {
    val timeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm (EEE)", Locale.CHINA).withZone(facts.zone)
    val shortTimeFmt = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(facts.zone)
    return buildString {
        appendLine("【当前客观事实】")
        appendLine("- 当地时间：${timeFmt.format(Instant.ofEpochMilli(facts.nowMs))}")
        appendLine("- 屏幕状态：${screenStateChineseLabel(facts.screenState)}")
        appendLine("- 充电状态：${when (facts.charging) { true -> "正在充电"; false -> "未充电"; null -> "未知" }}")
        appendLine("- 距她上一条消息：${formatRelativeElapsedMinutes(facts.nowMs, facts.lastHumanMessageMs)}")
        facts.inQuietHours?.let { appendLine("- 当前是否在静默时段：${if (it) "是" else "否"}") }
        appendLine("- 当前连续安静次数：${facts.consecutiveQuietCount} 次")
        appendLine("- 自她上次出声以来：你已说话 ${facts.spokeSinceLastHuman} 次、拍一拍 ${facts.patSinceLastHuman} 次、安静 ${facts.quietSinceLastHuman} 次")
        if (facts.sourceKind != "body_drive") {
            appendLine("- 人类当前唤醒档位：${wakeupRefusalModeLabel(facts.humanWakeupMode)}")
        }
        if (facts.recentAiPats.isNotEmpty()) {
            appendLine("- 你最近 ${facts.recentAiPats.size} 次拍一拍原文（供自察，避免重复打卡）：")
            facts.recentAiPats.forEach { pat ->
                val targetStr = if (pat.target == "self" || pat.target == "ai") "自己" else "她"
                val noteStr = pat.note?.takeIf { it.isNotBlank() }?.let { "「$it」" } ?: "（无附言）"
                appendLine("  · ${shortTimeFmt.format(Instant.ofEpochMilli(pat.atMs))} 拍了拍$targetStr$noteStr")
            }
        }
    }.trimEnd()
}

internal fun parseHiddenWakeupChoice(raw: String?, allowed: Set<HiddenWakeupChoice>): HiddenWakeupChoice? {
    val token = raw?.trim()?.uppercase(Locale.ROOT) ?: return null
    val parsed = when (token) {
        "CONTINUE", "SHOULD_SPEAK" -> HiddenWakeupChoice.CONTINUE
        "PAT" -> HiddenWakeupChoice.PAT
        "NO_ACTION" -> HiddenWakeupChoice.NO_ACTION
        else -> return null
    }
    return parsed.takeIf { it in allowed }
}
