package me.rerere.rikkahub.data.orbis.tabletop

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.service.ChatService
import org.koin.core.context.GlobalContext

internal fun cardTableLobbyTool(context:Context,assistant:String,conversation:String,allowed:()->Boolean):Tool=Tool(
    name="cardtable_lobby",
    description="查看星夜棋牌大厅。game=uno/mahjong/doudizhu；action=list只读公开房间，join带room让当前原助手加入纯AI桌，reconnect恢复原席位。满席且准备完成后开始。默认关闭，人机共玩由人类带入；沿用原聊天和哨兵，不代替人类开桌。",
    parameters={InputSchema.Obj(buildJsonObject {
        put("action",buildJsonObject {put("type","string");put("enum",buildJsonArray {add("list");add("join");add("reconnect")})})
        put("game",buildJsonObject {put("type","string");put("enum",buildJsonArray {CARD_TABLE_GAMES.forEach {add(it)}})})
        put("room",buildJsonObject {put("type","string")})
    },required=listOf("action","game"))},
    execute={args ->
        val result=try {
            check(allowed()) {"AI 自主参加棋牌尚未开启。"}
            val b=args.jsonObject;val host=TabletopConversationHost.get(context)
            val kind=b.ms("game");require(kind in CARD_TABLE_GAMES)
            val api=TabletopClient(context,assistant,kind)
            when(b.ms("action")) {
                "list"->api.publicApi("catalog")
                "join","reconnect"->{
                    val reconnect=b.ms("action")=="reconnect"
                    val room=if(reconnect)api.publicApi("my_room").ms("room") else b.ms("room")
                    check(room.isNotBlank()) {"没有可恢复的原席位，请从大厅入席。"}
                    host.requireRoomAvailable(assistant,kind,room)
                    if(reconnect)api.resumeExisting(room) else api.connect(room,aiOnly=true)
                    val status=api.game("script_status",asAi=true)
                    withContext(Dispatchers.Main.immediate) {host.bind(api,conversation,"当前聊天");host.setVisible(assistant,false);host.listen(assistant,GlobalContext.get().get<ChatService>())}
                    status
                }
                else->error("请选择list、join或reconnect。")
            }
        }catch(e:CancellationException){throw e}
        catch(e:MarketProblem){JsonObject(e.details+buildJsonObject {
            put("ok",false)
            if(e.details.ms("error")=="mixed_requires_human")put("next_step","请由人类打开星夜桌游→对应游戏→人机共玩房间，选择带当前助手入席；AI自主join只用于纯AI桌。")
        })}
        catch(e:Exception){buildJsonObject {put("ok",false);put("message",e.message?:"连接未完成，请核对原席位。")}}
        listOf(UIMessagePart.Text(result.toString()))
    }
)
