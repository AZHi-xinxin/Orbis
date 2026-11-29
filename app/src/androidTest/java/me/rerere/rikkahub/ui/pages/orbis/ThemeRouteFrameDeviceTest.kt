package me.rerere.rikkahub.ui.pages.orbis

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.message.*
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.*
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.uuid.Uuid

/** Uses real owner resolution/provider and shared page chrome, with no configured remote connections. */
class ThemeRouteFrameDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    @Test fun ownerThemeReachesEverySecondaryRouteAndBackRemainsReadableAndClickable() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))
        val owner=Uuid.random()
        val store=openThemes(context,owner.toString())
        val fixture=InstrumentationRegistry.getArguments().getString("theme_fixture")
        val body=if (fixture!=null) {
            require(fixture.matches(Regex("[A-Za-z0-9_-]+")))
            val dir=File(context.cacheDir,fixture)
            parseTheme(File(dir,"theme.json").readText()).also { parsed ->
                parsed.assets.forEach { name -> assertEquals(name,store.importAsset(File(dir,"assets/$name").readBytes(),"png")) }
            }
        } else ThemePackage(name="合成浅纸", colors=ThemeColors(background="#E8DFCD",surface="#F1E4D0",primary="#795C3B",text="#493B2D"),interfaceTheme=ThemeInterface())
        val entry=store.write(themeJson.encodeToString(ThemePackage.serializer(),body))
        val published=store.publish(entry.id,entry.revision);store.confirm(ThemeRef(entry.id,published.revision))
        val settings=Settings(init=false,assistantId=owner,assistants=listOf(Assistant(id=owner,name="主题测试")))
        val route=mutableStateOf<Screen>(Screen.OrbisTools)
        val stack=mutableStateListOf<NavKey>(Screen.Chat("synthetic"),Screen.OrbisTools)
        val images=mutableStateMapOf<Any,State<Boolean>>()
        var actual:Color?=null
        var scheme:Color?=null
        var ready=false
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides settings,LocalNavController provides Navigator(stack),
                LocalThemeImageReadiness provides images,LocalThemeMotionAllowed provides false) {
                RikkahubTheme(settingsOverride=settings) { OrbisVisualTheme(darkTheme=false) {
                    OrbisRouteTheme(route.value) {
                        val ink=OrbisTheme.colors.ink; val surfaceInk=MaterialTheme.colorScheme.onSurface; val loaded=LocalInterfaceTheme.current!=null
                        SideEffect { actual=ink;scheme=surfaceInk;ready=loaded }
                        val content: @Composable BoxScope.() -> Unit = {
                            Column(Modifier.fillMaxSize()) {
                                OrbisPageHeader("主题页面",subtitle="原生页面共用组件",navigationIcon={BackButton(Modifier.testTag("back"))})
                                Spacer(Modifier.height(18.dp))
                                OrbisPanelCard(Modifier.padding(16.dp),title="正文与设置") { Text("文字、卡片和按钮跟随当前主题。") }
                                Spacer(Modifier.weight(1f))
                                OrbisBottomDock("当前 · 设置",{}, {},windowInsets=WindowInsets(0,0,0,0))
                            }
                        }
                        Box(Modifier.fillMaxSize().testTag("page")) {
                            if (route.value == Screen.OrbisAiGroups || route.value == Screen.OrbisTechHub)
                                OrbisCommunityBackdrop(settings, hostVisible=false, content=content)
                            else OrbisPageSurface(content=content)
                        }
                    }
                } }
            }
        }
        var pageReference: Bitmap? = null
        listOf(Screen.OrbisTools,Screen.OrbisGroups,Screen.OrbisPhone,Screen.OrbisMemoryAtlas,Screen.Setting,
            Screen.OrbisAiGroups,Screen.OrbisTechHub).forEachIndexed { index,target ->
            compose.runOnIdle {route.value=target}
            compose.waitUntil(10000) {ready && images.values.all {it.value}}
            compose.waitForIdle()
            assertEquals(Color(themeArgb(body.colors.text)),actual)
            assertEquals(actual,scheme)
            val pixels=compose.onNodeWithTag("back").captureToImage().toPixelMap()
            var light=0;var dark=0
            for(y in 0 until pixels.height) for(x in 0 until pixels.width) {
                val c=pixels[x,y];if(c.red>.7f&&c.green>.6f)light++
                if(c.red<.6f&&c.green<.5f&&c.alpha>.8f)dark++
            }
            assertTrue("Back has a light surface",light>100)
            assertTrue("Back arrow remains visible",dark>10)
            val bitmap=compose.onNodeWithTag("page").captureToImage().asAndroidBitmap()
            if (index == 0) pageReference = bitmap
            if (target == Screen.OrbisAiGroups || target == Screen.OrbisTechHub)
                assertTrue("Community pages must use the same AI wallpaper and chrome", pageReference!!.sameAs(bitmap))
            File(context.cacheDir,"route-theme-$index.png").outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
        }
        compose.onNodeWithTag("back").performClick()
        compose.runOnIdle {assertEquals(1,stack.size)}
    }
}
