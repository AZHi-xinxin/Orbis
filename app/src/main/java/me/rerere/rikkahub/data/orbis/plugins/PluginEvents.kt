package me.rerere.rikkahub.data.orbis.plugins

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import org.koin.core.context.GlobalContext
import java.io.File
import java.security.MessageDigest

@Serializable internal data class PluginBinding(val owner:String,val id:String,val hash:String,val conversation:String?=null)
internal fun pluginBindingFile(context:Context,owner:String,id:String):File {
    require(owner.matches(Regex("[A-Za-z0-9_-]{1,80}")) && id.matches(Regex("[A-Za-z0-9_-]{1,80}")))
    return File(context.noBackupFilesDir,"personal-plugin-bindings/$owner/$id.json")
}
internal fun bindPluginEvents(context:Context,binding:PluginBinding) {
    val file=pluginBindingFile(context,binding.owner,binding.id)
    file.parentFile!!.mkdirs()
    val atomic=android.util.AtomicFile(file)
    val stream=atomic.startWrite()
    try {stream.write(pluginJson.encodeToString(binding).toByteArray());atomic.finishWrite(stream)}
    catch(e:Throwable) {atomic.failWrite(stream);throw e}
}
internal fun unbindPluginEvents(context:Context,owner:String,id:String) {
    pluginBindingFile(context,owner,id).delete()
    runCatching {WorkManager.getInstance(context).cancelAllWorkByTag("plugin-events:$owner:$id")}
}
internal fun pluginEventHosts(context:Context,ownerFilter:String?=null):List<Pair<PluginBinding,PluginHost>> {
    val koin=GlobalContext.getOrNull() ?: return emptyList()
    val settings=koin.getOrNull<SettingsStore>() ?: return emptyList()
    val workspaces=koin.getOrNull<WorkspaceRepository>() ?: return emptyList()
    return settings.settingsFlow.value.assistants.filter {ownerFilter==null || it.id.toString()==ownerFilter}.flatMap {assistant ->
        val owner=assistant.id.toString()
        File(context.noBackupFilesDir,"personal-plugin-bindings/$owner").listFiles().orEmpty().mapNotNull {file ->
            runCatching {
                if(!file.isFile || file.length()>4096) return@runCatching null
                val binding=pluginJson.decodeFromString<PluginBinding>(file.readText())
                check(binding.owner==owner && file==pluginBindingFile(context,owner,binding.id))
                val host=PluginHost(context,owner,settings,workspaces,binding.conversation)
                if(host.runnable(binding.id,binding.hash) && host.hasPermission(binding.id,binding.hash,"events")) binding to host else null
            }.getOrNull()
        }
    }
}
internal fun pluginEventFile(context:Context,key:String):File {
    require(key.matches(Regex("[a-f0-9]{64}")))
    return File(context.noBackupFilesDir,"personal-plugin-events/$key.json")
}
internal fun queuePluginEvent(context:Context,binding:PluginBinding,event:String,sourceId:String,payload:JsonObject) {
    val key=MessageDigest.getInstance("SHA-256").digest("${binding.owner}/${binding.id}/${binding.hash}/$event/$sourceId".toByteArray())
        .joinToString("") {"%02x".format(it)}
    val file=pluginEventFile(context,key);file.parentFile!!.mkdirs()
    synchronized(PluginEventWorker::class.java) {
        if(file.exists()) return
        file.writeText(buildJsonObject {
            put("binding",pluginJson.encodeToJsonElement(binding));put("event",event);put("status","pending")
            put("payload",JsonObject(payload+mapOf("event" to JsonPrimitive(event),"time" to JsonPrimitive(System.currentTimeMillis()))))
        }.toString())
    }
    WorkManager.getInstance(context).enqueueUniqueWork("plugin-event:$key",ExistingWorkPolicy.KEEP,
        OneTimeWorkRequestBuilder<PluginEventWorker>().setInputData(workDataOf("key" to key))
            .addTag("plugin-events:${binding.owner}:${binding.id}").build())
}
internal suspend fun emitPluginEvent(context:Context,event:String,sourceId:String,payload:JsonObject,
    owner:String?=null,conversation:String?=null)=withContext(Dispatchers.IO) {
    pluginEventHosts(context,owner).forEach { (binding,host) ->
        val body=host.repository.snapshot().entries.firstOrNull {it.id==binding.id}?.active()?.body ?: return@forEach
        if(body.events.any {it.event==event}) queuePluginEvent(context,
            if(conversation!=null) binding.copy(conversation=conversation) else binding,event,sourceId,payload)
    }
}
internal suspend fun emitPluginMessage(context:Context,owner:String,conversation:String,event:String,message:UIMessage) {
    emitPluginEvent(context,event,message.id.toString(),buildJsonObject {
        put("message_id",message.id.toString());put("conversation_id",conversation)
        val text=message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") {it.text}
        put("text",text.take(40000));put("text_truncated",text.length>40000)
    },owner,conversation)
}

class PluginEventWorker(context:Context,parameters:WorkerParameters):CoroutineWorker(context,parameters) {
    override suspend fun doWork():Result=withContext(Dispatchers.IO) {
        val key=inputData.getString("key") ?: return@withContext Result.failure()
        val file=pluginEventFile(applicationContext,key)
        if(!file.isFile) return@withContext Result.success()
        val record=pluginJson.parseToJsonElement(file.readText()).jsonObject
        if(record["status"]?.jsonPrimitive?.content!="pending") return@withContext Result.success()
        val binding=pluginJson.decodeFromJsonElement<PluginBinding>(record.getValue("binding"))
        val settings=GlobalContext.get().get<SettingsStore>()
        if(withTimeoutOrNull(10000) {settings.settingsFlow.first {!it.init}}==null) return@withContext Result.retry()
        val host=pluginEventHosts(applicationContext,binding.owner).firstOrNull {it.first.id==binding.id && it.first.hash==binding.hash}?.second
            ?: run {file.writeText("{\"status\":\"disabled\"}");return@withContext Result.success()}
        val koin=GlobalContext.get()
        val bound=PluginHost(applicationContext,binding.owner,koin.get<SettingsStore>(),koin.get<WorkspaceRepository>(),binding.conversation)
        file.writeText("{\"status\":\"running\"}")
        try {
            val result=bound.execute(binding.id,binding.hash,record.getValue("payload"),
                entryPoint="event:"+record.getValue("event").jsonPrimitive.content)
            if(result["error"]?.jsonPrimitive?.content=="plugin_busy") {
                file.writeText(record.toString());return@withContext Result.retry()
            }
            file.writeText(buildJsonObject {put("status",if(result["ok"]?.jsonPrimitive?.booleanOrNull==true) "completed" else "failed")
                put("execution_id",result["execution_id"] ?: JsonNull)}.toString())
        } catch(e:CancellationException) {file.writeText("{\"status\":\"interrupted\"}");throw e}
        catch(e:Exception) {
            if(pluginError(e)=="plugin_busy") {file.writeText(record.toString());return@withContext Result.retry()}
            file.writeText("{\"status\":\"failed\"}")
        }
        // Retain recent delivery IDs without retaining private message text indefinitely.
        file.parentFile!!.listFiles().orEmpty().sortedByDescending {it.lastModified()}.drop(1000).forEach {
            if(it.length()<256) it.delete()
        }
        Result.success()
    }
}
