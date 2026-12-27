package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.OrbisPatMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.formatPatDisplayText
import me.rerere.rikkahub.data.ai.ToolRejectedBeforeExecutionException
import me.rerere.rikkahub.data.orbis.pat.OrbisPatEffects
import me.rerere.rikkahub.data.orbis.pat.OrbisPatStore
import me.rerere.rikkahub.data.orbis.pat.sanitizePatText
import me.rerere.rikkahub.data.orbis.sentinel.OrbisWakeupRefusalMode
import me.rerere.rikkahub.data.orbis.sentinel.wakeupRefusalModeLabel
import java.util.UUID

internal data class ExecutedPatReceipt(
    val pat: OrbisPatMetadata,
    val displayText: String,
)

/**
 * Always-direct AI pat tool (`orbis_pat`, 14586 §6).
 * - action=pat: silent pat (target=human/self, optional note <= 30 chars)
 * - action=suffix_get / suffix_set: read/write AI's own patted suffix
 * - action=recent: paginated pat records in this conversation
 * - action=config: read/write AI-owned pat & wakeup config + custom private effect keywords
 */
internal fun createOrbisPatTool(
    store: OrbisPatStore,
    assistantId: String,
    assistantName: String,
    conversationId: String,
    humanSuffix: () -> String,
    humanWakeupMode: () -> OrbisWakeupRefusalMode,
    appendSilentPat: suspend (OrbisPatMetadata) -> Unit,
    patOnlyMode: Boolean = false,
    onPatExecuted: ((ExecutedPatReceipt) -> Unit)? = null,
    now: () -> Long = System::currentTimeMillis,
    address: HostUserAddress = HostUserAddress(),
    commitSilentPat: (suspend (OrbisPatMetadata) -> String?)? = null,
    onPatRefused: ((String) -> Unit)? = null,
): Tool {
    val patOnlyCommitted = java.util.concurrent.atomic.AtomicBoolean(false)
    val description = if (patOnlyMode) {
        "静默拍一拍工具（当前为 PAT 轻量阶段，仅允许调用 action=\"pat\"）。拍一拍完全静默、不推送、不计未读，对方回到对话框时才会看到；拍一拍由宿主独立渲染，切勿在回复正文中手写 [拍一拍 · HH:mm] 字样。\n${OrbisPatEffects.AI_EFFECT_CATALOG_GUIDE}"
    } else {
        "双向静默拍一拍工具（常驻直出、随时可用，不需要等唤醒，正常聊天中也可以用）。拍一拍不推送、不响铃、不计未读，对方回到对话框时才看到；拍一拍由宿主独立渲染，切勿在回复正文中手写 [拍一拍 · HH:mm] 字样。支持 action=pat（拍她或拍自己，附可选 30 字内附言）、suffix_get/suffix_set（读写你自己的被拍后缀，空串清除）、recent（分页查本窗最近双方拍一拍记录）、config（读写防抖秒数/人拍是否重置沉默/PAT是否计入底线/久停规则提醒时长/私房触发词，并可读取人类当前唤醒档位）。\n${OrbisPatEffects.AI_EFFECT_CATALOG_GUIDE}"
    }

    val actions = if (patOnlyMode) listOf("pat") else listOf("pat", "suffix_get", "suffix_set", "recent", "config")

    return Tool(
        name = "orbis_pat",
        description = description,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { actions.forEach { add(it) } })
                        put("description", if (patOnlyMode) "固定为 pat" else "pat / suffix_get / suffix_set / recent / config")
                    })
                    put("target", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { add("human"); add("self") })
                        put("description", "action=pat 时必填：human（拍对方）或 self（拍自己）")
                    })
                    put("note", buildJsonObject {
                        put("type", "string")
                        put("description", "action=pat 时可选附言，最多 30 字、不可换行；可含特效符号或关键词")
                    })
                    if (!patOnlyMode) {
                        put("suffix", buildJsonObject {
                            put("type", "string")
                            put("description", "action=suffix_set 时传入你的被拍后缀（如「的头」），最多 30 字；空字符串清除")
                        })
                        put("offset", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                        put("limit", buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 50) })
                        put("human_pat_debounce_seconds", buildJsonObject {
                            put("type", "integer"); put("minimum", 1); put("maximum", 60)
                            put("description", "action=config：人类连拍合并成一次唤醒的窗口秒数（1–60）")
                        })
                        put("human_pat_resets_silence", buildJsonObject {
                            put("type", "boolean")
                            put("description", "action=config：人类拍你时是否算作她出声并重置约定唤醒的沉默计时")
                        })
                        put("pat_counts_for_deadline", buildJsonObject {
                            put("type", "boolean")
                            put("description", "action=config：PAT 是否算满足 14581 强制底线。注意：设为 true 可能连续几天只拍不说话")
                        })
                        put("stale_alert_hours", buildJsonObject {
                            put("type", "number"); put("minimum", 0)
                            put("description", "action=config：规则停用或未武装超过多少小时在自检提醒（0 表示关闭）")
                        })
                        put("custom_keyword_set", buildJsonObject {
                            put("type", "object")
                            put("description", "action=config：新增或更新一条私房触发词 {\"keyword\":\"...\",\"effect_id\":\"...\"}")
                            put("properties", buildJsonObject {
                                put("keyword", buildJsonObject { put("type", "string") })
                                put("effect_id", buildJsonObject { put("type", "string") })
                            })
                        })
                        put("custom_keyword_remove", buildJsonObject {
                            put("type", "string")
                            put("description", "action=config：删除一条已保存的私房触发词")
                        })
                    }
                },
                required = listOf("action"),
            )
        },
        needsApproval = { false },
        execute = { rawArgs ->
            val obj = rawArgs as? JsonObject
                ?: throw ToolRejectedBeforeExecutionException("orbis_pat 参数必须是 JSON 对象。")
            val action = (obj["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                ?: throw ToolRejectedBeforeExecutionException("缺少 action 参数。")
            if (patOnlyMode && action != "pat") {
                throw ToolRejectedBeforeExecutionException("当前为 PAT 轻量阶段，仅允许调用 action=\"pat\"。")
            }
            when (action) {
                "pat" -> if (patOnlyMode && patOnlyCommitted.get()) {
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", false)
                        put("skipped", true)
                        put("reason", "pat_only_stage_already_committed")
                    }.toString()))
                } else {
                    val targetArg = (obj["target"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                        ?: throw ToolRejectedBeforeExecutionException("action=pat 需要指定 target（human 或 self）。")
                    val resolvedTarget = when (targetArg) {
                        "human" -> "human"
                        "self", "ai" -> "ai"
                        else -> throw ToolRejectedBeforeExecutionException("target 仅支持 human 或 self。")
                    }
                    val note = (obj["note"] as? JsonPrimitive)?.let { prim ->
                        if (!prim.isString) throw ToolRejectedBeforeExecutionException("note 必须是字符串。")
                        runCatching { sanitizePatText(prim.content, OrbisPatEffects.MAX_NOTE_LENGTH, "附言") }
                            .getOrElse { throw ToolRejectedBeforeExecutionException(it.message ?: "附言无效。") }
                            .ifEmpty { null }
                    }
                    val cfg = store.config(assistantId)
                    val resolvedSuffix = (if (resolvedTarget == "human") humanSuffix() else cfg.aiSuffix).trim().ifEmpty { null }
                    val scanText = listOfNotNull(note, resolvedSuffix).joinToString(" ")
                    val matched = OrbisPatEffects.match(scanText, cfg.customKeywords)
                    val pat = OrbisPatMetadata(
                        patId = UUID.randomUUID().toString(),
                        actor = "ai",
                        target = resolvedTarget,
                        note = note,
                        suffix = resolvedSuffix,
                        effectId = matched?.spec?.id,
                        effectLabel = matched?.spec?.label,
                        createdAtMs = now(),
                        silent = true,
                    )
                    val refusal = if (commitSilentPat != null) {
                        commitSilentPat(pat).also { code ->
                            if (code == null) {
                                if (patOnlyMode) patOnlyCommitted.set(true)
                                runCatching { store.recordPat(assistantId, conversationId, pat) }
                            } else {
                                onPatRefused?.invoke(code)
                            }
                        }
                    } else {
                        store.recordPat(assistantId, conversationId, pat)
                        appendSilentPat(pat)
                        if (patOnlyMode) patOnlyCommitted.set(true)
                        null
                    }
                    if (refusal != null) {
                        listOf(UIMessagePart.Text(buildJsonObject {
                            put("ok", false)
                            put("error", refusal)
                        }.toString()))
                    } else {
                        val displayText = formatPatDisplayText(pat, assistantName)
                        onPatExecuted?.invoke(ExecutedPatReceipt(pat, displayText))
                        listOf(UIMessagePart.Text(buildJsonObject {
                            put("ok", true)
                            put("pat_id", pat.patId)
                            put("display_text", displayText)
                            put("target", targetArg)
                            put("effect_id", pat.effectId?.let(::JsonPrimitive) ?: JsonNull)
                            put("effect_label", pat.effectLabel?.let(::JsonPrimitive) ?: JsonNull)
                            put("silent", true)
                            put("note", address.template("已静默写入对话框，未发送推送通知，对方回到此窗口时才会看到。"))
                        }.toString()))
                    }
                }
                "suffix_get" -> {
                    val cfg = store.config(assistantId)
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", true)
                        put("ai_suffix", cfg.aiSuffix)
                        put("human_suffix_set", humanSuffix().isNotBlank())
                    }.toString()))
                }
                "suffix_set" -> {
                    val prim = obj["suffix"] as? JsonPrimitive
                        ?: throw ToolRejectedBeforeExecutionException("suffix_set 需要字符串参数 suffix（空字符串表示清除）。")
                    if (!prim.isString) throw ToolRejectedBeforeExecutionException("suffix 必须是字符串。")
                    val updated = runCatching { store.setAiSuffix(assistantId, prim.content) }
                        .getOrElse { throw ToolRejectedBeforeExecutionException(it.message ?: "被拍后缀无效。") }
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", true)
                        put("ai_suffix", updated.aiSuffix)
                    }.toString()))
                }
                "recent" -> {
                    val offset = (obj["offset"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: 0
                    val limit = (obj["limit"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: 20
                    val (total, entries) = runCatching { store.recentInConversation(assistantId, conversationId, offset, limit) }
                        .getOrElse { throw ToolRejectedBeforeExecutionException("offset/limit 超出范围（limit 1..50）。") }
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", true)
                        put("total", total)
                        put("offset", offset)
                        put("records", buildJsonArray {
                            entries.forEach { entry ->
                                val p = entry.pat
                                add(buildJsonObject {
                                    put("pat_id", p.patId)
                                    put("actor", p.actor)
                                    put("target", if (p.actor == p.target) "self" else p.target)
                                    put("display_text", formatPatDisplayText(p, assistantName))
                                    p.note?.let { put("note", it) }
                                    p.suffix?.let { put("suffix", it) }
                                    p.effectId?.let { put("effect_id", it) }
                                    p.effectLabel?.let { put("effect_label", it) }
                                    put("created_at_ms", p.createdAtMs)
                                })
                            }
                        })
                    }.toString()))
                }
                "config" -> {
                    val hasMutation = obj.keys.any {
                        it in setOf(
                            "human_pat_debounce_seconds", "human_pat_resets_silence",
                            "pat_counts_for_deadline", "stale_alert_hours",
                            "custom_keyword_set", "custom_keyword_remove",
                        )
                    }
                    val cfg = if (!hasMutation) {
                        store.config(assistantId)
                    } else {
                        runCatching {
                            store.updateConfig(assistantId) { old ->
                                var next = old
                                if ("human_pat_debounce_seconds" in obj) {
                                    val v = obj["human_pat_debounce_seconds"]
                                    next = next.copy(
                                        humanPatDebounceSeconds = if (v is JsonNull) null
                                        else (v as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                                            ?: error("human_pat_debounce_seconds 须为 1–60 的整数或 null。")
                                    )
                                }
                                if ("human_pat_resets_silence" in obj) {
                                    val v = obj["human_pat_resets_silence"]
                                    next = next.copy(
                                        humanPatResetsSilence = if (v is JsonNull) null
                                        else (v as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                                            ?: error("human_pat_resets_silence 须为布尔值或 null。")
                                    )
                                }
                                if ("pat_counts_for_deadline" in obj) {
                                    val v = obj["pat_counts_for_deadline"]
                                    next = next.copy(
                                        patCountsForDeadline = if (v is JsonNull) null
                                        else (v as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                                            ?: error("pat_counts_for_deadline 须为布尔值或 null。")
                                    )
                                }
                                if ("stale_alert_hours" in obj) {
                                    val v = obj["stale_alert_hours"]
                                    val parsed = when {
                                        v is JsonNull -> null
                                        v is JsonPrimitive && !v.isString -> v.doubleOrNull?.takeIf { it > 0.0 }
                                        else -> error("stale_alert_hours 须为数字（0 表示关闭）。")
                                    }
                                    next = next.copy(staleAlertHours = parsed)
                                }
                                if ("custom_keyword_set" in obj) {
                                    val kwObj = obj["custom_keyword_set"] as? JsonObject
                                        ?: error("custom_keyword_set 须为 {keyword, effect_id} 对象。")
                                    val kw = (kwObj["keyword"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                                        ?: error("缺少 keyword。")
                                    val effId = (kwObj["effect_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                                        ?: error("缺少 effect_id。")
                                    require(OrbisPatEffects.findById(effId) != null) { "未知 effect_id：$effId。" }
                                    next = next.copy(customKeywords = next.customKeywords + (kw to effId))
                                }
                                if ("custom_keyword_remove" in obj) {
                                    val kw = (obj["custom_keyword_remove"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                                        ?: error("custom_keyword_remove 须为字符串。")
                                    next = next.copy(customKeywords = next.customKeywords - kw)
                                }
                                next
                            }
                        }.getOrElse { throw ToolRejectedBeforeExecutionException(it.message ?: "orbis_pat 配置参数无效。") }
                    }
                    val mode = humanWakeupMode()
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", true)
                        put("ai_suffix", cfg.aiSuffix)
                        put("human_pat_debounce_seconds", cfg.humanPatDebounceSeconds?.let(::JsonPrimitive) ?: JsonNull)
                        put("human_pat_resets_silence", cfg.humanPatResetsSilence?.let(::JsonPrimitive) ?: JsonNull)
                        put("pat_counts_for_deadline", cfg.patCountsForDeadline?.let(::JsonPrimitive) ?: JsonNull)
                        put("pat_counts_for_deadline_warning", "注意：若设为 true，达到底线时只拍一拍也会被视为满足底线，可能连续几天只拍不说话；请自行权衡。")
                        put("stale_alert_hours", cfg.staleAlertHours?.let(::JsonPrimitive) ?: JsonNull)
                        put("custom_keywords", buildJsonObject {
                            cfg.customKeywords.forEach { (k, v) -> put(k, v) }
                        })
                        put("human_wakeup_refusal_mode", mode.name.lowercase())
                        put("human_wakeup_refusal_mode_label", wakeupRefusalModeLabel(mode))
                        put("human_wakeup_refusal_mode_note", "此档位仅由人类在设置中修改，AI 可读不可改；作用于约定唤醒、刚解锁与人类拍你。")
                    }.toString()))
                }
                else -> throw ToolRejectedBeforeExecutionException("不支持的 action：$action。")
            }
        },
    )
}
