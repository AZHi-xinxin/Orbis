package me.rerere.rikkahub.data.orbis.health

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.AtomicFile
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.orbis.root.OrbisRoot
import java.io.File
import java.time.*
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable internal data class MiFitnessSyncSettings(val enabled:Boolean=false,val binding:String="",val generation:String="",
    val lastAttempt:Long=0,val lastSuccess:Long=0,val status:String="尚未连接小米运动健康",val errorCode:String="")
internal fun miFitnessGrantCurrent(live:MiFitnessSyncSettings,grant:MiFitnessSyncSettings)=live.enabled&&live.binding==grant.binding&&live.generation==grant.generation

internal object MiFitnessSync {
    private const val WORK="orbis-mi-fitness-sync-v1"
    private val mutex=Mutex()
    private fun file(c:Context)=AtomicFile(File(c.noBackupFilesDir,"orbis-health/mi-fitness-sync-v1.json"))
    @Synchronized fun read(c:Context):MiFitnessSyncSettings {
        val f=file(c)
        return if(!f.baseFile.exists()&&!File(f.baseFile.path+".bak").exists()) MiFitnessSyncSettings()
        else f.openRead().use{healthJson.decodeFromString(it.readBytes().toString(Charsets.UTF_8))}
    }
    @Synchronized private fun save(c:Context,value:MiFitnessSyncSettings) {
        val f=file(c);f.baseFile.parentFile?.mkdirs();val out=f.startWrite()
        try{out.write(healthJson.encodeToString(value).toByteArray());out.fd.sync();f.finishWrite(out)}catch(e:Exception){f.failWrite(out);throw e}
        healthChanges.value++
    }
    fun disable(c:Context){synchronized(this){save(c,read(c).copy(enabled=false,status="小米本机自动同步已关闭"))};WorkManager.getInstance(c).cancelUniqueWork(WORK)}
    suspend fun enable(c:Context) = mutex.withLock {
        val now=ZonedDateTime.now();val through=now.toLocalDate();val from=through.minusDays(6)
        val raw=withTimeout(25_000){OrbisRoot.readMiFitness(c,from.toString(),through.toString()) {}}
        val batch=parseMiFitnessData(raw,from,through,now.zone,Instant.now())
        // Only a human action invokes enable; it cannot be enabled by an AI tool.
        AndroidHealthSync.configure(c,null,false)
        save(c,MiFitnessSyncSettings(true,batch.binding,UUID.randomUUID().toString(),status="已连接小米本机来源"))
        schedule(c)
    }
    fun schedule(c:Context) {
        val cfg=read(c);val manager=WorkManager.getInstance(c)
        if(!cfg.enabled){manager.cancelUniqueWork(WORK);return}
        val request=PeriodicWorkRequestBuilder<MiFitnessSyncWorker>(15,TimeUnit.MINUTES)
            .setInitialDelay(15,TimeUnit.MINUTES).setInputData(workDataOf("generation" to cfg.generation)).build()
        manager.enqueueUniquePeriodicWork(WORK,ExistingPeriodicWorkPolicy.UPDATE,request)
    }
    suspend fun sync(c:Context,manual:Boolean=false):Boolean=mutex.withLock {
        val grant=read(c);if(!grant.enabled)return@withLock false
        if(!manual&&System.currentTimeMillis()-grant.lastAttempt<60_000)return@withLock true
        fun allowed(){check(miFitnessGrantCurrent(read(c),grant)){"health_mi_disabled"}}
        allowed();save(c,grant.copy(lastAttempt=System.currentTimeMillis(),status="正在读取小米本机记录…",errorCode=""))
        try {
            val now=ZonedDateTime.now();val through=now.toLocalDate();val from=through.minusDays(6)
            val raw=withTimeout(25_000){OrbisRoot.readMiFitness(c,from.toString(),through.toString(),grant.binding,::allowed)}
            val batch=parseMiFitnessData(raw,from,through,now.zone,Instant.now())
            check(batch.binding==grant.binding){"health_mi_binding_changed"};allowed()
            val repo=openHealth(c);var changed=0;var protected=0
            for((date,values) in batch.days.toSortedMap()) {
                val day=repo.day(date);val patch=deviceHealthPatch(day,values)
                protected+=values.keys.count{day.fields[it]?.actor=="human"}
                if(patch.isNotEmpty()) synchronized(this) {
                    allowed()
                    repo.write(date,day.revision,patch.mapValues{it.value.value},"device","device:mi_fitness",
                        "小米运动健康本机汇总；measuredAt为采样时间，sourceUpdatedAt为小米更新汇总的时间；updatedAt仅为Orbis导入时间。",
                        measuredAt=patch.mapValues{it.value.measuredAt},sourceUpdatedAt=patch.mapValues{it.value.sourceUpdatedAt})
                    changed+=patch.size
                }
            }
            synchronized(this) {
                allowed();save(c,read(c).copy(lastSuccess=System.currentTimeMillis(),status=
                    if(batch.days.isEmpty())"小米已连接，近7天暂无这三类记录" else "已读取 ${batch.days.size} 天，更新 $changed 项"+(if(protected>0)"；保留 $protected 项手动校正" else ""),errorCode=""))
            }
            true
        } catch(e:CancellationException){if(e !is TimeoutCancellationException)throw e;failed(c,grant,"health_mi_timeout");false}
        catch(e:Exception){failed(c,grant,e.message.orEmpty());false}
    }
    private fun failed(c:Context,grant:MiFitnessSyncSettings,code:String)=synchronized(this){
        if(miFitnessGrantCurrent(read(c),grant)) {
            val safe=code.takeIf{it.matches(Regex("health_mi_[a-z_]+"))}?:"health_mi_unavailable"
            save(c,read(c).copy(status=miFitnessFailureMessage(safe),errorCode=safe))
        }
    }
    /** While Orbis is visible, cheaply refresh the local source once a minute. No model wake. */
    fun observeForeground(app:Application) {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO);var job:Job?=null;val resumed=mutableSetOf<Activity>()
        app.registerActivityLifecycleCallbacks(object:Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a:Activity){resumed+=a;if(job==null)job=scope.launch{while(isActive){runCatching{sync(app)};delay(60_000)}}}
            override fun onActivityPaused(a:Activity){resumed-=a;if(resumed.isEmpty()){job?.cancel();job=null}}
            override fun onActivityCreated(a:Activity,b:Bundle?){}
            override fun onActivityStarted(a:Activity){}
            override fun onActivityStopped(a:Activity){}
            override fun onActivitySaveInstanceState(a:Activity,b:Bundle){}
            override fun onActivityDestroyed(a:Activity){resumed-=a}
        })
    }
}

