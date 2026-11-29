package me.rerere.rikkahub.ui.pages.orbis

import android.app.Application
import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewFeature
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Real WebView navigation to two loopback origins; no external sites or user profiles. */
@RunWith(AndroidJUnit4::class)
class ShortcutWebNavigationDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private val session = ShortcutWebSession()
    private val servers = mutableListOf<PageServer>()
    private val opened = mutableListOf<String>()

    @Before fun setup() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst is IsolatedGenerationLoopRunner)
        check(inst.targetContext.applicationContext.javaClass == Application::class.java)
        check(Build.FINGERPRINT.contains("generic", true) || Build.MODEL.contains("sdk", true))
        assertTrue("Test requires isolated WebView profiles", WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
    }
    @After fun cleanup() {
        compose.runOnIdle { session.destroy() }
        servers.forEach { it.close() }
    }
    private fun page(): PageServer = PageServer().also { servers += it }
    private fun show(url: String) {
        compose.setContent { MaterialTheme {
            OrbisShortcutWebView("synthetic-navigation-274", url, true, session) { opened += it }
        } }
        compose.waitUntil(15_000) { session.view != null }
    }
    @Test fun automaticCrossOriginRedirectExplainsTheBlockAndOffersReadOnlyNavigation() {
        val target = page()
        val origin = page().apply { redirect = target.url + "/destination" }
        show(origin.url + "/redirect")
        compose.waitUntil(15_000) { session.blockedUrl != null }
        assertEquals(target.url + "/destination", session.blockedUrl)
        assertTrue(session.error!!.contains("另一个站点"))
        assertEquals(0, target.requests.get())
        assertTrue(opened.isEmpty())
        compose.onNodeWithText("以只读方式打开目标网页").performClick()
        compose.runOnIdle { assertEquals(listOf(target.url + "/destination"), opened) }
        assertEquals("The old interactive view must not follow the target", 0, target.requests.get())
    }
    @Test fun sameOriginRedirectStillRendersTheDocument() {
        val origin = page().apply { redirect = url + "/destination" }
        show(origin.url + "/redirect")
        val text = java.util.concurrent.atomic.AtomicReference("")
        compose.waitUntil(15_000) {
            compose.runOnIdle { session.view!!.evaluateJavascript("document.body.innerText") { text.set(it) } }
            text.get().contains("Synthetic destination")
        }
        assertNull(session.error)
        assertTrue(opened.isEmpty())
    }
    @Test fun unsupportedTopLevelSchemeShowsAnExplanationWithoutAnOpenButton() {
        val origin = page()
        show(origin.url + "/destination")
        compose.waitUntil(15_000) { origin.requests.get() > 0 }
        compose.runOnIdle { session.view!!.evaluateJavascript("location.href='intent://synthetic.invalid/#Intent;scheme=test;end'", null) }
        compose.waitUntil(15_000) { session.error != null }
        assertNull(session.blockedUrl)
        assertTrue(opened.isEmpty())
    }
    private class PageServer : Closeable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${server.localPort}"
        val requests = AtomicInteger()
        @Volatile var redirect: String? = null
        private val worker = thread(isDaemon = true, name = "synthetic-web-page") {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: java.net.SocketException) { break }
                socket.use {
                    it.soTimeout = 5000
                    val reader = it.getInputStream().bufferedReader()
                    val line = reader.readLine() ?: return@use
                    while (!reader.readLine().isNullOrEmpty()) { }
                    requests.incrementAndGet()
                    val response = if (line.startsWith("GET /redirect "))
                        "HTTP/1.1 302 Found\r\nLocation: $redirect\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    else {
                        val body = "<html><body>Synthetic destination</body></html>"
                        "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    }
                    runCatching { it.getOutputStream().write(response.toByteArray()) }
                }
            }
        }
        override fun close() { server.close(); worker.join(6000); check(!worker.isAlive) }
    }
}
