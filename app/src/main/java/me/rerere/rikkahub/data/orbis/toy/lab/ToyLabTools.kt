package me.rerere.rikkahub.data.orbis.toy.lab

import me.rerere.ai.ui.HostUserAddress
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

internal const val TOY_LAB_GUIDE = "北斗导航→工具娱乐→蓝牙Toy→自定义设备调试台，与原直连平行。人类点扫描、选择自己的设备，只读检查后可自行试调、选择是否记录。档案页打开‘允许当前助手读取并配置’才给所属AI注册toy_lab工具（开启时若空闲会保持蓝牙连接，离开调试台回聊天也会保留待命连接）。AI可以读取已分享通道/方案/本人观察，安装修改声明式方案，重连本人已选设备，按明确动作/版本/时长请求控制，暂停输出或紧急停止。支持直接install或导入信道台JSON（profileSchema=story-device-ctrl/1）以及纯分享方案JSON（自动忽略无害profileSchema元信息字段，严格按当前设备通道校验）。方案字段为name/model/firmware/protocol/source/actions[{id,label,packet:{service,characteristic,hex,mode},meaning,params?:[{name,label,byteIndex,min,max,defaultValue,step}]}]/handshake[packet]/notifications[{service,characteristic}]/stopMethod/stop/stopPackets/repeatMs/maxRunSeconds/notes；mode为response或no_response，hex为完整1–64字节基准包，params仅允许在声明的byteIndex上按min..max整数范围替换（如0–255连续强度或模式/档位，run时通过params对象传参），stopPackets支持多路设备全部停止包。单次安全试调模式：未知/导入方案最多10秒，每次结束自动发停包并断开。正式持续控制模式：人类在本机试调并保存「有反应+确认已停」观察记录后，可在档案页开启「持续控制模式」；开启后支持记住本次连接授权、seconds=0持续运行、连续切换动作不断开蓝牙，可用action=pause发停包并保持连接，toy_lab_stop随时紧急停止并断开。硬件固件或通道变化或重开App后需重新确认。"

