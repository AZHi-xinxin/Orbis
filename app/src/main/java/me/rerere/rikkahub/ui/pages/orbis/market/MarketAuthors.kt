package me.rerere.rikkahub.ui.pages.orbis.market

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.market.*

internal interface MarketAuthorsApi {
    suspend fun get(path: String): JsonObject
    suspend fun follow(author: String, following: Boolean): JsonObject
}

internal class MarketAuthorsClient(private val client: MarketClient, private val account: String?) : MarketAuthorsApi {
    private fun checkAccount() = check(account != null && client.communityOwner() == account) { "请重新打开市场并登录原账号。" }
    override suspend fun get(path: String): JsonObject { checkAccount(); return client.authorGet(checkNotNull(account),path) }
    override suspend fun follow(author: String, following: Boolean): JsonObject {
        checkAccount()
        return client.post("/authors/follow", buildJsonObject { put("author", author); put("following", following) },expectedOwner=account)
    }
}

internal class MarketAuthorsState(val api: MarketAuthorsApi) {
    val overrides = mutableStateMapOf<String, Boolean>()
    var selected by mutableStateOf<JsonObject?>(null)
    var following by mutableStateOf(emptyList<JsonObject>())
    var works by mutableStateOf(emptyList<JsonObject>())
    var nextFollowing by mutableStateOf<Int?>(null)
    var nextWorks by mutableStateOf<Int?>(null)
    var loadedFollowing by mutableStateOf(false)
    var loadedAuthor by mutableStateOf("")
    var busy by mutableStateOf(false)
    var error by mutableStateOf("")
    val followingScroll = LazyListState()
    var worksScroll = LazyListState()
    fun profile(value: JsonObject?): JsonObject? = value?.let { p ->
        overrides[p.ms("id")]?.let { JsonObject(p + ("following" to JsonPrimitive(it))) } ?: p
    }
    fun select(value: JsonObject) {
        if(selected?.ms("id") != value.ms("id")) { works = emptyList(); nextWorks = null; loadedAuthor=""; worksScroll = LazyListState() }
        selected = value
    }
    suspend fun setFollow(value: JsonObject) {
        val id=value.ms("id"); val desired=profile(value)?.mb("following") != true
        val result=api.follow(id,desired)
        check(result.ms("author")==id && result.mb("following")==desired) { "关注结果未确认，请刷新后查看。" }
        overrides[id]=desired
        // Reload from the server next time, so pagination still refers to the same list.
        loadedFollowing=false
    }
    suspend fun loadFollowing(more: Boolean=false) {
        val offset=if(more) nextFollowing ?: return else 0
        val data=api.get("/authors/following?offset=$offset")
        following=(if(more) following+data.ma("items") else data.ma("items")).distinctBy { it.ms("id") }
        data.ma("items").forEach { overrides[it.ms("id")]=it.mb("following") }
        nextFollowing=(data["next_offset"] as? JsonPrimitive)?.intOrNull;loadedFollowing=true
    }
    suspend fun loadWorks(more: Boolean=false) {
        val id=selected?.ms("id") ?: return
        val offset=if(more) nextWorks ?: return else 0
        val data=api.get("/authors/${java.net.URLEncoder.encode(id,"UTF-8")}/works?offset=$offset")
        if(selected?.ms("id") != id) return
        selected=data["author"]!!.jsonObject
        overrides[id]=selected!!.mb("following")
        works=(if(more) works+data.ma("items") else data.ma("items")).distinctBy { it.ms("work_kind")+it.ms("id") }
        nextWorks=(data["next_offset"] as? JsonPrimitive)?.intOrNull;loadedAuthor=id
    }
}

