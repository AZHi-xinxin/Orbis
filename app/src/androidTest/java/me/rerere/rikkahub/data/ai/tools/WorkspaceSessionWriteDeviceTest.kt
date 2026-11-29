package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import org.junit.Assert.*
import org.junit.Test

/** Synthetic reproduction checks for an old/new-chat report; never opens a user's workspace. */
class WorkspaceSessionWriteDeviceTest {
    @Test fun rebuiltToolsAndRepositoryWriteTheSameChinesePathIndependentlyOfShellCwd() = isolated {
        val oldTools = createWorkspaceTools(id, repository, "/workspace/old-shell-cwd")
        val path = "/workspace/写入测试.txt"
        assertEquals(9L, write(oldTools, path, "测试一")["sizeBytes"]?.jsonPrimitive?.longOrNull)

        // A fresh tool closure and nonexistent shell cwd must not change absolute native file IO.
        val newTools = createWorkspaceTools(id, repository, "/workspace/new-shell-cwd")
        assertEquals("测试一", read(newTools, path))
        assertEquals(9L, write(newTools, path, "测试二")["sizeBytes"]?.jsonPrimitive?.longOrNull)
        assertEquals("测试二", read(oldTools, path))
        val edited = call(newTools, "workspace_edit_file", buildJsonObject {
            put("path", path); put("old_text", "二"); put("new_text", "三")
        })
        assertEquals(1, edited["replacements"]?.jsonPrimitive?.intOrNull)
        assertEquals("测试三", read(oldTools, path))

        val reopened = newRepository()
        val reloadedTools = createWorkspaceTools(id, reopened)
        assertEquals("测试三", read(reloadedTools, path))
        assertEquals(9L, write(reloadedTools, path, "测试四")["sizeBytes"]?.jsonPrimitive?.longOrNull)
        assertEquals("测试四", read(oldTools, path))
        assertFalse(manager.hasRootfs(id))
        assertFalse(manager.linuxDir(id).exists())
        assertFalse(root.walkTopDown().any { it.name.startsWith(".orbis-write-") })
    }

    @Test fun missingWriteArgumentsAreSpecificAndDoNotPoisonTheToolInstance() = isolated {
        val tools = createWorkspaceTools(id, repository)
        val path = "/workspace/参数测试.txt"
        val missingText = call(tools, "workspace_write_file", buildJsonObject {
            put("path", path); put("content", "ok") // The real required field is text.
        })
        assertEquals("workspace_write_text_required", missingText["reason_code"]?.jsonPrimitive?.content)
        assertEquals(false, missingText["execution_performed"]?.jsonPrimitive?.booleanOrNull)
        assertFalse(File(manager.filesDir(id), "参数测试.txt").exists())
        assertEquals(2L, write(tools, path, "ok")["sizeBytes"]?.jsonPrimitive?.longOrNull)
        val missingOldText = call(tools, "workspace_edit_file", buildJsonObject {
            put("path", path); put("new_text", "NO")
        })
        assertEquals("workspace_edit_old_text_required", missingOldText["reason_code"]?.jsonPrimitive?.content)
        assertEquals(false, missingOldText["execution_performed"]?.jsonPrimitive?.booleanOrNull)
        val missingNewText = call(tools, "workspace_edit_file", buildJsonObject {
            put("path", path); put("old_text", "ok")
        })
        assertEquals("workspace_edit_new_text_required", missingNewText["reason_code"]?.jsonPrimitive?.content)
        assertEquals(false, missingNewText["execution_performed"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("ok", read(tools, path))
        val corrected = call(tools, "workspace_edit_file", buildJsonObject {
            put("path", path); put("old_text", "ok"); put("new_text", "OK")
        })
        assertEquals(1, corrected["replacements"]?.jsonPrimitive?.intOrNull)
        assertEquals("OK", read(tools, path))
        val emptied = call(tools, "workspace_edit_file", buildJsonObject {
            put("path", path); put("old_text", "OK"); put("new_text", "")
        })
        assertEquals(1, emptied["replacements"]?.jsonPrimitive?.intOrNull)
        assertEquals("", read(tools, path))
        val requestedMissingText = call(tools, "workspace_request_write_access", buildJsonObject {
            put("path", path); put("operation", "write"); put("content", "NO")
        })
        assertEquals("workspace_write_text_required", requestedMissingText["reason_code"]?.jsonPrimitive?.content)
        assertEquals(false, requestedMissingText["execution_performed"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("", read(tools, path))
        assertEquals(0L, write(tools, path, "")["sizeBytes"]?.jsonPrimitive?.longOrNull)
        assertFalse(root.walkTopDown().any { it.name.startsWith(".orbis-write-") })
    }

    private class Fixture(val root: File, val db: AppDatabase, val settings: SettingsStore) {
        val id = UUID.randomUUID().toString()
        val manager = WorkspaceManager(File(root, "workspaces"))
        val repository = WorkspaceRepository(db.workspaceDao(), manager, RootfsInstaller(manager), settings)
        fun newRepository(): WorkspaceRepository {
            val freshManager = WorkspaceManager(File(root, "workspaces"))
            return WorkspaceRepository(db.workspaceDao(), freshManager, RootfsInstaller(freshManager), settings)
        }
    }

    private fun isolated(block: suspend Fixture.() -> Unit) = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst is IsolatedGenerationLoopRunner)
        val context = inst.targetContext
        check(context.packageName == "org.orbis.agent.bodylab")
        check(context.applicationContext.javaClass == Application::class.java)
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "workspace-session-").toFile()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val fixture = Fixture(root, db, SettingsStore(context, AppScope().also { it.cancel() }))
            fixture.repository.createNative(fixture.id, "Synthetic session write")
            fixture.block()
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    private suspend fun call(tools: List<Tool>, name: String, args: JsonObject): JsonObject =
        Json.parseToJsonElement((tools.single { it.name == name }.execute(args).single() as UIMessagePart.Text).text).jsonObject

    private suspend fun write(tools: List<Tool>, path: String, text: String) =
        call(tools, "workspace_write_file", buildJsonObject { put("path", path); put("text", text) })

    private suspend fun read(tools: List<Tool>, path: String): String =
        call(tools, "workspace_read_file", buildJsonObject { put("path", path) }).getValue("text").jsonPrimitive.content
}
