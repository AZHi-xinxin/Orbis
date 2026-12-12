package me.rerere.rikkahub.ui.components.message

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.ai.approval.ToolApprovalStore
import me.rerere.rikkahub.data.ai.approval.approvalInputFingerprint
import me.rerere.rikkahub.data.ai.approval.awaitHostApproval
import me.rerere.rikkahub.data.ai.approval.bindToolApproval
import me.rerere.rikkahub.data.ai.approval.matchesHostApproval
import me.rerere.rikkahub.data.ai.tools.createWorkspaceTools
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module

/** Real native file IO and production cards with synthetic workspaces in an isolated test app.
 * GenerationLoop receipt attachment is covered separately by its loopback tests.
 */
@RunWith(AndroidJUnit4::class)
class WorkspaceFileCardExportDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private lateinit var root: File
    private lateinit var database: AppDatabase
    private lateinit var repository: WorkspaceRepository
    private lateinit var manager: WorkspaceManager
    private val workspaceA = Uuid.random()
    private val workspaceB = Uuid.random()
    private val owner = Uuid.random()
    private var visible by mutableStateOf(true)
    private var shownAssistant by mutableStateOf(Assistant())
    private var rendered = false

    @Before fun setUp() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation is IsolatedGenerationLoopRunner)
        val context = instrumentation.targetContext
        check(context.packageName == "org.orbis.agent.bodylab")
        check(context.applicationContext.javaClass == Application::class.java)
        root = Files.createTempDirectory(context.cacheDir.toPath(), "file-card-export-").toFile()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val settings = SettingsStore(context, AppScope().also { it.cancel() })
        manager = WorkspaceManager(File(root, "workspaces"))
        repository = WorkspaceRepository(database.workspaceDao(), manager, RootfsInstaller(manager), settings)
        repository.createNative(workspaceA.toString(), "Synthetic original workspace")
        repository.createNative(workspaceB.toString(), "Synthetic later workspace")
        shownAssistant = Assistant(id = owner, workspaceId = workspaceA)
    }

    @After fun tearDown() {
        if (rendered) {
            compose.runOnIdle { visible = false }
            compose.waitForIdle()
        }
        if (::database.isInitialized) database.close()
        if (::root.isInitialized) root.deleteRecursively()
    }

    @Test fun automaticWriteCardsExposeExportAndShareAndKeepOriginalWorkspace() = exercise(manualApproval = false)

    @Test fun manuallyApprovedWriteCardsExposeExportAndShareAndKeepOriginalWorkspace() = exercise(manualApproval = true)

    private fun exercise(manualApproval: Boolean) {
        val contents = linkedMapOf(
            "/workspace/合成笔记.md" to "# 合成文件\n\n这是原工作区的 Markdown。\n",
            "/workspace/合成页面.html" to "<!doctype html><meta charset=\"utf-8\"><p>原工作区的页面</p>\n",
        )
        val restored = runBlocking {
            assertTrue(repository.setToolApproval(workspaceA.toString(), "workspace_write_file", manualApproval))
            var grantFile: String? = null
            val approvalStore = ToolApprovalStore({ grantFile }, { grantFile = it })
            val definition = bindToolApproval(
                createWorkspaceTools(workspaceA.toString(), repository).single { it.name == "workspace_write_file" },
                owner.toString(), approvalStore,
            )
            assertEquals("$owner:workspace:$workspaceA:workspace_write_file", definition.hostApproval?.stableId)
            val parts = contents.entries.mapIndexed { index, (path, text) ->
                val arguments = buildJsonObject { put("path", path); put("text", text) }
                assertEquals(manualApproval, definition.needsApproval(arguments))
                var call = UIMessagePart.Tool("synthetic-file-$index", definition.name, arguments.toString())
                if (manualApproval) {
                    call = call.awaitHostApproval(definition).copy(approvalState = ToolApprovalState.Approved)
                    assertTrue(call.matchesHostApproval(definition))
                }
                // Construct the persisted host-bound receipt around real native tool output.
                call.copy(
                    output = definition.execute(arguments),
                    hostApproval = definition.hostApproval,
                    approvalInputFingerprint = approvalInputFingerprint(call.input),
                )
            }
            val message = UIMessage.assistant("").copy(parts = parts)
            Json.decodeFromString<UIMessage>(Json.encodeToString(message))
        }
        val files = editedWorkspaceFiles(restored.parts)
        assertEquals(contents.keys.toList(), files.map { it.path })
        assertTrue(files.all { it.workspaceId == workspaceA.toString() })
        restored.parts.filterIsInstance<UIMessagePart.Tool>().forEach {
            assertEquals(if (manualApproval) ToolApprovalState.Approved else ToolApprovalState.Auto, it.approvalState)
            assertEquals("$owner:workspace:$workspaceA:workspace_write_file", it.hostApproval?.stableId)
            assertEquals(approvalInputFingerprint(it.input), it.approvalInputFingerprint)
        }

        val isolatedModule = module { single { repository } }
        compose.setContent {
            if (visible) {
                val isolatedApplication = remember { koinApplication { modules(isolatedModule) } }
                DisposableEffect(isolatedApplication) { onDispose { isolatedApplication.close() } }
                KoinIsolatedContext(isolatedApplication) {
                    MaterialTheme {
                        Column(Modifier.safeDrawingPadding()) {
                            EditedFilesList(restored.parts, shownAssistant)
                        }
                    }
                }
            }
        }
        rendered = true
        compose.onNodeWithText("合成笔记.md").assertIsDisplayed().performClick()
        assertExportAndShareMenu()

        runBlocking {
            contents.forEach { (path, _) ->
                repository.writeNativeText(workspaceB.toString(), path, "另一个工作区的同名文件", true)
            }
        }
        // Rebind this assistant, then select another assistant, while keeping the old message.
        compose.runOnIdle { shownAssistant = shownAssistant.copy(workspaceId = workspaceB) }
        compose.waitForIdle()
        compose.runOnIdle { shownAssistant = Assistant(id = Uuid.random(), workspaceId = workspaceB) }
        compose.onNodeWithText("合成页面.html").assertIsDisplayed().performClick()
        assertExportAndShareMenu()
        captureMenu(manualApproval)

        runBlocking {
            files.forEach { original ->
                val savedPair = original.saveExportState()
                val export = checkNotNull(restoreEditedWorkspaceExport(savedPair))
                assertEquals(workspaceA.toString(), export.workspaceId)
                val output = ByteArrayOutputStream()
                repository.exportRootfsFile(export.workspaceId, export.path, output)
                assertArrayEquals(contents.getValue(export.path).toByteArray(Charsets.UTF_8), output.toByteArray())
                val other = ByteArrayOutputStream()
                repository.exportRootfsFile(workspaceB.toString(), export.path, other)
                assertNotEquals(other.toString("UTF-8"), output.toString("UTF-8"))
            }
        }
        assertFalse(manager.hasRootfs(workspaceA.toString()))
        assertFalse(manager.hasRootfs(workspaceB.toString()))
    }

    private fun assertExportAndShareMenu() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithText(context.getString(R.string.common_export)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.common_share)).assertIsDisplayed()
    }

    private fun captureMenu(manualApproval: Boolean) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        val name = if (manualApproval) "orbis-file-card-rc1-approved.png" else "orbis-file-card-rc1-auto.png"
        try {
            File(instrumentation.targetContext.filesDir, name).outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }
}
