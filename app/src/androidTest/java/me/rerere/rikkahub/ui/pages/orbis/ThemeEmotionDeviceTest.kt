package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ThemeEmotionDeviceTest {
    @get:Rule val compose=createShellComposeRule()
    @Test fun realMarkdownDisplaysEffectsWithoutLosingLinksOrCodeAndOffReturnsLiteralTags() {
        val enabled=mutableStateOf(true)
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalSettings provides Settings(), LocalEmotionDisplay provides EmotionDisplay(enabled.value),
                LocalEmotionTextEnabled provides true) {
                Column(Modifier.width(340.dp)) {
                    MarkdownBlock("[big]大字[/big] [glow]星光[/glow] [blur]轻声[/blur] [网页](https://example.com)")
                    MarkdownBlock("`[glow]代码[/glow]`")
                }
            }
        } }
        compose.waitUntil(5000) { compose.onAllNodesWithText("大字 星光 轻声 网页").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("[glow]代码[/glow]",substring=true).assertExists()
        compose.runOnIdle { enabled.value=false }
        compose.onNodeWithText("[big]大字[/big]",substring=true).assertExists()
    }
    @Test fun bodyPanelReturnControlCallsOnlyTheLocalReset() {
        val mood=mutableStateOf<String?>("我的雨后")
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalEmotionDisplay provides EmotionDisplay(true,mood.value) { mood.value=null }) { BodyMoodControls() }
        } }
        compose.onNodeWithTag("body-mood-return").performClick()
        compose.onNodeWithTag("body-mood-return").assertDoesNotExist()
    }
    @Test fun messageScopeIsIsolatedAndDisabledSwitchRestoresBase() {
        val enabled = mutableStateOf(true)
        val original = ChatTheme(me.rerere.rikkahub.data.orbis.theme.ThemePackage(name = "普通"), null)
        val custom = ChatTheme(me.rerere.rikkahub.data.orbis.theme.ThemePackage(name = "只这一句"), null)
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalChatTheme provides original,
                LocalEmotionDisplay provides EmotionDisplay(enabled.value),
                LocalMessageExpressions provides mapOf("a" to custom)) {
                Column {
                    MessageExpressionProvider("a", true) { androidx.compose.material3.Text("AI:" + LocalChatTheme.current!!.body.name) }
                    MessageExpressionProvider("b", true) { androidx.compose.material3.Text("另一句:" + LocalChatTheme.current!!.body.name) }
                    MessageExpressionProvider("a", false) { androidx.compose.material3.Text("人类:" + LocalChatTheme.current!!.body.name) }
                }
            }
        } }
        compose.onNodeWithText("AI:只这一句").assertExists()
        compose.onNodeWithText("另一句:普通").assertExists(); compose.onNodeWithText("人类:普通").assertExists()
        compose.runOnIdle { enabled.value = false }
        compose.onNodeWithText("AI:普通").assertExists()
    }
    @Test fun messageOnlyExpressionStillHasAHumanReturnControl() {
        val messageAppearance = mutableStateOf(true)
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalEmotionDisplay provides EmotionDisplay(enabled = true,
                hasMessageExpressions = messageAppearance.value, clear = { messageAppearance.value = false })) {
                BodyMoodControls()
            }
        } }
        compose.onNodeWithTag("body-mood-return").performClick()
        compose.onNodeWithTag("body-mood-return").assertDoesNotExist()
    }
}
