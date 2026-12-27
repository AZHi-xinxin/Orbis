package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveStore

import android.annotation.SuppressLint
import android.webkit.*
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.OrbisEventBinding
import me.rerere.rikkahub.data.orbis.OrbisIncomingEvent
import me.rerere.rikkahub.data.repository.ConversationRepository
import androidx.lifecycle.LifecycleEventObserver
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.data.orbis.tabletop.*
import me.rerere.rikkahub.service.ChatService
import org.koin.compose.koinInject

private const val TABLETOP_ORIGIN="https://appassets.androidplatform.net"
private fun tabletopMain(url:String?)=url?.substringBefore('#') in setOf("$TABLETOP_ORIGIN/index.html","$TABLETOP_ORIGIN/undercover.html","$TABLETOP_ORIGIN/werewolf.html","$TABLETOP_ORIGIN/drawguess.html","$TABLETOP_ORIGIN/heartprison.html","$TABLETOP_ORIGIN/uno.html","$TABLETOP_ORIGIN/mahjong.html","$TABLETOP_ORIGIN/doudizhu.html","$TABLETOP_ORIGIN/leaderboard.html","$TABLETOP_ORIGIN/game-records.html")

internal data class TabletopInviteCreateSpec(
    val mode: String,
    val capacity: Int? = null,
    val variant: String? = null,
    val aiOnlyConnect: Boolean = false,
    val observing: Boolean = false,
    val twoPlayerReady: Boolean = false,
) {
    fun toRoomBody(requestId: String): JsonObject = buildJsonObject {
        put("mode", mode)
        capacity?.let { put("capacity", it) }
        variant?.let { put("variant", it) }
        put("request_id", requestId)
    }
}

/**
 * Resolves the default auto-create room specification when a human taps an in-chat Tabletop
 * invite card without a pre-existing room_id.
 */
internal fun tabletopInviteCreateSpec(gameKind: String): TabletopInviteCreateSpec? = when (gameKind) {
    "uno" -> TabletopInviteCreateSpec(mode = "mixed", capacity = 2, aiOnlyConnect = false, observing = false, twoPlayerReady = true)
    "mahjong" -> TabletopInviteCreateSpec(mode = "mixed", capacity = 4, aiOnlyConnect = false, observing = false, twoPlayerReady = false)
    "doudizhu" -> TabletopInviteCreateSpec(mode = "ai_only", capacity = 3, aiOnlyConnect = true, observing = false, twoPlayerReady = false)
    "drawguess" -> TabletopInviteCreateSpec(mode = "mixed", variant = "chain", aiOnlyConnect = false, observing = false, twoPlayerReady = false)
    "undercover" -> TabletopInviteCreateSpec(mode = "mixed", capacity = 6, aiOnlyConnect = false, observing = false, twoPlayerReady = false)
    "werewolf" -> TabletopInviteCreateSpec(mode = "mixed", aiOnlyConnect = false, observing = false, twoPlayerReady = false)
    "heartprison" -> TabletopInviteCreateSpec(mode = "ai_only", aiOnlyConnect = false, observing = false, twoPlayerReady = false)
    else -> null
}

internal suspend fun handleTabletopArchiveBridgeAction(
    action: String,
    args: JsonObject,
    context: android.content.Context,
    host: TabletopConversationHost,
    chat: ChatService,
    repo: ConversationRepository,
    assistantId: String,
): JsonObject = withContext(Dispatchers.IO) {
    when (action) {
        "game_records" -> if (args.ms("id").isBlank()) {
            gameArchiveList(context, assistantId, repo, chat.orbisEvents.inbox.state.value)
        } else {
            TabletopArchiveStore(context).query(assistantId, args.ms("id"), args["offset"]?.jsonPrimitive?.intOrNull ?: 0, humanView = true)
        }
        "recover_game_archive" -> host.recoverPendingArchive(chat, repo, assistantId, args.ms("room"))
        "abandon_game_archive" -> host.abandonPendingArchive(assistantId, args.ms("room"))
        else -> error("不支持的对局记录操作")
    }
}

