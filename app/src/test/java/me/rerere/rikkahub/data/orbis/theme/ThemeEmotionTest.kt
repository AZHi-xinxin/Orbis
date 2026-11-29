package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.UUID

class ThemeEmotionTest {
    private fun withStore(block: (ThemeRepository) -> Unit) {
        val dir = Files.createTempDirectory("emotion-test").toFile()
        try { block(ThemeRepository(dir.resolve("orbis-themes/owner"))) } finally { dir.deleteRecursively() }
    }
    private fun publish(store: ThemeRepository, name: String, expression: ThemeExpression? = ThemeExpression()): ThemeRef {
        val draft = store.write(themeJson.encodeToString(ThemePackage(name = name, expression = expression)))
        val entry = store.publish(draft.id, draft.revision)
        return ThemeRef(entry.id, entry.revision)
    }
    @Test fun arbitraryAuthoredNamesAndDrawingHaveNoFixedEmotionTaxonomy() {
        val body = parseTheme("""{"name":"雨停之后·我的定义","expression":{"backdrop":{"layers":[{"path":"M0 10 L100 30","stroke":"#456789","motion":{"frames":[{"at":0},{"at":1,"y":15}]}}]},"textGlow":"#345678","breathe":true}}""")
        assertTrue(body.hasMotion())
        assertEquals("雨停之后·我的定义", body.name)
        assertThrows(IllegalArgumentException::class.java) { parseTheme("""{"name":"bad","expression":{"glowStrength":3}}""") }
        assertThrows(IllegalArgumentException::class.java) { parseTheme("""{"name":"bad","expression":{"backdrop":{"outline":"M0 0 L20 20 Z"}}}""") }
    }
    @Test fun independentHumanGrantOffAndRestorePreserveOriginalVersionAndMessages() = withStore { store ->
        val original = publish(store, "原主题", null); store.confirm(original)
        val custom = publish(store, "我自己命名的情绪")
        val before = store.snapshot()
        assertThrows(IllegalStateException::class.java) { store.setExpression(custom) }
        assertEquals(before, store.snapshot())
        store.allowMoodEffects(true); store.setExpression(custom)
        assertEquals(before.entries, store.snapshot().entries); assertEquals(original, store.snapshot().active)
        store.setExpression(null); assertEquals(original, store.snapshot().active)
        store.setExpression(custom); store.allowMoodEffects(false)
        assertFalse(store.snapshot().allowMoodEffects)
        assertEquals(original, store.snapshot().active)
        assertFalse(store.snapshot().allowAiApply)
    }
    @Test fun messageScopeRequiresHostIdentityAndDoesNotChangeGlobalTheme() = withStore { store ->
        val custom = publish(store, "只给这一句")
        store.allowMoodEffects(true)
        val args = buildJsonObject { put("action", "express"); put("id", custom.id); put("revision", custom.revision); put("scope", "message") }
        assertThrows(IllegalStateException::class.java) { executeThemeTool(store, args) }
        val id = UUID.randomUUID().toString()
        executeThemeTool(store, args, id)
        assertEquals(custom, store.snapshot().messageExpressions[id]); assertNull(store.snapshot().expression)
        assertThrows(ThemeParameterException::class.java) { executeThemeTool(store, JsonObject(args + ("messageId" to JsonPrimitive(id))), id) }
        executeThemeTool(store, buildJsonObject { put("action", "clear_expression"); put("scope", "message") }, id)
        assertTrue(store.snapshot().messageExpressions.isEmpty())
        assertFalse(store.snapshot().allowAiApply)
    }
    @Test fun publicationKeepsBoundVersionsAndDeleteCleansBindings() = withStore { store ->
        val ref = publish(store, "沿用的设计"); val id = UUID.randomUUID().toString()
        store.allowMoodEffects(true); store.setExpression(ref, id); store.setExpression(ref)
        repeat(24) {
            val old = store.snapshot().entries.single()
            val draft = store.patch("""{"name":"微调$it"}""", old.id, old.revision)
            store.publish(draft.id, draft.revision)
        }
        assertNotNull(store.snapshot().resolve(ref)); assertEquals(20, store.snapshot().entries.single().versions.size)
        val old = store.snapshot().entries.single(); store.delete(old.id, old.revision)
        assertNull(store.snapshot().expression); assertTrue(store.snapshot().messageExpressions.isEmpty())
    }
    @Test fun disabledPermissionDoesNotTravelInActualBackup() {
        val root = Files.createTempDirectory("emotion-backup").toFile()
        try {
            val files = root.resolve("files")
            val store = ThemeRepository(files.resolve("orbis-themes/owner"))
            val ref = publish(store, "保留定义"); store.allowMoodEffects(true); store.setExpression(ref)
            val staged = root.resolve("stage")
            ThemeBackup.stageSnapshot(files, staged)
            val saved = themeJson.decodeFromString<ThemeState>(staged.resolve("orbis-themes/owner/themes.json").readText())
            assertFalse(saved.allowMoodEffects); assertEquals(ref,saved.expression)
            assertTrue(store.snapshot().allowMoodEffects)
        } finally { root.deleteRecursively() }
    }
    @Test fun generationHostBindsCurrentMessageAndToolReturnsTheActualReceipt() = kotlinx.coroutines.runBlocking {
        withStore { store ->
            val ref = publish(store,"宿主绑定"); store.allowMoodEffects(true)
            val id = UUID.randomUUID().toString()
            val tool = themeTool({store},{true})
            val result = kotlinx.coroutines.runBlocking {
                me.rerere.rikkahub.data.ai.executeGenerationTool(tool, buildJsonObject {
                    put("action","express");put("id",ref.id);put("revision",ref.revision);put("scope","message")
                },"tool-call",id,"conversation")
            }
            assertTrue((result.single() as me.rerere.ai.ui.UIMessagePart.Text).text.contains("expression_applied"))
            assertEquals(ref,store.snapshot().messageExpressions[id])
        }
    }
}
