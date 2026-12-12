package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.diagnostics.*

internal fun createOrbisSelfCheckTool(enabled: () -> Boolean, address: HostUserAddress = HostUserAddress(), check: suspend (String) -> SelfCheckReport) = Tool(
    name = "orbis_self_check",
    description = "自检当前助手的工具、授权、模型、主题、MCP、工作区、表情包和系统权限。focus=overview/tools/model/theme/mcp/workspace/stickers/permissions。返回配置、最近5条故障代码和修复入口；可按next操作，闪退诊断见crash_report_guidance。人类入口：当前助手设置→本地工具→自检。",
    parameters = { InputSchema.Obj(buildJsonObject {
        put("focus", buildJsonObject { put("type", "string"); put("enum", JsonArray(selfCheckFocus.map(::JsonPrimitive))) })
    }) },
    isApprovalCurrent = enabled,
    execute = { args ->
        val result = try {
            check(enabled()) { "self_check_disabled" }
            val obj = args as? JsonObject ?: error("self_check_invalid_parameters")
            require(obj.keys.all { it == "focus" }) { "self_check_invalid_parameters" }
            val focus = if ("focus" !in obj) "overview" else (obj["focus"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            require(focus in selfCheckFocus) { "self_check_invalid_parameters" }
            val report = check(checkNotNull(focus))
            check(enabled()) { "self_check_disabled" }
            buildJsonObject { put("ok", true); put("report", Json.encodeToJsonElement(report))
                put("crash_report_guidance", address.template("recent提供操作故障摘要。Android闪退可在自检→故障记录与导出，或设置→关于→故障记录与导出，开启30分钟记录，回到出错位置复现，再重开Orbis从同一入口导出并分享。ST连接设置的准备按钮旁也有此入口。"))
                put("recent_guidance", buildJsonObject { report.recent.forEach { put(it.code, address.template(diagnosticCodes.getValue(it.code))) } }) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { buildJsonObject { put("ok", false); put("code", e.message?.takeIf {
            it in setOf("self_check_disabled", "self_check_invalid_parameters", "assistant_unavailable") } ?: "self_check_unavailable")
            put("next", address.template("人类可在当前助手设置→本地工具→自检打开本机检查。")) } }
        listOf(UIMessagePart.Text(result.toString()))
    },
)
