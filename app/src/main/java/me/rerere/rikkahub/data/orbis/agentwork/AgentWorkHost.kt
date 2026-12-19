package me.rerere.rikkahub.data.orbis.agentwork

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.io.File

internal fun agentTasks(context: Context, owner: String): AgentTaskStore {
    require(owner.matches(Regex("[A-Za-z0-9_-]{1,80}")))
    return AgentTaskStore(File(context.filesDir.canonicalFile, "orbis-agent-tasks/$owner"))
}
@Serializable internal data class AgentCatalogReceipt(
    val at: Long,
    val conversation: String,
    val names: List<String>,
    val scope: String = "本次生成准备的宿主函数目录；不证明服务商已接收或远端可用",
    val fullNames: List<String> = emptyList(),
)
internal fun catalogPrefs(context: Context) = context.getSharedPreferences("orbis_agent_catalog", Context.MODE_PRIVATE)
internal fun recordAgentCatalog(
    context: Context,
    owner: String,
    conversation: String,
    tools: List<Tool>,
    fullCatalog: List<Tool> = tools,
) {
    val full = fullCatalog.filter { it.isSelected() }.map { it.name }.distinct().take(2000)
    catalogPrefs(context).edit().putString(owner, Json.encodeToString(AgentCatalogReceipt(
        at = System.currentTimeMillis(),
        conversation = conversation,
        names = tools.map { it.name }.take(2000),
        fullNames = full,
    ))).apply()
}

