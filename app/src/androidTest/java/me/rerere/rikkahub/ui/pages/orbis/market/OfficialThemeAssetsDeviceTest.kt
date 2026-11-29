package me.rerere.rikkahub.ui.pages.orbis.market

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class OfficialThemeAssetsDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private lateinit var root: File
    private lateinit var context: Context
    private lateinit var catalog: ThemePublicAssetCatalog
    private val fetches = CopyOnWriteArrayList<String>()
    private val owner = "official-assets-synthetic"
    @Before fun setup() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        check(base.packageName.endsWith(".bodylab"))
        root = File(base.cacheDir, "official-asset-test-${UUID.randomUUID()}").canonicalFile.apply { mkdirs() }
        context = object : ContextWrapper(base) {
            override fun getFilesDir() = root
            override fun getApplicationContext(): Context = this
        }
        catalog = context.assets.open(THEME_PUBLIC_CATALOG_ASSET).bufferedReader().use { parseThemePublicAssetCatalog(it.readText()) }
    }
    @After fun cleanup() { root.deleteRecursively() }
    private fun api(current: () -> Boolean = { true }) = OfficialThemeAssets(context, owner, current) { file ->
        fetches += file.url
        val filename = when (file.sha256) {
            catalog.sheet(catalog.page(0)).sha256 -> "contact-sheet-00.jpg"
            catalog.item("SB001", catalog.version).sha256 -> "autumn-courtyard--paper.png"
            catalog.item("SB075", catalog.version).sha256 -> "line-cat-sticker.json"
            else -> error("synthetic_page_unavailable")
        }
        InstrumentationRegistry.getInstrumentation().context.assets.open("orbis-public-catalog-smoke/$filename").use { it.readBytes() }
    }

    @Test fun sameOfficialIdsLoadOneOverviewAndDownloadOnlyChosenImageOrVector() = runBlocking {
        val api = api(); val library = CreationLocalLibrary(context, owner)
        val draft = library.themes.write(themeJson.encodeToString(ThemePackage(name = "合成现用主题")))
        val pub = library.themes.publish(draft.id, draft.revision); library.themes.confirm(ThemeRef(pub.id, pub.revision))
        val before = library.themes.snapshot()
        val first = api.page(0)
        assertEquals(4, first.pageCount); assertEquals(24, first.items.size); assertEquals("SB001", first.items.first().displayNumber)
        assertNotNull(first.previewUri); assertTrue(library.themes.assets().isEmpty())
        api.page(0); assertEquals(1, fetches.size) // Verified preview cache, no original downloads.
        val image = api.download("SB001", catalog.version)
        val item = catalog.item("SB001", catalog.version)
        assertEquals(listOf("${item.sha256}.png"), image.result.assetNames)
        item.file().verify(library.themes.asset(image.result.assetNames.single()).readBytes())
        val vector = api.download("SB075", catalog.version)
        assertEquals(1, vector.result.stickers.size); assertTrue(vector.result.assetNames.isEmpty())
        assertEquals(3, fetches.size); assertEquals(before, library.themes.snapshot())
        val reopened = CreationLocalLibrary(context, owner)
        assertTrue(reopened.candidates().any { it.kind == "vector" })
        val stored = reopened.installations().single { it.kind == "vector" }
        assertEquals("MIT", stored.metadata.license)
        val original = context.assets.open("orbis-official-assets-LICENSE-CODE.txt").bufferedReader().use { it.readText() }
        assertEquals(original, stored.metadata.provenance.licenseText)
        assertTrue(stored.metadata.provenance.source.contains("SB075")); assertTrue(stored.metadata.provenance.source.contains(catalog.version))
        assertTrue(stored.metadata.provenance.source.contains(catalog.item("SB075", catalog.version).sha256))
        assertFalse(image.result.applied); assertFalse(vector.result.applied)
        assertTrue(reopened.listPrepared().isEmpty())
    }

    @Test fun invalidNumberVersionAndChangedOwnerCannotDownloadOrWrite() = runBlocking {
        val api = api(); val library = CreationLocalLibrary(context, owner)
        val unavailable = this@OfficialThemeAssetsDeviceTest.api { false }
        assertThrows(Exception::class.java) { runBlocking { api.download("SB080", catalog.version) } }
        assertThrows(Exception::class.java) { runBlocking { api.download("SB001", "wrong-version") } }
        assertThrows(Exception::class.java) { runBlocking { unavailable.download("SB001", catalog.version) } }
        assertTrue(fetches.isEmpty()); assertTrue(library.themes.assets().isEmpty()); assertTrue(library.installations().isEmpty())
    }

    @Test fun officialEntryIsIndependentOfAccountAndExposesRealPagedNumbersAtLargeFont() {
        val api = api()
        compose.setContent {
            CompositionLocalProvider(LocalDarkMode provides false, LocalDensity provides Density(LocalDensity.current.density, 1.5f)) {
                MarketLetterTheme { Column(Modifier.width(320.dp)) { OfficialThemeAssetsEntry(owner, api) } }
            }
        }
        compose.onNodeWithTag("official-assets-entry").assertIsDisplayed().performClick()
        compose.waitUntil(20_000) { fetches.isNotEmpty() }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("official-assets-download-SB001").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("第 1 / 4 页").assertExists()
        compose.onNodeWithTag("official-assets-number").performTextInput("SB075")
        compose.onNodeWithText("定位").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("official-assets-download-SB075").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("第 4 / 4 页").assertExists()
        compose.runOnIdle { assertEquals(2, fetches.size); assertTrue(CreationLocalLibrary(context, owner).installations().isEmpty()) }
        compose.onNodeWithText("返回", substring = false).performClick()
        compose.onNodeWithTag("official-assets-entry").assertIsDisplayed()
    }
}
