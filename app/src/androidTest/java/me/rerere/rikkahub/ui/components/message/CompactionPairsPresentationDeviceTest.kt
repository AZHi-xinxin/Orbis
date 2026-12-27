package me.rerere.rikkahub.ui.components.message

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dokar.sonner.rememberToasterState
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.CompactionPair
import me.rerere.ai.ui.buildCompactionPairParts
import me.rerere.ai.ui.compactionPairs
import kotlinx.serialization.json.JsonObject
import androidx.compose.ui.semantics.SemanticsProperties
import kotlin.time.Instant
import me.rerere.rikkahub.R
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.context.*
import me.rerere.rikkahub.ui.hooks.CustomTtsState
import me.rerere.rikkahub.ui.pages.orbis.*
import me.rerere.tts.model.PlaybackState
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.Koin
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File

/** Real chat layout with synthetic stored compaction pairs; no external fixture or model request. */
@RunWith(AndroidJUnit4::class)
class CompactionPairsPresentationDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var database: AppDatabase
    private var ownedKoin: Koin? = null
    private val showing = mutableStateOf(true)
    private var contentSet = false
    private val images = mutableStateMapOf<Any, State<Boolean>>()
    private var spoken: String? = null
    private var regenerated = 0
    private val assistant = Assistant(name = "合成伙伴", useAssistantAvatar = true)
    private val pairs = listOf(
        CompactionPair("假设思考内容占位一", "假设正文输出内容占位一"),
        CompactionPair("", "假设正文输出内容占位二"),
        CompactionPair("假设思考内容占位三", "假设正文输出内容占位三"),
    )
    private val source = UIMessage.assistant("").copy(
        createdAt = LocalDateTime(2026, 12, 4, 12, 0),
        parts = buildCompactionPairParts(pairs, JsonObject(emptyMap()), Instant.fromEpochMilliseconds(0)),
    )
    private val originalParts = source.parts
    private val tts = object : CustomTtsState {
        override val isAvailable = MutableStateFlow(true)
        override val isSpeaking = MutableStateFlow(false)
        override val error = MutableStateFlow<String?>(null)
        override val currentChunk = MutableStateFlow(0)
        override val totalChunks = MutableStateFlow(0)
        override val playbackState = MutableStateFlow(PlaybackState())
        override fun speak(text: String, flushCalled: Boolean) { spoken = text }
        override fun stop() {}
        override fun pause() {}
        override fun resume() {}
        override fun skipNext() {}
        override fun fastForward(ms: Long) {}
        override fun setSpeed(speed: Float) {}
        override fun cleanup() {}
    }

    @Before fun isolatedAvatarServices() {
        check(InstrumentationRegistry.getInstrumentation() is IsolatedGenerationLoopRunner)
        check(context.applicationContext.javaClass == Application::class.java)
        check(GlobalContext.getOrNull() == null) { "Another test still owns Koin" }
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dormant = AppScope().also { it.cancel() }
        // Real UIAvatar always resolves FilesManager, even for the synthetic procedural avatar.
        // No real settings, background jobs, avatar import or file mutations are needed here.
        val files = FilesManager(context, FilesRepository(database.managedFileDao()), dormant)
        ownedKoin = startKoin { modules(module { single { files } }) }.koin
    }

    @After fun closeOwnAvatarServices() {
        try {
            if (contentSet) {
                compose.runOnIdle { showing.value = false }
                compose.waitForIdle()
            }
        } finally {
            try {
                ownedKoin?.let { own ->
                    check(GlobalContext.getOrNull() === own) { "Koin ownership changed during the test" }
                    stopKoin()
                    ownedKoin = null
                }
            } finally {
                if (::database.isInitialized) database.close()
            }
        }
    }

    private fun show() {
        contentSet = true
        compose.setContent { if (showing.value) {
            val toaster = rememberToasterState()
            CompositionLocalProvider(
                LocalDensity provides Density(1f, 1f),
                LocalSettings provides Settings(init = true, providers = emptyList(), displaySetting = DisplaySetting(
                    enableMessageGenerationHapticEffect = false, showUserAvatar = true, showModelIcon = true,
                    showTokenUsage = false, showDateTimeInMessage = true, reasoningTranslationEnabled = false)),
                LocalNavController provides Navigator(mutableListOf()), LocalTTSState provides tts,
                LocalToaster provides toaster,
                LocalChatTheme provides null, LocalThemeImageReadiness provides images,
            ) { MaterialTheme { OrbisVisualTheme(darkTheme = false) {
                Box(Modifier.width(360.dp).fillMaxHeight().testTag("pairs-root").background(Color(0xFFEDE4D5))) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp)) {
                        ChatMessage(node = source.toMessageNode(), assistant = assistant,
                            onFork = {}, onRegenerate = { regenerated++ }, onEdit = {}, onShare = {}, onDelete = {},
                            onUpdate = {}, onTranslate = { _, _ -> })
                    }
                }
            } } }
        } }
        compose.waitForIdle()
    }

    private fun saveScreenshot(name: String) {
        compose.onNodeWithTag("pairs-root").captureToImage().asAndroidBitmap().let { bitmap ->
            File(context.filesDir, name).outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
    }

    @Test fun threePairsUseOrdinaryReasoningAndMessageRowsWithOneActionOwner() {
        show()
        for (index in pairs.indices) {
            compose.onNodeWithTag("orbis-compaction-display-row-$index").assertExists()
            compose.onNodeWithText(pairs[index].summary, substring = true).assertExists()
        }
        compose.onNodeWithTag("orbis-compaction-display-row-3").assertDoesNotExist()
        compose.onNodeWithText("上下文整理摘要 · 完整正文").assertDoesNotExist()
        compose.onNodeWithText("服务未返回思考文本").assertDoesNotExist()
        compose.onNode(hasText("上下文整理摘要") and
            hasAnyAncestor(hasTestTag("orbis-compaction-display-row-1")), useUnmergedTree = true).assertExists()
        val tops = pairs.indices.map { index ->
            compose.onNodeWithTag("orbis-compaction-display-row-$index").fetchSemanticsNode().boundsInRoot.top
        }
        assertTrue(tops.zipWithNext().all { (before, after) -> before < after })
        val regenerate = compose.onAllNodesWithContentDescription(context.getString(R.string.regenerate))
        regenerate.assertCountEquals(1)
        regenerate[0].performScrollTo().performClick()
        assertEquals(1, regenerated)
        compose.onNodeWithTag("orbis-compaction-display-row-0").performScrollTo()
        saveScreenshot("dev359-compaction-pairs-collapsed.png")

        for (index in listOf(0, 2)) {
            compose.onNode(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已折叠") and
                    hasAnyAncestor(hasTestTag("orbis-compaction-display-row-$index")),
                useUnmergedTree = true,
            ).performScrollTo().performClick()
            compose.onNodeWithText(pairs[index].thought, substring = true).assertExists()
        }
        compose.onNodeWithTag("orbis-compaction-display-row-0").performScrollTo()
        saveScreenshot("dev359-compaction-pairs-expanded.png")
        assertSame(originalParts, source.parts)
        assertEquals(pairs, source.compactionPairs())
        assertEquals(3, source.parts.filterIsInstance<UIMessagePart.Reasoning>().size)
    }
}
