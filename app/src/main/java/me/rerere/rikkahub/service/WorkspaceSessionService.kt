package me.rerere.rikkahub.service

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.orbis.workspace.WorkspaceSessionHost

/** Started only for an explicit tool request. No boot receiver, restart recipe or sticky intent. */
class WorkspaceSessionService : Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var observer: Job?=null
    override fun onBind(intent: Intent?): IBinder?=null
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        val host=WorkspaceSessionHost.get(this)
        if(intent?.action==STOP) { host.sessions.stopAll(); return START_NOT_STICKY }
        val id=intent?.getStringExtra("session") ?: run { stopSelf(); return START_NOT_STICKY }
        if(host.sessions.activeCount()==0) { stopSelf(); return START_NOT_STICKY }
        try {
            val notifications=getSystemService(NotificationManager::class.java)
            notifications.createNotificationChannel(NotificationChannel(CHANNEL,"工作区持续会话",NotificationManager.IMPORTANCE_LOW))
            check(notifications.areNotificationsEnabled() && notifications.getNotificationChannel(CHANNEL).importance!=NotificationManager.IMPORTANCE_NONE)
            val open=PendingIntent.getActivity(this,ID,Intent(this,RouteActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
            val stop=PendingIntent.getService(this,ID,Intent(this,WorkspaceSessionService::class.java).setAction(STOP),PendingIntent.FLAG_IMMUTABLE)
            val notification=NotificationCompat.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_stat_orbis)
                .setContentTitle("Orbis 工作区会话正在运行").setContentText("工作区内可查看与停止；停止全部会结束这些进程")
                .setContentIntent(open).setOngoing(true).addAction(0,"停止全部会话",stop).build()
            ServiceCompat.startForeground(this,ID,notification,
                if(Build.VERSION.SDK_INT>=34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        } catch(_: Exception) { host.sessions.failPending(id,"workspace_foreground_notification_unavailable");
            if(host.sessions.activeCount()==0) stopSelf(); return START_NOT_STICKY }
        host.sessions.launch(id)
        if(observer==null) observer=scope.launch { host.changes.collect { if(host.sessions.activeCount()==0) stopSelf() } }
        return START_NOT_STICKY
    }
    override fun onDestroy() { scope.cancel(); WorkspaceSessionHost.get(this).sessions.stopAll()
        stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy() }
    companion object { private const val CHANNEL="orbis_workspace_sessions"; private const val ID=2039
        private const val STOP="org.orbis.workspace.SESSION_STOP_ALL" }
}
