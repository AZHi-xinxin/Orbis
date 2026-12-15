package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.body.*
import me.rerere.rikkahub.data.orbis.cloudtools.CloudToolInvocationContext

internal const val ORBIS_BODY_TOOL = "orbis_body"

internal const val BODY_INJECTION_TOOL_SUMMARY = "条件句：injection_rules读取配置；injection_save保存开关、是否对人类公开(visibleToHuman默认false)和整组规则，injection_rule_set按id新增或替换一条，injection_rule_delete删除一条。默认关闭时继续带入完整数值；开启后按条件带入你写的原句。"
internal const val BODY_INJECTION_TOOL_HELP = """
身体条件句配置独立于身体定义和drive。默认enabled=false，聊天继续带入原有完整数字。enabled=true时按规则顺序带入命中的text原句，多条用换行连接；没有命中时本轮身体文字为空。state始终可以读取精确数值。
条件句原文默认不对人类公开（visibleToHuman=false），后台身体记录仅显示折叠摘要；如你愿意让人类查看，可在injection_save中设injection.visibleToHuman=true（随时可改回false收回）。
action=injection_rules返回revision、injection_version和injection={enabled,rules,visibleToHuman?}。injection_save传expected_revision及完整injection；开关与公开性通过injection.enabled、injection.visibleToHuman设置。injection_rule_set传expected_revision和完整rule，按id新增或替换该条，其余配置保留；injection_rule_delete传expected_revision及id。expected_revision使用刚读到的injection_rules.revision。写入后返回保存结果、最新revision与完整injection，身体运行时也可修改。
每条rule={id,conditions:[{dimension,op,value或min/max}],text}，可选description填写备注，保存后可读回；自动注入使用text原句。dimension使用已发布身体维度id；同条conditions全部成立时命中。op=gte/lte分别比较本轮数值>=value/<=value；range比较min<=本轮数值<=max；delta_gte/delta_lte分别比较本轮数值减本会话上次记录的人类输入对应值>=value/<=value。第一次没有前次值时，差值条件不命中。数值按身体规则计算，text由你自由填写并按原文带入。
配置从后续新的人类输入起参与计算；同轮工具续聊与重试沿用该轮结果。规则示例：{"id":"sample","conditions":[{"dimension":"energy","op":"gte","value":60}],"text":"假设正文输出内容占位"}。先按自己的已发布维度和表达需要填写。drive仍按自身规则运行；私密维度和本机展开设置沿用原有规则。
"""

