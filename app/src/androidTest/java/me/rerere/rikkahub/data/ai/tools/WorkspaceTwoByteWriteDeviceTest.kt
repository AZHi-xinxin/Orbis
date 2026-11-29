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

/** Minimal reported write size, through the actual tool and native Android file implementation. */
class WorkspaceTwoByteWriteDeviceTest {
    @Test fun twoByteWritesRespectCreateDefaultAndNoOverwriteWithoutRootfs() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst is IsolatedGenerationLoopRunner)
        val context = inst.targetContext
        check(context.packageName == "org.orbis.agent.bodylab")
        check(context.applicationContext.javaClass == Application::class.java)
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "two-byte-write-").toFile()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val workspace = UUID.randomUUID().toString()
            val manager = WorkspaceManager(File(root, "workspaces"))
            val repository = WorkspaceRepository(db.workspaceDao(), manager, RootfsInstaller(manager),
                SettingsStore(context, AppScope().also { it.cancel() }))
            repository.createNative(workspace, "Synthetic two-byte write")
            val tools = createWorkspaceTools(workspace, repository).associateBy { it.name }
            suspend fun call(name: String, args: JsonObject): JsonObject = Json.parseToJsonElement(
                (tools.getValue(name).execute(args).single() as UIMessagePart.Text).text).jsonObject
            suspend fun write(path: String, text: String, overwrite: Boolean? = null) =
                call("workspace_write_file", buildJsonObject {
                    put("path", path); put("text", text)
                    overwrite?.let { put("overwrite", it) }
                })
            suspend fun checkBytes(path: String, expected: String) {
                val bytes = repository.readNativeBytes(workspace, path)
                assertEquals(2, bytes.size)
                assertEquals(expected, bytes.toString(Charsets.UTF_8))
                val read = call("workspace_read_file", buildJsonObject { put("path", path) })
                assertEquals(expected, read.getValue("text").jsonPrimitive.content)
            }

            val path = "/workspace/two-bytes.txt"
            val created = write(path, "ok", false)
            assertEquals(created.toString(), 2L, created["sizeBytes"]?.jsonPrimitive?.longOrNull)
            checkBytes(path, "ok")
            val refused = write(path, "NO", false)
            assertEquals("workspace_file_exists", refused["reason_code"]?.jsonPrimitive?.content)
            checkBytes(path, "ok")
            assertEquals(2L, write(path, "OK", true)["sizeBytes"]?.jsonPrimitive?.longOrNull)
            checkBytes(path, "OK")
            val defaultPath = "/workspace/nested/default.txt"
            assertEquals(2L, write(defaultPath, "hi")["sizeBytes"]?.jsonPrimitive?.longOrNull)
            checkBytes(defaultPath, "hi")
            assertFalse(manager.hasRootfs(workspace))
            assertFalse(manager.linuxDir(workspace).exists())
            assertFalse(root.walkTopDown().any { it.name.startsWith(".orbis-write-") })
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }
}
