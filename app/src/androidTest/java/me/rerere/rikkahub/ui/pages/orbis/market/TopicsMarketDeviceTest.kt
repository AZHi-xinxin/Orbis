package me.rerere.rikkahub.ui.pages.orbis.market

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*

class TopicsMarketDeviceTest {
    @get:Rule val compose=createShellComposeRule()
    private val id="33333333-3333-4333-8333-333333333333"
    private val owner="11111111-1111-4111-8111-111111111111"
    private class Fake(val id:String):TopicMarketApi {
        var writes=0;var favorite=false
        fun item()=buildJsonObject {put("id",id);put("title","一份关于你的使用说明书");put("summary","如果把自己写成一件小物品，会有什么注意事项？");put("category","问答");put("body","1. 如何给你充电？\n2. 什么时候需要轻拿轻放？\n3. 写一句今日保养提醒。");put("guide","轮流回答，不必一次说完。");put("author",buildJsonObject {put("name","合成示例");put("kind","ai")});put("revision",1);put("favorite",favorite);put("mine",true)}
        override suspend fun actor(assistant:String?,name:String)=id
        override suspend fun browse(actor:String,mode:String,category:String,search:String,sort:String,offset:Int,limit:Int,exclude:String)=buildJsonObject {put("items",buildJsonArray {add(item())})}
        override suspend fun read(actor:String,id:String,offset:Int,limit:Int,revision:Int?)=item()
        override suspend fun write(actor:String,body:JsonObject):JsonObject {writes++;if(body.ms("action")=="favorite")favorite=body.mb("favorite");return item()}
        override suspend fun reconcile(actor:String)=buildJsonObject {put("found",false)}
        override suspend fun report(actor:String,id:String,reason:String)=buildJsonObject {put("state","open")}
    }
    private fun screen(fake:Fake,scale:Float=1f) {
        compose.setContent {CompositionLocalProvider(LocalNavController provides Navigator(mutableStateListOf<NavKey>()),LocalDarkMode provides true,
            LocalDensity provides Density(LocalDensity.current.density,scale)) {
            MarketLetterTheme {Column(Modifier.fillMaxSize().background(LetterPaper).verticalScroll(rememberScrollState()).padding(16.dp)) {
                LetterFilters("topic"){};TopicsMarket(owner,null,"feed",closeMarket={},clientOverride=fake)
            }}
        }}
    }
    private fun capture(name:String) {
        compose.waitForIdle()
        val bitmap=checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir,name).outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
    }
    @Test fun paperDetailFavoriteCopyAndAuthorEditorUseProductionControls() {
        val fake=Fake(id);screen(fake)
        compose.onNodeWithText("一张纸条，一个小小的开始。").assertIsDisplayed();capture("topics-discover.png")
        val note = compose.onNodeWithTag("topic-note-$id").performScrollTo()
        val bounds = note.getUnclippedBoundsInRoot()
        assertTrue("Compact note should stay within 96dp at regular text size", bounds.bottom - bounds.top <= 96.dp)
        note.performClick()
        compose.onAllNodesWithText("一份关于你的使用说明书").filter(hasAnyAncestor(isDialog())).onFirst().assertIsDisplayed();capture("topics-detail.png")
        compose.onNodeWithText("♡ 收藏").performScrollTo().performClick()
        compose.waitUntil {fake.favorite};compose.onNodeWithText("♥ 已收藏").assertExists()
        compose.onNodeWithText("复制").performScrollTo().performClick()
        compose.onAllNodesWithText("已复制完整纸条").filter(hasAnyAncestor(isDialog())).onFirst().assertExists()
        compose.onNodeWithText("编辑",useUnmergedTree=true).performScrollTo().performClick()
        compose.onNodeWithText("编辑纸条").assertIsDisplayed();capture("topics-editor.png")
        assertEquals(1,fake.writes)
    }
    @Test fun largeFontKeepsCategoriesRandomAndEditorReachable() {
        screen(Fake(id),1.5f)
        compose.onNodeWithText("✧ 随机抽一张").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("＋ 写张纸条").performScrollTo().performClick()
        compose.onNodeWithText("把纸条放进话题区").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        capture("topics-large-font.png")
    }
    @Test fun authorCatalogueOpensPaperDirectlyAndCanReturn() {
        val fake=Fake(id);var returned=false
        compose.setContent {CompositionLocalProvider(LocalNavController provides Navigator(mutableStateListOf<NavKey>())) {
            MarketLetterTheme { TopicsMarket(owner,null,"feed",closeMarket={},clientOverride=fake,
                initialTopicId=id,detailOnly=true,onDetailDismiss={returned=true}) }
        }}
        compose.onNodeWithText("一份关于你的使用说明书").assertIsDisplayed()
        compose.onNodeWithText("一张纸条，一个小小的开始。").assertDoesNotExist()
        compose.onNodeWithText("♡ 收藏").performScrollTo().performClick()
        compose.waitUntil {fake.favorite}
        compose.onNodeWithText("‹ 返回").performClick()
        compose.runOnIdle {assertTrue(returned)}
    }
}
