package me.rerere.rikkahub.ui.pages.orbis.market

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.material3.Text
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import androidx.test.platform.app.InstrumentationRegistry

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CreationMarketDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private val owner = "11111111-1111-4111-8111-111111111111"
    private val work = "33333333-3333-4333-8333-333333333333"
    private class Fake(val work: String) : CreationMarketApi {
        override val account = "22222222-2222-4222-8222-222222222222"
        val reads = mutableListOf<String>(); val selections = mutableListOf<Set<String>>()
        var empty = false
        var sheet: File? = null
        private fun item(id: String) = buildJsonObject {
            put("id", id); put("name", "合成素材 $id"); put("kind", "image"); put("bytes", 100); put("license", "CC0-1.0")
        }
        private fun card() = buildJsonObject {
            put("id", work); put("display_number", "CM000001"); put("kind", "asset_pack"); put("version", 1)
            put("title", "合成窗边素材"); put("summary", "两张测试素材，页面只取被选中的编号。"); put("license", "CC0-1.0")
            put("status", "published"); put("item_count", 2); put("author_ref", "human:$account")
            put("package_sha256", "a".repeat(64)); put("items", buildJsonArray { add(item("P001")); add(item("P002")) })
            put("versions", buildJsonArray { add(1) }); put("manifest", buildJsonObject {})
        }
        override suspend fun browse(kind: String, mode: String, search: String, page: Int, catalogRevision: String?) = buildJsonObject {
            reads += "$kind/$mode/$search/$page"; put("catalog_revision", "a".repeat(64)); put("page", 0)
            put("items", buildJsonArray { if (!empty) add(card()) })
            sheet?.let { put("overview", buildJsonObject {
                put("path", "/creations/catalogs/${"a".repeat(64)}/pages/0"); put("sha256", creationFileSha(it)); put("bytes", it.length()); put("mediaType", "image/png"); put("width", 600); put("height", 240)
            }) }
        }
        override suspend fun detail(id: String, version: Int): JsonObject { reads += "detail/$id/$version"; return card() }
        override suspend fun overview(id: String, version: Int, page: Int) = buildJsonObject { put("items", buildJsonArray { add(item("P001")); add(item("P002")) }) }
        override suspend fun image(descriptor: JsonObject): File = sheet ?: error("Test must not fetch an image")
        override suspend fun downloadItem(detail: JsonObject, item: JsonObject): File = error("Test must not fetch an item")
        override suspend fun downloadSelected(detail: JsonObject, selectedItemIds: Set<String>): Map<String, ByteArray> {
            selections += selectedItemIds; error("合成下载已记录，未写入本机")
        }
        override suspend fun favorite(id: String, version: Int, favorite: Boolean) = buildJsonObject {}
        override suspend fun report(id: String, version: Int, text: String) = buildJsonObject {}
        override suspend fun withdraw(id: String, version: Int) = buildJsonObject {}
        override suspend fun submissions(page: Int) = buildJsonObject { put("items", buildJsonArray {}) }
        override suspend fun withdrawSubmission(id: String, hash: String) = buildJsonObject {}
        override suspend fun guide() = buildJsonObject {}
    }
    private fun screen(scale: Float = 1.5f, content: @Composable () -> Unit) {
        compose.runOnUiThread { if (android.os.Build.VERSION.SDK_INT >= 31) compose.activity.splashScreen.setOnExitAnimationListener { it.remove() } }
        compose.setContent { CompositionLocalProvider(LocalDarkMode provides false,
            LocalDensity provides Density(LocalDensity.current.density, scale)) {
            MarketLetterTheme { Column(Modifier.width(320.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(12.dp)) { content() } }
        } }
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
                clear = view.hasWindowFocus() && ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }; clear
        }
        probe.performScrollTo().assertIsDisplayed()
        compose.waitForIdle()
        var verified: Bitmap? = null
        compose.waitUntil(12000) {
            val expected = probe.captureToImage().asAndroidBitmap()
            val bounds = probe.fetchSemanticsNode().boundsInWindow
            val actual = instrumentation.uiAutomation.takeScreenshot()
            if (actual == null) { expected.recycle(); false } else {
                val points = mutableListOf<Pair<Int, Int>>()
                for (y in 1 until expected.height - 1 step (expected.height / 20).coerceAtLeast(1))
                    for (x in 1 until expected.width - 1 step (expected.width / 60).coerceAtLeast(1)) {
                        val color = expected.getPixel(x, y)
                        if (android.graphics.Color.alpha(color) > 200 && android.graphics.Color.red(color) + android.graphics.Color.green(color) + android.graphics.Color.blue(color) < 600) points += x to y
                    }
                val left = bounds.left.roundToInt(); val top = bounds.top.roundToInt()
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
    private fun syntheticSheet(): File {
        val bitmap = Bitmap.createBitmap(600, 240, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap); canvas.drawColor(0xfff6f0e6.toInt())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = 0xffb9cdb4.toInt(); canvas.drawRoundRect(24f, 24f, 280f, 176f, 20f, 20f, paint)
        paint.color = 0xffd3b8ad.toInt(); canvas.drawOval(330f, 24f, 560f, 176f, paint)
        paint.color = 0xff344154.toInt(); paint.textSize = 26f
        canvas.drawText("P001 / SYNTHETIC", 30f, 218f, paint); canvas.drawText("P002 / SYNTHETIC", 320f, 218f, paint)
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "creation-ui-synthetic-sheet.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle(); return file
    }
    @Test fun unifiedCategoriesKeepOriginalTypesAndExposeDesignAndPlugin() {
        var chosen = ""
        screen { LetterFilters("") { chosen = it } }
        listOf("全部", "番外", "格子", "话题", "贴纸美化", "插件").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("插件").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("plugin", chosen) }
    }
    @Test fun emptyCatalogueShowsTruthfulStateAndSearchAtLargeFont() {
        val api = Fake(work).apply { empty = true }
        screen { CreationMarketSection(owner, api.account, "plugin", "feed", apiOverride = api) }
        compose.waitUntil { api.reads.isNotEmpty() }
        compose.onNodeWithText("这里还没有符合条件的作品。").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { api.empty = false }
        compose.onNodeWithText("搜索作品").performScrollTo().performTextInput("时钟")
        compose.onNodeWithText("搜索", substring = false).performClick()
        compose.waitUntil { api.reads.any { it.contains("时钟") } }
        compose.onNodeWithText("CM000001 · 合成窗边素材").performScrollTo().assertIsDisplayed()
        capture("catalog-synthetic-large-font.png", compose.onNodeWithText("CM000001 · 合成窗边素材"))
        compose.runOnIdle { assertTrue(api.selections.isEmpty()) }
    }
    @Test fun detailSelectingSecondNumberDoesNotDownloadFirstOrWholePack() {
        val api = Fake(work)
        screen { CreationMarketPage(owner, api, work, 1, close = {}) }
        compose.waitUntil { api.reads.any { it.startsWith("detail/") } }
        compose.onNodeWithText("P002 · 合成素材 P002").performScrollTo()
        compose.onNodeWithTag("creation-select-P002").performScrollTo().performClick()
        compose.onNodeWithText("下载选中的 1 项到本机").performScrollTo().performClick()
        compose.waitUntil { api.selections.isNotEmpty() }
        compose.runOnIdle { assertEquals(listOf(setOf("P002")), api.selections) }
        compose.onNodeWithText("合成下载已记录，未写入本机").performScrollTo().assertIsDisplayed()
    }
    @Test fun downloadedPluginIsVisibleAndNeedsExplicitImport() {
        var opened = 0
        screen { CreationDownloadedRow("合成插件", "plugin", "CM000002 · v1") { opened++ } }
        compose.onNodeWithTag("creation-downloaded-plugin").assertExists()
        compose.onNodeWithText("已下载 · 尚未导入、授权或启用").assertExists()
        compose.runOnIdle { assertEquals(0, opened) }
        compose.onNodeWithText("查看并确认导入").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }
    @Test fun publicUploadIsDisabledUntilSpecificConsentAndNeverSubmitsFromPreview() {
        var submitted = 0
        screen { var checked by remember { mutableStateOf(false) }; CreationPublicConfirmation(checked, true, { checked = it }) { submitted++ } }
        compose.onNodeWithTag("creation-public-submit").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(0, submitted) }
        compose.onNodeWithTag("creation-public-consent").performScrollTo().performClick()
        compose.onNodeWithTag("creation-public-submit").performScrollTo().assertIsEnabled()
        capture("publication-consent-synthetic-large-font.png", compose.onNodeWithTag("creation-public-submit"))
        compose.onNodeWithTag("creation-public-submit").performClick()
        compose.runOnIdle { assertEquals(1, submitted) }
    }
    @Test fun normalFontCatalogueIncludesActualNumberedOverview() {
        val api = Fake(work).apply { sheet = syntheticSheet() }
        screen(1f) { CreationMarketSection(owner, api.account, "design", "feed", apiOverride = api) }
        compose.waitUntil { api.reads.isNotEmpty() }
        compose.onNodeWithText("CM000001 · 合成窗边素材").performScrollTo().assertIsDisplayed()
        capture("catalog-synthetic-normal-font.png", compose.onNodeWithText("CM000001 · 合成窗边素材"))
    }
    @Test fun normalFontPublicConfirmationShowsReadablePackageSummary() {
        screen(1f) {
            Text("发布作品 · 合成窗边素材", fontSize = 22.sp)
            Text("3 · 核对将要公开的文件")
            Text("P001 · 合成纸张\nP002 · 合成圆形贴纸\n2 项 · CC0-1.0\n来源：合成测试专用，不含任何私人数据")
            var checked by remember { mutableStateOf(false) }
            CreationPublicConfirmation(checked, true, { checked = it }, {})
        }
        compose.onNodeWithTag("creation-public-submit").performScrollTo().assertIsNotEnabled()
        capture("publication-consent-synthetic-normal-font.png", compose.onNodeWithTag("creation-public-submit"))
    }
    @Test fun unknownSubmissionRetainsOriginalKeyAndOffersReconcileNotNewUpload() {
        var reconciled = 0; var retried = 0; var cleared = 0
        val operation = buildJsonObject { put("id", work); put("title", "合成作品"); put("status", "pending_result") }
        screen { CreationPendingSubmission(operation, false, { reconciled++ }, { retried++ }, { cleared++ }) }
        compose.onNodeWithText("原投稿结果待核对").assertExists()
        compose.onNodeWithText("核对原投稿回执").performScrollTo().performClick()
        compose.onNodeWithText("用原编号重试相同文件").performScrollTo().performClick()
        compose.onNodeWithText("确认未接收，返回修改").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, reconciled); assertEquals(1, retried); assertEquals(0, cleared) }
    }
}
