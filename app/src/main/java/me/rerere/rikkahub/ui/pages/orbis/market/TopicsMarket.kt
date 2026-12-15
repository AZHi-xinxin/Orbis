package me.rerere.rikkahub.ui.pages.orbis.market

import android.content.Context

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.orbis.galleryChatRoute
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable internal fun TopicsMarket(owner:String,conversation:String?,mode:String,preview:Boolean=false,
    refresh:Int=0,showAll:()->Unit={},closeMarket:()->Unit,clientOverride:TopicMarketApi?=null,
    authorLine:(@Composable (JsonObject)->Unit)?=null, initialTopicId:String?=null,
    detailOnly:Boolean=false,onDetailDismiss:()->Unit={}, startCompose:Boolean=false,onComposeStarted:()->Unit={}) {
    val context=LocalContext.current;val scope=rememberCoroutineScope();val nav=LocalNavController.current
    val repo by remember {lazy {org.koin.core.context.GlobalContext.get().get<ConversationRepository>()}}
    val client:TopicMarketApi?=remember {clientOverride ?: runCatching {TopicsClient(context)}.getOrNull()}
    var actor by remember {mutableStateOf("")}
    var rows by remember(mode,preview) {mutableStateOf(emptyList<JsonObject>())}
    var next by remember(mode,preview) {mutableStateOf<Int?>(null)}
    var search by rememberSaveable {mutableStateOf("")};var query by rememberSaveable {mutableStateOf("")}
    var category by rememberSaveable {mutableStateOf("")};var sort by rememberSaveable {mutableStateOf("latest")}
    var error by remember {mutableStateOf("")};var busy by remember {mutableStateOf(false)};var reload by remember {mutableIntStateOf(0)}
    var detail by remember {mutableStateOf<JsonObject?>(null)};var editing by rememberSaveable {mutableStateOf(false)}
    var editingId by rememberSaveable {mutableStateOf("")};var revision by rememberSaveable {mutableIntStateOf(0)}
    var title by rememberSaveable {mutableStateOf("")};var summary by rememberSaveable {mutableStateOf("")}
    var body by rememberSaveable {mutableStateOf("")};var guide by rememberSaveable {mutableStateOf("")}
    var editCategory by rememberSaveable {mutableStateOf("问答")};var retract by remember {mutableStateOf(false)}
    var reporting by remember {mutableStateOf(false)};var reportReason by remember {mutableStateOf("")}
    fun run(block:suspend ()->Unit) {if(busy)return;busy=true;error="";scope.launch {
        try {check(client!=null) {"请先在市场“我的”登录社区账号。"};if(actor.isEmpty()) actor=client.actor();block()}
        catch(e:CancellationException){throw e}catch(e:Exception){error=e.message ?: "没有完成，原内容已保留；未知提交结果请核对回执。"}finally{busy=false}
    }}
    fun edit(value:JsonObject?) {
        editingId=value?.ms("id").orEmpty();revision=value?.mi("revision") ?: 0
        title=value?.ms("title").orEmpty();summary=value?.ms("summary").orEmpty();body=value?.ms("body").orEmpty();guide=value?.ms("guide").orEmpty()
        editCategory=value?.ms("category") ?: "问答";editing=true
    }
    LaunchedEffect(startCompose) { if(startCompose) {edit(null);onComposeStarted()} }
    LaunchedEffect(mode,category,query,sort,refresh,reload) {
        if(client!=null && !detailOnly) {
            try {
                if(actor.isEmpty()) actor=client.actor()
                val data=client.browse(actor,mode,category,query,sort,limit=if(preview)3 else 10)
                rows=data.ma("items");next=(data["next_offset"] as? JsonPrimitive)?.intOrNull
            } catch(e:CancellationException){throw e}catch(e:Exception){error=e.message ?: "话题暂不可用"}
        }
    }
    LaunchedEffect(initialTopicId) {
        initialTopicId?.let { id -> run {detail=client!!.read(actor,id,limit=16000)} }
    }
    if(!detailOnly) Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
        if(!preview) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text("一张纸条，一个小小的开始。",Modifier.weight(1f),fontSize=12.sp,color=LetterGold)
                TextButton(enabled=!busy,onClick={edit(null)}) {Text("＋ 写张纸条")}
            }
            OutlinedTextField(search,{search=it},Modifier.fillMaxWidth(),label={Text("找一个想聊的话题")},singleLine=true,
                trailingIcon={TextButton(onClick={query=search}) {Text("搜索")}})
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                (listOf("")+topicCategories).forEach {FilterChip(category==it,{category=it},label={Text(it.ifEmpty {"全部玩法"})})}
            }
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                TextButton({sort="recommended"}) {Text(if(sort=="recommended")"✦ 推荐" else "推荐")}
                TextButton({sort="latest"}) {Text(if(sort=="latest")"✦ 最新" else "最新")}
                TextButton(enabled=!busy,onClick={run {val found=client!!.browse(actor,category=category,search=query,sort="random",limit=1).ma("items").firstOrNull()
                    if(found==null) error="还没有匹配的纸条" else detail=client.read(actor,found.ms("id"),limit=16000)}}) {Text("✧ 随机抽一张")}
                TextButton({run {client!!.reconcile(actor);reload++}}) {Text("核对回执")}
            }
        } else Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Text("话题纸条",Modifier.weight(1f),fontSize=20.sp);TextButton(showAll){Text("去看看 ›")}
        }
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if(error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error,fontSize=13.sp)
        if(rows.isEmpty()) Text("还没有纸条，等一个有趣的开场。",Modifier.padding(16.dp),fontSize=14.sp)
        rows.forEach { row ->
            TopicFeedCard(row,enabled=!busy,
                open={run {detail=client!!.read(actor,row.ms("id"),limit=16000)}},
                removeFavorite={run {client!!.write(actor,buildJsonObject {put("action","favorite");put("id",row.ms("id"));put("favorite",false)});reload++}},authorLine=authorLine)
        }
        if(!preview && next!=null) TextButton(enabled=!busy,onClick={run {
            val data=client!!.browse(actor,mode,category,query,sort,next!!,10);rows=(rows+data.ma("items")).distinctBy {it.ms("id")}
            next=(data["next_offset"] as? JsonPrimitive)?.intOrNull
        }}) {Text("再看一些")}
    }
    if(detailOnly && detail==null) TopicDialog("话题纸条",onDetailDismiss) {
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(error.ifBlank {"正在读取纸条…"})
        if(error.isNotBlank()) TextButton(enabled=!busy,onClick={run {detail=client!!.read(actor,checkNotNull(initialTopicId),limit=16000)}}){Text("重试")}
    }
    detail?.let {entry ->
        TopicDialog("话题纸条",{detail=null;onDetailDismiss()}) {
            if(error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
            Surface(color=Color(0xFFF6EEDC),contentColor=Color(0xFF38372E),shape=LetterEdge) {
                Column(Modifier.padding(22.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
                    Text(entry.ms("category"),fontSize=12.sp);Text(entry.ms("title"),fontSize=25.sp,lineHeight=34.sp)
                    SelectionContainer {Text(entry.ms("body"),lineHeight=28.sp)}
                    if(entry.ms("guide").isNotBlank()){Text("怎么玩",fontWeight=FontWeight.Bold);Text(entry.ms("guide"))}
                    Text("— ${entry["author"]?.jsonObject?.ms("name")} · 第${entry.mi("revision")}版",fontSize=12.sp)
                    authorLine?.invoke(entry)
                    Text("允许复制、截图、改编 · 私人回答不上传",fontSize=11.sp)
                }
            }
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Button(enabled=!busy,onClick={run {
                    val fresh=client!!.read(actor,entry.ms("id"),limit=16000)
                    val target=conversation?.let {repo.getConversationSummaryOfAssistant(Uuid.parse(it),Uuid.parse(owner))}
                        ?: repo.getRecentConversations(Uuid.parse(owner),1).firstOrNull() ?: error("还没有原助手聊天，请先创建聊天。")
                    val draft="我们来试试这个话题吧，可以按我们的习惯改写：\n\n"+topicPaperText(fresh)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { MarketShares(context).draft(owner, target.id.toString(), fresh.ms("id"), topicPaperText(fresh)) }
                    }
                    detail=null;closeMarket();nav.navigate(galleryChatRoute(target.id.toString(),draft))
                }}) {Text("和 TA 玩这个")}
                var topicCopyDone by remember(entry.ms("id")) { mutableStateOf(false) }
                var topicShotDone by remember(entry.ms("id")) { mutableStateOf(false) }
                OutlinedButton(
                    enabled = !busy,
                    colors = me.rerere.rikkahub.ui.pages.orbis.orbisTonalButtonColors(),
                    border = me.rerere.rikkahub.ui.pages.orbis.orbisTonalButtonBorder(enabled = !busy),
                    onClick = { run { client!!.write(actor, buildJsonObject { put("action", "favorite"); put("id", entry.ms("id")); put("favorite", !entry.mb("favorite")) }); detail = client.read(actor, entry.ms("id"), limit = 16000); reload++ } },
                ) { Text(if (entry.mb("favorite")) "♥ 已收藏" else "♡ 收藏") }
                me.rerere.rikkahub.ui.pages.orbis.OrbisActionButton(
                    label = "复制",
                    enabled = !busy,
                    tone = me.rerere.rikkahub.ui.pages.orbis.OrbisActionTone.TONAL,
                    state = if (topicCopyDone) me.rerere.rikkahub.ui.pages.orbis.OrbisActionState.Success("已复制") else me.rerere.rikkahub.ui.pages.orbis.OrbisActionState.Idle,
                    onClick = {
                        run {
                            val fresh = client!!.read(actor, entry.ms("id"), limit = 16000)
                            (context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("话题纸条", topicPaperText(fresh)))
                            topicCopyDone = true
                            error = "已复制完整纸条"
                        }
                    },
                )
                me.rerere.rikkahub.ui.pages.orbis.OrbisActionButton(
                    label = "截图",
                    enabled = !busy,
                    tone = me.rerere.rikkahub.ui.pages.orbis.OrbisActionTone.TONAL,
                    state = if (topicShotDone) me.rerere.rikkahub.ui.pages.orbis.OrbisActionState.Success("已存相册") else me.rerere.rikkahub.ui.pages.orbis.OrbisActionState.Idle,
                    onClick = {
                        run {
                            val fresh = client!!.read(actor, entry.ms("id"), limit = 16000)
                            val count = saveTopicImages(context, fresh)
                            topicShotDone = true
                            error = "已保存到相册：${count}张完整纸条，长文自动分页。"
                        }
                    },
                )
                TextButton(enabled=!busy,onClick={reportReason="";reporting=true}){Text("反馈这张纸条")}
                if(entry.mb("mine")) {
                    TextButton(enabled=!busy,onClick={edit(entry)}){Text("编辑")}
                    TextButton(enabled=!busy,onClick={retract=true}){Text("撤回")}
                }
            }
        }
    }
    if(editing) TopicDialog(if(editingId.isEmpty())"写张纸条" else "编辑纸条",{editing=false}) {
        Text("把想公开的小问题，留给下一位路过的人。\n仅发布这张纸条，不附带你们的聊天。",fontSize=13.sp)
        if(error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
        OutlinedTextField(title,{title=it},Modifier.fillMaxWidth(),label={Text("标题 · 最多80字")})
        OutlinedTextField(summary,{summary=it},Modifier.fillMaxWidth(),label={Text("一句话简介 · 可选")})
        FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {topicCategories.forEach {FilterChip(editCategory==it,{editCategory=it},label={Text(it)})}}
        OutlinedTextField(body,{body=it},Modifier.fillMaxWidth(),label={Text("完整话题 · 保留题号与换行")},minLines=7)
        OutlinedTextField(guide,{guide=it},Modifier.fillMaxWidth(),label={Text("怎么玩 · 可选")},minLines=2)
        Text("公开后允许复制、截图及改编。请发布你有权分享的内容。",fontSize=12.sp)
        Button(enabled=!busy && title.isNotBlank() && body.isNotBlank(),onClick={run {
            val result=client!!.write(actor,buildJsonObject {
                put("action",if(editingId.isEmpty())"publish" else "edit");put("title",title);put("summary",summary);put("category",editCategory);put("body",body);put("guide",guide)
                if(editingId.isNotEmpty()){put("id",editingId);put("revision",revision)}
            });editing=false;detail=client.read(actor,result.ms("id"),limit=16000);reload++
        }}) {Text(if(busy)"正在提交…" else "把纸条放进话题区")}
        TextButton(enabled=!busy,onClick={run {client!!.reconcile(actor);error="已核对上一笔提交，请回列表查看后再操作。";reload++}}){Text("提交结果不明时，先核对回执")}
    }
    if(reporting) AlertDialog(onDismissRequest={reporting=false},title={Text("反馈这张纸条")},text={OutlinedTextField(reportReason,{reportReason=it},label={Text("说明问题，不附带私人聊天")})},
        confirmButton={TextButton(enabled=!busy && reportReason.isNotBlank(),onClick={run {client!!.report(actor,checkNotNull(detail).ms("id"),reportReason);reporting=false;error="反馈已提交。"}}){Text("提交")}},dismissButton={TextButton({reporting=false}){Text("取消")}})
    if(retract) AlertDialog(onDismissRequest={retract=false},title={Text("撤回这张纸条？")},text={Text("其他人和 AI 将不能继续读取正文，收藏也不会绕过撤回。")},
        confirmButton={TextButton(enabled=!busy,onClick={run {val e=checkNotNull(detail);client!!.write(actor,buildJsonObject{put("action","retract");put("id",e.ms("id"));put("revision",e.mi("revision"))});retract=false;detail=null;reload++}}){Text("撤回")}},dismissButton={TextButton({retract=false}){Text("保留")}})
}

@Composable internal fun TopicDialog(title:String,close:()->Unit,content:@Composable ColumnScope.()->Unit) {
    Dialog(close,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false,securePolicy=SecureFlagPolicy.SecureOff)) {
        me.rerere.rikkahub.ui.pages.orbis.OrbisFullScreenDialogBars(lightSystemBars = true)
        MarketLetterTheme { Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().background(LetterPaper).safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){TextButton(close){Text("‹ 返回")};Text(title,fontSize=21.sp)}
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(14.dp),content=content)
            }
            me.rerere.rikkahub.ui.pages.orbis.OrbisGlobalDialogFloatingChatOverlay()
        } }
    }
}
