package me.rerere.rikkahub.ui.pages.orbis

import android.content.pm.ActivityInfo
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas
import me.rerere.rikkahub.data.orbis.integration.OrbisAtlasSummaryLookupResult
import me.rerere.rikkahub.ui.theme.LocalImmersiveFullscreen
import me.rerere.rikkahub.ui.theme.LocalStatusBarAppearanceOverride
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * Real Android 35 Activity orientation test (no orientationControllerOverride):
 * verifies #rotate rotates the real Activity/WebView to landscape without Activity or WebView recreation,
 * preserves summary state without duplicate fetches, and restores pre-roaming orientation upon leaving roaming.
 */
class OrbisSpectrumOrientationDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<SpectrumOrientationFixtureActivity>()

    @Test fun realActivityLandscapeRotationPreservesWebViewAndRestoresOriginalOrientationOnExit() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))

        val initialActivity = compose.activity
        val originalOrientation = runOnMainSync { initialActivity.requestedOrientation }

        val stamp = "2026-12-15T10:20:00Z"
        val id0 = "1".repeat(64)
        val id1 = "2".repeat(64)
        val snap = Atlas.Snapshot(
            stars = listOf(Atlas.Star(id0, "情感", stamp), Atlas.Star(id1, "学习", stamp)),
            edges = listOf(Atlas.Edge(0, 1)),
            generatedAt = stamp,
            truncated = false,
        )
        val showSpectrum = mutableStateOf(true)
        val statusBarOverride = mutableStateOf<Boolean?>(true) // simulate Light Theme host before entering dark Spectrum
        val immersiveFullscreen = mutableStateOf(false)
        val closed = AtomicBoolean(false)
        val requestedIds = CopyOnWriteArrayList<String>()

        compose.setContent {
            CompositionLocalProvider(
                LocalStatusBarAppearanceOverride provides statusBarOverride,
                LocalImmersiveFullscreen provides immersiveFullscreen,
            ) {
                if (showSpectrum.value) {
                    OrbisSpectrumView(
                        snapshot = snap,
                        authorized = { true },
                        summaryAuthorized = { true },
                        summaryEnabled = true,
                        loadSummary = { starId ->
                            requestedIds += starId
                            OrbisAtlasSummaryLookupResult.Loaded("旋转后仍在眼前的一句话…")
                        },
                        close = {
                            closed.set(true)
                            showSpectrum.value = false
                        },
                    )
                }
            }
        }

        var webView: WebView? = null
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            compose.waitForIdle()
            compose.runOnUiThread { webView = findWebView(compose.activity.window.decorView) }
            val w = webView
            if (w != null &&
                evalJsSync(w, "document.readyState==='complete' && typeof window.orbisAtlas==='function' && typeof window.orbisLine==='function'") == "true"
            ) {
                if (runOnUiSync(w) { w.url } == SPECTRUM_URL) break
            }
            Thread.sleep(200)
        }
        val web = requireNotNull(webView) { "Spectrum WebView did not initialize" }
        compose.waitForIdle()
        Thread.sleep(600)

        // Spy on orbisLine / orbisLineState & load star 0 summary before rotating
        assertEquals(
            "\"ok\"",
            evalJsSync(
                web,
                """(function(){
                    window.__rotObs = { states: [], lines: [] };
                    const origState = window.orbisLineState;
                    window.orbisLineState = function(v){ window.__rotObs.states.push(v); return origState(v); };
                    const origLine = window.orbisLine;
                    window.orbisLine = function(n, s){ window.__rotObs.lines.push([n, s]); return origLine(n, s); };
                    return "ok";
                })()""",
            ),
        )
        evalJsSync(web, "window.prompt('spectrum.line', '0:1')")
        waitUntil(5_000) { evalJsSync(web, "window.__rotObs.lines.length") == "1" }
        assertEquals("[1,\"旋转后仍在眼前的一句话…\"]", evalJsSync(web, "window.__rotObs.lines[0]"))
        assertEquals(listOf(id0), requestedIds.toList())
        assertEquals("Dark Spectrum must request light status icons (lightStatusBars=false)", false, statusBarOverride.value)
        assertTrue("Spectrum must mark immersive fullscreen active", immersiveFullscreen.value)
        assertEquals("\"↑ 点击这里退出漫游\"", evalJsSync(web, "document.querySelector('#orbisExitHint')?.textContent"))
        assertEquals("\"button\"", evalJsSync(web, "document.querySelector('header .wordmark')?.getAttribute('role')"))

        // Click real #rotate button in spectrum.html -> real Activity enters SENSOR_LANDSCAPE
        assertEquals("false", evalJsSync(web, "document.querySelector('#rotate')?.hidden"))
        evalJsSync(web, "document.querySelector('#rotate').click()")
        waitUntil(10_000) {
            runOnMainSync { compose.activity.requestedOrientation } == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE &&
                evalJsSync(web, "window.innerWidth > window.innerHeight") == "true"
        }
        compose.waitForIdle()
        Thread.sleep(300)

        // Activity and WebView must NOT have been recreated; summary state must NOT re-fetch or wipe
        assertSame("Activity must not recreate on landscape rotation", initialActivity, compose.activity)
        val afterRotateWeb = runOnMainSync { findWebView(compose.activity.window.decorView) }
        assertSame("WebView must survive landscape rotation", web, afterRotateWeb)
        assertFalse(closed.get())
        assertEquals(listOf(id0), requestedIds.toList())
        assertEquals("0", evalJsSync(web, "window.__rotObs.states.length"))
        assertEquals(false, statusBarOverride.value)

        // Click top-left ORBIS wordmark from landscape -> exits roaming, restores orientation, status bar & immersive flag
        evalJsSync(web, "document.querySelector('header .wordmark').click()")
        waitUntil(5_000) { closed.get() && !showSpectrum.value }
        compose.waitForIdle()
        assertFalse("Immersive fullscreen must restore on exit", immersiveFullscreen.value)
        assertEquals(true, statusBarOverride.value)
        assertEquals(originalOrientation, runOnMainSync { compose.activity.requestedOrientation })
        waitUntil(10_000) {
            runOnMainSync { compose.activity.window.decorView.let { it.width < it.height } }
        }
        assertSame(initialActivity, compose.activity)
    }

    private fun findWebView(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findWebView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun <T> runOnMainSync(block: () -> T): T {
        val ref = AtomicReference<T>()
        compose.runOnUiThread { ref.set(block()) }
        return ref.get()
    }

    private fun <T> runOnUiSync(view: View, block: () -> T): T {
        val ref = AtomicReference<T>()
        val latch = CountDownLatch(1)
        view.post {
            ref.set(block())
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        return ref.get()
    }

    private fun evalJsSync(webView: WebView, script: String): String? {
        val ref = AtomicReference<String?>()
        val latch = CountDownLatch(1)
        webView.post {
            webView.evaluateJavascript(script) { value ->
                ref.set(value)
                latch.countDown()
            }
        }
        assertTrue("JS timed out: $script", latch.await(5, TimeUnit.SECONDS))
        return ref.get()
    }

    private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (predicate()) return
            Thread.sleep(150)
        }
        assertTrue("Condition timed out after ${timeoutMs}ms", predicate())
    }
}
