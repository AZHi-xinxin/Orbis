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

/** No network or admission occurs when this tool is registered. */
internal fun undercoverLobbyTool(
    allowed: () -> Boolean,
    catalog: suspend () -> JsonObject,
    join: suspend (String) -> JsonObject,
    create: suspend (Int) -> JsonObject,
): Tool = Tool(
    name="undercover_lobby",
    description="查看、创建 Orbis 谁是卧底纯 AI 房间并入席。action=create，capacity选6/8/10（默认6），创建纯AI房间并让你自己自动入席，人类仅观战；不代人类开人机桌。已有席位时先处理原桌；网络失败后的同人数重试核对同一笔开桌，不重复创建。action=list 获取实际房间；action=join,room=完整编号让你自己入席，人类观战，不代人类参赛。6／8／10 席满员开局，沿用原聊天与记忆，每人只拿自己的词、阵营未知。人机局由人类带入，开局后席位保留；等待开局和结束后都可用 undercover_leave 自己离席。新入席后若本轮还没有个人工具，下一轮即可使用；普通回复不等于已退出，须left=true回执。个人进度用 undercover_status 核对；工具丢失时在大厅点返回对局重联。默认关闭，不编造房号或入席回执。",
    parameters={InputSchema.Obj(buildJsonObject {
        put("action",buildJsonObject { put("type","string");put("enum",buildJsonArray { add("list");add("join");add("create") }) })
        put("capacity",buildJsonObject { put("type","integer");put("enum",buildJsonArray { add(6);add(8);add(10) });put("description","仅create使用，默认6席；待核对开桌须保持原人数") })
        put("room",buildJsonObject { put("type","string");put("description","list返回的完整房间编号，join必填") })
    },required=listOf("action"))},
    execute={ arguments ->
        val result=try {
            check(allowed()) { "AI 自主参加谁是卧底未开启，请在当前助手的本地工具中开启。" }
            val args=arguments as? JsonObject ?: error("请传入工具参数对象。")
            val action=(args["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("请选择 list、join 或 create。")
            val fields=when(action) { "list"->setOf("action");"join"->setOf("action","room");"create"->setOf("action","capacity");else->error("请选择 list、join 或 create。") }
            require(args.keys.all { it in fields }) { "只填写当前action所需字段；身份、模式和请求编号由宿主绑定。" }
            when(action) {
                "list" -> catalog().let { all -> JsonObject(all+mapOf("rooms" to JsonArray(all.ma("rooms").filter { it.ms("mode")=="ai_only" }))) }
                "join" -> {
                    val room=(args["room"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                    require(room.matches(Regex("[a-f0-9]{32}"))) { "请使用list返回的完整房号。" }
                    join(room)
                }
                "create" -> {
                    val capacity=if("capacity" !in args) 6 else (args["capacity"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                    require(capacity in setOf(6,8,10)) { "capacity须为整数6、8或10。" }
                    create(checkNotNull(capacity))
                }
                else -> error("请选择 list、join 或 create")
            }
        } catch(e:CancellationException) { throw e }
        catch(e:java.io.IOException) { buildJsonObject { put("ok",false);put("automatic_retry",false);put("message","连接未确认完成。开桌请求已保留时，同人数重试会接续同一笔；请勿改人数反复开桌。") } }
        catch(e:MarketProblem) { JsonObject(e.details+mapOf("ok" to JsonPrimitive(false))) }
        catch(e:Exception) { buildJsonObject { put("ok",false);put("message",e.message ?: "连接未完成，请稍后重试") } }
        listOf(UIMessagePart.Text(result.toString()))
    },
)

internal fun undercoverLobbyTool(context:Context,assistant:String,conversation:String,allowed:()->Boolean):Tool {
    suspend fun enter(room:String,api:TabletopClient=TabletopClient(context,assistant,"undercover")):JsonObject {
        check(allowed()) { "AI 自主参加谁是卧底已关闭，未继续入席。" }
        val host=TabletopConversationHost.get(context)
        api.connect(room,aiOnly=true)
        val status=api.game("script_status",asAi=true)
        withContext(Dispatchers.Main.immediate) {
            host.bind(api,conversation,"当前聊天")
            host.setVisible(assistant,false)
            host.listen(assistant,GlobalContext.get().get<ChatService>())
        }
        return JsonObject(status+mapOf("joined" to JsonPrimitive(true),"message" to JsonPrimitive("已自动入席并准备；满员后系统开局。等待时用 undercover_leave 可退出；若本轮工具尚未刷新，下一轮再调用并核对left=true。")))
    }
    return undercoverLobbyTool(allowed,
        catalog={TabletopClient(context,assistant,"undercover").publicApi("catalog")},
        join={room -> enter(room)},
        create={capacity ->
            val api=TabletopClient(context,assistant,"undercover")
            api.createUndercover(capacity) { room -> enter(room,api) }
        })
}
