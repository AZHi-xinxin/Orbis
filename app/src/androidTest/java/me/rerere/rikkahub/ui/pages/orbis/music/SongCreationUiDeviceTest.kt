package me.rerere.rikkahub.ui.pages.orbis.music

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.orbis.plugins.*
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.RootfsInstaller
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.music.MusicRuntime
import me.rerere.rikkahub.data.orbis.music.creation.*
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.util.UUID

/** Isolated native pages with synthetic projects only; no OAuth, Token, upload or network action. */
@RunWith(AndroidJUnit4::class)
class SongCreationUiDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val owner = Assistant(name = "星河合成伙伴", localTools = listOf(LocalToolOption.LocalMusic, LocalToolOption.PersonalPlugins))
    private lateinit var settings: SettingsStore
    private lateinit var database: AppDatabase
    private lateinit var runtime: SongCreationRuntime
    private lateinit var host: PluginHost
    private var ownsKoin = false
    private val showing = mutableStateOf(true)

    @Before fun isolatedServices() {
        check(instrumentation is IsolatedGenerationLoopRunner)
        check(context.packageName in setOf("org.orbis.agent.dev", "org.orbis.agent.bodylab"))
        check(context.applicationContext.javaClass == Application::class.java)
        check(GlobalContext.getOrNull() == null) { "Another test still owns Koin" }
        val dormant = AppScope().also { it.cancel() }
        settings = SettingsStore(context, dormant).also {
            it.settingsFlow.value = Settings(assistants = listOf(owner), assistantId = owner.id, mcpServers = emptyList())
        }
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val files = FilesManager(context, FilesRepository(database.managedFileDao()), dormant)
        val manager = McpManager(settings, dormant, files)
        val workspaceManager = WorkspaceManager(File(context.cacheDir, "song-ui-workspaces-${owner.id}"))
        val workspaces = WorkspaceRepository(database.workspaceDao(), workspaceManager, RootfsInstaller(workspaceManager), settings)
        host = PluginHost(context, owner.id.toString(), settings, workspaces)
        startKoin { modules(module { single<android.content.Context> { context }; single<SettingsStore> { settings }; single<McpManager> { manager }; single<WorkspaceRepository> { workspaces } }) }
        ownsKoin = true
        runtime = SongCreationRuntime.get(context)
        assertTrue(OfficialSongPlugins.available(context, owner.id.toString()).isEmpty())
        assertFalse(runtime.hasKitsKey(owner.id.toString()))
        assertFalse(runtime.store.draftEnabled(owner.id.toString()))
        MusicRuntime.get(context).store.appearance { it.copy(style = "galaxy", mode = "hidden") }
    }

    @After fun closeOwnUi() {
        if (ownsKoin) {
            compose.runOnIdle { showing.value = false }
            compose.waitForIdle()
            runtime.store.enableDraft(owner.id.toString(), false)
            stopKoin(); ownsKoin = false
        }
        if (::database.isInitialized) database.close()
        // Synthetic project rows remain in this isolated emulator for screenshot/reopen inspection.
    }

    private fun installOfficial(provider: String): PluginEntry = runBlocking {
        val name = OfficialSongPlugins.names.getValue(provider)
        val body = decodePluginPackage(instrumentation.context.assets.open("official_music_plugins/$name.orbis-plugin.json").use { it.readBytes() })
        assertEquals("Normalized official manifest hash", OfficialSongPlugins.manifestHashes.getValue(provider), body.hash())
        val pending = host.repository.propose(body, null, 0)
        assertFalse(host.approved(pending))
        host.approve(pending.id, pending.revision, 1, body.permissions.toSet())
        host.repository.snapshot().entries.single { it.id == pending.id }.also { assertTrue(it.enabled); assertTrue(host.approved(it)) }
    }

    @Composable private fun Frame(content: @Composable () -> Unit) {
        MaterialTheme(colorScheme = darkColorScheme(primary = MusicMint, onPrimary = MusicNight,
            secondary = MusicGold, surface = MusicNight, background = MusicNight,
            onSurface = MusicInk, onBackground = MusicInk, onSurfaceVariant = MusicMuted), content = content)
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        val dir = File(context.getExternalFilesDir(null), "song-creation-ui").also { check(it.isDirectory || it.mkdirs()) }
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try { File(dir, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
    }

    @Test fun libraryEntryCreatesPersistentDraftAndExposesAllFourSteps() {
        val title = "给晚风的合成测试 ${UUID.randomUUID().toString().take(6)}"
        compose.setContent { if (showing.value) Frame { MusicLibraryPage(MusicRuntime.get(context), owner.name, {}) } }
        compose.onNodeWithTag("music-song-creation").assertDoesNotExist()
        val suno = installOfficial("suno")
        val kits = installOfficial("kits")
        // The same host path rejects AI invocation of a human-only tool before any script or secret write.
        val failure = runCatching { runBlocking { host.execute(kits.id, kits.active()!!.hash,
            buildJsonObject { put("token", "synthetic-not-a-real-token") }, entryPoint = "configure") } }.exceptionOrNull()
        assertEquals("plugin_human_action_required", failure?.message)
        val visibleTools = runBlocking { personalPluginTools(host) }
        assertFalse(visibleTools.any { it.name.contains("_configure_") || it.name.contains("_create_") || it.name.contains("_call_") })
        // Real QuickJS/CommonJS route, with a read-only local connection query and no Token/network.
        val connection = runBlocking { host.execute(kits.id, kits.active()!!.hash, JsonObject(emptyMap()),
            entryPoint = "connection", humanInitiated = true) }
        assertEquals(true, connection["ok"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, connection["result"]?.jsonObject?.get("data")?.jsonObject?.get("has_key")?.jsonPrimitive?.booleanOrNull)
        assertFalse(runtime.hasKitsKey(owner.id.toString()))
        compose.waitUntil(10000) { compose.onAllNodesWithTag("music-song-creation").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("music-song-creation").assertIsDisplayed().performClick()
        compose.waitUntil(10000) { compose.onAllNodesWithTag("song-create-project").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("song-draft-enabled").assertIsOff()
        shot("01-project-list")
        compose.onNodeWithTag("song-create-project").performClick()
        compose.onNodeWithTag("song-draft-title").performTextInput(title)
        compose.onNode(hasSetTextAction() and hasText("风格提示")).performScrollTo().performTextInput("抒情流行 · 温柔男声 · 钢琴与弦乐")
        compose.onNode(hasSetTextAction() and hasText("歌词")).performScrollTo().performTextInput("今晚的风，把未说出口的话带给你。")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        compose.onNodeWithText("保存草稿").performClick()
        compose.waitUntil(10000) { runtime.store.state.value.projects.any { it.title == title } }
        val saved = runtime.store.state.value.projects.single { it.title == title }
        assertEquals(owner.id.toString(), saved.owner)
        assertEquals("今晚的风，把未说出口的话带给你。", saved.lyrics)
        assertEquals(saved, SongProjectStore(runtime.store.root).get(saved.id))
        assertTrue(saved.jobs.isEmpty()); assertTrue(saved.files.isEmpty())
        compose.onNodeWithText("01  生成原曲").assertIsDisplayed()
        compose.onNodeWithTag("song-open-suno").assertIsDisplayed()
        shot("02-project-draft-and-generation")
        compose.onAllNodes(hasScrollToIndexAction()).onLast().performScrollToNode(hasText("02  分离人声与伴奏"))
        compose.onNodeWithText("Kits 分轨").assertIsDisplayed().assertIsNotEnabled()
        compose.onAllNodes(hasScrollToIndexAction()).onLast().performScrollToNode(hasText("03  换成想听的声音"))
        compose.onNodeWithText("选择音色并换声").assertIsDisplayed().assertIsNotEnabled()
        compose.onAllNodes(hasScrollToIndexAction()).onLast().performScrollToNode(hasTestTag("song-open-mix"))
        compose.onNodeWithTag("song-open-mix").assertIsDisplayed().assertIsNotEnabled()
        shot("03-project-four-step-bottom")
        assertTrue(settings.settingsFlow.value.mcpServers.isEmpty())
        assertFalse(runtime.hasKitsKey(owner.id.toString()))
        runBlocking {
            host.setEnabled(suno.id, suno.revision, false)
            host.delete(kits.id, kits.revision)
        }
        compose.waitUntil(10000) { compose.onAllNodesWithTag("music-song-creation").fetchSemanticsNodes().isEmpty() }
        assertTrue(OfficialSongPlugins.available(context, owner.id.toString()).isEmpty())
        assertEquals(saved.title, runtime.store.get(saved.id).title)
    }

    @Test fun fullScreenConnectionsHaveSunoKitsAndOtherPlatformCardsWithoutCredentials() {
        installOfficial("suno"); installOfficial("kits")
        var dismissed = false
        compose.setContent { if (showing.value) Frame {
            SongConnections(runtime, settings, { dismissed = true }, { error("No file picker is invoked by this fixture") }, { error("No service action is invoked by this fixture") })
        } }
        compose.waitUntil(10000) { compose.onAllNodesWithText("Suno", substring = false).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("歌曲连接").assertIsDisplayed()
        compose.onNodeWithText("Suno", substring = false).assertIsDisplayed()
        compose.onNodeWithText("连接 Suno").assertIsDisplayed().assertIsEnabled()
        shot("04-connections-suno")
        compose.onNodeWithText("保存并读取我的音色").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("获取 Token ↗").performScrollTo().assertIsDisplayed()
        shot("05-connections-kits")
        compose.onNodeWithText("其他创作平台").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("导入本地音频").performScrollTo().assertIsDisplayed()
        shot("06-connections-other-platform")
        compose.onNodeWithText("完成").performClick()
        compose.runOnIdle { assertTrue(dismissed) }
        assertTrue(settings.settingsFlow.value.mcpServers.isEmpty())
        assertFalse(runtime.hasKitsKey(owner.id.toString()))
    }

    @Test fun conversionAndMixCardsKeepTrackChoiceGainsAndAlignmentAtLargeFont() {
        installOfficial("kits")
        val p = runtime.store.create(owner.id.toString(), "合成测试", "换声与混音布局测试")
        fun fixture(role: SongFileRole): SongFile {
            val id = UUID.randomUUID().toString()
            // UI metadata fixture only: this test never clicks any processing/playback/reading button.
            return SongFile(id, role, "${role.title}.wav", "${p.id}/$id.wav", "0".repeat(64), 16044, 1000)
        }
        listOf(SongFileRole.VOCALS, SongFileRole.BACKING, SongFileRole.CONVERTED).forEach { runtime.store.addFile(p.id, fixture(it)) }
        val project = runtime.store.get(p.id)
        val page = mutableIntStateOf(0)
        compose.setContent { if (showing.value) {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.3f)) {
                Frame {
                    if (page.intValue == 0) KitsSongDialog(project, runtime, true, { page.intValue = 1 }, {}, { error("No Kits request is permitted by this fixture") })
                    else SongMixDialog(project, runtime, {}, { error("This is a layout test; native mixing has a separate device test") })
                }
            }
        } }
        compose.onNodeWithText("想听的声音").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("读取我的音色").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        shot("07-conversion-voice-card-font130")
        compose.onNodeWithText("待转换的人声").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("开始换声").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        shot("08-conversion-track-card-font130")
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithText("这次合成的音轨").assertIsDisplayed()
        shot("09-mix-track-card-font130")
        compose.onNodeWithText("音量与时间对齐").performScrollTo().assertIsDisplayed()
        compose.onNode(hasSetTextAction() and hasText("人声偏移（毫秒）")).performScrollTo().performTextReplacement("-20")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        compose.onNodeWithText("延后 10 ms").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("人声偏移（毫秒）")).assertTextContains("-10")
        compose.onNodeWithText("合成并保存成品").performScrollTo().assertIsDisplayed().assertIsEnabled()
        shot("10-mix-gain-alignment-font130")
        assertTrue(runtime.store.get(p.id).jobs.isEmpty())
        assertFalse(runtime.hasKitsKey(owner.id.toString()))
    }
}
