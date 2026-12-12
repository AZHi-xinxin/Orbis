package com.lover.connect

import java.time.LocalDate
import java.time.MonthDay
import java.time.temporal.ChronoUnit
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

data class AnniversaryItem(
    val name: String,
    val date: String,
    val type: String,
    val pinned: Boolean = false,
    val repeatYearly: Boolean = false,
    internal val sourceFingerprint: String? = null,
)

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
    val count = if (item.type == "countup") {
        if (timing.days > 0) "第 ${timing.days} 天" else "还有 ${1 - timing.days} 天开始"
    } else when {
        timing.days == 0L -> "就是今天（0 天）"
        timing.days > 0 -> "还剩 ${timing.days} 天"
        else -> "已过 ${-timing.days} 天"
    }
    return if (item.type == "countdown" && item.repeatYearly)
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

internal const val ANNIVERSARY_HELP = "纪念日保存在本机：countup 正计时按原始日期累计，起始日是第1天，不会每年归零；countdown 倒计时默认只按完整日期。只有 repeat_yearly=true 的倒计时按下一次月日计算，当天为0天，次日转到下一年；不会早于原始年份开始。2月29日在非闰年按2月28日。年度偏好在正计时下保留但不生效。查询与界面使用手机当天日期；这里只记录和计算，不自动发送通知或设闹钟。请在人类界面“手机与陪伴→本地资料”添加或修改；现有条目可开关每年重复，表单同名同日期保存会更新该条。没有AI纪念日写入工具。同名同日期有多条时请在界面核对，不猜测覆盖。"

internal data class AnniversarySnapshot(val items: List<AnniversaryItem>, val error: String? = null)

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
    fun snapshot(): AnniversarySnapshot = synchronized(lock) {
        try { AnniversarySnapshot(items(parse(read()))) }
        catch (_: Exception) { AnniversarySnapshot(emptyList(), "anniversary_data_invalid") }
    }

    fun query(today: LocalDate): String {
        val state = snapshot()
        if (state.error != null) return "纪念日解析失败：原记录未改动"
        if (state.items.isEmpty()) return "暂无纪念日，请在手机与陪伴→本地资料添加。"
        return state.items.joinToString("\n", "纪念日（本机日期 $today）\n") { "${it.name}：${anniversaryDisplay(it, today)}" }
    }

    fun set(name: String, date: String, type: String? = null, repeatYearly: Boolean? = null): AnniversaryMutation =
        mutate { array ->
            val cleanName = name.trim()
            val cleanDate = normalizeDate(date)
            if (cleanName.isBlank() || cleanName.length > 200 || cleanDate == null ||
                (type != null && type !in setOf("countup", "countdown"))) return@mutate AnniversaryMutation(false, error = "anniversary_arguments_invalid")
            val current = items(array)
            val matches = current.indices.filter { current[it].name == cleanName && normalizeDate(current[it].date) == cleanDate }
            if (matches.size > 1) return@mutate AnniversaryMutation(false, error = "anniversary_ambiguous")
            val index = matches.singleOrNull()
            val before = index?.let { current[it] }
            val after = before?.copy(type = type ?: before.type, repeatYearly = repeatYearly ?: before.repeatYearly)
                ?: AnniversaryItem(cleanName, cleanDate, type ?: "countdown", repeatYearly = repeatYearly ?: false)
            if (before == after) return@mutate AnniversaryMutation(true, item = after)
            val obj = index?.let { array.getJSONObject(it) } ?: JSONObject().put("name", cleanName).put("date", cleanDate)
            if (type != null || before == null) obj.put("type", after.type)
            if (repeatYearly != null || before == null) obj.put("repeat_yearly", after.repeatYearly)
            if (index == null) array.put(obj)
            AnniversaryMutation(true, changed = true, item = after)
        }

    /** Index plus the full original row fingerprint guards stale edits, including legacy duplicates. */
    fun edit(index: Int, expected: AnniversaryItem, repeatYearly: Boolean? = null,
        pinned: Boolean? = null, delete: Boolean = false): AnniversaryMutation = mutate { array ->
        val current = items(array)
        if (current.getOrNull(index) != expected) return@mutate AnniversaryMutation(false, error = "anniversary_changed")
        if (pinned == true && !expected.pinned && current.count { it.pinned } >= 3)
            return@mutate AnniversaryMutation(false, error = "anniversary_pins_full")
        if (delete) {
            array.remove(index)
            return@mutate AnniversaryMutation(true, changed = true)
        }
        val after = expected.copy(repeatYearly = repeatYearly ?: expected.repeatYearly, pinned = pinned ?: expected.pinned)
        if (after == expected) return@mutate AnniversaryMutation(true, item = after)
        val obj = array.getJSONObject(index)
        repeatYearly?.let { obj.put("repeat_yearly", it) }
        pinned?.let { obj.put("pinned", it) }
        AnniversaryMutation(true, changed = true, item = after)
    }

    private fun mutate(operation: (JSONArray) -> AnniversaryMutation): AnniversaryMutation = synchronized(lock) {
        val array = try { parse(read()).also { items(it) } }
        catch (_: Exception) { return@synchronized AnniversaryMutation(false, error = "anniversary_data_invalid") }
        val result = operation(array)
        if (!result.ok || !result.changed) return@synchronized result
        val saved = try { write(array.toString()) } catch (_: Exception) { false }
        if (saved) result else AnniversaryMutation(false, error = "anniversary_save_unknown", outcome = "unknown")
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
            val fingerprint = java.security.MessageDigest.getInstance("SHA-256")
                .digest(obj.toString().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            AnniversaryItem(name, date, type, boolean("pinned"), boolean("repeat_yearly"), fingerprint)
        }
    }
}
