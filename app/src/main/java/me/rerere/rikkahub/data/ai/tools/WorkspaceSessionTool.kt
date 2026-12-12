package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.approval.approvalFingerprint
import me.rerere.rikkahub.data.orbis.workspace.WorkspaceSessionHost
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.*

internal fun workspaceSessionNeedsApproval(action: String?,overrides: Map<String,Boolean>): Boolean =
    action in setOf("start","write") && resolveWorkspaceToolApproval("workspace_shell",overrides)

internal fun workspaceSessionTool(host: WorkspaceSessionHost, scope: WorkspaceSessionScope,
    repository: WorkspaceRepository, approvals: Map<String,Boolean>) = Tool(
    name="workspace_session",
    description="管理当前助手、当前工作区的持续进程：start/list/read/write/lookup/stop。同一session保持stdin、cwd和环境，默认启动bash管道会话。start/write按workspace_shell流程审批，传入稳定request_id；lookup可查询对应执行结果。write提交完整输入，shell命令自行带\\n；read返回合并的stdout/stderr及退出状态，保留最近128KiB，用next_cursor续读。进程丢失标为interrupted，关闭开关时停止进程；workspace_shell仍用于单次执行。",
    parameters={ InputSchema.Obj(buildJsonObject {
        put("action",buildJsonObject { put("type","string"); put("enum",JsonArray(listOf("start","list","read","write","lookup","stop").map(::JsonPrimitive))) })
        listOf("request_id","session_id","command","cwd","text").forEach { name -> put(name,buildJsonObject { put("type","string") }) }
        put("cursor",buildJsonObject { put("type","integer"); put("minimum",0) })
        put("max_bytes",buildJsonObject { put("type","integer"); put("minimum",4); put("maximum",65536) })
        put("close_stdin",buildJsonObject { put("type","boolean") })
    },required=listOf("action")) },
    needsApproval={ workspaceSessionNeedsApproval(it.jsonObject["action"]?.jsonPrimitive?.contentOrNull,approvals) },
    hostApproval=HostToolApproval(stableId="workspace:${scope.workspace}:${scope.owner}:workspace_session",
        revision=approvalFingerprint("workspace-session-v1\n$scope\n${approvals.toSortedMap()}"),label="工作区 · 持续会话"),
    execute={ arguments -> withContext(Dispatchers.IO) {
        val result=try {
            val live=repository.getById(scope.workspace)
            check(live?.root==scope.root && live.toolApprovalOverrides()==approvals && host.allowed(scope)) { "workspace_session_disabled_or_unbound" }
            val a=arguments.jsonObject
            fun field(key: String)=a[key]?.jsonPrimitive?.takeIf { it.isString }?.content ?: error("workspace_session_arguments_invalid")
            fun keys(vararg names: String) { require(a.keys.all { it=="action" || it in names }) { "workspace_session_arguments_invalid" } }
            when(field("action")) {
                "start" -> {
                    keys("request_id","command","cwd")
                    check(live.shellStatus==WorkspaceShellStatus.READY.name) { "workspace_rootfs_missing" }
                    val cwd=a["cwd"]?.let { field("cwd") }.orEmpty().let {
                        when { it=="/workspace" -> ""; it.startsWith("/workspace/") -> it.removePrefix("/workspace/"); else -> it }
                    }
                    host.start(scope,field("request_id"),a["command"]?.let { field("command") }
                        ?: "exec /bin/bash --noprofile --norc -s",cwd).toJson()
                }
                "write" -> {
                    keys("request_id","session_id","text","close_stdin")
                    host.sessions.write(scope,field("request_id"),field("session_id"),a["text"]?.let { field("text") }.orEmpty(),
                        a["close_stdin"]?.jsonPrimitive?.booleanOrNull ?: false).toJson()
                }
                "lookup" -> { keys("request_id"); host.sessions.lookup(scope,field("request_id"))?.toJson()
                    ?: buildJsonObject { put("status","not_found"); put("execution_performed",false) } }
                "list" -> { keys(); buildJsonObject { put("sessions",JsonArray(host.sessions.list(scope).map { it.toJson() })) } }
                "read" -> { keys("session_id","cursor","max_bytes")
                    val output=host.sessions.read(scope,field("session_id"),a["cursor"]?.jsonPrimitive?.long ?: 0,
                        a["max_bytes"]?.jsonPrimitive?.int ?: 16384)
                    buildJsonObject { put("session",output.state.toJson()); put("output",output.text)
                        put("next_cursor",output.nextCursor); put("oldest_cursor",output.oldestCursor)
                        put("truncated",output.truncated); put("more",output.more); put("stream","merged_stdout_stderr") }
                }
                "stop" -> { keys("session_id"); host.sessions.stop(scope,field("session_id")).toJson() }
                else -> error("workspace_session_arguments_invalid")
            }
        } catch(e: CancellationException) { throw e }
        catch(e: Exception) { buildJsonObject { put("status","failed"); put("execution_performed",JsonNull)
            put("code",e.message?.takeIf { it.matches(Regex("workspace_[a-z_]+")) } ?: "workspace_session_request_failed")
            put("help","先 lookup 原 request_id，再 read/list 核对。请确认当前工作区已开启持续会话、Rootfs就绪、通知可见，且绑定与审批未改变。") } }
        listOf(UIMessagePart.Text(result.toString()))
    } },
)

private fun WorkspaceSessionState.toJson()=buildJsonObject {
    put("session_id",id); put("phase",phase); put("active",active); put("created_at",created)
    code?.let { put("code",it) }; exitCode?.let { put("exit_code",it) }
}
private fun WorkspaceSessionReceipt.toJson()=buildJsonObject {
    put("request_id",requestId); put("operation",operation); put("session_id",sessionId); put("status",status)
    put("command_result_verified",false)
}
