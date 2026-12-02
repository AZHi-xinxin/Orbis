package me.rerere.rikkahub.data.ai.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.serialization.json.Json

class McpConnectionKeyTest {
    private val base = McpServerConfig.StreamableHTTPServer(
        commonOptions = McpCommonOptions(name = "demo"),
        url = "https://example.com/mcp",
    )

    @Test
    fun `legacy saved servers keep GET mode and explicit POST mode survives persistence`() {
        val json = Json { encodeDefaults = true }
        val legacy = Json.decodeFromString<McpServerConfig>("""{"type":"streamable_http","url":"https://example.com/mcp","commonOptions":{"name":"legacy"}}""")
        assertFalse(legacy.commonOptions.postOnly)
        assertFalse(legacy.usesPostOnly())
        val changed = base.copy(commonOptions = base.commonOptions.copy(postOnly = true))
        val restored = json.decodeFromString<McpServerConfig>(json.encodeToString<McpServerConfig>(changed))
        assertTrue(restored.usesPostOnly())
        assertEquals(changed, restored)
    }

    @Test
    fun `POST mode changes only HTTP connection identity and preserves every other field`() {
        val changed = base.copy(commonOptions = base.commonOptions.copy(postOnly = true))
        assertNotEquals(base.connectionKey(), changed.connectionKey())
        assertEquals(base.id, changed.id)
        assertEquals(base, changed.copy(commonOptions = changed.commonOptions.copy(postOnly = false)))
        val sse = McpServerConfig.SseTransportServer(id = base.id, commonOptions = base.commonOptions, url = base.url)
        val retainedFlag = sse.copy(commonOptions = sse.commonOptions.copy(postOnly = true))
        assertFalse(retainedFlag.usesPostOnly())
        assertEquals(sse.connectionKey(), retainedFlag.connectionKey())
        assertEquals(base.connectionKey(), base.copy(commonOptions = base.commonOptions.copy(displayName = "显示名")).connectionKey())
    }

    @Test
    fun `tool metadata does not affect connection key`() {
        val withTools = base.copy(
            commonOptions = base.commonOptions.copy(
                tools = listOf(McpTool(name = "search", enable = false))
            )
        )

        assertEquals(base.connectionKey(), withTools.connectionKey())
    }

    @Test
    fun `url transport and headers affect connection key`() {
        assertNotEquals(base.connectionKey(), base.copy(url = "https://example.com/other").connectionKey())
        assertNotEquals(
            base.connectionKey(),
            McpServerConfig.SseTransportServer(
                id = base.id,
                commonOptions = base.commonOptions,
                url = base.url,
            ).connectionKey()
        )
        assertNotEquals(
            base.connectionKey(),
            base.copy(
                commonOptions = base.commonOptions.copy(headers = listOf("X-API-Key" to "secret"))
            ).connectionKey()
        )
    }

    @Test
    fun `oauth token affects connection key unless manual authorization header wins`() {
        val oauth = McpOAuthState(enabled = true, accessToken = "oauth-token")
        val withOAuth = base.copy(commonOptions = base.commonOptions.copy(oauth = oauth))
        assertNotEquals(base.connectionKey(), withOAuth.connectionKey())

        val manualAuth = base.copy(
            commonOptions = base.commonOptions.copy(
                headers = listOf("Authorization" to "Bearer manual"),
                oauth = oauth,
            )
        )
        val manualAuthWithoutOAuth = manualAuth.copy(
            commonOptions = manualAuth.commonOptions.copy(oauth = null)
        )
        assertEquals(manualAuthWithoutOAuth.connectionKey(), manualAuth.connectionKey())
    }
}
