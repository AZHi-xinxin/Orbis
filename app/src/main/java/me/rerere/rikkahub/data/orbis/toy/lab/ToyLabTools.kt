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
import me.rerere.rikkahub.data.orbis.toy.OrbisToyController

internal const val TOY_LAB_GUIDE = "北斗导航→工具娱乐→蓝牙Toy→自定义设备调试台，与原直连平行（两者不能同时连蓝牙，调试台顶部可一键停止原直连切换）。人类点扫描、选择自己的设备，只读检查后可自行试调、选择是否记录。档案页打开‘允许当前助手读取并配置’才给所属AI注册toy_lab工具（开启时若空闲会保持蓝牙连接，离开调试台回聊天也会保留待命连接）。AI可以读取已分享通道/方案/本人观察，安装修改声明式方案，重连本人已选设备，按明确动作/版本/时长请求控制，暂停全部或单个通道输出，或紧急停止。支持直接install或导入信道台JSON（profileSchema=story-device-ctrl/1）以及纯分享方案JSON（自动忽略无害profileSchema元信息字段，严格按当前设备通道校验）。方案字段为name/model/firmware/protocol/source/actions[{id,label,channel?,packet:{service,characteristic,hex,mode},meaning,stopPackets?,params?:[{name,label,byteIndex,min,max,defaultValue,step}]}]/handshake[packet]/notifications[{service,characteristic}]/stopMethod/stop/stopPackets/repeatMs/maxRunSeconds/notes；mode为response或no_response，hex为完整1–64字节基准包，params仅允许在声明的byteIndex上按min..max整数范围替换（如0–255连续细调或模式/档位，run时通过params对象传参）。多路设备可为各路动作声明不同channel及各自独立stopPackets：持续控制模式下不同channel可并发运行，并可用action=pause加channel或action_id单独暂停其中一路（省略则暂停全部）。仅修改方案名称/备注/按钮显示名或meaning等说明元信息、不改动蓝牙指令包与参数范围时，install会保留既有本机验证与持续控制模式；若改动了指令包、通道、停包、参数范围或定时参数则需重新短试确认。单次安全试调模式：未知/导入方案最多10秒，每次结束自动发停包并断开。正式持续控制模式：人类在本机试调并保存「有反应+确认已停」观察记录后，可在档案页开启「持续控制模式」；开启后支持记住本次连接授权、seconds=0持续运行、连续细调切档不断开蓝牙，toy_lab_stop随时紧急停止全部通道并断开。若status返回write_uncertain=true表示上次蓝牙写入未收到系统确认、已主动断开防盲发，请人类先检查实体开关再重连。硬件固件或通道变化或重开App后需重新确认。"

private fun activeChannelsJson(channels: List<LabActiveChannel>): JsonArray = buildJsonArray {
    channels.forEach { ch ->
        add(buildJsonObject {
            put("channel", ch.channel)
            put("action_id", ch.actionId)
            put("label", ch.label)
            if (ch.params.isNotEmpty()) {
                put("params", JsonObject(ch.params.mapValues { JsonPrimitive(it.value) }))
            }
        })
    }
}

