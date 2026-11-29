package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.orbis.theme.ThemeNativeDefinition
import me.rerere.rikkahub.data.orbis.theme.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import me.rerere.rikkahub.ui.components.message.LocalThemeMotionClock
import me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteTranscript
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.pages.setting.components.NativeThemePaletteGrid
import me.rerere.rikkahub.ui.pages.setting.components.NativeThemePalettePreview
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ThemeNativeDeviceTest {
    @get:Rule val compose=createShellComposeRule()
    @Test fun aiPaletteHasPresetStyleLabelSelectionAndHumanManagementMenu() {
        val theme=ThemeNativeDefinition("海盐夜航","#557799").theme("00000000-0000-4000-8000-000000000001")
        val selected=mutableStateOf("");var edited=false
        compose.setContent { MaterialTheme { CompositionLocalProvider(LocalDarkMode provides false) {
            Column(Modifier.width(360.dp).verticalScroll(rememberScrollState())) {
                NativeThemePaletteGrid(listOf(theme),selected.value,{selected.value=it.id},{edited=true},{},{})
                NativeThemePalettePreview(theme)
            }
        } } }
        compose.onNodeWithTag("native-theme-${theme.id}").performClick()
        compose.runOnIdle {assertEquals(theme.id,selected.value)}
        compose.onAllNodesWithText("【AI设计】").onFirst().assertIsDisplayed()
        compose.onNodeWithTag("native-theme-manage-${theme.id}").performClick()
        compose.onNodeWithText("编辑副本").performClick();compose.runOnIdle {assertTrue(edited)}
        val bitmap=compose.onRoot().captureToImage().asAndroidBitmap()
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,"axu-native-theme327-preview.png")
            .outputStream().use {bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
    }
    @Test fun contextFrameMovesWithoutChangingLiveNumbersOrOpenAction() {
        val clock=mutableLongStateOf(0L);var opened=0
        val frame=ThemeDrawing(layers=listOf(ThemeVectorLayer("M12 8 L28 8 L28 20 L12 20 Z",fill="#FF2200",
            motion=ThemeMotion(frames=listOf(ThemeKeyframe(0f),ThemeKeyframe(1f,x=50f))))))
        val budget=me.rerere.rikkahub.data.model.deriveOrbisContextBudget(
            currentMessages=emptyList(),currentModelId=null,referenceLimit=1000000,isGenerating=false,
            reminderThresholdTokens=600000,currentUsageTokens=120000,currentUsageSource="合成")
        compose.setContent {MaterialTheme {OrbisVisualTheme(darkTheme=false) {
            CompositionLocalProvider(LocalThemeMotionClock provides clock) {
                OrbisContextBudgetButton(budget,"合成",onOpen={opened++},nativeFrame=frame)
            }
        }}}
        val node=compose.onNodeWithTag("orbis-context-budget-button")
        val a=node.captureToImage().toPixelMap();val bounds=node.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {clock.longValue=3500L}
        val b=node.captureToImage().toPixelMap();var changed=0
        for(y in 0 until a.height) for(x in 0 until a.width) {
            if(a[x,y]!=b[x,y]) changed++
            if(x in a.width*4/10..a.width*6/10 && y in a.height*4/10..a.height*6/10) assertEquals(a[x,y],b[x,y])
        }
        assertTrue(changed>0);assertEquals(bounds,node.fetchSemanticsNode().boundsInRoot)
        node.assert(hasContentDescription("上下文，提醒阈值 600K，参考用量 20%"))
        node.performClick();compose.onNodeWithTag("orbis-context-threshold-input").assertExists()
        compose.runOnIdle {assertEquals(1,opened)}
    }
    @Test fun voiceTranscriptUsesVoiceStyleThenProseAndHumanColorFallback() {
        val theme=mutableStateOf<ChatTheme?>(ChatTheme(ThemePackage(name="转写",bubbles=ThemeBubbles(
            assistant=ThemeBubble(text="#663344"),voiceAssistant=ThemeBubble(text="#234567",typography=ThemeTypography(weight=700)))),null))
        compose.setContent {MaterialTheme {CompositionLocalProvider(LocalChatTheme provides theme.value,
            me.rerere.rikkahub.ui.context.LocalOrbisChatTextColor provides Color(0xFF445566)) {
            OrbisVoiceNoteTranscript("这是合成转写",false)
        }}}
        fun style() : androidx.compose.ui.text.TextStyle {
            val layouts=mutableListOf<TextLayoutResult>()
            compose.onNodeWithTag("orbis-voice-note-transcript").performSemanticsAction(SemanticsActions.GetTextLayoutResult) {it(layouts)}
            return layouts.single().layoutInput.style
        }
        assertEquals(Color(0xFF234567),style().color);assertEquals(FontWeight.Bold,style().fontWeight)
        compose.runOnIdle {theme.value=theme.value!!.copy(body=theme.value!!.body.copy(bubbles=ThemeBubbles(assistant=ThemeBubble(text="#663344"))))}
        assertEquals(Color(0xFF663344),style().color)
        compose.runOnIdle {theme.value=null};assertEquals(Color(0xFF445566),style().color)
    }
}
