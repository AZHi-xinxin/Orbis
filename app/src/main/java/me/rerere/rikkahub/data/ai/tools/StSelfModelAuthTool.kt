package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.StSelfModelAuthCoordinator
import me.rerere.rikkahub.data.ai.mcp.StSelfModelAuthOutcome
import me.rerere.rikkahub.data.ai.mcp.StSelfModelDirectLease
import me.rerere.rikkahub.data.ai.mcp.StSelfModelDirectMode
import me.rerere.rikkahub.data.ai.mcp.StSelfModelDirectProtocol
import java.time.Instant
import kotlin.uuid.Uuid

internal const val ST_SELF_MODEL_AUTHORIZE_TOOL = "orbis_st_self_model_authorize"

internal data class StSelfModelTarget(
    val serverId: Uuid,
    val serverName: String,
    val serverDisplayTitle: String,
    val endpointLabel: String,
    val mode: StSelfModelDirectMode,
)

internal fun McpServerConfig.toStSelfModelTargetOrNull(): StSelfModelTarget? {
    val mode = StSelfModelDirectProtocol.detectMode(this) ?: return null
    return StSelfModelTarget(
        serverId = id,
        serverName = commonOptions.name,
        serverDisplayTitle = commonOptions.displayTitle,
        endpointLabel = StSelfModelDirectProtocol.sanitizeEndpointLabel(this),
        mode = mode,
    )
}

