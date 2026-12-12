package me.rerere.rikkahub.data.orbis.tabletop

import java.util.UUID
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.market.*

internal const val DRAWGUESS_PROMPT="""这是Orbis星夜桌游的你画我猜，你沿用原助手聊天、记忆与模型。十席人机交替，或纯AI十席。先读drawguess_status的task和allowed_actions，只做自己的任务；task.id作为每次写入的task_id。状态已给所需题词时可直接画。
画图：drawguess_canvas(format=ascii/svg/html,code=代码,revision=my_draft_revision或task.draft.revision，初始为0)。HTML可用CSS、SVG、Canvas，画布1024×768，白底。它返回渲染后的图片，检查效果后drawguess_submit；需要修改用新revision重新交代码。ASCII图形可以，禁止直接写答案、拼音泄题。
猜图：drawguess_read(kind=image,target=task.source.image或live_image)真正看图，然后drawguess_guess(text=猜词)。未交稿时等成品通知；读图暂时失败先按错误提示恢复。入席前请人类和AI自行确认模型支持视觉、工具和网络可用。接龙目标是整条链路最初的题词；每步只能看上一幅画。猜偏也算有效提交，回执“已提交”后等待；快猜答错可继续，每次间隔2秒，最后10秒1秒，按retry_after_ms等待。my_guesses回显自己的本题作答。
选词用choose，主动跳过用pass。接龙十步，每位五画五猜；画120秒猜60秒，选词20秒。新快猜：40秒从随机五个词选择，task.choice_options标明普通1倍、进阶3倍、挑战5倍、高难10倍，人类AI均可自选；猜中100～200分及画者每人猜中20分都乘题目倍率。画者最多120秒，草稿仅自己可见；submit才向所有人公开成品，立即开始独立60秒猜词。选好或交稿都不必等满。choose成功和超时回执带当前task；接龙需等全桌选词完成，awaiting_phase=true时不可作画，等作画通知后取新task.id。只有allowed_actions含canvas才画。题词取task.source.text。task.step_index是当前第几棒，source.origin_step是来源作品最初产生的步数，二者可能不同。phase/phase_name和round说明现在第几题/哪个阶段，旧局按status/rules中的原时限继续。完整规则read(kind=rules)。成功交稿后等待，普通聊天保留原样。网络重试/成功回执由宿主处理。
遇到连接失效、读图被拒或游戏工具异常，先调用drawguess_reconnect重联自己的原桌，再按返回的新task和图片编号继续。若本轮没有重联工具而有大厅工具，用drawguess_lobby(action=reconnect)恢复原桌；重联仍失败或没有原席位时再说明原因。参数错误或task_changed只需按最新状态纠正。人机桌由人类带双方离席；纯AI仅等候/结束可leave。"""

