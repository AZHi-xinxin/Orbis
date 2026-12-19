package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.Instant
import kotlin.uuid.Uuid

enum class StSelfModelDirectMode(val label: String) {
    FULL("完整档"),
    DAILY("日常档"),
}

internal data class StMcpToolCall(
    val toolName: String,
    val arguments: JsonObject,
)

internal class StSelfModelAuthException(
    val code: String,
    val userMessage: String,
) : IllegalStateException(userMessage)

internal data class StAuthorizeGrant(
    val grantRef: String,
    val expiresInSeconds: Int?,
)

internal data class StOpenDirectContext(
    val writeContextRef: String,
    val rowVersion: Long?,
    val stage: String?,
    val authorizedScopes: List<String>,
    val contextMode: String,
    val expiresAtIso: String?,
    val expiresInSeconds: Int?,
)

/**
 * In-memory direct write context lease for one `(assistantId, serverId)` pair.
 * Never holds passwords, MCP tokens, or one-time `grant_ref` values, and is never persisted to disk.
 */
data class StSelfModelDirectLease(
    val assistantId: Uuid,
    val serverId: Uuid,
    val serverName: String,
    val serverDisplayTitle: String,
    val modeLabel: String,
    val writeContextRef: String,
    val rowVersion: Long?,
    val stage: String?,
    val authorizedScopes: List<String>,
    val passwordExpiresInSeconds: Int?,
    val directContextExpiresAtIso: String?,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs >= expiresAtMs

    fun remainingSeconds(nowMs: Long = System.currentTimeMillis()): Long =
        ((expiresAtMs - nowMs).coerceAtLeast(0L)) / 1000L
}

/**
 * Native host protocol for StillerBrain Module 1 direct self-revision authorization over an existing MCP connection.
 *
 * Security invariants:
 * - Passwords and one-time `grant_ref` values stay strictly inside the local invocation scope and never enter
 *   chat messages, tool history, persistent storage, or logs.
 * - Server responses are parsed through a narrow allowlist; arbitrary server error strings or extra fields are
 *   never echoed back to the model or UI.
 */
internal object StSelfModelDirectProtocol {
    const val TOOL_AUTHORIZE = "authorize_self_model"
    const val TOOL_OPEN_DIRECT = "stbrain_open_direct"
    const val TOOL_MANAGE = "stbrain_manage"
    const val SCOPE_SELF_REVISION = "self_revision"
    const val CONTEXT_MODE_DIRECT = "human_attested_direct"
    const val MAX_PASSWORD_LENGTH = 1024
    const val DEFAULT_PASSWORD_TTL_SECONDS = 900
    const val DEFAULT_DIRECT_CONTEXT_TTL_SECONDS = 300
    const val DIRECT_CONTEXT_SAFETY_MARGIN_SECONDS = 15
    private const val MAX_RECEIPT_TEXT_BYTES = 512 * 1024

    private val GRANT_REF_REGEX = Regex("^stgrant_[A-Za-z0-9_-]{43}$")
    private val WRITE_CONTEXT_REF_REGEX = Regex("^[A-Za-z0-9_.:/@-]{1,256}$")
    private val SAFE_STAGE_REGEX = Regex("^[A-Za-z0-9_.-]{1,64}$")
    private val SAFE_SCOPE_REGEX = Regex("^[A-Za-z0-9_.-]{1,64}$")
    private val receiptJson = Json { ignoreUnknownKeys = true; isLenient = false }

    /**
     * Identifies whether an MCP server exposes StillerBrain Module 1 direct authorization tools.
     * Deliberately checks declared tools regardless of per-tool model exposure toggles so a human can still
     * authorize natively even if they hid `authorize_self_model` from the model's tool list.
     */
    fun detectMode(server: McpServerConfig): StSelfModelDirectMode? {
        if (!server.commonOptions.enable) return null
        val names = server.commonOptions.tools.mapTo(hashSetOf()) { it.name }
        return when {
            TOOL_AUTHORIZE in names && TOOL_OPEN_DIRECT in names -> StSelfModelDirectMode.FULL
            TOOL_MANAGE in names -> StSelfModelDirectMode.DAILY
            else -> null
        }
    }

