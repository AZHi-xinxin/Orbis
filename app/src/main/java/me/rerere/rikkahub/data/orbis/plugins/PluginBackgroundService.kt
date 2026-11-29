package me.rerere.rikkahub.data.orbis.plugins

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.koin.core.context.GlobalContext
import kotlinx.serialization.json.*
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity

/** One visible host service runs author-defined timers and device event handlers. */
class PluginBackgroundService:Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private var loop:Job?=null
    private var registered=false
    private val next=mutableMapOf<String,Long>()
    private val receiver=object:BroadcastReceiver() {
        override fun onReceive(context:Context,intent:Intent) {
            val event=when(intent.action) {
                Intent.ACTION_SCREEN_ON->"screen.on";Intent.ACTION_SCREEN_OFF->"screen.off"
                Intent.ACTION_POWER_CONNECTED->"power.connected";Intent.ACTION_POWER_DISCONNECTED->"power.disconnected"
                else->return
            }
            scope.launch {emitPluginEvent(applicationContext,event,java.util.UUID.randomUUID().toString(),buildJsonObject {})}
        }
    }
    override fun onBind(intent:Intent?) :IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(!com.lover.connect.LcExternalRecoveryGate.isAllowed()) {stopSelf();return START_NOT_STICKY}
        if(intent?.action==STOP) {
            scope.launch {
                pluginEventHosts(applicationContext).forEach { (b,h) ->
                    if(h.hasPermission(b.id,b.hash,"background.run")) h.repository.snapshot().entries.firstOrNull {it.id==b.id}?.let {runCatching {h.setEnabled(it.id,it.revision,false)}}
                };stopSelf()
            }
            return START_NOT_STICKY
        }
        val manager=getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL,"插件后台",NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(this,ID,Intent(this,RouteActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop=PendingIntent.getService(this,ID+1,Intent(this,PluginBackgroundService::class.java).setAction(STOP),PendingIntent.FLAG_IMMUTABLE)
        val notification=NotificationCompat.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_stat_orbis)
            .setContentTitle("Orbis 插件正在后台运行").setContentText("按已启用插件的设置处理事件和定时任务")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).addAction(0,"停用后台插件",stop).build()
        try {
            if(Build.VERSION.SDK_INT>=34) ServiceCompat.startForeground(this,ID,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(ID,notification)
        } catch(_:Exception) {stopSelf();return START_NOT_STICKY}
        if(!registered) {
            val filter=IntentFilter().apply {addAction(Intent.ACTION_SCREEN_ON);addAction(Intent.ACTION_SCREEN_OFF);addAction(Intent.ACTION_POWER_CONNECTED);addAction(Intent.ACTION_POWER_DISCONNECTED)}
            ContextCompat.registerReceiver(this,receiver,filter,ContextCompat.RECEIVER_NOT_EXPORTED);registered=true
        }
        if(loop?.isActive!=true) loop=scope.launch {
            val settings=GlobalContext.get().get<SettingsStore>()
            if(withTimeoutOrNull(15000) {settings.settingsFlow.first {!it.init}}==null) {stopSelf();return@launch}
            emitPluginEvent(applicationContext,"app.start",java.util.UUID.randomUUID().toString(),buildJsonObject {})
            while(isActive) {
                val hosts=pluginEventHosts(applicationContext).filter {(b,h)->h.hasPermission(b.id,b.hash,"background.run")}
                if(hosts.isEmpty()) {stopSelf();break}
                val now=System.currentTimeMillis()
                hosts.forEach { (binding,host) ->
                    val handler=host.repository.snapshot().entries.firstOrNull {it.id==binding.id}?.active()?.body?.events?.firstOrNull {it.event=="timer"} ?: return@forEach
                    val key="${binding.owner}/${binding.id}/${binding.hash}"
                    if(now>=(next[key] ?: (now+handler.intervalSeconds*1000L).also {next[key]=it})) {
                        next[key]=now+handler.intervalSeconds*1000L
                        queuePluginEvent(applicationContext,binding,"timer",now.toString(),buildJsonObject {put("interval_seconds",handler.intervalSeconds)})
                    }
                }
                delay(1000)
            }
        }
        return START_STICKY
    }
    override fun onDestroy() {scope.cancel();if(registered) unregisterReceiver(receiver);stopForeground(STOP_FOREGROUND_REMOVE);super.onDestroy()}
    companion object {
        private const val CHANNEL="orbis_plugin_background"
        private const val ID=2037
        private const val STOP="orbis.plugins.STOP"
        fun start(context:Context) {
            if(!com.lover.connect.LcExternalRecoveryGate.isAllowed()) return
            runCatching {ContextCompat.startForegroundService(context,Intent(context,PluginBackgroundService::class.java))}
        }
    }
}

class PluginBackgroundReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        if(!com.lover.connect.LcExternalRecoveryGate.isAllowed()) return
        val pending=goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val settings=GlobalContext.get().get<SettingsStore>()
                if(withTimeoutOrNull(8000) {settings.settingsFlow.first {!it.init}}==null) return@launch
                if(pluginEventHosts(context).any {(b,h)->h.hasPermission(b.id,b.hash,"background.run")}) PluginBackgroundService.start(context)
            } finally {pending.finish()}
        }
    }
}
