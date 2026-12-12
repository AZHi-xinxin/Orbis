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
import coil3.compose.AsyncImage
import com.dokar.sonner.rememberToasterState
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.orbis.theme.parseTheme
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
import java.security.MessageDigest

/** Synthetic conversation only. Private theme artwork is supplied to this isolated test cache. */
@RunWith(AndroidJUnit4::class)
class ChatMessageCompactFooterDeviceTest {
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
    private val first = UIMessage.assistant("合成测试：还差四十五分钟。\n\n稍后继续。").copy(
        createdAt = LocalDateTime(2026, 12, 3, 17, 15),
        finishedAt = LocalDateTime(2026, 12, 3, 17, 15, 21),
        usage = TokenUsage(promptTokens = 100, completionTokens = 20))
    private val second = UIMessage.user("合成测试：这一条仍然完整显示。")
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

    private fun fixture(): ChatTheme {
        val root = File(context.cacheDir, "dev356-spacing-theme")
        val body = parseTheme(File(root, "theme.json").readText())
        val assets = body.assets.associateWith { name ->
            val file = File(root, "assets/$name")
            assertTrue("Theme fixture asset must exist", file.isFile)
            val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            assertEquals(name.substringBefore('.'), sha)
            file.absolutePath
        }
        return ChatTheme(body, assets[body.background.asset], assets = assets)
    }

    private fun show(width: Int, fontScale: Float, theme: ChatTheme?) {
        contentSet = true
        compose.setContent { if (showing.value) {
            // UIAvatar registers the crop launcher, which reads this local even without an edit.
            val toaster = rememberToasterState()
            CompositionLocalProvider(
                LocalDensity provides Density(1f, fontScale),
                LocalSettings provides Settings(init = true, providers = emptyList(), displaySetting = DisplaySetting(
                    enableMessageGenerationHapticEffect = false, showUserAvatar = true, showModelIcon = true,
                    showTokenUsage = true, showDateTimeInMessage = true)),
                LocalNavController provides Navigator(mutableListOf()), LocalTTSState provides tts,
                LocalToaster provides toaster,
                LocalChatTheme provides theme, LocalThemeImageReadiness provides images,
            ) { MaterialTheme { OrbisVisualTheme(darkTheme = false) {
                Box(Modifier.width(width.dp).fillMaxHeight().testTag("spacing-root").background(Color(0xFFEDE4D5))) {
                    if (theme?.image != null) AsyncImage(theme.image, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(first, second).forEachIndexed { index, message ->
                            ChatMessage(node = message.toMessageNode(), assistant = assistant, modifier = Modifier.testTag("message-$index"),
                                onFork = {}, onRegenerate = { regenerated++ }, onEdit = {}, onShare = {}, onDelete = {},
                                onUpdate = {}, onTranslate = { _, _ -> })
                        }
                    }
                }
            } } }
        } }
        compose.onNodeWithText("合成测试：这一条仍然完整显示。", substring = true).assertExists()
    }

    private fun saveScreenshot(name: String) {
        compose.onNodeWithTag("spacing-root").captureToImage().asAndroidBitmap().let { bitmap ->
            File(context.filesDir, name).outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
    }

    @Test fun themedMessagesShareActionsAndUsageRowWithoutShrinkingTargets() {
        show(360, 1f, fixture())
        compose.waitUntil(10_000) { images.isNotEmpty() && images.values.all { it.value } }
        val usage = compose.onNodeWithContentDescription("用量记录 · 用时21.0 秒")
        usage.performScrollTo()
        val copy = compose.onAllNodesWithContentDescription(context.getString(R.string.copy))[0].fetchSemanticsNode().boundsInRoot
        val bounds = usage.fetchSemanticsNode().boundsInRoot
        assertEquals(copy.top, bounds.top, 1f)
        // 360dp screen - 24dp list edges - 36dp side avatar = 300dp footer.
        // Five 48dp actions plus one 48dp usage button occupy 288dp without wrapping.
        assertEquals(48f, bounds.width, 1f)
        assertTrue(copy.height >= 48f && copy.width >= 48f)
        assertTrue(bounds.height >= 48f && bounds.width >= 48f)
        compose.onAllNodesWithContentDescription(context.getString(R.string.regenerate))[0].performClick()
        assertEquals(1, regenerated)
        compose.onNodeWithContentDescription(context.getString(R.string.tts)).performClick()
        assertEquals(first.toText(), spoken)
        saveScreenshot("dev356-chat-spacing-normal.png")
        usage.performClick()
        compose.onNodeWithText("发送给模型（记录值）").assertIsDisplayed()
        compose.onNodeWithText("100 token").assertExists()
        compose.onNodeWithText("21.0 秒").assertExists()
        compose.onNodeWithText("关闭").performClick()
        assertEquals(100, first.usage!!.promptTokens)
    }

    @Test fun narrowLargeTextWrapsFooterAndKeepsUsageDetailsAccessible() {
        show(250, 1.8f, null)
        val usage = compose.onNodeWithContentDescription("用量记录 · 用时21.0 秒")
        usage.performScrollTo()
        val bounds = usage.fetchSemanticsNode().boundsInRoot
        val copy = compose.onAllNodesWithContentDescription(context.getString(R.string.copy))[0].fetchSemanticsNode().boundsInRoot
        assertTrue("Usage must wrap instead of clipping or shrinking actions", bounds.top >= copy.bottom)
        assertTrue(bounds.width >= 48f && bounds.height >= 48f)
        val root = compose.onNodeWithTag("spacing-root").fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.left >= root.left && bounds.right <= root.right)
        saveScreenshot("dev356-chat-spacing-narrow.png")
        usage.performClick()
        compose.onNodeWithText("模型生成（记录值）").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("20 token").assertExists()
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("合成测试：这一条仍然完整显示。", substring = true).performScrollTo().assertIsDisplayed()
    }
}
