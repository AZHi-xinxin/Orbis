package me.rerere.rikkahub.data.ai.tools

import java.math.BigDecimal
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ToolRejectedBeforeExecutionException
import me.rerere.rikkahub.data.orbis.sentinel.*

/** Trusted caller scope, never IDs supplied by the model. Opening this factory does not start observation. */
internal fun createOrbisSentinelTools(controller: OrbisSentinels, assistantId: String, conversationId: String,
    plugin: OrbisSentinelPlugin? = null, address: HostUserAddress = HostUserAddress()): List<Tool> =
    createOrbisSentinelTools(controller.rules, assistantId, conversationId,
        onChanged = controller::reschedule, editRule = controller::withRuleEdit,
        runtimeStatus = { controller.runtimeState.value }, plugin = plugin,
        targetAvailable = controller::targetAvailable, address = address,
        humanWakeupMode = {
            runCatching {
                org.koin.core.context.GlobalContext.get()
                    .get<me.rerere.rikkahub.data.datastore.SettingsStore>().settingsFlow.value
                    .assistants.firstOrNull { it.id.toString() == assistantId }?.wakeupRefusalMode
            }.getOrNull() ?: OrbisWakeupRefusalMode.MUST_REPLY
        },
        globalStaleAlertHours = {
            runCatching { controller.globalStaleAlertHours(assistantId) }.getOrNull()
        })