internal fun bodyTool(conversation: String, enabled: () -> Boolean,
    drive: ((String, JsonObject, String?) -> JsonObject)? = null,
    changed: () -> Unit = {}, address: HostUserAddress = HostUserAddress(), open: () -> BodyRepository) = Tool(
    name = ORBIS_BODY_TOOL,
    description = me.rerere.rikkahub.data.ai.tools.orbisToolFullDescription("orbis_body"),
    parameters = { InputSchema.Obj(buildJsonObject {
        put("action", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf("rules", "state", "visibility", "pause", "resume", "draft", "activate", "event", "undo", "self_report", "drive_rules", "drive_set", "drive_delete", "drive_history", "injection_rules", "injection_save", "injection_rule_set", "injection_rule_delete").map(::JsonPrimitive))) })
        val injectionCondition = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("properties", buildJsonObject {
                put("dimension", buildJsonObject { put("type", "string"); put("description", "已发布的身体维度id。") })
                put("op", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf("gte", "lte", "range", "delta_gte", "delta_lte").map(::JsonPrimitive))) })
                for (field in listOf("value", "min", "max")) put(field, buildJsonObject {
                    put("type", "number")
                    put("description", if (field == "value") "gte/lte的当前值阈值，或delta_gte/delta_lte的同会话相邻已记录人类输入差值阈值。" else "range的${if (field == "min") "下" else "上"}限，包含端点。")
                })
            })
            put("required", JsonArray(listOf("dimension", "op").map(::JsonPrimitive)))
        }
        val injectionRule = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("properties", buildJsonObject {
                put("id", buildJsonObject { put("type", "string"); put("description", "条件句规则的稳定id。") })
                put("conditions", buildJsonObject { put("type", "array"); put("items", injectionCondition); put("description", "全部条件成立时命中。") })
                put("text", buildJsonObject { put("type", "string"); put("description", "命中时带入聊天的完整原句。") })
                put("description", buildJsonObject { put("type", "string"); put("description", "可选备注，随规则保存和读回；自动注入使用text。") })
            })
            put("required", JsonArray(listOf("id", "conditions", "text").map(::JsonPrimitive)))
        }
        put("rule", injectionRule)
        put("injection", buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("description", "injection_save的完整配置；enabled默认false，visibleToHuman默认false（是否对人类公开展示条件句原文），rules按顺序匹配。")
            put("properties", buildJsonObject {
                put("enabled", buildJsonObject { put("type", "boolean") })
                put("visibleToHuman", buildJsonObject { put("type", "boolean"); put("description", "是否允许人类在后台身体记录里点击查看条件句原文，默认false不公开。") })
                put("rules", buildJsonObject { put("type", "array"); put("items", injectionRule) })
            })
        })
        put("drive", buildJsonObject { put("type", "object"); put("description", "私人驱动规则：dimension, threshold, prompt；可选 id, direction=above/below, upperThreshold(仅above，设置互斥区间上限，默认左闭右开), upperInclusive(仅配合upperThreshold，默认false), cooldownMinutes, rearm=after_reset/after_cooldown, enabled, devicePolicies(可选手机状态冷却倍率/最小冷却/暂缓策略数组，不设条数上限)。完整替换；参照工具说明。") })
        put("definition", buildJsonObject { put("type", "object"); put("description", "完整安全规则JSON，参照工具说明；未知字段会拒绝") })
        for(name in listOf("expected_revision", "version", "strength", "seq")) put(name, buildJsonObject {
            put("type", "integer")
            if (name == "expected_revision") put("description", "visibility/draft/activate/pause/resume使用state/rules的revision；injection_save/injection_rule_set/injection_rule_delete使用injection_rules的revision；drive_set/drive_delete使用drive_rules的独立revision，值均为整数。")
            if (name == "version") put("description", "仅 event 使用的规则版本；visibility 不接受此字段。")
        })
        for(name in listOf("event", "text", "id")) put(name, buildJsonObject { put("type", "string") })
        for(name in listOf("offset", "limit")) put(name, buildJsonObject { put("type", "integer"); put("description", "仅drive_history分页：offset默认0，limit默认20，范围1..50；id可用私人经历短编号精确查询。") })
        put("visible", buildJsonObject { put("type", "boolean"); put("description", "event记录的可见性。") })
        put("shared", buildJsonObject { put("type", "boolean"); put("description", "visibility：是否同意公开当前会话私密层，同时提供expected_revision。") })
    }, required = listOf("action")) }, needsApproval = { false }, execute = { raw ->
        val invocation = currentCoroutineContext()[CloudToolInvocationContext]
        val result = try { withContext(Dispatchers.IO) {
            check(enabled()) { "body_disabled" }
            val obj = raw as? JsonObject ?: error("body_parameters_invalid")
            require(obj.toString().toByteArray().size <= 131072) { "body_definition_limit" }
            val action = (obj["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("body_parameters_invalid")
            val fields = when(action) {
                "rules", "state", "drive_rules", "injection_rules" -> emptySet(); "drive_history" -> setOf("id", "offset", "limit"); "drive_set" -> setOf("drive", "expected_revision"); "drive_delete" -> setOf("id", "expected_revision"); "draft" -> setOf("definition", "expected_revision")
                "injection_save" -> setOf("injection", "expected_revision")
                "injection_rule_set" -> setOf("rule", "expected_revision")
                "injection_rule_delete" -> setOf("id", "expected_revision")
                "visibility" -> setOf("shared", "expected_revision")
                "activate", "pause", "resume" -> setOf("expected_revision"); "event" -> setOf("event", "version", "strength", "visible")
                "undo" -> setOf("seq"); "self_report" -> setOf("text"); else -> error("body_parameters_invalid")
            }
            if (action == "visibility") validateBodyVisibility(obj)
            require(obj.keys.all { it == "action" || it in fields }) { "body_parameters_invalid" }
            fun num(name: String): Long = (obj[name] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: error("body_parameters_invalid")
            fun text(name: String): String = (obj[name] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("body_parameters_invalid")
            val repo = open()
            if (action.startsWith("drive_")) {
                val key = invocation?.takeIf { it.conversationId == conversation }?.let { "$conversation:${it.messageId}:${it.toolCallId}" }
                checkNotNull(drive) { "body_drive_unavailable" }(action, obj, key)
            } else if (action == "injection_rules") buildJsonObject {
                put("ok", true)
                putBodyInjection(repo.snapshot())
            } else if(action == "state") buildJsonObject {
                val state = repo.viewSnapshot(); val definition = state.versions.lastOrNull()?.definition ?: BodyDefinition(triggerMode = "auto")
                val session = state.snapshot.sessions[conversation]
                put("ok", true); put("running", state.running); put("revision", state.revision)
                put("version", state.versions.lastOrNull()?.version ?: 0); put("triggerMode", definition.triggerMode)
                put("privateShared", session?.privateShared == true)
                put("values", buildJsonObject { BodyRules.values(state.snapshot, conversation, definition).forEach { (id, value) -> put(id, value) } })
                put("cooldownUntil", state.auto.cooldownUntil)
                repo.currentDeviceSegment()?.let { seg ->
                    put("device", buildJsonObject {
                        put("screen", seg.snapshot.screen)
                        put("motion", seg.snapshot.motion)
                        seg.snapshot.charging?.let { put("charging", it) }
                        put("inCall", seg.snapshot.inCall)
                        put("sinceAt", seg.startAt)
                    })
                }
                putBodySetup(state, address)
            } else if(action == "rules") buildJsonObject {
                val state = repo.snapshot(); put("ok", true); put("running", state.running); put("revision", state.revision)
                put("version", state.versions.lastOrNull()?.version ?: 0)
                val definition = state.versions.lastOrNull()?.definition ?: BodyDefinition(triggerMode = "auto")
                put("definition", JsonObject(BodyRules.json.encodeToJsonElement(definition).jsonObject +
                    ("triggerMode" to JsonPrimitive(definition.triggerMode))))
                put("has_draft", state.draft != null)
                putBodySetup(state, address)
            } else {
                require(invocation?.conversationId == conversation) { "body_invocation_missing" }
                val key = "$conversation:${invocation!!.messageId}:${invocation.toolCallId}"
                when(action) {
                    "injection_save" -> repo.configureInjection(conversation,
                        decodeBodyInjectionConfig(obj["injection"]),
                        num("expected_revision"), key)
                    "injection_rule_set" -> repo.setInjectionRule(conversation,
                        decodeBodyInjectionRule(obj["rule"]),
                        num("expected_revision"), key)
                    "injection_rule_delete" -> repo.deleteInjectionRule(conversation, text("id"), num("expected_revision"), key)
                    "visibility" -> {
                        val shared = (obj["shared"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: error("body_parameters_invalid")
                        repo.sharePrivate(conversation, shared, num("expected_revision"), key)
                    }
                    "pause", "resume" -> repo.setRunningFromTool(conversation, action == "resume", num("expected_revision"), key)
                    "draft" -> {
                        val definition = obj["definition"] as? JsonObject ?: error("body_parameters_invalid")
                        val explicitMode = if ("triggerMode" in definition) definition else JsonObject(definition +
                            ("triggerMode" to JsonPrimitive(BodySetup.defaultDraftMode(repo.snapshot()))))
                        repo.define(BodyRules.json.decodeFromJsonElement(explicitMode), num("expected_revision"), key)
                    }
                    "activate" -> repo.activate(num("expected_revision"), key)
                    "event" -> {
                        val version = num("version"); require(version in 1..Int.MAX_VALUE.toLong()) { "body_version_changed" }
                        val strength = if("strength" in obj) num("strength") else 0
                        require(strength in 0..3) { "body_strength_invalid" }
                        val visible = if("visible" !in obj) true else (obj["visible"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: error("body_parameters_invalid")
                        repo.event(conversation, text("event"), strength.toInt(), visible, key, version.toInt())
                    }
                    "undo" -> repo.undo(conversation, num("seq"), key)
                    "self_report" -> repo.selfReport(conversation, text("text"), key)
                }
                if (action in setOf("activate", "pause", "resume")) changed()
                buildJsonObject {
                    put("ok", true); put("status", "已记"); put("seq", repo.receiptSeq(key))
                    if (action.startsWith("injection_")) putBodyInjection(repo.snapshot())
                    if (action in setOf("draft", "activate", "pause", "resume", "visibility")) {
                        val state = repo.snapshot()
                        put("revision", state.revision); put("version", state.versions.lastOrNull()?.version ?: 0)
                        put("has_draft", state.draft != null)
                        put("running", state.running)
                        if (action == "visibility") put("privateShared", state.snapshot.sessions[conversation]?.privateShared == true)
                    }
                    // Even a legacy caller that only sends events learns that auto is available.
                    putBodySetup(repo.snapshot(), address)
                }
            }
        } } catch(cancelled: CancellationException) { throw cancelled }
        catch(error: Exception) { buildJsonObject {
            val code = if (error is BodyVisibilityParametersError || error is BodyInjectionParametersError) "body_parameters_invalid"
                else error.message?.takeIf { it.matches(Regex("body_[a-z_]+")) } ?: "body_unavailable"
            put("ok", false); put("code", code)
            if (error is BodyInjectionParametersError) {
                put("parameter_errors", buildJsonArray { add(error.toJson()) })
            }
            if (error is BodyVisibilityParametersError) {
                put("action", "visibility")
                put("parameter_errors", JsonArray(error.problems.map(::JsonPrimitive)))
                put("allowed_fields", JsonArray(listOf("action", "shared", "expected_revision").map(::JsonPrimitive)))
                put("retry_hint", address.template("先读state.revision，再用action=visibility、shared=布尔值、expected_revision=刚读到的revision整数提交。人类通过本机开关选择展开。"))
            }
            put("message", when (code) {
                "body_parameters_invalid" -> when (error) {
                    is BodyVisibilityParametersError -> "参数未通过，未写入：${error.problems.joinToString("；")}。visibility 只接受 action、shared、expected_revision。visible 只用于 event。"
                    is BodyInjectionParametersError -> error.userMessage()
                    else -> "参数未通过，未写入；请按 action 使用对应字段及类型，勿混用其他动作的字段。"
                }
                "body_invocation_missing" -> address.template("应用未提供匹配的会话调用信息，未写入。先修复或更新应用的工具执行链。")
                "body_pause_before_definition" -> address.template("当前正在运行，请先调用 pause 暂停，再 draft/activate 修改规则，最后 resume 继续。")
                "body_definition_empty" -> "尚无已发布规则。先 draft 定义、再 activate 发布，之后调用 resume 开始运行。"
                "body_private_downgrade_forbidden" -> address.template("该维度已标为私密，请保留private=true；用visibility选择是否公开，人类选择是否展开。")
                "body_manual_event_disabled", "body_auto_undo_disabled" -> "当前为auto，系统按规则触发事件与计算。可读state，或暂停后修改规则。"
                "body_cooling_active" -> "当前仍在规则配置的冷静期，尚未恢复运行；可读state核对结束时间。"
                "body_drive_revision_changed" -> "驱动规则已变化，请读drive_rules并使用其独立revision修改。"
                "body_drive_dimension_missing" -> "该维度尚未发布；先按正常身体规则流程发布，再配置驱动。"
                "body_drive_rule_invalid", "body_drive_threshold_invalid" -> "核对drive参数：threshold须在维度范围内；若设置upperThreshold须direction=above且大于threshold并在维度范围内，upperInclusive仅能配合upperThreshold使用；after_cooldown必须设置大于0的cooldownMinutes。"
                "body_drive_policy_invalid" -> "核对drive.devicePolicies参数：每条须唯一id、合法condition(states必填)、cooldownMultiplier(0.1..100)、minCooldownMinutes(0..10080)。"
                "body_device_condition_invalid", "body_device_effect_invalid", "body_device_effect_duplicate", "body_device_effect_dimension_missing", "body_device_effect_range_invalid" -> "核对definition.deviceEffects参数：每条须唯一id、已定义dimension、合法condition(states取screen_off/screen_on_locked/unlocked_orbis/unlocked_other，可选motion/charging/inCall/afterMinutes/untilMinutes)、mode(add/multiply_absence/override)、有限perHour/factor及维度范围内的minValue/maxValue。"
                "body_device_event_invalid", "body_device_event_duplicate", "body_device_event_missing_rule" -> "核对definition.deviceEvents参数：每条须唯一id、trigger(on_enter/on_exit)、合法condition、已定义的rules.event，afterCondition仅限on_enter，cooldownMinutes为0..1440。"
                "body_drive_memory_ambiguous" -> "私人经历短编号对应多条记录；用drive_history分页取得完整eventId后精确查询。"
                "body_injection_rule_missing" -> "未找到该条件句规则，请用injection_rules读取当前id。"
                "body_injection_duplicate_rule", "body_injection_rule_id" -> "请为每条条件句使用唯一的稳定id。"
                "body_injection_conditions_empty" -> "请在conditions中填写至少一个匹配条件。"
                "body_injection_nonfinite", "body_injection_threshold_invalid", "body_injection_range_invalid", "body_injection_operator_invalid" -> "请核对op及数值参数：gte/lte/delta_gte/delta_lte使用value；range使用包含端点的min与max。"
                "body_injection_dimension_missing" -> "条件中的dimension须使用已发布身体维度的id，可用rules读取。"
                "body_disabled" -> address.template("当前助手尚未启用身体模块，请先由人类开启模块，再从新的聊天轮次调用。")
                else -> "本次未确认完成；请读 rules 核对版本，并根据 code 检查参数。"
            })
        } }
        listOf(UIMessagePart.Text(result.toString()))
    },
)

private fun JsonObjectBuilder.putBodyInjection(state: BodyState) {
    put("revision", state.revision)
    put("injection_version", state.injectionVersions.lastOrNull()?.version ?: 0)
    put("injection", BodyRules.json.encodeToJsonElement(state.injectionConfig()))
}

private class BodyVisibilityParametersError(val problems: List<String>) : IllegalArgumentException()

private fun validateBodyVisibility(obj: JsonObject) {
    val problems = buildList {
        val extra = obj.keys - setOf("action", "shared", "expected_revision")
        if (extra.isNotEmpty()) add("含不适用于 visibility 的字段：${extra.sorted().take(8).joinToString(", ") { it.take(64) }}")
        val shared = obj["shared"] as? JsonPrimitive
        if (shared == null || shared.isString || shared.booleanOrNull == null) add("shared 必须是 true 或 false 布尔值")
        val revision = obj["expected_revision"] as? JsonPrimitive
        if (revision == null || revision.isString || revision.longOrNull == null) add("expected_revision 必须是 state.revision 的整数")
    }
    if (problems.isNotEmpty()) throw BodyVisibilityParametersError(problems)
}

private fun JsonObjectBuilder.putBodySetup(state: BodyState, address: HostUserAddress) {
    put("triggerMode", state.versions.lastOrNull()?.definition?.triggerMode ?: "unconfigured")
    put("defaultTriggerMode", "auto")
    val notice = BodySetup.notice(state)
    put("setup", buildJsonObject {
        put("needs_attention", notice != null)
        put("code", notice?.code ?: "auto_ready")
        notice?.let { put("message", address.template(it.aiNextStep)) }
    })
}
