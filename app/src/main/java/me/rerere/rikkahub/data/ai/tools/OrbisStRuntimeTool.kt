package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.st.StRuntimeSpec
import me.rerere.rikkahub.data.orbis.st.StRuntimeState
import me.rerere.rikkahub.data.orbis.st.StRuntimeFailureStage

internal fun createOrbisStRuntimeTool(
    allowed: suspend () -> Boolean,
    start: suspend (StRuntimeSpec) -> StRuntimeState,
    status: () -> StRuntimeState,
    stop: () -> Unit,
) = Tool(
    name = "orbis_st_runtime",
    description = "管理本手机已安装并启用托管的ST（StillerBrain记忆系统）：start/status/stop。指南见orbis_help guide/st_phone。starting表示启动中；ready表示本地健康检查与MCP目录通过。",
    parameters = { InputSchema.Obj(properties = buildJsonObject {
        put("action", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf("start", "status", "stop").map(::JsonPrimitive))) })
        put("target", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf(JsonPrimitive("this_phone_orbis")))) })
        listOf("source", "python", "config").forEach { key -> put(key, buildJsonObject { put("type", "string"); put("maxLength", 400) }) }
    }, required = listOf("action")) },
    needsApproval = { it.jsonObject["action"]?.jsonPrimitive?.content == "start" },
    isApprovalCurrent = { true },
    execute = { args ->
        val result = try {
            check(allowed()) { "st_host_unavailable" }
            val a = args.jsonObject
            fun field(key: String) = (a[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("st_invalid_arguments")
            val state = when (field("action")) {
                "start" -> {
                    require(a.keys == setOf("action", "target", "source", "python", "config"))
                    require(field("target") == "this_phone_orbis")
                    val spec = StRuntimeSpec(field("source"), field("python"), field("config")); spec.validate(); start(spec)
                }
                "status" -> { require(a.keys == setOf("action")); status() }
                "stop" -> { require(a.keys == setOf("action")); stop(); status() }
                else -> error("st_invalid_arguments")
            }
            buildJsonObject {
                put("ok", true); put("phase", state.phase); state.code?.let { put("code", it) }
                StRuntimeFailureStage.accept(state.phase, state.code, state.failureStage)?.let { stage ->
                    put("failure_stage", stage)
                    StRuntimeFailureStage.hint(stage)?.let { put("failure_hint", it) }
                }
                state.gatewayPort?.let { put("gateway_url", "http://127.0.0.1:$it/v1") }
                state.mcpPort?.let { put("mcp_url", "http://127.0.0.1:$it/mcp") }
                state.checkedAt?.let { put("health_checked_at", it) }
                put("model_reply_verified", false); put("memory_roundtrip_verified", false)
            }
        } catch (e: CancellationException) { throw e
        } catch (_: Exception) { buildJsonObject {
            put("ok", false); put("code", "st_host_request_rejected")
            put("help", "先确认部署位置；本手机托管须在当前工作区开启ST持续运行且Rootfs就绪。start须target=this_phone_orbis及已安装源码、Python、配置的绝对路径，不传密钥。先status核对。")
        } }
        listOf(UIMessagePart.Text(result.toString()))
    },
)
