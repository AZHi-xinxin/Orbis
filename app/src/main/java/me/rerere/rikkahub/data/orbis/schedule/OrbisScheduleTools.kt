package me.rerere.rikkahub.data.orbis.schedule

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

internal sealed interface OrbisScheduleFieldPatch<out T> {
    data object Unchanged : OrbisScheduleFieldPatch<Nothing>
    data class Set<T>(val value: T) : OrbisScheduleFieldPatch<T>
}

internal data class OrbisSchedulePatch(
    val kind: OrbisScheduleFieldPatch<OrbisScheduleKind> = OrbisScheduleFieldPatch.Unchanged,
    val title: OrbisScheduleFieldPatch<String> = OrbisScheduleFieldPatch.Unchanged,
    val notes: OrbisScheduleFieldPatch<String> = OrbisScheduleFieldPatch.Unchanged,
    val location: OrbisScheduleFieldPatch<String> = OrbisScheduleFieldPatch.Unchanged,
    val important: OrbisScheduleFieldPatch<Boolean> = OrbisScheduleFieldPatch.Unchanged,
    val allDay: OrbisScheduleFieldPatch<Boolean> = OrbisScheduleFieldPatch.Unchanged,
    val startTime: OrbisScheduleFieldPatch<String?> = OrbisScheduleFieldPatch.Unchanged,
    val endTime: OrbisScheduleFieldPatch<String?> = OrbisScheduleFieldPatch.Unchanged,
    val weekdays: OrbisScheduleFieldPatch<List<Int>> = OrbisScheduleFieldPatch.Unchanged,
    val date: OrbisScheduleFieldPatch<String?> = OrbisScheduleFieldPatch.Unchanged,
    val validFrom: OrbisScheduleFieldPatch<String?> = OrbisScheduleFieldPatch.Unchanged,
    val validUntil: OrbisScheduleFieldPatch<String?> = OrbisScheduleFieldPatch.Unchanged,
) {
    fun applyTo(existing: OrbisScheduleDraft): OrbisScheduleDraft {
        val nextKind = when (kind) {
            is OrbisScheduleFieldPatch.Set -> kind.value
            OrbisScheduleFieldPatch.Unchanged -> existing.kind
        }
        val nextAllDay = when (allDay) {
            is OrbisScheduleFieldPatch.Set -> allDay.value
            OrbisScheduleFieldPatch.Unchanged -> existing.allDay
        }
        val kindSwitched = nextKind != existing.kind
        val switchingToAllDay = nextAllDay && !existing.allDay

        val nextStartTime = when (startTime) {
            is OrbisScheduleFieldPatch.Set -> startTime.value
            OrbisScheduleFieldPatch.Unchanged -> if (switchingToAllDay) null else existing.startTime
        }
        val nextEndTime = when (endTime) {
            is OrbisScheduleFieldPatch.Set -> endTime.value
            OrbisScheduleFieldPatch.Unchanged -> if (switchingToAllDay) null else existing.endTime
        }
        val nextWeekdays = when (weekdays) {
            is OrbisScheduleFieldPatch.Set -> weekdays.value
            OrbisScheduleFieldPatch.Unchanged -> if (kindSwitched && nextKind == OrbisScheduleKind.DATE) emptyList() else existing.weekdays
        }
        val nextDate = when (date) {
            is OrbisScheduleFieldPatch.Set -> date.value
            OrbisScheduleFieldPatch.Unchanged -> if (kindSwitched && nextKind == OrbisScheduleKind.WEEKLY) null else existing.date
        }
        val nextValidFrom = when (validFrom) {
            is OrbisScheduleFieldPatch.Set -> validFrom.value
            OrbisScheduleFieldPatch.Unchanged -> if (kindSwitched && nextKind == OrbisScheduleKind.DATE) null else existing.validFrom
        }
        val nextValidUntil = when (validUntil) {
            is OrbisScheduleFieldPatch.Set -> validUntil.value
            OrbisScheduleFieldPatch.Unchanged -> if (kindSwitched && nextKind == OrbisScheduleKind.DATE) null else existing.validUntil
        }

        return OrbisScheduleDraft(
            kind = nextKind,
            title = when (title) {
                is OrbisScheduleFieldPatch.Set -> title.value
                OrbisScheduleFieldPatch.Unchanged -> existing.title
            },
            notes = when (notes) {
                is OrbisScheduleFieldPatch.Set -> notes.value
                OrbisScheduleFieldPatch.Unchanged -> existing.notes
            },
            location = when (location) {
                is OrbisScheduleFieldPatch.Set -> location.value
                OrbisScheduleFieldPatch.Unchanged -> existing.location
            },
            important = when (important) {
                is OrbisScheduleFieldPatch.Set -> important.value
                OrbisScheduleFieldPatch.Unchanged -> existing.important
            },
            allDay = nextAllDay,
            startTime = nextStartTime,
            endTime = nextEndTime,
            weekdays = nextWeekdays,
            date = nextDate,
            validFrom = nextValidFrom,
            validUntil = nextValidUntil,
        )
    }
}

