package me.rerere.rikkahub.data.orbis.health

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import org.json.JSONArray
import org.json.JSONObject

internal const val MI_FITNESS_MAX_RAW_VALUE_BYTES = 1024 * 1024
internal const val MI_FITNESS_MAX_OUTPUT_BYTES = 256 * 1024
private val miFitnessJsonNumber = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

/** CASE bounds the value before SQLite places it in an Android CursorWindow. */
internal val miFitnessSummaryQuery = """
    SELECT dataType,timeInZero,updateTime,
      CASE WHEN typeof(value)='text' AND length(CAST(value AS BLOB))<=CAST(? AS INTEGER)
           THEN value ELSE NULL END
    FROM daily_report WHERE dataType IN ('STEP','HR','SLEEP') AND viewTag='days' AND isDeleted=0
      AND timeInZero>=? AND timeInZero<? ORDER BY timeInZero,dataType LIMIT 101
""".trimIndent()

/** Preserve the existing daily-report projection using the application's JSON parser. */
internal fun projectMiFitnessSummary(kind: String, raw: String): JSONObject {
    check(raw.length <= MI_FITNESS_MAX_RAW_VALUE_BYTES &&
        raw.toByteArray(Charsets.UTF_8).size <= MI_FITNESS_MAX_RAW_VALUE_BYTES) { "health_mi_format" }
    val source = try {
        Json.parseToJsonElement(raw) as? JsonObject ?: error("health_mi_format")
    } catch (_: IllegalArgumentException) {
        error("health_mi_format")
    }
    // Tree parsing retains bare literals. Validate those even in fields omitted by the projection.
    val pending = ArrayDeque<JsonElement>()
    pending.add(source)
    while (pending.isNotEmpty()) {
        when (val value = pending.removeLast()) {
            is JsonObject -> pending.addAll(value.values)
            is JsonArray -> pending.addAll(value)
            JsonNull -> Unit
            is JsonPrimitive -> check(value.isString || value.content == "true" || value.content == "false" ||
                miFitnessJsonNumber.matches(value.content)) { "health_mi_format" }
        }
    }

    fun scalar(obj: JsonObject?, key: String): Any {
        val value = obj?.get(key)
        if (value == null || value == JsonNull) return JSONObject.NULL
        check(value is JsonPrimitive) { "health_mi_format" }
        if (value.isString) return value.content
        // json_extract returned SQL integers for JSON booleans, including sleep completion.
        value.booleanOrNull?.let { return if (it) 1 else 0 }
        value.longOrNull?.let { return it }
        value.doubleOrNull?.takeIf { it.isFinite() }?.let { return it }
        error("health_mi_format")
    }

    return when (kind) {
        "STEP" -> JSONObject().put("steps", scalar(source, "steps"))
        "HR" -> {
            val latest = source["latestHrRecord"] as? JsonObject
            JSONObject().put("bpm", scalar(latest, "bpm"))
                .put("sample", scalar(latest, "dbTime"))
                .put("average", scalar(source, "avgHr"))
                .put("minimum", scalar(source, "minHr"))
                .put("maximum", scalar(source, "maxHr"))
                .put("resting", scalar(source, "restHr"))
        }
        "SLEEP" -> {
            val segments = JSONArray()
            val detail = source["segment_details"]
            if (detail != null && detail != JsonNull) {
                check(detail is JsonArray) { "health_mi_format" }
                detail.forEach { item ->
                    check(item is JsonObject) { "health_mi_format" }
                    segments.put(JSONObject().put("start", scalar(item, "bedtime"))
                        .put("end", scalar(item, "wake_up_time"))
                        .put("minutes", scalar(item, "duration"))
                        .put("incomplete", scalar(item, "is_uncomplete")))
                }
            }
            JSONObject().put("minutes", scalar(source, "total_duration")).put("segments", segments)
        }
        else -> error("health_mi_format")
    }
}
