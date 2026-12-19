package me.rerere.rikkahub.ui.pages.orbis

import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.runtime.mutableStateOf
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas
import me.rerere.rikkahub.data.orbis.OrbisSpectrumOrientationController
import me.rerere.rikkahub.data.orbis.integration.AndroidOrbisAtlasSummaryPersistence
import me.rerere.rikkahub.data.orbis.integration.OrbisAtlasSummaryBinding
import me.rerere.rikkahub.data.orbis.integration.OrbisAtlasSummaryLookupResult
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * Isolated Android 35 (.bodylab) device verification for:
 * 1) Real AndroidKeyStore AES-256-GCM AAD binding & erasure in AndroidOrbisAtlasSummaryPersistence;
 * 2) RouteActivity manifest configChanges protection against Activity recreation on rotation;
 * 3) Real Android WebView loading file:///android_asset/orbis/atlas/spectrum.html inside OrbisSpectrumView
 *    (default OFF, opt-in line lookup via onJsPrompt, spectrum.orientation landscape/portrait/auto/invalid/auth-gate
 *    + exit restore preserving star/summary/auth, rapid switch cancellation, missing summary null,
 *    and auth-invalid downgrade without closing Spectrum).
 */
class OrbisSpectrumSummaryDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun routeActivityHandlesOrientationConfigChangesWithoutRecreation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))
        val info = context.packageManager.getActivityInfo(ComponentName(context, RouteActivity::class.java), 0)
        val required = ActivityInfo.CONFIG_ORIENTATION or
            ActivityInfo.CONFIG_SCREEN_SIZE or
            ActivityInfo.CONFIG_SCREEN_LAYOUT or
            ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE
        assertEquals(required, info.configChanges and required)
    }

    @Test fun androidKeyStoreSummaryPersistenceBindsGrantAadAndWipesCleanly() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))
        val persistence = AndroidOrbisAtlasSummaryPersistence(context)
        persistence.clear()
        assertFalse(persistence.hasStored())

        val proof = "0123456789abcdef".repeat(4)
        val grantA = OrbisAtlasSummaryBinding("https://st.example.test", "a".repeat(32), "orb_atlas_" + "A".repeat(43), 1L)
        val grantWrongToken = OrbisAtlasSummaryBinding("https://st.example.test", "a".repeat(32), "orb_atlas_" + "B".repeat(43), 1L)
        val grantWrongDevice = OrbisAtlasSummaryBinding("https://st.example.test", "b".repeat(32), "orb_atlas_" + "A".repeat(43), 1L)
        val grantWrongRoot = OrbisAtlasSummaryBinding("https://other.example.test", "a".repeat(32), "orb_atlas_" + "A".repeat(43), 1L)

        persistence.write(grantA.aad(), proof)
        assertTrue(persistence.hasStored())
        assertEquals(proof, persistence.read(grantA.aad()))

        // Mismatched token, deviceId, or gateway root MUST fail AES-GCM authentication!
        assertTrue(runCatching { persistence.read(grantWrongToken.aad()) }.isFailure)
        assertTrue(runCatching { persistence.read(grantWrongDevice.aad()) }.isFailure)
        assertTrue(runCatching { persistence.read(grantWrongRoot.aad()) }.isFailure)

        persistence.clear()
        assertFalse(persistence.hasStored())
        assertNull(persistence.read(grantA.aad()))
    }

    @Test fun spectrumWebViewRealAssetPromptBridgeAndStateLifecycle() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))

        val stamp = "2026-12-15T10:20:00Z"
        val id0 = "1".repeat(64)
        val id1 = "2".repeat(64)
        val id2 = "3".repeat(64)
        val snap = Atlas.Snapshot(
            stars = listOf(
                Atlas.Star(id0, "情感", stamp),
                Atlas.Star(id1, "学习", stamp),
                Atlas.Star(id2, "规划", stamp),
            ),
            edges = listOf(Atlas.Edge(0, 1)),
            generatedAt = stamp,
            truncated = false,
        )

        val showSpectrum = mutableStateOf(true)
        val authorizedState = mutableStateOf(true)
        val summaryEnabled = mutableStateOf(false)
        val closed = AtomicBoolean(false)
        val requestedIds = CopyOnWriteArrayList<String>()
        val notices = CopyOnWriteArrayList<String>()
        val hostOrientation = AtomicInteger(ActivityInfo.SCREEN_ORIENTATION_USER)
        val orientationWrites = CopyOnWriteArrayList<Int>()
        val orientationController = OrbisSpectrumOrientationController(
            canApply = { true },
            readOrientation = { hostOrientation.get() },
            writeOrientation = { next ->
                orientationWrites += next
                hostOrientation.set(next)
                true
            },
        )
        val slowGate = AtomicReference<CompletableDeferred<OrbisAtlasSummaryLookupResult>?>(null)
        val nextResponse = AtomicReference<OrbisAtlasSummaryLookupResult>(
            OrbisAtlasSummaryLookupResult.Loaded("那年初雪，让陌生的小城有了家的温度。")
        )

        compose.setContent {
            if (showSpectrum.value) {
                OrbisSpectrumView(
                    snapshot = snap,
                    authorized = { authorizedState.value },
                    summaryAuthorized = { summaryEnabled.value },
                    summaryEnabled = summaryEnabled.value,
                    loadSummary = { starId ->
                        requestedIds += starId
                        val gate = slowGate.getAndSet(null)
                        if (gate != null) gate.await() else nextResponse.get()
                    },
                    onSummaryNotice = { notices += it },
                    orientationControllerOverride = orientationController,
                    close = { closed.set(true) },
                )
            }
        }

        // Wait for Compose LaunchedEffect -> AndroidView -> real WebView loading spectrum.html
        var webView: WebView? = null
        var ready = false
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            compose.waitForIdle()
            compose.runOnUiThread {
                webView = findWebView(compose.activity.window.decorView)
            }
            val w = webView
            if (w != null &&
                evalJsSync(w, "document.readyState==='complete' && typeof window.orbisAtlas==='function' && typeof window.orbisLine==='function' && typeof window.orbisLineState==='function'") == "true"
            ) {
                val url = runOnUiSync(w) { w.url }
                if (url == SPECTRUM_URL) {
                    ready = true
                    break
                }
            }
            Thread.sleep(200)
        }
        val web = requireNotNull(webView) { "Spectrum WebView did not initialize in time (closed=${closed.get()})" }
        assertTrue("Spectrum page did not reach ready state (url=${runOnUiSync(web) { web.url }}, closed=${closed.get()})", ready)
        assertFalse(closed.get())
        // Allow onPageFinished -> deliverAtlas -> attachSnapshot to settle before attaching spies.
        compose.waitForIdle()
        Thread.sleep(600)

        // Install JS observer spies around window.orbisLine & window.orbisLineState without breaking real page handlers
        assertEquals(
            "\"ok\"",
            evalJsSync(
                web,
                """(function(){
                    window.__obs = { states: [], lines: [] };
                    const origState = window.orbisLineState;
                    window.orbisLineState = function(v){ window.__obs.states.push(v); return origState(v); };
                    const origLine = window.orbisLine;
                    window.orbisLine = function(n, s){ window.__obs.lines.push([n, s]); return origLine(n, s); };
                    return "ok";
                })()""",
            ),
        )

        // 1. Default OFF: prompt must return null without calling native loadSummary
        evalJsSync(web, "window.prompt('spectrum.line', '0:1')")
        waitUntil(5_000, { "step1 obs=${evalJsSync(web, "JSON.stringify(window.__obs)")} closed=${closed.get()}" }) {
            evalJsSync(web, "window.__obs.lines.length") == "1"
        }
        assertEquals("[1,null]", evalJsSync(web, "window.__obs.lines[0]"))
        assertTrue(requestedIds.isEmpty())

        // 2. Enable summary -> page receives orbisLineState(true) -> star 0 receives real line
        compose.runOnIdle { summaryEnabled.value = true }
        compose.waitForIdle()
        waitUntil(5_000, {
            "step2 obs=${evalJsSync(web, "JSON.stringify(window.__obs)")} origin=${evalJsSync(web, "document.querySelector('#origin')?.textContent")} closed=${closed.get()}"
        }) {
            evalJsSync(web, "window.__obs.states.includes(true)") == "true"
        }
        evalJsSync(web, "window.prompt('spectrum.line', '0:2')")
        waitUntil(5_000, { "step2-line obs=${evalJsSync(web, "JSON.stringify(window.__obs)")}" }) {
            evalJsSync(web, "window.__obs.lines.length") == "2"
        }
        assertEquals("[2,\"那年初雪，让陌生的小城有了家的温度。\"]", evalJsSync(web, "window.__obs.lines[1]"))
        assertEquals(listOf(id0), requestedIds.toList())

        // 3. Rapid star switch: star 0 delayed, star 1 returns null (missing summary) -> star 0 dropped, star 1 delivered null
        val gate = CompletableDeferred<OrbisAtlasSummaryLookupResult>()
        slowGate.set(gate)
        nextResponse.set(OrbisAtlasSummaryLookupResult.Loaded(null))
        evalJsSync(web, "window.prompt('spectrum.line', '0:3')")
        waitUntil(5_000, { "step3-req requestedIds=$requestedIds" }) { requestedIds.size >= 2 }
        evalJsSync(web, "window.prompt('spectrum.line', '1:4')")
        waitUntil(5_000, { "step3-line obs=${evalJsSync(web, "JSON.stringify(window.__obs)")}" }) {
            evalJsSync(web, "window.__obs.lines.length") == "3"
        }
        gate.complete(OrbisAtlasSummaryLookupResult.Loaded("迟到的旧星摘要"))
        Thread.sleep(250)
        assertEquals("3", evalJsSync(web, "window.__obs.lines.length"))
        assertEquals("[4,null]", evalJsSync(web, "window.__obs.lines[2]"))

        // 4. Orientation prompt bridge + real #rotate / #followScreen DOM buttons:
        //    landscape/portrait/auto confirm("ok"), invalid/unauthorized cancel,
        //    leaving roaming restores original pre-roaming orientation while keeping star/summary intact while active.
        assertEquals("false", evalJsSync(web, "document.querySelector('#rotate')?.hidden"))
        assertEquals("false", evalJsSync(web, "document.querySelector('#followScreen')?.hidden"))
        assertEquals("\"ok\"", evalJsSync(web, "window.prompt('spectrum.orientation', 'landscape')"))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, hostOrientation.get())
        assertEquals("\"ok\"", evalJsSync(web, "window.prompt('spectrum.orientation', 'portrait')"))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, hostOrientation.get())
        assertEquals("\"ok\"", evalJsSync(web, "window.prompt('spectrum.orientation', 'auto')"))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, hostOrientation.get())
        assertEquals("null", evalJsSync(web, "window.prompt('spectrum.orientation', 'LANDSCAPE')"))
        assertEquals("null", evalJsSync(web, "window.prompt('spectrum.orientation', 'sensor')"))
        assertEquals("null", evalJsSync(web, "window.prompt('spectrum.unknown', 'landscape')"))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, hostOrientation.get())

        // Trigger real #rotate button in portrait viewport -> requests landscape, then #followScreen -> restores auto
        evalJsSync(web, "document.querySelector('#rotate').click()")
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, hostOrientation.get())
        evalJsSync(web, "document.querySelector('#followScreen').click()")
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, hostOrientation.get())

        // Switch back to landscape, verify summary lookup still works in landscape
        assertEquals("\"ok\"", evalJsSync(web, "window.prompt('spectrum.orientation', 'landscape')"))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, hostOrientation.get())

        // Unauthorized session must reject spectrum.orientation with null without mutating host orientation
        compose.runOnIdle { authorizedState.value = false }
        compose.waitForIdle()
        assertEquals("null", evalJsSync(web, "window.prompt('spectrum.orientation', 'portrait')"))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, hostOrientation.get())
        compose.runOnIdle { authorizedState.value = true }
        compose.waitForIdle()

        // 5. Old ST 404/405 AuthInvalid -> delivers null, sends orbisLineState(false), surfaces notice, keeps Spectrum open
        nextResponse.set(OrbisAtlasSummaryLookupResult.AuthInvalid("unsupported", "当前 ST 版本暂未提供一句话摘要，请先更新 ST。"))
        evalJsSync(web, "window.prompt('spectrum.line', '2:5')")
        waitUntil(5_000, { "step5 obs=${evalJsSync(web, "JSON.stringify(window.__obs)")} notices=$notices" }) {
            notices.isNotEmpty() && evalJsSync(web, "window.__obs.lines.length") == "4"
        }
        assertEquals("[5,null]", evalJsSync(web, "window.__obs.lines[3]"))
        assertEquals("false", evalJsSync(web, "window.__obs.states[window.__obs.states.length - 1]"))
        assertEquals(listOf("当前 ST 版本暂未提供一句话摘要，请先更新 ST。"), notices.toList())
        assertFalse("Spectrum must remain open on summary unsupported/auth failure", closed.get())

        // 6. Leaving roaming from landscape restores pre-roaming host orientation automatically
        compose.runOnIdle { showSpectrum.value = false }
        compose.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, hostOrientation.get())
        assertEquals(
            listOf(
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
                ActivityInfo.SCREEN_ORIENTATION_USER,
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
                ActivityInfo.SCREEN_ORIENTATION_USER,
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
                ActivityInfo.SCREEN_ORIENTATION_USER,
            ),
            orientationWrites.toList(),
        )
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

    private fun waitUntil(timeoutMs: Long, describe: () -> String = { "" }, predicate: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (predicate()) return
            Thread.sleep(100)
        }
        assertTrue("Condition timed out after ${timeoutMs}ms: ${describe()}", predicate())
    }
}
