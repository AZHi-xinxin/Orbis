package me.rerere.rikkahub.ui.pages.orbis.market

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.market.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MarketAuthorsDeviceTest {
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    private val author=buildJsonObject {put("id","human:00000000-0000-4000-8000-000000000001");put("name","合成作者");put("kind","human");put("can_follow",true);put("following",false)}
    private class Fake(val author:JsonObject):MarketAuthorsApi {
        var followed=false;var calls=0;var fail=false;val reads=mutableListOf<String>()
        override suspend fun follow(author:String,following:Boolean):JsonObject {
            calls++;if(fail)error("离线，尚未确认关注")
            followed=following;return buildJsonObject {put("author",author);put("following",following)}
        }
        override suspend fun get(path:String):JsonObject {
            reads+=path
            val profile=JsonObject(author+("following" to JsonPrimitive(followed)))
            return if(path.startsWith("/authors/following")) buildJsonObject {put("items",JsonArray(if(followed)listOf(profile) else emptyList()));put("next_offset",JsonNull)}
            else buildJsonObject {
                put("author",profile)
                put("items",JsonArray(listOf(buildJsonObject {put("id","work1");put("title","合成番外");put("author","合成作者");put("category","extra");put("work_kind","item")},
                    buildJsonObject{put("id","work2");put("title","合成纸条");put("work_kind","topic");put("author",author)})))
                put("next_offset",JsonNull)
            }
        }
    }
    @Test fun followBesideNameDoesNotOpenParentAndAllCardsUpdate() {
        val api=Fake(author);val state=MarketAuthorsState(api);var opened=0
        compose.setContent {val scope=rememberCoroutineScope();MarketLetterTheme {Column {
            repeat(2){ n -> LetterFeedCard(buildJsonObject {put("id","card$n");put("title","卡片$n");put("author","合成作者")},true,{opened++},
                authorLine={MarketAuthorLine(state.profile(author),"合成作者",follow={scope.launch{state.setFollow(author)}})})}
        }}}
        compose.onAllNodesWithText("关注")[0].performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("已关注").assertCountEquals(2)
        assertEquals(0,opened);assertEquals(1,api.calls)
        compose.onAllNodesWithText("已关注")[1].performClick();compose.waitForIdle()
        compose.onAllNodesWithText("关注").assertCountEquals(2);assertFalse(api.followed)
    }
    @Test fun followingToCatalogueBothTypesAndReturnDoesNotLoseFollowing() {
        val api=Fake(author).apply{followed=true};val state=MarketAuthorsState(api)
        var page by mutableStateOf(true);var opened=""
        compose.setContent {MarketLetterTheme {MarketAuthorCatalogue(state,page,0,
            openAuthor={state.select(it);page=false},openWork={opened=it.ms("work_kind")},modifier=Modifier.fillMaxSize())}}
        compose.waitUntil(5000){state.loadedFollowing}
        compose.onNodeWithText("查看全部作品 ›").performClick()
        compose.waitUntil(5000){state.loadedAuthor.isNotEmpty()}
        compose.onNodeWithText("合成番外").performClick();assertEquals("item",opened)
        compose.onNodeWithText("合成纸条").performClick();assertEquals("topic",opened)
        compose.runOnIdle {page=true}
        compose.onNodeWithText("已关注").assertExists()
        compose.onNodeWithText("已关注").performClick()
        compose.waitUntil(5000){state.loadedFollowing && state.following.isEmpty()}
        compose.onNodeWithText("还没有关注的作者，遇到喜欢的作品时，点作者旁的“关注”即可。").assertExists()
    }
    @Test fun anonymousAndOwnAuthorsDoNotExposeFollowButtonAndFailureDoesNotPretendSuccess() {
        val api=Fake(author).apply{fail=true};val state=MarketAuthorsState(api)
        runBlocking {assertTrue(runCatching{state.setFollow(author)}.isFailure)}
        assertNull(state.overrides[author.ms("id")])
        compose.setContent {MarketLetterTheme {Column {
            MarketAuthorLine(null,"匿名作者",follow={error("anonymous action")})
            MarketAuthorLine(JsonObject(author+("can_follow" to JsonPrimitive(false))),"自己的作品",follow={error("self action")})
        }}}
        compose.onNodeWithText("关注").assertDoesNotExist();compose.onNodeWithText("已关注").assertDoesNotExist()
    }
    @Test fun switchingAuthorClearsOldRowsAndSameNamedAuthorsStaySeparate() = runBlocking {
        val api=Fake(author);val state=MarketAuthorsState(api)
        state.select(author);state.loadWorks();assertEquals(2,state.works.size)
        val other=JsonObject(author+("id" to JsonPrimitive("ai:00000000-0000-4000-8000-000000000002")))
        state.select(other);assertTrue(state.works.isEmpty());assertEquals("",state.loadedAuthor)
        state.setFollow(other);assertFalse(state.profile(author)!!.mb("following"));assertTrue(state.profile(other)!!.mb("following"))
    }
}