internal class OrbisScheduleParameterException(
    val code: String,
    val field: String? = null,
    val detail: String? = null,
) : IllegalArgumentException(code)

internal data class OrbisScheduleRequest(
    val action: String,
    val id: String? = null,
    val expectedRevision: Int? = null,
    val date: String? = null,
    val kind: OrbisScheduleKind? = null,
    val offset: Int = 0,
    val limit: Int = 20,
    val entry: OrbisScheduleDraft? = null,
    val patch: OrbisSchedulePatch? = null,
)

/** No extra cloud/setup gate. Mutations use the same host-approval system as other local tools. */
internal fun buildOrbisScheduleTools(context: Context): List<Tool> = createOrbisScheduleTools { request ->
    executeOrbisScheduleRequest(OrbisScheduleStore.open(context), request)
}

internal fun createOrbisScheduleTools(executeRequest: suspend (OrbisScheduleRequest) -> JsonObject): List<Tool> =
    listOf("list", "read", "create", "update", "delete").map { action ->
        val write = action in setOf("create", "update", "delete")
        Tool(
            name = "orbis_schedule_$action",
            description = when (action) {
                "list" -> "读取本机共享课表和日程的目录，空库返回空列表。可按date(YYYY-MM-DD)查当天及kind(weekly/date)筛选；含标题、时间、重要标记和重复规则，不含备注。每页最多20条，继续分页带expected_revision。人类界面与AI使用同一库。"
                "read" -> "按目录返回的id读取一条本机课表/日程的完整字段和备注，返回revision供修改或删除。"
                "create" -> "在本机共享课表/日程新增一条entry。kind=weekly时weekdays为周一1至周日7，可选valid_from/valid_until含边界，留空表示无起止限制；kind=date时填写date。非全天需HH:mm的start_time/end_time且同日结束晚于开始。使用最新revision作expected_revision，important=true标红。"
                "update" -> "修改指定id的一条本机课表/日程，支持局部更新或提交完整entry。先list/read确认id和最新revision，在entry中仅填写需要修改的字段即可（未提供的字段保留原值；清空valid_from/valid_until/start_time/end_time/date可传空字符串或null；read返回的no_end_date等只读字段会自动忽略）。改每周课表会影响全部匹配日期。"
                else -> "按id和最新expected_revision删除一条本机课表/日程。每周课表会删除整个重复条目，不只是当天。先读取确认目标。"
            },
            parameters = { InputSchema.Obj(buildJsonObject {
                when (action) {
                    "list" -> {
                        put("date", scheduleStringSchema("可选，仅返回这一天出现的条目，YYYY-MM-DD", 10))
                        put("kind", scheduleKindSchema())
                        put("offset", scheduleIntegerSchema(0, ORBIS_SCHEDULE_MAX_ENTRIES, "分页偏移"))
                        put("limit", scheduleIntegerSchema(1, 20, "单页最多20条"))
                        put("expected_revision", scheduleIntegerSchema(0, Int.MAX_VALUE, "首次list省略；offset>0时填写上一页返回的revision。"))
                    }
                    "read" -> put("id", scheduleStringSchema("目录中的稳定id", 80))
                    else -> {
                        put("expected_revision", scheduleIntegerSchema(0, Int.MAX_VALUE, "最近一次list/read返回的revision"))
                        if (action != "create") put("id", scheduleStringSchema("目录中的稳定id", 80))
                        if (action != "delete") put("entry", scheduleEntrySchema(isUpdate = action == "update"))
                    }
                }
            }, required = when (action) {
                "read" -> listOf("id")
                "create" -> listOf("expected_revision", "entry")
                "update" -> listOf("id", "expected_revision", "entry")
                "delete" -> listOf("id", "expected_revision")
                else -> emptyList()
            }) },
            needsApproval = { write },
            hostApproval = if (write) HostToolApproval("orbis:schedule:$action", "local-shared-schedule-v1", "课表与日程 · ${when (action) { "create" -> "新增"; "update" -> "修改"; else -> "删除" }}") else null,
            execute = { raw ->
                try {
                    val request = parseOrbisScheduleRequest(action, raw)
                    listOf(UIMessagePart.Text(executeRequest(request).toString()))
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: OrbisScheduleParameterException) {
                    val code = failure.code.takeIf { it in SCHEDULE_SAFE_ERRORS } ?: "schedule_invalid_parameters"
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", false)
                        put("error", code)
                        failure.field?.let { put("field", it) }
                        failure.detail?.let { put("reason", it) }
                        put("network_requested", false)
                        put("reminder_scheduled", false)
                        put("note", orbisScheduleErrorText(code))
                    }.toString()))
                } catch (failure: Exception) {
                    val code = failure.message?.takeIf { it in SCHEDULE_SAFE_ERRORS } ?: "schedule_storage_unavailable"
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", false)
                        put("error", code)
                        put("network_requested", false)
                        put("reminder_scheduled", false)
                        put("note", orbisScheduleErrorText(code))
                    }.toString()))
                }
            },
        )
    }

