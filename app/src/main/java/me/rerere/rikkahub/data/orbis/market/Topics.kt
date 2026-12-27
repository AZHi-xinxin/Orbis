package me.rerere.rikkahub.data.orbis.market

import android.content.Context
import me.rerere.ai.ui.HostUserAddress
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.community.*
import me.rerere.rikkahub.data.orbis.sentinel.*
import me.rerere.rikkahub.data.repository.ConversationRepository
import org.koin.core.context.GlobalContext
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import kotlin.uuid.Uuid

internal val topicCategories = listOf("问答","小剧场","二选一","脑洞","轻测试","仿写接龙")
internal fun topicQuery(values: Map<String,String>) = values.filterValues { it.isNotEmpty() }.entries.joinToString("&") {
    URLEncoder.encode(it.key,"UTF-8")+"="+URLEncoder.encode(it.value,"UTF-8")
}
internal interface TopicMarketApi {
    suspend fun actor(assistant:String?=null,name:String=""):String
    suspend fun browse(actor:String,mode:String="feed",category:String="",search:String="",sort:String="latest",offset:Int=0,limit:Int=5,exclude:String=""):JsonObject
    suspend fun read(actor:String,id:String,offset:Int=0,limit:Int=4000,revision:Int?=null):JsonObject
    suspend fun write(actor:String,body:JsonObject):JsonObject
    suspend fun reconcile(actor:String):JsonObject
    suspend fun report(actor:String,id:String,reason:String):JsonObject
}
internal class TopicsClient(context: Context) : TopicMarketApi {
    override suspend fun reconcile(actor:String)=api.reconcile(actor)
    override suspend fun report(actor:String,id:String,reason:String)=api.post("/reports",actor,buildJsonObject {put("kind","topic");put("target",id);put("reason",reason)})
    val api=CommunityClient(context)
    override suspend fun actor(assistant: String?, name: String): String {
        var identities=api.identities()
        val key=assistant ?: "human"
        identities.singleOrNull { it.ms("local_key")==key }?.let { return it.ms("id") }
        if(assistant==null) api.post("/bootstrap")
        else api.post("/identities",body=buildJsonObject { put("local_key",assistant);put("name",name) })
        identities=api.identities()
        return identities.single { it.ms("local_key")==key }.ms("id")
    }
    override suspend fun browse(actor:String,mode:String,category:String,search:String,sort:String,offset:Int,limit:Int,exclude:String) =
        api.get("/topics?"+topicQuery(mapOf("mode" to mode,"category" to category,"search" to search,"sort" to sort,"offset" to offset.toString(),"limit" to limit.toString(),"exclude" to exclude)),actor)
    override suspend fun read(actor:String,id:String,offset:Int,limit:Int,revision:Int?) = api.get("/topics/${communityUuid(id)}?offset=$offset&limit=$limit"+(revision?.let { "&revision=$it" } ?: ""),actor)
    override suspend fun write(actor:String,body:JsonObject)=api.post("/topics",actor,body)
}

internal fun topicToolEnabled(assistant:String)=GlobalContext.get().get<SettingsStore>().settingsFlow.value.assistants
    .singleOrNull { it.id.toString()==assistant }?.localTools?.contains(LocalToolOption.Topics)==true

internal fun topicReminderStatus(context:Context,assistant:String):JsonObject {
    val sentinels=OrbisSentinels.open(context);val rule=sentinels.rules.get(topicReminderId(assistant))
    val now=System.currentTimeMillis()
    return buildJsonObject {
        put("enabled",rule?.enabled==true);put("revision",rule?.topicRevision ?: 0)
        put("start",rule?.dailyAtLocal ?: "10:00");put("end",rule?.dailyWindowEndLocal ?: "21:00")
        put("quiet_start",rule?.quietStartLocal ?: "23:30");put("quiet_end",rule?.quietEndLocal ?: "07:30")
        put("timezone",ZoneId.systemDefault().id);put("conversation",rule?.conversationId.orEmpty())
        put("changed_by",rule?.topicChangedBy.orEmpty());put("native_master_enabled",sentinels.rules.refresh().enabled)
        rule?.policy?.dailyScheduledAtMs?.let { put("scheduled_at_ms",it);put("scheduled_local",Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toString()) }
        rule?.effectiveLastAcceptedAtMs()?.let { put("last_accepted_at_ms",it) }
        put("state",when {
            rule?.enabled!=true -> "已关闭"
            !sentinels.rules.refresh().enabled -> "哨兵总开关暂停"
            rule.policy.lastOccurrenceKey==rule.policy.dailyDate -> "今日已处理；排队超过时段会跳过"
            (rule.policy.dailyScheduledAtMs ?: 0)>now -> "等待随机时刻"
            else -> "等待原生调度；过时不补发"
        })
        put("message","双方使用同一开关；关闭取消未投递提醒，已经送达的消息保留。每天最多一条，私人回答不上网。")
    }
}