internal fun buildToyLabTools(context: Context, owner: String, controller: ToyLabController = ToyLabController.get(context), address: HostUserAddress = HostUserAddress()): List<Tool> {
    val grant = controller.approvalScope(owner) ?: return emptyList()
    val selection = controller.selectionScope()
    val continuousMode = controller.state.value.continuousEnabled && controller.state.value.latestVerified && controller.canEnableContinuousMode()
    fun current() = controller.approvalScope(owner) == grant
    val props = buildJsonObject {
        put("action",buildJsonObject { put("type","string"); put("enum",JsonArray(listOf("guide","status","install","connect","run","pause").map(::JsonPrimitive))) })
        put("profile",buildJsonObject { put("type","object"); put("description","install使用完整声明式方案；先查询guide。不会执行代码。") })
        put("expected_revision",buildJsonObject { put("type","integer"); put("description","install/run必填，当前已读取的方案版本；首次安装填0") })
        put("action_id",buildJsonObject { put("type","string"); put("description","run使用方案中的确切动作ID") })
        put("params",buildJsonObject { put("type","object"); put("description","可选；当所选动作声明了 params（如强度/模式/档位字节范围）时传入对应整数值，超出声明范围会被拒绝") })
        put("seconds",buildJsonObject { put("type","integer"); put("minimum",0); put("maximum",300); put("description","运行时长（秒）；持续控制模式下传0表示持续运行直到切换动作或停止") })
    }
    return listOf(
        Tool(name = "toy_lab",description = "自定义蓝牙设备调试台与持续控制。guide/status读取用法与状态，install安装方案，connect重连已选设备，run按方案动作运行（持续模式下切档不断连，seconds=0持续运行），pause发停包但保持蓝牙连接。",
            parameters = { InputSchema.Obj(props,required = listOf("action")) },
            needsApproval = { (it as? JsonObject)?.get("action")?.jsonPrimitive?.contentOrNull == "run" },
            hostApproval = HostToolApproval(
                stableId = "toy_lab",
                revision = if (continuousMode) "$grant:continuous" else grant,
                label = if (continuousMode) "已验证自定义设备的持续控制" else "已分享设备的单次试调",
                rememberable = continuousMode,
            ),
            isApprovalCurrent = ::current,
            execute = { rawInput ->
                val result = try {
                    val input = rawInput.jsonObject
                    check(current()) { "${address.human}已收回授权或更换设备。" }
                    require(input.keys.all { it in setOf("action","profile","expected_revision","action_id","params","seconds") })
                    val archive = controller.sharedArchive(owner) ?: error("没有已分享档案")
                    fun revision(): Int = input["expected_revision"]?.jsonPrimitive?.takeUnless { it.isString }?.intOrNull ?: error("expected_revision必须是整数")
                    when(input["action"]?.jsonPrimitive?.content) {
                        "guide" -> address.template(TOY_LAB_GUIDE)
                        "status" -> buildJsonObject {
                            put("connected",controller.state.value.connected); put("busy",controller.runState.value.busy)
                            put("continuous_mode",controller.state.value.continuousEnabled && controller.state.value.latestVerified)
                            put("verified_locally",controller.state.value.latestVerified)
                            put("running_action",controller.runState.value.takeIf { it.busy }?.trial?.actionId?.let(::JsonPrimitive) ?: JsonNull)
                            put("archive",ToyLabJson.encodeToJsonElement(archive))
                            put("last_trial",controller.runState.value.trial?.let { ToyLabJson.encodeToJsonElement(it) } ?: JsonNull)
                            put("physical_state_verified",false)
                        }.toString()
                        "install" -> {
                            check(revision() == (archive.latest()?.revision ?: 0)) { "方案版本已改变，请重新读status。" }
                            val profile = decodeLabProfile((input["profile"] ?: error("缺少profile")).jsonObject, archive.report)
                            controller.install(profile,owner,revision())
                            buildJsonObject { put("ok",true); put("revision",controller.state.value.archive!!.latest()!!.revision); put("device_started",false) }.toString()
                        }
                        "connect" -> { controller.reconnect(owner); buildJsonObject {
                            put("ok",controller.state.value.connected); put("message",controller.state.value.message); put("device_started",false)
                        }.toString() }
                        "run" -> {
                            val seconds = input["seconds"]?.jsonPrimitive?.takeUnless { it.isString }?.intOrNull ?: error("seconds必须是整数")
                            val rawParams = input["params"]?.let { el ->
                                val obj = el as? JsonObject ?: error("params必须是对象")
                                obj.entries.associate { (k, v) ->
                                    val intVal = (v as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                                        ?: error("参数 $k 必须是整数")
                                    k to intVal
                                }
                            }.orEmpty()
                            val trial = controller.start(
                                input["action_id"]?.jsonPrimitive?.content ?: error("缺少action_id"),
                                seconds, owner, grant, revision(), rawParams,
                            )
                            val activeContinuous = controller.state.value.continuousEnabled && controller.state.value.latestVerified
                            buildJsonObject {
                                put("accepted",true); put("trial_id",trial.id); put("continuous_mode",activeContinuous)
                                if (trial.params.isNotEmpty()) {
                                    put("params", JsonObject(trial.params.mapValues { JsonPrimitive(it.value) }))
                                }
                                put("physical_state_verified",false)
                                put("next", if (activeContinuous) "持续控制已发送，切档可直接再次 run 或用 pause 停止输出。" else "等待status回执；请${address.human}观察。")
                            }.toString()
                        }
                        "pause" -> {
                            controller.pauseOutput(owner, grant)
                            buildJsonObject { put("ok",true); put("connected",controller.state.value.connected); put("physical_state_verified",false); put("message","已发送停止指令，蓝牙保持连接待命。") }.toString()
                        }
                        else -> error("未知action")
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    buildJsonObject { put("ok",false); put("error",toyLabHostFailureText(e.message?.take(500), address)) }.toString()
                }
                listOf(UIMessagePart.Text(result))
            }),
        Tool(name = "toy_lab_stop",description = "紧急停止自定义调试台当前运行并断开蓝牙连接。",
            parameters = { InputSchema.Obj(buildJsonObject {}) },needsApproval = { false },
            execute = {
                // An old assistant cannot stop a replacement assistant's session.
                val allowed = controller.selectionScope() == selection && (controller.state.value.sharedWith == owner || controller.state.value.sharedWith == null)
                if (allowed) controller.stop()
                listOf(UIMessagePart.Text(buildJsonObject { put("ok",allowed); put("physical_state_verified",false); put("message",if (allowed) controller.runState.value.message else "设备授权已改变，未执行。") }.toString()))
            }),
    )
}

/** Only this fixed controller permission error is host prose; all other returned text remains literal. */
internal fun toyLabHostFailureText(message: String?, address: HostUserAddress): String = when (message) {
    "人类尚未将此设备交给当前AI。" -> "${address.human}尚未将此设备交给当前AI。"
    else -> message ?: "操作失败"
}
