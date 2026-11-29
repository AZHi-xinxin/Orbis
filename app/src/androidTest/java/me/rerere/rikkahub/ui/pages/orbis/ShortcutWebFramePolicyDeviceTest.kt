package me.rerere.rikkahub.ui.pages.orbis

import android.app.Application
import android.os.Build
import androidx.compose.material3.MaterialTheme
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
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Diagnose frame restrictions with the production interactive view and loopback pages. */
@RunWith(AndroidJUnit4::class)
class ShortcutWebFramePolicyDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private val session = ShortcutWebSession()
    private lateinit var server: FramePages

    @Before fun setup() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst is IsolatedGenerationLoopRunner)
        check(inst.targetContext.applicationContext.javaClass == Application::class.java)
        check(Build.FINGERPRINT.contains("generic", true) || Build.MODEL.contains("sdk", true))
        assertTrue(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
        server = FramePages()
    }
    @After fun cleanup() {
        compose.runOnIdle { session.destroy() }
        server.close()
    }
    private fun show(path: String) {
        compose.setContent { MaterialTheme {
            OrbisShortcutWebView("synthetic-csp-frame-check", server.url + path, true, session) {
                fail("No navigation outside the fixture expected")
            }
        } }
        compose.waitUntil(15_000) { session.view != null }
    }
    private fun awaitScript(script: String, expected: String) {
        val result = AtomicReference("")
        compose.waitUntil(15_000) {
            compose.runOnIdle { session.view!!.evaluateJavascript(script) { result.set(it) } }
            result.get() == expected
        }
    }
    @Test fun directTopLevelPageRendersAndRunsSelfHostedScriptWithFrameDenyHeaders() {
        show("/locked")
        awaitScript("document.body.innerText.includes('SYNTHETIC_LOCKED_DOCUMENT') && document.body.dataset.booted === 'yes' && window.top === window.self", "true")
        compose.runOnIdle {
            assertTrue(session.view!!.width > 0 && session.view!!.height > 0)
            assertNull(session.error)
        }
    }
    @Test fun samePageIsBlockedWhenActuallyNestedInsideIframe() {
        show("/parent-locked")
        awaitScript("document.body.dataset.frameReady === '1'", "true")
        awaitScript("(function(){try{return document.querySelector('iframe').contentDocument === null}catch(e){return true}})()", "true")
        assertNull(session.error)
    }
    @Test fun iframeWithoutDenyHeadersLoadsAsTheControl() {
        show("/parent-open")
        awaitScript("document.body.dataset.frameReady === '1'", "true")
        awaitScript("(function(){try{return document.querySelector('iframe').contentDocument.body.innerText.includes('SYNTHETIC_LOCKED_DOCUMENT')}catch(e){return false}})()", "true")
        assertNull(session.error)
    }

    private class FramePages : Closeable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${socket.localPort}"
        private val worker = thread(isDaemon = true, name = "synthetic-csp-pages") {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: java.net.SocketException) { break }
                client.use {
                    it.soTimeout = 5000
                    val reader = it.getInputStream().bufferedReader()
                    val first = reader.readLine() ?: return@use
                    val path = first.split(' ')[1]
                    while (!reader.readLine().isNullOrEmpty()) { }
                    val body = when (path) {
                        "/boot.js" -> "document.body.dataset.booted='yes';"
                        "/parent-locked", "/parent-open" -> "<html><body>PARENT<iframe src='/${if (path.endsWith("locked")) "locked" else "open"}' onload=\"document.body.dataset.frameReady='1'\"></iframe></body></html>"
                        else -> "<html><body><p>SYNTHETIC_LOCKED_DOCUMENT</p><script src='/boot.js'></script></body></html>"
                    }
                    val restrictions = if (path == "/locked") "X-Frame-Options: DENY\r\nContent-Security-Policy: default-src 'self'; script-src 'self'; frame-ancestors 'none'; form-action 'self'; object-src 'none'\r\n" else ""
                    val type = if (path == "/boot.js") "application/javascript" else "text/html"
                    val response = "HTTP/1.1 200 OK\r\nContent-Type: $type; charset=utf-8\r\n${restrictions}Content-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                    runCatching { it.getOutputStream().write(response.toByteArray()) }
                }
            }
        }
        override fun close() { socket.close(); worker.join(6000); check(!worker.isAlive) }
    }
}