    /** Returns a redacted endpoint summary (`host[:port]/path[?tool_profile=...]`) with zero credentials or secrets. */
    fun sanitizeEndpointLabel(server: McpServerConfig): String {
        val rawUrl = when (server) {
            is McpServerConfig.SseTransportServer -> server.url
            is McpServerConfig.StreamableHTTPServer -> server.url
        }.trim()
        val parsed = rawUrl.toHttpUrlOrNull() ?: return "已配置 MCP 地址"
        val hostPort = buildString {
            append(parsed.host)
            val isDefaultPort = (parsed.scheme == "https" && parsed.port == 443) ||
                (parsed.scheme == "http" && parsed.port == 80)
            if (!isDefaultPort) {
                append(':')
                append(parsed.port)
            }
        }
        val path = parsed.encodedPath.ifBlank { "/" }
        val profile = parsed.queryParameter("tool_profile")?.takeIf { it == "daily" || it == "full" }
        return if (profile != null) "$hostPort$path?tool_profile=$profile" else "$hostPort$path"
    }

    fun buildAuthorizeCall(mode: StSelfModelDirectMode, password: String): StMcpToolCall {
        if (password.isEmpty() || password.length > MAX_PASSWORD_LENGTH) {
            throw StSelfModelAuthException("password_input_invalid", "请输入有效的模块一密码（1–1024 字符）。")
        }
        val inner = buildJsonObject { put("password", password) }
        return when (mode) {
            StSelfModelDirectMode.FULL -> StMcpToolCall(TOOL_AUTHORIZE, inner)
            StSelfModelDirectMode.DAILY -> StMcpToolCall(
                toolName = TOOL_MANAGE,
                arguments = buildJsonObject {
                    put("action", TOOL_AUTHORIZE)
                    put("arguments", inner)
                },
            )
        }
    }

    fun buildOpenDirectCall(mode: StSelfModelDirectMode, grantRef: String): StMcpToolCall {
        if (!GRANT_REF_REGEX.matches(grantRef)) {
            throw StSelfModelAuthException("invalid_grant_ref", "未收到有效的一次性授权凭证。")
        }
        val inner = buildJsonObject { put("grant_ref", grantRef) }
        return when (mode) {
            StSelfModelDirectMode.FULL -> StMcpToolCall(TOOL_OPEN_DIRECT, inner)
            StSelfModelDirectMode.DAILY -> StMcpToolCall(
                toolName = TOOL_MANAGE,
                arguments = buildJsonObject {
                    put("action", TOOL_OPEN_DIRECT)
                    put("arguments", inner)
                },
            )
        }
    }

    fun parseAuthorizeReceipt(
        result: CallToolResult,
        forbiddenSecrets: Set<String> = emptySet(),
    ): StAuthorizeGrant {
        if (result.isError == true) {
            throw StSelfModelAuthException("mcp_tool_error", "未取得授权，请检查该 ST 连接是否已启用 simple-memory-v1 并配置模块一密码。")
        }
        val payload = extractPayloadObject(result)
            ?: throw StSelfModelAuthException("receipt_invalid", "ST 返回格式无法识别，未取得模块一授权。")
        val decision = payload.str("decision")
        val scope = payload.str("scope")
        if (decision != "authorized" || scope != SCOPE_SELF_REVISION) {
            val reason = payload.str("reason_code") ?: "authorization_rejected"
            throw StSelfModelAuthException(reason, mapAuthorizeRejectionMessage(reason))
        }
        val grantRef = payload.str("grant_ref")
        if (grantRef == null || !GRANT_REF_REGEX.matches(grantRef) || grantRef in forbiddenSecrets) {
            throw StSelfModelAuthException("invalid_grant_ref", "未收到有效的一次性授权凭证。")
        }
        val expiresIn = payload.intVal("expires_in_seconds")?.takeIf { it in 1..86_400 }
        return StAuthorizeGrant(grantRef = grantRef, expiresInSeconds = expiresIn)
    }

