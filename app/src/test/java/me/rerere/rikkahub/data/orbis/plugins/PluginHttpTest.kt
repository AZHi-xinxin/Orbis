package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class PluginHttpTest {
    @Test fun supportsAuthenticatedPatchWithoutLoggingOrChangingDestination() {
        val url="https://example.com/item".toHttpUrl()
        val r=pluginHttpRequest(url,buildJsonObject {
            put("method","PATCH");put("body","{}")
            put("headers",buildJsonObject {put("Authorization","Bearer synthetic");put("Content-Type","application/json")})
        })
        assertEquals(url,r.url);assertEquals("PATCH",r.method)
        assertEquals("Bearer synthetic",r.header("Authorization"));assertEquals(2L,r.body!!.contentLength())
    }
    @Test fun disallowsRoutingOverridesAndAllowsPluginSuppliedCookie() {
        val url="https://example.com/".toHttpUrl()
        for(key in listOf("Host","TRANSFER-ENCODING","Proxy-Authorization")) {
            assertThrows(IllegalArgumentException::class.java) {pluginHttpRequest(url,buildJsonObject {put("headers",buildJsonObject {put(key,"value")})})}
        }
        assertThrows(IllegalArgumentException::class.java) {pluginHttpRequest(url,buildJsonObject {put("method","CONNECT")})}
        assertEquals("session=synthetic",pluginHttpRequest(url,buildJsonObject {put("headers",buildJsonObject {put("Cookie","session=synthetic")})}).header("Cookie"))
    }
}