/** Pure test seam; no Android, service, permission or device access unless explicitly supplied by the host. */
internal fun createOrbisSentinelTools(
    store: OrbisSentinelRuleStore,
    assistantId: String,
    conversationId: String,
    onChanged: () -> Unit = {},
    now: () -> Long = System::currentTimeMillis,
    editRule: suspend (String, OrbisSentinelBinding, () -> OrbisSentinelRule?) -> OrbisSentinelRule? = { _, _, edit -> edit() },
    runtimeStatus: () -> OrbisSentinelRuntimeState? = { null },
    plugin: OrbisSentinelPlugin? = null,
    targetAvailable: suspend (OrbisSentinelBinding) -> Boolean = { true },
    address: HostUserAddress = HostUserAddress(),
    humanWakeupMode: () -> OrbisWakeupRefusalMode = { OrbisWakeupRefusalMode.MUST_REPLY },
    globalStaleAlertHours: () -> Double? = { null },
): List<Tool> {
    // Fail closed for a missing host identity; do not invent a current/latest conversation.
    listOf(assistantId, conversationId).forEach {
        require(runCatching { UUID.fromString(it).toString().equals(it, ignoreCase = true) }.getOrDefault(false)) {
            "sentinel_trusted_target_invalid"
        }
    }
    fun owned(id: String): OrbisSentinelRule = store.get(id)?.takeIf { it.assistantId == assistantId }
        ?: error("该哨兵不存在或不属于当前 AI。")

    fun localArgs(args: JsonElement, allowed: Set<String>) = sentinelArgs(args, allowed, address)

    val currentBinding = OrbisSentinelBinding(assistantId, conversationId)
    suspend fun requireCurrentTarget() = sentinelPrewrite(
        "当前调用窗口已删除、归属已变或暂时无法核验；未创建或迁移哨兵。请在该 AI 的现有窗口发新消息后重试。",
    ) { require(targetAvailable(currentBinding)) }

    suspend fun ruleJson(rule: OrbisSentinelRule, includePrompt: Boolean, state: OrbisSentinelState): JsonObject {
        val available = try { targetAvailable(rule.binding) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        return JsonObject(rule.sentinelJson(includePrompt, state) + buildJsonObject {
            put("target_status", when (available) { true -> "available"; false -> "unavailable"; null -> "unknown" })
            put("bound_to_current_conversation", rule.binding == currentBinding)
            if (available != true) {
                put("next_due_at_ms", JsonNull)
                put("target_note", if (available == null) "暂时无法核验目标；不能据此判断会话已删除。"
                    else if (rule.plugin != null) "固定会话已不存在或不再属于该 AI；此规则来自插件，请在插件设置中重新绑定。"
                    else "固定会话已不存在或不再属于该 AI；可在希望接收提醒的窗口调用 orbis_sentinel_rebind(rule_id)。无需删除聊天或重建规则。")
            }
        })
    }

    suspend fun changedResult(rule: OrbisSentinelRule?, deletedId: String? = null, reschedule: Boolean = true): List<UIMessagePart> {
        val scheduled = if (!reschedule) false else try { onChanged(); true }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }
        val state = store.refresh()
        return sentinelResult(buildJsonObject {
            put("saved", true)
            put("current_conversation_id", conversationId)
            rule?.let { put("rule", ruleJson(it, includePrompt = true, state = state)) }
            deletedId?.let { put("deleted_rule_id", it); put("historical_receipts_retained", true) }
            put("human_master_enabled", state.enabled)
            put("runtime_reschedule_requested", scheduled)
            put("runtime", sentinelRuntimeJson(runtimeStatus()))
            rule?.let { saved ->
                put("usage", address.template(orbisSentinelGuide.first { it.type == saved.type.name.lowercase() }.instructions))
                put("timestamp", "每次唤醒由宿主自动附带真实日期、时间、时区；无需另填。")
            }
            put("note", if (!reschedule) "称呼已保存，后续新通知生效；未重新调度、结算旧预约或改写已暂存正文。"
                else if (scheduled) address.template("规则已保存并请求更新后台调度，但不代表服务已经运行或 AI 已被唤醒。总开关只由人类控制；请查询运行状态和执行记录。")
                else "规则已保存，但后台运行状态未确认；请查询规则和执行记录，不要因启动失败重复新建。")
        })
    }

    suspend fun editOwned(
        id: String,
        validate: (OrbisSentinelRule) -> Unit = {},
        edit: (OrbisSentinelRule) -> OrbisSentinelRule?,
    ): OrbisSentinelRule? {
        val old = sentinelOwnedPrewrite { owned(id) }
        // Reject malformed configuration before settling any pending occurrence.
        sentinelPrewrite("哨兵配置校验未通过；未修改任何配置。") { validate(old) }
        return editRule(id, old.binding) { edit(owned(id)) }
    }

    return listOf(
        Tool(name = "orbis_sentinel_guide",
            description = "按需查询所有本机哨兵的用途、简单创建示例、默认值及权限边界。只读。category 不填返回全部。",
            parameters = { sentinelSchema(buildJsonObject { put("category", sentinelString(orbisSentinelGuide.map { it.type })) }) },
            needsApproval = { false }, execute = { args ->
                val category = localArgs(args, setOf("category")).sentinelString("category")
                require(category == null || orbisSentinelGuide.any { it.type == category }) { "未知类别，请省略 category 查看所有类别。" }
                sentinelResult(buildJsonObject {
                    put("current_conversation_id", conversationId)
                    put("common", address.template(ORBIS_SENTINEL_COMMON_GUIDE))
                    put("categories", buildJsonArray {
                        orbisSentinelGuide.filter { category == null || it.type == category }.forEach { entry ->
                            add(buildJsonObject { put("type", entry.type); put("title", entry.title)
                                put("instructions", address.template(entry.instructions))
                                val example = Json.parseToJsonElement(entry.example).jsonObject
                                put("create_example", if (entry.type == "once") JsonObject(example + ("due_at_ms" to JsonPrimitive(now() + 3_600_000L))) else example) })
                        }
                    })
                })
            }),
        Tool(name = "orbis_sentinel_list",
            description = "只读查询当前 AI 的本机哨兵，可跨本 AI 的聊天窗口。返回规则概要、人类总开关与分页；原文和执行记录用 orbis_sentinel_read。",
            parameters = { sentinelSchema(buildJsonObject {
                put("offset", sentinelInteger(minimum = 0))
                put("limit", sentinelInteger(minimum = 1, maximum = 50))
            }) }, needsApproval = { false }, execute = { args ->
                val obj = localArgs(args, setOf("offset", "limit"))
                val offset = obj.sentinelPage("offset", 0, 0, Int.MAX_VALUE)
                val limit = obj.sentinelPage("limit", 20, 1, 50)
                val state = store.refresh()
                val all = state.rules.filter { it.assistantId == assistantId && it.pendingAutoDeleteEventId == null }
                    .sortedByDescending { it.updatedAtMs }
                val page = all.drop(offset).take(limit)
                val atNow = now()
                val defaultStaleHours = globalStaleAlertHours()
                val staleWarnings = buildJsonArray {
                    all.forEach { r ->
                        val limitHours = r.refusalConfig?.staleAlertHours ?: defaultStaleHours ?: return@forEach
                        val limitMs = (limitHours * 3_600_000.0).toLong()
                        val disabledElapsed = r.disabledSinceMs?.takeIf { !r.enabled }?.let { atNow - it }
                        val unarmedElapsed = r.unarmedSinceMs?.takeIf { r.enabled && !r.armed }?.let { atNow - it }
                        if (disabledElapsed != null && disabledElapsed >= limitMs) {
                            add(buildJsonObject {
                                put("rule_id", r.id); put("name", r.name); put("reason", "disabled_too_long")
                                put("elapsed_hours", (disabledElapsed / 360_000L) / 10.0)
                            })
                        } else if (unarmedElapsed != null && unarmedElapsed >= limitMs) {
                            add(buildJsonObject {
                                put("rule_id", r.id); put("name", r.name); put("reason", "unarmed_too_long")
                                put("elapsed_hours", (unarmedElapsed / 360_000L) / 10.0)
                            })
                        }
                    }
                }
                val mode = humanWakeupMode()
                val profileGroups = all.filter { !it.topicReminder && !it.profileGroup.isNullOrBlank() }
                    .groupBy { checkNotNull(it.profileGroup) }
                sentinelResult(buildJsonObject {
                    put("current_conversation_id", conversationId)
                    put("human_master_enabled", state.enabled)
                    put("human_auto_clean_completed_once", state.autoCleanCompletedOnce)
                    put("human_wakeup_refusal_mode", mode.name.lowercase())
                    put("human_wakeup_refusal_mode_label", wakeupRefusalModeLabel(mode))
                    if (profileGroups.isNotEmpty()) {
                        put("profile_groups", buildJsonObject {
                            profileGroups.toSortedMap().forEach { (group, groupRules) ->
                                put(group, buildJsonObject {
                                    put("enabled", groupRules.count { it.enabled })
                                    put("total", groupRules.size)
                                })
                            }
                        })
                    }
                    if (staleWarnings.isNotEmpty()) put("stale_warnings", staleWarnings)
                    put("runtime", sentinelRuntimeJson(runtimeStatus()))
                    put("rules", buildJsonArray { page.forEach { add(ruleJson(it, includePrompt = false, state = state)) } })
                    put("total", all.size)
                    put("next_offset", offset.coerceAtMost(all.size) + page.size)
                    put("note", address.template("enabled控制规则自身状态；自动唤醒还需人类开启总开关。规则绑定固定目标；迁移时在目标窗口调用orbis_sentinel_rebind(rule_id)。"))
                })
            }),
        Tool(name = "orbis_sentinel_read",
            description = "读取当前 AI 的指定本机哨兵原文、条件、固定绑定、待处理状态和执行记录。规则删除后仍可用已知 rule_id 查询保留的执行记录。offset/limit 仅分页执行记录。",
            parameters = { sentinelSchema(buildJsonObject {
                put("rule_id", sentinelString())
                put("offset", sentinelInteger(minimum = 0))
                put("limit", sentinelInteger(minimum = 1, maximum = 50))
            }, listOf("rule_id")) }, needsApproval = { false }, execute = { args ->
                val obj = localArgs(args, setOf("rule_id", "offset", "limit"))
                val id = obj.sentinelRequiredString("rule_id")
                val rule = store.get(id)
                require(rule == null || rule.assistantId == assistantId) { "该哨兵不存在或不属于当前 AI。" }
                val records = store.executions(ruleId = id).filter { it.assistantId == assistantId }.sortedByDescending { it.updatedAtMs }
                require(rule != null || records.isNotEmpty()) { "该哨兵不存在或不属于当前 AI。" }
                val offset = obj.sentinelPage("offset", 0, 0, Int.MAX_VALUE)
                val limit = obj.sentinelPage("limit", 20, 1, 50)
                val page = records.drop(offset).take(limit)
                val state = store.refresh()
                sentinelResult(buildJsonObject {
                    put("current_conversation_id", conversationId)
                    put("rule", rule?.let { ruleJson(it, includePrompt = true, state = state) } ?: JsonNull)
                    put("rule_deleted", rule == null)
                    put("human_master_enabled", state.enabled)
                    put("runtime", sentinelRuntimeJson(runtimeStatus()))
                    put("executions", buildJsonArray { page.forEach { add(it.sentinelExecutionJson()) } })
                    put("total_executions", records.size)
                    put("next_offset", offset.coerceAtMost(records.size) + page.size)
                    put("note", "规则原文保持原样。新通知独立进入固定对话，不因旧回复失败停止后续投递。模型每条只尝试一次，单条失败不影响后续；旧 skipped 表示当时未发送，不排队、不补发。修改规则时宿主先核对旧预约，不重复投递。")
                })
            }),
        Tool(name = "orbis_sentinel_create",
            description = "创建本机哨兵。长期类别：ritual 每日仪式（daily_at_local+prompt，可选随机窗口）；agreement 静默约定（默认30分钟/50%/23:30–07:30静默+prompt）；screen_observation 屏幕观察（支持 fixed 固定间隔 30–180 分钟 与 flexible 灵活模式按 leave_orbis_seconds/chat_idle_seconds 在外部亮屏才观察，支持 refusable 隐藏判断决定回复/拍一拍/安静，播报纯附图+一句话）；night_usage 默认00:00–07:30非聊天应用5分钟；screen_on 默认常亮10分钟；low_battery 低电量默认100%；geofence 沿用人类围栏；touch 触屏+prompt。once 用due_at_ms+prompt预约一次。系统事实类使用设备事实生成提醒。细节/示例可查orbis_sentinel_guide。",
            parameters = { sentinelSchema(sentinelConfigurationProperties(), listOf("type")) },
            needsApproval = { false }, execute = { args ->
                requireCurrentTarget()
                val candidate = sentinelPrewrite("哨兵参数无效，本次未写入或预约。once填写type=once、due_at_ms（未来Unix毫秒）、prompt。其他类型可用orbis_sentinel_guide查看对应字段。") {
                    val obj = localArgs(args, SENTINEL_CONFIGURATION_KEYS)
                    val type = sentinelType(obj.sentinelRequiredString("type"))
                    val at = now()
                    val initial = OrbisSentinelRule(assistantId = assistantId, conversationId = conversationId, type = type, plugin = plugin,
                        prompt = obj.sentinelString("prompt") ?: "", enabled = true, createdAtMs = at, updatedAtMs = at)
                    initial.withSentinelConfiguration(obj, newRule = true).also { requireFutureOnceTime(it, at) }
                }
                // Storage/scheduling failures after this boundary can have side effects.
                // They MUST remain unknown rather than falsely claiming nothing happened.
                changedResult(store.create(candidate))
            }),
        Tool(name = "orbis_sentinel_update",
            description = "修改当前 AI 已有本机哨兵的内容、条件或规则启用状态，可跨本 AI 窗口管理；迁移到当前窗口请另用 orbis_sentinel_rebind。只传要改的字段，prompt 原样保存；custom_address可单独设置此条称呼，空串恢复全局。仅改称呼不取消旧预约，已暂存文本保持。类型改变时须提供新类型条件。宿主先核对旧预约：已送达的不重发，未送达的旧预约结束后再修改。",
            parameters = { sentinelSchema(buildJsonObject {
                put("rule_id", sentinelString()); sentinelConfigurationProperties().forEach { (key, value) -> put(key, value) }
            }, listOf("rule_id")) }, needsApproval = { false }, execute = { args ->
                val (obj, id) = sentinelPrewrite("哨兵更新参数无效；未修改任何配置。") {
                    val parsed = localArgs(args, SENTINEL_CONFIGURATION_KEYS + "rule_id")
                    require(parsed.keys.any { it != "rule_id" }) { "请至少提供一个要修改的规则字段。" }
                    parsed to parsed.sentinelRequiredString("rule_id")
                }
                val cancelPending = obj.sentinelBoolean("cancel_pending_relaxation") == true
                if (cancelPending && obj.keys == setOf("rule_id", "cancel_pending_relaxation")) {
                    val cancelled = editOwned(id) { store.cancelPendingRelaxation(id, it.binding, now()) }
                    return@Tool changedResult(checkNotNull(cancelled), reschedule = false)
                }
                val addressOnly = obj.keys == setOf("rule_id", "custom_address")
                var scheduledRelaxationNote: String? = null
                val updated = try {
                    if (addressOnly) {
                        val old = sentinelOwnedPrewrite { owned(id) }
                        val name = sentinelPrewrite("称呼需要1–40字且不能换行；空字符串恢复全局。未改动规则。") {
                            obj.sentinelRequiredString("custom_address").takeUnless { it.isEmpty() }
                                ?.also { validateSentinelAddress(it) }
                        }
                        store.setRuleAddress(id, old.binding, name)
                    } else editOwned(id, validate = {
                        it.withSentinelConfiguration(obj).also { candidate ->
                            if (candidate.enabled) requireFutureOnceTime(candidate, now())
                        }
                    }) { current ->
                        val at = now()
                        val candidate = current.withSentinelConfiguration(obj)
                        if (isSentinelRelaxationEdit(current, candidate)) {
                            val delayMin = checkNotNull(current.refusalConfig?.conflictProtectionDelayMinutes)
                            val effAt = at + delayMin * 60_000L
                            scheduledRelaxationNote = "已触发你自设的冲突保护延迟（${delayMin} 分钟），该关闭或放宽改动将于 ${sentinelLocalTime(effAt, current.timezone)} 生效；期间可调用 orbis_sentinel_update(rule_id=\"$id\", cancel_pending_relaxation=true) 撤回。"
                            store.schedulePendingRelaxation(
                                id = id,
                                expected = current.binding,
                                relaxation = PendingSentinelRelaxation(
                                    requestedAtMs = at,
                                    effectiveAtMs = effAt,
                                    action = if (current.enabled && !candidate.enabled && candidate.refusalConfig == current.refusalConfig) "disable" else "relax",
                                    targetEnabled = candidate.enabled,
                                    targetRefusalConfig = candidate.refusalConfig,
                                ),
                                now = at,
                            )
                        } else {
                            store.update(id, current.binding, at) {
                                val next = it.withSentinelConfiguration(obj)
                                if (cancelPending) next.copy(pendingRelaxation = null) else next
                            }
                        }
                    }
                } catch (failure: IllegalArgumentException) {
                    if (failure.message == "sentinel_event_pending") error("该规则仍有待处理事件，未改写。请用 orbis_sentinel_read(rule_id) 查看状态后重试。")
                    throw failure
                }
                if (scheduledRelaxationNote != null) {
                    val state = store.refresh()
                    sentinelResult(buildJsonObject {
                        put("saved", true)
                        put("delayed_by_conflict_protection", true)
                        put("note", scheduledRelaxationNote)
                        put("rule", ruleJson(checkNotNull(updated), includePrompt = true, state = state))
                    })
                } else {
                    changedResult(checkNotNull(updated), reschedule = !addressOnly)
                }
            }),
        Tool(name = "orbis_sentinel_rebind",
            description = "明确把当前 AI 的一条本机哨兵迁移到本次调用所在的聊天窗口，适用于原窗口删除或主动换窗。仅传 rule_id，目标由宿主核验；插件规则不可迁移。保留原文、启停状态与历史，旧事件不补发；已过期的一次性提醒仍需另设未来时间。",
            parameters = { sentinelRuleIdSchema() }, needsApproval = { false }, execute = { args ->
                val id = sentinelPrewrite("迁移参数无效；仅传 rule_id，未修改任何配置。") {
                    localArgs(args, setOf("rule_id")).sentinelRequiredString("rule_id")
                }
                val old = sentinelOwnedPrewrite { owned(id) }
                sentinelPrewrite("插件创建的哨兵固定跟随插件绑定，请从插件设置调整；未修改任何配置。") {
                    require(plugin == null && old.plugin == null)
                }
                requireCurrentTarget()
                // Idempotent rebind to the same window must not settle pending work or reset its clock.
                val updated = if (old.binding == currentBinding) old else editRule(id, old.binding) {
                    store.rebind(id, old.binding, currentBinding, now())
                }
                changedResult(checkNotNull(updated))
            }),
        Tool(name = "orbis_sentinel_pause", description = "暂停当前 AI 的一条本机哨兵，可跨本 AI 窗口。保留原文、固定目标与历史。若启用了冲突保护，暂停将延迟生效且期间可撤回。",
            parameters = { sentinelRuleIdSchema() }, needsApproval = { false }, execute = { args ->
                val id = localArgs(args, setOf("rule_id")).sentinelRequiredString("rule_id")
                var delayNote: String? = null
                val updated = editOwned(id) { current ->
                    val delayMin = current.refusalConfig?.conflictProtectionDelayMinutes
                    val at = now()
                    if (current.enabled && delayMin != null && delayMin > 0) {
                        val effAt = at + delayMin * 60_000L
                        delayNote = "已触发冲突保护延迟（${delayMin} 分钟），将于 ${sentinelLocalTime(effAt, current.timezone)} 自动暂停；期间可调用 orbis_sentinel_update(rule_id=\"$id\", cancel_pending_relaxation=true) 撤回。"
                        store.schedulePendingRelaxation(id, current.binding, PendingSentinelRelaxation(at, effAt, "disable", targetEnabled = false), at)
                    } else {
                        store.pause(id, current.binding, at)
                    }
                }
                if (delayNote != null) {
                    sentinelResult(buildJsonObject {
                        put("saved", true); put("delayed_by_conflict_protection", true); put("note", delayNote)
                        put("rule", ruleJson(checkNotNull(updated), includePrompt = true, state = store.refresh()))
                    })
                } else changedResult(checkNotNull(updated))
            }),
        Tool(name = "orbis_sentinel_resume", description = "恢复当前 AI 的一条本机哨兵，可跨本 AI 窗口。已完成的一次性规则需先更新为新的 due_at_ms。",
            parameters = { sentinelRuleIdSchema() }, needsApproval = { false }, execute = { args ->
                val id = localArgs(args, setOf("rule_id")).sentinelRequiredString("rule_id")
                changedResult(checkNotNull(editOwned(id, validate = { requireFutureOnceTime(it, now()) }) {
                    store.resume(id, it.binding, now())
                }))
            }),
        Tool(name = "orbis_sentinel_delete", description = "删除当前 AI 的一条本机哨兵，可跨本 AI 窗口。只删除规则，不删除既有执行/送达记录或聊天。若启用了冲突保护，删除将延迟生效且期间可撤回。",
            parameters = { sentinelRuleIdSchema() }, needsApproval = { false }, execute = { args ->
                val id = localArgs(args, setOf("rule_id")).sentinelRequiredString("rule_id")
                var delayNote: String? = null
                val res = editOwned(id) { current ->
                    val delayMin = current.refusalConfig?.conflictProtectionDelayMinutes
                    val at = now()
                    if (delayMin != null && delayMin > 0) {
                        val effAt = at + delayMin * 60_000L
                        delayNote = "已触发冲突保护延迟（${delayMin} 分钟），将于 ${sentinelLocalTime(effAt, current.timezone)} 自动删除；期间可调用 orbis_sentinel_update(rule_id=\"$id\", cancel_pending_relaxation=true) 撤回。"
                        store.schedulePendingRelaxation(id, current.binding, PendingSentinelRelaxation(at, effAt, "delete"), at)
                    } else {
                        store.delete(id, current.binding)
                    }
                }
                if (delayNote != null) {
                    sentinelResult(buildJsonObject {
                        put("saved", true); put("delayed_by_conflict_protection", true); put("note", delayNote)
                        put("rule", ruleJson(checkNotNull(res), includePrompt = true, state = store.refresh()))
                    })
                } else changedResult(null, id)
            }),
    )
}

