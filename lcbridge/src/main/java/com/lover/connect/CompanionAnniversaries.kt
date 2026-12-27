package com.lover.connect

import java.time.LocalDate
import java.time.MonthDay
import java.time.temporal.ChronoUnit
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

val ANNIVERSARY_REMINDER_PRESETS: List<Int> = listOf(30, 15, 7, 1, 0)
const val ANNIVERSARY_REMINDER_MAX_COUNT = 12

data class AnniversaryItem(
    val name: String,
    val date: String,
    val type: String,
    val pinned: Boolean = false,
    val repeatYearly: Boolean = false,
    internal val sourceFingerprint: String? = null,
    val reminderDays: List<Int> = emptyList(),
)

data class DueAnniversaryReminder(
    val name: String,
    val date: String,
    val type: String,
    val occurrence: LocalDate,
    val daysRemaining: Int,
    val yearsMilestone: Int? = null,
)

fun normalizeAnniversaryReminderDays(raw: Collection<Int>): List<Int> {
    val clean = raw.distinct().sortedDescending()
    require(clean.size <= ANNIVERSARY_REMINDER_MAX_COUNT && clean.all { it in 0..365 }) {
        "anniversary_reminder_days_invalid"
    }
    return clean
}

fun anniversaryReminderLabel(days: Int): String = if (days == 0) "当天" else "提前 $days 天"

fun anniversaryReminderSummary(days: List<Int>): String =
    if (days.isEmpty()) "不提前提醒" else days.sortedDescending().joinToString("、", transform = ::anniversaryReminderLabel)

internal data class CountupAnnualMilestone(
    val occurrence: LocalDate,
    val daysRemaining: Long,
    val yearsMilestone: Int,
)

/**
 * Computes the next annual milestone (1st anniversary and onward) for a countup anniversary.
 * MonthDay.atYear maps February 29 to February 28 in non-leap years.
 * Returns null only for extreme years beyond LocalDate.MAX (year 9999).
 */
internal fun nextCountupAnnualMilestone(start: LocalDate, today: LocalDate): CountupAnnualMilestone? {
    val startNextYear = start.year + 1
    if (startNextYear > 9999) return null
    val monthDay = MonthDay.from(start)
    val initialYear = maxOf(today.year, startNextYear)
    if (initialYear > 9999) return null
    var occurrence = monthDay.atYear(initialYear)
    if (occurrence.isBefore(today)) {
        if (occurrence.year >= 9999) return null
        occurrence = monthDay.atYear(occurrence.year + 1)
    }
    val years = occurrence.year - start.year
    if (years < 1) return null
    return CountupAnnualMilestone(
        occurrence = occurrence,
        daysRemaining = ChronoUnit.DAYS.between(today, occurrence),
        yearsMilestone = years,
    )
}

/**
 * Evaluates which local anniversaries have an opted-in countdown reminder due on [today].
 * - countdown: matches exact remaining days (supports both one-off and repeatYearly).
 * - countup: matches remaining days until the next annual milestone (1st anniversary and onward).
 */
fun dueAnniversaryReminders(items: List<AnniversaryItem>, today: LocalDate): List<DueAnniversaryReminder> =
    items.mapNotNull { item ->
        if (item.reminderDays.isEmpty()) return@mapNotNull null
        val start = runCatching { LocalDate.parse(normalizeDate(item.date) ?: return@mapNotNull null) }.getOrNull()
            ?: return@mapNotNull null
        if (item.type == "countdown") {
            val timing = anniversaryTiming(item, today)
            val remaining = timing.days
            if (remaining in 0L..365L && remaining.toInt() in item.reminderDays) {
                DueAnniversaryReminder(
                    name = sanitizeAnniversaryDisplayName(item.name),
                    date = item.date,
                    type = item.type,
                    occurrence = timing.occurrence,
                    daysRemaining = remaining.toInt(),
                )
            } else null
        } else {
            val milestone = nextCountupAnnualMilestone(start, today) ?: return@mapNotNull null
            if (milestone.daysRemaining in 0L..365L && milestone.daysRemaining.toInt() in item.reminderDays) {
                DueAnniversaryReminder(
                    name = sanitizeAnniversaryDisplayName(item.name),
                    date = item.date,
                    type = item.type,
                    occurrence = milestone.occurrence,
                    daysRemaining = milestone.daysRemaining.toInt(),
                    yearsMilestone = milestone.yearsMilestone,
                )
            } else null
        }
    }.sortedWith(compareBy<DueAnniversaryReminder> { it.daysRemaining }.thenBy { it.name })