internal fun createStSelfModelAuthorizeTool(
    assistantId: Uuid,
    assistantName: () -> String,
    conversationId: String,
    coordinator: StSelfModelAuthCoordinator,
    resolveTargets: () -> List<StSelfModelTarget>,
    isConversationStillOwned: suspend () -> Boolean = { true },
    nowMs: () -> Long = System::currentTimeMillis,
): Tool = Tool(
    name = ST_SELF_MODEL_AUTHORIZE_TOOL,
    description = "当使用直连模型通过 MCP 修改 StillerBrain（ST）模块一自我定义、且 ST 配置了模块一密码时，调用此工具拉起 Orbis 原生安全密码弹窗，请人类亲手输入密码并直接兑换本轮可用的 write_context_ref（支持完整档与日常档；密码、Token 与一次性 grant_ref 均不会进入对话、工具记录或日志）。若人类刚在 MCP 设置中已为本助手完成有效授权，将直接复用有效 write_context_ref 无需重复输入。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("server_name", buildJsonObject {
                    put("type", "string")
                    put("description", "可选。当本助手绑定了多个 ST MCP 连接时，填写目标 ST 的名称或显示名以指定实例；只绑定了一个 ST 时可省略。")
                })
                put("reason", buildJsonObject {
                    put("type", "string")
                    put("description", "可选。简短说明本次修改模块一的目的（最多 200 字），会直接展示在人类原生密码弹窗中。")
                })
                put("force_reauthorize", buildJsonObject {
                    put("type", "boolean")
                    put("description", "可选，默认 false。仅当上一次返回的 write_context_ref 在 ST 侧失效或已过期、需要人类重新输密码时传 true。")
                })
            },
            required = emptyList(),
        )
    },
    isSelected = { resolveTargets().isNotEmpty() },
    execute = { rawArgs ->
        val args = rawArgs.jsonObject
        val requestedServer = (args["server_name"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
        val reason = (args["reason"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.take(200)
        val forceReauthorize = (args["force_reauthorize"] as? JsonPrimitive)?.booleanOrNull == true

        val targets = resolveTargets()
        if (targets.isEmpty()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("status", "unavailable")
                        put("write_context_available", false)
                        put("message", "当前助手未绑定已启用的 ST MCP 连接，无法拉起模块一本人授权。")
                    }.toString(),
                ),
            )
        }

        val selected = selectStSelfModelTarget(targets, requestedServer)
        if (selected == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("status", "server_selection_required")
                        put("write_context_available", false)
                        put("message", "当前助手绑定了多个 ST MCP 连接，请指定 server_name 后重新调用。")
                        put("available_servers", buildJsonArray {
                            targets.forEach { target ->
                                add(buildJsonObject {
                                    put("server_name", target.serverName)
                                    put("display_title", target.serverDisplayTitle)
                                    put("profile", target.mode.label)
                                })
                            }
                        })
                    }.toString(),
                ),
            )
        }

        if (!forceReauthorize) {
            val existing = coordinator.activeLease(assistantId, selected.serverId)
            if (existing != null && !existing.isExpired(nowMs())) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        formatAuthorizedToolReceipt(
                            lease = existing,
                            reusedActiveLease = true,
                            nowMs = nowMs(),
                        ).toString(),
                    ),
                )
            }
        }

        val outcome = coordinator.requestHumanAuthorization(
            assistantId = assistantId,
            assistantName = assistantName(),
            conversationId = conversationId,
            serverId = selected.serverId,
            serverName = selected.serverName,
            serverDisplayTitle = selected.serverDisplayTitle,
            endpointLabel = selected.endpointLabel,
            mode = selected.mode,
            reason = reason,
            stillValid = {
                isConversationStillOwned() &&
                    resolveTargets().any { it.serverId == selected.serverId }
            },
        )

        val payload = when (outcome) {
            is StSelfModelAuthOutcome.Authorized -> formatAuthorizedToolReceipt(
                lease = outcome.lease,
                reusedActiveLease = false,
                nowMs = nowMs(),
            )
            StSelfModelAuthOutcome.Cancelled -> buildJsonObject {
                put("status", "cancelled")
                put("write_context_available", false)
                put("server_name", selected.serverName)
                put("message", "人类取消了本次模块一密码授权。请尊重决定，不要要求人类在聊天里粘贴密码或在终端运行脚本。")
            }
            StSelfModelAuthOutcome.Expired -> buildJsonObject {
                put("status", "expired")
                put("write_context_available", false)
                put("server_name", selected.serverName)
                put("message", "等待人类输入模块一密码已超时，未取得写入上下文；需要时可稍后重新发起授权请求。")
            }
            StSelfModelAuthOutcome.OwnerChanged -> buildJsonObject {
                put("status", "owner_changed")
                put("write_context_available", false)
                put("message", "当前助手、会话或 ST MCP 绑定已变更，本次授权请求已取消。")
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

internal fun selectStSelfModelTarget(
    targets: List<StSelfModelTarget>,
    requested: String?,
): StSelfModelTarget? {
    if (targets.isEmpty()) return null
    if (requested.isNullOrBlank()) {
        return targets.singleOrNull()
    }
    val needle = requested.trim()
    val exact = targets.filter {
        it.serverName.equals(needle, ignoreCase = true) ||
            it.serverDisplayTitle.equals(needle, ignoreCase = true) ||
            it.serverId.toString().equals(needle, ignoreCase = true)
    }
    return exact.singleOrNull()
}

internal fun formatAuthorizedToolReceipt(
    lease: StSelfModelDirectLease,
    reusedActiveLease: Boolean,
    nowMs: Long,
): JsonObject {
    val remaining = lease.remainingSeconds(nowMs)
    val expiresAt = lease.directContextExpiresAtIso ?: Instant.ofEpochMilli(lease.expiresAtMs).toString()
    return buildJsonObject {
        put("status", "authorized")
        put("reused_active_lease", reusedActiveLease)
        put("server_name", lease.serverName)
        put("server_display_title", lease.serverDisplayTitle)
        put("profile", lease.modeLabel)
        put("write_context_available", true)
        put("write_context_ref", lease.writeContextRef)
        lease.rowVersion?.let { put("row_version", it) }
        lease.stage?.let { put("stage", it) }
        put("authorized_scopes", buildJsonArray {
            lease.authorizedScopes.forEach { add(JsonPrimitive(it)) }
        })
        lease.passwordExpiresInSeconds?.let { put("password_expires_in_seconds", it) }
        put("write_context_remaining_seconds", remaining)
        put("remaining_seconds", remaining)
        put("expires_at", expiresAt)
        put("direct_context_expiry_estimated", lease.directContextExpiresAtIso == null)
        put(
            "next_step",
            "已取得本轮模块一直连写入上下文（默认约 5 分钟内有效，以 ST 服务端为准）。请直接使用此 write_context_ref 调用 submit_self_model_candidate / activate_self_model_candidate（日常档通过 stbrain_manage 包装）；若后续返回失效可再次调用 orbis_st_self_model_authorize 重新授权。",
        )
    }
}
