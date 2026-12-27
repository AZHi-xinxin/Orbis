package me.rerere.rikkahub.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

class ProxyConfigTest {
    @Test
    fun `parses http proxy URL`() {
        val proxy = "http://127.0.0.1:7890".toProxyOrNull()!!
        val address = proxy.address() as InetSocketAddress

        assertEquals(Proxy.Type.HTTP, proxy.type())
        assertEquals("127.0.0.1", address.hostString)
        assertEquals(7890, address.port)
    }

    @Test
    fun `parses socks proxy URL`() {
        val proxy = "socks5://localhost:1080".toProxyOrNull()!!

        assertEquals(Proxy.Type.SOCKS, proxy.type())
    }

    @Test
    fun `maps https proxy URL to http proxy type`() {
        val proxy = "https://localhost:8443".toProxyOrNull()!!

        assertEquals(Proxy.Type.HTTP, proxy.type())
    }

    @Test
    fun `defaults host and port input to http proxy`() {
        val proxy = "localhost:8080".toProxyOrNull()!!

        assertEquals(Proxy.Type.HTTP, proxy.type())
    }

    @Test
    fun `rejects invalid proxy URL`() {
        assertNull("ftp://localhost:21".toProxyOrNull())
        assertNull("socks://localhost:1080".toProxyOrNull())
        assertNull("http://localhost".toProxyOrNull())
        assertNull("http://user:password@localhost:8080".toProxyOrNull())
        assertNull("http://localhost:8080/path".toProxyOrNull())
    }

    @Test
    fun `loopback hosts always bypass proxy while external hosts keep delegate`() {
        assertTrue(isLoopbackProxyBypassHost("127.0.0.1"))
        assertTrue(isLoopbackProxyBypassHost("127.0.1.1"))
        assertTrue(isLoopbackProxyBypassHost("localhost"))
        assertTrue(isLoopbackProxyBypassHost("LOCALHOST."))
        assertTrue(isLoopbackProxyBypassHost("::1"))
        assertTrue(isLoopbackProxyBypassHost("[::1]"))
        assertFalse(isLoopbackProxyBypassHost("127.0.0.256"))
        assertFalse(isLoopbackProxyBypassHost("192.168.1.1"))
        assertFalse(isLoopbackProxyBypassHost("api.example.com"))

        val vpnProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", 7890))
        val delegate = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(vpnProxy)
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
        }
        val selector = LoopbackBypassProxySelector(delegate)
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("http://127.0.0.1:18794/mcp")))
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("http://localhost:18796/v1/chat/completions")))
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("http://[::1]:18794/mcp")))
        assertEquals(listOf(vpnProxy), selector.select(URI("https://api.example.com/v1")))
    }
}