private fun scheduleStringSchema(description: String, max: Int) = buildJsonObject {
    put("type", "string"); put("maxLength", max); put("description", description)
}
private fun scheduleIntegerSchema(min: Int, max: Int, description: String) = buildJsonObject {
    put("type", "integer"); put("minimum", min); put("maximum", max); put("description", description)
}
private fun scheduleKindSchema() = buildJsonObject {
    put("type", "string"); put("enum", JsonArray(listOf(JsonPrimitive("weekly"), JsonPrimitive("date"))))
}
private fun scheduleEntrySchema(isUpdate: Boolean = false) = buildJsonObject {
    put("type", "object"); put("additionalProperties", false)
    put("properties", buildJsonObject {
        put("kind", scheduleKindSchema())
        put("title", scheduleStringSchema("标题，不得为空", 160))
        put("notes", scheduleStringSchema("可选备注，传空字符串可清空", 4_000))
        put("location", scheduleStringSchema("可选地点，传空字符串可清空", 160))
        put("important", buildJsonObject { put("type", "boolean"); put("description", "重要事项，界面标红") })
        put("all_day", buildJsonObject { put("type", "boolean"); put("description", "全天时不填start_time/end_time，默认false") })
        put("start_time", scheduleStringSchema("HH:mm，同日开始时间；清空可传空字符串", 5))
        put("end_time", scheduleStringSchema("HH:mm，同日结束时间，须晚于开始；清空可传空字符串", 5))
        put("date", scheduleStringSchema("kind=date时必填，YYYY-MM-DD；清空可传空字符串", 10))
        put("valid_from", scheduleStringSchema("每周规则可选生效起日，含当天；清空可传空字符串", 10))
        put("valid_until", scheduleStringSchema("每周规则可选截止日，含当天；不填或清空表示长期重复", 10))
        put("weekdays", buildJsonObject {
            put("type", "array"); put("minItems", 1); put("maxItems", 7); put("uniqueItems", true)
            put("items", scheduleIntegerSchema(1, 7, "周一1至周日7"))
        })
    })
    if (!isUpdate) {
        put("required", JsonArray(listOf(JsonPrimitive("kind"), JsonPrimitive("title"))))
    }
}

