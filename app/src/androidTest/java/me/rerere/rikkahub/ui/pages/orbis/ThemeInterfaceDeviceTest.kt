package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteSurface
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ThemeInterfaceDeviceTest {
    @get:Rule val compose=createShellComposeRule()

    @Test fun legacyNativePaletteAndOptInPaletteRemainSeparate() {
        val opted=mutableStateOf(false)
        var captured: OrbisColors? = null
        val native=OrbisPalette.Light
        val body=ThemePackage(name="合成",colors=ThemeColors(background="#101010",surface="#202020",
            text="#EEEEEE",textSecondary="#BBBBBB",primary="#FFFFFF",onPrimary="#111111"))
        compose.setContent { MaterialTheme { OrbisVisualTheme(darkTheme=false) {
            CompositionLocalProvider(LocalChatTheme provides ChatTheme(body.copy(interfaceTheme=if(opted.value) ThemeInterface() else null),null)) {
                OrbisInterfaceTheme { captured=OrbisTheme.colors;Text("界面仍可读") }
            }
        } } }
        compose.runOnIdle { assertEquals(native.ink,captured!!.ink); opted.value=true }
        compose.runOnIdle { assertEquals(Color(0xFFEEEEEE),captured!!.ink); assertEquals(Color(0xFF202020),captured!!.panel) }
    }

    @Test fun transparentInterfaceSurfaceKeepsOpaqueForegroundAndAction() {
        var clicks=0
        val backdrop=Color(0xFF335577)
        val theme=ChatTheme(ThemePackage(name="透明界面",interfaceTheme=ThemeInterface(surface=ThemeSurface(opacity=.25f))),null)
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalInterfaceTheme provides theme) {
                Box(Modifier.size(140.dp).background(backdrop)) {
                    OrbisInterfaceSurface("card",Modifier.size(120.dp).testTag("card").clickable{clicks++},
                        color=Color.White,contentColor=Color.Black) {
                        Box(Modifier.fillMaxSize()) { Box(Modifier.padding(55.dp).size(8.dp).background(Color.Black)) }
                    }
                }
            }
        } }
        val pixels=compose.onNodeWithTag("card").captureToImage().toPixelMap()
        val expected=Color.White.copy(alpha=.25f).compositeOver(backdrop)
        assertEquals(expected.red,pixels[pixels.width/3,pixels.height/3].red,.03f)
        compose.onNodeWithTag("card").performClick();compose.runOnIdle { assertEquals(1,clicks) }
    }

    @Test fun voiceBubbleAcceptsIndependentShapeAndKeepsItsButton() {
        var played=false
        val body=ThemePackage(name="语音",bubbles=ThemeBubbles(voiceAssistant=ThemeBubble(shape="cat",opacity=.5f,pattern="stars")))
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalChatTheme provides ChatTheme(body,null)) {
                OrbisVoiceNoteSurface(false) { Text("播放 12 秒",Modifier.testTag("play").clickable{played=true}.padding(12.dp)) }
            }
        } }
        compose.onNodeWithTag("play").performClick();compose.runOnIdle { assertTrue(played) }
    }

    @Test fun animatedVoiceCatChangesPixelsAndPreviewShowsInterfaceRegions() {
        val time=mutableLongStateOf(0L)
        val body=themeInterfaceExample()
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalChatTheme provides ChatTheme(body,null),
                me.rerere.rikkahub.ui.components.message.LocalThemeMotionClock provides time) {
                Column(Modifier.width(340.dp).background(Color(0xFFE4EBF1))) {
                    Box(Modifier.testTag("animated-cat")) { OrbisVoiceNoteSurface(false) { Text("▷  语音 12 秒") } }
                    OrbisInterfaceTheme {
                        OrbisInterfaceCanvas(Modifier.fillMaxWidth()) {
                            Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                                listOf("drawer" to "会话侧栏", "composerPanel" to "能力 · 表情 · 语音", "navigation" to "北斗导航", "card" to "工具入口").forEach { (role,label) ->
                                    OrbisInterfaceSurface(role,Modifier.fillMaxWidth()) { Text(label,Modifier.padding(16.dp)) }
                                }
                            }
                        }
                    }
                }
            }
        } }
        val a=compose.onNodeWithTag("animated-cat").captureToImage().toPixelMap()
        compose.runOnIdle { time.longValue=1750L }
        val b=compose.onNodeWithTag("animated-cat").captureToImage().toPixelMap()
        var changed=false
        for(y in 0 until a.height) for(x in 0 until a.width) if(a[x,y]!=b[x,y]) changed=true
        assertTrue("Cat tail must move without modifying voice content",changed)
        val bitmap=compose.onRoot().captureToImage().asAndroidBitmap()
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,"axu-theme327-preview.png")
            .outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
    }

    @Test fun launcherLongPressDragHideAndAiRestorePersistWithoutTouchingAnotherOwner() {
        val root=File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,"launcher-${UUID.randomUUID()}").canonicalFile
        try {
            val store=ThemeRepository(root.resolve("orbis-themes/owner"))
            val other=ThemeRepository(root.resolve("orbis-themes/other"))
            compose.setContent { MaterialTheme { CompositionLocalProvider(me.rerere.rikkahub.ui.components.message.LocalThemeMotionAllowed provides false) {
                OrbisLauncherGrid(store,Modifier.width(360.dp).height(640.dp),header={},footer={}) { id, _, modifier ->
                    OrbisToolEntryCard(id,"合成入口",{},modifier){Text("✦")}
                }
            } } }
            compose.waitUntil(5000) { compose.onNodeWithTag("orbis-tool-grid").fetchSemanticsNode().config
                .getOrElse(androidx.compose.ui.semantics.SemanticsProperties.StateDescription) { "" } == "工具布局已加载" }
            val from=compose.onNodeWithTag("tool-shortcut-COMMUNITY").fetchSemanticsNode().boundsInRoot.center
            compose.onRoot().performTouchInput { down(from) }
            compose.mainClock.advanceTimeBy(750)
            compose.waitForIdle()
            val to=compose.onNodeWithTag("tool-shortcut-TABLETOP").fetchSemanticsNode().boundsInRoot.center
            compose.onRoot().performTouchInput { moveTo(to,300) }
            compose.mainClock.advanceTimeBy(400)
            compose.waitForIdle()
            compose.onNodeWithTag("hide-shortcut-COMMUNITY").assertExists()
            compose.onRoot().performTouchInput { up() }
            compose.waitUntil(5000) { store.snapshot().launcher.order.isNotEmpty() }
            compose.onNodeWithTag("hide-shortcut-COMMUNITY").assertExists()
            compose.onNodeWithTag("hide-shortcut-COMMUNITY").performClick()
            compose.waitUntil(5000) { "COMMUNITY" in store.snapshot().launcher.hidden }
            compose.onNodeWithTag("tool-shortcut-COMMUNITY").assertDoesNotExist()
            store.restoreLauncher(setOf("COMMUNITY"))
            compose.waitUntil(5000) { compose.onAllNodesWithTag("tool-shortcut-COMMUNITY").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(ThemeLauncherLayout(),other.snapshot().launcher)
            assertTrue(store.snapshot().entries.isEmpty());assertFalse(store.snapshot().allowAiApply)
            assertTrue(ThemeRepository(root.resolve("orbis-themes/owner")).snapshot().launcher.visible().contains("COMMUNITY"))
        } finally { root.deleteRecursively() }
    }

    @Test fun edgeTravelAndSoundResponseChangeDecorationButKeepTextAndClickBounds() {
        val time=mutableLongStateOf(0L); val level=mutableFloatStateOf(0f); var clicks=0
        val sticker=ThemeSticker(anchor="topStart",size=48,
            drawing=ThemeDrawing(layers=listOf(ThemeVectorLayer("M30 30 L70 30 L70 70 L30 70 Z",fill="#FF3300"))),
            travel=ThemeMotion(durationMs=4000,frames=listOf(ThemeKeyframe(0f),ThemeKeyframe(1f,x=100f))),
            audioResponse=ThemeAudioResponse(scale=.5f))
        val body=ThemePackage(name="合成边缘",bubbles=ThemeBubbles(voiceAssistant=ThemeBubble(stickers=listOf(sticker))))
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalChatTheme provides ChatTheme(body,null),
                me.rerere.rikkahub.ui.components.message.LocalThemeMotionClock provides time,
                me.rerere.rikkahub.ui.components.message.LocalThemeAudioLevel provides level) {
                Box(Modifier.width(300.dp).testTag("edge-area")) {
                    OrbisVoiceNoteSurface(false) { Text("正文不移动",Modifier.fillMaxWidth().testTag("edge-text").clickable { clicks++ }) }
                }
            }
        } }
        fun colored(): Pair<Float,Int> {
            val p=compose.onNodeWithTag("edge-area").captureToImage().toPixelMap()
            var count=0; var xsum=0L
            val textTop=compose.onNodeWithTag("edge-text").fetchSemanticsNode().boundsInRoot.top -
                compose.onNodeWithTag("edge-area").fetchSemanticsNode().boundsInRoot.top
            for(y in 0 until p.height) for(x in 0 until p.width) {
                val c=p[x,y]
                if(c.red>.9f && c.green<.3f && c.blue<.15f) {
                    count++; xsum+=x; assertTrue("Sticker stays above prose", y < textTop)
                }
            }
            assertTrue(count>0); return xsum.toFloat()/count to count
        }
        val bounds=compose.onNodeWithTag("edge-text").fetchSemanticsNode().boundsInRoot
        val before=colored()
        compose.runOnIdle { time.longValue=4000L; level.floatValue=1f }
        val after=colored()
        assertTrue(after.first>before.first+100); assertTrue(after.second>before.second)
        assertEquals(bounds,compose.onNodeWithTag("edge-text").fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithTag("edge-text").performClick(); compose.runOnIdle { assertEquals(1,clicks) }
    }
}
