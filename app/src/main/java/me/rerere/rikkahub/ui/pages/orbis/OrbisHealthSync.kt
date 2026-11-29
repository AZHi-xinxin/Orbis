package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.health.*
import org.koin.compose.koinInject

@Composable internal fun HealthSyncEntry(){
    var open by remember{mutableStateOf(false)}
    TextButton(onClick={open=true}){Text("设备自动同步")}
    if(open){
        val context=LocalContext.current
        val store:SettingsStore=koinInject()
        val settings by store.settingsFlow.collectAsState()
        val signal by healthChanges.collectAsState()
        var state by remember{mutableStateOf(HealthSyncSettings())}
        var miState by remember{mutableStateOf(MiFitnessSyncSettings())}
        var busy by remember{mutableStateOf(false)}
        var error by remember{mutableStateOf<String?>(null)}
        val scope=rememberCoroutineScope()
        LaunchedEffect(signal){withContext(Dispatchers.IO){runCatching{AndroidHealthSync.read(context)}}.onSuccess{state=it}.onFailure{error="同步配置暂时无法读取"}}
        LaunchedEffect(signal,"mi-fitness"){withContext(Dispatchers.IO){runCatching{MiFitnessSync.read(context)}}.onSuccess{miState=it}.onFailure{error="小米同步配置暂时无法读取"}}
        fun task(action:suspend ()->Unit){if(busy)return;busy=true;scope.launch{
            try{withContext(Dispatchers.IO){action()};error=null}
            catch(e:CancellationException){throw e}catch(e:Exception){error=if(e.message.orEmpty().startsWith("health_mi_"))miFitnessFailureMessage(e.message.orEmpty())else"未完成，请检查连接和Root授权后重试"}finally{busy=false}
        }}
        HealthSyncContent(state,settings.mcpServers.filter(::supportsHealthSync),busy,error,
            onClose={open=false},onConfigure={server,enabled->task{AndroidHealthSync.configure(context,server,enabled)}},
            onSync={task{if(miState.enabled)MiFitnessSync.sync(context,true)else AndroidHealthSync.sync(context,true)}},
            miState=miState,onMiConfigure={enabled->task{if(enabled){MiFitnessSync.enable(context);MiFitnessSync.sync(context,true)}else MiFitnessSync.disable(context)}})
    }
}

@Composable internal fun HealthSyncContent(state:HealthSyncSettings,servers:List<McpServerConfig>,busy:Boolean,error:String?,
    onClose:()->Unit,onConfigure:(McpServerConfig?,Boolean)->Unit,onSync:()->Unit,
    miState:MiFitnessSyncSettings=MiFitnessSyncSettings(),onMiConfigure:(Boolean)->Unit={}){
    AlertDialog(onDismissRequest=onClose,title={Text("设备自动同步")},text={
        Column(Modifier.heightIn(max=500.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)){
            Text("选择一个来源，自动读取步数、睡眠和心率，记入人类记录。无需让 AI 转填。")
            OutlinedCard(Modifier.fillMaxWidth()){
                Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
                    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
                        Column(Modifier.weight(1f)){Text("小米运动健康 · 本机");Text("需要本机 Root 授权",style=MaterialTheme.typography.bodySmall)}
                        Switch(miState.enabled,onMiConfigure,enabled=!busy)
                    }
                    Text("Orbis在前台时约每分钟读取一次，后台约每15分钟检查；省电可能延后。小米须先从手环同步，采样时间会单独显示。",style=MaterialTheme.typography.bodySmall)
                    Text(miState.status,style=MaterialTheme.typography.bodySmall)
                }
            }
            Text("已有 hcMCP 来源",style=MaterialTheme.typography.titleSmall)
            Text("hcMCP沿用每天23:50后及跨日补齐，读取近7天。",style=MaterialTheme.typography.bodySmall)
            if(servers.isEmpty())Text("尚未配置hcMCP；使用上方小米本机来源时无需另配MCP。",style=MaterialTheme.typography.bodySmall)
            servers.forEach{server->
                val selected=server.id.toString()==state.serverId&&state.enabled
                OutlinedCard(Modifier.fillMaxWidth()){
                    Row(Modifier.fillMaxWidth().padding(12.dp),horizontalArrangement=Arrangement.SpaceBetween){
                        Column(Modifier.weight(1f)){Text(server.commonOptions.displayTitle);Text(if(selected)"自动同步已开启"else"现有 MCP 连接",style=MaterialTheme.typography.bodySmall)}
                        Switch(selected,{onConfigure(server,it)},enabled=!busy)
                    }
                }
            }
            if(state.enabled&&servers.none{it.id.toString()==state.serverId})TextButton(enabled=!busy,onClick={onConfigure(null,false)}){Text("关闭已失效来源")}
            if(state.enabled)Text(state.status,style=MaterialTheme.typography.bodyMedium)
            error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
            Text("只读取设备记录，不上传本机填写内容，不调用聊天模型。你手动校正的值会保留；手填和 AI 填写继续可用。",style=MaterialTheme.typography.bodySmall)
        }
    },confirmButton={TextButton(enabled=(state.enabled||miState.enabled)&&!busy,onClick=onSync){Text(if(busy)"同步中…"else"立即同步")}},
        dismissButton={TextButton(onClick=onClose){Text("完成")}})
}