private val SENTINEL_CONFIGURATION_KEYS = setOf("name", "type", "prompt", "enabled", "duration_seconds", "due_at_ms",
    "app_package", "action", "notification_level", "cooldown_seconds", "rearm", "daily_at_local", "daily_window_end_local",
    "timezone", "probability_percent", "quiet_enabled", "quiet_start_local", "quiet_end_local", "window_start_local", "window_end_local",
    "escalation_after", "escalation_prompt", "custom_address", "profile_group", "auto_delete_after_fire",
    "refusable", "deadline_max_silence_hours", "deadline_max_consecutive_quiet", "deadline_daytime_start", "deadline_daytime_end",
    "conflict_protection_delay_minutes", "stale_alert_hours", "cancel_pending_relaxation",
    "observation_mode", "leave_orbis_seconds", "chat_idle_seconds")

private inline fun <T> sentinelPrewrite(publicReason: String, block: () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (rejected: ToolRejectedBeforeExecutionException) {
    throw rejected
} catch (failure: Exception) {
    // Never promote an arbitrary storage/parser exception message to model-visible text.
    throw ToolRejectedBeforeExecutionException(publicReason, failure)
}

private inline fun <T> sentinelOwnedPrewrite(block: () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    val publicReason = when (failure.message) {
        "invalid_sentinel_rule_id" -> "rule_id 格式无效；未修改任何配置。"
        "该哨兵不存在或不属于当前 AI。" -> "该哨兵不存在或不属于当前 AI；未修改任何配置。"
        else -> "暂时无法安全读取该哨兵规则；未修改任何配置。"
    }
    throw ToolRejectedBeforeExecutionException(publicReason, failure)
}

private fun sentinelSchema(properties: JsonObject, required: List<String>? = null) = InputSchema.Obj(properties, required)
private fun sentinelRuleIdSchema() = sentinelSchema(buildJsonObject { put("rule_id", sentinelString()) }, listOf("rule_id"))
private fun sentinelString(values: List<String>? = null) = buildJsonObject {
    put("type", "string")
    values?.let { put("enum", buildJsonArray { it.forEach { value -> add(value) } }) }
}
private fun sentinelInteger(minimum: Int, maximum: Int? = null) = buildJsonObject {
    put("type", "integer"); put("minimum", minimum); maximum?.let { put("maximum", it) }
}
/** Only called before persistence or pending-event settlement; never rewrites a model's time. */
private fun requireFutureOnceTime(rule: OrbisSentinelRule, now: Long) {
    if (rule.type != OrbisSentinelType.ONCE) return
    val due = checkNotNull(rule.dueAtMs)
    if (due <= now) throw ToolRejectedBeforeExecutionException(
        "一次性预约的时间必须在未来，尚未修改规则或预约。due_at_ms=$due（${sentinelLocalTime(due, rule.timezone)}）；" +
            "手机当前 now_ms=$now（${sentinelLocalTime(now, rule.timezone)}）。请核对日期、时区和 Unix 毫秒，填写未来时间；不会自动补发或替你改时间。",
    )
}

private fun sentinelLocalTime(at: Long, timezone: String?): String = java.time.Instant.ofEpochMilli(at)
    .atZone(timezone?.let(java.time.ZoneId::of) ?: java.time.ZoneId.systemDefault()).toString()

private fun sentinelConfigurationProperties() = buildJsonObject {
    put("name", sentinelString())
    put("profile_group", buildJsonObject { put("type", "string"); put("description", "可选作息套组标签（如 早睡套组/熬夜套组，1–40字不换行）；传空字符串清除，省略保持原值。人类可在面板一键互斥切换套组，无标签规则常驻不受影响。") })
    put("custom_address", buildJsonObject { put("type", "string"); put("description", "此条通知的称呼，1–40字、不换行；优先于人类全局称呼。空字符串恢复跟随全局，省略保持原值。仅改变后续正文，不改事实、目标、定时或已暂存事件。") })
    put("type", sentinelString(orbisSentinelGuide.map { it.type }))
    put("prompt", buildJsonObject { put("type", "string"); put("description", "仅 ritual/agreement/touch/once/旧自定义类必填：你亲写的唤醒正文，存档保持原样；开启自定义称呼后，发送时把正文中的“用户”替换为有效称呼；事实播报类不能填。") })
    put("enabled", buildJsonObject { put("type", "boolean"); put("description", "仅此条规则，绝非人类总开关；新建默认 true") })
    put("duration_seconds", buildJsonObject { put("type", "number"); put("minimum", 0.001); put("description", "once/ritual/touch/low_battery/geofence 及灵活模式 screen_observation 必须省略此字段。agreement 600–86400默认1800；固定间隔 screen_observation 选1800/3600/5400/7200/9000/10800默认1800；night_usage默认300；screen_on默认600；旧interval/chat_idle/chat_left/app_usage仍为秒数。") })
    put("observation_mode", buildJsonObject { put("type", "string"); put("enum", buildJsonArray { add("fixed"); add("flexible") }); put("description", "仅 screen_observation：fixed=固定间隔（默认）；flexible=灵活模式（离开 Orbis 和/或对话框静默达标且外部应用亮屏时才观察，不连刷）。") })
    put("leave_orbis_seconds", buildJsonObject { put("type", "number"); put("minimum", 0); put("description", "仅灵活模式 screen_observation：离开 Orbis 达此秒数（60–86400；传 0 清除）。") })
    put("chat_idle_seconds", buildJsonObject { put("type", "number"); put("minimum", 0); put("description", "仅灵活模式 screen_observation：当前绑定对话框静默达此秒数（60–86400；传 0 清除）。") })
    put("due_at_ms", buildJsonObject { put("type", "integer"); put("minimum", 1); put("description", "once 的未来 Unix 毫秒时间戳，必须晚于手机当前时间；回执含实际当地时间供核对。") })
    put("auto_delete_after_fire", buildJsonObject { put("type", "boolean"); put("description", "仅 once 可用；设为 true 时在触发并成功入箱后自动移除规则（执行与送达历史仍保留供追溯）。") })
    put("app_package", sentinelString())
    put("action", sentinelString(listOf("wake", "device_context", "screenshot")))
    put("notification_level", sentinelString(listOf("light", "strong")))
    put("cooldown_seconds", buildJsonObject { put("type", "number"); put("minimum", 0) })
    put("rearm", sentinelString(listOf("after_reset", "after_cooldown")))
    put("daily_at_local", buildJsonObject { put("type", "string"); put("description", "ritual必填每日时间 HH:mm，例如07:30；不因午夜过期。") })
    put("daily_window_end_local", buildJsonObject { put("type", "string"); put("description", "ritual可选随机窗口结束 HH:mm或24:00；空字符串恢复定点，不填维持原值。") })
    put("timezone", buildJsonObject { put("type", "string"); put("description", "IANA时区如Asia/Shanghai；默认手机本地，空字符串恢复随手机。") })
    // Some OpenAI-compatible relays copy JSON Schema enums into Google's string-only
    // enum field. Keep the argument numeric without that wire-format ambiguity; the
    // discrete values are still checked by withSentinelConfiguration before any write.
    put("probability_percent", buildJsonObject {
        put("type", "integer"); put("minimum", 10); put("maximum", 100)
        put("description", "仅agreement/low_battery；整数档位只可选10、30、50、70、90、100，不接受其他值；约定默认50，低电量默认100。")
    })
    put("quiet_enabled", buildJsonObject { put("type", "boolean"); put("description", "仅agreement/screen_unlock/screen_observation；false关闭静默，true默认23:30–07:30或沿用指定时间。") })
    put("quiet_start_local", sentinelString()); put("quiet_end_local", sentinelString())
    put("window_start_local", buildJsonObject { put("type", "string"); put("description", "night_usage开始HH:mm，默认00:00") })
    put("window_end_local", buildJsonObject { put("type", "string"); put("description", "night_usage结束HH:mm或24:00，默认07:30") })
    put("escalation_after", buildJsonObject { put("type", "integer"); put("minimum", 0); put("description", "agreement连续唤醒超过N次后附加escalation_prompt；0关闭升级提示。") })
    put("escalation_prompt", buildJsonObject { put("type", "string"); put("description", "agreement升级提示原文；与escalation_after一起设置。") })
    put("refusable", buildJsonObject { put("type", "boolean"); put("description", "仅agreement/screen_unlock/screen_observation；是否允许随人类档位进入隐藏判断（自主决定回复/拍一拍/安静），默认随档位，传false则此条始终直接唤醒。") })
    put("deadline_max_silence_hours", buildJsonObject { put("type", "number"); put("minimum", 0); put("description", "仅agreement/screen_unlock/screen_observation；连续沉默超过X小时跳过隐藏判断强制唤醒（0清除，仅第3档生效，无默认值）。") })
    put("deadline_max_consecutive_quiet", buildJsonObject { put("type", "integer"); put("minimum", 0); put("description", "仅agreement/screen_unlock/screen_observation；连续安静达N次跳过隐藏判断强制唤醒（0清除，仅第3档生效）。") })
    put("deadline_daytime_start", buildJsonObject { put("type", "string"); put("description", "仅agreement/screen_unlock/screen_observation；强制唤醒时段开始 HH:mm，空串清除。") })
    put("deadline_daytime_end", buildJsonObject { put("type", "string"); put("description", "仅agreement/screen_unlock/screen_observation；强制唤醒时段结束 HH:mm 或 24:00，空串清除。") })
    put("conflict_protection_delay_minutes", buildJsonObject { put("type", "integer"); put("minimum", 0); put("description", "仅agreement/screen_unlock/screen_observation；冲突保护延迟分钟数（关停或放宽底线延迟生效，0清除）。") })
    put("stale_alert_hours", buildJsonObject { put("type", "number"); put("minimum", 0); put("description", "仅agreement/screen_unlock/screen_observation；此规则停用或未武装超过X小时在自检提醒（0清除）。") })
    put("cancel_pending_relaxation", buildJsonObject { put("type", "boolean"); put("description", "仅update；传true撤回尚未生效的冲突保护延迟改动。") })
}

private fun sentinelArgs(args: JsonElement, allowed: Set<String>, address: HostUserAddress = HostUserAddress()): JsonObject {
    val obj = args as? JsonObject ?: error("哨兵参数必须是 JSON 对象。")
    require(obj.keys.all { it in allowed }) { address.template("包含不支持的参数；固定绑定、人类总开关和运行台账不能通过规则参数修改。") }
    return obj
}
private fun JsonObject.sentinelString(key: String): String? {
    if (key !in this) return null
    val value = this[key] as? JsonPrimitive
    require(value != null && value.isString) { "$key 必须是字符串，不能是 null。" }
    return value.content
}
private fun JsonObject.sentinelRequiredString(key: String) = sentinelString(key) ?: error("缺少参数 $key。")
private fun JsonObject.sentinelBoolean(key: String): Boolean? {
    if (key !in this) return null
    val value = this[key] as? JsonPrimitive
    require(value != null && !value.isString && value.booleanOrNull != null) { "$key 必须是布尔值。" }
    return value.boolean
}
private fun JsonObject.sentinelLong(key: String): Long? {
    if (key !in this) return null
    val value = this[key] as? JsonPrimitive
    require(value != null && !value.isString && value.longOrNull != null) { "$key 必须是整数。" }
    return value.long
}
private fun JsonObject.sentinelPage(key: String, default: Int, minimum: Int, maximum: Int): Int {
    val value = sentinelLong(key) ?: return default
    require(value in minimum.toLong()..maximum.toLong()) { "$key 超出可用范围。" }
    return value.toInt()
}
private fun JsonObject.sentinelDuration(key: String, allowZero: Boolean = false): Long? {
    if (key !in this) return null
    val value = this[key] as? JsonPrimitive
    require(value != null && !value.isString) { "$key 必须是秒数。" }
    val milliseconds = runCatching { BigDecimal(value.content).movePointRight(3).longValueExact() }.getOrNull()
    require(milliseconds != null && milliseconds in (if (allowZero) 0L else 1L)..253402300799999L) {
        "$key 必须为有效秒数，最多毫秒精度且不得溢出。"
    }
    return milliseconds
}
private fun sentinelType(value: String) = OrbisSentinelType.entries.firstOrNull { it.name.lowercase() == value }
    ?: error("未知 type；可用类别为 ${orbisSentinelGuide.joinToString { it.type }}。")

private val SYSTEM_SENTINEL_TYPES = setOf(OrbisSentinelType.SCREEN_OBSERVATION, OrbisSentinelType.NIGHT_USAGE,
    OrbisSentinelType.SCREEN_ON, OrbisSentinelType.LOW_BATTERY, OrbisSentinelType.GEOFENCE)
private val THRESHOLD_SENTINEL_TYPES = setOf(OrbisSentinelType.CHAT_IDLE, OrbisSentinelType.CHAT_LEFT,
    OrbisSentinelType.APP_USAGE, OrbisSentinelType.AGREEMENT, OrbisSentinelType.SCREEN_UNLOCK, OrbisSentinelType.NIGHT_USAGE, OrbisSentinelType.SCREEN_ON)
private val INTERVAL_SENTINEL_TYPES = setOf(OrbisSentinelType.INTERVAL, OrbisSentinelType.SCREEN_OBSERVATION)

private fun OrbisSentinelRule.withSentinelConfiguration(obj: JsonObject, newRule: Boolean = false): OrbisSentinelRule {
    val nextType = obj.sentinelString("type")?.let(::sentinelType) ?: type
    val initial = newRule || nextType != type
    val screenObsFlexKeys = setOf("observation_mode", "leave_orbis_seconds", "chat_idle_seconds")
    require(obj.keys.none { it in screenObsFlexKeys } || nextType == OrbisSentinelType.SCREEN_OBSERVATION) {
        "observation_mode / leave_orbis_seconds / chat_idle_seconds 仅用于 screen_observation。"
    }
    val nextScreenObsMode: ScreenObservationTriggerMode? = if (nextType == OrbisSentinelType.SCREEN_OBSERVATION) {
        when (val rawMode = obj.sentinelString("observation_mode")) {
            null -> when {
                "leave_orbis_seconds" in obj || "chat_idle_seconds" in obj -> ScreenObservationTriggerMode.FLEXIBLE
                !initial -> screenObservationMode
                else -> ScreenObservationTriggerMode.FIXED
            }
            "fixed" -> ScreenObservationTriggerMode.FIXED
            "flexible" -> ScreenObservationTriggerMode.FLEXIBLE
            else -> error("observation_mode 仅支持 fixed 或 flexible。")
        }
    } else null
    val isFlexibleObs = nextType == OrbisSentinelType.SCREEN_OBSERVATION && nextScreenObsMode == ScreenObservationTriggerMode.FLEXIBLE
    val switchedToFlexibleObs = isFlexibleObs && (initial || !isFlexibleScreenObservation())
    require(!isFlexibleObs || "duration_seconds" !in obj) {
        "灵活模式 screen_observation 不使用 duration_seconds；请改用 leave_orbis_seconds、chat_idle_seconds 与 cooldown_seconds。"
    }
    require(isFlexibleObs || ("leave_orbis_seconds" !in obj && "chat_idle_seconds" !in obj)) {
        "leave_orbis_seconds 与 chat_idle_seconds 仅用于灵活模式 screen_observation（请设 observation_mode=\"flexible\"）。"
    }
    require("duration_seconds" !in obj || nextType in THRESHOLD_SENTINEL_TYPES + INTERVAL_SENTINEL_TYPES) { "此类型不使用 duration_seconds。" }
    require("due_at_ms" !in obj || nextType == OrbisSentinelType.ONCE) { "只有 once 使用 due_at_ms。" }
    require("auto_delete_after_fire" !in obj || nextType == OrbisSentinelType.ONCE) { "只有 once 使用 auto_delete_after_fire。" }
    require("app_package" !in obj || nextType == OrbisSentinelType.APP_USAGE) { "只有 app_usage 使用 app_package。" }
    require(obj.keys.none { it in setOf("daily_at_local", "daily_window_end_local") } || nextType == OrbisSentinelType.RITUAL) { "每日时间只用于 ritual。" }
    require(obj.keys.none { it in setOf("quiet_enabled", "quiet_start_local", "quiet_end_local") } || nextType in setOf(OrbisSentinelType.AGREEMENT, OrbisSentinelType.SCREEN_UNLOCK, OrbisSentinelType.SCREEN_OBSERVATION)) { "静默时段只用于 agreement、screen_unlock 或 screen_observation。" }
    require(obj.keys.none { it in setOf("escalation_after", "escalation_prompt") } || nextType == OrbisSentinelType.AGREEMENT) { "连续次数升级只用于 agreement。" }
    val refusalKeys = setOf("refusable", "deadline_max_silence_hours", "deadline_max_consecutive_quiet",
        "deadline_daytime_start", "deadline_daytime_end", "conflict_protection_delay_minutes", "stale_alert_hours")
    require(obj.keys.none { it in refusalKeys } || nextType in setOf(OrbisSentinelType.AGREEMENT, OrbisSentinelType.SCREEN_UNLOCK, OrbisSentinelType.SCREEN_OBSERVATION)) { "可拒绝/底线/冲突保护仅用于 agreement、screen_unlock 或 screen_observation。" }
    require(obj.keys.none { it in setOf("window_start_local", "window_end_local") } || nextType == OrbisSentinelType.NIGHT_USAGE) { "使用时段只用于 night_usage。" }
    require("probability_percent" !in obj || nextType in setOf(OrbisSentinelType.AGREEMENT, OrbisSentinelType.LOW_BATTERY)) { "概率只用于 agreement 或 low_battery。" }
    require(nextType !in SYSTEM_SENTINEL_TYPES || "prompt" !in obj) { "此类别由前端播报真实事实，不接受 prompt；请省略该字段。" }
    require(nextType !in SYSTEM_SENTINEL_TYPES || obj.sentinelString("action") in listOf(null, "wake")) { "此类别由专用观察流程提供事实，不接受额外 action。" }
    val duration = if (isFlexibleObs) null else obj.sentinelDuration("duration_seconds") ?: if (!initial && !isFlexibleScreenObservation()) intervalMs ?: thresholdMs else when (nextType) {
        OrbisSentinelType.AGREEMENT, OrbisSentinelType.SCREEN_OBSERVATION -> 1_800_000L
        OrbisSentinelType.NIGHT_USAGE -> 300_000L
        OrbisSentinelType.SCREEN_ON -> 600_000L
        else -> null
    }
    val nextLeaveOrbisMs = if (!isFlexibleObs) null else if ("leave_orbis_seconds" in obj) {
        obj.sentinelDuration("leave_orbis_seconds", allowZero = true)?.takeIf { it > 0L }
    } else if (!initial) leaveOrbisThresholdMs else null
    val nextChatIdleMs = if (!isFlexibleObs) null else if ("chat_idle_seconds" in obj) {
        obj.sentinelDuration("chat_idle_seconds", allowZero = true)?.takeIf { it > 0L }
    } else if (!initial) chatIdleThresholdMs else null
    val quietEnabled = obj.sentinelBoolean("quiet_enabled")
    require(quietEnabled != false || ("quiet_start_local" !in obj && "quiet_end_local" !in obj)) { "quiet_enabled=false 时不要同时提供静默时间。" }
    fun optionalText(key: String, old: String?): String? = if (key in obj) obj.sentinelRequiredString(key).ifBlank { null } else if (!initial) old else null
    val escalation = obj.sentinelLong("escalation_after")?.also { require(it in 0L..Int.MAX_VALUE.toLong()) { "escalation_after 超出范围。" } }
        ?.toInt()?.takeIf { it > 0 } ?: if ("escalation_after" !in obj && !initial) escalationAfter else null
    require("escalation_prompt" !in obj || escalation != null) { "escalation_prompt 需要正数 escalation_after；关闭时请只传 escalation_after=0。" }
    return copy(
        type = nextType,
        name = obj.sentinelString("name") ?: name,
        profileGroup = if ("profile_group" in obj) {
            obj.sentinelRequiredString("profile_group").trim().ifEmpty { null }?.also {
                require(OrbisSentinelRuleStore.isValidProfileGroup(it)) { "profile_group 需为 1–40 字且不能换行。" }
            }
        } else profileGroup,
        autoDeleteAfterFire = if (nextType == OrbisSentinelType.ONCE) {
            obj.sentinelBoolean("auto_delete_after_fire") ?: if (type == nextType) autoDeleteAfterFire else false
        } else false,
        customAddress = if ("custom_address" in obj) obj.sentinelRequiredString("custom_address").takeUnless { it.isEmpty() } else customAddress,
        prompt = if (nextType in SYSTEM_SENTINEL_TYPES) "" else obj.sentinelString("prompt") ?: prompt,
        enabled = obj.sentinelBoolean("enabled") ?: enabled,
        intervalMs = if (nextType in INTERVAL_SENTINEL_TYPES && !isFlexibleObs) duration else null,
        thresholdMs = if (nextType in THRESHOLD_SENTINEL_TYPES) duration else null,
        dueAtMs = if (nextType == OrbisSentinelType.ONCE) obj.sentinelLong("due_at_ms") ?: if (type == nextType) dueAtMs else null else null,
        appPackage = if (nextType == OrbisSentinelType.APP_USAGE) obj.sentinelString("app_package") ?: if (type == nextType) appPackage else null else null,
        cooldownMs = obj.sentinelDuration("cooldown_seconds", allowZero = true)
            ?: if (switchedToFlexibleObs) SCREEN_OBS_FLEX_DEFAULT_COOLDOWN_MS else cooldownMs,
        action = when (val value = obj.sentinelString("action")) {
            null -> if (nextType in SYSTEM_SENTINEL_TYPES) OrbisSentinelAction.WAKE else action; "wake" -> OrbisSentinelAction.WAKE; "device_context" -> OrbisSentinelAction.DEVICE_CONTEXT
            "screenshot" -> OrbisSentinelAction.SCREENSHOT; else -> error("未知 action：$value")
        },
        notificationLevel = when (val value = obj.sentinelString("notification_level")) {
            null -> notificationLevel; "light" -> OrbisSentinelNotificationLevel.LIGHT; "strong" -> OrbisSentinelNotificationLevel.STRONG
            else -> error("未知 notification_level：$value")
        },
        rearm = when (val value = obj.sentinelString("rearm")) {
            null -> rearm; "after_reset" -> OrbisSentinelRearm.AFTER_RESET; "after_cooldown" -> OrbisSentinelRearm.AFTER_COOLDOWN
            else -> error("未知 rearm：$value")
        },
        dailyAtLocal = if (nextType == OrbisSentinelType.RITUAL) optionalText("daily_at_local", dailyAtLocal) else null,
        dailyWindowEndLocal = if (nextType == OrbisSentinelType.RITUAL) optionalText("daily_window_end_local", dailyWindowEndLocal) else null,
        timezone = optionalText("timezone", timezone),
        probabilityPercent = obj.sentinelLong("probability_percent")?.also { require(it in setOf(10L,30L,50L,70L,90L,100L)) { "probability_percent 只可选 10、30、50、70、90、100。" } }?.toInt()
            ?: if (!initial) probabilityPercent else if (nextType == OrbisSentinelType.AGREEMENT) 50 else 100,
        quietStartLocal = if (nextType in setOf(OrbisSentinelType.AGREEMENT, OrbisSentinelType.SCREEN_UNLOCK, OrbisSentinelType.SCREEN_OBSERVATION) && quietEnabled != false)
            optionalText("quiet_start_local", quietStartLocal) ?: if (nextType == OrbisSentinelType.AGREEMENT && (initial || quietEnabled == true)) "23:30" else if (nextType in setOf(OrbisSentinelType.SCREEN_UNLOCK, OrbisSentinelType.SCREEN_OBSERVATION) && quietEnabled == true) "23:30" else null else null,
        quietEndLocal = if (nextType in setOf(OrbisSentinelType.AGREEMENT, OrbisSentinelType.SCREEN_UNLOCK, OrbisSentinelType.SCREEN_OBSERVATION) && quietEnabled != false)
            optionalText("quiet_end_local", quietEndLocal) ?: if (nextType == OrbisSentinelType.AGREEMENT && (initial || quietEnabled == true)) "07:30" else if (nextType in setOf(OrbisSentinelType.SCREEN_UNLOCK, OrbisSentinelType.SCREEN_OBSERVATION) && quietEnabled == true) "07:30" else null else null,
        windowStartLocal = if (nextType == OrbisSentinelType.NIGHT_USAGE) optionalText("window_start_local", windowStartLocal) ?: "00:00" else null,
        windowEndLocal = if (nextType == OrbisSentinelType.NIGHT_USAGE) optionalText("window_end_local", windowEndLocal) ?: "07:30" else null,
        escalationAfter = if (nextType == OrbisSentinelType.AGREEMENT) escalation else null,
        escalationPrompt = if (nextType == OrbisSentinelType.AGREEMENT && escalation != null) optionalText("escalation_prompt", escalationPrompt) else null,
        screenObservationMode = nextScreenObsMode.takeUnless { it == ScreenObservationTriggerMode.FIXED && nextType != OrbisSentinelType.SCREEN_OBSERVATION },
        leaveOrbisThresholdMs = nextLeaveOrbisMs,
        chatIdleThresholdMs = nextChatIdleMs,
        refusalConfig = if (nextType in setOf(OrbisSentinelType.AGREEMENT, OrbisSentinelType.SCREEN_UNLOCK, OrbisSentinelType.SCREEN_OBSERVATION)) {
            val baseCfg = if (!initial) refusalConfig ?: SentinelRefusalConfig() else SentinelRefusalConfig()
            val hasAnyInput = obj.keys.any { it in refusalKeys }
            if (!hasAnyInput && refusalConfig == null) null
            else {
                fun optDoublePos(k: String, prev: Double?): Double? = if (k !in obj) prev else {
                    val p = obj[k] as? JsonPrimitive
                    require(p != null && !p.isString && p.doubleOrNull != null) { "$k 必须是数字。" }
                    p.double.takeIf { it > 0.0 }
                }
                fun optIntPos(k: String, prev: Int?): Int? = if (k !in obj) prev else {
                    val v = obj.sentinelLong(k) ?: error("$k 必须是整数。")
                    require(v in 0L..Int.MAX_VALUE.toLong()) { "$k 超出范围。" }
                    v.toInt().takeIf { it > 0 }
                }
                val nextCfg = baseCfg.copy(
                    refusable = if ("refusable" in obj) obj.sentinelBoolean("refusable") else baseCfg.refusable,
                    deadlineMaxSilenceHours = optDoublePos("deadline_max_silence_hours", baseCfg.deadlineMaxSilenceHours),
                    deadlineMaxConsecutiveQuiet = optIntPos("deadline_max_consecutive_quiet", baseCfg.deadlineMaxConsecutiveQuiet),
                    deadlineDaytimeWindowStart = optionalText("deadline_daytime_start", baseCfg.deadlineDaytimeWindowStart),
                    deadlineDaytimeWindowEnd = optionalText("deadline_daytime_end", baseCfg.deadlineDaytimeWindowEnd),
                    conflictProtectionDelayMinutes = optIntPos("conflict_protection_delay_minutes", baseCfg.conflictProtectionDelayMinutes),
                    staleAlertHours = optDoublePos("stale_alert_hours", baseCfg.staleAlertHours),
                )
                nextCfg.takeUnless { it == SentinelRefusalConfig() }
            }
        } else null,
    ).also { candidate ->
        require(candidate.name.length <= 120) { "name 不能超过 120 个字符。" }
        require(candidate.type in SYSTEM_SENTINEL_TYPES || candidate.prompt.isNotBlank() && candidate.prompt.toByteArray(Charsets.UTF_8).size <= OrbisSentinelRuleStore.MAX_TEXT_BYTES) {
            "prompt 不能为空，且 UTF-8 文本不得超过 64 KiB。"
        }
        when (candidate.type) {
            OrbisSentinelType.ONCE -> {
                require(candidate.dueAtMs != null && candidate.dueAtMs in 1L..253402300799999L) { "once 需要有效的 due_at_ms。" }
                if (candidate.enabled && candidate.lastFiredAtMs != null) require(candidate.dueAtMs > candidate.lastFiredAtMs) {
                    "已完成的一次性规则需要更新为新的 due_at_ms。"
                }
            }
            OrbisSentinelType.INTERVAL -> require(candidate.intervalMs != null && candidate.intervalMs > 0L) { "interval 需要 duration_seconds。" }
            OrbisSentinelType.CHAT_IDLE, OrbisSentinelType.CHAT_LEFT, OrbisSentinelType.APP_USAGE ->
                require(candidate.thresholdMs != null && candidate.thresholdMs > 0L) { "此触发类型需要 duration_seconds。" }
            OrbisSentinelType.AGREEMENT -> require(candidate.thresholdMs in 600_000L..86_400_000L) { "约定唤醒间隔为 10 分钟至 24 小时。" }
            OrbisSentinelType.SCREEN_UNLOCK -> require(candidate.thresholdMs != null && candidate.thresholdMs in 60_000L..86_400_000L) { "刚解锁唤醒需提供 duration_seconds（60–86400 秒，由 AI 自定息屏时长）。" }
            OrbisSentinelType.SCREEN_OBSERVATION -> if (candidate.isFlexibleScreenObservation()) {
                require(candidate.leaveOrbisThresholdMs != null || candidate.chatIdleThresholdMs != null) {
                    "灵活模式屏幕观察至少需要设置 leave_orbis_seconds 或 chat_idle_seconds（60–86400 秒）。"
                }
                candidate.leaveOrbisThresholdMs?.let {
                    require(it in SCREEN_OBS_FLEX_MIN_THRESHOLD_MS..SCREEN_OBS_FLEX_MAX_THRESHOLD_MS) { "leave_orbis_seconds 需在 60–86400 秒之间。" }
                }
                candidate.chatIdleThresholdMs?.let {
                    require(it in SCREEN_OBS_FLEX_MIN_THRESHOLD_MS..SCREEN_OBS_FLEX_MAX_THRESHOLD_MS) { "chat_idle_seconds 需在 60–86400 秒之间。" }
                }
                if (candidate.rearm == OrbisSentinelRearm.AFTER_COOLDOWN) {
                    require(candidate.cooldownMs >= SCREEN_OBS_FLEX_MIN_COOLDOWN_MS) { "灵活模式 after_cooldown 的 cooldown_seconds 至少 60 秒。" }
                }
            } else {
                require(candidate.intervalMs in (1..6).map { it * 1_800_000L }) { "屏幕观察固定间隔只可选 30、60、90、120、150、180 分钟。" }
            }
            OrbisSentinelType.NIGHT_USAGE, OrbisSentinelType.SCREEN_ON -> require(candidate.thresholdMs != null && candidate.thresholdMs > 0L) { "检测时长必须大于零。" }
            OrbisSentinelType.RITUAL -> require(candidate.dailyAtLocal != null) { "仪式唤醒需要 daily_at_local，例如 07:30。" }
            OrbisSentinelType.LOW_BATTERY, OrbisSentinelType.GEOFENCE, OrbisSentinelType.TOUCH -> Unit
        }
        candidate.timezone?.let { require(runCatching { java.time.ZoneId.of(it) }.isSuccess) { "timezone 必须是有效 IANA 时区。" } }
        fun validClock(value: String?, allowEnd: Boolean = false) = value == null || (allowEnd && value == "24:00") || Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]").matches(value)
        require(validClock(candidate.dailyAtLocal) && validClock(candidate.dailyWindowEndLocal, true) && validClock(candidate.quietStartLocal) && validClock(candidate.quietEndLocal, true) && validClock(candidate.windowStartLocal) && validClock(candidate.windowEndLocal, true)) { "时间须为 HH:mm；仅结束时间可用 24:00。" }
        require((candidate.quietStartLocal == null) == (candidate.quietEndLocal == null)) { "静默起止时间必须成对。" }
        require(candidate.escalationAfter == null || !candidate.escalationPrompt.isNullOrBlank()) { "请同时给出 escalation_after 和非空 escalation_prompt。" }
        if (candidate.type == OrbisSentinelType.APP_USAGE) require(candidate.appPackage != null &&
            Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+").matches(candidate.appPackage)) { "app_usage 需要有效的 app_package。" }
        validateNativeConfiguration(candidate)
    }
}

private fun sentinelResult(value: JsonObject) = listOf<UIMessagePart>(UIMessagePart.Text(value.toString()))
private fun sentinelRuntimeJson(runtime: OrbisSentinelRuntimeState?) = buildJsonObject {
    put("status_known", runtime != null)
    runtime?.let { put("running", it.running); put("error", it.error?.let(::JsonPrimitive) ?: JsonNull)
        it.diagnostic?.let { diagnostic -> put("diagnostic", diagnostic.sentinelDiagnosticJson()) }
    }
}
private fun OrbisSentinelRule.sentinelJson(includePrompt: Boolean, state: OrbisSentinelState) = buildJsonObject {
    put("rule_id", id); put("name", name); put("assistant_id", assistantId); put("conversation_id", conversationId)
    profileGroup?.let { put("profile_group", it) }
    put("type", type.name.lowercase()); put("enabled", enabled); put("action", action.name.lowercase())
    put("custom_address", customAddress?.let(::JsonPrimitive) ?: JsonNull)
    put("effective_address", sentinelAddress(this@sentinelJson, state.addressSettings))
    put("address_source", if (customAddress != null) "rule" else if (state.addressSettings.enabled) "human_global" else "default")
    put("notification_level", notificationLevel.name.lowercase()); put("cooldown_ms", cooldownMs); put("rearm", rearm.name.lowercase())
    put("created_at_ms", createdAtMs); put("updated_at_ms", updatedAtMs)
    intervalMs?.let { put("interval_ms", it) }; thresholdMs?.let { put("threshold_ms", it) }
    if (type == OrbisSentinelType.SCREEN_OBSERVATION) {
        put("observation_mode", effectiveScreenObservationMode().name.lowercase())
        leaveOrbisThresholdMs?.let { put("leave_orbis_seconds", it / 1_000L) }
        chatIdleThresholdMs?.let { put("chat_idle_seconds", it / 1_000L) }
    }
    dueAtMs?.let { put("due_at_ms", it); put("due_at_local", sentinelLocalTime(it, timezone)) }
    appPackage?.let { put("app_package", it) }
    dailyAtLocal?.let { put("daily_at_local", it) }; dailyWindowEndLocal?.let { put("daily_window_end_local", it) }
    put("timezone", timezone?.let(::JsonPrimitive) ?: JsonPrimitive("phone_local"))
    put("probability_percent", probabilityPercent)
    quietStartLocal?.let { put("quiet_start_local", it) }; quietEndLocal?.let { put("quiet_end_local", it) }
    windowStartLocal?.let { put("window_start_local", it) }; windowEndLocal?.let { put("window_end_local", it) }
    escalationAfter?.let { put("escalation_after", it) }
    if (includePrompt) escalationPrompt?.let { put("escalation_prompt", it) }
    put("consecutive_wake_count", policy.consecutiveCount)
    put("next_due_at_ms", if (enabled && state.enabled) sentinelNextDueAtMs(this@sentinelJson, state.resumedAtMs)?.let(::JsonPrimitive) ?: JsonNull else JsonNull)
    val expired = sentinelOnceExpiredBeforeSchedule(this@sentinelJson, state.resumedAtMs)
    if (type == OrbisSentinelType.ONCE) {
        put("auto_delete_after_fire", autoDeleteAfterFire)
        put("schedule_since_ms", scheduleSinceMs)
        put("schedule_baseline_ms", maxOf(scheduleSinceMs, state.resumedAtMs ?: 0))
        put("schedule_status", when {
            pendingEventId != null -> "pending"
            !enabled && effectiveLastAcceptedAtMs() != null -> "accepted"
            expired -> "expired_without_replay"
            !enabled || !state.enabled -> "paused"
            else -> "scheduled"
        })
    }
    put("next_due_note", if (expired) "预约时间早于创建、修改或恢复调度的时间，已过期且不会补发；如仍需要提醒，请更新为未来时间。"
        else if (isAnchoredIntervalRule())
            "按创建/修改/恢复时的固定节奏排程，不承诺准时；迟到补送一次，其余已过计划点汇总为skipped，不连续补发、不以收件时间重置基准。暂停/修改重新起算；延迟原因未经观测不猜测。"
        else "仅计划时间，不承诺准时送达；条件型与灵活屏幕观察等待真实状态，仪式随机时刻由调度器选定后显示。")
    put("content_source", if (type in SYSTEM_SENTINEL_TYPES) "system_observed_facts" else "ai_authored")
    put("armed", armed); put("pending_blocked", pendingBlocked)
    effectiveLastAcceptedAtMs()?.let { put("last_received_at_ms", it) }
    lastFiredAtMs?.let { put("last_settled_at_ms", it) }
    lastDecisionOutcome?.let { outcome ->
        put("last_decision_outcome", buildJsonObject {
            put("at_ms", outcome.atMs)
            put("kind", outcome.kind.name.lowercase())
            put("code", outcome.code)
        })
    }
    pendingEventId?.let { put("pending_event_id", it) }
    pendingSinceMs?.let { put("pending_since_ms", it) }; lastError?.let { put("last_error", it) }
    refusalConfig?.let { rc ->
        put("refusal_config", buildJsonObject {
            rc.refusable?.let { put("refusable", it) }
            rc.deadlineMaxSilenceHours?.let { put("deadline_max_silence_hours", it) }
            rc.deadlineMaxConsecutiveQuiet?.let { put("deadline_max_consecutive_quiet", it) }
            rc.deadlineDaytimeWindowStart?.let { put("deadline_daytime_start", it) }
            rc.deadlineDaytimeWindowEnd?.let { put("deadline_daytime_end", it) }
            rc.conflictProtectionDelayMinutes?.let { put("conflict_protection_delay_minutes", it) }
            rc.staleAlertHours?.let { put("stale_alert_hours", it) }
        })
    }
    pendingRelaxation?.let { pr ->
        put("pending_relaxation", buildJsonObject {
            put("action", pr.action)
            put("requested_at_ms", pr.requestedAtMs)
            put("effective_at_ms", pr.effectiveAtMs)
            put("effective_at_local", sentinelLocalTime(pr.effectiveAtMs, timezone))
        })
    }
    lastDiagnostic?.let { put("last_diagnostic", it.sentinelDiagnosticJson()) }
    if (includePrompt) put("prompt", prompt)
}
private fun OrbisSentinelExecution.sentinelExecutionJson() = buildJsonObject {
    put("event_id", eventId); put("rule_id", ruleId); put("assistant_id", assistantId); put("conversation_id", conversationId)
    put("action", action.name.lowercase()); put("notification_level", notificationLevel.name.lowercase())
    put("created_at_ms", createdAtMs); put("updated_at_ms", updatedAtMs); put("status", status.name.lowercase())
    scheduledAtMs?.let { put("scheduled_at_ms", it) }
    observedAtMs?.let { put("observed_at_ms", it) }
    receivedAtMs?.let { put("received_at_ms", it) }
    val received = receivedAtMs ?: updatedAtMs.takeIf { status == OrbisSentinelExecutionStatus.ACCEPTED }
    received?.let { put("delay_ms", (it - (scheduledAtMs ?: createdAtMs)).coerceAtLeast(0)) }
    if(skippedCount > 0) { put("skipped_count", skippedCount); scheduledUntilMs?.let { put("scheduled_until_ms", it) } }
    detail?.let { put("detail", it) }
    diagnostic?.let { put("diagnostic", it.sentinelDiagnosticJson()) }
}

private fun OrbisSentinelDiagnostic.sentinelDiagnosticJson() = buildJsonObject {
    put("at_ms", atMs); put("stage", stage.name.lowercase()); put("code", code)
    detailCode?.let { put("detail_code", it) }
    put("location", stage.location)
    put("note", "仅记录失败操作和白名单错误码，不是已确认根因。staged仅固定文本；accepted才表示入箱，不等于AI已回复。")
}
