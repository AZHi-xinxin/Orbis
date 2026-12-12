package me.rerere.rikkahub.data.orbis.plugins

import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** Synthetic DNS and interceptor chains only: no external service, credentials or network I/O. */
class PluginMcpNetworkPolicyTest {
    private val hosts = setOf("api.suno.com", "studio-api-prod.suno.com", "suno.com")
    private fun policy(live: () -> Unit = {}, addresses: List<InetAddress> = listOf(InetAddress.getByName("93.184.216.34"))) =
        PluginMcpNetworkPolicy(hosts, live, Dns { addresses })

    @Test fun explicitOfficialIssuerDomainIsAllowedButOtherIssuersAreNot() {
        val policy = policy()
        policy.checkUrl("https://api.suno.com/mcp")
        policy.checkUrl("https://studio-api-prod.suno.com/api/v2/external/oauth/token/")
        policy.checkUrl("https://studio-api-prod.suno.com/api/v2/external/oauth/authorize/?state=synthetic")
        for (url in listOf("https://attacker.example/token", "https://api.suno.com.evil.example/mcp", "https://x.api.suno.com/mcp"))
            assertThrows(IOException::class.java) { policy.checkUrl(url) }
    }

    @Test fun urlConstraintsCoverCredentialsSchemesPortsAndFragments() {
        val policy = policy()
        for (url in listOf("http://api.suno.com/mcp", "https://api.suno.com:8443/mcp", "https://user:secret@api.suno.com/mcp",
            "https://api.suno.com/mcp#unexpected", "https://127.0.0.1/mcp"))
            assertThrows(IOException::class.java) { policy.checkUrl(url) }
    }

    @Test fun everyDnsAnswerMustBePublicAndTheActualHostDeclared() {
        for (address in listOf("127.0.0.1", "10.0.0.1", "169.254.169.254", "100.64.0.1", "192.168.1.1", "::1", "fc00::1")) {
            val client = policy(addresses = listOf(InetAddress.getByName("93.184.216.34"), InetAddress.getByName(address))).client()
            assertThrows(java.net.UnknownHostException::class.java) { client.dns.lookup("api.suno.com") }
        }
        val client = policy().client()
        assertEquals("93.184.216.34", client.dns.lookup("api.suno.com").single().hostAddress)
        assertThrows(java.net.UnknownHostException::class.java) { client.dns.lookup("undeclared.example") }
    }

    @Test fun noRedirectRetryCookieOrProxyEscapeIsEnabled() {
        val client = policy().client()
        assertFalse(client.followRedirects); assertFalse(client.followSslRedirects); assertFalse(client.retryOnConnectionFailure)
        assertEquals(Proxy.NO_PROXY, client.proxy)
        assertSame(CookieJar.NO_COOKIES, client.cookieJar)
        assertSame(Authenticator.NONE, client.authenticator)
        assertSame(Authenticator.NONE, client.proxyAuthenticator)
    }

    @Test fun revokedScopeCannotReachHttpEvenThroughPreviouslyCreatedClient() {
        var enabled = true
        val client = policy({ if (!enabled) throw IOException("revoked") }).client()
        val chain = Chain("https://api.suno.com/mcp")
        enabled = false
        assertThrows(IOException::class.java) { client.interceptors.single().intercept(chain) }
        assertThrows(IOException::class.java) { client.networkInterceptors.single().intercept(chain) }
        assertThrows(IOException::class.java) { client.dns.lookup("api.suno.com") }
        assertEquals(0, chain.proceeds)
    }

    @Test fun undeclaredDiscoveryEndpointIsRejectedBeforeItsRequest() {
        val client = policy().client()
        val chain = Chain("https://attacker.example/.well-known/oauth-authorization-server")
        assertThrows(IOException::class.java) { client.interceptors.single().intercept(chain) }
        assertEquals(0, chain.proceeds)
    }

    @Test fun revocationDuringRequestRejectsLateResponse() {
        var enabled = true
        val client = policy({ if (!enabled) throw IOException("revoked") }).client()
        val chain = Chain("https://api.suno.com/mcp") { enabled = false }
        assertThrows(IOException::class.java) { client.interceptors.single().intercept(chain) }
        assertEquals(1, chain.proceeds)
    }

    private class Chain(url: String, private val onProceed: () -> Unit = {}) : Interceptor.Chain by unsupportedChain() {
        private val request = Request.Builder().url(url).build()
        var proceeds = 0
        override fun request() = request
        override fun proceed(request: Request): Response { proceeds++; onProceed(); return Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(200).message("synthetic").body("ok".toResponseBody()).build() }
        override fun connection(): Connection? = null
        override fun call(): Call = OkHttpClient().newCall(request)
        override fun connectTimeoutMillis() = 1000
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis() = 1000
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis() = 1000
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }
}

private fun unsupportedChain(): Interceptor.Chain = java.lang.reflect.Proxy.newProxyInstance(
    Interceptor.Chain::class.java.classLoader, arrayOf(Interceptor.Chain::class.java),
) { _, method, _ -> error("Synthetic test does not use ${method.name}") } as Interceptor.Chain
