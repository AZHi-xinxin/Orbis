package me.rerere.rikkahub.data.orbis.health

import kotlinx.serialization.json.*
import java.time.*
import java.time.format.DateTimeFormatter

internal data class DeviceHealthValue(val value: JsonPrimitive, val measuredAt: Long?, val sourceUpdatedAt: Long)
internal data class MiFitnessBatch(val binding: String, val days: Map<String, Map<String, DeviceHealthValue>>)

private const val MI_FITNESS_MIN_EPOCH_SECONDS = 1_000_000_000L
private const val MI_FITNESS_MAX_EPOCH_SECONDS = 9_999_999_999L
private const val MI_FITNESS_MIN_EPOCH_MILLIS = 1_000_000_000_000L

/** Normalize Mi Fitness updateTime to epoch milliseconds.
 * Some Xiaomi Fitness versions write 10-digit Unix seconds while others write 13-digit milliseconds.
 * Values outside plausible epoch bounds or more than 300 seconds in the future are rejected as health_mi_clock.
 */
internal fun normalizeMiFitnessUpdatedMillis(raw: Long, now: Instant): Long {
    val maxMillis = now.plusSeconds(300).toEpochMilli()
    val normalized = when (raw) {
        in MI_FITNESS_MIN_EPOCH_SECONDS..MI_FITNESS_MAX_EPOCH_SECONDS -> Math.multiplyExact(raw, 1000L)
        in MI_FITNESS_MIN_EPOCH_MILLIS..maxMillis -> raw
        else -> throw IllegalArgumentException("health_mi_clock")
    }
    require(normalized in MI_FITNESS_MIN_EPOCH_MILLIS..maxMillis) { "health_mi_clock" }
    return normalized
}

/** Mi Fitness daily_report uses UTC midnight to encode a calendar date, not a measurement instant.
 * Its display timestamps can already include the timezone offset. Only dbTime / sleep epoch
 * timestamps are measurements; updateTime is explicitly kept as the source cache update time.
 */
internal fun parseMiFitnessData(text: String, from: LocalDate, through: LocalDate, zone: ZoneId, now: Instant): MiFitnessBatch {
    require(text.length <= 256 * 1024 && through >= from && through.toEpochDay() - from.toEpochDay() <= 6) { "health_mi_format" }
    val root = Json.parseToJsonElement(text).jsonObject
    val binding = root["binding"]?.jsonPrimitive?.content.orEmpty()
    require(binding.matches(Regex("[0-9a-f]{64}"))) { "health_mi_format" }
    val rows = root["rows"]?.jsonArray ?: error("health_mi_format")
    require(rows.size <= 100) { "health_mi_format" }
    val days = linkedMapOf<String, MutableMap<String, DeviceHealthValue>>()
    val seen = mutableSetOf<Pair<String, String>>()
    fun JsonObject.long(key: String) = get(key)?.jsonPrimitive?.longOrNull
    rows.forEach { item ->
        val r = item.jsonObject
        val kind = r["kind"]!!.jsonPrimitive.content
        require(kind in setOf("STEP", "HR", "SLEEP")) { "health_mi_format" }
        val epoch = r.long("date") ?: error("health_mi_format")
        require(epoch % 86400L == 0L) { "health_mi_format" }
        val day = Instant.ofEpochSecond(epoch).atZone(ZoneOffset.UTC).toLocalDate()
        if (day !in from..through) return@forEach
        require(seen.add(day.toString() to kind)) { "health_mi_ambiguous_day" }
        val rawUpdated = r.long("updated") ?: error("health_mi_format")
        val updated = normalizeMiFitnessUpdatedMillis(rawUpdated, now)
        val v = r["data"]!!.jsonObject
        fun put(key: String, value: JsonPrimitive, measured: Long? = null) {
            require(measured == null || measured in 1..now.plusSeconds(300).toEpochMilli()) { "health_mi_clock" }
            validateHealthFields(mapOf(key to value))
            days.getOrPut(day.toString()) { linkedMapOf() }[key] = DeviceHealthValue(value, measured, updated)
        }
        when (kind) {
            // This is Xiaomi's merged daily total. Never sum phone and band minute streams.
            "STEP" -> v.long("steps")?.let { put("steps", JsonPrimitive(it)) }
            "HR" -> {
                val sample = v.long("sample")?.takeIf { it > 0 }?.let { Math.multiplyExact(it, 1000) }
                v.long("bpm")?.takeIf { it > 0 }?.let { require(sample != null) { "health_mi_format" }; put("heartRate", JsonPrimitive(it), sample) }
                mapOf("average" to "averageHeart", "minimum" to "minimumHeart", "maximum" to "maximumHeart", "resting" to "restingHeart").forEach { (input, output) ->
                    v.long(input)?.takeIf { it > 0 }?.let { put(output, JsonPrimitive(it), sample) }
                }
            }
            "SLEEP" -> {
                val segments = (v["segments"] as? JsonArray).orEmpty().map { it.jsonObject }.filter { it.long("incomplete") == 0L }
                val spans = segments.map { seg ->
                    val start = seg.long("start") ?: error("health_mi_format")
                    val end = seg.long("end") ?: error("health_mi_format")
                    val minutes = seg.long("minutes") ?: error("health_mi_format")
                    require(end > start && end - start <= 86400 && minutes in 0..1440) { "health_mi_format" }
                    Triple(start, end, minutes)
                }.sortedBy { it.first }
                require(spans.zipWithNext().all { (a, b) -> a.second <= b.first }) { "health_mi_ambiguous_day" }
                val total = v.long("minutes") ?: return@forEach
                if (spans.isNotEmpty()) {
                    require(total == spans.sumOf { it.third }) { "health_mi_sleep_incomplete" }
                    val measured = Math.multiplyExact(spans.maxOf { it.second }, 1000)
                    put("sleepMinutes", JsonPrimitive(total), measured)
                    val main = spans.maxBy { it.third }
                    val clock = DateTimeFormatter.ofPattern("HH:mm")
                    put("bedtime", JsonPrimitive(Instant.ofEpochSecond(main.first).atZone(zone).format(clock)), measured)
                    put("wakeTime", JsonPrimitive(Instant.ofEpochSecond(main.second).atZone(zone).format(clock)), measured)
                }
            }
        }
    }
    return MiFitnessBatch(binding, days)
}

internal fun deviceHealthPatch(day: HealthDay, incoming: Map<String, DeviceHealthValue>) = incoming.filter { (key, value) ->
    val old = day.fields[key]
    old?.actor != "human" && (old?.value != value.value || old.measuredAt != value.measuredAt || old.sourceUpdatedAt != value.sourceUpdatedAt)
}
