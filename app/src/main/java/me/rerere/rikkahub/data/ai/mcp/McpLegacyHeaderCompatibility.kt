package me.rerere.rikkahub.data.ai.mcp

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.HttpMethod
import java.net.URI

/** McDonald's accepts the negotiated legacy lifecycle, but rejects the newer method
 * header on that lifecycle. Keep auth, session and negotiated version untouched.
 * This is a wire adaptation, never a retry of a business tool call. */
internal fun HttpRequestBuilder.applyMcpLegacyHeaderCompatibility(endpoint: String) {
    val uri = runCatching { URI(endpoint) }.getOrNull() ?: return
    if (uri.scheme != "https" || !uri.host.equals("mcp.mcd.cn", ignoreCase = true) ||
        uri.port !in setOf(-1, 443) || uri.userInfo != null || method != HttpMethod.Post) return
    val version = headers["MCP-Protocol-Version"]
    if (version != null && version >= "2026-07-28") return
    headers.remove("Mcp-Method")
    headers.remove("Mcp-Name")
}