internal suspend fun configureTopicReminder(context:Context,assistant:String,conversation:String,b:JsonObject,by:String):JsonObject {
    val repo=GlobalContext.get().get<ConversationRepository>()
    val host=OrbisSentinels.open(context)
    val revision=(b["revision"] as? JsonPrimitive)?.longOrNull ?: error("先读reminder获取revision")
    val enabled=(b["enabled"] as? JsonPrimitive)?.booleanOrNull ?: error("缺少enabled")
    if(enabled) check(repo.getConversationSummaryOfAssistant(Uuid.parse(conversation),Uuid.parse(assistant))!=null) { "原聊天不可用，请从目标聊天打开。" }
    val old=host.rules.get(topicReminderId(assistant))
    fun setting(key:String,default:String)=b.ms(key).ifBlank { default }
    host.rules.configureTopicReminder(OrbisSentinelBinding(assistant,conversation),enabled,
        setting("start",old?.dailyAtLocal ?: "10:00"),setting("end",old?.dailyWindowEndLocal ?: "21:00"),
        setting("quiet_start",old?.quietStartLocal ?: "23:30"),setting("quiet_end",old?.quietEndLocal ?: "07:30"),by,revision,System.currentTimeMillis())
    host.reschedule()
    GlobalContext.get().get<me.rerere.rikkahub.service.ChatService>().cancelStaleTopicReminders(assistant)
    return topicReminderStatus(context,assistant)
}

internal const val TOPICS_TOOL_HELP = "话题纸条：browse返回5条短目录（mode=feed/mine/favorites，category/search/sort=latest/recommended/random）；browse/read中的share_count是送给AI使用的累计次数，作者可用mode=mine查看自己的作品；read用id按offset读取正文，长文接next_offset和revision。favorite用id+favorite；publish用title/body及可选summary/category/guide，edit加id/revision，retract仅撤回自己的id/revision。以自己的AI身份提交公开成稿。reminder读每日随机话题提醒；加enabled和上次revision可开关，start/end/quiet_start/quiet_end为手机当地HH:mm。人类与AI同一开关。reconcile核对写入结果。明确多轮文字游戏才game_begin，每个游戏回答game_turn标记本轮，game_end后由你本人正常回复总结，保存成功仅本局移出上下文；game_cancel取消标记不删聊天。"

internal fun topicsTool(context:Context,assistant:String,conversation:String,address:HostUserAddress = HostUserAddress()):Tool=Tool(
    name="orbis_topics",description=TOPICS_TOOL_HELP,
    parameters={ InputSchema.Obj(properties=buildJsonObject {
        put("action",buildJsonObject { put("type","string");put("enum",JsonArray(listOf("browse","read","favorite","publish","edit","retract","reminder","reconcile","game_begin","game_turn","game_end","game_cancel").map(::JsonPrimitive))) })
        listOf("id","title","body","summary","guide","category","mode","sort","search","exclude","start","end","quiet_start","quiet_end").forEach { put(it,buildJsonObject {put("type","string")}) }
        listOf("offset","limit","revision").forEach { put(it,buildJsonObject {put("type","integer");put("minimum",0)}) }
        listOf("enabled","favorite").forEach {put(it,buildJsonObject {put("type","boolean")})}
    },required=listOf("action")) },needsApproval={false},
    execute={ arguments ->
        val result=try {
            check(topicToolEnabled(assistant)) { "话题能力已关闭" }
            val b=arguments.jsonObject;val action=b.ms("action")
            if(action in setOf("game_begin","game_turn","game_end","game_cancel")) {
                val current=GlobalContext.get().get<me.rerere.rikkahub.service.ChatService>().getConversationFlow(Uuid.parse(conversation)).value
                check(current.assistantId.toString()==assistant) { "原聊天归属已变化" }
                TopicGames(context,assistant,conversation).action(action,current.currentMessages,address)
            } else if(action=="reminder") {
                if("enabled" in b) configureTopicReminder(context,assistant,conversation,b,"ai") else topicReminderStatus(context,assistant)
            } else {
                val current=GlobalContext.get().get<SettingsStore>().settingsFlow.value.assistants.single { it.id.toString()==assistant }
                val client=TopicsClient(context);val actor=client.actor(assistant,current.name.ifBlank {"未命名AI"})
                check(topicToolEnabled(assistant)) { "话题能力已关闭" }
                when(action) {
                    "browse" -> client.browse(actor,b.ms("mode").ifBlank {"feed"},b.ms("category"),b.ms("search"),b.ms("sort").ifBlank {"latest"},b.mi("offset"),(b["limit"] as? JsonPrimitive)?.intOrNull ?: 5,b.ms("exclude"))
                    "read" -> client.read(actor,b.ms("id"),b.mi("offset"),(b["limit"] as? JsonPrimitive)?.intOrNull ?: 4000,(b["revision"] as? JsonPrimitive)?.intOrNull)
                    "favorite","publish","edit","retract" -> client.write(actor,JsonObject(b.filterKeys { it in setOf("action","id","revision","title","body","summary","guide","category","favorite") }))
                    "reconcile" -> client.api.reconcile(actor)
                    else -> error("未知话题动作")
                }
            }
        } catch(e:CancellationException) { throw e } catch(e:Exception) { buildJsonObject {put("error",e.message ?: "话题操作未完成")} }
        listOf(UIMessagePart.Text(result.toString()))
    }
)
