package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.McpException
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class McpRpcErrorMessageTest {
    @Test fun `keeps original reason and does not translate a vendor code`() {
        val first = classifyMcpToolFailure(McpException(-32031, "订单未支付，请完成支付"), 400)
        val other = classifyMcpToolFailure(McpException(-32031, "Inventory unavailable"), 400)
        assertEquals(-32031, first.rpcCode)
        // Display normalization also normalizes punctuation; the business reason remains intact.
        assertEquals("订单未支付,请完成支付", first.rpcMessage)
        assertEquals("Inventory unavailable", other.rpcMessage)
        assertFalse(other.message!!.contains("支付"))
        assertTrue(first.message!!.contains("是否执行未知"))
        assertEquals("Server rejected this operation", classifyMcpToolFailure(
            McpException(-32000, "Server rejected this operation"), 1).rpcMessage)
    }

    @Test fun `wrapped rpc retains only redacted message and never data or wrapper text`() {
        val upstream = McpException(-32031, "[支付失败] 请先支付。token='short secret' https://user:pass@sample.invalid/?key=hidden",
            buildJsonObject { put("private_body", "DATA_MUST_NOT_ESCAPE") })
        val failure = classifyMcpToolFailure(IllegalStateException("WRAPPER_PRIVATE", upstream), 12)
        assertEquals(-32031, failure.rpcCode)
        assertTrue(failure.rpcMessage!!.contains("[支付失败] 请先支付"))
        listOf("short secret", "sample.invalid", "user:pass", "DATA_MUST_NOT_ESCAPE", "WRAPPER_PRIVATE")
            .forEach { assertFalse(failure.stackTraceToString().contains(it)) }
        assertNull(failure.cause)
    }

    @Test fun `only connected credentials are exact redacted and ordinary url options do not damage prose`() {
        val config = McpServerConfig.StreamableHTTPServer(url = "https://example.invalid/mcp?key=bare-key&lang=en&region=1",
            commonOptions = McpCommonOptions(headers = listOf("Authorization" to "Bearer bare-header", "Accept" to "application/json"),
                oauth = McpOAuthState(accessToken = "bare-oauth", refreshToken = "bare-refresh", clientSecret = "bare-client")))
        val values = mcpRpcRedactionValues(config)
        val safe = safeMcpRpcMessage("payment 1 pending: bare-key bare-header bare-oauth bare-refresh bare-client", values)!!
        assertTrue(safe.startsWith("payment 1 pending:"))
        listOf("bare-key", "bare-header", "bare-oauth", "bare-refresh", "bare-client").forEach { assertFalse(safe.contains(it)) }
        assertEquals(safe, safeMcpRpcMessage(safe))
    }

    @Test fun `normalizes hidden delimiters and quoted escaped urls before redaction`() {
        val raw = "订单未支付 token\u200b：abc123 Bearer qwerty 密码=\"two words\" https:\\/\\/example.invalid/?key=qqq"
        val safe = safeMcpRpcMessage(JsonPrimitive(raw).toString())!!
        listOf("abc123", "qwerty", "two words", "example.invalid", "qqq").forEach { assertFalse(safe.contains(it)) }
        assertTrue(safe.startsWith("订单未支付"))
        assertFalse(safeMcpRpcMessage("token\\u003aunescaped-secret")!!.contains("unescaped-secret"))
    }

    @Test fun `authorization lines jwt and long opaque values are omitted`() {
        val safe = safeMcpRpcMessage("原因保留\nAuthorization: Bearer short value\nCookie: sid=private; session=other\n" +
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJzeW50aGV0aWMifQ.signature " + "a".repeat(64))!!
        assertTrue(safe.contains("原因保留"))
        listOf("short", "private", "other", "eyJ", "a".repeat(64)).forEach { assertFalse(safe.contains(it)) }
        assertFalse(safe.contains('\n'))
    }

    @Test fun `bounded output does not invent a reason for absent or opaque payload`() {
        assertNull(safeMcpRpcMessage(null)); assertNull(safeMcpRpcMessage("  "))
        assertNull(safeMcpRpcMessage("x".repeat(16_385)))
        assertNull(safeMcpRpcMessage("{\"message\":\"nested private payload\"}"))
        assertNull(safeMcpRpcMessage("[\"nested private payload\"]"))
        assertNull(safeMcpRpcMessage("\\u007b\"x\":\"y\"}"))
        assertNull(safeMcpRpcMessage("\u200b ｛\"x\":\"y\"｝"))
        assertEquals("[Error] payment required", safeMcpRpcMessage("[Error] payment required"))
        assertEquals("[-32031] 上一单待支付", safeMcpRpcMessage("[-32031] 上一单待支付"))
        assertEquals("[400] 上一单待支付", safeMcpRpcMessage("[400] 上一单待支付"))
        val limited = safeMcpRpcMessage("可读原因。".repeat(200))!!
        assertTrue(limited.length <= MCP_RPC_MESSAGE_LIMIT)
        assertTrue(limited.endsWith("…"))
        assertEquals(limited, safeMcpRpcMessage(limited))
    }
}