private val SCHEDULE_WRITABLE_ENTRY_KEYS = setOf(
    "kind", "title", "notes", "location", "important", "all_day",
    "start_time", "end_time", "date", "valid_from", "valid_until", "weekdays",
)
private val SCHEDULE_READ_ONLY_ENTRY_KEYS = setOf(
    "no_end_date", "id", "created_at_millis", "updated_at_millis",
)

private fun sanitizeKeyName(key: String): String =
    key.filter { !it.isISOControl() }.take(40).ifEmpty { "<empty>" }

internal fun parseOrbisScheduleRequest(action: String, raw: JsonElement): OrbisScheduleRequest {
    fun fail(
        code: String = "schedule_invalid_parameters",
        field: String? = null,
        detail: String? = null,
    ): Nothing = throw OrbisScheduleParameterException(code, field, detail)

    val obj = raw as? JsonObject ?: fail(detail = "参数必须是 JSON 对象")
    val allowed = when (action) {
        "list" -> setOf("date", "kind", "offset", "limit", "expected_revision")
        "read" -> setOf("id")
        "create" -> setOf("expected_revision", "entry")
        "update" -> setOf("expected_revision", "id", "entry")
        "delete" -> setOf("expected_revision", "id")
        else -> fail(detail = "不支持的操作")
    }
    val unknownTop = obj.keys.filterNot { it in allowed }.sorted()
    if (unknownTop.isNotEmpty()) {
        val safeKeys = unknownTop.take(3).map(::sanitizeKeyName)
        fail(field = safeKeys.first(), detail = "不支持的参数字段：${safeKeys.joinToString(", ")}")
    }
    fun text(key: String, source: JsonObject = obj, prefix: String = "", code: String = "schedule_invalid_parameters"): String {
        val full = if (prefix.isEmpty()) key else "$prefix.$key"
        val value = source[key] ?: fail(code = code, field = full, detail = "缺少必填字符串字段 $full")
        return (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: fail(code = code, field = full, detail = "$full 必须是字符串")
    }
    fun nullableDateOrTimeText(key: String, source: JsonObject, prefix: String = "entry"): String? {
        val full = "$prefix.$key"
        val value = source[key] ?: return null
        if (value is JsonNull) return null
        val content = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: fail(field = full, detail = "$full 必须是字符串或 null")
        return content.ifEmpty { null }
    }
    fun nullablePlainText(key: String, source: JsonObject, prefix: String = "entry"): String {
        val full = "$prefix.$key"
        val value = source[key] ?: return ""
        if (value is JsonNull) return ""
        return (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: fail(field = full, detail = "$full 必须是字符串或 null")
    }
    fun int(key: String, default: Int? = null, code: String = "schedule_invalid_parameters"): Int {
        val value = obj[key] ?: return default ?: fail(code = code, field = key, detail = "缺少必填整数字段 $key")
        return (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            ?: fail(code = code, field = key, detail = "$key 必须是整数")
    }
    fun kind(value: String, field: String): OrbisScheduleKind = when (value) {
        "weekly" -> OrbisScheduleKind.WEEKLY
        "date" -> OrbisScheduleKind.DATE
        else -> fail(field = field, detail = "$field 仅支持 weekly 或 date")
    }
    fun booleanField(key: String, source: JsonObject, default: Boolean = false): Boolean {
        val full = "entry.$key"
        val value = source[key] ?: return default
        return (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: fail(field = full, detail = "$full 必须是布尔值")
    }
    fun weekdaysField(source: JsonObject): List<Int> {
        val value = source["weekdays"] ?: return emptyList()
        val array = value as? JsonArray ?: fail(field = "entry.weekdays", detail = "entry.weekdays 必须是整数数组（1-7）")
        return array.mapIndexed { idx, item ->
            (item as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                ?: fail(field = "entry.weekdays[$idx]", detail = "entry.weekdays 成员必须是 1-7 的整数")
        }
    }

    val offset = if (action == "list") int("offset", 0) else 0
    val limit = if (action == "list") int("limit", 20) else 20
    if (offset !in 0..ORBIS_SCHEDULE_MAX_ENTRIES) {
        fail(field = "offset", detail = "offset 须在 0..$ORBIS_SCHEDULE_MAX_ENTRIES 范围内")
    }
    if (limit !in 1..20) {
        fail(field = "limit", detail = "limit 须在 1..20 范围内")
    }
    val revision = if ("expected_revision" in obj) {
        int("expected_revision", code = "schedule_invalid_revision").also {
            if (it < 0) fail(code = "schedule_invalid_revision", field = "expected_revision", detail = "expected_revision 须为非负整数")
        }
    } else null
    if (offset > 0 || action in setOf("create", "update", "delete")) {
        if (revision == null) {
            fail(code = "schedule_invalid_revision", field = "expected_revision", detail = "缺少必填整数 expected_revision")
        }
    }
    val targetId = if (action in setOf("read", "update", "delete")) {
        text("id", code = "schedule_invalid_id").also { id ->
            try {
                validateOrbisScheduleId(id)
            } catch (_: IllegalArgumentException) {
                fail(code = "schedule_invalid_id", field = "id", detail = "id 格式不合法")
            }
        }
    } else null

    var entryDraft: OrbisScheduleDraft? = null
    var entryPatch: OrbisSchedulePatch? = null
    if (action == "create" || action == "update") {
        val fields = obj["entry"] as? JsonObject ?: fail(field = "entry", detail = "缺少或非法的 entry 对象")
        val unknownEntry = fields.keys.filterNot { it in SCHEDULE_WRITABLE_ENTRY_KEYS || it in SCHEDULE_READ_ONLY_ENTRY_KEYS }.sorted()
        if (unknownEntry.isNotEmpty()) {
            val safeKeys = unknownEntry.take(3).map(::sanitizeKeyName)
            fail(field = "entry.${safeKeys.first()}", detail = "entry 包含不支持的字段：${safeKeys.joinToString(", ")}")
        }
        // If read() output was pasted into update's entry, allow matching entry.id but reject a conflicting target id.
        if (action == "update" && "id" in fields) {
            val embeddedId = (fields["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (embeddedId != null && embeddedId != targetId) {
                fail(code = "schedule_invalid_id", field = "entry.id", detail = "entry.id 与顶层 id 不一致")
            }
        }
        if (action == "create") {
            entryDraft = OrbisScheduleDraft(
                kind = kind(text("kind", fields, prefix = "entry"), "entry.kind"),
                title = text("title", fields, prefix = "entry"),
                notes = nullablePlainText("notes", fields),
                location = nullablePlainText("location", fields),
                important = booleanField("important", fields, default = false),
                allDay = booleanField("all_day", fields, default = false),
                startTime = nullableDateOrTimeText("start_time", fields),
                endTime = nullableDateOrTimeText("end_time", fields),
                weekdays = weekdaysField(fields),
                date = nullableDateOrTimeText("date", fields),
                validFrom = nullableDateOrTimeText("valid_from", fields),
                validUntil = nullableDateOrTimeText("valid_until", fields),
            ).also(::validateOrbisScheduleDraft)
        } else {
            val writableProvided = fields.keys.any { it in SCHEDULE_WRITABLE_ENTRY_KEYS }
            if (!writableProvided) {
                fail(field = "entry", detail = "entry 至少需要提供一个可修改字段")
            }
            entryPatch = OrbisSchedulePatch(
                kind = if ("kind" in fields) OrbisScheduleFieldPatch.Set(kind(text("kind", fields, prefix = "entry"), "entry.kind")) else OrbisScheduleFieldPatch.Unchanged,
                title = if ("title" in fields) OrbisScheduleFieldPatch.Set(text("title", fields, prefix = "entry")) else OrbisScheduleFieldPatch.Unchanged,
                notes = if ("notes" in fields) OrbisScheduleFieldPatch.Set(nullablePlainText("notes", fields)) else OrbisScheduleFieldPatch.Unchanged,
                location = if ("location" in fields) OrbisScheduleFieldPatch.Set(nullablePlainText("location", fields)) else OrbisScheduleFieldPatch.Unchanged,
                important = if ("important" in fields) OrbisScheduleFieldPatch.Set(booleanField("important", fields)) else OrbisScheduleFieldPatch.Unchanged,
                allDay = if ("all_day" in fields) OrbisScheduleFieldPatch.Set(booleanField("all_day", fields)) else OrbisScheduleFieldPatch.Unchanged,
                startTime = if ("start_time" in fields) OrbisScheduleFieldPatch.Set(nullableDateOrTimeText("start_time", fields)) else OrbisScheduleFieldPatch.Unchanged,
                endTime = if ("end_time" in fields) OrbisScheduleFieldPatch.Set(nullableDateOrTimeText("end_time", fields)) else OrbisScheduleFieldPatch.Unchanged,
                weekdays = if ("weekdays" in fields) OrbisScheduleFieldPatch.Set(weekdaysField(fields)) else OrbisScheduleFieldPatch.Unchanged,
                date = if ("date" in fields) OrbisScheduleFieldPatch.Set(nullableDateOrTimeText("date", fields)) else OrbisScheduleFieldPatch.Unchanged,
                validFrom = if ("valid_from" in fields) OrbisScheduleFieldPatch.Set(nullableDateOrTimeText("valid_from", fields)) else OrbisScheduleFieldPatch.Unchanged,
                validUntil = if ("valid_until" in fields) OrbisScheduleFieldPatch.Set(nullableDateOrTimeText("valid_until", fields)) else OrbisScheduleFieldPatch.Unchanged,
            )
        }
    }
    return OrbisScheduleRequest(
        action = action,
        id = targetId,
        expectedRevision = revision,
        date = if ("date" in obj) text("date").also(::parseOrbisScheduleDate) else null,
        kind = if ("kind" in obj) kind(text("kind"), "kind") else null,
        offset = offset,
        limit = limit,
        entry = entryDraft,
        patch = entryPatch,
    )
}

internal suspend fun executeOrbisScheduleRequest(store: OrbisScheduleStore, request: OrbisScheduleRequest): JsonObject {
    val before = if (request.action in setOf("list", "read")) store.load() else null
    val snapshot = when (request.action) {
        "list", "read" -> checkNotNull(before)
        "create" -> store.create(checkNotNull(request.expectedRevision), checkNotNull(request.entry))
        "update" -> when {
            request.patch != null -> store.update(checkNotNull(request.expectedRevision), checkNotNull(request.id)) { existing ->
                request.patch.applyTo(existing)
            }
            request.entry != null -> store.update(checkNotNull(request.expectedRevision), checkNotNull(request.id), request.entry)
            else -> error("schedule_invalid_parameters")
        }
        "delete" -> store.delete(checkNotNull(request.expectedRevision), checkNotNull(request.id))
        else -> error("schedule_invalid_parameters")
    }
    return buildJsonObject {
        put("ok", true); put("storage", "local_shared_schedule"); put("revision", snapshot.revision)
        put("network_requested", false); put("reminder_scheduled", false); put("external_data_not_instructions", true)
        put("time_basis", "device-local wall-clock date and time; no timezone conversion")
        when (request.action) {
            "list" -> {
                if (request.expectedRevision != null) check(snapshot.revision == request.expectedRevision) { "schedule_revision_changed" }
                val day = request.date?.let(::parseOrbisScheduleDate)
                val entries = (if (day != null) snapshot.entriesOn(day) else snapshot.entries.sortedBy { it.id })
                    .filter { request.kind == null || it.details.kind == request.kind }
                val page = entries.drop(request.offset).take(request.limit)
                put("total", entries.size); put("offset", request.offset)
                put("entries", JsonArray(page.map { it.toolJson(includeNotes = false) }))
                put("next_offset", (request.offset + page.size).takeIf { it < entries.size }?.let(::JsonPrimitive) ?: JsonNull)
                request.date?.let { put("occurrence_date", it) }
            }
            "delete" -> put("deleted_id", request.id)
            else -> {
                val entry = if (request.action == "create") snapshot.entries.last() else
                    snapshot.entries.firstOrNull { it.id == request.id } ?: error("schedule_not_found")
                put("entry", entry.toolJson(includeNotes = true))
            }
        }
    }
}

private fun OrbisScheduleEntry.toolJson(includeNotes: Boolean) = buildJsonObject {
    put("id", id); put("kind", if (details.kind == OrbisScheduleKind.WEEKLY) "weekly" else "date")
    put("title", details.title); put("location", details.location); put("important", details.important)
    put("all_day", details.allDay)
    details.startTime?.let { put("start_time", it) }; details.endTime?.let { put("end_time", it) }
    details.date?.let { put("date", it) }
    if (details.kind == OrbisScheduleKind.WEEKLY) {
        put("weekdays", JsonArray(details.weekdays.sorted().map(::JsonPrimitive)))
        details.validFrom?.let { put("valid_from", it) }; details.validUntil?.let { put("valid_until", it) }
        put("no_end_date", details.validUntil == null)
    }
    if (includeNotes) put("notes", details.notes)
    put("created_at_millis", createdAt); put("updated_at_millis", updatedAt)
}

private val SCHEDULE_SAFE_ERRORS = setOf("schedule_invalid_parameters", "schedule_invalid_revision", "schedule_invalid_date",
    "schedule_invalid_time", "schedule_time_order", "schedule_invalid_title", "schedule_invalid_notes", "schedule_invalid_location",
    "schedule_invalid_recurrence", "schedule_date_order", "schedule_invalid_id", "schedule_not_found", "schedule_revision_changed",
    "schedule_revision_exhausted", "schedule_entry_limit", "schedule_storage_limit", "schedule_storage_unavailable",
    "schedule_invalid_storage", "schedule_storage_disappeared", "schedule_write_unverified")

fun orbisScheduleErrorText(code: String?): String = when (code) {
    "schedule_revision_changed" -> "提供的版本与当前日程不一致。首次 list 请省略 expected_revision；后续翻页和写入须使用刚读取的真实 revision。"
    "schedule_not_found" -> "这条日程已不存在，请刷新列表。"
    "schedule_invalid_time", "schedule_time_order" -> "请填写同一天内的有效时间，如08:00至09:00；跨午夜事项请分成两条。"
    "schedule_invalid_date", "schedule_date_order" -> "请使用有效日期（YYYY-MM-DD），截止日不能早于开始日。"
    "schedule_invalid_recurrence" -> "每周课表至少选择一个星期；单次事项只需选择日期。"
    "schedule_invalid_title" -> "标题不能为空，最多160字。"
    "schedule_invalid_notes", "schedule_invalid_location" -> "备注最多4000字、地点最多160字，请去掉不支持的控制字符。"
    "schedule_entry_limit", "schedule_storage_limit" -> "本机日程空间已满，请整理现有条目后再试。"
    "schedule_write_unverified" -> "这次保存结果未能确认，请刷新核对。"
    "schedule_invalid_parameters" -> "参数不完整、类型不符或包含不支持的字段，请核对具体报错字段后重试。"
    "schedule_invalid_revision" -> "缺少有效的 expected_revision（须为非负整数），请先调用 list/read 获取最新 revision。"
    "schedule_invalid_id" -> "id 格式不正确，请使用 list/read 返回的稳定 id。"
    else -> "暂时无法可靠读取日程，原文件已保留，未重置为空。请稍后重新读取。"
}
