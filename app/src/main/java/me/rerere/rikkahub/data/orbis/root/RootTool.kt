package me.rerere.rikkahub.data.orbis.root

import android.content.Context
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

internal fun rootTool(context: Context, enabled: () -> Boolean) = Tool(
    name = "orbis_root",
    description = "通过手机已有的Root权限执行Android系统命令。status只查连接，不弹授权；authorize申请Root管理器授权；exec传command；launch传package，省略打开Orbis。timeout_ms默认60000，0不限时。仅真实UID0执行，返回stdout/stderr/exit_code。需手机已Root并在Magisk/KernelSU等管理器授权Orbis；不是工作区容器，不要求Shizuku。不会替手机解锁或刷机，不自动重试。",
    parameters = { InputSchema.Obj(buildJsonObject {
        put("action", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf("status", "authorize", "exec", "launch").map(::JsonPrimitive))) })
        put("command", buildJsonObject { put("type", "string"); put("description", "exec：Android shell命令，不是PRoot容器") })
        put("package", buildJsonObject { put("type", "string"); put("description", "launch：应用包名；省略打开Orbis") })
        put("timeout_ms", buildJsonObject { put("type", "integer"); put("description", "等待毫秒数，默认60000；0不限时") })
    }, listOf("action")) },
    needsApproval = { (it as? JsonObject)?.get("action")?.jsonPrimitive?.content != "status" },
    hostApproval = HostToolApproval("orbis_root", "root/v1", "使用Root执行Android系统命令"),
    isApprovalCurrent = enabled,
    isSelected = enabled,
    execute = { input ->
        val result = OrbisRoot.request(context, input.jsonObject) { check(enabled()) { "root_disabled" } }
        listOf(UIMessagePart.Text(result.toString()))
    },
)
