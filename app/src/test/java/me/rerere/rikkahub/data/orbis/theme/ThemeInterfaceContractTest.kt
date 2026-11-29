package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ThemeInterfaceContractTest {
    @Test fun guideExampleIsValidAndItsVoiceStickerActuallyMoves() {
        val body = themeInterfaceExample(); body.validate(); assertTrue(body.hasMotion())
        assertNotEquals(0f, body.bubbles.voiceAssistant!!.stickers.single().drawing!!.layers.last().motion!!.at(0).rotation,0f)
    }
    @Test fun optInVoiceAndInterfaceSurvivePublishAndDoNotBypassPreview() = withStore { store ->
        val body = """{"name":"边缘小猫","interface":{"drawer":{"opacity":0.4,"radius":12},"card":{"material":{"type":"frosted"}}},"bubbles":{"voiceAssistant":{"shape":"cat","opacity":0.7,"pattern":"stars"}}}"""
        val draft = store.write(body)
        val pub = store.publish(draft.id, draft.revision)
        val ref = ThemeRef(pub.id, pub.revision)
        assertFalse(store.requestApply(ref)); assertNull(store.snapshot().active)
        store.confirm(ref)
        assertEquals(.4f, store.snapshot().resolve()!!.interfaceTheme!!.drawer!!.opacity, 0f)
        assertEquals("cat", store.snapshot().resolve()!!.bubbles.voiceAssistant!!.shape)
        val patched = store.patch("""{"interface":{"drawer":{"radius":6}}}""", pub.id, pub.revision)
        assertEquals(.4f, patched.draft!!.interfaceTheme!!.drawer!!.opacity, 0f)
        assertEquals("cat", patched.draft.bubbles.voiceAssistant!!.shape)
        store.useOriginal(); assertNull(store.snapshot().active)
    }
    @Test fun legacyAndInvalidOptionalFields() {
        val old = parseTheme("""{"name":"旧主题"}""")
        assertNull(old.interfaceTheme); assertNull(old.bubbles.voiceAssistant)
        for (body in listOf(
            """{"name":"bad","interface":{"drawer":{"opacity":1.1}}}""",
            """{"name":"bad","interface":{"drawer":{"radius":41}}}""",
            """{"name":"bad","interface":{"colors":{"text":"#FFFFFF"}}}""",
            """{"name":"bad","bubbles":{"voiceUser":{"opacity":-1}}}""",
        )) assertThrows(Exception::class.java) { parseTheme(body) }
    }
    @Test fun allNewAssetsParticipateInRetentionAndValidation() {
        val asset = "a".repeat(64) + ".png"
        val body = ThemePackage(name="素材", assets=listOf(asset), interfaceTheme=ThemeInterface(
            background=ThemeBackground(type="image",asset=asset),card=ThemeSurface(texture=ThemeBubbleTexture(type="image",asset=asset))),
            bubbles=ThemeBubbles(voiceAssistant=ThemeBubble(stickers=listOf(ThemeSticker(asset=asset,pixelated=true)))))
        body.validate()
        assertEquals(setOf("interface.background.asset", "interface.card.texture.asset", "bubbles.voiceAssistant.stickers[0].asset"), body.assetReferences().keys)
        assertEquals(body, parseTheme(themeJson.encodeToString(body)))
        assertThrows(ThemeAssetException::class.java) { body.copy(assets=emptyList()).validate() }
    }
    @Test fun layoutIsOwnerScopedCasProtectedAndRestoreNeverEnablesThemePermission() = withStore { store ->
        val draft = store.write("""{"name":"保留"}""")
        val saved = store.saveLauncher(ThemeLauncherLayout(hidden=setOf("GAMES"),order=listOf("BODY","WORKSPACE")),0)
        assertFalse(saved.visible().contains("GAMES")); assertEquals("BODY",saved.visible().first())
        assertThrows(IllegalStateException::class.java) { store.saveLauncher(saved,0) }
        executeThemeTool(store,buildJsonObject { put("action","layout_restore");put("id","GAMES") })
        assertTrue(store.snapshot().launcher.visible().contains("GAMES"))
        assertEquals(draft, store.snapshot().entries.single()); assertFalse(store.snapshot().allowAiApply)
        assertThrows(IllegalArgumentException::class.java) { store.restoreLauncher(setOf("EXECUTE_SHELL")) }
    }
    @Test fun movedShortcutDoesNotLoseHiddenOrNewCapabilities() {
        val a=ThemeLauncherLayout(order=listOf("BODY","GAMES"),hidden=setOf("GAMES"))
        val b=a.moved("BODY","WORKSPACE")
        assertEquals(a.visible().toSet(),b.visible().toSet()); assertEquals(a.hidden,b.hidden)
        assertTrue("CALLS" in b.visible()); assertFalse("GAMES" in b.visible())
    }
    private fun withStore(block: (ThemeRepository)->Unit) {
        val dir=Files.createTempDirectory("theme-interface").toFile()
        try { block(ThemeRepository(dir.resolve("orbis-themes/owner"))) } finally { dir.deleteRecursively() }
    }
}
