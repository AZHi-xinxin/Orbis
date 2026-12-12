package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.ai.mcp.matchesMcpModelName
import me.rerere.rikkahub.data.ai.mcp.mcpFailureDiagnostic

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishPendingTools
import me.rerere.rikkahub.data.model.Conversation

private const val HOST_TOOL_FAILURE_METADATA_KEY = "orbis_host_tool_failure"

/** Facts known by the host, not an interpretation of arbitrary MCP output. */
enum class HostToolFailure(
    val code: String,
    val message: String,
    val executionPerformed: Boolean?,
) {
    NOT_PROVIDED(
        code = "tool_not_provided",
        message = "该工具不存在或本轮未提供，未执行。",
        executionPerformed = false,
    ),
    INTERRUPTED(
        code = "tool_execution_interrupted",
        message = "生成被中断，未收到完整工具结果；是否执行未知。",
        executionPerformed = null,
    ),
    APPROVAL_CANCELLED(
        code = "tool_approval_cancelled_before_execution",
        message = "等待确认的调用已结束，工具未执行。需要时可重新发起调用。",
        executionPerformed = false,
    ),
    APPROVAL_CHANGED(
        code = "tool_approval_context_changed",
        message = "工具连接或配置已改变，本次未执行。请重新获取当前工具；无需重复点击旧确认。",
        executionPerformed = false,
    ),
    DEVICE_UNAVAILABLE(
        code = "toy_connection_unavailable",
        message = "蓝牙 Toy 尚未连接，或连接已改变，本次未执行。这不是授权失败；请检查连接后重新发起调用。",
        executionPerformed = false,
    ),
    USER_CANCELLED(
        code = "generation_cancelled_by_user",
        message = "你已停止生成，未收到完整工具结果；是否执行未知。",
        executionPerformed = null,
    ),
}

/** Keep completed results and existing call identity/approval/metadata intact. */
fun UIMessagePart.Tool.withHostToolFailure(reason: HostToolFailure): UIMessagePart.Tool {
    if (isExecuted) return this
    val diagnostic = if (reason == HostToolFailure.INTERRUPTED && !isPending) mcpFailureDiagnostic() else null
    val result = buildJsonObject {
        put("status", "failed")
        put("reason_code", reason.code)
        put("message", reason.message)
        put("execution_performed", reason.executionPerformed?.let(::JsonPrimitive) ?: JsonNull)
        diagnostic?.let {
            put("mcp_reason_code", it.code)
            put("http_status", it.httpStatus?.let(::JsonPrimitive) ?: JsonNull)
            put("rpc_code", it.rpcCode?.let(::JsonPrimitive) ?: JsonNull)
            put("rpc_message", it.rpcMessage?.let(::JsonPrimitive) ?: JsonNull)
            put("elapsed_ms", it.elapsedMs)
            put("automatic_retry", false)
        }
    }
    return copy(
        output = listOf(UIMessagePart.Text(result.toString())),
        metadata = buildJsonObject {
            metadata?.forEach { (key, value) -> put(key, value) }
            put(HOST_TOOL_FAILURE_METADATA_KEY, reason.code)
        },
    )
}

/** Only the explicit host marker on a finished result can drive host error UI. */
fun UIMessagePart.Tool.hostToolFailure(): HostToolFailure? {
    if (!isExecuted) return null
    val marker = metadata?.get(HOST_TOOL_FAILURE_METADATA_KEY) as? JsonPrimitive ?: return null
    if (!marker.isString) return null
    return HostToolFailure.entries.firstOrNull { it.code == marker.content }
}

/** Neutral by default: a missing result alone never proves a user cancellation. */
fun UIMessage.finishInterruptedHostTools(
    reason: HostToolFailure = HostToolFailure.INTERRUPTED,
): UIMessage = finishPendingTools { tool ->
    tool.withHostToolFailure(if (tool.isPending && reason.executionPerformed == null)
        HostToolFailure.APPROVAL_CANCELLED else reason)
}

/**
 * Safely closes stale unexecuted tool parts across the entire conversation history
 * without deleting any messages or re-executing any tools.
 */
internal fun Conversation.clearStaleUnexecutedTools(
    reason: HostToolFailure = HostToolFailure.INTERRUPTED,
): Pair<Conversation, Int> {
    var clearedCount = 0
    val updatedNodes = messageNodes.map { node ->
        var nodeChanged = false
        val updatedMessages = node.messages.map { message ->
            val unexecuted = message.getTools().count { !it.isExecuted }
            if (unexecuted == 0) {
                message
            } else {
                val fixed = message.finishInterruptedHostTools(reason)
                if (fixed != message) {
                    nodeChanged = true
                    clearedCount += unexecuted
                }
                fixed
            }
        }
        if (nodeChanged) node.copy(messages = updatedMessages) else node
    }
    return if (clearedCount == 0) this to 0 else copy(messageNodes = updatedNodes) to clearedCount
}

internal fun UIMessagePart.Tool.unavailableApprovalFailure(
    resolvedToolName: String = toolName,
): UIMessagePart.Tool =
    withHostToolFailure(if (resolvedToolName == "toy_bluetooth_set") HostToolFailure.DEVICE_UNAVAILABLE
        else HostToolFailure.APPROVAL_CHANGED)

/**
 * Exact dispatch against the tools provided for this generation, without lookup
 * refresh, argument parsing, alternative selection or retry on a missing name.
 * Existing execution/cancellation handling remains in the caller's callback.
 */
internal suspend fun UIMessagePart.Tool.dispatchProvidedTool(
    tools: List<Tool>,
    executeProvided: suspend (Tool) -> UIMessagePart.Tool,
): UIMessagePart.Tool {
    if (isExecuted) return this
    val definition = tools.firstOrNull { it.matchesMcpModelName(toolName) }
        ?: return withHostToolFailure(HostToolFailure.NOT_PROVIDED)
    return executeProvided(definition)
}
