package me.rerere.rikkahub.data.orbis.plugins

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.lover.connect.CompanionNativeTools
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createOrbisSentinelTools
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRepository
import me.rerere.rikkahub.data.orbis.schedule.*
import me.rerere.rikkahub.data.orbis.sentinel.*
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

internal fun pluginNativePermission(method: String): String? = when(method) {
    "chat.send", "chat.result", "chat.list" -> "chat.send"
    "tools.list", "tools.call" -> "tools.call"
    "mcp.connection" -> "mcp.connection"
    "mcp.call" -> "mcp.call"
    "events.emit" -> "events"
    "speech.speak" -> "speech"
    "music.import" -> "music.import"
    "media.open" -> "media.open"
    "browser.open" -> "browser.open"
    "phone.request" -> "phone.control"
    "root.status", "root.authorize", "root.exec", "root.launch" -> "root"
    "shizuku.status", "shizuku.exec", "shizuku.launch" -> "shizuku"
    "schedule.list", "schedule.read" -> "schedule.read"
    "schedule.add", "schedule.update", "schedule.delete" -> "schedule.write"
    "alarm.set", "alarm.cancel", "alarm.list" -> "alarm"
    "notify.send" -> "notify"
    "wake" -> "wake"
    "sentinel.create", "sentinel.pause", "sentinel.resume", "sentinel.read", "sentinel.delete" -> "sentinel"
    "memory.save" -> "memory.write"
    "memory.search" -> "memory.read"
    "system.status" -> "device.status"
    "system.sensors", "system.sensor" -> "device.sensors"
    "system.steps" -> "device.steps"
    "system.weather" -> "device.weather"
    "system.foreground" -> "device.foreground"
    "jobs.add", "jobs.list", "jobs.cancel" -> "background.run"
    else -> null
}

