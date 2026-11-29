package me.rerere.rikkahub.ui.pages.orbis.market

import android.content.Context
import android.content.ContextWrapper
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.graphics.asAndroidBitmap
import kotlin.math.roundToInt
import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.data.orbis.plugins.*
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CreationLocalLibraryDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private val owner = "local-demo"
    private val diagnosticEvents = ConcurrentLinkedQueue<String>()
    private fun trace(message: String) {
        if (diagnosticEvents.size < 200) diagnosticEvents.add("${android.os.SystemClock.elapsedRealtime()} [${Thread.currentThread().name}] $message")
    }
    private fun fixture(block: (Context, CreationLocalLibrary) -> Unit) {
        val base = compose.activity
        check(base.packageName.endsWith(".bodylab"))
        val root = File(base.cacheDir, "local-download-${UUID.randomUUID()}").canonicalFile.apply { mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getFilesDir() = root.also { trace("filesDir=${it.absolutePath}") }
            override fun getApplicationContext(): Context = this
        }
        try { block(context, CreationLocalLibrary(context, owner)) }
        finally { compose.waitForIdle(); root.deleteRecursively() }
    }
    private fun screen(context: Context) {
        compose.runOnUiThread { if (android.os.Build.VERSION.SDK_INT >= 31) compose.activity.splashScreen.setOnExitAnimationListener { it.remove() } }
        compose.setContent { CompositionLocalProvider(LocalContext provides context, LocalDarkMode provides false) {
            MarketLetterTheme { CreationDownloadsPage(owner, close = {}) }
        } }
        compose.onNodeWithText("我下载的").assertExists()
        // A resumed Activity and ready semantics do not prove the Dialog has a physical
        // first frame. Establish it before starting the existing data-load deadlines.
        capture("local-downloads-first-frame.png", compose.onNodeWithText("我下载的"))
    }
    private fun recordFailure(name: String, library: CreationLocalLibrary) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = File(instrumentation.targetContext.cacheDir, "creation-market-previews").apply { mkdirs() }
        runCatching {
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                try { File(directory, "$name-screen.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                finally { bitmap.recycle() }
            }
        }
        runCatching {
            val roots = compose.onAllNodes(isRoot(), useUnmergedTree = true)
            val text = buildString {
                appendLine("autoAdvance=${compose.mainClock.autoAdvance}")
                appendLine("events:\n${diagnosticEvents.joinToString("\n")}")
                repeat(roots.fetchSemanticsNodes().size) { index ->
                    appendLine(roots[index].printToString())
                    runCatching {
                        val bitmap = roots[index].captureToImage().asAndroidBitmap()
                        try { File(directory, "$name-root-$index.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                        finally { bitmap.recycle() }
                    }
                }
                appendLine(runCatching { CreationLocalManagement(library).installed().map { "kind=${it.installation.kind},present=${it.present},action=${it.deleteAction},canDelete=${it.canDelete},references=${it.references.size}" } }.fold({ it.toString() }, { it.stackTraceToString() }))
                Thread.getAllStackTraces().entries.sortedBy { it.key.name }.forEach { (thread, stack) ->
                    appendLine("thread=${thread.name} state=${thread.state}")
                    stack.forEach { appendLine("  $it") }
                }
            }
            File(directory, "$name-semantics.txt").writeText(text)
            android.util.Log.e("CreationLocalLibraryTest", text)
        }
    }
    private fun capture(name: String, probe: SemanticsNodeInteraction) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        compose.runOnUiThread {
            val view = compose.activity.window.decorView
            (compose.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(view.windowToken, 0)
            WindowCompat.getInsetsController(compose.activity.window, view).hide(WindowInsetsCompat.Type.ime())
            view.clearFocus()
        }
        // Actual window/inset evidence, followed by foreground-pixel agreement:
        // semantics can be ready while the Android launch splash still covers it.
        compose.waitUntil(12000) {
            var clear = false
            instrumentation.runOnMainSync {
                val view = compose.activity.window.decorView
                // The full-screen Dialog owns focus, not the underlying test Activity.
                clear = ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }; clear
        }
        // AlertDialog confirmation buttons are already visible and have no scroll parent.
        if (!probe.isDisplayed()) probe.performScrollTo()
        probe.assertIsDisplayed()
        compose.waitForIdle()
        var verified: Bitmap? = null
        compose.waitUntil(12000) {
            val expected = probe.captureToImage().asAndroidBitmap()
            val node = probe.fetchSemanticsNode()
            val bounds = node.boundsInWindow
            // Dialog window coordinates exclude its screen origin (e.g. the status bar).
            // Keep clipping from boundsInWindow, then translate using this very node's root.
            val screenOffset = node.positionOnScreen - node.positionInWindow
            val actual = instrumentation.uiAutomation.takeScreenshot()
            if (actual == null) { expected.recycle(); false } else {
                val points = mutableListOf<Pair<Int, Int>>()
                for (y in 1 until expected.height - 1 step (expected.height / 20).coerceAtLeast(1))
                    for (x in 1 until expected.width - 1 step (expected.width / 60).coerceAtLeast(1)) {
                        val color = expected.getPixel(x, y)
                        if (android.graphics.Color.alpha(color) > 200 && android.graphics.Color.red(color) + android.graphics.Color.green(color) + android.graphics.Color.blue(color) < 600) points += x to y
                    }
                val left = (bounds.left + screenOffset.x).roundToInt()
                val top = (bounds.top + screenOffset.y).roundToInt()
                val matched = points.count { (x, y) ->
                    val color = expected.getPixel(x, y)
                    (-1..1).any { dx -> (-1..1).any { dy ->
                        val sx = left + x + dx; val sy = top + y + dy
                        sx in 0 until actual.width && sy in 0 until actual.height && actual.getPixel(sx, sy).let { seen ->
                            kotlin.math.abs(android.graphics.Color.red(seen) - android.graphics.Color.red(color)) <= 8 &&
                                kotlin.math.abs(android.graphics.Color.green(seen) - android.graphics.Color.green(color)) <= 8 &&
                                kotlin.math.abs(android.graphics.Color.blue(seen) - android.graphics.Color.blue(color)) <= 8
                        }
                    } }
                }
                expected.recycle()
                val visible = points.size >= 8 && matched.toFloat() / points.size >= .95f
                if (visible) verified = actual else actual.recycle()
                visible
            }
        }
        val directory = File(instrumentation.targetContext.cacheDir, "creation-market-previews").apply { mkdirs() }
        val bitmap = checkNotNull(verified)
        try { File(directory, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }
    private fun png(): ByteArray {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        return try { bitmap.eraseColor(0xff678a75.toInt()); ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray() }
        finally { bitmap.recycle() }
    }
    private fun image(library: CreationLocalLibrary): CreationImportResult {
        val prepared = library.rememberDownloaded(library.prepareFile(png(), CreationMetadata("离线合成素材", "本机测试")))
        val importer = CreationImporter(library)
        return importer.importNew(importer.inspect(prepared))
    }
    @Test fun offlineLibraryShowsCompletedDownloadsAndDeletesOnlyChosenLocalLayers() = fixture { context, library ->
        val imported = image(library); val asset = imported.assetNames.single()
        screen(context)
        compose.waitUntil(5000) { compose.onAllNodesWithText("离线合成素材").fetchSemanticsNodes().isNotEmpty() }
        capture("local-downloads.png", compose.onNodeWithText("删除素材"))
        compose.onNodeWithText("删除素材").performScrollTo().performClick()
        capture("local-delete-confirm.png", compose.onNodeWithText("确认删除"))
        compose.onNodeWithText("确认删除").performClick()
        compose.waitUntil(5000) { library.installations().isEmpty() && compose.onAllNodesWithText("确认删除").fetchSemanticsNodes().isEmpty() }
        assertFalse(library.themes.asset(asset).exists())
        assertEquals(1, CreationLocalManagement(library).downloads().size)
        compose.onNodeWithText("下载包").performScrollTo().performClick()
        capture("local-archive-delete.png", compose.onNodeWithText("删除下载包"))
        compose.onNodeWithText("删除下载包").performScrollTo().performClick()
        capture("local-archive-delete-confirm.png", compose.onAllNodesWithText("删除下载包").onLast())
        compose.onAllNodesWithText("删除下载包").onLast().performClick()
        compose.waitUntil(5000) { CreationLocalManagement(library).downloads().isEmpty() }
        assertTrue(library.themes.snapshot().entries.isEmpty())
    }
    @Test fun referencedImageCannotBeRemovedFromLocalDownloadsUi() = fixture { context, library ->
        val asset = image(library).assetNames.single()
        library.themes.write(themeJson.encodeToString(ThemePackage(name = "正在使用的草稿", assets = listOf(asset), background = ThemeBackground(type = "image", asset = asset))))
        trace("fixture ready installations=${library.installations().size}")
        // Temporary observer of real Compose state commits, not a replacement loader.
        // It is scoped to this synthetic fixture and does not advance or pause any clock.
        val observer = Snapshot.registerApplyObserver { changed, _ ->
            changed.filterIsInstance<State<*>>().forEach { state ->
                runCatching {
                    val value = state.value
                    if (value is List<*>) trace("applied list size=${value.size} first=${value.firstOrNull()?.javaClass?.simpleName}")
                    else if (value is Boolean) trace("applied boolean=$value")
                }
            }
        }
        try {
            screen(context)
            compose.waitUntil(5000) { compose.onAllNodesWithTag("creation-local-loading").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithText("删除素材").assertExists()
            compose.onNodeWithText("删除素材").performScrollTo().assertIsNotEnabled()
            assertTrue(library.themes.asset(asset).isFile)
        } catch (failure: Throwable) {
            runCatching { recordFailure("local-reference-failed", library) }
            throw failure
        } finally { observer.dispose() }
    }
    @Test fun downloadedPluginInstallsLocallyWithoutMarketLoginAndDoesNotSelfEnable() = fixture { context, library ->
        val body = PluginManifest("offline_example", "离线示范插件", "本机测试", "纯计算", "return {result: 2};")
        library.rememberDownloaded(library.prepareFile(encodePluginPackage(body).toByteArray(), CreationMetadata("离线示范插件", "本机安装测试")))
        screen(context)
        compose.waitUntil(5000) { compose.onAllNodesWithText("查看并安装插件").fetchSemanticsNodes().isNotEmpty() }
        // Semantics may exist underneath the launch splash/enter animation. Wait for this
        // actual foreground button before the single click; never retry the write action.
        capture("local-plugin-before-open.png", compose.onNodeWithText("查看并安装插件"))
        compose.onNodeWithText("查看并安装插件").performScrollTo().performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("确认安装到 Orbis").fetchSemanticsNodes().isNotEmpty() }
        capture("local-plugin-before-install.png", compose.onNodeWithText("确认安装到 Orbis"))
        compose.onNodeWithText("确认安装到 Orbis").performScrollTo().performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithTag("creation-import-complete").fetchSemanticsNodes().isNotEmpty() }
        val installed = library.plugins.snapshot().entries.single()
        assertFalse(installed.enabled); assertNull(installed.activeVersion)
        assertEquals(body, installed.latest().body)
        assertTrue(CreationLocalManagement(library).downloads().single().completed)
        compose.onNodeWithTag("creation-import-complete").performScrollTo().assertExists()
        capture("local-plugin-installed.png", compose.onNodeWithTag("creation-import-complete"))
    }
}
