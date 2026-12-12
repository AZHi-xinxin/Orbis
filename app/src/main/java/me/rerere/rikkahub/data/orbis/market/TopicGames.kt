package me.rerere.rikkahub.data.orbis.market

import android.content.Context
import me.rerere.ai.ui.HostUserAddress
import android.util.AtomicFile
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveStore
import me.rerere.rikkahub.data.ai.GenerationTerminalEvidence
import me.rerere.rikkahub.data.ai.matchesGenerationTerminalEvidence

internal fun topicRoundMessages(messages:List<UIMessage>,users:Set<String>,summaryId:String):List<UIMessage> {
    var included=false
    return messages.takeWhile {it.id.toString()!=summaryId}.filter {m ->
        if(m.role==MessageRole.USER) included=m.id.toString() in users && m.orbisEvent==null
        included
    }
}

/** Mark explicit game turns. Ordinary discussion never starts or expands a round. */
internal class TopicGames(private val context:Context,private val assistant:String,private val conversation:String) {
    private val file=File(context.filesDir,"orbis-topic-rounds/${UUID.fromString(assistant)}/${UUID.fromString(conversation)}.json")
    private fun read():JsonObject?=if(file.exists())Json.parseToJsonElement(AtomicFile(file).readFully().decodeToString()).jsonObject else null
    private fun save(value:JsonObject)=marketAtomic(file,value.toString().toByteArray())
    fun action(action:String,messages:List<UIMessage>,address:HostUserAddress = HostUserAddress()):JsonObject=synchronized(lock) {
        val old=read()
        if(action=="game_cancel") {AtomicFile(file).delete();return@synchronized buildJsonObject {put("cancelled",true);put("history_unchanged",true)}}
        val user=requireTopicHumanTurn(messages,address)
        val base=if(action=="game_begin") {
            check(old==null) {"已有文字游戏，请先结束或取消"}
            buildJsonObject {put("id",UUID.randomUUID().toString());put("users",JsonArray(emptyList()))}
        } else checkNotNull(old) {"先明确开始多轮文字游戏 game_begin"}
        check(base.ms("state")!="ending") {"正在等待原AI总结完成"}
        val users=(base["users"]?.jsonArray.orEmpty().map {it.jsonPrimitive.content}+user.id.toString()).distinct()
        val result=buildJsonObject {
            base.forEach { (k,v)->put(k,v) };put("users",JsonArray(users.map(::JsonPrimitive)))
            put("state",if(action=="game_end")"ending" else "playing")
            if(action=="game_end") {put("end_user",user.id.toString());put("before_summary",JsonArray(messages.map {JsonPrimitive(it.id.toString())}))}
        }
        save(result)
        buildJsonObject {put("round",result.ms("id"));put("state",result.ms("state"));put("marked_turns",users.size)
            put("message",if(action=="game_end")"接下来由你本人用普通回复总结这局。真实完成并保存后，只有明确标记的本局轮次移出上下文；失败保留。" else "本轮已标记。下一次游戏回答用 game_turn；普通闲聊不要标记。结束用 game_end，取消用 game_cancel。")}
    }
    fun awaitingSummary(messages:List<UIMessage>):Boolean=synchronized(lock) {
        val state=read() ?: return@synchronized false
        state.ms("state")=="ending" && messages.lastOrNull {it.role==MessageRole.USER}?.id?.toString()==state.ms("end_user")
    }
    fun completed(messages:List<UIMessage>,proof:GenerationTerminalEvidence)=synchronized(lock) {
        val state=read() ?: return@synchronized
        if(state.ms("state")!="ending" || messages.lastOrNull {it.role==MessageRole.USER}?.id?.toString()!=state.ms("end_user"))return@synchronized
        val summary=messages.lastOrNull()?.takeIf {it.finishedAt!=null && matchesGenerationTerminalEvidence(proof,it,proof.contextEpoch) && proof.text.isNotBlank()} ?: return@synchronized
        save(JsonObject(state+mapOf("completed_summary" to JsonPrimitive(summary.id.toString()),"proof" to buildJsonObject {
            put("message",proof.messageId);put("epoch",proof.contextEpoch);put("text",proof.text);put("digest",proof.tailDigest)
        })))
    }
    fun commit(messages:List<UIMessage>,epoch:Long=0)=synchronized(lock) {
        val state=read() ?: return@synchronized
        val summary=messages.singleOrNull {it.id.toString()==state.ms("completed_summary")} ?: return@synchronized
        val p=state["proof"]?.jsonObject ?: return@synchronized
        val proof=GenerationTerminalEvidence(p.ms("message"),p["epoch"]!!.jsonPrimitive.long,p.ms("text"),p.ms("digest"))
        if(!matchesGenerationTerminalEvidence(proof,summary,epoch)) return@synchronized
        val archives=TabletopArchiveStore(context)
        if(!archives.enabled()) { AtomicFile(file).delete();return@synchronized }
        val users=state["users"]?.jsonArray.orEmpty().map {it.jsonPrimitive.content}.toSet()
        val source=topicRoundMessages(messages,users,summary.id.toString())
        if(archives.saveTopicRound(assistant,conversation,state.ms("id"),source,summary)) AtomicFile(file).delete()
    }
    companion object {private val lock=Any()}
}

internal fun requireTopicHumanTurn(messages:List<UIMessage>,address:HostUserAddress = HostUserAddress()):UIMessage {
    val user=messages.lastOrNull {it.role==MessageRole.USER} ?: error("当前没有${address.human}游戏轮次")
    check(user.orbisEvent==null) {"请在${address.human}明确开始或继续文字游戏的回合使用，自动提醒不能当作${address.human}游戏回答。"}
    return user
}