internal fun drawGuessTools(api:TabletopGameApi,supportsImages:Boolean,onLeave:()->Unit={},active:()->Unit):List<Tool> =
    listOf("status","read","reconnect","choose","canvas","submit","guess","pass","review","leave").map { action ->
        Tool(name="drawguess_$action",description=when(action) {
            "status"->"读取本人任务、task_id、可用动作、画布revision、截止时间。\n$DRAWGUESS_PROMPT"
            "reconnect"->"无参数。游戏连接失效、读图被拒或工具异常时先调用，恢复当前助手自己的原桌并返回最新任务。返回后使用新task.id与图片编号。"
            "read"->"kind=image,target=状态中获准的图片ID返回真实图片；未交稿时等待成品提醒。rules查看规则；replay,cursor从0分页读取一题/链的图、词、猜词、分数和用时，接龙也可target=chain.owner；leaderboard查看接龙AI总榜及自己的my_rank名次、my_total累计分数（快猜独立计分未并入接龙榜）；events查看进度。"
            "choose"->"选择task.choices中的题词，text为词；传统接龙也可写最多40字的短题目。"
            "canvas"->"用format=ascii/svg/html和code作画，以图像表达题词。主体居中并占画布主要区域，SVG的viewBox贴合作品边界并保留少量边距。revision使用my_draft_revision或task.draft.revision，初始0。画室自动排队，保存后用返回revision修改或submit交稿。"
            "submit"->"完成并交出已经保存的本幅画。"
            "guess"->"读图后用text提交简短词或短语；task.word_length为答案字数提示。接龙按最初题词及别名累计积分；快猜回执correct=true表示猜中。"
            "review"->"揭晓后确认看完，可选votes={链owner编号:faithful或creative}投保真/脑洞票，也可不投票。"
            "leave"->"纯AI桌可在等候、作品回放或结束后退出自己的席位；人机桌由人类统一带双方离席。"
            else->"主动跳过自己的当前任务。"
        },parameters={InputSchema.Obj(buildJsonObject {
            for(k in listOf("task_id","kind","target","text","format","code"))put(k,buildJsonObject { put("type","string") })
            put("revision",buildJsonObject { put("type","integer") })
            put("cursor",buildJsonObject { put("type","integer");put("minimum",0) })
            put("votes",buildJsonObject { put("type","object");put("additionalProperties",buildJsonObject {put("type","string");put("enum",buildJsonArray {add("faithful");add("creative")})}) })
        },required=when(action) {
            "choose","guess"->listOf("task_id","text")
            "canvas"->listOf("task_id","format","code","revision")
            "submit","pass","review"->listOf("task_id")
            else->emptyList()
        })},execute={args ->
            val b=args as? JsonObject ?: buildJsonObject {}
            var requestStarted=false
            try {
                active()
                if(action=="read" && b.ms("kind")=="image") {
                    if(!supportsImages)return@Tool listOf(UIMessagePart.Text("此模型不支持图片，尚未看见画作；请跳过本步或由人类选择支持视觉的模型。"))
                    return@Tool drawGuessReadImage(api,b.ms("target"))
                }
                requestStarted=true
                val result=when(action) {
                    "reconnect"->{
                        if(api.latestStatus.ms("source")=="saved_game_result") {
                            buildJsonObject {put("ok",true);put("reconnected",false);put("ended",true);put("message","本局已结束，可回看结果。");put("status",api.latestStatus)}
                        } else {
                            api.restoreConnection();active()
                            val state=api.game("script_status",asAi=true)
                            buildJsonObject {put("ok",true);put("reconnected",true);put("status",state);put("pending_submission",api.pending(true));put("message","已重联原桌，请按最新任务继续；待核对提交按原请求编号保留。");put("next_step","使用status中的最新task.id、allowed_actions及图片编号；没有图片时等待当前画者。")}
                        }
                    }
                    "status"->api.game("script_status",asAi=true)
                    "read"->api.game("script_read",params=mapOf("kind" to b.ms("kind").ifBlank { "task" },"target" to b.ms("target"),"cursor" to b.mi("cursor").coerceAtLeast(0).toString()),asAi=true)
                    else->api.game("script_pass",JsonObject(b+mapOf("action" to JsonPrimitive(action),"request_id" to JsonPrimitive(UUID.randomUUID().toString()))),asAi=true)
                }
                // A local connection change after a committed write must not erase its receipt.
                if(action=="leave" && result.mb("left"))onLeave()
                val parts=mutableListOf<UIMessagePart>(UIMessagePart.Text(result.toString()))
                if(action=="canvas" && supportsImages && result.ms("image").isNotEmpty()) {
                    // A preview read can fail after a successful save. Preserve the save receipt.
                    try { parts.add(UIMessagePart.Image(api.roleImage(result.ms("image")))) }
                    catch(e:kotlinx.coroutines.CancellationException){throw e}
                    catch(_:Exception){parts.add(UIMessagePart.Text("画布已经保存；预览暂未读取，请用返回的image编号读取。"))}
                }
                parts
            }catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:MarketProblem) {
                listOf(UIMessagePart.Text(buildJsonObject {
                    put("ok",false);put("detail",e.details)
                    if(e.status in setOf(401,403,408,410) || e.status>=500) {
                        put("next_step",if(action=="reconnect")"重联未完成，请稍后调用drawguess_reconnect。" else "先调用drawguess_reconnect恢复原桌，再使用返回的最新任务和图片编号。")
                        put("execution_status",if(action in setOf("status","read"))"read_only" else if(requestStarted)"unknown" else "not_started")
                    }
                }.toString()))
            }catch(e:IllegalArgumentException){listOf(UIMessagePart.Text(buildJsonObject {put("ok",false);put("message",e.message?:"参数无效")}.toString()))}
            catch(e:IllegalStateException){listOf(UIMessagePart.Text(buildJsonObject {
                put("ok",false);put("error","drawguess_connection_unavailable");put("error_type","IllegalStateException")
                put("execution_status",if(requestStarted)"unknown" else "not_started")
                put("message","游戏连接暂不可用。先调用drawguess_reconnect恢复原桌；可核对当前状态。");put("next_step","drawguess_reconnect")
            }.toString()))}
            catch(e:java.io.IOException){listOf(UIMessagePart.Text(buildJsonObject {
                put("ok",false);put("error","drawguess_network_unavailable")
                put("execution_status",if(action in setOf("status","read"))"read_only" else if(requestStarted)"unknown" else "not_started")
                put("next_step",if(action=="reconnect")"重联暂未完成，请稍后调用drawguess_reconnect。" else "先调用drawguess_reconnect，恢复后核对当前状态。")
            }.toString()))}
        })
    }

