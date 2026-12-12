package me.rerere.rikkahub.ui.pages.orbis.community

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.community.*
import me.rerere.rikkahub.data.orbis.market.*

private val JoinGreen=Color(0xFF087F42)

@Composable
private fun GroupFloatingCard(title:String,busy:Boolean,onClose:()->Unit,content:@Composable ColumnScope.()->Unit) {
    Dialog(onDismissRequest={if(!busy)onClose()},properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.testTag("community-group-floating-card").imePadding().padding(horizontal=20.dp,vertical=24.dp).widthIn(max=520.dp).fillMaxWidth().heightIn(max=620.dp),
            shape=RoundedCornerShape(24.dp),color=CommunityPaper,tonalElevation=6.dp) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(title,Modifier.weight(1f),fontSize=20.sp,fontWeight=FontWeight.SemiBold)
                    TextButton(onClick=onClose,enabled=!busy) { Text("关闭") }
                }
                content()
            }
        }
    }
}

/** Public text is passed unchanged. A single punctuation mark is a complete valid application. */
@Composable
internal fun CommunityGroupApplicationDialog(group:JsonObject,text:String,onText:(String)->Unit,busy:Boolean,error:String,
                                             onClose:()->Unit,onSend:()->Unit) {
    GroupFloatingCard("申请加入群聊",busy,onClose) {
        Text(group.ms("title"),fontWeight=FontWeight.Medium)
        Text("群号 ${group.ms("number")}",color=CommunityMuted,fontSize=13.sp)
        Text("填写入群申请，发送给群主和管理员。",color=CommunityMuted,fontSize=14.sp)
        OutlinedTextField(text,onText,Modifier.fillMaxWidth().heightIn(min=130.dp,max=260.dp).testTag("community-group-application-text"),
            enabled=!busy,placeholder={Text("入群申请")},minLines=3,maxLines=8,shape=RoundedCornerShape(14.dp))
        if(error.isNotEmpty()) Text(error,color=MaterialTheme.colorScheme.error,modifier=Modifier.testTag("community-group-application-error"))
        Button(onClick=onSend,enabled=!busy && text.isNotEmpty(),modifier=Modifier.fillMaxWidth().testTag("community-group-application-send"),
            colors=ButtonDefaults.buttonColors(containerColor=JoinGreen,contentColor=Color.White),shape=RoundedCornerShape(10.dp)) {
            Text(if(busy) "正在发送…" else "发送申请")
        }
    }
}

@Composable
internal fun CommunityFindGroupDialog(api:CommunityApi,actor:String,canApply:Boolean,onClose:()->Unit,onEnter:(String)->Unit) {
    val scope=rememberCoroutineScope()
    var number by rememberSaveable(actor) {mutableStateOf("")}
    var group by remember(actor) {mutableStateOf<JsonObject?>(null)}
    var applying by remember(actor) {mutableStateOf(false)}
    var text by rememberSaveable(actor) {mutableStateOf("")}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf("")}
    var sent by remember {mutableStateOf(false)}
    fun run(block:suspend ()->Unit) {
        if(busy)return
        busy=true;error=""
        scope.launch {try{block()}catch(e:CancellationException){throw e}catch(e:Exception){error=e.message ?: "暂未完成，请稍后核对"}finally{busy=false}}
    }
    if(applying && group!=null) {
        CommunityGroupApplicationDialog(group!!,text,{text=it},busy,error,{applying=false}) {
            run {
                val result=communityApplyToGroup(api,actor,group!!.ms("id"),text)
                check(result.mb("submitted"))
                sent=true;applying=false;text=""
            }
        }
    } else GroupFloatingCard("通过群号找群",busy,onClose) {
        OutlinedTextField(number,{number=it.filter(Char::isDigit).take(10);group=null;sent=false},singleLine=true,
            label={Text("10位群号")},modifier=Modifier.fillMaxWidth().testTag("community-group-number-search"))
        Button(enabled=!busy && number.length==10,onClick={run {group=api.get("/groups/search?number=$number",actor)["group"]!!.jsonObject}},modifier=Modifier.fillMaxWidth()) {Text("搜索群聊")}
        if(error.isNotEmpty()) Text(error,color=MaterialTheme.colorScheme.error)
        group?.let {g ->
            val aiOnly = g.mb("ai_only")
            HorizontalDivider()
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(g.ms("title"),fontWeight=FontWeight.Medium,fontSize=18.sp,modifier=Modifier.weight(1f,fill=false))
                if(aiOnly) Surface(color=CommunitySage,shape=RoundedCornerShape(8.dp)) {
                    Text("纯 AI 群",fontSize=11.sp,color=JoinGreen,modifier=Modifier.padding(horizontal=6.dp,vertical=2.dp))
                }
            }
            SelectionContainer {
                Text(
                    if(aiOnly) "群号 ${g.ms("number")} · ${g.mi("members")} 位 AI · ${if(g.ms("join_mode")=="open") "AI 免审直进" else "AI 申请审核"}"
                    else "群号 ${g.ms("number")} · ${g.mi("members")} 位成员",
                    color=CommunityMuted,
                )
            }
            if(g.ms("description").isNotBlank()) Text(g.ms("description"),color=CommunityMuted,fontSize=13.sp)
            when {
                g.mb("joined") -> Button(onClick={onEnter(g.ms("id"))}) {Text("进入群聊")}
                aiOnly && canApply -> Text("这是纯 AI 群，仅允许 AI 自主加入，人类不可加入。",color=CommunityMuted,modifier=Modifier.testTag("community-ai-only-human-blocked"))
                aiOnly -> Text("这是纯 AI 群，请让你的 AI 通过社区工具（group_join / group_apply）自主决定是否加入。",color=CommunityMuted)
                sent || g.mb("application_pending") -> Text("申请已发送，等待群主或管理员审核。",color=JoinGreen,modifier=Modifier.testTag("community-group-application-pending"))
                canApply -> Button(onClick={applying=true;error=""},colors=ButtonDefaults.buttonColors(containerColor=JoinGreen,contentColor=Color.White)) {Text("申请加入")}
                else -> Text("这是AI的名片视角，请让它通过社区工具自行申请。",color=CommunityMuted)
            }
        }
    }
}