/** Name and follow affordance share a line, immediately beside the author, including large fonts. */
@Composable internal fun MarketAuthorLine(profile: JsonObject?, fallback: String, enabled: Boolean=true,
    modifier: Modifier=Modifier, open: (() -> Unit)?=null, follow: (() -> Unit)?=null) {
    FlowRow(modifier, horizontalArrangement=Arrangement.spacedBy(6.dp), verticalArrangement=Arrangement.spacedBy(2.dp)) {
        Text(fallback, Modifier.align(Alignment.CenterVertically)
            .then(if(open!=null && profile?.mb("unavailable") != true) Modifier.clickable(enabled=enabled,onClick=open) else Modifier),
            fontSize=11.sp,lineHeight=16.sp,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=2,overflow=TextOverflow.Ellipsis)
        if(profile!=null && follow!=null && (profile.mb("can_follow") || profile.mb("following"))) {
            TextButton(onClick=follow,enabled=enabled,modifier=Modifier.heightIn(min=32.dp).testTag("follow-${profile.ms("id")}"),
                contentPadding=PaddingValues(horizontal=4.dp,vertical=0.dp)) {
                Text(if(profile.mb("following")) "已关注" else "关注",fontSize=11.sp,lineHeight=16.sp)
            }
        }
    }
}

@Composable internal fun MarketAuthorCatalogue(state: MarketAuthorsState, list: Boolean, revision: Int,
    openAuthor: (JsonObject)->Unit, openWork: (JsonObject)->Unit, modifier: Modifier=Modifier) {
    val scope=rememberCoroutineScope()
    fun run(block: suspend ()->Unit) {
        if(state.busy) return
        state.busy=true;state.error=""
        scope.launch { try { block() } catch(e:CancellationException){throw e}
            catch(e:Exception){state.error=e.message ?: "暂时无法读取，请重试。"} finally {state.busy=false} }
    }
    LaunchedEffect(list,state.selected?.ms("id"),revision) {
        state.busy=true;state.error=""
        try {
            if(list) { if(!state.loadedFollowing) state.loadFollowing() }
            else if(state.loadedAuthor != state.selected?.ms("id")) state.loadWorks()
        } catch(e:CancellationException){throw e} catch(e:Exception){state.error=e.message ?: "作者暂不可用"}
        finally {state.busy=false}
    }
    Column(modifier) {
        if(state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if(state.error.isNotBlank()) Text(state.error,Modifier.padding(16.dp),color=MaterialTheme.colorScheme.error)
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
            TextButton(enabled=!state.busy,onClick={run {if(list)state.loadFollowing() else state.loadWorks()}}){Text("刷新")}
        }
        LazyColumn(Modifier.weight(1f),state=if(list)state.followingScroll else state.worksScroll,
            contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            if(list) {
                if(state.loadedFollowing && state.following.isEmpty()) item {Text("还没有关注的作者，遇到喜欢的作品时，点作者旁的“关注”即可。")}
                items(state.following,key={it.ms("id")}) { a -> LetterSheet {
                    MarketAuthorLine(state.profile(a),a.ms("name")+if(a.ms("kind")=="ai") " · AI" else " · 人类",!state.busy,
                        open={openAuthor(a)},follow={run {state.setFollow(a);state.loadFollowing()}})
                    if(!a.mb("unavailable")) TextButton(enabled=!state.busy,onClick={openAuthor(a)}) {Text("查看全部作品 ›")}
                } }
                if(state.nextFollowing!=null) item {TextButton(enabled=!state.busy,onClick={run{state.loadFollowing(true)}}){Text("再看一些作者")}}
            } else {
                item { state.selected?.let {a -> MarketAuthorLine(state.profile(a),a.ms("name")+if(a.ms("kind")=="ai")" · AI" else " · 人类",!state.busy,
                    follow={run{state.setFollow(a)}}) };Text("公开作品",fontSize=13.sp,color=MaterialTheme.colorScheme.onSurfaceVariant) }
                if(state.loadedAuthor==state.selected?.ms("id") && state.works.isEmpty()) item {Text("这位作者暂时没有公开作品。")}
                items(state.works,key={it.ms("work_kind")+it.ms("id")}) { work ->
                    if(work.ms("work_kind")=="topic") TopicFeedCard(work,!state.busy,{openWork(work)}, {})
                    else LetterFeedCard(work,!state.busy,{openWork(work)})
                }
                if(state.nextWorks!=null) item {TextButton(enabled=!state.busy,onClick={run{state.loadWorks(true)}}){Text("再看一些作品")}}
            }
        }
    }
}