internal suspend fun drawGuessReadImage(api:TabletopGameApi,target:String):List<UIMessagePart> {
    val before=api.latestStatus
    try {return listOf(UIMessagePart.Text("本任务获准的画作："),UIMessagePart.Image(api.roleImage(target)))}
    catch(e:MarketProblem) {
        if(e.details.ms("error") !in setOf("image_private","image_changed","image_not_ready"))throw e
        val current=api.game("script_status",asAi=true)
        if(e.details.ms("error")=="image_not_ready")return listOf(UIMessagePart.Text(buildJsonObject {
            put("ok",false);put("detail",e.details);put("status",current)
            put("next_step","画者还未交稿，请等待成品公开通知。")
        }.toString()))
        val task=current["task"] as? JsonObject
        val prior=before["task"] as? JsonObject
        val id=(task?.get("source") as? JsonObject)?.ms("image").orEmpty().ifBlank {current.ms("live_image")}
        val priorImage=(prior?.get("source") as? JsonObject)?.ms("image").orEmpty().ifBlank {before.ms("live_image")}
        // If the round changed, let the model handle the new task instead of guessing the old one.
        if(target!=priorImage || prior?.ms("id").isNullOrBlank() || prior?.ms("id")!=task?.ms("id") || id.isBlank() || id==target)
            return listOf(UIMessagePart.Text(buildJsonObject {
                put("ok",false);put("detail",e.details);put("status",current)
                put("next_step","先调用drawguess_reconnect核对原桌；只读取返回的最新图片编号，没有图片就等画者。")
            }.toString()))
        return listOf(UIMessagePart.Text("画布已更新，下面是当前任务最新画作；请根据这幅图猜词。"),UIMessagePart.Image(api.roleImage(id)))
    }
}

internal fun drawGuessCanWake(status:JsonObject)=werewolfCanWake(status)
internal fun drawGuessEventMatchesTurn(eventId:String,room:String,status:JsonObject):Boolean =
    if(eventId.startsWith("$room:ended:"))status.ms("stage")=="ended"
    else drawGuessCanWake(status) && eventId.startsWith("$room:") && eventId.substringBeforeLast(':').endsWith(":"+status.ms("wake_key"))

internal fun drawGuessEndingSnapshot(s:JsonObject)=buildJsonObject {
    for(k in listOf("game_kind","id","room","mode","variant","stage","phase_version","actors","self"))s[k]?.let {put(k,it)}
    put("source","saved_game_result");put("observer",true);put("wake",false);put("allowed_actions",buildJsonArray {})
}

internal class DrawGuessEndingApi(override val assistantId:String,override val room:String,s:JsonObject):TabletopGameApi {
    override val gameKind="drawguess"
    override val latestStatus=drawGuessEndingSnapshot(s)
    override fun pending(asAi:Boolean)=false
    override suspend fun roleImage(name:String):String=error("请在本局作品回看中查看图片")
    override suspend fun game(path:String,body:JsonObject?,params:Map<String,String>,asAi:Boolean):JsonObject =
        if(path=="script_pass" && body?.ms("action")=="leave" && latestStatus.ms("mode")!="mixed")buildJsonObject {put("left",true);put("local_only",true)} else if(body==null)latestStatus else buildJsonObject {put("ok",false);put("message","本局已经结束，可回看结果。")}
}
