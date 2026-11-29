package me.rerere.rikkahub.data.orbis.tabletop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.OrbisInboxState
import me.rerere.rikkahub.data.orbis.market.*

/** Restoring a listener must reuse a completed summary, including after inbox cleanup. */
internal fun tabletopEndingReceipt(state:OrbisInboxState,assistant:String,room:String,phase:Int):Pair<String,Int>? =
    (state.events.asSequence()+state.historyReceipts.asSequence().map {it.event})
        .filter {it.assistantId==assistant && it.source.startsWith("tabletop.") &&
            it.eventId.startsWith("$room:ended:$phase:") && it.eventId.split(':').size==4}
        .maxByOrNull {it.receivedAt}?.let {it.id to (it.eventId.substringAfterLast(':').toIntOrNull() ?: 0)}

/** Whitelist public action fields. Never copy a server's arbitrary payload or hidden hand. */
internal fun cardTablePublicRecap(status:JsonObject,events:List<JsonObject>,complete:Boolean):String {
    val names=status.ma("actors").associate {it.ms("id") to it.ms("name").take(40)}
    val colors=mapOf("red" to "红","yellow" to "黄","green" to "绿","blue" to "蓝")
    val actions=mapOf("play" to "出牌","draw" to "摸牌","keep" to "保留摸牌并过","color" to "选色",
        "bid" to "叫分","pass" to "不出","discard" to "弃牌","chi" to "吃","peng" to "碰","gang" to "杠","win" to "和牌")
    val rows=events.filter {it.ms("kind")=="play" && it.ms("action") in actions}.takeLast(24).map {e ->
        buildString {
            append("#${e.mi("seq")} ${names[e.ms("actor")] ?: "玩家"}：${actions[e.ms("action")]}")
            (e["card"] as? JsonObject)?.ms("label")?.take(30)?.let {append(" $it")}
            // Only played cards are public; never read hands, stock, or drawn card identities.
            if(e.ms("action")=="play") (e["cards"] as? JsonArray)?.take(20)?.let {cards ->
                append(" "+cards.mapNotNull { (it as? JsonPrimitive)?.content?.take(8) }.joinToString("、"))
            }
            if(e.ms("action")=="draw")append(" ${e.mi("count")}张")
            colors[e.ms("color")]?.let {append("，当前颜色$it")}
            if(e.containsKey("penalty_count"))append("，下家罚摸${e.mi("penalty_count")}张")
            if(e.mb("uno"))append("，UNO")
        }
    }
    return if(rows.isEmpty())"公开行动摘要暂不可用；仅依据已见记录总结，不补写未知过程。"
        else "公开行动摘录（${if(complete && events.count {it.ms("kind")=="play"}<=24) "已读记录" else "部分记录，非完整复盘"}，最多24条）：\n"+rows.joinToString("\n")
}

internal suspend fun cardTableEndingWithRecap(api:TabletopGameApi,status:JsonObject):JsonObject {
    val events=mutableListOf<JsonObject>();var cursor=0;var complete=false
    // A failing recap must never hold up the result notification. No model request here.
    try { withTimeoutOrNull(4000) {
        repeat(6) {
            val page=api.endingPublicEvents(cursor)
            events.addAll(page.ma("items"))
            val next=page.mi("next_cursor")
            if(!page.mb("has_more")){complete=true;return@withTimeoutOrNull}
            if(next<=cursor)return@withTimeoutOrNull
            cursor=next
        }
    } } catch(cancel:CancellationException){throw cancel} catch(_:Exception){ /* Result still delivered. */ }
    return JsonObject(cardTableEndingSnapshot(status)+("public_recap" to JsonPrimitive(cardTablePublicRecap(status,events,complete))))
}

internal fun tabletopDeadlineNotice(status:JsonObject):String {
    val deadline=(status["deadline"] as? JsonPrimitive)?.doubleOrNull ?: return ""
    val server=(status["server_time"] as? JsonPrimitive)?.doubleOrNull ?: return ""
    if(deadline<=0 || !deadline.isFinite() || !server.isFinite())return ""
    val remaining=kotlin.math.ceil(deadline-server).toLong().coerceAtLeast(0)
    return "通知取样时剩余约${remaining}秒；服务端截止时间戳${deadline.toLong()}秒（从牌桌回合开始计时，不从收到提醒计时）。实际行动前须status核对，过期不提交旧动作。"
}

internal fun scriptEndingSnapshot(status:JsonObject)=buildJsonObject {
    for(k in listOf("id","room","mode","self","stage","phase_version","phase","ending_reason"))status[k]?.let {put(k,it)}
    put("game_kind","tabletop");put("source","saved_game_result");put("wake",false)
    put("script",buildJsonObject {put("title",(status["script"] as? JsonObject)?.ms("title").orEmpty().take(160))})
}

internal class ScriptEndingApi(override val assistantId:String,override val room:String,status:JsonObject):TabletopGameApi {
    override val latestStatus=scriptEndingSnapshot(status)
    override fun pending(asAi:Boolean)=false
    override suspend fun roleImage(name:String):String=error("本局已结束")
    override suspend fun game(path:String,body:JsonObject?,params:Map<String,String>,asAi:Boolean)=
        if(body==null)latestStatus else buildJsonObject {put("ok",false);put("message","本局已结束，原聊天和已保存结果保留。")}
}
