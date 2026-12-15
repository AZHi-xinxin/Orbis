package me.rerere.rikkahub.data.orbis.tabletop

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.*
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.TranslationHandler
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
import me.rerere.rikkahub.data.orbis.OrbisEventBinding
import me.rerere.rikkahub.data.orbis.OrbisIncomingEvent
import me.rerere.rikkahub.data.orbis.body.BodyClock
import me.rerere.rikkahub.data.orbis.body.BodyRepository
import me.rerere.rikkahub.data.orbis.body.BodyStatusOptions
import me.rerere.rikkahub.data.orbis.body.BodyStatusRuntime
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.OrbisCompactionRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.pages.chat.orbisCallTimeline
import me.rerere.rikkahub.ui.pages.chat.orbisGameArchiveTimeline
import me.rerere.rikkahub.ui.pages.orbis.OrbisGatewayBinding
import me.rerere.rikkahub.ui.pages.orbis.handleTabletopArchiveBridgeAction
import me.rerere.rikkahub.ui.pages.orbis.parseOrbisGatewayDirectory
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.tts.provider.TTSManager
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

class TabletopArchiveDeviceTest {
    private fun fixture(block: suspend (Application) -> Unit) = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        check(base.packageName == "org.orbis.agent.bodylab")
        val name = "game-archive-test-" + UUID.randomUUID()
        val root = File(base.cacheDir, name).apply { mkdirs() }
        val noBackup = File(root, "no-backup").apply { mkdirs() }
        val context = object : Application() {
            init { attachBaseContext(base) }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = root
            override fun getNoBackupFilesDir() = noBackup
            override fun getSharedPreferences(unused: String, mode: Int) = base.getSharedPreferences(name, mode)
        }
        try {
            block(context)
        } finally {
            root.deleteRecursively()
            base.deleteSharedPreferences(name)
        }
    }

    private fun event(room: String, id: String) =
        UIMessage.user("本局提醒").copy(orbisEvent = OrbisEventMetadata(id, "tabletop.ai.chat", "$room:ended:1:0", 0))

    private fun reply(text: String) =
        UIMessage.assistant(text).copy(finishedAt = LocalDateTime(2026, 11, 18, 1, 0))

    @Test
    fun allEightGameKindsPersistReloadQueryAndProjectOnlyOwnedTurns() = fixture { ctx ->
        for (game in listOf("tabletop", "werewolf", "undercover", "drawguess", "heartprison", "uno", "mahjong", "doudizhu")) {
            val room = "room-$game"
            val start = event(room, "start-$game")
            val play = reply("行动-$game")
            val ordinary = UIMessage.user("明天去散步")
            val end = event(room, "end-$game")
            val summary = reply("总结-$game")
            val messages = listOf(start, play, ordinary, end, summary)
            val store = TabletopArchiveStore(ctx)
            assertTrue(store.save("ai", "chat", room, game, messages, "end-$game"))
            assertTrue(store.save("ai", "chat", room, game, messages, "end-$game"))
            val restored = TabletopArchiveStore(ctx)
            val idx = restored.indexes("ai").single { it.game == game }
            assertEquals(3, idx.sourceDigests.size)
            val report = gameArchiveContextReport(ctx, "ai", "chat", messages, null) { true }
            assertEquals(3, report["excluded_game_messages"]!!.jsonPrimitive.int)
            assertEquals(5, report["retained_chat_messages"]!!.jsonPrimitive.int)
            assertEquals(2, report["after_game_projection_messages"]!!.jsonPrimitive.int)
            assertEquals(listOf(ordinary.id, summary.id), gameArchiveProjection(ctx, "ai", "chat", messages).map { it.id })
            assertEquals(messages, gameArchiveProjection(ctx, "other", "chat", messages))
            assertTrue(restored.query("ai", idx.id)["source"]!!.jsonPrimitive.content.contains("行动-$game"))
            assertEquals(3, restored.query("ai", idx.id, humanView = true)["messages"]!!.jsonArray.size)
            assertTrue(runCatching { restored.query("other", idx.id) }.isFailure)
        }
        assertEquals(8, TabletopArchiveStore(ctx).indexes("ai").size)
    }

    @Test
    fun disabledIncompleteEditedAndCorruptRecordsLeaveContextIntact() = fixture { ctx ->
        val start = event("room", "start")
        val end = event("room", "end")
        val summary = reply("完整总结")
        val messages = listOf(start, reply("行动"), end, summary)
        val store = TabletopArchiveStore(ctx)
        store.setEnabled(false)
        assertFalse(store.save("ai", "chat", "room", "tabletop", messages, "end"))
        store.setEnabled(true)
        assertFalse(store.save("ai", "chat", "room", "tabletop", messages.dropLast(1), "end"))
        assertTrue(store.save("ai", "chat", "room", "tabletop", messages, "end"))
        val edited = messages.toMutableList().apply { set(1, reply("人类编辑过的行动").copy(id = messages[1].id)) }
        assertEquals(edited, gameArchiveProjection(ctx, "ai", "chat", edited))
        val report = gameArchiveContextReport(ctx, "ai", "chat", edited, null) { true }
        assertEquals(0, report["excluded_game_messages"]!!.jsonPrimitive.int)
        assertEquals("source_changed", report["records"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content)
        val index = ctx.filesDir.walkTopDown().single { it.extension == "index" }
        index.writeText("broken")
        assertEquals(messages, gameArchiveProjection(ctx, "ai", "chat", messages))
    }

    @Test
    fun stuckUndercoverRecoveryPersistsOnceQueriesOriginalsAndExcludesFromContext() = fixture { ctx ->
        val ai = "11111111-1111-4111-8111-111111111111"
        val chat = "33333333-3333-4333-8333-333333333333"
        val room = "abcdef0123456789abcdef0123456789"
        val sourceTag = "tabletop.$ai.$chat"
        val turn1 = UIMessage.user("【Orbis 谁是卧底回合提醒】第1轮").copy(orbisEvent = OrbisEventMetadata("r1", sourceTag, "$room:cycle:1:0", 1000L))
        val play1 = reply("我描述这是一种水果。")
        val endNotice = UIMessage.user("【Orbis 谁是卧底结束通知】平民阵营获胜").copy(orbisEvent = OrbisEventMetadata("end-0", sourceTag, "$room:ended:9:0", 2000L))
        val ordinaryAfter = UIMessage.user("刚才那局太刺激了")
        val ordinaryReply = reply("是啊，最后险胜！")
        val messages = listOf(turn1, play1, endNotice, ordinaryAfter, ordinaryReply)

        // Seed legacy 3.0.4 stuck archive-pending entry in SharedPreferences
        val prefs = ctx.getSharedPreferences("tabletop-assistant-chats-v1", 0)
        prefs.edit()
            .putBoolean("summary-request:$ai:$room", true)
            .putString("archive-pending:$ai:$room", buildJsonObject {
                put("record", "end-0"); put("game", "undercover"); put("assistant", ai); put("room", room)
                put("status", "summary_pending"); put("message", "尚未确认原助手完成本局总结（unknown）；原文保留。")
            }.toString())
            .commit()

        val store = TabletopArchiveStore(ctx)
        val generatingInbox = me.rerere.rikkahub.data.orbis.OrbisInboxState(events = listOf(
            me.rerere.rikkahub.data.orbis.OrbisInboxEvent(id = "end-0", eventId = "$room:ended:9:0", source = sourceTag, text = "", wake = true, assistantId = ai, conversationId = chat, receivedAt = 2000L, state = "generating")
        ))
        assertFalse(store.pending(ai, generatingInbox) { true }.pending.single().jsonObject["recoverable"]!!.jsonPrimitive.boolean)
        val unknownInbox = me.rerere.rikkahub.data.orbis.OrbisInboxState(events = listOf(
            me.rerere.rikkahub.data.orbis.OrbisInboxEvent(id = "end-0", eventId = "$room:ended:9:0", source = sourceTag, text = "", wake = true, assistantId = ai, conversationId = chat, receivedAt = 2000L, state = "unknown")
        ))
        val pendingBefore = store.pending(ai, unknownInbox) { true }.pending
        assertEquals(1, pendingBefore.size)
        assertTrue(pendingBefore.single().jsonObject["recoverable"]!!.jsonPrimitive.boolean)
        assertEquals("unknown", pendingBefore.single().jsonObject["event_state"]!!.jsonPrimitive.content)

        // Manual recovery works even if global auto-summary toggle was turned off, without changing it
        store.setEnabled(false)
        val extracted = checkNotNull(gameArchiveRecoverySource(messages, room, "end-0", hasHostEndingEvidence = true, assistant = ai, conversation = chat))

        // Defense-in-depth: saveRecovered MUST reject stale 3-message snapshot if a concurrent retry appended 2 more room messages!
        val retryEnd = UIMessage.user("重试结束").copy(orbisEvent = OrbisEventMetadata("end-1", sourceTag, "$room:ended:9:1", 3000L))
        val retrySummary = reply("原助手刚完成的总结")
        val withConcurrentRetry = messages + listOf(retryEnd, retrySummary)
        assertNull(
            "saveRecovered must reject stale snapshot when room gained new messages",
            store.saveRecovered(ai, chat, room, "undercover", withConcurrentRetry, extracted.sourceDigests, extracted.anchor.id.toString(), "不应落盘的旧摘要"),
        )
        assertTrue(store.indexes(ai).isEmpty())

        // Clean save on unmodified room (with ordinary chat intact) succeeds & is idempotent on repeat
        val savedId1 = checkNotNull(store.saveRecovered(ai, chat, room, "undercover", messages, extracted.sourceDigests, extracted.anchor.id.toString(), "恢复总结：六人纯 AI 谁是卧底平民获胜。"))
        val savedId2 = checkNotNull(store.saveRecovered(ai, chat, room, "undercover", messages, extracted.sourceDigests, extracted.anchor.id.toString(), "第二次不应覆盖或产生第二份摘要"))
        assertEquals(savedId1, savedId2)
        assertFalse("Manual recovery must not flip global auto-summary toggle", store.enabled())
        assertEquals(1, store.indexes(ai).size)
        assertEquals("恢复总结：六人纯 AI 谁是卧底平民获胜。", store.indexes(ai).single().summaryText)
        assertTrue("Pending list must clear once archived", store.pending(ai, null) { true }.pending.isEmpty())

        // Reload from disk and verify projection, context report, branch-edit protection, and AI/human queries
        val reloaded = TabletopArchiveStore(ctx)
        val idx = reloaded.indexes(ai).single()
        assertTrue(idx.isRecovered)
        assertEquals(3, idx.sourceDigests.size)

        val projected = gameArchiveProjection(ctx, ai, chat, messages)
        assertEquals(3, projected.size)
        assertTrue(projected[0].toText().contains("本局记录已恢复归档"))
        assertTrue(projected[0].toText().contains("orbis_game_record"))
        assertEquals(ordinaryAfter.id, projected[1].id)
        assertEquals(ordinaryReply.id, projected[2].id)

        // Switching middle bubble to a new-ID edited version or deleting it immediately disables exclusion & folding!
        val switchedMessages = listOf(turn1, reply("新分支：选择蓝色"), endNotice, ordinaryAfter, ordinaryReply)
        assertEquals("source_changed", archiveProjectionReason(switchedMessages, idx))
        assertEquals(switchedMessages, gameArchiveProjection(ctx, ai, chat, switchedMessages))
        val switchedNodes = switchedMessages.map { it.toMessageNode() }
        assertEquals(0, orbisGameArchiveTimeline(switchedNodes, orbisCallTimeline(switchedNodes, true), listOf(idx), true).count { it.gameArchive != null })
        val deletedMessages = listOf(turn1, endNotice, ordinaryAfter, ordinaryReply)
        assertEquals("source_changed", archiveProjectionReason(deletedMessages, idx))
        assertEquals(deletedMessages, gameArchiveProjection(ctx, ai, chat, deletedMessages))
        // Switching back to original branch re-enables cleanly
        assertEquals("ready_to_exclude", archiveProjectionReason(messages, idx))

        val report = gameArchiveContextReport(ctx, ai, chat, messages, null) { true }
        assertEquals(5, report["retained_chat_messages"]!!.jsonPrimitive.int)
        assertEquals(3, report["excluded_game_messages"]!!.jsonPrimitive.int)
        assertEquals(3, report["after_game_projection_messages"]!!.jsonPrimitive.int)
        assertEquals("ready_to_exclude", report["records"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content)
        assertTrue(report["pending_archives"]!!.jsonArray.isEmpty())

        val aiQuery = reloaded.query(ai, idx.id)
        assertTrue(aiQuery["source"]!!.jsonPrimitive.content.contains("我描述这是一种水果"))
        assertTrue(aiQuery["summary"]!!.jsonPrimitive.content.contains("平民获胜"))
        val humanQuery = reloaded.query(ai, idx.id, humanView = true)
        assertEquals(3, humanQuery["messages"]!!.jsonArray.size)
        assertTrue(runCatching { reloaded.query("other", idx.id) }.isFailure)
    }

    @Test
    fun disabledAutoSummaryRestorePreservesPendingAndNativeBridgeRecoversViaRealStDirectoryBindingControls() = fixture { ctx ->
        // End-to-end real chain:
        // parseOrbisGatewayDirectory -> OrbisGatewayBinding.apply (NO local --auxiliary-no-memory saved!)
        // -> TabletopConversationHost.restore(service, repo) -> native bridge game_records & recover_game_archive
        // -> ChatService.generateTabletopRecoverySummary -> live GET /v1/models + POST /v1/chat/completions
        // -> local fake HTTP server verifying real ST aux route, zero-aux ST refusal, and ordinary provider control!
        data class CapturedRequest(val method: String, val path: String, val headers: Map<String, String>, val body: JsonObject)
        val captured = CopyOnWriteArrayList<CapturedRequest>()
        val stDirectoryWithAux = """
            {
              "object": "list",
              "data": [
                {"id": "stiller-rikka", "owned_by": "stiller-gateway"},
                {"id": "stiller-rikka--auxiliary-no-memory", "owned_by": "stiller-gateway"}
              ],
              "execution_profiles": [],
              "input_origin_contract": "st-input-origin/1",
              "busy_wait_contract": "st-busy-before-generation/1"
            }
        """.trimIndent()
        val stDirectoryZeroAux = """
            {
              "object": "list",
              "data": [
                {"id": "stiller-rikka", "owned_by": "stiller-gateway"}
              ],
              "execution_profiles": [],
              "input_origin_contract": "st-input-origin/1",
              "busy_wait_contract": "st-busy-before-generation/1"
            }
        """.trimIndent()
        val ordinaryDirectory = """
            {
              "object": "list",
              "data": [
                {"id": "ordinary-summary-model", "owned_by": "ordinary"}
              ]
            }
        """.trimIndent()
        val currentModelsResponse = java.util.concurrent.atomic.AtomicReference(stDirectoryWithAux)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverJob = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).async {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use { sock ->
                    sock.soTimeout = 10_000
                    val input = sock.getInputStream()
                    val headerBuf = StringBuilder()
                    val b = ByteArray(1)
                    while (input.read(b) == 1) {
                        headerBuf.append(b[0].toInt().toChar())
                        if (headerBuf.endsWith("\r\n\r\n")) break
                    }
                    val headerLines = headerBuf.toString().split("\r\n").filter { it.isNotEmpty() }
                    val requestParts = headerLines.firstOrNull().orEmpty().split(' ')
                    val method = requestParts.getOrNull(0).orEmpty()
                    val path = requestParts.getOrNull(1).orEmpty()
                    val headers = headerLines.drop(1).associate { line ->
                        val idx = line.indexOf(':')
                        if (idx > 0) line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim() else line.lowercase() to ""
                    }
                    val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                    val bodyBytes = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(bodyBytes, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    val bodyJson = runCatching { Json.parseToJsonElement(bodyBytes.decodeToString()).jsonObject }.getOrDefault(buildJsonObject {})
                    captured.add(CapturedRequest(method, path, headers, bodyJson))
                    val replyBytes = if (method == "GET" && path == "/v1/models") {
                        currentModelsResponse.get().toByteArray()
                    } else {
                        val modelSeen = bodyJson["model"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        buildJsonObject {
                            put("id", "chatcmpl-fixture")
                            put("object", "chat.completion")
                            put("created", 1700000000)
                            put("model", modelSeen)
                            put("choices", buildJsonArray {
                                add(buildJsonObject {
                                    put("index", 0)
                                    put("message", buildJsonObject {
                                        put("role", "assistant")
                                        put("content", "假模型恢复摘要（模型：$modelSeen）：六人纯 AI 谁是卧底平民获胜。")
                                    })
                                    put("finish_reason", "stop")
                                })
                            })
                        }.toString().toByteArray()
                    }
                    val out = sock.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${replyBytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(replyBytes)
                    out.flush()
                }
            }
        }

        val dormantScope = AppScope().also { it.cancel() }
        val activeScope = AppScope()
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false).callTimeout(10, TimeUnit.SECONDS)
            .dns { name -> check(name == "127.0.0.1"); listOf(InetAddress.getByName("127.0.0.1")) }
            .build()
        val database = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE message_fts (text TEXT, node_id TEXT, message_id TEXT, conversation_id TEXT, title TEXT, update_at TEXT)")
                }
            }).build()
        val files = FilesManager(ctx, FilesRepository(database.managedFileDao()), dormantScope)

        // Start from real OrbisGatewayBinding flow (ZERO local --auxiliary-no-memory saved!)
        val oldRoute = Model(modelId = "route-old", displayName = "旧路线", type = ModelType.CHAT)
        val initialProvider = ProviderSetting.OpenAI(
            name = "Fake ST Gateway",
            enabled = true,
            baseUrl = "http://127.0.0.1:${server.localPort}/v1",
            apiKey = "sk-fixture",
            models = listOf(oldRoute),
        )
        val initialAssistant = Assistant(name = "阿止测试", chatModelId = oldRoute.id, streamOutput = false, localTools = emptyList())
        val baseSettings = Settings(
            assistantId = initialAssistant.id,
            assistants = listOf(initialAssistant),
            chatModelId = oldRoute.id,
            providers = listOf(initialProvider),
            enableSuggestion = false,
            mcpServers = emptyList(),
            searchServices = emptyList(),
            modeInjections = emptyList(),
            lorebooks = emptyList(),
            ttsProviders = emptyList(),
            networkSetting = NetworkSetting(enableAutoRetry = false),
        )
        val selectableAliases = parseOrbisGatewayDirectory(stDirectoryWithAux)
        assertEquals(listOf("stiller-rikka"), selectableAliases)
        val boundSettings = OrbisGatewayBinding(initialAssistant, initialProvider, selectableAliases)
            .apply(baseSettings, "stiller-rikka")
        val boundProvider = boundSettings.providers.single() as ProviderSetting.OpenAI
        assertEquals(listOf("route-old", "stiller-rikka"), boundProvider.models.map { it.modelId })
        val poisonedMain = boundProvider.models.single { it.modelId == "stiller-rikka" }.copy(
            tools = setOf(BuiltInTools.Search),
            customHeaders = listOf(
                CustomHeader("X-ST-Thread-Id", "poison-thread"),
                CustomHeader("X-Session-Id", "poison-session"),
                CustomHeader("X-Orbis-Conversation-Id", "poison-conv"),
            ),
            customBodies = listOf(
                CustomBody("model", JsonPrimitive("poison-model")),
                CustomBody("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "poison-msg") }) }),
                CustomBody("tools", buildJsonArray { add(buildJsonObject { put("type", "function") }) }),
            ),
        )
        val assistant = boundSettings.assistants.single()
        val settings = SettingsStore(ctx, dormantScope).also { store ->
            store.settingsFlow.value = boundSettings.copy(
                providers = listOf(boundProvider.copy(models = listOf(oldRoute, poisonedMain)))
            )
        }
        runCatching { stopKoin() }
        startKoin {
            modules(module {
                single<FilesManager> { files }
                single<SettingsStore> { settings }
            })
        }
        val fts = MessageFtsManager(database)
        val repository = ConversationRepository(database.conversationDao(), database.messageNodeDao(), database.favoriteDao(), database, files, fts)
        val memory = MemoryRepository(database.memoryDao())
        val localMemory = me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRepository(database)
        val manager = ProviderManager(client, ctx)
        val workspaceManager = WorkspaceManager(File(ctx.filesDir, "workspace"))
        val workspace = WorkspaceRepository(database.workspaceDao(), workspaceManager, RootfsInstaller(workspaceManager), settings)
        val mcp = McpManager(settings, dormantScope, files)
        val bus = AppEventBus()
        val tools = ChatToolFactory(JsonInstant, memory, repository, LocalTools(ctx, bus, TTSManager(ctx), settings), mcp, SkillManager(ctx, settings), workspace, ctx, settingsStore = settings)
        val bodyRepo = BodyRepository(object : me.rerere.rikkahub.data.orbis.activities.ActivityStorage {
            private var saved: String? = null
            override fun read() = saved
            override fun write(text: String) { saved = text }
        }) { BodyClock("synthetic", 0, 1_000_000) }
        val bodyRuntime = BodyStatusRuntime(activeScope, { BodyStatusOptions(false, true) }, { bodyRepo })
        val service = ChatService(
            ctx, activeScope, bus, settings, repository, memory,
            GenerationLoop(ctx, manager, JsonInstant, bodyStatus = bodyRuntime, localMemory = me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRuntime(database, localMemory, settings)),
            TranslationHandler(manager),
            TemplateTransformer(PebbleEngine.Builder().loader(AssistantTemplateLoader(settings)).autoEscaping(false).build(), settings),
            manager, tools, mcp, files, workspace, FolderRepository(database.folderDao(), database.conversationDao()),
            OrbisCompactionRepository(database, fts), client, bodyStatus = bodyRuntime,
        )

        val hostField = TabletopConversationHost::class.java.getDeclaredField("instance").apply { isAccessible = true }
        hostField.set(null, null)
        try {
            val host = TabletopConversationHost.get(ctx)
            val aiId = assistant.id.toString()
            val convUuid = Uuid.random()
            val convId = convUuid.toString()
            val sourceTag = "tabletop.$aiId.$convId"
            val room1 = "11111111111111111111111111111111"
            val room2 = "22222222222222222222222222222222"

            // Seed real inbox ending events for both rooms, marked "unknown"
            service.orbisEvents.inbox.bind(setOf(sourceTag), OrbisEventBinding(aiId, convId))
            val r1Inbox = service.orbisEvents.inbox.accept(
                OrbisIncomingEvent("$room1:ended:9:0", sourceTag, "【Orbis 谁是卧底结束通知】第一局平民获胜。"),
                OrbisEventBinding(aiId, convId), 1000L, independentDelivery = true,
            ).first
            service.orbisEvents.inbox.mark(r1Inbox.id, "unknown", "interrupted_generation_no_auto_retry")
            val r2Inbox = service.orbisEvents.inbox.accept(
                OrbisIncomingEvent("$room2:ended:5:0", sourceTag, "【Orbis 谁是卧底结束通知】第二局卧底获胜。"),
                OrbisEventBinding(aiId, convId), 2000L, independentDelivery = true,
            ).first
            service.orbisEvents.inbox.mark(r2Inbox.id, "unknown", "interrupted_generation_no_auto_retry")

            val beforeChat = UIMessage.user("开局前闲聊")
            val r1Turn = UIMessage.user("【Orbis 谁是卧底回合提醒】第一局第1轮").copy(orbisEvent = OrbisEventMetadata("r1-t1", sourceTag, "$room1:cycle:1:0", 900L))
            val r1Play = reply("第一局描述：红红的苹果。")
            val r1End = UIMessage.user("【Orbis 谁是卧底结束通知】第一局平民获胜。").copy(orbisEvent = OrbisEventMetadata(r1Inbox.id, sourceTag, "$room1:ended:9:0", 1000L))
            val midChat = UIMessage.user("中间普通聊天")
            val r2Turn = UIMessage.user("【Orbis 谁是卧底回合提醒】第二局第1轮").copy(orbisEvent = OrbisEventMetadata("r2-t1", sourceTag, "$room2:cycle:1:0", 1900L))
            val r2Play = reply("第二局描述：酸酸的橘子。")
            val r2End = UIMessage.user("【Orbis 谁是卧底结束通知】第二局卧底获胜。").copy(orbisEvent = OrbisEventMetadata(r2Inbox.id, sourceTag, "$room2:ended:5:0", 2000L))
            val afterChat = UIMessage.user("结束后普通聊天")

            repository.insertConversation(
                Conversation(
                    id = convUuid,
                    assistantId = assistant.id,
                    title = "真实恢复窗口",
                    messageNodes = listOf(beforeChat, r1Turn, r1Play, r1End, midChat, r2Turn, r2Play, r2End, afterChat).map { it.toMessageNode() },
                )
            )

            // Seed stuck pending entries AND disable auto-game-summary
            val prefs = ctx.getSharedPreferences("tabletop-assistant-chats-v1", 0)
            prefs.edit()
                .putBoolean("auto-game-summary", false)
                .putString("$aiId:$room1", convId)
                .putString("game:$aiId:$room1", "undercover")
                .putBoolean("summary-request:$aiId:$room1", true)
                .putString("archive-pending:$aiId:$room1", buildJsonObject {
                    put("record", r1Inbox.id); put("game", "undercover"); put("assistant", aiId); put("room", room1)
                    put("status", "summary_pending"); put("message", "尚未确认原助手完成本局总结（unknown）；原文保留。")
                }.toString())
                .putString("$aiId:$room2", convId)
                .putString("game:$aiId:$room2", "undercover")
                .putBoolean("summary-request:$aiId:$room2", true)
                .putString("archive-pending:$aiId:$room2", buildJsonObject {
                    put("record", r2Inbox.id); put("game", "undercover"); put("assistant", aiId); put("room", room2)
                    put("status", "summary_pending"); put("message", "尚未确认原助手完成本局总结（unknown）；原文保留。")
                }.toString())
                .commit()

            // Real host.restore(service, repo) while auto-game-summary is OFF MUST keep pending entries intact!
            host.restore(service, repository)
            kotlinx.coroutines.delay(200)
            val listBefore = handleTabletopArchiveBridgeAction("game_records", buildJsonObject {}, ctx, host, service, repository, aiId)
            assertEquals("restore() with auto-summary disabled must NOT wipe pending entries", 2, listBefore["pending"]!!.jsonArray.size)
            assertTrue(listBefore["pending"]!!.jsonArray.all { it.jsonObject["recoverable"]!!.jsonPrimitive.boolean })
            assertTrue(listBefore["items"]!!.jsonArray.isEmpty())

            // Part A: Real ST binding (ZERO local --auxiliary-no-memory) discovers /v1/models and routes to stiller-rikka--auxiliary-no-memory!
            val rec1 = handleTabletopArchiveBridgeAction("recover_game_archive", buildJsonObject { put("room", room1) }, ctx, host, service, repository, aiId)
            assertTrue(rec1.toString(), rec1["ok"]!!.jsonPrimitive.boolean)
            assertEquals("archived", rec1["status"]!!.jsonPrimitive.content)
            assertEquals(listOf("GET /v1/models", "POST /v1/chat/completions"), captured.map { "${it.method} ${it.path}" })
            assertTrue("Zero /v1/host/* calls", captured.none { it.path.startsWith("/v1/host/") })
            val req1 = captured[1]
            assertEquals("stiller-rikka--auxiliary-no-memory", req1.body["model"]!!.jsonPrimitive.content)
            assertFalse("tools must not be injected", req1.body.containsKey("tools") && req1.body["tools"]!!.jsonArray.isNotEmpty())
            assertFalse("Main-chat X-ST-Thread-Id header must not be sent", "x-st-thread-id" in req1.headers)
            assertFalse("Main-chat X-Session-Id header must not be sent", "x-session-id" in req1.headers)
            assertFalse("Main-chat X-Orbis-Conversation-Id header must not be sent", "x-orbis-conversation-id" in req1.headers)
            val req1Messages = req1.body["messages"]!!.jsonArray.toString()
            assertTrue(req1Messages.contains("红红的苹果"))
            assertFalse(req1Messages.contains("poison-msg"))
            assertFalse(req1Messages.contains("开局前闲聊"))
            assertFalse(req1Messages.contains("酸酸的橘子"))

            // Repeated recovery sends 0 extra HTTP requests and keeps 1 archive
            val rec1Repeat = handleTabletopArchiveBridgeAction("recover_game_archive", buildJsonObject { put("room", room1) }, ctx, host, service, repository, aiId)
            assertEquals("already_archived", rec1Repeat["status"]!!.jsonPrimitive.content)
            assertEquals(2, captured.size)
            assertFalse("Global auto-game-summary stays off", TabletopArchiveStore(ctx).enabled())

            // Part B: Zero-auxiliary ST gateway control MUST refuse before sending any /v1/chat/completions!
            currentModelsResponse.set(stDirectoryZeroAux)
            val zeroAuxResult = runCatching {
                handleTabletopArchiveBridgeAction("recover_game_archive", buildJsonObject { put("room", room2) }, ctx, host, service, repository, aiId)
            }
            assertTrue("Zero-aux ST gateway must fail cleanly", zeroAuxResult.isFailure)
            assertTrue(zeroAuxResult.exceptionOrNull()?.message.orEmpty().contains("独立无记忆辅助线路"))
            assertEquals(
                "Zero-aux ST gateway must ONLY GET /v1/models and send ZERO /v1/chat/completions",
                listOf("GET /v1/models", "POST /v1/chat/completions", "GET /v1/models"),
                captured.map { "${it.method} ${it.path}" },
            )
            // room2 remains intact in pending
            assertEquals(1, handleTabletopArchiveBridgeAction("game_records", buildJsonObject {}, ctx, host, service, repository, aiId)["pending"]!!.jsonArray.size)

            // Part C: Explicitly configured ordinary provider stays usable & clean!
            currentModelsResponse.set(ordinaryDirectory)
            val ordinaryModel = Model(
                modelId = "ordinary-summary-model",
                displayName = "普通供应商模型",
                type = ModelType.CHAT,
                customHeaders = listOf(CustomHeader("X-Session-Id", "ordinary-session")),
                customBodies = listOf(
                    CustomBody("model", JsonPrimitive("hijacked-ordinary")),
                    CustomBody("tools", buildJsonArray { add(buildJsonObject { put("type", "function") }) }),
                ),
            )
            settings.settingsFlow.value = settings.settingsFlow.value.copy(
                orbisVoiceArchiveModelId = ordinaryModel.id,
                providers = listOf(
                    ProviderSetting.OpenAI(
                        name = "Ordinary Provider",
                        enabled = true,
                        baseUrl = "http://127.0.0.1:${server.localPort}/v1",
                        apiKey = "sk-ordinary",
                        models = listOf(ordinaryModel),
                    )
                ),
            )
            val rec2 = handleTabletopArchiveBridgeAction("recover_game_archive", buildJsonObject { put("room", room2) }, ctx, host, service, repository, aiId)
            assertTrue(rec2.toString(), rec2["ok"]!!.jsonPrimitive.boolean)
            assertEquals("archived", rec2["status"]!!.jsonPrimitive.content)
            assertEquals(5, captured.size)
            assertEquals("GET", captured[3].method)
            assertEquals("/v1/models", captured[3].path)
            val req2 = captured[4]
            assertEquals("POST", req2.method)
            assertEquals("/v1/chat/completions", req2.path)
            assertEquals("ordinary-summary-model", req2.body["model"]!!.jsonPrimitive.content)
            assertFalse("tools must not be injected on ordinary provider", req2.body.containsKey("tools") && req2.body["tools"]!!.jsonArray.isNotEmpty())
            assertFalse("x-session-id" in req2.headers)
            assertTrue(req2.body["messages"]!!.jsonArray.toString().contains("酸酸的橘子"))

            // Native bridge list now shows 0 pending, 2 recovered archives, both queryable for originals
            val listAfter = handleTabletopArchiveBridgeAction("game_records", buildJsonObject {}, ctx, host, service, repository, aiId)
            assertTrue(listAfter["pending"]!!.jsonArray.isEmpty())
            assertEquals(2, listAfter["items"]!!.jsonArray.size)
            val id1 = rec1["id"]!!.jsonPrimitive.content
            val detail1 = handleTabletopArchiveBridgeAction("game_records", buildJsonObject { put("id", id1); put("offset", 0) }, ctx, host, service, repository, aiId)
            assertEquals(3, detail1["messages"]!!.jsonArray.size)
            assertTrue(detail1["messages"]!!.jsonArray.toString().contains("红红的苹果"))
            // Part D: Real ChatService-backed disabled auto-summary loop check + late official retry upgrade on recovered archive!
            // 1) Ending already replied in real ChatService inbox while auto-game-summary is OFF -> companion loop finishes on attempt 1, pending stays preserved!
            val roomDisabled = "33333333333333333333333333333333"
            val rDisInbox = service.orbisEvents.inbox.accept(
                OrbisIncomingEvent("$roomDisabled:ended:9:0", sourceTag, "【Orbis 谁是卧底结束通知】已回复但关闭自动总结。"),
                OrbisEventBinding(aiId, convId), 3000L, independentDelivery = true,
            ).first
            service.orbisEvents.inbox.mark(rDisInbox.id, "replied")
            prefs.edit()
                .putBoolean("auto-game-summary", false)
                .putBoolean("summary-request:$aiId:$roomDisabled", true)
                .putString("archive-pending:$aiId:$roomDisabled", buildJsonObject {
                    put("record", rDisInbox.id); put("game", "undercover"); put("assistant", aiId); put("room", roomDisabled)
                    put("status", "save_pending"); put("message", "待手动恢复")
                }.toString())
                .commit()
            val archiveReplyMethod = TabletopConversationHost::class.java.getDeclaredMethod(
                "archiveReply", ChatService::class.java, String::class.java, String::class.java, String::class.java, String::class.java, kotlin.coroutines.Continuation::class.java
            ).apply { isAccessible = true }
            val disabledApi = object : TabletopGameApi {
                override val assistantId = aiId
                override val room = roomDisabled
                override val gameKind = "undercover"
                override fun pending(asAi: Boolean) = false
                override suspend fun game(path: String, body: JsonObject?, params: Map<String, String>, asAi: Boolean) =
                    buildJsonObject { put("stage", "ended"); put("phase_version", 9) }
                override suspend fun roleImage(name: String) = ""
            }
            var disAttempts = 0
            var disDone = 0
            TabletopCompanionLoop(
                api = disabledApi,
                enabled = { disAttempts < 3 },
                visible = { true },
                busy = { false },
                eventState = { service.orbisEvents.inbox.get(it)?.state },
                deliver = { _, _, _ -> fail("Must not dispatch when ending already replied"); "" },
                report = {},
                finished = { disDone++ },
                now = System::currentTimeMillis,
                pollMs = 1L,
                retryMs = 5L,
                loadEnding = { buildJsonObject { put("stage", "ended"); put("phase_version", 9) } },
                saveEnding = {},
                restoreWake = { null },
                quoteReceipt = { null },
                closed = {},
                archiveFinished = { rec ->
                    disAttempts++
                    kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Boolean> { cont ->
                        archiveReplyMethod.invoke(host, service, aiId, roomDisabled, "undercover", rec, cont)
                    }
                },
                restoreEnding = { rDisInbox.id to 0 },
            ).run()
            assertEquals("Real ChatService archiveReply with auto-summary disabled must finish loop on attempt 1", 1, disAttempts)
            assertEquals("Listener must call finished()", 1, disDone)
            assertTrue("archive-pending must stay preserved on disk", prefs.contains("archive-pending:$aiId:$roomDisabled"))
            assertFalse("archive-complete must stay false while unarchived", prefs.getBoolean("archive-complete:$aiId:$roomDisabled", false))

            // 2) Late official ending retry completing AFTER room1 was already manually recovered -> real archiveReply upgrades recovered archive cleanly!
            val r1RetryInbox = service.orbisEvents.inbox.accept(
                OrbisIncomingEvent("$room1:ended:9:1", sourceTag, "【Orbis 谁是卧底结束通知】第一局重试结束。"),
                OrbisEventBinding(aiId, convId), 4000L, independentDelivery = true,
            ).first
            service.orbisEvents.inbox.mark(r1RetryInbox.id, "replied")
            val r1RetryEnd = UIMessage.user("【Orbis 谁是卧底结束通知】第一局重试结束。").copy(orbisEvent = OrbisEventMetadata(r1RetryInbox.id, sourceTag, "$room1:ended:9:1", 4000L))
            val r1OfficialSummary = reply("原助手第一局重试完成的正式总结。")
            val currentConv = checkNotNull(repository.getConversationById(convUuid))
            repository.updateConversation(currentConv.copy(messageNodes = currentConv.messageNodes + listOf(r1RetryEnd.toMessageNode(), r1OfficialSummary.toMessageNode())))
            val reconciled = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Boolean> { cont ->
                archiveReplyMethod.invoke(host, service, aiId, room1, "undercover", r1RetryInbox.id, cont)
            }
            assertTrue(reconciled)
            val storeNow = TabletopArchiveStore(ctx)
            val upgradedR1 = storeNow.indexes(aiId).single { it.room == room1 }
            assertFalse("Recovered archive must be superseded by official ending summary", upgradedR1.isRecovered)
            assertEquals("原助手第一局重试完成的正式总结。", upgradedR1.summaryText)
            assertEquals(4, upgradedR1.sourceDigests.size)
            val latestMessages = checkNotNull(repository.getConversationById(convUuid)).currentMessages
            assertEquals("ready_to_exclude", archiveProjectionReason(latestMessages, upgradedR1))
        } finally {
            hostField.set(null, null)
            runCatching { server.close() }
            runCatching { serverJob.cancelAndJoin() }
            runCatching { stopKoin() }
            runCatching { activeScope.cancel() }
            runCatching { database.close() }
        }
    }

    @Test
    fun lateEndingRetryAndDisabledAutoSummaryLifecycleStayCleanAndConsistent() = fixture { ctx ->
        val hostField = TabletopConversationHost::class.java.getDeclaredField("instance").apply { isAccessible = true }
        hostField.set(null, null)
        try {
            val host = TabletopConversationHost.get(ctx)
            val store = TabletopArchiveStore(ctx)
            val prefs = ctx.getSharedPreferences("tabletop-assistant-chats-v1", 0)
            val ai = "11111111-1111-4111-8111-111111111111"
            val conv = "33333333-3333-4333-8333-333333333333"
            val tag = "tabletop.$ai.$conv"

            // Case 1: Already-in-flight official ending retry landing AFTER manual recovery already persisted
            val roomLate = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            val turn = UIMessage.user("回合").copy(orbisEvent = OrbisEventMetadata("t1", tag, "$roomLate:cycle:1:0", 1000L))
            val play = reply("第一轮发言")
            val end0 = UIMessage.user("旧结束通知").copy(orbisEvent = OrbisEventMetadata("e0", tag, "$roomLate:ended:9:0", 2000L))
            val ordinary = UIMessage.user("穿插闲聊")
            val beforeRetry = mutableListOf(turn, play, end0, ordinary)
            val captured = checkNotNull(gameArchiveRecoverySource(beforeRetry, roomLate, "e0", true, ai, conv))
            val recoveredId = checkNotNull(store.saveRecovered(ai, conv, roomLate, "undercover", beforeRetry, captured.sourceDigests, captured.anchor.id.toString(), "手动恢复摘要", 3000L))
            assertEquals(1, store.indexes(ai).size)
            assertEquals("ready_to_exclude", archiveProjectionReason(beforeRetry, store.indexes(ai).single()))

            // Official ending retry finishes later and calls store.save(...)
            val end1 = UIMessage.user("重试结束通知").copy(orbisEvent = OrbisEventMetadata("e1", tag, "$roomLate:ended:9:1", 4000L))
            val origSummary = reply("原助手重试成功的正式总结")
            beforeRetry.add(end1)
            beforeRetry.add(origSummary)
            assertTrue(store.save(ai, conv, roomLate, "undercover", beforeRetry, "e1", requireAutoEnabled = true))

            // Exactly 1 archive, upgraded to official summary, ready_to_exclude, 2 projected messages (ordinary + 1 summary), all 4 turns queryable!
            assertEquals(1, store.indexes(ai).size)
            val upgraded = store.indexes(ai).single()
            assertEquals(recoveredId, upgraded.id)
            assertFalse("Upgraded archive must replace recovered anchor with official summary", upgraded.isRecovered)
            assertEquals("原助手重试成功的正式总结", upgraded.summaryText)
            assertEquals(4, upgraded.sourceDigests.size)
            assertEquals("ready_to_exclude", archiveProjectionReason(beforeRetry, upgraded))
            val projected = gameArchiveProjection(ctx, ai, conv, beforeRetry)
            assertEquals(listOf(ordinary.id, origSummary.id), projected.map { it.id })
            assertTrue(projected[1].toText().contains("orbis_game_record"))
            assertEquals(4, store.query(ai, upgraded.id, humanView = true)["messages"]!!.jsonArray.size)

            // Case 2: Queued / un-dispatched ending retry is blocked by accepts() and prepareWake() once archived!
            val stubApi = object : TabletopGameApi {
                override val assistantId = ai
                override val room = roomLate
                override val gameKind = "undercover"
                override fun pending(asAi: Boolean) = false
                override suspend fun game(path: String, body: JsonObject?, params: Map<String, String>, asAi: Boolean) =
                    buildJsonObject { put("stage", "ended"); put("phase_version", 9) }
                override suspend fun roleImage(name: String) = ""
            }
            host.bind(stubApi, conv, "原窗口")
            prefs.edit().putBoolean("archive-complete:$ai:$roomLate", true).commit()
            val queuedEnding = me.rerere.rikkahub.data.orbis.OrbisInboxEvent(
                id = "e2", eventId = "$roomLate:ended:9:2", source = tag, text = "延迟重试",
                wake = true, assistantId = ai, conversationId = conv, receivedAt = 5000L, state = "accepted",
            )
            assertFalse("accepts() must reject ending event after archive-complete", host.accepts(queuedEnding))
            assertFalse("prepareWake() must reject ending event after archive exists", host.prepareWake(queuedEnding))

            // Case 3: Ending already replied + user disabled auto-game-summary -> companion loop finishes cleanly in 1 attempt while preserving archive-pending!
            val roomDisabled = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
            store.setEnabled(false)
            prefs.edit()
                .putBoolean("summary-request:$ai:$roomDisabled", true)
                .putString("archive-pending:$ai:$roomDisabled", buildJsonObject {
                    put("record", "r-dis"); put("game", "undercover"); put("assistant", ai); put("room", roomDisabled)
                    put("status", "save_pending"); put("message", "待手动恢复")
                }.toString())
                .commit()
            val archiveReplyMethod = TabletopConversationHost::class.java.getDeclaredMethod(
                "archiveReply", ChatService::class.java, String::class.java, String::class.java, String::class.java, String::class.java, kotlin.coroutines.Continuation::class.java
            ).apply { isAccessible = true }
            val disabledApi = object : TabletopGameApi {
                override val assistantId = ai
                override val room = roomDisabled
                override val gameKind = "undercover"
                override fun pending(asAi: Boolean) = false
                override suspend fun game(path: String, body: JsonObject?, params: Map<String, String>, asAi: Boolean) =
                    buildJsonObject { put("stage", "ended"); put("phase_version", 9) }
                override suspend fun roleImage(name: String) = ""
            }
            var attempts = 0
            var done = 0
            val terminal = buildJsonObject { put("stage", "ended"); put("phase_version", 9) }
            TabletopCompanionLoop(
                api = disabledApi,
                enabled = { attempts < 3 },
                visible = { true },
                busy = { false },
                eventState = { "replied" },
                deliver = { _, _, _ -> fail("Must not dispatch when ending already replied"); "" },
                report = {},
                finished = { done++ },
                now = System::currentTimeMillis,
                pollMs = 1L,
                retryMs = 5L,
                loadEnding = { terminal },
                saveEnding = {},
                restoreWake = { null },
                quoteReceipt = { null },
                closed = {},
                archiveFinished = { rec ->
                    attempts++
                    kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Boolean> { cont ->
                        archiveReplyMethod.invoke(host, null, ai, roomDisabled, "undercover", rec, cont)
                    }
                },
                restoreEnding = { "r-dis" to 0 },
            ).run()
            assertEquals("Disabled auto-summary must finish on first check instead of looping every 15s", 1, attempts)
            assertEquals("Listener must call finished()", 1, done)
            assertTrue("archive-pending must stay preserved on disk", prefs.contains("archive-pending:$ai:$roomDisabled"))
            assertFalse("archive-complete must NOT be marked when unarchived", prefs.getBoolean("archive-complete:$ai:$roomDisabled", false))
            assertEquals(1, store.pending(ai, null) { true }.pending.size)
        } finally {
            hostField.set(null, null)
        }
    }

    @Test
    fun upgradeRefusesOverwriteWhenRecoveredSourceChangedAndReevaluatesFoldingAfterUpgrade() = fixture { ctx ->
        val store = TabletopArchiveStore(ctx)
        store.setEnabled(true)
        val ai = "11111111-1111-4111-8111-111111111111"
        val conv = "33333333-3333-4333-8333-333333333333"
        val tag = "tabletop.$ai.$conv"

        // Part A: Manual archive "选红", then switch to "选蓝" / edit / delete BEFORE in-flight official summary arrives.
        // Upgrade MUST refuse overwrite so preserved "选红" originals remain queryable and chat keeps real official reply.
        for ((idxCase, mode) in listOf("switch", "edit", "delete").withIndex()) {
            val room = "ccccccccccccccccccccccccccccccc$idxCase"
            val turn = UIMessage.user("回合").copy(orbisEvent = OrbisEventMetadata("t-$mode", tag, "$room:cycle:1:0", 1000L))
            val oldRed = reply("旧发言：选择红色")
            val end0 = UIMessage.user("旧结束").copy(orbisEvent = OrbisEventMetadata("e0-$mode", tag, "$room:ended:9:0", 2000L))
            val ordinary = UIMessage.user("穿插闲聊")
            val original = listOf(turn, oldRed, end0, ordinary)
            val captured = checkNotNull(gameArchiveRecoverySource(original, room, "e0-$mode", true, ai, conv))
            val savedId = checkNotNull(store.saveRecovered(ai, conv, room, "undercover", original, captured.sourceDigests, captured.anchor.id.toString(), "手动恢复：选红", 3000L))

            val end1 = UIMessage.user("重试结束").copy(orbisEvent = OrbisEventMetadata("e1-$mode", tag, "$room:ended:9:1", 4000L))
            val officialSummary = reply("迟到的正式总结")
            val mutatedBeforeUpgrade = when (mode) {
                "switch" -> listOf(turn, reply("新分支：选择蓝色"), end0, ordinary, end1, officialSummary)
                "edit" -> listOf(turn, oldRed.copy(parts = listOf(me.rerere.ai.ui.UIMessagePart.Text("编辑后：选择绿色"))), end0, ordinary, end1, officialSummary)
                else -> listOf(turn, end0, ordinary, end1, officialSummary)
            }

            assertFalse(
                "Mode=$mode: save() must refuse overwriting recovered archive when old source changed",
                store.save(ai, conv, room, "undercover", mutatedBeforeUpgrade, "e1-$mode", requireAutoEnabled = false),
            )
            val preservedIdx = store.indexes(ai).single { it.room == room }
            assertEquals(savedId, preservedIdx.id)
            assertTrue(preservedIdx.isRecovered)
            assertEquals("手动恢复：选红", preservedIdx.summaryText)
            assertTrue("Preserved original '选择红色' must remain queryable", store.query(ai, savedId)["source"]!!.jsonPrimitive.content.contains("选择红色"))
            assertTrue("Preserved original '选择红色' must remain in human view", store.query(ai, savedId, humanView = true)["messages"]!!.jsonArray.toString().contains("选择红色"))
            assertEquals("source_changed", archiveProjectionReason(mutatedBeforeUpgrade, preservedIdx))
            assertEquals("Model input must keep edited branch & real official reply untouched", mutatedBeforeUpgrade, gameArchiveProjection(ctx, ai, conv, mutatedBeforeUpgrade))
            val mutatedNodes = mutatedBeforeUpgrade.map { it.toMessageNode() }
            assertEquals("UI timeline must not fold mutated branch", 0, orbisGameArchiveTimeline(mutatedNodes, orbisCallTimeline(mutatedNodes, true), listOf(preservedIdx), true).count { it.gameArchive != null })
        }

        // Part B: Normal late-arrival control -> upgrades cleanly, then edit/switch/delete AFTER upgrade stops folding!
        val roomUpgrade = "dddddddddddddddddddddddddddddddd"
        val turn = UIMessage.user("回合").copy(orbisEvent = OrbisEventMetadata("tu", tag, "$roomUpgrade:cycle:1:0", 1000L))
        val oldRed = reply("原发言：选择红色")
        val end0 = UIMessage.user("旧结束").copy(orbisEvent = OrbisEventMetadata("e0u", tag, "$roomUpgrade:ended:9:0", 2000L))
        val ordinary = UIMessage.user("穿插闲聊")
        val beforeRetry = listOf(turn, oldRed, end0, ordinary)
        val captured = checkNotNull(gameArchiveRecoverySource(beforeRetry, roomUpgrade, "e0u", true, ai, conv))
        val archiveId = checkNotNull(store.saveRecovered(ai, conv, roomUpgrade, "undercover", beforeRetry, captured.sourceDigests, captured.anchor.id.toString(), "手动恢复摘要", 3000L))

        val end1 = UIMessage.user("重试结束").copy(orbisEvent = OrbisEventMetadata("e1u", tag, "$roomUpgrade:ended:9:1", 4000L))
        val officialSummary = reply("正式总结：选择红色获胜")
        val upgradedChat = beforeRetry + listOf(end1, officialSummary)
        assertTrue(store.save(ai, conv, roomUpgrade, "undercover", upgradedChat, "e1u", requireAutoEnabled = true))

        val upgradedIdx = store.indexes(ai).single { it.room == roomUpgrade }
        assertEquals(archiveId, upgradedIdx.id)
        assertFalse(upgradedIdx.isRecovered)
        assertEquals("正式总结：选择红色获胜", upgradedIdx.summaryText)
        assertEquals("ready_to_exclude", archiveProjectionReason(upgradedChat, upgradedIdx))
        assertEquals(listOf(ordinary.id, officialSummary.id), gameArchiveProjection(ctx, ai, conv, upgradedChat).map { it.id })
        val upgradedNodes = upgradedChat.map { it.toMessageNode() }
        assertEquals(1, orbisGameArchiveTimeline(upgradedNodes, orbisCallTimeline(upgradedNodes, true), listOf(upgradedIdx), true).count { it.gameArchive != null })

        // Now mutate AFTER upgrade: switch to new-ID "选蓝", edit in-place, and delete "选红"
        val afterSwitch = listOf(turn, reply("升级后切分支：选择蓝色"), end0, ordinary, end1, officialSummary)
        val afterEdit = listOf(turn, oldRed.copy(parts = listOf(me.rerere.ai.ui.UIMessagePart.Text("升级后改字：选择黄色"))), end0, ordinary, end1, officialSummary)
        val afterDelete = listOf(turn, end0, ordinary, end1, officialSummary)
        for ((label, branch) in listOf("switch" to afterSwitch, "edit" to afterEdit, "delete" to afterDelete)) {
            assertEquals("After upgrade ($label) must flip to source_changed", "source_changed", archiveProjectionReason(branch, upgradedIdx))
            assertEquals("After upgrade ($label) model input keeps real branch & official reply", branch, gameArchiveProjection(ctx, ai, conv, branch))
            val nodes = branch.map { it.toMessageNode() }
            assertEquals("After upgrade ($label) UI must stop folding", 0, orbisGameArchiveTimeline(nodes, orbisCallTimeline(nodes, true), listOf(upgradedIdx), true).count { it.gameArchive != null })
            assertTrue("After upgrade ($label) archived originals stay queryable", store.query(ai, archiveId)["source"]!!.jsonPrimitive.content.contains("选择红色"))
        }
        // Switching back to unmodified original branch re-enables folding cleanly
        assertEquals("ready_to_exclude", archiveProjectionReason(upgradedChat, upgradedIdx))
        assertEquals(1, orbisGameArchiveTimeline(upgradedNodes, orbisCallTimeline(upgradedNodes, true), listOf(upgradedIdx), true).count { it.gameArchive != null })
    }

    @Test
    fun partialWriteWithFailedIndexRecoversConsistentListDetailAndModelInputOnReopen() = fixture { ctx ->
        val ai = "11111111-1111-4111-8111-111111111111"
        val conv = "33333333-3333-4333-8333-333333333333"
        val room = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
        val tag = "tabletop.$ai.$conv"
        val turn = UIMessage.user("回合").copy(orbisEvent = OrbisEventMetadata("tp", tag, "$room:cycle:1:0", 1000L))
        val play = reply("第一轮：选择红色")
        val end0 = UIMessage.user("旧结束").copy(orbisEvent = OrbisEventMetadata("e0p", tag, "$room:ended:9:0", 2000L))
        val ordinary = UIMessage.user("穿插闲聊")
        val beforeRetry = listOf(turn, play, end0, ordinary)

        val initialStore = TabletopArchiveStore(ctx)
        initialStore.setEnabled(true)
        val captured = checkNotNull(gameArchiveRecoverySource(beforeRetry, room, "e0p", true, ai, conv))
        val archiveId = checkNotNull(initialStore.saveRecovered(ai, conv, room, "undercover", beforeRetry, captured.sourceDigests, captured.anchor.id.toString(), "手动恢复摘要", 3000L))

        val end1 = UIMessage.user("重试结束").copy(orbisEvent = OrbisEventMetadata("e1p", tag, "$room:ended:9:1", 4000L))
        val officialSummary = reply("正式总结：完整覆写测试")
        val fullChat = beforeRetry + listOf(end1, officialSummary)

        // Simulate crash/failure on Write #2 (.index) right AFTER Write #1 (.json) succeeded!
        var writeCount = 0
        val failingIndexStore = TabletopArchiveStore(ctx) { file, bytes ->
            writeCount++
            if (file.extension == "index") throw java.io.IOException("simulated_index_write_failure")
            file.parentFile!!.mkdirs()
            val atomic = android.util.AtomicFile(file)
            val out = atomic.startWrite()
            try { out.write(bytes); atomic.finishWrite(out) } catch (e: Exception) { atomic.failWrite(out); throw e }
        }
        val writeFailure = runCatching {
            failingIndexStore.save(ai, conv, room, "undercover", fullChat, "e1p", requireAutoEnabled = true)
        }.exceptionOrNull()
        assertTrue("Second write (.index) must fail in simulation", writeFailure is java.io.IOException)
        assertEquals(2, writeCount)

        // Confirm raw disk state right after partial write: .json has official summary, .index STILL has stale recovered summary!
        val archiveDir = File(File(ctx.filesDir, "orbis-game-records"), gameDigest(ai))
        val rawJson = File(archiveDir, "$archiveId.json").readText()
        val rawStaleIndex = File(archiveDir, "$archiveId.index").readText()
        assertTrue("Raw .json must hold the new official summary", rawJson.contains("正式总结：完整覆写测试"))
        assertTrue("Raw .index must still hold the stale recovered summary before reopen", rawStaleIndex.contains("手动恢复摘要"))

        // Control 1: Even if .index remains unwritable on reopen, in-memory rebuild stays 100% consistent across list/detail/model input!
        val readOnlyIndexReopen = TabletopArchiveStore(ctx) { file, _ ->
            if (file.extension == "index") throw java.io.IOException("still_unwritable")
        }
        val roIndex = readOnlyIndexReopen.indexes(ai).single()
        assertFalse(roIndex.isRecovered)
        assertEquals("正式总结：完整覆写测试", roIndex.summaryText)
        assertEquals("正式总结：完整覆写测试", readOnlyIndexReopen.query(ai)["items"]!!.jsonArray.single().jsonObject["summary"]!!.jsonPrimitive.content)
        assertEquals("正式总结：完整覆写测试", readOnlyIndexReopen.query(ai, archiveId)["summary"]!!.jsonPrimitive.content)
        assertEquals("ready_to_exclude", archiveProjectionReason(fullChat, roIndex))
        assertEquals(listOf(ordinary.id, officialSummary.id), projectGameIndexes(fullChat, listOf(roIndex)).map { it.id })

        // Control 2: Normal app reopen heals .index from the exact .json version; list, detail, model input, and UI timeline all agree!
        val reopened = TabletopArchiveStore(ctx)
        val listJson = reopened.query(ai)
        val listItem = listJson["items"]!!.jsonArray.single().jsonObject
        val detailAi = reopened.query(ai, archiveId)
        val detailHuman = reopened.query(ai, archiveId, humanView = true)
        val healedIdx = reopened.indexes(ai).single()

        assertFalse("Healed index must reflect official archive", healedIdx.isRecovered)
        assertEquals("正式总结：完整覆写测试", listItem["summary"]!!.jsonPrimitive.content)
        assertEquals(4, listItem["messages"]!!.jsonPrimitive.int)
        assertEquals("正式总结：完整覆写测试", detailAi["summary"]!!.jsonPrimitive.content)
        assertEquals(4, detailHuman["messages"]!!.jsonArray.size)
        assertTrue(detailAi["source"]!!.jsonPrimitive.content.contains("选择红色"))
        assertEquals("ready_to_exclude", archiveProjectionReason(fullChat, healedIdx))
        val projected = gameArchiveProjection(ctx, ai, conv, fullChat)
        assertEquals("Model input must contain only ordinary chat + 1 official summary", listOf(ordinary.id, officialSummary.id), projected.map { it.id })
        assertTrue(projected[1].toText().contains("orbis_game_record"))
        val nodes = fullChat.map { it.toMessageNode() }
        val timeline = orbisGameArchiveTimeline(nodes, orbisCallTimeline(nodes, true), listOf(healedIdx), true)
        assertEquals(1, timeline.count { it.gameArchive != null })
        assertEquals("正式总结：完整覆写测试", timeline.single { it.gameArchive != null }.gameArchive!!.summaryText)
        // Verify .index file on disk was self-healed to match .json
        val rawHealedIndex = File(archiveDir, "$archiveId.index").readText()
        assertTrue("Disk .index must be healed to official summary", rawHealedIndex.contains("正式总结：完整覆写测试"))
        assertEquals(gameDigestBytes(File(archiveDir, "$archiveId.json").readBytes()), healedIdx.archiveSha256)
    }

    @Test
    fun healthyIndexesAndUnrelatedConversationsReadZeroJsonBytesWhileLegacyHealsAndCorruptFailsClosed() = fixture { ctx ->
        val ai = "11111111-1111-4111-8111-111111111111"
        val convA = "33333333-3333-4333-8333-333333333333"
        val convB = "44444444-4444-4444-8444-444444444444"
        val convUnrelated = "55555555-5555-4555-8555-555555555555"
        val store = TabletopArchiveStore(ctx)
        store.setEnabled(true)

        fun seedRoom(conv: String, room: String, label: String): String {
            val tag = "tabletop.$ai.$conv"
            val t = UIMessage.user("回合$label").copy(orbisEvent = OrbisEventMetadata("t-$room", tag, "$room:cycle:1:0", 1000L))
            val p = reply("内容$label-" + "x".repeat(4096))
            val e = UIMessage.user("结束$label").copy(orbisEvent = OrbisEventMetadata("e-$room", tag, "$room:ended:9:0", 2000L))
            val s = reply("总结$label")
            assertTrue(store.save(ai, conv, room, "undercover", listOf(t, p, e, s), "e-$room"))
            return store.archiveId(ai, conv, room)
        }

        val idA1 = seedRoom(convA, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "A1")
        val idA2 = seedRoom(convA, "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "A2")
        val idB1 = seedRoom(convB, "cccccccccccccccccccccccccccccccc", "B1")

        var jsonReads = 0
        var indexReads = 0
        val countingStore = TabletopArchiveStore(
            ctx,
            writeFile = { file, bytes ->
                file.parentFile!!.mkdirs()
                val atomic = android.util.AtomicFile(file)
                val out = atomic.startWrite()
                try { out.write(bytes); atomic.finishWrite(out) } catch (e: Exception) { atomic.failWrite(out); throw e }
            },
            readFile = { file ->
                if (file.extension == "json") jsonReads++
                if (file.extension == "index") indexReads++
                android.util.AtomicFile(file).readFully()
            },
        )

        // 1) Unrelated conversation reads 0 .json bodies!
        assertTrue(countingStore.indexes(ai, conversationFilter = convUnrelated).isEmpty())
        assertEquals("Unrelated conversation must read 0 .json files", 0, jsonReads)
        assertTrue(indexReads >= 3)

        // 2) Healthy target conversation reads 0 .json bodies!
        val convAIndexes = countingStore.indexes(ai, conversationFilter = convA)
        assertEquals(setOf(idA1, idA2), convAIndexes.map { it.id }.toSet())
        assertEquals("Healthy conversation indexes must read 0 .json files", 0, jsonReads)

        // 3) All-assistant listing also reads 0 .json bodies!
        val allIndexes = countingStore.indexes(ai)
        assertEquals(setOf(idA1, idA2, idB1), allIndexes.map { it.id }.toSet())
        assertEquals("Healthy all-archive listing must read 0 .json files", 0, jsonReads)

        // 4) Legacy pre-metadata .index heals ONCE from .json, then returns to 0 .json reads!
        val archiveDir = File(File(ctx.filesDir, "orbis-game-records"), gameDigest(ai))
        val legacyIndex = allIndexes.first { it.id == idB1 }.copy(archiveSha256 = null, archiveBytes = null, archiveLastModified = null)
        File(archiveDir, "$idB1.index").writeText(JsonInstant.encodeToString(legacyIndex))
        jsonReads = 0
        assertEquals(1, countingStore.indexes(ai, conversationFilter = convB).size)
        assertEquals("Legacy index must verify .json once to self-heal", 1, jsonReads)
        jsonReads = 0
        assertEquals(1, countingStore.indexes(ai, conversationFilter = convB).size)
        assertEquals("Healed index must read 0 .json files on subsequent turns", 0, jsonReads)

        // 5) Corrupt .index stays strictly fail-closed!
        File(archiveDir, "$idA2.index").writeText("broken-not-json")
        val afterCorrupt = countingStore.indexes(ai, conversationFilter = convA)
        assertEquals(listOf(idA1), afterCorrupt.map { it.id })
    }

    @Test
    fun assistantSelfSubmitToolAndSevenDayFallbackSweepWorkEndToEndOnAndroid35() = fixture { ctx ->
        val dormantScope = AppScope().also { it.cancel() }
        val activeScope = AppScope()
        val database = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE message_fts (text TEXT, node_id TEXT, message_id TEXT, conversation_id TEXT, title TEXT, update_at TEXT)")
                }
            }).build()
        val files = FilesManager(ctx, FilesRepository(database.managedFileDao()), dormantScope)
        val client = OkHttpClient.Builder().build()
        val assistant = Assistant(name = "阿止补档测试", streamOutput = false, localTools = emptyList())
        val settings = SettingsStore(ctx, dormantScope).also { store ->
            store.settingsFlow.value = Settings(
                assistantId = assistant.id,
                assistants = listOf(assistant),
                providers = emptyList(),
                enableSuggestion = false,
                mcpServers = emptyList(),
                searchServices = emptyList(),
                modeInjections = emptyList(),
                lorebooks = emptyList(),
                ttsProviders = emptyList(),
                networkSetting = NetworkSetting(enableAutoRetry = false),
            )
        }
        val fts = MessageFtsManager(database)
        val repository = ConversationRepository(database.conversationDao(), database.messageNodeDao(), database.favoriteDao(), database, files, fts)
        val memory = MemoryRepository(database.memoryDao())
        val localMemory = me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRepository(database)
        val manager = ProviderManager(client, ctx)
        val workspaceManager = WorkspaceManager(File(ctx.filesDir, "workspace"))
        val workspace = WorkspaceRepository(database.workspaceDao(), workspaceManager, RootfsInstaller(workspaceManager), settings)
        val mcp = McpManager(settings, dormantScope, files)
        val bus = AppEventBus()
        val tools = ChatToolFactory(JsonInstant, memory, repository, LocalTools(ctx, bus, TTSManager(ctx), settings), mcp, SkillManager(ctx, settings), workspace, ctx, settingsStore = settings)
        val bodyRepo = BodyRepository(object : me.rerere.rikkahub.data.orbis.activities.ActivityStorage {
            private var saved: String? = null
            override fun read() = saved
            override fun write(text: String) { saved = text }
        }) { BodyClock("synthetic", 0, 1_000_000) }
        val bodyRuntime = BodyStatusRuntime(activeScope, { BodyStatusOptions(false, true) }, { bodyRepo })
        val service = ChatService(
            ctx, activeScope, bus, settings, repository, memory,
            GenerationLoop(ctx, manager, JsonInstant, bodyStatus = bodyRuntime, localMemory = me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRuntime(database, localMemory, settings)),
            TranslationHandler(manager),
            TemplateTransformer(PebbleEngine.Builder().loader(AssistantTemplateLoader(settings)).autoEscaping(false).build(), settings),
            manager, tools, mcp, files, workspace, FolderRepository(database.folderDao(), database.conversationDao()),
            OrbisCompactionRepository(database, fts), client, bodyStatus = bodyRuntime,
        )
        runCatching { stopKoin() }
        startKoin {
            modules(module {
                single<FilesManager> { files }
                single<SettingsStore> { settings }
                single<ConversationRepository> { repository }
                single<ChatService> { service }
            })
        }
        val hostField = TabletopConversationHost::class.java.getDeclaredField("instance").apply { isAccessible = true }
        hostField.set(null, null)
        try {
            val host = TabletopConversationHost.get(ctx)
            val store = TabletopArchiveStore(ctx)
            val aiId = assistant.id.toString()
            val convUuid = Uuid.random()
            val convId = convUuid.toString()
            val tag = "tabletop.$aiId.$convId"
            val room1 = "11111111111111111111111111111111"
            val room2 = "22222222222222222222222222222222"
            val room3 = "33333333333333333333333333333333"
            val baseTime = 1_700_000_000_000L

            service.orbisEvents.inbox.bind(setOf(tag), OrbisEventBinding(aiId, convId))
            val r1Inbox = service.orbisEvents.inbox.accept(
                OrbisIncomingEvent("$room1:ended:9:0", tag, "【Orbis 谁是卧底结束通知】第一局平民胜。"),
                OrbisEventBinding(aiId, convId), baseTime, independentDelivery = true,
            ).first
            service.orbisEvents.inbox.mark(r1Inbox.id, "unknown")
            val r2Inbox = service.orbisEvents.inbox.accept(
                OrbisIncomingEvent("$room2:ended:9:0", tag, "【Orbis 谁是卧底结束通知】第二局卧底胜。"),
                OrbisEventBinding(aiId, convId), baseTime, independentDelivery = true,
            ).first
            service.orbisEvents.inbox.mark(r2Inbox.id, "unknown")
            val r3Inbox = service.orbisEvents.inbox.accept(
                OrbisIncomingEvent("$room3:ended:9:0", tag, "【Orbis 谁是卧底结束通知】第三局平局。"),
                OrbisEventBinding(aiId, convId), baseTime, independentDelivery = true,
            ).first
            service.orbisEvents.inbox.mark(r3Inbox.id, "unknown")

            val ordinary = UIMessage.user("普通聊天消息")
            val r1Turn = UIMessage.user("第一局回合").copy(orbisEvent = OrbisEventMetadata("r1t", tag, "$room1:cycle:1:0", baseTime - 5000))
            val r1Play = reply("第一局发言：雪白的棉花糖。")
            val r1End = UIMessage.user("第一局结束").copy(orbisEvent = OrbisEventMetadata(r1Inbox.id, tag, "$room1:ended:9:0", baseTime))
            val r2Turn = UIMessage.user("第二局回合").copy(orbisEvent = OrbisEventMetadata("r2t", tag, "$room2:cycle:1:0", baseTime - 4000))
            val r2Play = reply("第二局发言：冰镇柠檬茶。")
            val r2End = UIMessage.user("第二局结束").copy(orbisEvent = OrbisEventMetadata(r2Inbox.id, tag, "$room2:ended:9:0", baseTime))
            val r3Turn = UIMessage.user("第三局回合").copy(orbisEvent = OrbisEventMetadata("r3t", tag, "$room3:cycle:1:0", baseTime - 3000))
            val r3Play = reply("第三局发言：温热牛奶。")
            val r3End = UIMessage.user("第三局结束").copy(orbisEvent = OrbisEventMetadata(r3Inbox.id, tag, "$room3:ended:9:0", baseTime))

            repository.insertConversation(
                Conversation(
                    id = convUuid,
                    assistantId = assistant.id,
                    title = "AI补档与7天兜底测试",
                    messageNodes = listOf(ordinary, r1Turn, r1Play, r1End, r2Turn, r2Play, r2End, r3Turn, r3Play, r3End).map { it.toMessageNode() },
                )
            )
            val prefs = ctx.getSharedPreferences("tabletop-assistant-chats-v1", 0)
            prefs.edit()
                .putBoolean("auto-game-summary", true)
                .putString("$aiId:$room1", convId).putString("game:$aiId:$room1", "undercover").putBoolean("summary-request:$aiId:$room1", true)
                .putString("archive-pending:$aiId:$room1", buildJsonObject {
                    put("record", r1Inbox.id); put("game", "undercover"); put("assistant", aiId); put("room", room1)
                    put("status", "summary_pending"); put("created_at", baseTime)
                }.toString())
                .putString("$aiId:$room2", convId).putString("game:$aiId:$room2", "undercover").putBoolean("summary-request:$aiId:$room2", true)
                .putString("archive-pending:$aiId:$room2", buildJsonObject {
                    put("record", r2Inbox.id); put("game", "undercover"); put("assistant", aiId); put("room", room2)
                    put("status", "summary_pending"); put("created_at", baseTime)
                }.toString())
                .putString("$aiId:$room3", convId).putString("game:$aiId:$room3", "undercover").putBoolean("summary-request:$aiId:$room3", true)
                .putString("archive-pending:$aiId:$room3", buildJsonObject {
                    put("record", r3Inbox.id); put("game", "undercover"); put("assistant", aiId); put("room", room3)
                    put("status", "summary_pending"); put("created_at", baseTime)
                }.toString())
                .commit()

            // Even with 0 .json archives, hasRecordsOrPending & hasSubmittablePendingOrExpired are true!
            assertFalse(store.hasRecords(aiId))
            assertTrue(store.hasRecordsOrPending(aiId))
            assertTrue(store.hasSubmittablePendingOrExpired(aiId))

            // Part 1: AI reads pending room1 via real orbis_game_record tool and self-submits via real orbis_game_archive_submit tool!
            val recordTool = gameArchiveTool(ctx, aiId)
            val submitTool = gameArchiveSubmitTool(ctx, aiId)
            assertTrue(submitTool.needsApproval(buildJsonObject {}))
            assertNotNull(submitTool.hostApproval)

            // A successful Room lookup distinguishes absence from a temporary read failure.
            val savedWindow = checkNotNull(repository.getConversationById(convUuid))
            repository.deleteConversation(savedWindow)
            assertFalse(repository.existsConversationById(convUuid))
            val inbox = service.orbisEvents.inbox.state.value
            val absent = gameArchiveList(ctx, aiId, repository, inbox)
            assertEquals(0, absent.getValue("pending").jsonArray.size)
            assertEquals(3, absent.getValue("unavailable").jsonArray.size)
            val report = gameArchiveContextReport(ctx, aiId, convId, emptyList(), inbox, repository::existsConversationById)
            assertEquals(0, report.getValue("pending_archives").jsonArray.size)
            assertEquals(3, report.getValue("unavailable_archives").jsonArray.size)
            val readMissing = (recordTool.execute(buildJsonObject { put("room", room1) }).single() as UIMessagePart.Text).text
            val submitMissing = (submitTool.execute(buildJsonObject {
                put("room", room1); put("source_digest", ""); put("request_id", "missing-window")
                put("summary", "本局结束")
            }).single() as UIMessagePart.Text).text
            for (failure in listOf(Json.parseToJsonElement(readMissing).jsonObject,
                    Json.parseToJsonElement(submitMissing).jsonObject,
                    host.recoverPendingArchive(service, repository, aiId, room1))) {
                assertEquals("conversation_missing", failure.getValue("error").jsonPrimitive.content)
                assertFalse(failure.getValue("recoverable").jsonPrimitive.boolean)
                assertFalse(failure.containsKey("source_digest"))
            }
            assertEquals(0, host.sweepExpiredPendingArchives(service, repository, baseTime + 10 * TABLETOP_DAY_MS))
            val reopened = TabletopArchiveStore(ctx)
            assertEquals(3, reopened.pending(aiId, inbox, repository::existsConversationById).unavailable.size)
            assertTrue(reopened.indexes(aiId).isEmpty())
            assertTrue(prefs.contains("archive-pending:$aiId:$room1"))
            assertFalse(prefs.getBoolean("archive-complete:$aiId:$room1", false))
            repository.insertConversation(savedWindow)
            assertTrue(repository.existsConversationById(convUuid))
            assertTrue(reopened.pending(aiId, inbox, repository::existsConversationById).unavailable.isEmpty())

            val listedText = (recordTool.execute(buildJsonObject {}).single() as UIMessagePart.Text).text
            val listed = Json.parseToJsonElement(listedText).jsonObject
            assertEquals(3, listed["pending"]!!.jsonArray.size)

            val r1SourceText = (recordTool.execute(buildJsonObject { put("room", room1) }).single() as UIMessagePart.Text).text
            val r1Source = Json.parseToJsonElement(r1SourceText).jsonObject
            assertTrue(r1Source["content"]!!.jsonPrimitive.content.contains("雪白的棉花糖"))
            assertFalse(r1Source["content"]!!.jsonPrimitive.content.contains("普通聊天消息"))
            val r1Digest = r1Source["source_digest"]!!.jsonPrimitive.content

            // Unknown key (e.g. assistant_id) rejected cleanly
            assertTrue(runCatching {
                submitTool.execute(buildJsonObject {
                    put("room", room1); put("source_digest", r1Digest); put("request_id", "ai-r1")
                    put("summary", "平民赢了"); put("assistant_id", "other")
                })
            }.isFailure)

            val submitArgs = buildJsonObject {
                put("room", room1); put("source_digest", r1Digest); put("request_id", "ai-r1")
                put("summary", "第一局平民获胜，我描述了雪白的棉花糖。")
            }
            val submitResp = Json.parseToJsonElement((submitTool.execute(submitArgs).single() as UIMessagePart.Text).text).jsonObject
            assertTrue(submitResp["ok"]!!.jsonPrimitive.boolean)
            assertEquals(TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT, submitResp["archive_kind"]!!.jsonPrimitive.content)
            assertFalse(submitResp["network_request_sent"]!!.jsonPrimitive.boolean)
            assertFalse(submitResp["idempotent_replay"]!!.jsonPrimitive.boolean)

            // Idempotent replay
            val replayResp = Json.parseToJsonElement((submitTool.execute(submitArgs).single() as UIMessagePart.Text).text).jsonObject
            assertTrue(replayResp["idempotent_replay"]!!.jsonPrimitive.boolean)

            // Part 2: 7-day automatic no-summary fallback sweep!
            // At 6 days: 0 archived
            assertEquals(0, host.sweepExpiredPendingArchives(service, repository, nowMs = baseTime + 6 * TABLETOP_DAY_MS))
            assertEquals(2, store.pending(aiId, service.orbisEvents.inbox.state.value, repository::existsConversationById).pending.size)

            // Disable fallback for room3 test later -> first test default 7 days archives room2 & room3!
            // Actually mark room3 created_at = baseTime + 5 days so room2 expires at +7d while room3 does not yet!
            prefs.edit().putString("archive-pending:$aiId:$room3", buildJsonObject {
                put("record", r3Inbox.id); put("game", "undercover"); put("assistant", aiId); put("room", room3)
                put("status", "summary_pending"); put("created_at", baseTime + 5 * TABLETOP_DAY_MS)
            }.toString()).commit()
            // Also move r3Inbox out of earlier timestamp check by testing disabled fallback on room3 after room2 expires:
            // Both room2 and room3 have inbox receivedAt=baseTime, so at +7d both expire cleanly when fallbackDays=7.
            val sweptCount = host.sweepExpiredPendingArchives(service, repository, nowMs = baseTime + 7 * TABLETOP_DAY_MS)
            assertEquals(2, sweptCount)
            assertEquals(0, store.pending(aiId, service.orbisEvents.inbox.state.value, repository::existsConversationById).pending.size)
            val r2Idx = checkNotNull(store.findIndex(aiId, convId, room2))
            assertEquals(TABLETOP_ARCHIVE_KIND_EXPIRED_NO_SUMMARY, r2Idx.effectiveArchiveKind)

            // Projection excludes all 3 rooms' turns, keeping ordinary chat + 3 concise archive cards/summaries
            val convNow = checkNotNull(repository.getConversationById(convUuid))
            val projected = gameArchiveProjection(ctx, aiId, convId, convNow.currentMessages)
            assertEquals(4, projected.size)
            assertEquals(ordinary.id, projected[0].id)
            assertTrue(projected[1].toText().contains("本局记录已由助手补写归档"))
            assertTrue(projected[2].toText().contains("本局已到期无总结归档"))

            // AI can still read room2 via orbis_game_record(id=...) and upgrade expired_no_summary -> assistant_submit!
            val r2Read = Json.parseToJsonElement((recordTool.execute(buildJsonObject { put("id", r2Idx.id) }).single() as UIMessagePart.Text).text).jsonObject
            assertEquals(TABLETOP_ARCHIVE_KIND_EXPIRED_NO_SUMMARY, r2Read["archive_kind"]!!.jsonPrimitive.content)
            assertTrue(r2Read["source"]!!.jsonPrimitive.content.contains("冰镇柠檬茶"))
            val r2Digest = r2Read["source_digest"]!!.jsonPrimitive.content
            val r2Upgrade = Json.parseToJsonElement((submitTool.execute(buildJsonObject {
                put("room", room2); put("source_digest", r2Digest); put("request_id", "ai-r2-late")
                put("summary", "第二局补写总结：卧底赢了，我形容了冰镇柠檬茶。")
            }).single() as UIMessagePart.Text).text).jsonObject
            assertTrue(r2Upgrade["ok"]!!.jsonPrimitive.boolean)
            val r2UpgradedIdx = checkNotNull(store.findIndex(aiId, convId, room2))
            assertEquals(TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT, r2UpgradedIdx.effectiveArchiveKind)
            assertTrue(r2UpgradedIdx.summaryText.contains("冰镇柠檬茶"))
        } finally {
            hostField.set(null, null)
            runCatching { stopKoin() }
            activeScope.cancel()
            dormantScope.cancel()
            database.close()
        }
    }
}