internal class MiFitnessSyncWorker(c:Context,p:WorkerParameters):CoroutineWorker(c,p){
    override suspend fun doWork():Result=withContext(Dispatchers.IO){
        if(MiFitnessSync.read(applicationContext).generation==inputData.getString("generation"))MiFitnessSync.sync(applicationContext)
        Result.success()
    }
}
internal fun miFitnessFailureMessage(code:String)=when(code){
    "health_mi_source_missing"->"未找到小米健康或小米运动健康的本机汇总记录；请先登录应用并完成设备同步。"
    "health_mi_multiple_accounts"->"发现多个小米应用、账号或地区来源，未自动选择或混合导入；请核对来源后再连接。"
    "health_mi_binding_changed"->"原先连接的小米本机来源已不可用，未自动切换；请核对账号和地区后重新连接。"
    "health_mi_ambiguous_day","health_mi_sleep_incomplete"->"小米这批汇总仍有重复或未完成的记录，原记录保留，等待来源更新。"
    "health_mi_clock"->"来源记录时间不一致，未当作实时数据导入；请检查手机时间。"
    "health_mi_format"->"当前小米本机汇总格式暂不兼容，未导入这批数据，原记录保留。"
    "health_mi_timeout"->"读取小米记录超时，原记录保留，稍后可重试。"
    else->"小米本机读取暂不可用，请检查Orbis的Root授权和小米运动健康连接；原记录保留。"
}
