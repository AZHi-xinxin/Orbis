package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

internal const val MCP_FAILURE_DIAGNOSTIC_KEY = "orbis_mcp_failure_diagnostic"
private val failureCodes = setOf("mcp_auth_rejected", "mcp_http_failed", "mcp_call_timeout",
    "mcp_connection_closed", "mcp_response_invalid", "mcp_rpc_failed", "mcp_network_failed", "mcp_call_failed")
private val fields = setOf("version", "call_id", "tool_name", "reason_code", "http_status", "elapsed_ms", "rpc_code", "rpc_message")

/** A diagnostic on the exact STARTED call; output/approval/execution state are untouched. */
internal fun UIMessage.withMcpFailureDiagnostic(callId: String, toolName: String, failure: McpToolCallFailure): UIMessage {
    val matches = parts.filterIsInstance<UIMessagePart.Tool>().filter { it.toolCallId == callId }
    if (matches.size != 1 || matches.single().toolName != toolName || matches.single().isExecuted || matches.single().isPending) return this
    return copy(parts = parts.map { part ->
        if (part !is UIMessagePart.Tool || part.toolCallId != callId) part else part.copy(metadata = buildJsonObject {
            part.metadata?.forEach { (key, value) -> put(key, value) }
            put(MCP_FAILURE_DIAGNOSTIC_KEY, buildJsonObject {
                put("version", 1); put("call_id", callId); put("tool_name", toolName)
                put("reason_code", failure.code)
                put("http_status", failure.httpStatus?.let(::JsonPrimitive) ?: JsonNull)
                put("elapsed_ms", failure.elapsedMs)
                put("rpc_code", failure.rpcCode?.let(::JsonPrimitive) ?: JsonNull)
                put("rpc_message", failure.rpcMessage?.let(::JsonPrimitive) ?: JsonNull)
            })
        })
    })
}

/** Imported metadata is untrusted: exact shape/identity/ranges, with a fresh display projection.
 * It can add diagnostic text only. It never decides whether a call executed or may be replayed. */
internal fun UIMessagePart.Tool.mcpFailureDiagnostic(): McpToolCallFailure? {
    val value = metadata?.get(MCP_FAILURE_DIAGNOSTIC_KEY) as? JsonObject ?: return null
    if (value.keys != fields) return null
    fun string(key: String) = (value[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    fun number(key: String) = (value[key] as? JsonPrimitive)?.takeUnless { it.isString }
    if (number("version")?.intOrNull != 1 || string("call_id") != toolCallId || string("tool_name") != toolName) return null
    val reason = string("reason_code")?.takeIf { it in failureCodes } ?: return null
    val elapsed = number("elapsed_ms")?.longOrNull?.takeIf { it in 0..86_400_000 } ?: return null
    val http = if (value["http_status"] == JsonNull) null else number("http_status")?.intOrNull?.takeIf { it in 100..599 } ?: return null
    val rpc = if (value["rpc_code"] == JsonNull) null else number("rpc_code")?.intOrNull ?: return null
    val message = if (value["rpc_message"] == JsonNull) null else string("rpc_message")?.takeIf { it.length <= MCP_RPC_MESSAGE_LIMIT } ?: return null
    if (message != null && rpc == null) return null
    return McpToolCallFailure(reason, http, elapsed, rpc, safeMcpRpcMessage(message))
}