    fun parseOpenDirectReceipt(
        result: CallToolResult,
        forbiddenSecrets: Set<String> = emptySet(),
    ): StOpenDirectContext {
        if (result.isError == true) {
            throw StSelfModelAuthException("open_direct_error", "已验证密码，但打开模块一直连上下文失败，请稍后重试。")
        }
        val payload = extractPayloadObject(result)
            ?: throw StSelfModelAuthException("open_direct_receipt_invalid", "ST 直连上下文回执格式无效，请重试。")
        val available = payload.boolVal("write_context_available") == true
        if (!available) {
            val reason = payload.str("reason_code") ?: "direct_context_unavailable"
            throw StSelfModelAuthException(reason, mapOpenDirectRejectionMessage(reason))
        }
        val ref = payload.str("write_context_ref")?.trim()
        if (ref == null || !WRITE_CONTEXT_REF_REGEX.matches(ref) || ref in forbiddenSecrets) {
            throw StSelfModelAuthException("invalid_write_context_ref", "ST 未返回有效的模块一写入上下文引用。")
        }
        val contextMode = payload.str("context_mode") ?: CONTEXT_MODE_DIRECT
        if (contextMode != CONTEXT_MODE_DIRECT) {
            throw StSelfModelAuthException("unexpected_context_mode", "ST 返回的写入上下文模式不匹配，已拒绝使用。")
        }
        val scopes = (payload["authorized_scopes"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.takeIf(SAFE_SCOPE_REGEX::matches) }
            .orEmpty()
        if (scopes.isNotEmpty() && SCOPE_SELF_REVISION !in scopes) {
            throw StSelfModelAuthException("missing_self_revision_scope", "本次授权未包含模块一修改权限。")
        }
        val rowVersion = payload.longVal("row_version")
        val stage = payload["current_status"]?.let { it as? JsonObject }
            ?.get("state")?.let { it as? JsonObject }
            ?.str("stage")?.takeIf(SAFE_STAGE_REGEX::matches)
            ?: payload.str("current_stage")?.takeIf(SAFE_STAGE_REGEX::matches)
        val expiresAtIso = (payload.str("write_context_expires_at") ?: payload.str("expires_at"))
            ?.takeIf { it.length in 10..64 && runCatching { Instant.parse(it) }.isSuccess }
        val expiresInSeconds = payload.intVal("expires_in_seconds")?.takeIf { it in 1..86_400 }
        return StOpenDirectContext(
            writeContextRef = ref,
            rowVersion = rowVersion,
            stage = stage,
            authorizedScopes = scopes.ifEmpty { listOf(SCOPE_SELF_REVISION) },
            contextMode = contextMode,
            expiresAtIso = expiresAtIso,
            expiresInSeconds = expiresInSeconds,
        )
    }

    /**
     * Executes Step 1 (`authorize_self_model`) and immediately redeems the single-use `grant_ref`
     * in Step 2 (`stbrain_open_direct`) on the same ST MCP server.
     */
    suspend fun executeAuthorizeAndOpenDirect(
        assistantId: Uuid,
        serverId: Uuid,
        serverName: String,
        serverDisplayTitle: String,
        mode: StSelfModelDirectMode,
        password: String,
        nowMs: () -> Long = System::currentTimeMillis,
        callTool: suspend (toolName: String, args: JsonObject, sensitiveValues: Set<String>) -> CallToolResult,
    ): StSelfModelDirectLease {
        // Anchor TTL from request start so network round-trip latency never stretches past ST's actual cutoff.
        val requestStartedAtMs = nowMs()
        val step1Call = buildAuthorizeCall(mode, password)
        val step1Result = callTool(step1Call.toolName, step1Call.arguments, setOf(password))
        val grant = parseAuthorizeReceipt(step1Result, forbiddenSecrets = setOf(password))

        val step2Call = buildOpenDirectCall(mode, grant.grantRef)
        val step2Result = callTool(step2Call.toolName, step2Call.arguments, setOf(password, grant.grantRef))
        val opened = parseOpenDirectReceipt(step2Result, forbiddenSecrets = setOf(password, grant.grantRef))

        val issuedAt = nowMs()
        val effectiveExpiresAt = computeEffectiveExpiryMs(
            requestStartedAtMs = requestStartedAtMs,
            passwordExpiresInSeconds = grant.expiresInSeconds,
            openExpiresInSeconds = opened.expiresInSeconds,
            openExpiresAtIso = opened.expiresAtIso,
        )
        return StSelfModelDirectLease(
            assistantId = assistantId,
            serverId = serverId,
            serverName = serverName,
            serverDisplayTitle = serverDisplayTitle,
            modeLabel = mode.label,
            writeContextRef = opened.writeContextRef,
            rowVersion = opened.rowVersion,
            stage = opened.stage,
            authorizedScopes = opened.authorizedScopes,
            passwordExpiresInSeconds = grant.expiresInSeconds,
            directContextExpiresAtIso = opened.expiresAtIso,
            issuedAtMs = issuedAt,
            expiresAtMs = effectiveExpiresAt,
        )
    }

    /**
     * Returns true when a Module 1 write tool (`submit_self_model_candidate` or `activate_self_model_candidate`,
     * directly or wrapped in `stbrain_manage`) is rejected by ST because direct password authorization or a
     * fresh direct write context is required — including ST's outer execution guard returning
     * `execution_binding_required` whose `next_action` explicitly directs the caller to `authorize_self_model`
     * and `stbrain_open_direct`.
     */
    fun isSelfModelDirectAuthRejection(
        toolName: String,
        args: JsonObject,
        resultText: String,
        structuredContent: JsonObject? = null,
    ): Boolean {
        val effectiveTool = when (toolName) {
            "submit_self_model_candidate", "activate_self_model_candidate" -> toolName
            TOOL_MANAGE -> args.str("action")
                ?.takeIf { it == "submit_self_model_candidate" || it == "activate_self_model_candidate" }
            else -> null
        } ?: return false
        if (effectiveTool.isEmpty()) return false

        if (structuredContent != null && isSelfModelDirectAuthRejectionPayload(structuredContent)) {
            return true
        }
        if (resultText.isNotBlank() && resultText.length <= MAX_RECEIPT_TEXT_BYTES) {
            val parsed = runCatching { receiptJson.parseToJsonElement(resultText) as? JsonObject }.getOrNull()
            if (parsed != null && isSelfModelDirectAuthRejectionPayload(parsed)) {
                return true
            }
        }
        return false
    }

    private fun isSelfModelDirectAuthRejectionPayload(payload: JsonObject): Boolean {
        if (payload.str("decision") != "reject") return false
        val reasonCode = payload.str("reason_code") ?: return false
        if (reasonCode == "self_password_required" || reasonCode == "direct_grant_required") {
            return true
        }
        if (reasonCode == "execution_binding_required") {
            val nextAction = payload.str("next_action") ?: return false
            return TOOL_AUTHORIZE in nextAction && TOOL_OPEN_DIRECT in nextAction
        }
        return false
    }

    /**
     * Returns a concise host hint when an ST MCP Module 1 write call rejects due to missing or expired direct
     * password authorization, guiding the assistant to invoke `orbis_st_self_model_authorize`.
     */
    fun detectSelfPasswordRequiredHint(
        toolName: String,
        args: JsonObject,
        resultText: String,
        structuredContent: JsonObject? = null,
    ): String? {
        if (!isSelfModelDirectAuthRejection(toolName, args, resultText, structuredContent)) return null
        return "[Orbis 宿主提示] 当前 ST 实例的模块一直连授权尚未就绪或已失效（本机旧缓存已自动清除）。请直接调用 orbis_st_self_model_authorize 请人类在原生安全密码框中输入模块一密码（无需终端或脚本，密码与一次性凭证不进入对话和日志），随后用新返回的 write_context_ref 继续提交、复核或激活。"
    }

    fun formatDurationLabel(seconds: Long): String {
        val clamped = seconds.coerceAtLeast(0L)
        val minutes = clamped / 60L
        val rem = clamped % 60L
        return when {
            minutes >= 1 && rem == 0L -> "${minutes} 分钟"
            minutes >= 1 -> "${minutes} 分 ${rem} 秒"
            else -> "${clamped} 秒"
        }
    }

    internal fun computeEffectiveExpiryMs(
        requestStartedAtMs: Long,
        passwordExpiresInSeconds: Int?,
        openExpiresInSeconds: Int?,
        openExpiresAtIso: String?,
    ): Long {
        val marginMs = DIRECT_CONTEXT_SAFETY_MARGIN_SECONDS * 1000L
        val candidates = mutableListOf<Long>()
        passwordExpiresInSeconds?.takeIf { it > 0 }?.let {
            candidates += requestStartedAtMs + it * 1000L
        }
        val explicitDirectCandidates = mutableListOf<Long>()
        openExpiresInSeconds?.takeIf { it > 0 }?.let {
            val rawMs = it * 1000L
            explicitDirectCandidates += requestStartedAtMs + if (rawMs > marginMs * 2) rawMs - marginMs else rawMs
        }
        openExpiresAtIso?.let { iso ->
            runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()
                ?.takeIf { it > requestStartedAtMs }
                ?.let { targetMs ->
                    val span = targetMs - requestStartedAtMs
                    explicitDirectCandidates += if (span > marginMs * 2) targetMs - marginMs else targetMs
                }
        }
        if (explicitDirectCandidates.isNotEmpty()) {
            candidates += explicitDirectCandidates.min()
        } else {
            // ST 1.0.10 / l136 direct wake expires after ~300s and omits explicit expiry on open_brain_direct.
            val fallbackUsableSeconds = (DEFAULT_DIRECT_CONTEXT_TTL_SECONDS - DIRECT_CONTEXT_SAFETY_MARGIN_SECONDS)
                .coerceAtLeast(1)
            candidates += requestStartedAtMs + fallbackUsableSeconds * 1000L
        }
        return candidates.min()
    }

    private fun extractPayloadObject(result: CallToolResult): JsonObject? {
        result.structuredContent?.let { return it }
        val textBlocks = result.content.filterIsInstance<TextContent>()
        if (textBlocks.size != 1) return null
        val text = textBlocks.single().text
        if (text.length > MAX_RECEIPT_TEXT_BYTES) return null
        return runCatching { receiptJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
    }

    private fun mapAuthorizeRejectionMessage(reasonCode: String): String = when (reasonCode) {
        "self_password_invalid" -> "模块一密码不正确，请核对后重试。"
        "self_password_not_configured" -> "该 ST 实例尚未配置模块一密码，请先在 ST 服务端完成配置。"
        "self_password_retry_later" -> "输错次数过多，ST 已暂时限流（约 1 分钟），请稍后再试。"
        "self_authorization_receipt_unavailable" -> "ST 暂时无法签发模块一直连凭证，请检查 ST 运行状态后重试。"
        else -> "ST 未签发模块一授权，请核对 ST 是否已启用 simple-memory-v1。"
    }

    private fun mapOpenDirectRejectionMessage(reasonCode: String): String = when (reasonCode) {
        "direct_grant_already_used" -> "一次性授权凭证已被使用，请重新输入密码授权。"
        "direct_grant_expired" -> "一次性授权凭证已过期，请重新输入密码授权。"
        "direct_grant_invalid", "direct_grant_not_found" -> "一次性授权凭证无效，请核对目标 ST 连接后重试。"
        "execution_direct_mode_conflict" -> "当前连接正处于网关绑定执行中，请直接在网关会话继续，无需直连密码授权。"
        "module_one_onboarding_gate_not_configured" -> "该 ST 实例未启用模块一引导门控，无法打开直连写入上下文。"
        else -> "已验证密码，但打开模块一直连上下文失败，请核对 ST 状态后重试。"
    }

    private fun JsonObject.str(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.intVal(key: String): Int? =
        (get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

    private fun JsonObject.longVal(key: String): Long? =
        (get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    private fun JsonObject.boolVal(key: String): Boolean? =
        (get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
}
