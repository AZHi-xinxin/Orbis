package me.rerere.rikkahub.data.ai.mcp
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.HttpMethod
import org.junit.Test
import org.junit.Assert.*

class McpLegacyHeaderCompatibilityTest {
    @Test fun `only official secure legacy posts lose the two new headers`() {
        for(endpoint in listOf("https://mcp.mcd.cn","https://mcp.mcd.cn/mcp-servers/mcd-mcp","https://mcp.mcd.cn.evil.test","https://elsewhere.test","http://mcp.mcd.cn","https://mcp.mcd.cn:8443")) {
            val b=HttpRequestBuilder().apply {method=HttpMethod.Post;headers.append("Mcp-Method","initialize");headers.append("Mcp-Name","read");headers.append("Authorization","Bearer synthetic");headers.append("Mcp-Session-Id","session");headers.append("MCP-Protocol-Version","2025-11-25")}
            b.applyMcpLegacyHeaderCompatibility(endpoint)
            assertEquals(endpoint in listOf("https://mcp.mcd.cn","https://mcp.mcd.cn/mcp-servers/mcd-mcp"),b.headers["Mcp-Method"]==null)
            assertEquals("Bearer synthetic",b.headers["Authorization"]);assertEquals("session",b.headers["Mcp-Session-Id"]);assertEquals("2025-11-25",b.headers["MCP-Protocol-Version"])
        }
        val modern=HttpRequestBuilder().apply {method=HttpMethod.Post;headers.append("Mcp-Method","tools/list");headers.append("MCP-Protocol-Version","2026-07-28")}
        modern.applyMcpLegacyHeaderCompatibility("https://mcp.mcd.cn")
        assertEquals("tools/list",modern.headers["Mcp-Method"])
    }
}
