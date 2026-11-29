package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.data.model.ToolInitiative
import me.rerere.rikkahub.data.orbis.theme.ThemeInterface
import me.rerere.rikkahub.data.orbis.theme.ThemePackage
import me.rerere.rikkahub.data.orbis.theme.ThemeSurface
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic settings only: no real preferences, provider, tools, account or network. */
@RunWith(AndroidJUnit4::class)
class ToolInitiativePanelDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private var value by mutableStateOf(ToolInitiative.NORMAL)
    private var writes = 0
    private val ink = Color(0xFF243924)

    private fun show(enabled: Boolean = true, width: Int = 390, fontScale: Float = 1f) {
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) {
                MaterialTheme {
                    OrbisVisualTheme(darkTheme = false, colors = OrbisPalette.Light.copy(ink = ink, panel = Color(0xFFF4E5C4))) {
                        val theme = ThemePackage(name = "synthetic initiative", interfaceTheme = ThemeInterface(card = ThemeSurface(opacity = .7f)))
                        CompositionLocalProvider(LocalInterfaceTheme provides ChatTheme(theme, null)) {
                            Box(Modifier.requiredWidth(width.dp).requiredHeight(540.dp).background(Color(0xFF608AAD))) {
                                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("initiative-scroll")) {
                                    OrbisToolInitiativeCard(value, enabled) { value = it; writes++ }
                                    Spacer(Modifier.height(16.dp).fillMaxWidth().testTag("initiative-end"))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun reveal(tag: String): SemanticsNodeInteraction = compose.onNodeWithTag(tag).performScrollTo()

    @Test fun normalIsSelectedByDefaultAndReclickDoesNotWrite() {
        show()
        reveal("tool-initiative-normal").assertIsSelected().performClick()
        reveal("tool-initiative-low").assertIsNotSelected()
        reveal("tool-initiative-high").assertIsNotSelected()
        compose.onNodeWithText("当前：一般 · 下一轮生效").assertExists()
        compose.runOnIdle { assertEquals(0, writes) }
    }

    @Test fun humanCanSelectEachLevelAndInspectTheExactNextRoundPrompt() {
        show()
        reveal("tool-initiative-high").performClick().assertIsSelected()
        reveal("tool-initiative-preview-toggle").performClick()
        compose.onNodeWithTag("tool-initiative-prompt").assertTextEquals(ToolInitiative.HIGH.prompt!!)
        reveal("tool-initiative-low").performClick().assertIsSelected()
        compose.onNodeWithTag("tool-initiative-prompt").assertTextEquals(ToolInitiative.LOW.prompt!!)
        reveal("tool-initiative-normal").performClick().assertIsSelected()
        compose.onNodeWithTag("tool-initiative-prompt").assertTextEquals("一般不额外加入提示。")
        compose.runOnIdle { assertEquals(3, writes); assertEquals(ToolInitiative.NORMAL, value) }
    }

    @Test fun pendingSaveDisablesChangesButStillAllowsReadingThePrompt() {
        value = ToolInitiative.HIGH
        show(enabled = false)
        reveal("tool-initiative-low").assertIsNotEnabled().performTouchInput { click() }
        reveal("tool-initiative-high").assertIsSelected().assertIsNotEnabled()
        reveal("tool-initiative-preview-toggle").performClick()
        compose.onNodeWithTag("tool-initiative-prompt").assertTextEquals(ToolInitiative.HIGH.prompt!!)
        compose.runOnIdle { assertEquals(0, writes); assertEquals(ToolInitiative.HIGH, value) }
    }

    @Test fun narrowLargeTextKeepsSelectionWarningAndPromptReachableWithOpaqueInk() {
        show(width = 300, fontScale = 1.6f)
        reveal("tool-initiative-high").assertIsDisplayed().performClick().assertIsSelected()
        reveal("tool-initiative-warning").assertIsDisplayed()
        reveal("tool-initiative-preview-toggle").assertIsDisplayed().performClick()
        reveal("tool-initiative-prompt").assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag("tool-initiative-prompt").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(ink, layouts.single().layoutInput.style.color)
        val node = compose.onNodeWithTag("tool-initiative-prompt").fetchSemanticsNode()
        assertTrue(layouts.single().lineCount > 1)
        assertFalse(layouts.single().didOverflowWidth)
        assertTrue(node.boundsInRoot.width > 0)
        reveal("initiative-end").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, writes) }
    }
}
