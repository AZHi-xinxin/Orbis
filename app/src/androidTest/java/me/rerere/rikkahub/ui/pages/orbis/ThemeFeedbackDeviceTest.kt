package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.message.*
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ThemeFeedbackDeviceTest {
    @get:Rule val compose=createShellComposeRule()
    @Test fun meterKeepsExactForegroundUnknownAndProtectedCenterOnCustomPath() {
        val ratio=mutableStateOf<Double?>(1.0)
        val path=mutableStateOf<String?>(null)
        compose.setContent {MaterialTheme {
            ThemeContextMeterView(ThemeContextMeter(color="#12CC80",trackColor="#334455",width=4f,path=path.value),ratio.value,
                Color.Red,Color.Blue,Modifier.size(88.dp).background(Color.Black).testTag("meter"))
        }}
        fun countGreen():Int {
            val p=compose.onNodeWithTag("meter").captureToImage().toPixelMap()
            return (0 until p.height).sumOf {y -> (0 until p.width).count {x ->
                val c=p[x,y];c.green>.7f && c.red<.15f && c.blue in .4f.. .6f
            }}
        }
        assertTrue(countGreen()>100)
        compose.runOnIdle {ratio.value=null};assertEquals(0,countGreen())
        compose.runOnIdle {ratio.value=1.0;path.value="M0 50 L100 50"}
        val p=compose.onNodeWithTag("meter").captureToImage().toPixelMap()
        assertEquals(Color.Black,p[p.width/2,p.height/2]);assertTrue(countGreen()>20)
    }
    @Test fun composerSettingsUseAuthoredAccentWithAndWithoutExplicitInterface() {
        val explicit=mutableStateOf(false)
        val palette=ThemeColors(background="#101820",surface="#203040",primary="#12CC80",onPrimary="#102020",text="#FFFFFF")
        compose.setContent {MaterialTheme {
            val body=ThemePackage(name="按钮配色",colors=palette,interfaceTheme=if(explicit.value) ThemeInterface(colors=palette.copy(primary="#CC4488")) else null)
            CompositionLocalProvider(LocalChatTheme provides ChatTheme(body,null)) {
                Box(Modifier.width(380.dp)) {
                    me.rerere.rikkahub.ui.components.ai.OrbisComposerControls {
                        me.rerere.rikkahub.ui.components.ai.OrbisComposerTabs(null,true,{}, {}, {})
                    }
                }
            }
        }}
        fun count(color: Color): Int {
            val image=compose.onNodeWithTag("orbis-composer-controls").captureToImage().toPixelMap()
            return (0 until image.height).sumOf {y -> (0 until image.width).count {x -> image[x,y]==color}}
        }
        compose.onNodeWithText("后台设置").assertIsDisplayed()
        compose.onNodeWithText("对话设置").assertExists()
        assertTrue(count(Color(0xFF12CC80))>200)
        compose.runOnIdle {explicit.value=true}
        assertEquals(0,count(Color(0xFF12CC80)))
        assertTrue(count(Color(0xFFCC4488))>200)
    }
    @Test fun colorOnlyVoiceThemeDoesNotDoublePaddingAndSmallerPaddingShrinksHeight() {
        val mode=mutableIntStateOf(0)
        compose.setContent {MaterialTheme {
            val body=ThemePackage(name="语音测试",bubbles=ThemeBubbles(voiceAssistant=when(mode.intValue) {
                0->null;1->ThemeBubble(bg="#334455",text="#FFFFFF");else->ThemeBubble(bg="#334455",text="#FFFFFF",padding=6)
            }))
            CompositionLocalProvider(LocalChatTheme provides ChatTheme(body,null)) {
                Box(Modifier.testTag("voice")) {OrbisVoiceNoteSurface(false) {OrbisVoiceNoteVisual(false,12000,false,true)}}
            }
        }}
        fun height()=compose.onNodeWithTag("voice").fetchSemanticsNode().boundsInRoot.height
        val original=height();compose.runOnIdle {mode.intValue=1};val colorOnly=height()
        assertEquals(original,colorOnly,1f)
        compose.runOnIdle {mode.intValue=2};assertTrue(height()<colorOnly)
    }
    @Test fun detailsAtStartStillAllowsEmotionRenderingForFollowingBody() {
        val enabled=mutableStateOf(true)
        compose.setContent {MaterialTheme {
            CompositionLocalProvider(LocalSettings provides Settings(),LocalEmotionTextEnabled provides true,
                LocalEmotionDisplay provides EmotionDisplay(enabled.value,effects=ThemeExpression(textGlow="#FF5599"))) {
                Column(Modifier.width(340.dp)) {
                    MarkdownBlock("<details><summary>查看</summary>内部[big]也可显示[/big]</details>\n\n[big]后续正文[/big]")
                }
            }
        }}
        compose.waitUntil(5000) {compose.onAllNodesWithText("后续正文",substring=true).fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithText("[big]后续正文[/big]",substring=true).assertDoesNotExist()
        compose.onNodeWithText("查看",substring=true).performClick()
        compose.waitUntil(5000) {compose.onAllNodesWithText("内部也可显示",substring=true).fetchSemanticsNodes().isNotEmpty()}
        compose.runOnIdle {enabled.value=false}
        compose.onNodeWithText("[big]后续正文[/big]",substring=true).assertExists()
    }
}
