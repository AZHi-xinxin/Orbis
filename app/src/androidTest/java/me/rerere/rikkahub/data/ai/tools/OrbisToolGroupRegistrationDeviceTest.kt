package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.ai.snapshotGenerationTools
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.*
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.tts.provider.TTSManager
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import org.junit.Assert.*
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.security.MessageDigest
import kotlin.uuid.Uuid

/** Real factory and continuation snapshots; no substitute catalogue or remote MCP execution. */
class OrbisToolGroupRegistrationDeviceTest {
    @Test
    fun actualFactoryRevokesFrozenGroupsWithoutWritingAndRestoresOnlyExistingPermissions() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation is IsolatedGenerationLoopRunner)
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".bodylab") && context.applicationContext.javaClass == Application::class.java)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dormant = AppScope().also { it.cancel() }
        val workspaceRoot = File(context.cacheDir, "tool-group-registration-${Uuid.random()}")
        val schema = InputSchema.Obj(buildJsonObject {
            put("synthetic_query", buildJsonObject { put("type", "string"); put("description", "Synthetic MCP input") })
        }, listOf("synthetic_query"))
        val mcp = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(name = "SyntheticCatalogue", tools = listOf(
                McpTool(name = "read_first", description = "Synthetic first read", inputSchema = schema),
                McpTool(name = "read_second", description = "Synthetic second read", inputSchema = schema),
            )), url = "https://example.invalid/never-called",
        )
        val owner = Assistant(
            localTools = listOf(LocalToolOption.AgentWork, LocalToolOption.LocalGallery),
            mcpServers = setOf(mcp.id), enableMemory = false, enableWebSearch = false,
            enableRecentChatsReference = false,
        )
        val other = owner.copy(id = Uuid.random())
        val store = SettingsStore(context, dormant).also { it.settingsFlow.value = Settings(
            assistants = listOf(owner, other), assistantId = owner.id, mcpServers = listOf(mcp),
        ) }
        try {
            val files = FilesManager(context, FilesRepository(db.managedFileDao()), dormant)
            startKoin { modules(module { single<FilesManager> { files }; single<SettingsStore> { store } }) }
            // No workspace row, shell, private vault or business document is provisioned.
            val manager = WorkspaceManager(workspaceRoot)
            val workspace = WorkspaceRepository(db.workspaceDao(), manager, RootfsInstaller(manager), store)
            val factory = ChatToolFactory(
                JsonInstant, MemoryRepository(db.memoryDao()),
                ConversationRepository(db.conversationDao(), db.messageNodeDao(), db.favoriteDao(), db, files, MessageFtsManager(db)),
                LocalTools(context, AppEventBus(), TTSManager(context), store), McpManager(store, dormant, files),
                SkillManager(context, store), workspace, context, settingsStore = store,
            )
            suspend fun catalogue(id: Uuid = owner.id): List<Tool> {
                val current = store.settingsFlow.value
                return factory.createTools(current, current.assistants.single { it.id == id }, Model())
            }
            fun stopped(value: Boolean) {
                store.settingsFlow.value = listOf("gallery", "games", "stickers", "schedule", "private_room")
                    .fold(store.settingsFlow.value) { latest, group ->
                        latest.withStoppedToolGroup(owner.id.toString(), group, value)
                    }
            }

            // Independent public API expectations, not the production group's lookup table.
            val expectedStopped = setOf(
                "orbis_gallery_list", "orbis_gallery_read", "orbis_gallery_answers", "orbis_gallery_answer_list",
                "orbis_gallery_begin", "orbis_gallery_append", "orbis_gallery_patch", "orbis_gallery_publish",
                "orbis_gallery_cancel", "orbis_gallery_delete", "orbis_gallery_answer", "orbis_gallery_answer_begin", "orbis_gallery_answer_publish",
                "orbis_games_records", "orbis_games_install", "orbis_games_library",
                "orbis_stickers", "orbis_kaomoji_list", "orbis_kaomoji_add", "orbis_kaomoji_update",
                "orbis_schedule_list", "orbis_schedule_read", "orbis_schedule_create", "orbis_schedule_update", "orbis_schedule_delete",
                "orbis_private_room_visit",
            )
            val original = catalogue()
            val frozen = snapshotGenerationTools(original)
            val otherFrozen = snapshotGenerationTools(catalogue(other.id))
            val beforeWire = wire(frozen)
            val otherBeforeWire = wire(otherFrozen)
            val frozenNames = frozen.map { it.name }
            assertTrue("All five actual tool families are registered", frozenNames.containsAll(expectedStopped))
            assertEquals(listOf("mcp__SyntheticCatalogue__read_first", "mcp__SyntheticCatalogue__read_second"),
                frozen.filter { it.name.startsWith("mcp__") }.map { it.name })
            assertFalse("An unconfigured private room has no write capability", frozenNames.contains("orbis_private_room_write"))
            val writeArguments = buildJsonObject { put("title", "Synthetic unpublished document"); put("kind", "text") }
            val originalWrite = frozen.single { it.name == "orbis_gallery_begin" }
            assertTrue("Group availability is not write approval", originalWrite.needsApproval(writeArguments))
            val help = frozen.single { it.name == "orbis_help" }
            val discovery = frozen.single { it.name == "orbis_tool_discover" }
            // Unlike the five full-description families, character has a curated on-demand manual.
            val helpArguments = buildJsonObject { put("topic", "tool"); put("tool_name", "orbis_character") }
            val discoveryArguments = buildJsonObject { put("name", "orbis_gallery_begin") }
            assertTrue(reply(help, helpArguments).getValue("ok").jsonPrimitive.boolean)
            assertEquals(1, reply(discovery, discoveryArguments).getValue("matches").jsonPrimitive.int)

            val businessBefore = businessFiles(context)
            stopped(true)
            // A running continuation keeps its exact advertised schema, but loses dispatch authority now.
            assertEquals(beforeWire, wire(frozen))
            for (tool in frozen.filter { it.name in expectedStopped }) {
                assertFalse("${tool.name}: old selection revoked", tool.isSelected())
                assertFalse("${tool.name}: old approval revoked", tool.isApprovalCurrent())
                val result = reply(tool, if (tool.name == "orbis_gallery_begin") writeArguments else JsonObject(emptyMap()))
                assertEquals(tool.name, "tool_group_stopped", result.getValue("code").jsonPrimitive.content)
                assertFalse(tool.name, result.getValue("ok").jsonPrimitive.boolean)
                assertFalse(tool.name, result.getValue("executed").jsonPrimitive.boolean)
            }
            assertEquals("Rejected calls must not create or alter business data", businessBefore, businessFiles(context))
            assertTrue("Unrelated help remains readable", reply(help, helpArguments).getValue("ok").jsonPrimitive.boolean)
            store.settingsFlow.value = store.settingsFlow.value.withStoppedToolGroup(owner.id.toString(), "character", true)
            assertEquals("orbis_help_unknown_tool", reply(help, helpArguments).getValue("error").jsonPrimitive.content)
            store.settingsFlow.value = store.settingsFlow.value.withStoppedToolGroup(owner.id.toString(), "character", false)
            val hidden = reply(discovery, discoveryArguments)
            assertEquals("tool_not_in_current_catalog", hidden.getValue("code").jsonPrimitive.content)
            assertEquals(0, hidden.getValue("matches").jsonPrimitive.int)
            assertTrue(hidden.getValue("tools").jsonArray.isEmpty())

            val next = snapshotGenerationTools(catalogue())
            assertEquals(frozenNames.filterNot { it in expectedStopped }, next.map { it.name })
            assertEquals("MCP and every remaining schema/description/order are unchanged",
                beforeWire.filterNot { it.getValue("name").jsonPrimitive.content in expectedStopped }, wire(next))
            assertEquals("Another assistant's catalogue is unchanged", otherBeforeWire, wire(snapshotGenerationTools(catalogue(other.id))))
            otherFrozen.filter { it.name in expectedStopped }.forEach {
                assertTrue("Other owner ${it.name} is still selected", it.isSelected())
                assertTrue("Other owner ${it.name} remains current", it.isApprovalCurrent())
            }
            assertTrue(store.settingsFlow.value.assistants.single { it.id == other.id }.stoppedToolGroups.isEmpty())

            stopped(false)
            val restored = snapshotGenerationTools(catalogue())
            assertEquals(beforeWire, wire(restored))
            assertTrue(originalWrite.isSelected())
            assertTrue(originalWrite.isApprovalCurrent())
            assertTrue("Restoring the group does not grant write approval",
                restored.single { it.name == "orbis_gallery_begin" }.needsApproval(writeArguments))
            assertTrue(reply(help, helpArguments).getValue("ok").jsonPrimitive.boolean)
            assertEquals(1, reply(discovery, discoveryArguments).getValue("matches").jsonPrimitive.int)

            // Disabling the pre-existing write permission while stopped must survive reopening the group.
            stopped(true)
            store.settingsFlow.value = store.settingsFlow.value.let { current -> current.copy(
                assistants = current.assistants.map { if (it.id == owner.id)
                    it.copy(localTools = it.localTools.filterNot { option -> option == LocalToolOption.LocalGallery }) else it },
            ) }
            stopped(false)
            val readOnly = snapshotGenerationTools(catalogue())
            assertTrue(readOnly.any { it.name == "orbis_gallery_list" })
            assertFalse(readOnly.any { it.name == "orbis_gallery_begin" })
            assertFalse("A stale write approval cannot survive revoking its original permission", originalWrite.isApprovalCurrent())
            assertFalse(readOnly.any { it.name == "orbis_private_room_write" })
            assertEquals("Stop/resume do not create a vault or write any business document", businessBefore, businessFiles(context))
        } finally {
            stopKoin()
            db.close()
            workspaceRoot.deleteRecursively()
        }
    }

    private suspend fun reply(tool: Tool, args: JsonObject): JsonObject {
        val parts = tool.execute(args)
        assertEquals("Native tools return a single structured receipt", 1, parts.size)
        return Json.parseToJsonElement((parts.single() as UIMessagePart.Text).text).jsonObject
    }

    private fun wire(tools: List<Tool>): List<JsonObject> = tools.map { tool -> buildJsonObject {
        put("name", tool.name)
        put("description", tool.description)
        put("parameters", tool.parameters()?.let { Json.encodeToJsonElement(InputSchema.serializer(), it) } ?: JsonNull)
    } }

    /** Excludes diagnostic/approval ledgers, which may legitimately record a rejected invocation. */
    private fun businessFiles(context: Context): Map<String, String> = buildMap {
        val roots = listOf("orbis-gallery", "orbis-games", "orbis-kaomoji", "orbis-stickers", "orbis-schedule")
            .map { File(context.filesDir, it) } + File(context.noBackupFilesDir, "orbis-private-vaults")
        for (root in roots) {
            put(root.name, if (root.exists()) "directory" else "absent")
            if (root.isDirectory) root.walkTopDown().filter { it.isFile }.forEach { file ->
                val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                put("${root.name}/${file.relativeTo(root).invariantSeparatorsPath}", digest.joinToString("") { "%02x".format(it) })
            }
        }
    }
}
