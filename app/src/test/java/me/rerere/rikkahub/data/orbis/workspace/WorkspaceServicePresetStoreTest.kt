package me.rerere.rikkahub.data.orbis.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceServicePresetStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun saveListUpdateAndDeletePresets() {
        val store = WorkspaceServicePresetStore(tempFolder.newFolder("presets"))
        val root = "ws_demo_1"
        assertTrue(store.list(root).isEmpty())

        val created = store.save(root, "本地文档服务", "python3 -m http.server 8080", "/workspace/docs")
        assertEquals("本地文档服务", created.name)
        assertEquals("/workspace/docs", created.cwd)
        assertEquals(1, store.list(root).size)

        val updated = store.save(root, "本地 API 服务", "node server.js", "/workspace", id = created.id)
        assertEquals(created.id, updated.id)
        assertEquals("本地 API 服务", store.list(root).single().name)
        assertEquals("node server.js", store.list(root).single().command)

        assertTrue(store.delete(root, created.id))
        assertFalse(store.delete(root, created.id))
        assertTrue(store.list(root).isEmpty())
    }

    @Test
    fun rejectsUnsafeRootsBlankFieldsAndRelativeCwd() {
        val store = WorkspaceServicePresetStore(tempFolder.newFolder("presets_invalid"))
        assertThrowsIllegalArg { store.save("../escape", "a", "echo 1", "/workspace") }
        assertThrowsIllegalArg { store.save("ws1", "   ", "echo 1", "/workspace") }
        assertThrowsIllegalArg { store.save("ws1", "ok", "   ", "/workspace") }
        assertThrowsIllegalArg { store.save("ws1", "ok", "echo 1", "relative/path") }
    }

    private fun assertThrowsIllegalArg(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException", threw)
    }
}
