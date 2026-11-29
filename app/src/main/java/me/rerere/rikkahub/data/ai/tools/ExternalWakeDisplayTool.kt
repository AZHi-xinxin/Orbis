package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.sentinel.ExternalWakeDisplayRule

internal fun externalWakeDisplayTool(
    read: () -> List<ExternalWakeDisplayRule>,
    update: suspend ((List<ExternalWakeDisplayRule>) -> List<ExternalWakeDisplayRule>) -> Unit,
): Tool = Tool(
    name = "orbis_external_wake_display",
    description = "设置本 AI 的外部唤醒显示规则。action=list/set/delete；set 新建不填 rule_id，修改填已有 ID，可改 name/source/pattern/match/enabled。source 按来源标记包含匹配；pattern 按 contains（默认）、prefix 或 exact 匹配原文；两者填写则须同时满足。至少填来源或文字特征。花园、Leto 等旧桥若没有来源标记，用它们固定的消息前缀。匹配后人类端仅显示时间，点开仍能看完整原文及附件；立即适用于已有和新消息。只改变显示，不删除或总结原文、不改模型输入、不创建唤醒、不改发送端或哨兵总开关。规则只属于当前 AI；人类也可在哨兵设置中修改/停用/删除。",
    parameters = { InputSchema.Obj(properties = buildJsonObject {
        put("action", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf("list", "set", "delete").map(::JsonPrimitive))) })
        listOf("rule_id", "name", "source", "pattern").forEach { put(it, buildJsonObject { put("type", "string") }) }
        put("match", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf("contains", "prefix", "exact").map(::JsonPrimitive))) })
        put("enabled", buildJsonObject { put("type", "boolean") })
    }, required = listOf("action")) },
    needsApproval = { false },
    execute = { args ->
        val obj = args.jsonObject
        fun str(key: String) = obj[key]?.jsonPrimitive?.contentOrNull
        val id = str("rule_id")
        when (str("action")) {
            "list" -> Unit
            "set" -> update { rules ->
                val old = if (id == null) ExternalWakeDisplayRule() else rules.firstOrNull { it.id == id }
                    ?: error("未找到这条显示规则。")
                val rule = old.copy(name = str("name") ?: old.name, source = str("source") ?: old.source,
                    pattern = str("pattern") ?: old.pattern, match = str("match") ?: old.match,
                    enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: old.enabled).validated()
                if (id == null) rules + rule else rules.map { if (it.id == id) rule else it }
            }
            "delete" -> { require(!id.isNullOrBlank()) { "删除时请填写 rule_id。" }; update { it.filterNot { rule -> rule.id == id } } }
            else -> error("action 为 list、set 或 delete。")
        }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("rules", Json.encodeToJsonElement(read()))
            put("note", "显示规则已读取/保存；原文、模型上下文和唤醒行为不变。")
        }.toString()))
    },
)