/** Calendar dates, not elapsed 24-hour intervals: DST and time of day cannot lose a day. */
internal data class AnniversaryTiming(val days: Long, val occurrence: LocalDate)

internal fun anniversaryTiming(item: AnniversaryItem, today: LocalDate): AnniversaryTiming {
    val start = LocalDate.parse(normalizeDate(item.date) ?: error("invalid_date"))
    if (item.type == "countup") return AnniversaryTiming(ChronoUnit.DAYS.between(start, today) + 1, start)
    var occurrence = start
    if (item.repeatYearly) {
        // MonthDay.atYear maps February 29 to February 28 in non-leap years.
        val monthDay = MonthDay.from(start)
        occurrence = monthDay.atYear(maxOf(today.year, start.year))
        if (occurrence.isBefore(today)) occurrence = monthDay.atYear(occurrence.year + 1)
    }
    return AnniversaryTiming(ChronoUnit.DAYS.between(today, occurrence), occurrence)
}

/** The same human-readable calculation is used by the phone and both tool transports. */
internal fun anniversaryDisplay(item: AnniversaryItem, today: LocalDate): String {
    val timing = anniversaryTiming(item, today)
    if (item.type == "countup") {
        if (timing.days <= 0) return "${item.date} · 还有 ${1 - timing.days} 天开始"
        val milestone = nextCountupAnnualMilestone(timing.occurrence, today)
        val milestoneSuffix = when {
            milestone == null -> ""
            milestone.daysRemaining == 0L -> " · 今天满 ${milestone.yearsMilestone} 周年"
            else -> " · 距 ${milestone.yearsMilestone} 周年还有 ${milestone.daysRemaining} 天"
        }
        return "${item.date} · 第 ${timing.days} 天$milestoneSuffix"
    }
    val count = when {
        timing.days == 0L -> "就是今天（0 天）"
        timing.days > 0 -> "还剩 ${timing.days} 天"
        else -> "已过 ${-timing.days} 天"
    }
    return if (item.repeatYearly)
        "${item.date} · 每年重复 · 下次 ${timing.occurrence} · $count"
    else "${item.date} · $count"
}

fun normalizeDate(input: String): String? = try {
    val parts = input.trim().split("-")
    if (parts.size != 3) null else {
        val year = parts[0].toInt()
        require(year in 1..9999)
        LocalDate.of(year, parts[1].toInt(), parts[2].toInt()).toString()
    }
} catch (_: Exception) { null }

internal const val ANNIVERSARY_HELP = "纪念日保存在本机：countup 正计时按原始日期累计，起始日是第1天，不会每年归零，且同步显示距下次周年的天数并支持直接勾选每周年提前提醒（无需 repeat_yearly）；countdown 倒计时默认只按完整日期，开启 repeat_yearly=true 后按下一次月日计算，当天为0天，次日转到下一年，不会早于原始年份开始。2月29日在非闰年按2月28日。年度偏好在正计时下保留但不生效。查询与界面使用手机当天日期；这里只记录、计算与在开启提前提醒时于当日聊天中提醒，不自动设闹钟。人类可在“手机与陪伴→本地资料”添加、置顶、删除或修改；AI 可通过 companion_get_anniversary 只读查询，或经工具审批调用 companion_set_anniversary 新增及修改设置（同名同日期保存会更新该条，省略字段保持原值，不支持 AI 删除）。同名同日期有多条时请在界面核对，不猜测覆盖。"

internal data class AnniversarySnapshot(
    val items: List<AnniversaryItem>,
    val error: String? = null,
    val unconfirmed: Boolean = false,
)

fun sanitizeAnniversaryDisplayName(name: String): String =
    Regex("[\\r\\n\\p{Cntrl}]+").replace(name, " ").trim().ifEmpty { "未命名纪念日" }

