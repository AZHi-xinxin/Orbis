package me.rerere.rikkahub.data.orbis.shizuku

import android.content.Context
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

internal fun shizukuTool(context: Context, enabled: () -> Boolean) = Tool(
    name = "orbis_shizuku",
    description = "通过手机已启动且授权的Shizuku执行Android系统Shell。status查连接/权限/实际UID；exec传command；launch传package打开应用，省略package打开Orbis。timeout_ms默认60000，0不限时。返回真实stdout、stderr和exit_code；普通ADB模式UID2000，不是Root，不能读其他应用私有目录。与工作区Linux终端不同。手机安装启动及系统授权由人类在任务与能力→Shizuku完成；工具不会自动重试命令。",
    parameters = { InputSchema.Obj(buildJsonObject {
        put("action", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf("status", "exec", "launch").map(::JsonPrimitive))) })
        put("command", buildJsonObject { put("type", "string"); put("description", "exec：Android shell命令，不是PRoot容器") })
        put("package", buildJsonObject { put("type", "string"); put("description", "launch：应用包名；省略打开Orbis") })
        put("timeout_ms", buildJsonObject { put("type", "integer"); put("description", "等待毫秒数，默认60000；0不限时") })
    }, listOf("action")) },
    needsApproval = { (it as? JsonObject)?.get("action")?.jsonPrimitive?.content != "status" },
    hostApproval = HostToolApproval("orbis_shizuku", "shizuku/v1", "通过Shizuku执行Android系统命令"),
    isApprovalCurrent = enabled,
    isSelected = enabled,
    execute = { input ->
        val result = OrbisShizuku.request(context, input.jsonObject) { check(enabled()) { "shizuku_disabled" } }
        listOf(UIMessagePart.Text(result.toString()))
    },
)