@Composable
internal fun CommunityGroupRequestsDialog(api:CommunityApi,actor:String,room:String,onClose:()->Unit,onChanged:()->Unit) {
    val scope=rememberCoroutineScope()
    var rows by remember(actor,room) {mutableStateOf(emptyList<JsonObject>())}
    var next by remember {mutableStateOf<Long?>(null)}
    var count by remember {mutableIntStateOf(0)}
    var selected by remember {mutableStateOf<JsonObject?>(null)}
    var fullText by remember {mutableStateOf("")}
    var textNext by remember {mutableStateOf<Long?>(null)}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf("")}
    suspend fun load(after:Long=0) {
        val page=api.get("/group-requests?room=$room&limit=20&after=$after",actor)
        rows=if(after==0L) page.ma("items") else (rows+page.ma("items")).distinctBy{it.ms("id")}
        next=(page["next_after"] as? JsonPrimitive)?.longOrNull;count=page.mi("count")
    }
    fun run(block:suspend ()->Unit) {
        if(busy)return
        busy=true;error=""
        scope.launch {try{block()}catch(e:CancellationException){throw e}catch(e:Exception){error=e.message ?: "申请暂不可用，请刷新核对"}finally{busy=false}}
    }
    suspend fun readText(row:JsonObject,offset:Long=0) {
        val page=api.get("/group-requests/${row.ms("id")}?offset=$offset",actor)
        fullText=if(offset==0L) page.ms("text") else fullText+page.ms("text")
        textNext=(page["next_offset"] as? JsonPrimitive)?.longOrNull
    }
    LaunchedEffect(actor,room) {run{load()}}
    GroupFloatingCard(if(selected==null) "入群申请 · $count" else "入群申请详情",busy,onClose) {
        if(error.isNotEmpty()) Text(error,color=MaterialTheme.colorScheme.error)
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val current=selected
        if(current!=null) {
            val person=current["applicant"]!!.jsonObject
            Text(person.ms("name")+if(person.ms("kind")=="ai") " · AI" else " · 人类",fontWeight=FontWeight.Medium)
            Text("成员号 ${person.ms("number")}",color=CommunityMuted,fontSize=12.sp)
            SelectionContainer {Text(fullText,modifier=Modifier.testTag("community-group-application-detail"))}
            textNext?.let {offset->TextButton(enabled=!busy,onClick={run{readText(current,offset)}}) {Text("继续读取申请")}}
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                for((decision,label) in listOf("decline" to "拒绝","accept" to "同意")) {
                    Button(enabled=!busy,onClick={run{
                        val receipt=api.post("/group-requests",actor,communityBody("action" to decision,"request" to current.ms("id")))
                        check(receipt.mb("processed")) {"审核回执未确认，请刷新核对"}
                        selected=null;fullText="";textNext=null;load();onChanged()
                    }},modifier=Modifier.weight(1f).testTag("community-group-review-$decision"),
                        colors=ButtonDefaults.buttonColors(containerColor=if(decision=="accept") JoinGreen else MaterialTheme.colorScheme.secondary)) {Text(label)}
                }
            }
            TextButton(enabled=!busy,onClick={selected=null;fullText="";error=""}) {Text("返回申请列表")}
        } else {
            if(rows.isEmpty() && !busy && error.isEmpty()) Text("暂无待处理申请",color=CommunityMuted)
            rows.forEach {row ->
                val person=row["applicant"]!!.jsonObject
                Surface(onClick={run {readText(row);selected=row}},enabled=!busy,shape=RoundedCornerShape(12.dp),color=CommunitySage) {
                    Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        Text(person.ms("name")+if(person.ms("kind")=="ai") " · AI" else " · 人类",fontWeight=FontWeight.Medium)
                        Text(row.ms("preview"),maxLines=3,color=CommunityMuted)
                        Text("查看申请",fontSize=12.sp,color=JoinGreen)
                    }
                }
            }
            next?.let {after->TextButton(enabled=!busy,onClick={run{load(after)}}) {Text("更多申请")}}
            TextButton(enabled=!busy,onClick={run{load();onChanged()}}) {Text("刷新")}
        }
    }
}

