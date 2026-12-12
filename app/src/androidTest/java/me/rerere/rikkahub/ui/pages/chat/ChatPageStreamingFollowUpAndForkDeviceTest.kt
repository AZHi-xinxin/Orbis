package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.util.AtomicFile
import android.util.Log
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dokar.sonner.rememberToasterState
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.ai.transformers.AssistantTemplateLoader
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.datastore.NetworkSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.orbis.body.BodyClock
import me.rerere.rikkahub.data.orbis.body.BodyRepository
import me.rerere.rikkahub.data.orbis.body.BodyStatusOptions
import me.rerere.rikkahub.data.orbis.body.BodyStatusRuntime
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.OrbisCompactionRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.OrbisVideoCallRuntime
import me.rerere.rikkahub.service.OrbisVoiceCallRuntime
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.context.LocalASRState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalSharedTransitionScope
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.rememberCustomAsrState
import me.rerere.rikkahub.ui.hooks.rememberCustomTtsState
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SoundEffectPlayer
import me.rerere.rikkahub.utils.UpdateChecker
import me.rerere.tts.provider.TTSManager
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

private const val CHAT_FLOW_TAG = "ChatPageFlowDeviceTest"

/**
 * Isolated real production ChatPage + ChatVM + NavDisplay + SSE streaming (streamOutput=true) contrast:
 * 1) Normal streamed reply + mid-stream UI follow-up without ever opening the message menu:
 *    route stays on original conversation, Room conversation count stays 1, zero forks.
 * 2) Positive control on the same real ChatPage + ChatVM + NavDisplay:
 *    tapping more -> create fork navigates to a new blank-title conversation preserving original UIMessage.ids,
 *    and subsequent streamed reply generates a suffix-free title.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@RunWith(AndroidJUnit4::class)
class ChatPageStreamingFollowUpAndForkDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Before fun requireIsolatedRunner() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation is IsolatedGenerationLoopRunner)
        assertEquals(Application::class.java, instrumentation.targetContext.applicationContext.javaClass)
    }

    @Test fun streamingReplyAndMidStreamUiFollowUpWithoutMenuNeverForkOrJump() = runBlocking {
        withFixture(maxRequests = 8) { f ->
            val backStack = mutableStateListOf<NavKey>(Screen.Chat(f.convAId.toString()))
            val observedRoutes = CopyOnWriteArrayList<List<NavKey>>()

            mountRealChatNavDisplay(f, backStack, observedRoutes)

            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("前文助手回复", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(listOf(Screen.Chat(f.convAId.toString())), backStack.toList())
            assertEquals(1, f.repository.countConversations())

            // Hold Stream 1 after emitting the first SSE chunk so we can verify real UI streaming + mid-stream UI follow-up!
            f.peer.holdAfterFirstChunkOnNextStream.set(true)

            // Step 1: Never open any message menu; type & send reply 1 through real ChatInput -> ChatPage -> ChatVM.
            compose.onNodeWithTag("chat_input").performTextInput("首轮流式回复测试")
            compose.onNodeWithTag("chat_send_button").performClick()

            // Wait until first SSE chunk is actually emitted by peer AND rendered by real ChatPage UI.
            withTimeout(10_000) { f.peer.firstChunkSent.await() }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("首段流式输出-", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            val inFlightJob = f.service.getGenerationJobStateFlow(f.convAId).first()
            assertTrue("Stream 1 should still be active when mid-stream follow-up is sent", inFlightJob != null)

            // Step 2: While Stream 1 is actively streaming, send a follow-up from real ChatInput UI (never opening menu!).
            compose.onNodeWithTag("chat_input").performTextInput("流式中UI连发跟进")
            compose.onNodeWithTag("chat_send_button").performClick()

            // Wait briefly for ChatVM -> ChatService to register the follow-up (HumanContinuationLane), then release Stream 1 tail.
            delay(150)
            f.peer.releaseHeldStreamTail.countDown()

            // Wait until the follow-up stream completes and generation becomes idle.
            f.awaitGenerationIdle(
                conversationId = f.convAId,
                expectedUserText = "流式中UI连发跟进",
                expectedAssistantText = "流式完成回复",
            )
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("流式完成回复", substring = true).fetchSemanticsNodes().isNotEmpty()
            }

            // Assertions: zero route jumps, single conversation row, zero fork calls, intact title & message IDs.
            val convCount = f.repository.countConversations()
            val convA = f.repository.getConversationById(f.convAId)!!
            assertEquals(listOf(Screen.Chat(f.convAId.toString())), backStack.toList())
            assertTrue(
                "Route should never have changed during streaming or mid-stream UI follow-up: $observedRoutes",
                observedRoutes.all { it == listOf(Screen.Chat(f.convAId.toString())) },
            )
            assertEquals(1, convCount)
            assertEquals("原窗口固定标题", convA.title)
            assertEquals(f.summaryMsgId, convA.messageNodes.first().currentMessage.id)
            assertEquals(f.fixedSummaryTime, convA.messageNodes.first().currentMessage.createdAt)
            assertTrue(f.compactionRepo.listHistory(f.assistant.id).isEmpty())
            assertTrue(convA.currentMessages.any { it.role == MessageRole.USER && it.toText().contains("首轮流式回复测试") })
            assertTrue(convA.currentMessages.any { it.role == MessageRole.USER && it.toText().contains("流式中UI连发跟进") })
            assertTrue(f.peer.streamRequests.get() >= 2)

            Log.i(
                CHAT_FLOW_TAG,
                "REAL_CHATPAGE_STREAM_FOLLOWUP_PASS: route=${backStack.toList()} convCount=$convCount " +
                    "streamReqs=${f.peer.streamRequests.get()} totalReqs=${f.peer.requests.get()} title=${convA.title}"
            )
        }
    }

    @Test fun realChatPageQuoteJumpAndManualForkPositiveControl() = runBlocking {
        withFixture(maxRequests = 8) { f ->
            val resCtx = InstrumentationRegistry.getInstrumentation().targetContext
            val moreDesc = resCtx.getString(R.string.more_options)
            val forkLabel = resCtx.getString(R.string.create_fork)
            val backStack = mutableStateListOf<NavKey>(Screen.Chat(f.convAId.toString()))
            val observedRoutes = CopyOnWriteArrayList<List<NavKey>>()

            mountRealChatNavDisplay(f, backStack, observedRoutes)

            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("前文助手回复", substring = true).fetchSemanticsNodes().isNotEmpty()
            }

            fun openLatestVisibleMessageMenu() {
                val inputTop = compose.onNodeWithTag("chat_input").fetchSemanticsNode().boundsInWindow.top
                val allMore = compose.onAllNodesWithContentDescription(moreDesc)
                val nodes = allMore.fetchSemanticsNodes()
                val messageIndex = nodes.indices.lastOrNull { idx ->
                    val b = nodes[idx].boundsInWindow
                    b.height > 1f && b.bottom < inputTop
                } ?: error("No visible message more_options button found above chat_input (inputTop=$inputTop, count=${nodes.size})")
                allMore[messageIndex].performClick()
                compose.waitForIdle()
                compose.waitUntil(5_000) {
                    runCatching { compose.onNodeWithText(forkLabel).fetchSemanticsNode(); true }.getOrDefault(false)
                }
            }

            // Part A: Real ChatPage quote reply + real onQuoteJump stays in convA (no fork/jump).
            openLatestVisibleMessageMenu()
            compose.onNodeWithText("引用回复").performScrollTo()
            compose.onNodeWithText("引用回复").performClick()
            compose.waitForIdle()

            compose.onNodeWithTag("chat_input").performTextInput("真实聊天页引用测试")
            compose.onNodeWithTag("chat_send_button").performClick()
            f.awaitGenerationIdle(
                conversationId = f.convAId,
                expectedUserText = "真实聊天页引用测试",
                expectedAssistantText = "流式完成回复",
            )
            // Click the quote card -> tap 定位原消息 to genuinely exercise real ChatPage.kt:928 onQuoteJump!
            compose.waitUntil(10_000) {
                runCatching { compose.onNodeWithTag("orbis-quote-card").fetchSemanticsNode(); true }.getOrDefault(false)
            }
            compose.onNodeWithTag("orbis-quote-card").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("定位原消息").assertIsDisplayed()
            compose.onNodeWithText("定位原消息").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("定位原消息").assertDoesNotExist()
            assertEquals(listOf(Screen.Chat(f.convAId.toString())), backStack.toList())
            assertEquals(1, f.repository.countConversations())

            // Part B: Positive control — open menu -> scroll & tap 创建分支 through real ChatPage -> ChatVM.forkMessage -> navigateToChatPage.
            openLatestVisibleMessageMenu()
            compose.onNodeWithText(forkLabel).performScrollTo()
            compose.onNodeWithText(forkLabel).performClick()

            compose.waitUntil(10_000) {
                val top = backStack.lastOrNull() as? Screen.Chat
                top != null && top.id != f.convAId.toString()
            }
            val forkId = Uuid.parse((backStack.last() as Screen.Chat).id)
            assertNotEquals(f.convAId, forkId)
            assertEquals(listOf(Screen.Chat(forkId.toString())), backStack.toList())

            assertEquals(2, f.repository.countConversations())
            val convA = f.repository.getConversationById(f.convAId)!!
            val forkBeforeReply = f.repository.getConversationById(forkId)!!
            assertEquals("", forkBeforeReply.title)
            assertEquals(f.summaryMsgId, forkBeforeReply.messageNodes.first().currentMessage.id)
            assertEquals(f.fixedSummaryTime, forkBeforeReply.messageNodes.first().currentMessage.createdAt)
            assertNotEquals(convA.messageNodes.first().id, forkBeforeReply.messageNodes.first().id)
            assertTrue(forkBeforeReply.createAt >= convA.createAt)
            assertTrue(f.compactionRepo.listHistory(f.assistant.id).isEmpty())

            // Send one streamed reply in the newly navigated real ChatPage(forkId) -> triggers suffix-free generateTitle!
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("前文助手回复", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("chat_input").performTextInput("分支窗首轮流式回复")
            compose.onNodeWithTag("chat_send_button").performClick()

            f.awaitGenerationIdle(
                conversationId = forkId,
                expectedUserText = "分支窗首轮流式回复",
                expectedAssistantText = "流式完成回复",
            )
            withTimeout(10_000) {
                while (f.repository.getConversationById(forkId)?.title.isNullOrBlank()) {
                    delay(40)
                }
            }
            val forkAfterReply = f.repository.getConversationById(forkId)!!
            val convAAfter = f.repository.getConversationById(f.convAId)!!
            assertEquals("合成内容生成的新标题", forkAfterReply.title)
            assertEquals("原窗口固定标题", convAAfter.title)
            assertEquals(2, f.repository.countConversations())

            Log.i(
                CHAT_FLOW_TAG,
                "REAL_CHATPAGE_QUOTE_AND_FORK_PASS: forkId=$forkId forkTitle=${forkAfterReply.title} " +
                    "summaryMsgIdPreserved=${forkBeforeReply.messageNodes.first().currentMessage.id == f.summaryMsgId} " +
                    "streamReqs=${f.peer.streamRequests.get()} titleReqs=${f.peer.titleRequests.get()}"
            )
        }
    }

    private fun mountRealChatNavDisplay(
        f: Fixture,
        backStack: androidx.compose.runtime.snapshots.SnapshotStateList<NavKey>,
        observedRoutes: CopyOnWriteArrayList<List<NavKey>>,
    ) {
        val navigator = Navigator(backStack)
        val baseProvider = entryProvider<NavKey> {
            entry<Screen.Chat> { key ->
                ChatPage(
                    id = Uuid.parse(key.id),
                    text = key.text,
                    files = emptyList(),
                    nodeId = key.nodeId?.let(Uuid::parse),
                    draftId = key.draftId,
                )
            }
        }
        val wrappedProvider: (NavKey) -> NavEntry<NavKey> = { route ->
            val entry = baseProvider(route)
            NavEntry<NavKey>(entry) { _: NavKey -> entry.Content() }
        }

        compose.setContent {
            val settings by f.settings.settingsFlow.collectAsStateWithLifecycle()
            val toaster = rememberToasterState()
            val tts = rememberCustomTtsState()
            val asr = rememberCustomAsrState()
            val snapshot = backStack.toList()
            LaunchedEffect(snapshot) {
                observedRoutes.add(snapshot)
            }

            SharedTransitionLayout {
                CompositionLocalProvider(
                    LocalNavController provides navigator,
                    LocalSharedTransitionScope provides this,
                    LocalSettings provides settings,
                    LocalToaster provides toaster,
                    LocalTTSState provides tts,
                    LocalASRState provides asr,
                ) {
                    MaterialTheme {
                        NavDisplay(
                            backStack = backStack,
                            entryDecorators = listOf(
                                rememberSaveableStateHolderNavEntryDecorator(),
                                rememberViewModelStoreNavEntryDecorator(),
                            ),
                            onBack = { backStack.removeLastOrNull() },
                            entryProvider = wrappedProvider,
                        )
                    }
                }
            }
        }
    }

    private suspend fun withFixture(maxRequests: Int, block: suspend (Fixture) -> Unit) {
        val f = Fixture(maxRequests)
        var primaryError: Throwable? = null
        try {
            withTimeout(60_000) {
                f.prepare()
                block(f)
                f.peer.assertHealthy()
            }
        } catch (t: Throwable) {
            primaryError = t
            throw t
        } finally {
            try {
                withContext(NonCancellable) { f.close() }
            } catch (closeErr: Throwable) {
                if (primaryError != null) primaryError.addSuppressed(closeErr) else throw closeErr
            }
        }
    }

    private class Fixture(maxRequests: Int) {
        private val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        private val cache = targetContext.cacheDir
        private val directory = File(cache, "chatpage-flow-${Uuid.random()}").apply { mkdirs() }
        val context = StorageOnlyApplication(targetContext, directory)
        val peer = MockStreamingOpenAiPeer(maxRequests)
        private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
        private val dormantScope = AppScope().apply { cancel() }
        private val activeScope = AppScope()
        val model = Model(
            modelId = "synthetic-stream-model",
            displayName = "Synthetic Stream",
            inputModalities = listOf(Modality.TEXT),
            abilities = emptyList(),
        )
        val assistant = Assistant(
            name = "Synthetic AI",
            chatModelId = model.id,
            systemPrompt = "Synthetic prompt",
            streamOutput = true,
            localTools = emptyList(),
            enableMemory = false,
            enableWebSearch = false,
            enableRecentChatsReference = false,
            orbisBodyEnabled = false,
        )
        val settings = SettingsStore(context, dormantScope).also { store ->
            store.settingsFlow.value = Settings(
                init = false,
                assistantId = assistant.id,
                assistants = listOf(assistant),
                chatModelId = model.id,
                fastModelId = model.id,
                aiGlobalObservation = false,
                providers = listOf(
                    ProviderSetting.OpenAI(
                        name = "LoopbackStream",
                        baseUrl = "http://127.0.0.1:${peer.port}/v1",
                        apiKey = "",
                        models = listOf(model),
                    )
                ),
                enableSuggestion = false,
                mcpServers = emptyList(),
                searchServices = emptyList(),
                modeInjections = emptyList(),
                lorebooks = emptyList(),
                ttsProviders = emptyList(),
                networkSetting = NetworkSetting(enableAutoRetry = false),
            )
        }
        private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE message_fts (text TEXT, node_id TEXT, message_id TEXT, conversation_id TEXT, title TEXT, update_at TEXT)")
                }
            }).build()
        private val files = FilesManager(context, FilesRepository(database.managedFileDao()), dormantScope)
        private val soundEffects = SoundEffectPlayer(context)
        private val ttsManager = TTSManager(context)
        private val fts = MessageFtsManager(database)
        val repository = ConversationRepository(database.conversationDao(), database.messageNodeDao(), database.favoriteDao(), database, files, fts)
        private val favoriteRepository = FavoriteRepository(database.favoriteDao())
        private val folderRepository = FolderRepository(database.folderDao(), database.conversationDao())
        val compactionRepo = OrbisCompactionRepository(database, fts)
        private val memory = MemoryRepository(database.memoryDao())
        private val localMemory = me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRepository(database)
        private val manager = ProviderManager(client, context)
        private val workspaceManager = WorkspaceManager(File(directory, "workspace"))
        private val workspace = WorkspaceRepository(database.workspaceDao(), workspaceManager, RootfsInstaller(workspaceManager), settings)
        private val mcp = McpManager(settings, dormantScope, files)
        private val bus = AppEventBus()
        private val tools = ChatToolFactory(
            JsonInstant, memory, repository,
            LocalTools(context, bus, ttsManager, settings), mcp, SkillManager(context, settings), workspace, context,
            settingsStore = settings,
        )
        private val bodyRepo = BodyRepository(object : me.rerere.rikkahub.data.orbis.activities.ActivityStorage {
            private var saved: String? = null
            override fun read() = saved
            override fun write(text: String) { saved = text }
        }) { BodyClock("synthetic", 0, 1_000_000) }
        private val bodyRuntime = BodyStatusRuntime(activeScope, { BodyStatusOptions(false, false) }, { bodyRepo })
        val service = ChatService(
            context, activeScope, bus, settings, repository, memory,
            GenerationLoop(
                context, manager, JsonInstant, bodyStatus = bodyRuntime,
                localMemory = me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRuntime(database, localMemory, settings),
            ),
            TranslationHandler(manager),
            TemplateTransformer(PebbleEngine.Builder().loader(AssistantTemplateLoader(settings)).autoEscaping(false).build(), settings),
            manager, tools, mcp, files, workspace, folderRepository,
            compactionRepo, client, bodyStatus = bodyRuntime,
        )
        private val updateChecker = UpdateChecker(client, dormantScope)
        private val isolatedKoin = run {
            if (GlobalContext.getOrNull() != null) stopKoin()
            startKoin {
                modules(module {
                    single<Application> { context }
                    single<Context> { context }
                    single<AppScope> { activeScope }
                    single<SettingsStore> { settings }
                    single<ConversationRepository> { repository }
                    single<FolderRepository> { folderRepository }
                    single<FavoriteRepository> { favoriteRepository }
                    single<ChatService> { service }
                    single<UpdateChecker> { updateChecker }
                    single<FilesManager> { files }
                    single<WorkspaceRepository> { workspace }
                    single<McpManager> { mcp }
                    single<SoundEffectPlayer> { soundEffects }
                    single<OkHttpClient> { client }
                    single<TTSManager> { ttsManager }
                    viewModel<ChatVM> { params ->
                        ChatVM(
                            id = params.get(),
                            context = get(),
                            settingsStore = get(),
                            conversationRepo = get(),
                            chatService = get(),
                            updateChecker = get(),
                            filesManager = get(),
                            favoriteRepository = get(),
                        )
                    }
                    viewModelOf(::ChatDrawerVM)
                })
            }
        }

        val convAId = Uuid.random()
        val summaryMsgId = Uuid.random()
        val fixedSummaryTime = LocalDateTime(2026, 12, 10, 8, 0, 0)
        val fixedT1 = LocalDateTime(2026, 12, 11, 20, 15, 30)
        val fixedT2 = LocalDateTime(2026, 12, 11, 20, 16, 10)

        suspend fun prepare() {
            val summaryMsg = UIMessage(
                id = summaryMsgId,
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Text(
                        text = "旧上下文压缩摘要正文",
                        metadata = buildJsonObject { put(COMPACTION_SUMMARY_MARKER, JsonPrimitive(true)) },
                    )
                ),
                createdAt = fixedSummaryTime,
            )
            val u1 = UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("前文用户消息")),
                createdAt = fixedT1,
            )
            val a1 = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("前文助手回复")),
                createdAt = fixedT2,
            )
            val createdAt = Instant.now().minusSeconds(7200)
            repository.insertConversation(
                Conversation(
                    id = convAId,
                    assistantId = assistant.id,
                    title = "原窗口固定标题",
                    messageNodes = listOf(summaryMsg.toMessageNode(), u1.toMessageNode(), a1.toMessageNode()),
                    createAt = createdAt,
                    updateAt = createdAt,
                    compactionEpoch = 1L,
                )
            )
        }

        suspend fun awaitGenerationIdle(
            conversationId: Uuid,
            expectedUserText: String,
            expectedAssistantText: String,
        ) {
            withTimeout(20_000) {
                while (true) {
                    val snap = service.getDisplayedConversationSnapshot(conversationId)
                    val job = service.getGenerationJobStateFlow(conversationId).first()
                    val hasUser = snap.currentMessages.any { it.role == MessageRole.USER && it.toText().contains(expectedUserText) }
                    val hasReply = snap.currentMessages.any { it.role == MessageRole.ASSISTANT && it.toText().contains(expectedAssistantText) }
                    if (job == null && hasUser && hasReply) break
                    delay(40)
                }
            }
        }

        suspend fun close() {
            peer.releaseHeldStreamTail.countDown()
            withContext(Dispatchers.Main) {
                service.cleanup()
                activeScope.cancel()
            }
            withTimeout(15_000) { activeScope.coroutineContext[Job]?.join() }
            val runtimeJobs = withContext(Dispatchers.Main) {
                listOf(
                    OrbisVideoCallRuntime::class.java,
                    OrbisVoiceCallRuntime::class.java,
                    me.rerere.rikkahub.data.orbis.body.BodyDriveHost::class.java,
                    me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinels::class.java,
                ).mapNotNull { type ->
                    val field = type.getDeclaredField("instance").apply { isAccessible = true }
                    val inst = field.get(null) ?: return@mapNotNull null
                    val owner = type.getDeclaredField("context").apply { isAccessible = true }.get(inst)
                    if (owner !== context) return@mapNotNull null
                    val scope = type.getDeclaredField("scope").apply { isAccessible = true }.get(inst) as CoroutineScope
                    scope.cancel()
                    field.set(null, null)
                    scope.coroutineContext[Job]
                }
            }
            withTimeout(15_000) { runtimeJobs.forEach { it.join() } }
            val boundaryType = me.rerere.rikkahub.data.orbis.boundary.BoundaryHost::class.java
            val boundaryField = boundaryType.getDeclaredField("instance").apply { isAccessible = true }
            boundaryField.get(null)?.let { host ->
                val ledger = boundaryType.getDeclaredField("file").apply { isAccessible = true }.get(host) as AtomicFile
                if (ledger.baseFile.canonicalPath.startsWith(context.filesDir.canonicalPath + File.separator)) {
                    (boundaryType.getDeclaredField("timer").apply { isAccessible = true }.get(host) as java.util.concurrent.ScheduledExecutorService).shutdownNow()
                    boundaryField.set(null, null)
                }
            }
            if (GlobalContext.getOrNull() === isolatedKoin.koin) stopKoin()
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
            peer.close()
            database.close()
            check(directory.canonicalFile.parentFile == cache.canonicalFile && directory.name.startsWith("chatpage-flow-"))
            directory.walkTopDown().forEach { check(!Files.isSymbolicLink(it.toPath())) }
            directory.deleteRecursively()
        }
    }

    /** Loopback-only mock OpenAI server supporting concurrent SSE streaming with controlled mid-stream pause. */
    private class MockStreamingOpenAiPeer(private val maxRequests: Int) : Closeable {
        private val socket = ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        val port = socket.localPort
        val requests = AtomicInteger()
        val streamRequests = AtomicInteger()
        val titleRequests = AtomicInteger()
        val holdAfterFirstChunkOnNextStream = AtomicBoolean(false)
        val firstChunkSent = CompletableDeferred<Unit>()
        val releaseHeldStreamTail = CountDownLatch(1)
        private val stopped = AtomicBoolean(false)
        private val failure = AtomicReference<Throwable?>()
        private val activeHandlers = CopyOnWriteArrayList<Thread>()

        private val acceptor = thread(name = "chatpage-mock-accept", isDaemon = true) {
            try {
                while (!stopped.get()) {
                    val conn = socket.accept()
                    val handler = thread(name = "chatpage-mock-conn", isDaemon = true) {
                        handleConnection(conn)
                    }
                    activeHandlers.add(handler)
                }
            } catch (error: Throwable) {
                if (!(stopped.get() && error is SocketException)) failure.set(error)
            }
        }

        private fun handleConnection(conn: java.net.Socket) {
            try {
                conn.use { s ->
                    s.soTimeout = 15_000
                    val input = s.getInputStream().buffered()
                    fun readLine(): String {
                        val sb = StringBuilder()
                        while (true) {
                            val ch = input.read()
                            check(ch >= 0 && sb.length < 8192)
                            if (ch == 10) return sb.toString().trimEnd('\r')
                            sb.append(ch.toChar())
                        }
                    }
                    readLine()
                    val headers = generateSequence { readLine().takeIf { it.isNotEmpty() } }.toList()
                    val len = headers.single { it.startsWith("Content-Length:", true) }.substringAfter(':').trim().toInt()
                    val bodyText = input.readNBytes(len).toString(Charsets.UTF_8)
                    val reqNo = requests.incrementAndGet()
                    check(reqNo <= maxRequests) { "Unexpected request count $reqNo > $maxRequests" }
                    val json = Json.parseToJsonElement(bodyText).jsonObject
                    val streaming = (json["stream"] as? JsonPrimitive)?.booleanOrNull == true
                    val isTitleReq = !streaming && (
                        bodyText.contains("title", ignoreCase = true) ||
                            json["messages"]?.jsonArray?.size == 1
                        )

                    val out = s.getOutputStream()
                    if (isTitleReq) {
                        titleRequests.incrementAndGet()
                        val msgJson = buildJsonObject {
                            put("role", JsonPrimitive("assistant"))
                            put("content", JsonPrimitive("合成内容生成的新标题"))
                        }
                        val respBytes = """{"id":"t$reqNo","object":"chat.completion","created":1,"model":"synthetic-stream-model","choices":[{"index":0,"message":$msgJson,"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""".toByteArray()
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(respBytes)
                        out.flush()
                        return
                    }

                    if (streaming) {
                        streamRequests.incrementAndGet()
                        val shouldHold = holdAfterFirstChunkOnNextStream.compareAndSet(true, false)
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n".toByteArray())
                        val firstDelta = buildJsonObject {
                            put("role", JsonPrimitive("assistant"))
                            put("content", JsonPrimitive(if (shouldHold) "首段流式输出-" else "流式片段-"))
                        }
                        out.write(("data: " + """{"id":"s$reqNo","object":"chat.completion.chunk","choices":[{"index":0,"delta":$firstDelta,"finish_reason":null}]}""" + "\n\n").toByteArray())
                        out.flush()
                        if (shouldHold) {
                            firstChunkSent.complete(Unit)
                            releaseHeldStreamTail.await(15, TimeUnit.SECONDS)
                        }
                        val tailDelta = buildJsonObject {
                            put("content", JsonPrimitive("流式完成回复#$reqNo"))
                        }
                        try {
                            out.write(("data: " + """{"id":"s$reqNo","object":"chat.completion.chunk","choices":[{"index":0,"delta":$tailDelta,"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n").toByteArray())
                            out.flush()
                        } catch (_: IOException) {
                            // Client cancelled Stream 1 when mid-stream HumanContinuationLane interrupted it.
                        }
                    } else {
                        val msgJson = buildJsonObject {
                            put("role", JsonPrimitive("assistant"))
                            put("content", JsonPrimitive("非流式完成回复#$reqNo"))
                        }
                        val respBytes = """{"id":"m$reqNo","object":"chat.completion","created":1,"model":"synthetic-stream-model","choices":[{"index":0,"message":$msgJson,"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""".toByteArray()
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(respBytes)
                        out.flush()
                    }
                }
            } catch (error: Throwable) {
                if (!(stopped.get() || error is SocketException || error is IOException)) {
                    failure.set(error)
                }
            }
        }

        fun assertHealthy() { failure.get()?.let { throw AssertionError("Mock peer failed", it) } }

        override fun close() {
            stopped.set(true)
            releaseHeldStreamTail.countDown()
            runCatching { socket.close() }
            acceptor.join(5_000)
            activeHandlers.forEach { it.join(3_000) }
        }
    }

    private class MemoryPrefs : SharedPreferences {
        private val map = mutableMapOf<String, Any>()
        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?) = apply { if (key != null && value != null) map[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { if (key != null) map[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) map[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) map[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) map[key] = value }
            override fun remove(key: String?) = apply { if (key != null) map.remove(key) }
            override fun clear() = apply { map.clear() }
            override fun commit(): Boolean = true
            override fun apply() {}
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private class StorageOnlyApplication(base: Context, private val owned: File) : Application() {
        private val prefs = mutableMapOf<String, MemoryPrefs>()
        init { attachBaseContext(base) }
        override fun getApplicationContext(): Context = this
        override fun getDataDir(): File = owned
        override fun getFilesDir(): File = File(owned, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(owned, "cache").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(owned, "no_backup").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = error("Persistent DB forbidden")
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            prefs.getOrPut(name) { MemoryPrefs() }
        override fun startService(service: Intent): ComponentName? = service.component
        override fun startForegroundService(service: Intent): ComponentName? = service.component
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean = false
        override fun startActivity(intent: Intent) { error("Activity start forbidden") }
        override fun sendBroadcast(intent: Intent) {}
        override fun sendBroadcast(intent: Intent, receiverPermission: String?) {}
    }
}