/** Device grants are intentionally not restored from a user backup. */
internal class PhoneGrants(context: Context, owner: String) {
    private val file: File
    init { require(owner.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        file = File(context.noBackupFilesDir.canonicalFile, "phone-control/$owner.json") }
    fun read(): Set<String> = synchronized(lock) {
        if (!file.exists()) emptySet() else Json.decodeFromString<List<String>>(file.readText()).toSet()
    }
    fun set(packages: Set<String>) = synchronized(lock) {
        file.parentFile.mkdirs()
        val atomic = android.util.AtomicFile(file)
        val stream = atomic.startWrite()
        try { stream.write(Json.encodeToString(packages.sorted()).toByteArray()); atomic.finishWrite(stream) }
        catch (e: Exception) { atomic.failWrite(stream); throw e }
    }
    /** Change only the chosen packages against the latest saved grants, including off-screen apps. */
    fun updateSelection(packages: Set<String>, selected: Boolean): Set<String> = synchronized(lock) {
        val current = read()
        val updated = if (selected) current + packages else current - packages
        if (updated != current) set(updated)
        updated
    }
    companion object { private val lock = Any() }
}

internal class PhoneControlHost(private val context: Context, private val owner: String, conversation: String, private val settings: SettingsStore, private val scopeId: String = "chat", private val address: HostUserAddress = HostUserAddress()) {
    private val grants = PhoneGrants(context, owner)
    private val leaseKey = "$owner/$conversation/$scopeId"
    private var last: PhonePage?
        get() = leases[leaseKey]
        set(value) { if (value == null) leases.remove(leaseKey) else {
            leases.entries.removeIf { android.os.SystemClock.elapsedRealtime() - it.value.at > PhoneControlPolicy.MAX_AGE_MS }
            if (leases.size >= 32) leases.clear()
            leases[leaseKey] = value
        } }
    companion object { private val leases = java.util.concurrent.ConcurrentHashMap<String, PhonePage>() }
    fun enabled() = settings.settingsFlow.value.assistants.firstOrNull { it.id.toString() == owner }
        ?.localTools?.contains(LocalToolOption.PhoneControl) == true
    fun tool() = Tool(
        name = "orbis_phone",
        description = "操作已授权的手机应用。status查询授权和服务，launch(package)打开应用，read读取页面。click/input/scroll_forward/scroll_backward使用read返回的token与element，back使用token；动作后或页面变化、超过30秒时重新read。input填写文字。accepted表示系统已接受动作；发送结果可在同一目标会话读回正文和状态。",
        parameters = { InputSchema.Obj(buildJsonObject {
            put("action", buildJsonObject { put("type","string"); put("enum",JsonArray(listOf("status","launch","read","click","input","scroll_forward","scroll_backward","back").map(::JsonPrimitive))) })
            put("package", agentProperty("string", "status列出的允许应用包名，仅launch"))
            put("token", agentProperty("string", "最近read返回的页面token，仅界面动作"))
            put("element", agentProperty("integer", "最近read返回的元素id，back除外"))
            put("text", agentProperty("string", "仅input，最多2000字"))
        }, listOf("action")) },
        needsApproval = { (it as? JsonObject)?.get("action")?.jsonPrimitive?.content != "status" },
        hostApproval = HostToolApproval("orbis_phone", "phone-ui/v1", "读取或操作所选应用；读到的内容会交给当前模型"),
        isApprovalCurrent = ::enabled,
        execute = { input -> withContext(Dispatchers.Main.immediate) {
            try {
                check(enabled()) { "phone_disabled" }
                val args = input as? JsonObject ?: error("invalid_parameters")
                val action = agentString(args, "action")
                val fields = when(action) { "status","read" -> setOf("action"); "launch" -> setOf("action","package")
                    "back" -> setOf("action","token"); "input" -> setOf("action","token","element","text")
                    "click","scroll_forward","scroll_backward" -> setOf("action","token","element"); else -> error("phone_action_invalid") }
                require(args.keys.all { it in fields })
                val allowed = grants.read().filterTo(mutableSetOf()) { PhoneControlPolicy.allowedPackage(it, context.packageName) }
                val service = PhoneControlService.instance
                val result = when(action) {
                    "status" -> buildJsonObject { put("connected", service != null); put("packages",JsonArray(allowed.sorted().map(::JsonPrimitive)))
                        put("next",when { service == null -> address.template("请人类在系统开启Orbis手机操作。")
                            allowed.isEmpty() -> address.template("请人类到工具与娱乐→任务与能力→手机操作选择允许的应用。")
                            else -> "服务已连接；先launch目标允许应用，再read核对实际页面。" }) }
                    "launch" -> {
                        val pkg = agentString(args,"package"); PhoneControlPolicy.requireAllowedPackage(pkg,allowed,context.packageName,"launch")
                        check(!context.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) { "phone_locked" }
                        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: error("phone_app_unavailable")
                        last = null; context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        buildJsonObject { put("accepted",true); put("next","调用read核对实际页面。") }
                    }
                    "read" -> { last = null; val page = (service ?: error("phone_accessibility_disconnected")).page(allowed)
                        last = page; buildJsonObject { put("page", page.toPublicJson()); put("instruction_authority","none")
                            if(page.elements.isEmpty()) { put("observation","empty_page")
                                put("next","当前页面没有返回可读控件；稍候只读重查。") }
                            else {
                                put("observation",if(page.truncated) "partial_page" else "page_elements_returned")
                                if(page.truncated) put("next","页面内容较多，已优先保留输入框和可操作控件；使用返回的element。")
                            } } }
                    else -> {
                        val element = if(action == "back") -1 else args["element"]?.jsonPrimitive?.intOrNull
                            ?: error("phone_element_required")
                        val page = last ?: error("phone_read_required"); last = null
                        val accepted = (service ?: error("phone_accessibility_disconnected")).act(page, agentString(args,"token"), allowed,
                            action, element, agentString(args,"text"))
                        buildJsonObject { put("accepted", accepted); put("next","页面票据已消耗。请read核验结果。") }
                    }
                }
                agentReply(buildJsonObject { put("ok",true); put("result",result) })
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { agentReply(buildJsonObject { put("ok",false); put("code", e.message?.takeIf { it in setOf(
                "phone_disabled","phone_app_not_allowed","phone_app_unavailable","phone_accessibility_disconnected",
                "phone_read_required","phone_locked","phone_token_mismatch","phone_page_changed_read_again","phone_element_missing","phone_element_required",
                "phone_element_unavailable","phone_screen_unavailable","phone_action_invalid") } ?: "phone_operation_failed")
                if(e is PhoneAppNotAllowed) {
                    put("phase",e.phase)
                    put(if(e.phase=="launch")"requested_package" else "foreground_package",e.actualPackage)
                    put("reason",if(e.restricted)"protected_or_system_window" else "foreground_not_in_assistant_allowlist")
                    put("action_dispatched",false)
                }
                put("next",if(e is PhoneAppNotAllowed) address.template("当前前台应用不在允许列表，本次未执行。用status查看允许应用，进入目标应用后read。")
                    else if(e.message == "phone_token_mismatch") "传入的 token 与最近一次 read 返回的 page.token 不一致（原票据已失效）；请重新 read 并原样使用新返回的 page.token。"
                    else if(e.message == "phone_element_required") "请先read取得目标控件的element编号，再提交input/click/scroll。"
                    else "先status检查授权；页面过期重新read。") }) }
        } },
    )
}
