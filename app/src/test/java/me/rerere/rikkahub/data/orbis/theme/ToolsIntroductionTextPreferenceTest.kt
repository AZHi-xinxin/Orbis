package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ToolsIntroductionTextPreferenceTest {
    private fun withStore(block: (ThemeRepository, File) -> Unit) {
        val root = Files.createTempDirectory("tools-intro-ink").toFile()
        try { block(ThemeRepository(root.resolve("orbis-themes/owner")), root) }
        finally { root.deleteRecursively() }
    }

    @Test fun displayedAssistantInkSurvivesThemeUpdateAndResetUsesLatestAuthoredColor() = withStore { store, root ->
        val authored = ThemePackage(name = "后台说明字色", bubbles = ThemeBubbles(assistant = ThemeBubble(text = "#314151")),
            interfaceTheme = ThemeInterface(colors = ThemeColors(text = "#382920", textSecondary = "#554433")))
        val draft = store.write(themeJson.encodeToString(authored))
        val published = store.publish(draft.id, draft.revision)
        val ref = ThemeRef(draft.id, published.revision)
        store.confirm(ref)
        assertEquals("#314151", store.snapshot().displayBody()!!.bubbles.assistant.text)
        store.setMaterialTextColor(ref, MaterialTextTarget.ASSISTANT, "#FFFFEE")
        val reopened = ThemeRepository(root.resolve("orbis-themes/owner"))
        assertEquals("#FFFFEE", reopened.snapshot().displayBody()!!.bubbles.assistant.text)
        assertEquals(authored, reopened.snapshot().resolve())
        assertEquals(authored.interfaceTheme, reopened.snapshot().displayBody()!!.interfaceTheme)

        val nextDraft = store.patch("""{"bubbles":{"assistant":{"text":"#254565"}}}""", ref.id, ref.revision)
        val next = store.publish(ref.id, nextDraft.revision)
        val updated = ThemeRef(next.id, next.revision)
        store.confirm(updated)
        assertEquals("#FFFFEE", reopened.snapshot().displayBody()!!.bubbles.assistant.text)
        store.setMaterialTextColor(updated, MaterialTextTarget.ASSISTANT, null)
        assertEquals("#254565", reopened.snapshot().displayBody()!!.bubbles.assistant.text)
        assertEquals(reopened.snapshot().resolve(), reopened.snapshot().displayBody())
        assertTrue(ThemeRepository(root.resolve("orbis-themes/another-owner")).snapshot().materialTextColors.isEmpty())
    }

    @Test fun userAndChromeInkDoNotReplaceAssistantExplanationInk() = withStore { store, _ ->
        val draft = store.write("""{"name":"分别调字色","bubbles":{"assistant":{"text":"#334455"}},"interface":{}}""")
        val published = store.publish(draft.id, draft.revision)
        val ref = ThemeRef(draft.id, published.revision)
        store.confirm(ref)
        store.setMaterialTextColor(ref, MaterialTextTarget.USER, "#FFFFFF")
        store.setMaterialTextColor(ref, MaterialTextTarget.CHROME, "#FFEEDD")
        val displayed = store.snapshot().displayBody()!!
        assertEquals("#334455", displayed.bubbles.assistant.text)
        assertEquals("#FFFFFF", displayed.bubbles.user.text)
        assertEquals("#FFEEDD", displayed.chrome.onComposer)
    }
}
