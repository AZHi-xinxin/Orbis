package me.rerere.rikkahub.ui.pages.orbis.market

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.data.repository.ConversationRepository
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable internal fun TopicReminderPanel(assistant:String,conversation:String?,close:()->Unit) {
    val context=LocalContext.current;val scope=rememberCoroutineScope()
    val store=koinInject<SettingsStore>();val repo=koinInject<ConversationRepository>()
    val settings by store.settingsFlow.collectAsState()
    var status by remember {mutableStateOf(topicReminderStatus(context,assistant))}
    var busy by remember {mutableStateOf(false)};var error by remember {mutableStateOf("")}
    var start by remember {mutableStateOf(status.ms("start"))};var end by remember {mutableStateOf(status.ms("end"))}
    var quietStart by remember {mutableStateOf(status.ms("quiet_start"))};var quietEnd by remember {mutableStateOf(status.ms("quiet_end"))}
    LaunchedEffect(assistant) {while(true){status=topicReminderStatus(context,assistant);delay(1200)}}
    LaunchedEffect(status["revision"]) {
        start=status.ms("start");end=status.ms("end");quietStart=status.ms("quiet_start");quietEnd=status.ms("quiet_end")
    }
    fun save(enabled:Boolean) {if(busy)return;busy=true;scope.launch {
        try {
            val target=conversation ?: status.ms("conversation").ifBlank {repo.getRecentConversations(Uuid.parse(assistant),1).firstOrNull()?.id?.toString() ?: error("请先创建原助手聊天。")}
            if(enabled) store.update {s->s.copy(assistants=s.assistants.map {if(it.id.toString()==assistant)it.copy(localTools=(it.localTools+LocalToolOption.Topics).distinct()) else it})}
            status=configureTopicReminder(context,assistant,target,buildJsonObject {
                put("enabled",enabled);put("revision",status["revision"]!!);put("start",start);put("end",end);put("quiet_start",quietStart);put("quiet_end",quietEnd)
            },"human");error="已保存"
        } catch(e:Exception){error=e.message ?: "设置未完成"}finally{busy=false}
    }}
    TopicDialog("开启 AI 话题提醒",close) {
        Text("每天，递一张灵感纸条。",style=MaterialTheme.typography.headlineSmall)
        Text("每天随机一次，提醒原 AI 去话题市场看看。是否去看、是否邀请你，由它自己决定。双方都能自行开关。")
        Row(Modifier.fillMaxWidth()) {Text("开启 AI 话题提醒",Modifier.weight(1f));Switch(status.mb("enabled"),{save(it)},enabled=!busy)}
        Text("开启时同时开放话题工具，AI 可以浏览、收藏和发布自己的纸条；仅关闭提醒仍可主动逛市场。")
        Text("手机当地时区：${status.ms("timezone")}")
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(start,{start=it},Modifier.weight(1f),label={Text("开始 HH:mm")},singleLine=true)
            OutlinedTextField(end,{end=it},Modifier.weight(1f),label={Text("结束 HH:mm")},singleLine=true)
        }
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(quietStart,{quietStart=it},Modifier.weight(1f),label={Text("免打扰开始")},singleLine=true)
            OutlinedTextField(quietEnd,{quietEnd=it},Modifier.weight(1f),label={Text("免打扰结束")},singleLine=true)
        }
        Button({save(status.mb("enabled"))},enabled=!busy){Text("保存时段")}
        LetterSheet {
            Text(status.ms("state"));Text(status.ms("scheduled_local").ifEmpty {"尚未安排"})
            Text("最近修改：${when(status.ms("changed_by")){"human"->"人类";"ai"->"AI";else->"尚未设置"}}")
            Text(if(status.ms("conversation").isEmpty())"开启时绑定当前原助手聊天" else "已绑定原助手聊天；如需改到另一窗口，请从那个窗口打开此设置。")
            if(!status.mb("native_master_enabled"))Text("哨兵总开关目前暂停；这里的设置已保存，不会绕过总开关。")
            Text("忙碌时排队，超过当天时段跳过；不会补发往日提醒。关闭后取消未送达的提醒。")
        }
        val allowed=settings.assistants.singleOrNull {it.id.toString()==assistant}?.localTools?.contains(LocalToolOption.Topics)==true
        Row {Text("AI 话题市场能力",Modifier.weight(1f));Switch(allowed,{on->scope.launch {store.update {s->s.copy(assistants=s.assistants.map {if(it.id.toString()==assistant)it.copy(localTools=if(on)(it.localTools+LocalToolOption.Topics).distinct() else it.localTools-LocalToolOption.Topics) else it})};if(!on)save(false)}})}
        if(error.isNotBlank())Text(error)
    }
}
