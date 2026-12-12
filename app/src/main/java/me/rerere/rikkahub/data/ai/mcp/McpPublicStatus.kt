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
