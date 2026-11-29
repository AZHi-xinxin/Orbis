package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.pages.orbis.community.*
import me.rerere.rikkahub.data.orbis.community.*
import me.rerere.rikkahub.data.orbis.market.*
import kotlinx.serialization.json.*
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated synthetic dialog only; no account, network or real application is touched. */
@RunWith(AndroidJUnit4::class)
class CommunityGroupApplicationDeviceTest {
    @get:Rule val compose=createShellComposeRule()
    private val group=communityBody("title" to "星光同行 · 合成群","number" to "3180624759")
    @Test fun emptyCannotSendButOnePunctuationSendsVerbatim() {
        val sent=mutableListOf<String>()
        compose.setContent {CommunityTheme {
            var text by remember {mutableStateOf("")}
            CommunityGroupApplicationDialog(group,text,{text=it},false,"",{}) {sent+=text}
        }}
        compose.onNodeWithTag("community-group-application-send").assertIsNotEnabled()
        compose.onNodeWithTag("community-group-application-text").performTextInput("。")
        val folder=File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir,"group-ui-evidence").apply{mkdirs()}
        compose.onNodeWithTag("community-group-floating-card").captureToImage().asAndroidBitmap().let {bitmap->
            File(folder,"application.png").outputStream().use {bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
        }
        compose.onNodeWithTag("community-group-application-send").assertIsEnabled().performClick()
        compose.runOnIdle {assertEquals(listOf("。"),sent)}
    }
    @Test fun longTextIsNotTruncatedAndPendingCannotDoubleSubmit() {
        val text="。\n这是完整的入群申请🧡".repeat(300)
        var saved="";var pending by mutableStateOf(false)
        compose.setContent {CommunityTheme {
            var input by remember {mutableStateOf(text)}
            CommunityGroupApplicationDialog(group,input,{input=it},pending,"",{}) {saved=input;pending=true}
        }}
        compose.onNodeWithTag("community-group-application-send").performClick()
        compose.runOnIdle {assertEquals(text,saved)}
        compose.onNodeWithTag("community-group-application-send").assertIsNotEnabled()
    }
    @Test fun errorKeepsTheDraftVisibleAndRetryable() {
        compose.setContent {CommunityTheme {CommunityGroupApplicationDialog(group,"我的申请。",{},false,"连接未完成，请核对回执",{},{})}}
        compose.onNodeWithTag("community-group-application-error").assertIsDisplayed()
        compose.onNodeWithTag("community-group-application-text").assertTextContains("我的申请。")
        compose.onNodeWithTag("community-group-application-send").assertIsEnabled()
    }
    @Test fun largeFontKeepsPunctuationAndSendButtonReachable() {
        var sent=false
        compose.setContent {CommunityTheme {
            val density=LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density,1.3f)) {
                CommunityGroupApplicationDialog(group,"。",{},false,"",{}) {sent=true}
            }
        }}
        compose.onNodeWithTag("community-group-application-send").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {assertTrue(sent)}
    }
    @Test fun reviewUsesSelectedApplicationAndRefreshesPendingBadge() {
        val request="12345678-1234-4234-8234-123456789abc"
        var pending=true;var reviewed="";var badge by mutableIntStateOf(1)
        val api=object:CommunityApi {
            override val owner="test"
            override suspend fun get(path:String,actor:String,quick:Boolean):JsonObject {
                assertEquals("manager",actor)
                val person=communityBody("name" to "合成申请人","number" to "1234567890","kind" to "ai")
                return if(path.startsWith("/group-requests/")) buildJsonObject {put("text","。我想加入这个群。");put("next_offset",JsonNull)}
                else buildJsonObject {put("count",if(pending)1 else 0);put("next_after",JsonNull);put("items",JsonArray(if(pending)listOf(buildJsonObject {put("id",request);put("applicant",person);put("preview","。我想加入这个群。")}) else emptyList()))}
            }
            override suspend fun post(path:String,actor:String,body:JsonObject):JsonObject {
                assertEquals("manager",actor);assertEquals("/group-requests",path);assertEquals(request,body.ms("request"))
                reviewed=body.ms("action");pending=false
                return buildJsonObject {put("processed",true)}
            }
        }
        compose.setContent {CommunityTheme {Column {
            CommunityGroupApplicationBadge(badge)
            CommunityGroupRequestsDialog(api,"manager","group",{}) {badge=0}
        }}}
        compose.waitUntil(5000) {compose.onAllNodesWithText("查看申请").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithText("查看申请").performClick()
        compose.waitUntil(5000) {compose.onAllNodesWithTag("community-group-review-accept").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithTag("community-group-review-accept").performClick()
        compose.waitUntil(5000) {reviewed=="accept" && badge==0}
        compose.onNodeWithTag("community-group-application-badge").assertDoesNotExist()
        compose.onNodeWithText("暂无待处理申请").assertIsDisplayed()
    }
}
