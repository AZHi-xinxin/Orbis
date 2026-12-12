package me.rerere.rikkahub.data.ai.tools.local

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

internal fun buildCalendarQueryTool(context: Context): Tool = Tool(
    name = "calendar_query",
    description = """
        查询设备日历中指定时间范围的日程。
        用 begin/end 指定区间，或用 range 选择 today/week/month。
        返回日程详情、日历ID及已保存的提醒。
        设备时区为 '${ZoneId.systemDefault()}'（UTC偏移 ${OffsetDateTime.now().offset}）；
        时间未指定偏移时按此时区解释。
        在当前助手的本地工具设置中启用日历权限后使用。
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("begin", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "开始时间（含边界）。接受 ISO-8601 日期 'yyyy-MM-dd'、本地 " +
                            "日期时间 'yyyy-MM-ddTHH:mm:ss'、含偏移的日期时间或毫秒时间戳。 " +
                            "填写后优先使用此时间区间。"
                    )
                })
                put("end", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "结束时间（不含边界），格式同 begin；默认所选预设区间的结束边界，today 为明天零点。"
                    )
                })
                put("range", buildJsonObject {
                    put("type", "string")
                    put(
                        "enum",
                        buildJsonArray {
                            add("today")
                            add("week")
                            add("month")
                        }
                    )
                    put(
                        "description",
                        "省略 begin 时使用的预设区间：today、week、month，默认 today。"
                    )
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "按标题筛选的可选关键词，忽略大小写并匹配子串。")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "最多返回的日程条数，默认20。")
                })
            }
        )
    },
    execute = { args -> withContext(Dispatchers.IO) {
        if (!hasCalendarReadPermission(context)) {
            val payload = buildJsonObject {
                put("error", "NO_PERMISSION")
                put(
                    "message",
                    "请在当前助手的本地工具设置中" +
                        "启用日历读取权限。"
                )
            }
            return@withContext listOf(UIMessagePart.Text(payload.toString()))
        }

        val params = args.jsonObject
        val limit = params["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.coerceIn(1, 100) ?: 20
        val query = params["query"]?.jsonPrimitive?.contentOrNull

        val now = ZonedDateTime.now()
        val zone = now.zone
        val beginRaw = params["begin"]?.jsonPrimitive?.contentOrNull
        val endRaw = params["end"]?.jsonPrimitive?.contentOrNull
        val rangePreset = params["range"]?.jsonPrimitive?.contentOrNull ?: "today"

        val startTime: ZonedDateTime
        val endTime: ZonedDateTime
        try {
            startTime = if (beginRaw != null) {
                parseCalendarTime(beginRaw, zone)
            } else when (rangePreset) {
                "week" -> now.toLocalDate().atStartOfDay(zone).minusDays(now.dayOfWeek.value.toLong() - 1)
                "month" -> now.toLocalDate().withDayOfMonth(1).atStartOfDay(zone)
                else -> now.toLocalDate().atStartOfDay(zone)
            }
            endTime = if (endRaw != null) {
                parseCalendarTime(endRaw, zone)
            } else when (rangePreset) {
                "week" -> startTime.plusDays(7)
                "month" -> startTime.plusMonths(1)
                else -> now.toLocalDate().plusDays(1).atStartOfDay(zone)
            }
        } catch (e: Exception) {
            val payload = buildJsonObject {
                put("error", "INVALID_TIME")
                put("message", e.message ?: "begin/end 时间格式无效。")
            }
            return@withContext listOf(UIMessagePart.Text(payload.toString()))
        }

        if (!startTime.isBefore(endTime)) {
            val payload = buildJsonObject {
                put("error", "INVALID_RANGE")
                put("message", "begin 须早于 end。")
            }
            return@withContext listOf(UIMessagePart.Text(payload.toString()))
        }

        val page = readCalendarEvents(context.contentResolver, startTime.toInstant().toEpochMilli(),
            endTime.toInstant().toEpochMilli(), query, limit, zone)
            ?: return@withContext listOf(UIMessagePart.Text(calendarQueryUnavailable().toString()))
        val rawEvents = page.events

        val reminders = readCalendarReminders(context.contentResolver,
            rawEvents.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.longOrNull }.distinct())
        val events = JsonArray(rawEvents.map { event ->
            val id = event.jsonObject["id"]!!.jsonPrimitive.longOrNull!!
            val rows = reminders?.get(id).orEmpty()
            JsonObject(event.jsonObject + buildJsonObject {
                put("reminder_state", if (reminders == null) "unknown" else if (rows.isEmpty()) "none" else "stored")
                if (reminders != null) put("reminders", JsonArray(rows.map { it.asJson() }))
                put("delivery_status", "unverified")
            })
        })
        val payload = buildJsonObject {
            put("range_start", startTime.withNano(0).toString())
            put("range_end", endTime.withNano(0).toString())
            put("success", true)
            put("query_state", if (page.hasMore) "truncated" else "complete")
            put("has_more", page.hasMore)
            put("message", if (page.hasMore) "结果已截断，请缩小时间范围或按标题核对。" else "仅表示本次时间范围和筛选条件内的日程。")
            put("count", events.size)
            put("events", events)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    } }
)

internal fun buildCalendarCreateTool(context: Context): Tool {
    val snapshot = readCalendarSnapshot(context.contentResolver, hasCalendarWritePermission(context))
    val destinationLabel = snapshot.destination?.let { "${it.name} (#${it.id})" } ?: "暂无可用日历"
    val schema = calendarCreateSchema()
    return Tool(
        name = "calendar_create",
        description = """
            在设备日历 '$destinationLabel' 中创建日程。
            必填 title/start；end 默认一小时后，全天日程默认下一日期。
            时间未指定偏移时使用时区 '${snapshot.zoneId}'。
            reminder_minutes 选填：省略为无提醒，0为开始时提醒，正数为提前的分钟数。
            在本地工具设置启用日历权限；更换目标日历后重新获取工具。
        """.trimIndent().replace("\n", " "),
        parameters = { schema },
        needsApproval = { true },
        hostApproval = HostToolApproval(
            stableId = "local:calendar_create",
            revision = calendarApprovalRevision(snapshot, schema.toString()),
            label = "创建日程 · $destinationLabel · ${snapshot.zoneId}",
            rememberable = snapshot.permissionGranted && snapshot.readable && snapshot.destination != null,
        ),
        isApprovalCurrent = {
            readCalendarSnapshot(context.contentResolver, hasCalendarWritePermission(context)) == snapshot
        },
        execute = { args ->
            withContext(Dispatchers.IO) {
                val payload = try {
                    val request = parseCalendarCreate(args, ZoneId.of(snapshot.zoneId))
                    val executionContext = currentCoroutineContext()
                    writeCalendarEvent(request, snapshot,
                        { readCalendarSnapshot(context.contentResolver, hasCalendarWritePermission(context)) },
                        AndroidCalendarEventWriter(context.contentResolver),
                        { executionContext.ensureActive() })
                } catch (e: CalendarInputException) {
                    calendarFailure(e.code, e.message)
                } catch (e: java.util.concurrent.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    calendarFailure("INVALID_ARGUMENT", "日历参数无效，本次未创建。")
                }
                listOf(UIMessagePart.Text(payload.toString()))
            }
        },
    )
}

internal fun calendarCreateSchema() = InputSchema.Obj(
    properties = buildJsonObject {
        fun stringField(name: String, description: String) = put(name, buildJsonObject {
            put("type", "string")
            put("description", description)
        })
        stringField("title", "Event title.")
        stringField("description", "Optional event notes.")
        stringField("location", "Optional location.")
        stringField("start", "ISO-8601 date, local/offset date-time, or epoch milliseconds as a string.")
        stringField("end", "Same format as start. Defaults to one hour later; all-day end date is exclusive, defaults to next date.")
        put("all_day", buildJsonObject {
            put("type", "boolean")
            put("description", "All-day event, default false. Actual all-day alert timing is calendar-app dependent.")
        })
        put("reminder_minutes", buildJsonObject {
            put("type", "integer")
            put("minimum", 0)
            put("maximum", Int.MAX_VALUE)
            put("description", "Only when the user requests a reminder: non-negative minutes BEFORE start; 0 = at start. OMIT for no reminder. Storage does not guarantee sound; do not invent a default.")
        })
    },
    required = listOf("title", "start"),
)

private fun hasCalendarReadPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

private fun hasCalendarWritePermission(context: Context): Boolean =
    hasCalendarReadPermission(context) &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