internal data class AnniversaryMutation(
    val ok: Boolean,
    val changed: Boolean = false,
    val error: String? = null,
    val outcome: String = if (ok) "completed" else "not_started",
    val item: AnniversaryItem? = null,
)

internal fun anniversaryErrorMessage(code: String?): String = when (code) {
    "anniversary_data_invalid" -> "纪念日数据无法解析，原记录未改动。"
    "anniversary_ambiguous" -> "同名同日期有多条纪念日，请在界面核对后再修改，未改动记录。"
    "anniversary_changed" -> "纪念日已变化，请查看刷新后的记录再操作。"
    "anniversary_pins_full" -> "置顶数已满（最多3个），请先取消一个。"
    "anniversary_save_unknown" -> "保存结果未确认，请先重新查询，不要直接重试。"
    else -> "名称或日期无效；日期请填如2026-7-10，类型仅countup/countdown。未改动记录。"
}

/** Read fresh for every edit; keep unknown JSON fields and never replace an unreadable library. */
internal class CompanionAnniversaries(
    private val read: () -> String?,
    private val write: (String) -> Boolean,
) {
    private var unconfirmedWriteRaw: String? = null

    fun snapshot(): AnniversarySnapshot = synchronized(lock) {
        val raw = try { read() } catch (_: Exception) {
            return@synchronized AnniversarySnapshot(emptyList(), "anniversary_data_invalid")
        }
        if (unconfirmedWriteRaw != null && raw != unconfirmedWriteRaw) {
            unconfirmedWriteRaw = null
        }
        val isUnconfirmed = unconfirmedWriteRaw != null && raw == unconfirmedWriteRaw
        try { AnniversarySnapshot(items(parse(raw)), unconfirmed = isUnconfirmed) }
        catch (_: Exception) { AnniversarySnapshot(emptyList(), "anniversary_data_invalid", unconfirmed = isUnconfirmed) }
    }

    fun query(today: LocalDate): String {
        val state = snapshot()
        if (state.error != null) return "纪念日解析失败：原记录未改动"
        if (state.items.isEmpty()) return "暂无纪念日，请在手机与陪伴→本地资料添加，或使用 companion_set_anniversary 写入。"
        val body = state.items.joinToString("\n", "纪念日（本机日期 $today）\n") { item ->
            val tags = buildList {
                if (item.pinned) add("已置顶")
                if (item.reminderDays.isNotEmpty()) add("提醒：${anniversaryReminderSummary(item.reminderDays)}")
            }
            val suffix = if (tags.isEmpty()) "" else "（${tags.joinToString("，")}）"
            "${sanitizeAnniversaryDisplayName(item.name)}：${anniversaryDisplay(item, today)}$suffix"
        }
        return if (state.unconfirmed) "$body\n（注意：上次保存尚未确认落盘，重启后可能丢失）" else body
    }

    fun set(
        name: String,
        date: String,
        type: String? = null,
        repeatYearly: Boolean? = null,
        reminderDays: List<Int>? = null,
        pinned: Boolean? = null,
    ): AnniversaryMutation =
        mutate { array ->
            val cleanName = name.trim()
            val cleanDate = normalizeDate(date)
            val cleanReminders = try { reminderDays?.let(::normalizeAnniversaryReminderDays) } catch (_: Exception) {
                return@mutate AnniversaryMutation(false, error = "anniversary_arguments_invalid")
            }
            if (cleanName.isBlank() || cleanName.length > 200 ||
                cleanName.any { it == '\r' || it == '\n' || it.isISOControl() } ||
                cleanDate == null ||
                (type != null && type !in setOf("countup", "countdown"))) return@mutate AnniversaryMutation(false, error = "anniversary_arguments_invalid")
            val current = items(array)
            val matches = current.indices.filter { current[it].name == cleanName && normalizeDate(current[it].date) == cleanDate }
            if (matches.size > 1) return@mutate AnniversaryMutation(false, error = "anniversary_ambiguous")
            val index = matches.singleOrNull()
            val before = index?.let { current[it] }
            if (pinned == true && before?.pinned != true && current.count { it.pinned } >= 3) {
                return@mutate AnniversaryMutation(false, error = "anniversary_pins_full")
            }
            val after = before?.copy(
                type = type ?: before.type,
                repeatYearly = repeatYearly ?: before.repeatYearly,
                pinned = pinned ?: before.pinned,
                reminderDays = cleanReminders ?: before.reminderDays,
            ) ?: AnniversaryItem(
                name = cleanName,
                date = cleanDate,
                type = type ?: "countdown",
                pinned = pinned ?: false,
                repeatYearly = repeatYearly ?: false,
                reminderDays = cleanReminders.orEmpty(),
            )
            if (before == after) return@mutate AnniversaryMutation(true, item = after)
            val obj = index?.let { array.getJSONObject(it) } ?: JSONObject().put("name", cleanName).put("date", cleanDate)
            if (type != null || before == null) obj.put("type", after.type)
            if (repeatYearly != null || before == null) obj.put("repeat_yearly", after.repeatYearly)
            if (pinned != null || (before == null && after.pinned)) obj.put("pinned", after.pinned)
            if (cleanReminders != null) {
                if (cleanReminders.isEmpty()) obj.remove("reminder_days")
                else obj.put("reminder_days", JSONArray(cleanReminders))
            }
            if (index == null) array.put(obj)
            AnniversaryMutation(true, changed = true, item = after)
        }

    fun setJson(args: JSONObject, today: LocalDate): String {
        val name = args.opt("name") as? String ?: ""
        val date = args.opt("date") as? String ?: ""
        val type = if (args.has("type") && !args.isNull("type")) args.opt("type") as? String else null
        val repeatYearly = if (args.has("repeat_yearly") && !args.isNull("repeat_yearly")) {
            args.opt("repeat_yearly") as? Boolean
        } else null
        val pinned = if (args.has("pinned") && !args.isNull("pinned")) {
            args.opt("pinned") as? Boolean
        } else null
        val reminderDays = if (args.has("reminder_days") && !args.isNull("reminder_days")) {
            val arr = args.opt("reminder_days") as? JSONArray
                ?: return anniversaryErrorJson("anniversary_arguments_invalid", "not_started")
            val parsed = ArrayList<Int>(arr.length())
            for (i in 0 until arr.length()) {
                val raw = arr.opt(i)
                if (raw !is Number || !raw.toDouble().isFinite() || raw.toDouble() != raw.toLong().toDouble()) {
                    return anniversaryErrorJson("anniversary_arguments_invalid", "not_started")
                }
                val lv = raw.toLong()
                if (lv !in 0L..365L) return anniversaryErrorJson("anniversary_arguments_invalid", "not_started")
                parsed.add(lv.toInt())
            }
            parsed
        } else null

        val result = set(
            name = name,
            date = date,
            type = type,
            repeatYearly = repeatYearly,
            reminderDays = reminderDays,
            pinned = pinned,
        )
        if (!result.ok || result.item == null) {
            return anniversaryErrorJson(result.error ?: "anniversary_arguments_invalid", result.outcome)
        }
        val item = result.item
        return JSONObject().apply {
            put("ok", true)
            put("outcome", "completed")
            put("changed", result.changed)
            put("item", JSONObject().apply {
                put("name", item.name)
                put("date", item.date)
                put("type", item.type)
                put("repeat_yearly", item.repeatYearly)
                put("pinned", item.pinned)
                put("reminder_days", JSONArray(item.reminderDays))
            })
            put("display", anniversaryDisplay(item, today))
            put("reminder_summary", anniversaryReminderSummary(item.reminderDays))
        }.toString()
    }

    private fun anniversaryErrorJson(code: String, outcome: String): String = JSONObject().apply {
        put("ok", false)
        put("outcome", outcome)
        put("error", JSONObject().put("code", code))
        put("message", anniversaryErrorMessage(code))
    }.toString()

    /** Index plus the full original row fingerprint guards stale edits, including legacy duplicates. */
    fun edit(
        index: Int,
        expected: AnniversaryItem,
        repeatYearly: Boolean? = null,
        pinned: Boolean? = null,
        delete: Boolean = false,
        reminderDays: List<Int>? = null,
    ): AnniversaryMutation = mutate { array ->
        val cleanReminders = try { reminderDays?.let(::normalizeAnniversaryReminderDays) } catch (_: Exception) {
            return@mutate AnniversaryMutation(false, error = "anniversary_arguments_invalid")
        }
        val current = items(array)
        if (current.getOrNull(index) != expected) return@mutate AnniversaryMutation(false, error = "anniversary_changed")
        if (pinned == true && !expected.pinned && current.count { it.pinned } >= 3)
            return@mutate AnniversaryMutation(false, error = "anniversary_pins_full")
        if (delete) {
            array.remove(index)
            return@mutate AnniversaryMutation(true, changed = true)
        }
        val after = expected.copy(
            repeatYearly = repeatYearly ?: expected.repeatYearly,
            pinned = pinned ?: expected.pinned,
            reminderDays = cleanReminders ?: expected.reminderDays,
        )
        if (after == expected) return@mutate AnniversaryMutation(true, item = after)
        val obj = array.getJSONObject(index)
        repeatYearly?.let { obj.put("repeat_yearly", it) }
        pinned?.let { obj.put("pinned", it) }
        cleanReminders?.let { days ->
            if (days.isEmpty()) obj.remove("reminder_days")
            else obj.put("reminder_days", JSONArray(days))
        }
        AnniversaryMutation(true, changed = true, item = after)
    }

    private fun mutate(operation: (JSONArray) -> AnniversaryMutation): AnniversaryMutation = synchronized(lock) {
        val rawBefore = try { read() } catch (_: Exception) {
            return@synchronized AnniversaryMutation(false, error = "anniversary_data_invalid")
        }
        if (unconfirmedWriteRaw != null && rawBefore != unconfirmedWriteRaw) {
            unconfirmedWriteRaw = null
        }
        val hadUnconfirmedInMemory = unconfirmedWriteRaw != null && rawBefore == unconfirmedWriteRaw
        val array = try { parse(rawBefore).also { items(it) } }
        catch (_: Exception) { return@synchronized AnniversaryMutation(false, error = "anniversary_data_invalid") }
        val result = operation(array)
        if (!result.ok) return@synchronized result
        if (!result.changed && !hadUnconfirmedInMemory) return@synchronized result
        val serialized = array.toString()
        val saved = try { write(serialized) } catch (_: Exception) { false }
        if (saved) {
            unconfirmedWriteRaw = null
            result
        } else {
            unconfirmedWriteRaw = serialized
            AnniversaryMutation(false, error = "anniversary_save_unknown", outcome = "unknown")
        }
    }

    companion object {
        // All callers share lc_config in this process; no service/UI lost-update window.
        private val lock = Any()
        private fun parse(raw: String?): JSONArray {
            if (raw == null) return JSONArray()
            val parser = JSONTokener(raw)
            val value = parser.nextValue() as? JSONArray ?: error("invalid_array")
            require(parser.nextClean() == '\u0000')
            return value
        }
        private fun items(array: JSONArray): List<AnniversaryItem> = (0 until array.length()).map { index ->
            val obj = array.getJSONObject(index)
            val name = obj.get("name") as? String ?: error("invalid_name")
            val date = obj.get("date") as? String ?: error("invalid_date")
            require(normalizeDate(date) != null)
            val type = if (obj.has("type")) obj.get("type") as? String ?: error("invalid_type") else "countdown"
            require(type in setOf("countup", "countdown"))
            fun boolean(key: String) = if (obj.has(key)) obj.get(key) as? Boolean ?: error("invalid_boolean") else false
            val reminderDays = if (obj.has("reminder_days") && !obj.isNull("reminder_days")) {
                val arr = obj.get("reminder_days") as? JSONArray ?: error("invalid_reminder_days")
                val parsed = (0 until arr.length()).map { i ->
                    val rawVal = arr.get(i)
                    require(rawVal is Int || rawVal is Long) { "invalid_reminder_days" }
                    (rawVal as Number).toInt()
                }
                normalizeAnniversaryReminderDays(parsed)
            } else emptyList()
            val fingerprint = java.security.MessageDigest.getInstance("SHA-256")
                .digest(obj.toString().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            AnniversaryItem(name, date, type, boolean("pinned"), boolean("repeat_yearly"), fingerprint, reminderDays)
        }
    }
}