internal fun buildToyLabTools(context: Context, owner: String, controller: ToyLabController = ToyLabController.get(context), address: HostUserAddress = HostUserAddress()): List<Tool> {
    val grant = controller.approvalScope(owner) ?: return emptyList()
    val selection = controller.selectionScope()
    val continuousMode = controller.state.value.continuousEnabled && controller.state.value.latestVerified && controller.canEnableContinuousMode()
    fun current() = controller.approvalScope(owner) == grant
    val props = buildJsonObject {
        put("action",buildJsonObject { put("type","string"); put("enum",JsonArray(listOf("guide","status","install","connect","run","pause").map(::JsonPrimitive))) })
        put("profile",buildJsonObject { put("type","object"); put("description","install使用完整声明式方案；先查询guide。仅改名称/备注/标签等非指令元信息会保留已验证与持续模式。不会执行代码。") })
        put("expected_revision",buildJsonObject { put("type","integer"); put("description","install/run必填，当前已读取的方案版本；首次安装填0") })
        put("action_id",buildJsonObject { put("type","string"); put("description","run必填方案中的确切动作ID；pause可选传入以单独暂停该动作所属通道") })
        put("channel",buildJsonObject { put("type","string"); put("description","pause可选，单独暂停方案中声明的指定逻辑通道（须配置独立stopPackets）；省略则暂停全部输出") })
        put("params",buildJsonObject { put("type","object"); put("description","可选；当所选动作声明了 params（如0–255连续强度/模式/档位字节范围）时传入对应整数值，超出声明范围会被拒绝") })
        put("seconds",buildJsonObject { put("type","integer"); put("minimum",0); put("maximum",300); put("description","运行时长（秒）；持续控制模式下传0表示持续运行直到切换动作或停止") })
    }
    return listOf(
        Tool(name = "toy_lab",description = "自定义蓝牙设备调试台与持续控制。guide/status读取用法与状态，install安装方案（仅改说明元信息保留验证），connect重连已选设备，run按方案动作运行（持续模式下切档不断连、支持params细调与多channel并发，seconds=0持续运行），pause发停包但保持蓝牙连接（可传channel或action_id单独暂停一路）。",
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
                    require(input.keys.all { it in setOf("action","profile","expected_revision","action_id","channel","params","seconds") })
                    val archive = controller.sharedArchive(owner) ?: error("没有已分享档案")
                    fun revision(): Int = input["expected_revision"]?.jsonPrimitive?.takeUnless { it.isString }?.intOrNull ?: error("expected_revision必须是整数")
                    when(input["action"]?.jsonPrimitive?.content) {
                        "guide" -> address.template(TOY_LAB_GUIDE)
                        "status" -> {
                            val run = controller.runState.value
                            val uncertain = run.trial?.writeUncertain == true
                            buildJsonObject {
                                put("connected",controller.state.value.connected); put("busy",run.busy)
                                put("direct_toy_connected",OrbisToyController.get(context).state.value.connected)
                                put("continuous_mode",controller.state.value.continuousEnabled && controller.state.value.latestVerified)
                                put("verified_locally",controller.state.value.latestVerified)
                                put("running_action",run.takeIf { it.busy }?.trial?.actionId?.let(::JsonPrimitive) ?: JsonNull)
                                put("active_channels", activeChannelsJson(run.activeChannels))
                                put("write_uncertain", uncertain)
                                if (uncertain) {
                                    put("recovery_hint", "上次蓝牙写入未收到系统确认，已主动断开防止盲发；请${address.human}先检查设备实体开关确认已停，再调用 connect 重连。")
                                }
                                put("archive",ToyLabJson.encodeToJsonElement(archive))
                                put("last_trial",run.trial?.let { ToyLabJson.encodeToJsonElement(it) } ?: JsonNull)
                                put("physical_state_verified",false)
                            }.toString()
                        }
                        "install" -> {
                            check(revision() == (archive.latest()?.revision ?: 0)) { "方案版本已改变，请重新读status。" }
                            val profile = decodeLabProfile((input["profile"] ?: error("缺少profile")).jsonObject, archive.report)
                            controller.install(profile,owner,revision())
                            val st = controller.state.value
                            buildJsonObject {
                                put("ok",true)
                                put("revision",st.archive!!.latest()!!.revision)
                                put("verified_locally",st.latestVerified)
                                put("continuous_mode",st.continuousEnabled && st.latestVerified)
                                put("device_started",false)
                                put("message",st.message)
                            }.toString()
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
                                put("active_channels", activeChannelsJson(controller.runState.value.activeChannels))
                                put("physical_state_verified",false)
                                put("next", if (activeContinuous) "持续控制已发送，切档或微调参数可直接再次 run，或用 pause（可指定 channel/action_id）停止输出。" else "等待status回执；请${address.human}观察。")
                            }.toString()
                        }
                        "pause" -> {
                            val targetAction = input["action_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                            val targetChannel = input["channel"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                            controller.pauseOutput(owner, grant, actionId = targetAction, channel = targetChannel)
                            val run = controller.runState.value
                            buildJsonObject {
                                put("ok",true)
                                put("connected",controller.state.value.connected)
                                put("busy",run.busy)
                                put("active_channels", activeChannelsJson(run.activeChannels))
                                put("physical_state_verified",false)
                                put("message",run.message.ifBlank { "已发送停止指令，蓝牙保持连接待命。" })
                            }.toString()
                        }
                        else -> error("未知action")
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    buildJsonObject { put("ok",false); put("error",toyLabHostFailureText(e.message?.take(500), address)) }.toString()
                }
                listOf(UIMessagePart.Text(result))
            }),
        Tool(name = "toy_lab_stop",description = "紧急停止自定义调试台全部运行通道并断开蓝牙连接。",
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