/** Common native capabilities and the live tool bridge; owner identity always comes from the host. */
internal class PluginNativeBridge(private val context: Context, private val owner: String,
    private val conversationId: String?, private val id: String, private val hash: String,
    private val operationId: String, private val humanInitiated: Boolean = false,
    private val onDispatch: () -> Unit = {}, private val checkPermission: (String) -> Unit) {
    private suspend fun conversation(): String {
        val target=conversationId?.takeIf { it.isNotBlank() } ?: error("plugin_conversation_required")
        val parsed=runCatching { Uuid.parse(target) }.getOrNull() ?: error("plugin_conversation_required")
        val repo=GlobalContext.get().get<ConversationRepository>()
        check(repo.getConversationById(parsed)?.assistantId?.toString()==owner) { "plugin_conversation_required" }
        return target
    }
    suspend fun execute(method: String, args: JsonObject): JsonElement {
        val permission=if(method=="music.request") pluginMusicPermission(args) else pluginNativePermission(method) ?: error("plugin_capability_unknown")
        checkPermission(permission)
        fun text(key: String)=(args[key] as? JsonPrimitive)?.contentOrNull ?: error("plugin_host_arguments_invalid")
        if(method in setOf("mcp.connection", "mcp.call")) {
            check(humanInitiated) { "plugin_human_action_required" }
            return pluginMcpRequest(context, owner, id, hash, method, args, checkPermission, onDispatch)
        }
        if(method.startsWith("chat.")) return pluginChatRequest(context,owner,conversationId,id,hash,method,args,onDispatch)
        if(method.startsWith("root.")) {
            if(method!="root.status") onDispatch()
            return me.rerere.rikkahub.data.orbis.root.OrbisRoot.request(context,
                JsonObject(args + ("action" to JsonPrimitive(method.substringAfter('.'))))) { checkPermission(permission) }
        }
        if(method.startsWith("shizuku.")) {
            if(method!="shizuku.status") onDispatch()
            return me.rerere.rikkahub.data.orbis.shizuku.OrbisShizuku.request(context,
                JsonObject(args + ("action" to JsonPrimitive(method.substringAfter('.'))))) { checkPermission(permission) }
        }
        if(method.startsWith("tools.")) return pluginToolBridge(context,owner,conversationId,operationId,method,args,onDispatch) {checkPermission(permission)}
        if(method in setOf("system.sensors","system.sensor")) return pluginSensors(context,args,method=="system.sensor")
        if(method=="events.emit") {
            val event=text("event")
            require(event.startsWith("custom.") && event.matches(Regex("[a-z][a-z0-9_.-]{0,79}"))) {"plugin_event_invalid"}
            onDispatch()
            emitPluginEvent(context,event,operationId,args["data"] as? JsonObject ?: JsonObject(emptyMap()),owner,conversationId)
            return buildJsonObject {put("accepted",true)}
        }
        if(method=="media.open") {
            checkPermission("filesystem.read")
            val file=PluginFiles(java.io.File(openPlugins(context,owner).root,"data/$id")).binary(text("name"))
            onDispatch()
            pluginOpenFile(context,file)
            return buildJsonObject {put("accepted",true);put("opened_file",file.name)}
        }
        if(method in setOf("speech.speak","music.request","music.import","phone.request","browser.open")) {
            val settings=GlobalContext.get().get<SettingsStore>()
            val assistant=settings.settingsFlow.value.assistants.firstOrNull { it.id.toString()==owner } ?: error("plugin_disabled")
            fun module(option: me.rerere.rikkahub.data.ai.tools.local.LocalToolOption, tool: String) {
                check(settings.settingsFlow.value.assistants.firstOrNull { it.id.toString()==owner }?.localTools?.contains(option)==true && me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(context).permits(owner,"tool",tool)) { "plugin_module_disabled" }
                checkPermission(permission)
            }
            when(method) {
                "music.import" -> {
                    module(me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.LocalMusic,"orbis_music")
                    checkPermission("filesystem.read")
                    val file=PluginFiles(java.io.File(openPlugins(context,owner).root,"data/$id")).binary(text("name"))
                    val store=me.rerere.rikkahub.data.orbis.music.MusicRuntime.get(context).store
                    onDispatch()
                    val result=me.rerere.rikkahub.data.orbis.music.MusicImporter(context,store).import(listOf(
                        me.rerere.rikkahub.data.orbis.music.MusicImportFile(android.net.Uri.fromFile(file),file.name,
                            title=args["title"]?.jsonPrimitive?.content.orEmpty(),artist=args["artist"]?.jsonPrimitive?.content.orEmpty())),
                        progress={_,_->},stillAllowed={checkPermission(permission);checkPermission("filesystem.read")})
                    if(result.added>0) args["lyrics"]?.jsonPrimitive?.content?.let {lyrics -> result.ids.forEach {store.lyrics(it,lyrics)}}
                    return buildJsonObject {put("ok",result.failed.isEmpty());put("added",result.added);put("duplicate",result.duplicate)
                        put("track_ids",JsonArray(result.ids.map(::JsonPrimitive)));put("errors",JsonArray(result.failed.map(::JsonPrimitive)))}
                }
                "speech.speak" -> {
                    module(me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.Tts,"text_to_speech")
                    val spoken=text("text")
                    require(spoken.length in 1..12000) { "plugin_host_arguments_invalid" }
                    onDispatch()
                    GlobalContext.get().get<me.rerere.rikkahub.data.event.AppEventBus>().emit(me.rerere.rikkahub.data.event.AppEvent.Speak(spoken))
                    return buildJsonObject { put("accepted",true); put("playback_completed",false); put("note","朗读请求已交给前台播放器；不代表声音已播放。") }
                }
                "music.request" -> {
                    module(me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.LocalMusic,"orbis_music")
                    val tool=me.rerere.rikkahub.data.orbis.music.musicTool(context,owner,assistant.name) {
                        runCatching { module(me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.LocalMusic,"orbis_music"); true }.getOrDefault(false)
                    }
                    if(permission=="music.control") onDispatch()
                    return pluginToolJson(tool.execute(args))
                }
                "phone.request" -> {
                    module(me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.PhoneControl,"orbis_phone")
                    val target=conversation()
                    onDispatch()
                    return pluginToolJson(me.rerere.rikkahub.data.orbis.agentwork.PhoneControlHost(context,owner,target,settings,"plugin:$id:$hash").tool().execute(args))
                }
                else -> {
                    val url=text("url").toHttpUrlOrNull() ?: error("plugin_network_host_denied")
                    checkPermission(permission)
                    onDispatch()
                    context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse(url.toString())).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    return buildJsonObject { put("accepted",true); put("page_loaded",false) }
                }
            }
        }
        if(method.startsWith("jobs.")) {
            val sub=method.substringAfter('.')
            val target=conversation()
            if(sub!="list") onDispatch()
            return pluginJobRequest(context,owner,target,id,hash,sub,args)
        }
        if(method=="system.foreground") return Json.parseToJsonElement(com.lover.connect.DeviceContextSnapshot.pluginForeground(context).toString())
        if(method.startsWith("schedule.")) {
            val action=method.substringAfter('.').let { if(it=="add") "create" else it }
            val request=parseOrbisScheduleRequest(action,args)
            checkPermission(permission)
            if(action in setOf("create","update","delete")) onDispatch()
            return executeOrbisScheduleRequest(OrbisScheduleStore.open(context),request)
        }
        if(method.startsWith("memory.")) {
            conversation() // binds this write/read to a live assistant conversation
            checkPermission(permission)
            if(method=="memory.save") onDispatch()
            return GlobalContext.get().get<OrbisMemoryRepository>().execute(owner,
                JsonObject(args+ ("action" to JsonPrimitive(if(method=="memory.save") "store" else "read"))), operationId)
        }
        if(method=="wake" || method.startsWith("sentinel.")) {
            val target=conversation()
            val controller=OrbisSentinels.open(context)
            val origin=OrbisSentinelPlugin(id,hash,permission)
            val action=if(method=="wake") "create" else method.substringAfter('.')
            val input=if(method=="wake") {
                buildJsonObject {
                    put("type","once"); put("prompt",text("reason"))
                    put("due_at_ms",args["due_at_ms"] ?: JsonPrimitive(System.currentTimeMillis()+2_000))
                }
            } else args
            if(action!="create") {
                val allowedKeys=if(action=="read") setOf("rule_id","offset","limit") else setOf("rule_id")
                check(input.keys.all { it in allowedKeys }) { "plugin_host_arguments_invalid" }
                val rule=controller.rules.get(text("rule_id")) ?: error("plugin_host_scope_denied")
                check(rule.assistantId==owner && rule.conversationId==target && rule.plugin?.id==id && rule.plugin.hash==hash) { "plugin_host_scope_denied" }
            } else {
                // Screen capture, location and app monitoring need separate human workflows.
                // This version exposes only time, inactivity and basic phone facts.
                val type=(input["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                check(type in setOf("once","ritual","agreement","low_battery","screen_on","night_usage","geofence")) { "plugin_sentinel_type_unsupported" }
                if(type in setOf("low_battery","screen_on","night_usage","geofence")) checkPermission("device.observe")
                val requestedAction=input["action"]
                check(requestedAction==null || ((requestedAction as? JsonPrimitive)?.isString==true && requestedAction.content=="wake")) { "plugin_host_arguments_invalid" }
            }
            checkPermission(permission)
            val tool=createOrbisSentinelTools(controller,owner,target,origin).first { it.name=="orbis_sentinel_$action" }
            return Json.parseToJsonElement((tool.execute(input).single() as UIMessagePart.Text).text)
        }
        val name=when(method) {
            "alarm.set"->"set_alarm"; "alarm.cancel"->"cancel_alarm"; "alarm.list"->"get_alarms"
            "notify.send"->"send_notification"; "system.steps"->"get_steps"; "system.weather"->"get_weather"
            "system.status"->"get_battery"; else->error("plugin_capability_unknown")
        }
        val native=CompanionNativeTools(context)
        val revision=native.authorizationRevision(name)
        checkPermission(permission)
        if(method in setOf("alarm.set","alarm.cancel","notify.send")) onDispatch()
        val result=Json.parseToJsonElement(native.execute(name,args.toString(),revision).toJson()).jsonObject
        if(method!="system.status") return result
        return buildJsonObject {
            put("battery",result)
            put("screen_on",context.getSystemService(PowerManager::class.java).isInteractive)
            put("locked",context.getSystemService(KeyguardManager::class.java).isDeviceLocked)
            put("foreground_api","orbis.system.foreground()"); put("fall_event_supported",false)
        }
    }
}

/** Called at admission AND immediately before delivery; a restored backup has no grants. */
internal fun pluginSentinelAllowed(context: Context, rule: OrbisSentinelRule): Boolean {
    val origin=rule.plugin ?: return true
    return runCatching {
        val koin=GlobalContext.get()
        val host=PluginHost(context,rule.assistantId,koin.get<SettingsStore>(),koin.get<WorkspaceRepository>())
        host.runnable(rule.plugin.id,origin.hash) && host.hasPermission(origin.id,origin.hash,origin.permission) &&
            (rule.type !in setOf(OrbisSentinelType.LOW_BATTERY,OrbisSentinelType.SCREEN_ON,OrbisSentinelType.NIGHT_USAGE,OrbisSentinelType.GEOFENCE) ||
                host.hasPermission(origin.id,origin.hash,"device.observe"))
    }.getOrDefault(false)
}

internal suspend fun pausePluginSentinels(context: Context, owner: String, id: String) {
    unbindPluginEvents(context,owner,id)
    val jobs=pluginJobs(context,owner)
    jobs.list().filter {it.pluginId==id && it.enabled}.forEach {job ->
        jobs.pause(job.id);runCatching {PluginJobScheduler.cancel(context,owner,job.id)}
    }
    val runtime=OrbisSentinels.open(context)
    val rules=runtime.rules.refresh().rules.filter { it.assistantId==owner && it.plugin?.id==id }
    if(rules.isEmpty()) return
    rules.forEach { rule ->
        runtime.withRuleEdit(rule.id,rule.binding) { runtime.rules.pause(rule.id,rule.binding,System.currentTimeMillis()) }
    }
    runtime.reschedule()
}

internal fun pluginMusicPermission(args: JsonObject): String = when(args["action"]?.jsonPrimitive?.contentOrNull) {
    "guide","state","search","lyrics","playlists","playlist_read" -> "music.read"
    "play","resume","pause","stop","next","previous","seek","mode","queue","playlist_create","playlist_update","playlist_delete","category_create" -> "music.control"
    else -> error("plugin_host_arguments_invalid")
}
private fun pluginToolJson(parts: List<UIMessagePart>): JsonElement = pluginJson.parseToJsonElement((parts.single() as UIMessagePart.Text).text)