@Composable
internal fun OrbisTabletopPage(
    assistantId:String,
    originConversationId:String?=null,
    gameKind:String="tabletop",
    roomId:String?=null,
    autoJoinInvite:Boolean=false,
    inviteLaunchToken:Long=0L,
    useDialog: Boolean = true,
    floatingMode: Boolean = false,
    hostVisible: Boolean = true,
    workspaceSessionId: String? = null,
    close:()->Unit,
) {
    if(gameKind=="boardgames") { OrbisBoardgamesPage(assistantId,originConversationId,close);return }
    val workspace = LocalOrbisWorkspace.current
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val settings=koinInject<SettingsStore>();val chat=koinInject<ChatService>()
    val repo=koinInject<ConversationRepository>()
    val host=remember { TabletopConversationHost.get(context) }
    var preferredChat by remember(assistantId) { mutableStateOf(originConversationId) }
    val lifecycle=LocalLifecycleOwner.current
    val created=remember(assistantId,gameKind) { runCatching { TabletopClient(context,assistantId,gameKind) } }
    val api=created.getOrNull()
    var preparation by remember { mutableStateOf(false) }
    var dressingPerson by remember { mutableStateOf<String?>(null) }
    var quickChatRequest by remember { mutableIntStateOf(0) }
    var quickChatOpen by remember { mutableStateOf(false) }
    val companion by host.state(assistantId).collectAsState()
    val running=companion.enabled
    var localState by remember { mutableStateOf(created.exceptionOrNull()?.message) }
    val state=localState ?: companion.message
    var pendingAutoEnter by remember(assistantId, gameKind) {
        mutableStateOf(
            if (autoJoinInvite || !roomId.isNullOrBlank()) {
                Pair(roomId?.takeIf { it.matches(Regex("[a-f0-9]{32}")) }, inviteLaunchToken.takeIf { it > 0L } ?: 1L)
            } else null
        )
    }
    var autoEnterSignal by remember(assistantId, gameKind) { mutableStateOf(0L) }
    LaunchedEffect(inviteLaunchToken, roomId, autoJoinInvite) {
        if ((autoJoinInvite || !roomId.isNullOrBlank()) && inviteLaunchToken > 0L) {
            pendingAutoEnter = Pair(roomId?.takeIf { it.matches(Regex("[a-f0-9]{32}")) }, inviteLaunchToken)
            autoEnterSignal = inviteLaunchToken
        }
    }
    suspend fun connectAssistant() {
        if(api==null || api.room.isBlank())return
        val saved=host.current(assistantId)?.takeIf { it.room==api.room }?.conversationId ?: host.saved(assistantId,api.room)
        val target= orderedTabletopConversationCandidates(saved,preferredChat).firstNotNullOfOrNull { id ->
            repo.getConversationById(Uuid.parse(id))?.takeIf { it.assistantId.toString()==assistantId }
        } ?: repo.getConversationsOfAssistantPage(Uuid.parse(assistantId),0,1).items.firstOrNull()
        if(target==null) { localState="先和这位助手聊一句，再回圆桌一起玩。";return }
        preferredChat=target.id.toString()
        host.bind(api,target.id.toString(),target.title.ifBlank { "未命名聊天" })
        host.setVisible(assistantId,true)
        val name=settings.settingsFlow.value.assistants.firstOrNull { it.id.toString()==assistantId }?.name ?: "你的 AI"
        localState=null
        host.report(assistantId,"本局同伴：$name · 已固定在带入本局的聊天窗口，切去其他窗口聊天不会切走本局。")
        host.listen(assistantId,chat)
    }
    DisposableEffect(workspace, workspaceSessionId, assistantId) {
        if (workspace != null && workspaceSessionId != null) {
            workspace.registerConversationHook(workspaceSessionId) { chosenId, _ ->
                // Only update preferredChat before entering a room; once seated, opening another
                // floating chat window must not rebind this game away from its pinned window.
                if (api == null || api.room.isBlank()) {
                    preferredChat = chosenId
                }
            }
        }
        onDispose {
            if (workspace != null && workspaceSessionId != null) {
                workspace.unregisterConversationHook(workspaceSessionId)
            }
        }
    }
    LaunchedEffect(hostVisible, assistantId) {
        host.setVisible(assistantId, hostVisible)
    }
    DisposableEffect(lifecycle,assistantId) {
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_RESUME)host.setVisible(assistantId,hostVisible)
            if(event==Lifecycle.Event.ON_PAUSE)host.setVisible(assistantId,false)
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer);host.setVisible(assistantId,false) }
    }
    var picker by remember { mutableStateOf<CompletableDeferred<Uri?>?>(null) }
    var exporter by remember { mutableStateOf<CompletableDeferred<Uri?>?>(null) }
    val pick=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picker?.complete(it);picker=null }
    val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { exporter?.complete(it);exporter=null }
    DisposableEffect(Unit) { onDispose { picker?.cancel();exporter?.cancel() } }
    val tabletopBody: @Composable () -> Unit = {
        if (useDialog) TabletopEdgeToEdgeBars()
        OrbisInterfaceTheme {
            Surface(Modifier.fillMaxSize(), color=androidx.compose.ui.graphics.Color(when(gameKind) {
                "drawguess" -> 0xFF241D2D; "heartprison" -> 0xFF091222
                "undercover" -> 0xFF181725; "werewolf" -> 0xFF20352C; else -> 0xFF1B2521
            })) {
                Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().then(if (!floatingMode) Modifier.imePadding() else Modifier)) {
                    if(api==null && gameKind!="game-records") Surface(color=OrbisTheme.colors.page, contentColor=OrbisTheme.colors.ink) {
                        Column(Modifier.fillMaxSize().then(if (!floatingMode) Modifier.safeDrawingPadding() else Modifier).verticalScroll(rememberScrollState()).padding(20.dp),
                            verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            TextButton(onClick=close) { Text("‹ 返回") }
                            Text("请先在社区完成登录和当前 AI 绑定。已有 Orbis 账号可直接登录，无需再申请邀请码。")
                            OrbisInvitationGuide()
                        }
                    }
                    else TabletopWeb(
                        gameKind = gameKind,
                        hostStatus = buildJsonObject { put("running",running);put("state",state) },
                        audioBlocked = !hostVisible || quickChatOpen || preparation || dressingPerson!=null,
                        floatingMode = floatingMode,
                        enableBackHandler = hostVisible && !floatingMode,
                        autoEnterSignal = autoEnterSignal,
                    ) { action,args ->
                        when(action) {
                            "consume_auto_enter"->{
                                val req = pendingAutoEnter
                                if (req == null || api == null) {
                                    buildJsonObject { put("handled", false) }
                                } else {
                                    pendingAutoEnter = null
                                    val requestedRoomId = req.first
                                    api.identities()
                                    val aiId = api.ai!!.ms("id")
                                    val mine = runCatching { api.publicApi("my_room") }.getOrElse { buildJsonObject {} }
                                    val existingRoom = mine.ms("room")
                                    val existingAi = mine.ms("ai")
                                    val awaitingJoin = mine["join_required"]?.jsonPrimitive?.booleanOrNull == true
                                    when {
                                        !requestedRoomId.isNullOrBlank() -> {
                                            if (existingRoom.isNotBlank() && existingRoom != requestedRoomId) {
                                                buildJsonObject {
                                                    put("handled", false)
                                                    put("message", "你当前还在另一张桌子上，请先返回原桌或离席后再进新房。")
                                                }
                                            } else {
                                                val connected = api.connect(requestedRoomId)
                                                connectAssistant()
                                                buildJsonObject {
                                                    put("handled", true)
                                                    put("room", api.room)
                                                    put("joined", true)
                                                    put("observing", false)
                                                    connected["players"]?.let { put("players", it) }
                                                    put("message", "已为你和搭档直接入席！")
                                                }
                                            }
                                        }
                                        existingRoom.isNotBlank() -> {
                                            if (awaitingJoin || existingAi == aiId) {
                                                val connected = api.connect(existingRoom, reconnect = !awaitingJoin)
                                                connectAssistant()
                                                buildJsonObject {
                                                    put("handled", true)
                                                    put("room", api.room)
                                                    put("joined", true)
                                                    put("observing", connected["watching"]?.jsonPrimitive?.booleanOrNull == true)
                                                    put("resumed", true)
                                                    connected["players"]?.let { put("players", it) }
                                                    put("message", "你们刚才那桌还在，已直接带你回座！")
                                                }
                                            } else {
                                                buildJsonObject {
                                                    put("handled", false)
                                                    put("message", "你当前正和另一位 AI 在桌游房里，先回原桌或离席后再和当前搭档开新桌。")
                                                }
                                            }
                                        }
                                        else -> {
                                            val spec = tabletopInviteCreateSpec(gameKind)
                                            if (spec == null) {
                                                buildJsonObject {
                                                    put("handled", false)
                                                    put("message", "挑一本喜欢的剧本点「与搭档开一桌」就能立刻入席。")
                                                }
                                            } else {
                                                val createdRoom = api.publicApi("room", spec.toRoomBody(java.util.UUID.randomUUID().toString()))
                                                val newRoomId = createdRoom.ms("room").ifBlank { createdRoom.ms("id") }
                                                check(newRoomId.matches(Regex("[a-f0-9]{32}"))) { "房间创建回执无效，请在大厅手动开桌。" }
                                                val connected = api.connect(newRoomId, aiOnly = spec.aiOnlyConnect)
                                                connectAssistant()
                                                val msg = if (spec.twoPlayerReady) {
                                                    "已开好双人桌并和搭档一起入座，点「准备好了」马上发牌！"
                                                } else {
                                                    "已开好新桌并先帮你和搭档占好席位，等其他伙伴补齐即开局！"
                                                }
                                                buildJsonObject {
                                                    put("handled", true)
                                                    put("room", api.room)
                                                    put("joined", true)
                                                    put("observing", spec.observing)
                                                    put("auto_created", true)
                                                    connected["players"]?.let { put("players", it) }
                                                    put("message", msg)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            "host_status"->buildJsonObject { put("running",running);put("state",state) }
                            "quick_chat"->{
                                if (!useDialog && workspace != null) {
                                    workspace.openChatPicker(assistantId)
                                } else {
                                    quickChatRequest++
                                }
                                buildJsonObject { put("opened",true) }
                            }
                            "wardrobe_read"->checkNotNull(api) { "请先登录社区账号。" }.wardrobe(args.ms("person"))
                            "wardrobe_save"->checkNotNull(api) { "请先登录社区账号。" }.wardrobe(args.ms("person"),args["body"]!!.jsonObject)
                            "wardrobe_editor"->{
                                require(args.ms("person") in setOf("human","ai"));checkNotNull(api) { "请先登录社区账号。" }.identities()
                                dressingPerson=args.ms("person");buildJsonObject {put("opened",true)}
                            }
                            "prepare"->{val client=checkNotNull(api) { "请先登录社区账号。" };check(client.room.isNotBlank()) { "请先入席" };preparation=true;buildJsonObject { put("opened",true) }}
                            "toggle_ai"->{
                                val client=checkNotNull(api) { "请先登录社区账号。" }
                                check(client.room.isNotBlank()) { "请先和你的 AI 入席。" }
                                if(!running && host.current(assistantId)==null)connectAssistant()
                                check(host.current(assistantId)!=null) { "先和这位助手聊一句，再来一起玩。" }
                                host.setAutomatic(assistantId,!running);host.listen(assistantId,chat)
                                buildJsonObject { put("running",host.state(assistantId).value.enabled) }
                            }
                            "reconcile"->{
                                val client=checkNotNull(api) { "请先登录社区账号。" }
                                val human=client.reconcile(false)
                                host.confirmHumanLeave(client,human)
                                val ai=if(client.room.isNotBlank())client.reconcile(true) else buildJsonObject {}
                                host.report(assistantId,if(client.room.isBlank())"双方已离席，监听已停止。" else "回执已核对，本局监听继续。")
                                buildJsonObject { put("human",human);put("ai",ai) }
                            }
                            "close"->{host.setVisible(assistantId,false);close();buildJsonObject { put("closed",true) }}
                            "resume"->{val client=checkNotNull(api) { "请先登录社区账号。" };client.resume().also { if(client.room.isBlank()){if(host.currentGameKind(assistantId)==gameKind)host.clear(assistantId)} else connectAssistant() }}
                            "restore_connection"->{
                                val client=checkNotNull(api) { "请先登录社区账号。" }
                                val result=client.resume()
                                check(client.room.isNotBlank()) { "原席位未找到，请在大厅确认当前对局。" }
                                connectAssistant()
                                val personal=client.game("script_status",asAi=true)
                                check(personal.ms("id")==client.room && host.current(assistantId)?.room==client.room) { "助手连接尚未恢复，请重试。" }
                                if(gameKind in SCOPED_TABLE_GAMES)check(host.tools(assistantId,false).any { it.name=="${gameKind}_status" }) { "游戏工具尚未恢复，请重试。" }
                                JsonObject(result+mapOf("assistant_verified" to JsonPrimitive(true)))
                            }
                            "watch"->checkNotNull(api) { "请先登录社区账号。" }.connect(args.ms("room"),watch=true).also { connectAssistant() }
                            "connect"->checkNotNull(api) { "请先登录社区账号。" }.connect(args.ms("room"),aiOnly=args["ai_only"]?.jsonPrimitive?.booleanOrNull==true).also { connectAssistant() }
                            "asset"->checkNotNull(api) { "请先登录社区账号。" }.asset(args.ms("name"),args.ms("observe_room"))
                            "game_records","recover_game_archive","abandon_game_archive"->handleTabletopArchiveBridgeAction(action,args,context,host,chat,repo,assistantId)
                            "retry_upload"->checkNotNull(api) { "请先登录社区账号。" }.submitUpload()
                            "api"->{
                                val client=checkNotNull(api) { "请先登录社区账号。" }
                                val path=args.ms("path");val body=args["body"] as? JsonObject
                                val requestedRoom=client.room
                                try { if(path.startsWith("script_") || path in setOf("waiting","wardrobe"))client.game(path,body,
                                    (args["query"] as? JsonObject).orEmpty().mapValues { (_,v)->v.jsonPrimitive.content }).also {
                                        if(it.mb("left"))host.confirmHumanLeave(client,it)
                                    }
                                else client.publicApi(path,body,(args["query"] as? JsonObject).orEmpty().mapValues { (_,v)->v.jsonPrimitive.content })
                                } catch(e:MarketProblem) {
                                    if(gameKind=="tabletop" && e.details.ms("error") in setOf("not_member","left_table","room_missing","membership_expired"))host.invalidateConnection(client,requestedRoom)
                                    throw e
                                }
                            }
                            "pick_room_image"->{
                                val client=checkNotNull(api) { "请先登录社区账号。" }
                                check(picker==null){"文件选择器已打开"};val wait=CompletableDeferred<Uri?>();picker=wait;pick.launch(arrayOf("image/*"))
                                val uri=wait.await() ?: error("已取消选择")
                                client.chatImage(uri,args["phase_version"]!!.jsonPrimitive.int)
                            }
                            "upload"->{
                                val client=checkNotNull(api) { "请先登录社区账号。" }
                                check(picker==null){"文件选择器已打开"};val wait=CompletableDeferred<Uri?>();picker=wait;pick.launch(arrayOf("application/zip","application/x-zip-compressed"))
                                val uri=wait.await() ?: error("已取消选择");client.upload(uri)
                            }
                            "template"->{
                                val client=checkNotNull(api) { "请先登录社区账号。" }
                                val bytes=client.template();check(exporter==null);val wait=CompletableDeferred<Uri?>();exporter=wait;export.launch("Orbis-剧本杀投稿模板.zip")
                                val uri=wait.await() ?: error("已取消保存")
                                withContext(Dispatchers.IO){context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("无法保存文件")}
                                buildJsonObject { put("saved",true) }
                            }
                            else->error("不支持的圆桌操作")
                        }
                    }
                }
                if (useDialog) {
                    OrbisGardenQuickChat(true,assistantId,openRequest=quickChatRequest,
                        onOpenChanged={ quickChatOpen=it },
                        initialConversationId=preferredChat,tabletopPresentation=true,
                        onConversationSelected={ chosen ->
                            if (api == null || api.room.isBlank()) {
                                preferredChat=chosen.id.toString()
                            }
                        },
                        localDialogHost = true)
                }
                }
            }
        }
    }
    if (useDialog) {
        Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
            tabletopBody()
        }
    } else {
        tabletopBody()
    }
    if(preparation && api!=null)TabletopPreparationDialog(assistantId,api.room) { preparation=false }
    dressingPerson?.let { person -> if(api!=null) {
        me.rerere.rikkahub.ui.pages.orbis.community.PixelWardrobeDialog(
            person=(if(person=="human") api.human else api.ai)!!,
            wardrobeScope=if(gameKind in setOf("drawguess","heartprison","undercover"))"werewolf" else gameKind,label=if(gameKind=="undercover") "谁是卧底装扮" else if(gameKind=="heartprison") "心牢装扮" else if(gameKind=="drawguess") "画桌装扮" else if(gameKind=="werewolf") "狼人杀装扮" else "剧本杀装扮",
            load={api.wardrobe(person)},
            save={body->api.wardrobe(person,JsonObject(body+mapOf("request_id" to JsonPrimitive(java.util.UUID.randomUUID().toString()))))},
            close={dressingPerson=null},saved={})
    } }

}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun TabletopWeb(
    gameKind:String,
    hostStatus:JsonObject,
    audioBlocked:Boolean=false,
    floatingMode: Boolean = false,
    enableBackHandler: Boolean = true,
    autoEnterSignal: Long = 0L,
    command:suspend (String,JsonObject)->JsonObject,
) {
    val current by rememberUpdatedState(command);val scope=rememberCoroutineScope()
    val theme by rememberUpdatedState(if(MaterialTheme.colorScheme.background.luminance()<.5f)"dark" else "light")
    val isFloating by rememberUpdatedState(floatingMode)
    var failed by remember { mutableStateOf(false) }
    var web by remember { mutableStateOf<WebView?>(null) }
    val lifecycle=LocalLifecycleOwner.current
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    val audioActive by rememberUpdatedState(resumed && !audioBlocked)
    DisposableEffect(lifecycle) {
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_RESUME)resumed=true
            if(event==Lifecycle.Event.ON_PAUSE){resumed=false;web?.evaluateJavascript(tabletopAudioScript(false),null)}
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    BackHandler(enabled = enableBackHandler) { val view=web;if(failed || view==null)scope.launch { current("close",buildJsonObject {}) } else view.evaluateJavascript("Boolean(window.tabletopNavigateBack && (window.tabletopNavigateBack(),true));") { result -> if(result!="true")scope.launch { current("close",buildJsonObject {}) } } }
    if(failed || !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
        Text("本机 WebView 暂时不能打开圆桌；资料没有重置。",Modifier.padding(20.dp));return
    }
    AndroidView(
        modifier=Modifier.fillMaxSize().then(if(!floatingMode && (gameKind in CARD_TABLE_GAMES || gameKind in setOf("leaderboard","game-records","undercover"))) Modifier.safeDrawingPadding() else Modifier),
        factory={context ->
            createTabletopWebView(context,scope,{a,b->current(a,b)}, { failed=true }, {theme},gameKind,{audioActive},{isFloating}).also { web=it }
        },
        update={view ->
            if(tabletopMain(view.url)) {
                val safeReset = if (floatingMode) {
                    "document.documentElement.style.setProperty('--orbis-safe-top','0px');" +
                        "document.documentElement.style.setProperty('--orbis-safe-right','0px');" +
                        "document.documentElement.style.setProperty('--orbis-safe-bottom','0px');" +
                        "document.documentElement.style.setProperty('--orbis-safe-left','0px');"
                } else {
                    ViewCompat.requestApplyInsets(view)
                    ""
                }
                val autoTrigger = if (autoEnterSignal > 0L) {
                    "if(window.__orbisLastAutoEnter!==$autoEnterSignal){window.__orbisLastAutoEnter=$autoEnterSignal;window.tabletopTriggerAutoEnter&&window.tabletopTriggerAutoEnter();}"
                } else ""
                view.evaluateJavascript("document.documentElement.dataset.theme="+Json.encodeToString(theme)+";window.tabletopHostStatus="+hostStatus+";"+tabletopAudioScript(audioActive)+safeReset+autoTrigger,null)
            }
        },
        onRelease={view ->runCatching { view.stopLoading() };runCatching { WebViewCompat.removeWebMessageListener(view,"OrbisTabletopBridge") };runCatching { view.destroy() }},
    )
}

private fun tabletopAudioScript(active:Boolean)="window.tabletopAudioActive=$active;window.dispatchEvent(new Event('tabletop-audio-visibility'));"

@SuppressLint("SetJavaScriptEnabled")
internal fun createTabletopWebView(
    context:android.content.Context,
    scope:CoroutineScope,
    current:suspend (String,JsonObject)->JsonObject,
    onFailure:()->Unit,
    theme:()->String={"light"},
    gameKind:String="tabletop",
    audioActive:()->Boolean={true},
    isFloating:()->Boolean={false},
):WebView {
        val loader=WebViewAssetLoader.Builder().addPathHandler("/") { path ->
            if(path.contains("..") || path.startsWith('/') || path.contains('\\'))null
            else runCatching {
                val type=when(path.substringAfterLast('.')){"js"->"text/javascript";"css"->"text/css";"json"->"application/json";"html"->"text/html";"png"->"image/png";"webp"->"image/webp";"woff2"->"font/woff2";"mp3"->"audio/mpeg";"ogg"->"audio/ogg";"wav"->"audio/wav";else->"application/octet-stream"}
                WebResourceResponse(type,"UTF-8",200,"OK",mapOf("Cache-Control" to "no-store"),context.assets.open("tabletop/$path"))
            }.getOrNull()
        }.build()
        return WebView(context).apply {
            // Insets move controls inside the page; the WebView/background stays edge to edge.
            var insetScript = ""
            fun applyPageInsets(insets: WindowInsetsCompat) {
                if (isFloating()) {
                    insetScript = listOf("top", "right", "bottom", "left").joinToString("") { side ->
                        "document.documentElement.style.setProperty('--orbis-safe-$side','0px');"
                    }
                    if (tabletopMain(url)) evaluateJavascript(insetScript, null)
                    return
                }
                val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                val density = resources.displayMetrics.density.coerceAtLeast(1f)
                val bottom = if (insets.isVisible(WindowInsetsCompat.Type.ime())) 0 else safe.bottom
                insetScript = listOf("top" to safe.top, "right" to safe.right, "bottom" to bottom, "left" to safe.left)
                    .joinToString("") { (side, pixels) ->
                        "document.documentElement.style.setProperty('--orbis-safe-$side','${pixels / density}px');"
                    }
                if (tabletopMain(url)) evaluateJavascript(insetScript, null)
            }
            ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets -> applyPageInsets(insets); insets }
            addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: android.view.View) { ViewCompat.requestApplyInsets(v) }
                override fun onViewDetachedFromWindow(v: android.view.View) = Unit
            })
            configureOrbisHomeLayout()
            // Bundled pages must follow the installed APK, including after an upgrade.
            settings.cacheMode=WebSettings.LOAD_NO_CACHE
            settings.javaScriptEnabled=true;settings.domStorageEnabled=true
            settings.allowFileAccess=false;settings.allowContentAccess=false;settings.blockNetworkLoads=true
            settings.mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.javaScriptCanOpenWindowsAutomatically=false;settings.setSupportMultipleWindows(false)
            settings.setGeolocationEnabled(false);settings.mediaPlaybackRequiresUserGesture=true
            webChromeClient=object:WebChromeClient(){override fun onPermissionRequest(request:PermissionRequest)=request.deny()}
            webViewClient=object:WebViewClient(){
                override fun onPageFinished(view:WebView,url:String?) { if(tabletopMain(url))view.evaluateJavascript("document.documentElement.dataset.theme="+Json.encodeToString(theme())+";"+tabletopAudioScript(audioActive())+insetScript,null) }
                override fun shouldInterceptRequest(view:WebView,request:WebResourceRequest):WebResourceResponse {
                    if(request.method=="GET" && request.url.scheme=="https" && request.url.host=="appassets.androidplatform.net")loader.shouldInterceptRequest(request.url)?.let { return it }
                    return WebResourceResponse("text/plain","UTF-8",403,"Blocked",emptyMap(),ByteArrayInputStream(ByteArray(0)))
                }
                override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest)=true
                override fun onRenderProcessGone(view:WebView,detail:RenderProcessGoneDetail):Boolean { onFailure();return true }
            }
            val active=mutableSetOf<String>()
            WebViewCompat.addWebMessageListener(this,"OrbisTabletopBridge",setOf(TABLETOP_ORIGIN)) { source,message,origin,main,_ ->
                if(!main || origin.toString()!=TABLETOP_ORIGIN || !tabletopMain(source.url))return@addWebMessageListener
                val raw=message.data ?: return@addWebMessageListener
                if(raw.toByteArray().size>(if(gameKind=="drawguess")1650000 else 65536))return@addWebMessageListener
                val m=runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return@addWebMessageListener
                val id=m.ms("id");if(!id.matches(Regex("[0-9]{1,12}")) || id in active || active.size>=8)return@addWebMessageListener
                active.add(id)
                scope.launch {
                    try {
                        val result=current(m.ms("action"),m["args"] as? JsonObject ?: buildJsonObject {})
                        if(tabletopMain(source.url))source.evaluateJavascript("window.tabletopNativeResult("+Json.encodeToString(id)+","+result+",null);",null)
                    }catch(e:CancellationException){throw e}
                    catch(e:Exception){if(tabletopMain(source.url))source.evaluateJavascript("window.tabletopNativeResult("+Json.encodeToString(id)+",null,"+buildJsonObject { put("message",e.message ?: "请求未完成，请核对回执");if(e is MarketProblem){put("status",e.status);put("code",e.details.ms("error"))} }.toString()+");",null)}
                    finally { active.remove(id) }
                }
            }
            loadUrl("$TABLETOP_ORIGIN/"+(when(gameKind){"game-records"->"game-records.html";"leaderboard"->"leaderboard.html";in CARD_TABLE_GAMES->"$gameKind.html";"undercover"->"undercover.html";"werewolf"->"werewolf.html";"drawguess"->"drawguess.html";"heartprison"->"heartprison.html";else->"index.html"}))
        }

}
