package me.rerere.rikkahub.data.ai.mcp

import org.junit.Assert.*
import org.junit.Test

class McpPublicStatusTest {
    @Test fun http403IsSpecificWithoutExposingProviderBodyUrlOrCredentials() {
        val status = McpStatus.Error("HTTP 403 for https://service.example/token?secret=PRIVATE_QUERY: Bearer PRIVATE_TOKEN",
            "Caused by secret PRIVATE_STACK cookie=PRIVATE_COOKIE").publicConnectionStatus(true)
        assertEquals("error", status.status); assertEquals("http_403", status.errorCode); assertEquals(403, status.httpStatus)
        assertTrue(status.message.contains("HTTP 403"))
        for (secret in listOf("service.example", "PRIVATE", "secret=", "Bearer", "cookie=", "https://"))
            assertFalse(status.toString(), status.toString().contains(secret))
    }
    @Test fun unknownErrorUsesFixedFallbackAndNeverArbitraryExceptionContent() {
        val status = McpStatus.Error("opaque PRIVATE_USER_CONTENT", "PRIVATE_STACK").publicConnectionStatus(true)
        assertEquals("connection_failed", status.errorCode)
        assertFalse(status.toString().contains("PRIVATE")); assertNull(status.httpStatus)
    }
    @Test fun discoveryFailureIsNotMisrepresentedAsWaitingForBrowser() {
        val resource = McpStatus.Error("无法发现受保护资源元数据 (protected resource metadata)").publicConnectionStatus(true)
        val issuer = McpStatus.Error("无法发现授权服务器元数据: https://example.com/private").publicConnectionStatus(true)
        assertEquals("oauth_resource_discovery_failed", resource.errorCode)
        assertEquals("oauth_issuer_discovery_failed", issuer.errorCode)
        assertEquals("error", resource.status); assertFalse(issuer.message.contains("example.com"))
    }
    @Test fun cancelledExpiredAndNetworkErrorsHaveSafeActionableSummaries() {
        val cases = mapOf("access_denied PRIVATE" to "oauth_access_denied", "invalid_grant PRIVATE" to "oauth_grant_invalid",
            "OAuth 授权超时 PRIVATE" to "oauth_timeout", "SocketTimeoutException PRIVATE" to "network_timeout",
            "UnknownHostException PRIVATE" to "network_dns_failed", "SSLHandshakeException PRIVATE" to "network_tls_failed",
            "plugin_network_address_denied PRIVATE" to "plugin_network_denied")
        cases.forEach { (message, code) ->
            val result = McpStatus.Error(message).publicConnectionStatus(true)
            assertEquals(code, result.errorCode); assertFalse(result.message.contains("PRIVATE"))
        }
    }
    @Test fun ordinaryStatesAndIntentionalDisconnectRemainDistinct() {
        assertEquals("connected", McpStatus.Connected.publicConnectionStatus(true).status)
        assertEquals("authorizing", McpStatus.Authorizing.publicConnectionStatus(true).status)
        assertEquals("connecting", McpStatus.Connecting.publicConnectionStatus(true).status)
        assertEquals("needs_authorization", McpStatus.NeedsAuthorization.publicConnectionStatus(true).status)
        assertEquals("reconnecting", McpStatus.Reconnecting(2, 5).publicConnectionStatus(true).status)
        assertEquals("disconnected", (null as McpStatus?).publicConnectionStatus().status)
        assertEquals("连接已关闭", McpStatus.Error("HTTP 403 PRIVATE").publicConnectionStatus(false).message)
    }

    @Test fun classifyMcpStatusDistinguishesEofAuth404405RefusedWithoutLeakingSecrets() {
        val eof = classifyMcpStatus(McpStatus.Error("Error while sending message: unexpected end of stream on http://127.0.0.1:18794/mcp?token=SECRET"), true)
        assertEquals("mcp_eof_stream_closed", eof.code)
        assertFalse(eof.hint.contains("SECRET"))

        val auth = classifyMcpStatus(McpStatus.Error("MCP 手动认证未通过 SECRET"), true)
        assertEquals("mcp_auth_401", auth.code); assertEquals(401, auth.httpStatus)
        assertFalse(auth.hint.contains("SECRET"))

        val notFound = classifyMcpStatus(McpStatus.Error("mcp_post_http_error_404 PRIVATE"), true)
        assertEquals("mcp_http_404", notFound.code); assertEquals(404, notFound.httpStatus)

        val methodNotAllowed = classifyMcpStatus(McpStatus.Error("HTTP 405 Method Not Allowed PRIVATE"), true)
        assertEquals("mcp_http_405", methodNotAllowed.code); assertEquals(405, methodNotAllowed.httpStatus)

        val refused = classifyMcpStatus(McpStatus.Error("java.net.ConnectException: Failed to connect to /127.0.0.1:18794"), true)
        assertEquals("mcp_connection_refused", refused.code)

        val dropped = classifyMcpStatus(McpStatus.Error("事件流反复断开，已停止自动重连"), true)
        assertEquals("mcp_sse_stream_dropped", dropped.code)

        val badHeader = classifyMcpStatus(McpStatus.Error("IllegalArgumentException: Unexpected char 0x0a in header value SECRET"), true)
        assertEquals("mcp_invalid_header_or_url", badHeader.code)
        assertFalse(badHeader.hint.contains("SECRET"))

        assertEquals("mcp_disabled", classifyMcpStatus(McpStatus.Error("HTTP 401"), false).code)
    }
}
