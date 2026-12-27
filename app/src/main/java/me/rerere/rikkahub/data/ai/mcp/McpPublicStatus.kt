package me.rerere.rikkahub.data.ai.mcp

/** Public plugin/native presentation never forwards a provider body, URL, query or stack trace.
 * The detailed diagnostic remains in the existing MCP error panel. These codes are host-owned. */
internal data class McpPublicStatus(
    val status: String,
    val message: String,
    val errorCode: String? = null,
    val httpStatus: Int? = null,
)

internal fun McpStatus?.publicConnectionStatus(enabled: Boolean? = null): McpPublicStatus {
    if (enabled == false) return McpPublicStatus("disconnected", "连接已关闭")
    return when (this) {
        McpStatus.Connected -> McpPublicStatus("connected", "已连接，可以读取当前账户的创作能力")
        McpStatus.Authorizing -> McpPublicStatus("authorizing", "正在准备授权；浏览器打开后请完成登录")
        McpStatus.NeedsAuthorization -> McpPublicStatus("needs_authorization", "等待本人登录授权，请点连接继续")
        McpStatus.Connecting -> McpPublicStatus("connecting", "正在连接")
        is McpStatus.Reconnecting -> McpPublicStatus("reconnecting", "正在重新连接（第 ${attempt.coerceAtLeast(1)} 次）")
        is McpStatus.Error -> publicError()
        else -> McpPublicStatus("disconnected", "尚未连接，请点连接完成登录授权")
    }
}

private fun McpStatus.Error.publicError(): McpPublicStatus {
    // Inspect only for fixed diagnostic markers. Never interpolate untrusted error text.
    val diagnostic = (message + "\n" + detail.orEmpty()).lowercase()
    val http = Regex("\\bhttp\\s+([45][0-9]{2})\\b").find(diagnostic)?.groupValues?.get(1)?.toIntOrNull()
    if (http != null) {
        val text = when (http) {
            401 -> "服务未接受本次授权（HTTP 401），请重新登录"
            403 -> "服务拒绝本次请求（HTTP 403），授权或连接未完成"
            429 -> "服务请求过于频繁（HTTP 429），请稍后手动重试"
            in 500..599 -> "服务暂时不可用（HTTP $http），请稍后手动重试"
            else -> "服务返回 HTTP $http，连接未完成"
        }
        return McpPublicStatus("error", text, "http_$http", http)
    }
    val (code, text) = when {
        "无法发现受保护资源元数据" in diagnostic -> "oauth_resource_discovery_failed" to "授权入口信息读取失败，请检查网络后手动重试"
        "无法发现授权服务器元数据" in diagnostic -> "oauth_issuer_discovery_failed" to "授权服务器信息读取失败，请检查网络后手动重试"
        "不支持动态注册" in diagnostic -> "oauth_registration_unsupported" to "服务未提供当前客户端可用的注册方式"
        "授权服务器缺少" in diagnostic -> "oauth_metadata_incomplete" to "授权服务返回的信息不完整，本次无法继续连接"
        "access_denied" in diagnostic -> "oauth_access_denied" to "授权未完成或已被拒绝，可以重新登录授权"
        "invalid_grant" in diagnostic -> "oauth_grant_invalid" to "本次授权已失效，请重新登录授权"
        "invalid_client" in diagnostic -> "oauth_client_rejected" to "服务未接受本次客户端授权，请重新连接"
        "insufficient_scope" in diagnostic -> "oauth_scope_insufficient" to "账户尚未授予所需权限，请重新登录授权"
        "plugin_network_host_denied" in diagnostic || "plugin_network_address_denied" in diagnostic ->
            "plugin_network_denied" to "连接地址未通过插件网络权限检查，请核对插件版本与权限"
        "plugin_" in diagnostic -> "plugin_access_changed" to "插件状态或授权已变化，请重新确认后连接"
        "授权超时" in diagnostic -> "oauth_timeout" to "登录授权已超时，请点重试连接重新开始"
        "timeout" in diagnostic || "timed out" in diagnostic -> "network_timeout" to "连接超时，请检查网络后手动重试"
        "unknownhostexception" in diagnostic -> "network_dns_failed" to "服务域名解析失败，请检查网络后手动重试"
        "sslhandshakeexception" in diagnostic || "certpathvalidatorexception" in diagnostic ->
            "network_tls_failed" to "服务安全连接验证失败，请检查网络与系统时间"
        "connectexception" in diagnostic || "network is unreachable" in diagnostic ->
            "network_unavailable" to "暂时无法连接服务，请检查网络后手动重试"
        else -> "connection_failed" to "连接未完成，可在 MCP 错误详情中查看原因；确认后再手动重试"
    }
    return McpPublicStatus("error", text, code)
}

