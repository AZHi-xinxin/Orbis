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
}
