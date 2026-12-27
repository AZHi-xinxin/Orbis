package me.rerere.rikkahub.data.orbis

import android.content.Context
import com.lover.connect.AndroidCompanionAlarms
import com.lover.connect.DueAnniversaryReminder
import com.lover.connect.readDueAnniversaryReminders
import me.rerere.rikkahub.data.orbis.character.openCharacterStore
import me.rerere.rikkahub.data.orbis.schedule.OrbisScheduleEntry
import me.rerere.rikkahub.data.orbis.schedule.OrbisScheduleStore
import me.rerere.rikkahub.data.orbis.schedule.entriesOn
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal data class TodayAlarmBrief(
    val hour: Int,
    val minute: Int,
    val message: String,
    val triggerAtMs: Long,
    val state: String = "scheduled_unverified",
)

internal data class TodayCareSummary(
    val date: LocalDate,
    val lines: List<String>,
    val aiNote: String?,
    val alarmCount: Int,
    val scheduleCount: Int,
    val anniversaryCount: Int,
    val showOnWidget: Boolean,
) {
    val isEmpty: Boolean get() = lines.isEmpty()

    /** Compact multi-line text suitable for desktop widget display (fits existing greeting paginator). */
    fun widgetText(maxChars: Int = 120): String {
        val joined = lines.joinToString("\n").trim()
        if (joined.length <= maxChars) return joined
        return joined.take(maxChars - 1) + "…"
    }
}

/**
 * Pure local aggregator for 「我替你记着的事」: condenses today's AI care note, active alarms,
 * schedules and due anniversaries into 1–4 short plain-Chinese lines with zero extra Token cost.
 */
internal fun buildTodayCareSummary(
    today: LocalDate,
    aiNote: String?,
    aiNoteDate: String?,
    alarms: List<TodayAlarmBrief>,
    schedules: List<OrbisScheduleEntry>,
    anniversaries: List<DueAnniversaryReminder>,
    showOnWidget: Boolean = false,
): TodayCareSummary {
    val cleanAiNote = aiNote?.trim()?.takeIf { it.isNotEmpty() && aiNoteDate == today.toString() }
    val lines = mutableListOf<String>()

    if (cleanAiNote != null) {
        lines += "叮嘱：$cleanAiNote"
    }
    if (alarms.isNotEmpty()) {
        val sorted = alarms.sortedBy { it.triggerAtMs }
        val preview = sorted.take(2).joinToString("、") { alarm ->
            val time = "%02d:%02d".format(alarm.hour, alarm.minute)
            val label = alarm.message.trim().take(12)
            val statusTag = when (alarm.state) {
                "permission_blocked" -> "（缺权限）"
                "registration_missing" -> "（未登记）"
                "restore_unconfirmed", "schedule_unknown", "cancel_unknown" -> "（待核对）"
                "ringing" -> "（响铃中）"
                else -> ""
            }
            if (label.isNotEmpty()) "$time $label$statusTag" else "$time$statusTag"
        }
        val extra = if (sorted.size > 2) " 等${sorted.size}个" else ""
        lines += "闹钟：$preview$extra"
    }
    if (schedules.isNotEmpty()) {
        val preview = schedules.take(2).joinToString("、") { entry ->
            val timePrefix = if (!entry.details.allDay && !entry.details.startTime.isNullOrBlank()) {
                "${entry.details.startTime} "
            } else ""
            val mark = if (entry.details.important) "★" else ""
            "$mark$timePrefix${entry.details.title.trim().take(14)}"
        }
        val extra = if (schedules.size > 2) " 等${schedules.size}项" else ""
        lines += "日程：$preview$extra"
    }
    if (anniversaries.isNotEmpty()) {
        val first = anniversaries.first()
        val countdown = if (first.daysRemaining == 0) "就是今天" else "还有${first.daysRemaining}天"
        val extra = if (anniversaries.size > 1) " 等${anniversaries.size}个" else ""
        lines += "纪念日：${first.name.take(12)} $countdown$extra"
    }

    return TodayCareSummary(
        date = today,
        lines = lines.take(4),
        aiNote = cleanAiNote,
        alarmCount = alarms.size,
        scheduleCount = schedules.size,
        anniversaryCount = anniversaries.size,
        showOnWidget = showOnWidget,
    )
}

internal suspend fun loadTodayCareSummary(
    context: Context,
    assistantId: String?,
    today: LocalDate = LocalDate.now(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): TodayCareSummary {
    val appContext = context.applicationContext
    val presentation = assistantId?.let { owner ->
        runCatching { openCharacterStore(appContext, owner).read().presentation }.getOrNull()
    }
    val todayAlarms = runCatching {
        val snap = AndroidCompanionAlarms(appContext).querySnapshot(includeHistory = false)
        val arr = snap.optJSONArray("alarms")
        if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { idx ->
            val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
            val triggerAt = obj.optLong("trigger_at_ms", 0L)
            val triggerDate = Instant.ofEpochMilli(triggerAt).atZone(zoneId).toLocalDate()
            if (triggerDate != today) return@mapNotNull null
            TodayAlarmBrief(
                hour = obj.optInt("hour", 0),
                minute = obj.optInt("minute", 0),
                message = obj.optString("message", ""),
                triggerAtMs = triggerAt,
                state = obj.optString("state", "scheduled_unverified"),
            )
        }
    }.getOrDefault(emptyList())

    val todaySchedules = runCatching {
        OrbisScheduleStore.open(appContext).load().entriesOn(today)
    }.getOrDefault(emptyList())

    val dueAnniversaries = runCatching {
        readDueAnniversaryReminders(appContext, today)
    }.getOrDefault(emptyList())

    return buildTodayCareSummary(
        today = today,
        aiNote = presentation?.todayNote,
        aiNoteDate = presentation?.todayNoteDate,
        alarms = todayAlarms,
        schedules = todaySchedules,
        anniversaries = dueAnniversaries,
        showOnWidget = presentation?.showTodayNoteOnWidget == true,
    )
}
