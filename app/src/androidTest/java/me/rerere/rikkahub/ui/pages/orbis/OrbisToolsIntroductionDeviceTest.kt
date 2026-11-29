package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class OrbisToolsIntroductionDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private val tags = listOf("eyebrow", "title", "help", "owner")

    private fun textColor(tag: String): Color {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag("tools-introduction-$tag")
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single().layoutInput.style.color
    }

    private fun assertAllTextColor(expected: Color) {
        tags.forEach { tag ->
            assertEquals(tag, expected, textColor(tag))
            assertEquals("$tag remains opaque", 1f, textColor(tag).alpha, 0f)
        }
    }

    @Test fun realOwnerProviderUsesHumanAssistantInkAndResetRestoresAuthoredColor() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))
        val owner = UUID.randomUUID().toString()
        val folder = File(context.filesDir, "orbis-themes/$owner")
        try {
            val store = openThemes(context, owner)
            val body = ThemePackage(name = "介绍区配色", bubbles = ThemeBubbles(assistant = ThemeBubble(text = "#314151")),
                interfaceTheme = ThemeInterface(colors = ThemeColors(text = "#382920", textSecondary = "#554433")))
            val draft = store.write(themeJson.encodeToString(body))
            val published = store.publish(draft.id, draft.revision)
            val ref = ThemeRef(draft.id, published.revision)
            store.confirm(ref)
            var shownAssistant: String? = null
            var globalMuted: Color? = null
            compose.setContent {
                CompositionLocalProvider(LocalSettings provides Settings()) {
                    MaterialTheme {
                        OrbisVisualTheme(darkTheme = false) {
                            AssistantThemeProvider(owner) {
                                OrbisInterfaceTheme {
                                    val current = LocalInterfaceTheme.current?.body?.bubbles?.assistant?.text
                                    val muted = OrbisTheme.colors.mutedInk
                                    SideEffect { shownAssistant = current; globalMuted = muted }
                                    OrbisToolsIntroduction("这是通用工具入口，内容归属上方显示的全局助手。")
                                }
                            }
                        }
                    }
                }
            }
            compose.waitUntil(5000) { shownAssistant == "#314151" }
            assertAllTextColor(Color(0xFF314151))
            store.setMaterialTextColor(ref, MaterialTextTarget.ASSISTANT, "#FFFFEE")
            compose.waitUntil(5000) { shownAssistant == "#FFFFEE" }
            assertAllTextColor(Color(0xFFFFFFEE))
            assertEquals("Other interface sections retain their authored palette", Color(0xFF554433), globalMuted)
            assertEquals(body, store.snapshot().resolve())
            store.setMaterialTextColor(ref, MaterialTextTarget.ASSISTANT, null)
            compose.waitUntil(5000) { shownAssistant == "#314151" }
            assertAllTextColor(Color(0xFF314151))
            assertEquals(body, store.snapshot().displayBody())
        } finally { folder.deleteRecursively() }
    }

    @Test fun chatOnlyThemeDoesNotChangeOriginalInterfaceIntroductionPalette() {
        val chatOnly = ThemePackage(name = "仅聊天配色", bubbles = ThemeBubbles(assistant = ThemeBubble(text = "#FF0000")))
        var native: OrbisColors? = null
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                MaterialTheme {
                    OrbisVisualTheme(darkTheme = false) {
                        CompositionLocalProvider(LocalChatTheme provides ChatTheme(chatOnly, null)) {
                            OrbisInterfaceTheme {
                                val colors = OrbisTheme.colors
                                SideEffect { native = colors }
                                OrbisToolsIntroduction("保留原本界面配色。")
                            }
                        }
                    }
                }
            }
        }
        compose.runOnIdle { assertNotNull(native) }
        assertEquals(native!!.onSand, textColor("eyebrow"))
        assertEquals(native!!.ink, textColor("title"))
        assertEquals(native!!.mutedInk, textColor("help"))
        assertEquals(native!!.mutedInk, textColor("owner"))
    }
}