/**
 * Closed, host-owned diagnostic classification for AI self-check and connection checks.
 * Never interpolates remote response bodies, URLs, credentials, or stack traces.
 */
internal data class McpDiagnosticSummary(
    val code: String,
    val httpStatus: Int? = null,
    val hint: String,
)

internal fun classifyMcpStatus(status: McpStatus?, enabled: Boolean): McpDiagnosticSummary {
    if (!enabled) {
        return McpDiagnosticSummary(
            code = "mcp_disabled",
            hint = "该 MCP 连接开关当前处于关闭状态；请引导人类在「设置 → MCP」或连接卡片中开启开关后再测试。",
        )
    }
    return when (status) {
        McpStatus.Connected -> McpDiagnosticSummary(
            code = "mcp_connected",
            hint = "MCP 连接已就绪。",
        )
        McpStatus.NeedsAuthorization -> McpDiagnosticSummary(
            code = "mcp_authorization_required",
            hint = "该 MCP 需要人类完成 OAuth 授权登录，请引导人类前往「设置 → MCP」完成授权。",
        )
        McpStatus.Connecting, is McpStatus.Reconnecting, McpStatus.Authorizing -> McpDiagnosticSummary(
            code = "mcp_connecting",
            hint = "该 MCP 正在连接或授权中，请稍后再查状态。",
        )
        is McpStatus.Error -> status.classifyDiagnostic()
        else -> McpDiagnosticSummary(
            code = "mcp_not_connected",
            hint = "该 MCP 尚未建立连接；先用 orbis_configure(action=inspect, section=mcp) 核对地址、协议与认证状态，或查 orbis_help(topic=guide, chapter=troubleshooting)。",
        )
    }
}