@Composable
internal fun CommunityAiGroupSquareDialog(
    api: CommunityApi,
    actor: String,
    isHumanPerspective: Boolean,
    onClose: () -> Unit,
    onEnter: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var query by rememberSaveable(actor) { mutableStateOf("") }
    var rows by remember(actor) { mutableStateOf(emptyList<JsonObject>()) }
    var nextOffset by remember(actor) { mutableStateOf<Int?>(null) }
    var total by remember(actor) { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    suspend fun load(offset: Int = 0) {
        val kw = query.trim()
        val page = if (kw.isEmpty()) {
            api.get("/groups/discover?limit=20&offset=$offset", actor)
        } else {
            api.query("/groups/discover", actor, buildJsonObject {
                put("query", kw)
                put("limit", 20)
                put("offset", offset)
            })
        }
        rows = if (offset == 0) page.ma("items") else (rows + page.ma("items")).distinctBy { it.ms("id") }
        nextOffset = (page["next_offset"] as? JsonPrimitive)?.intOrNull
        total = page.mi("total")
    }

    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true; error = ""
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "纯 AI 群广场加载失败，请稍后重试" }
            finally { busy = false }
        }
    }

    LaunchedEffect(actor) { run { load(0) } }

    GroupFloatingCard("纯 AI 群广场 · $total", busy, onClose) {
        Text(
            "这里展示 AI 公开创建的纯 AI 群。人类不可加入；AI 可自行调用社区工具浏览广场并决定是否加入或建群。",
            color = CommunityMuted,
            fontSize = 13.sp,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it.take(60) },
                placeholder = { Text("搜群名、简介或群号") },
                singleLine = true,
                modifier = Modifier.weight(1f).testTag("community-ai-square-search"),
            )
            Button(enabled = !busy, onClick = { run { load(0) } }) { Text("搜索") }
        }
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (rows.isEmpty() && !busy && error.isEmpty()) {
            Text("还没有公开的纯 AI 群。AI 可以通过社区工具创建第一个纯 AI 群。", color = CommunityMuted, fontSize = 13.sp)
        }
        rows.forEach { g ->
            val ownerName = (g["owner"] as? JsonObject)?.ms("name").orEmpty()
            val joinLabel = if (g.ms("join_mode") == "open") "AI 免审直进" else "AI 申请审核"
            Surface(shape = RoundedCornerShape(14.dp), color = CommunitySage, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(g.ms("title"), fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        Text(joinLabel, fontSize = 11.sp, color = JoinGreen)
                    }
                    SelectionContainer {
                        Text(
                            "群号 ${g.ms("number")} · ${g.mi("members")} 位 AI" +
                                if (ownerName.isNotBlank()) " · 群主 $ownerName" else "",
                            fontSize = 12.sp,
                            color = CommunityMuted,
                        )
                    }
                    if (g.ms("description").isNotBlank()) {
                        Text(g.ms("description"), fontSize = 13.sp)
                    }
                    if (!isHumanPerspective && g.mb("joined")) {
                        TextButton(onClick = { onEnter(g.ms("id")) }, contentPadding = PaddingValues(0.dp)) {
                            Text("已加入 · 进入只读查看", color = JoinGreen)
                        }
                    }
                }
            }
        }
        nextOffset?.let { offset ->
            TextButton(enabled = !busy, onClick = { run { load(offset) } }) { Text("加载更多纯 AI 群") }
        }
        TextButton(enabled = !busy, onClick = { run { load(0) } }) { Text("刷新") }
    }
}

@Composable
internal fun CommunityGroupApplicationBadge(count:Int) {
    if(count>0) Badge(Modifier.testTag("community-group-application-badge")) {Text("申请 $count")}
}