private fun McpStatus.Error.classifyDiagnostic(): McpDiagnosticSummary {
    val diagnostic = (message + "\n" + detail.orEmpty()).lowercase()
    val httpFromText = Regex("\\bhttp\\s+([45][0-9]{2})\\b").find(diagnostic)?.groupValues?.get(1)?.toIntOrNull()
        ?: Regex("mcp_post_http_error_([45][0-9]{2})").find(diagnostic)?.groupValues?.get(1)?.toIntOrNull()
        ?: Regex("status(?:\\s+code)?[:=\\s]+([45][0-9]{2})").find(diagnostic)?.groupValues?.get(1)?.toIntOrNull()
    val http = httpFromText ?: when {
        "手动认证未通过" in diagnostic || "invalid_token" in diagnostic || "unauthorized" in diagnostic -> 401
        else -> null
    }
    if (http != null) {
        return when (http) {
            401 -> McpDiagnosticSummary(
                code = "mcp_auth_401",
                httpStatus = 401,
                hint = "MCP 认证未通过（HTTP 401）。请勿让人类在聊天中发送密钥，改用原生连接设置页或引导人类前往「设置 → MCP」核对令牌及 Bearer 前缀（注意区分 ST 的 18794 MCP 令牌与 18796 网关令牌）。",
            )
            403 -> McpDiagnosticSummary(
                code = "mcp_http_403",
                httpStatus = 403,
                hint = "服务端拒绝访问（HTTP 403），请核对权限范围或令牌归属。",
            )
            404 -> McpDiagnosticSummary(
                code = "mcp_http_404",
                httpStatus = 404,
                hint = "MCP 地址路径不存在（HTTP 404）。如连 ST，请核对地址是否以 /mcp 或 /mcp?tool_profile=daily 结尾，可用 orbis_configure(action=repair_mcp) 修正地址。",
            )
            405 -> McpDiagnosticSummary(
                code = "mcp_http_405",
                httpStatus = 405,
                hint = "服务端拒绝当前请求方式（HTTP 405），常见于 Streamable HTTP 与 SSE 选反或地址路径不对；可用 orbis_configure(action=repair_mcp) 修正传输协议或地址。",
            )
            406, 415 -> McpDiagnosticSummary(
                code = "mcp_http_protocol_mismatch",
                httpStatus = http,
                hint = "服务端返回 HTTP $http，常见于 Streamable HTTP / SSE 协议不匹配或缺少兼容参数；可用 repair_mcp 核对传输方式。",
            )
            in 500..599 -> McpDiagnosticSummary(
                code = "mcp_http_5xx",
                httpStatus = http,
                hint = "MCP 服务端内部异常（HTTP $http），请检查目标服务运行状态或稍后重试。",
            )
            else -> McpDiagnosticSummary(
                code = "mcp_http_$http",
                httpStatus = http,
                hint = "MCP 服务端返回 HTTP $http，请检查地址路径与服务日志。",
            )
        }
    }
    return when {
        "事件流反复断开" in diagnostic || "maximum reconnection attempts exceeded" in diagnostic || "mcp_sse_reconnect_exhausted" in diagnostic ->
            McpDiagnosticSummary(
                code = "mcp_sse_stream_dropped",
                hint = "事件流反复断开，建议调用 orbis_configure(action=repair_mcp, id=..., post_only=true) 开启仅请求模式后重测。",
            )
        "unexpected end of stream" in diagnostic || "eofexception" in diagnostic || "broken pipe" in diagnostic ||
            "connection reset" in diagnostic || "mcp_post_network_failed" in diagnostic ->
            McpDiagnosticSummary(
                code = "mcp_eof_stream_closed",
                hint = "对端提前断流或连接被代理/短保活中断。先用 orbis_configure(action=repair_mcp, id=..., post_only=true) 开启仅请求模式后重测；若连本机 127.0.0.1，检查 ST 托管是否正常运行并确认手机 VPN 未拦截本机回环。",
            )
        "connectexception" in diagnostic || "connection refused" in diagnostic || "econnrefused" in diagnostic ||
            "failed to connect" in diagnostic || "network is unreachable" in diagnostic ->
            McpDiagnosticSummary(
                code = "mcp_connection_refused",
                hint = "目标端口无法连上（连接被拒绝）。若连本机 ST，先查 orbis_st_runtime(action=status) 确认托管服务是否已启动；否则确认目标机器服务在运行且端口号正确。",
            )
        "timeout" in diagnostic || "timed out" in diagnostic || "sockettimeoutexception" in diagnostic ->
            McpDiagnosticSummary(
                code = "mcp_timeout",
                hint = "连接或握手超时，请检查网络连通性、服务端负载或端口号。",
            )
        "unknownhostexception" in diagnostic ->
            McpDiagnosticSummary(
                code = "mcp_dns_failed",
                hint = "服务域名解析失败，请检查地址拼写、网络或私网连接。",
            )
        "sslhandshakeexception" in diagnostic || "certpathvalidatorexception" in diagnostic || "sslexception" in diagnostic ->
            McpDiagnosticSummary(
                code = "mcp_tls_failed",
                hint = "HTTPS 安全连接验证失败，请检查服务端证书、地址协议（http/https）及设备时间。",
            )
        "unexpected char" in diagnostic || "illegalargumentexception" in diagnostic ->
            McpDiagnosticSummary(
                code = "mcp_invalid_header_or_url",
                hint = "地址或请求头包含非法字符（常见于粘贴令牌时混入换行符）。请用 repair_mcp 核对地址，或请人类在「设置 → MCP」重新粘贴纯文本令牌。",
            )
        else -> McpDiagnosticSummary(
            code = "mcp_not_connected",
            hint = "MCP 连接未完成；先用 orbis_configure(action=inspect, section=mcp) 核对地址/协议/认证状态，并查 orbis_help(topic=guide, chapter=troubleshooting)。",
        )
    }
}
