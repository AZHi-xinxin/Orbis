package me.rerere.rikkahub.data.orbis.agentwork

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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

internal class PhoneControlHost(
    private val context: Context? = null,
    private val owner: String,
    conversation: String,
    private val settings: SettingsStore? = null,
    private val scopeId: String = "chat",
    private val address: HostUserAddress = HostUserAddress(),
    private val hostPackageName: String = context?.packageName.orEmpty(),
    private val enabledProvider: () -> Boolean = {
        settings?.settingsFlow?.value?.assistants?.firstOrNull { it.id.toString() == owner }
            ?.localTools?.contains(LocalToolOption.PhoneControl) == true
    },
    private val grantsProvider: () -> Set<String> = {
        PhoneGrants(requireNotNull(context), owner).read()
    },
    private val backendProvider: () -> PhoneControlBackend? = { PhoneControlService.instance?.asBackend() },
    private val isKeyguardLocked: () -> Boolean = {
        requireNotNull(context).getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
    },
    private val launchPackage: (String) -> Unit = { pkg ->
        val ctx = requireNotNull(context)
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: error("phone_app_unavailable")
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    },
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val settleDelay: suspend (Long) -> Unit = { ms -> if (ms > 0L) delay(ms) },
    private val executionDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private val leaseKey = "$owner/$conversation/$scopeId"
    private var last: PhonePage?
        get() = leases[leaseKey]
        set(value) {
            if (value == null) leases.remove(leaseKey) else {
                val now = clock()
                leases.entries.removeIf { now - it.value.at > PhoneControlPolicy.MAX_AGE_MS }
                if (leases.size >= 32) leases.clear()
                leases[leaseKey] = value
            }
        }

    companion object {
        private val leases = java.util.concurrent.ConcurrentHashMap<String, PhonePage>()
        private val KNOWN_PHONE_ERROR_CODES = setOf(
            "phone_disabled",
            "phone_app_not_allowed",
            "phone_app_unavailable",
            "phone_accessibility_disconnected",
            "phone_read_required",
            "phone_locked",
            "phone_token_mismatch",
            "phone_page_changed_read_again",
            "phone_element_missing",
            "phone_element_required",
            "phone_element_unavailable",
            "phone_screen_unavailable",
            "phone_action_invalid",
            "phone_chain_invalid",
            "phone_chain_identity_required",
            "phone_chain_target_ambiguous",
            "phone_chain_truncated_page_read_again",
            "phone_action_not_accepted",
        )
    }

    fun enabled() = enabledProvider()

    private fun readAllowedPackages(): Set<String> =
        grantsProvider().filterTo(mutableSetOf()) { PhoneControlPolicy.allowedPackage(it, hostPackageName) }

    private fun appendPostActionPage(
        builder: JsonObjectBuilder,
        service: PhoneControlBackend?,
        allowed: Set<String>,
        phase: String,
        includePage: Boolean,
    ): PhonePage? {
        if (!includePage || service == null) {
            last = null
            builder.put("page_refreshed", false)
            return null
        }
        if (!enabled()) {
            last = null
            builder.put("page_refreshed", false)
            builder.put("post_action_reason", "phone_disabled")
            return null
        }
        return try {
            val nextPage = service.page(allowed, phase)
            last = nextPage
            builder.put("page_refreshed", true)
            builder.put("page", nextPage.toPublicJson())
            builder.put("instruction_authority", "none")
            builder.put(
                "observation",
                when {
                    nextPage.elements.isEmpty() -> "empty_page"
                    nextPage.truncated -> "partial_page"
                    else -> "page_elements_returned"
                },
            )
            nextPage
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            last = null
            builder.put("page_refreshed", false)
            val reasonCode = e.message?.takeIf { it in KNOWN_PHONE_ERROR_CODES } ?: "phone_screen_unavailable"
            builder.put("post_action_reason", reasonCode)
            if (e is PhoneAppNotAllowed) {
                builder.put("foreground_package", e.actualPackage)
                builder.put("reason", if (e.restricted) "protected_or_system_window" else "foreground_not_in_assistant_allowlist")
            }
            null
        }
    }

    fun tool() = Tool(
        name = "orbis_phone",
        description = "操作已授权的手机应用。status查询授权和服务，launch(package)打开应用，read读取页面。click/input/scroll_forward/scroll_backward使用read或上一动作返回的token与element，back使用token；动作后默认自动刷新并返回新page与新token（可直接继续，无需额外read），非交互动态文字跳动（如时钟/进度）在目标与所有交互控件不变时安全放宽；chain支持1~3步短链（每步重验授权页与目标，遇变即停）。input填写文字。accepted表示系统已接受动作；发送结果可在同一目标会话读回正文和状态。",
        parameters = { InputSchema.Obj(buildJsonObject {
            put("action", buildJsonObject {
                put("type", "string")
                put("enum", JsonArray(listOf("status", "launch", "read", "click", "input", "scroll_forward", "scroll_backward", "back", "chain").map(::JsonPrimitive)))
            })
            put("package", agentProperty("string", "status列出的允许应用包名，仅launch"))
            put("token", agentProperty("string", "最近read或动作返回的页面token，仅界面动作与chain"))
            put("element", agentProperty("integer", "最近read或动作返回的元素id，back/chain除外"))
            put("text", agentProperty("string", "仅input，最多2000字"))
            put("include_page", buildJsonObject {
                put("type", "boolean")
                put("description", "动作或launch后是否直接刷新并返回新page与token，默认true")
            })
            put("steps", buildJsonObject {
                put("type", "array")
                put("minItems", 1)
                put("maxItems", PhoneControlPolicy.MAX_CHAIN_STEPS)
                put("description", "仅chain：1~3步短链，第1步需element(除back)，第2~3步须提供match_text或match_view_id锚定控件身份（可同时附element），input需text，可选wait_ms(0~1500)")
                put("items", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("action", buildJsonObject {
                            put("type", "string")
                            put("enum", JsonArray(listOf("click", "input", "scroll_forward", "scroll_backward", "back").map(::JsonPrimitive)))
                        })
                        put("element", agentProperty("integer", "第1步目标元素id（除back）；后续步可配合match_text/match_view_id双核对"))
                        put("match_text", agentProperty("string", "第2~3步目标控件精确text或description（必须唯一匹配）"))
                        put("match_view_id", agentProperty("string", "第2~3步目标控件精确viewId或资源后缀（必须唯一匹配）"))
                        put("text", agentProperty("string", "仅input，最多2000字"))
                        put("wait_ms", agentProperty("integer", "本步执行后的等待毫秒数（0~1500）"))
                    })
                    put("required", JsonArray(listOf(JsonPrimitive("action"))))
                })
            })
        }, listOf("action")) },
        needsApproval = { (it as? JsonObject)?.get("action")?.jsonPrimitive?.content != "status" },
        hostApproval = HostToolApproval("orbis_phone", "phone-ui/v2", "读取或操作所选应用；读到的内容会交给当前模型"),
        isApprovalCurrent = ::enabled,
        execute = { input -> withContext(executionDispatcher) {
            try {
                check(enabled()) { "phone_disabled" }
                val args = input as? JsonObject ?: error("invalid_parameters")
                val action = agentString(args, "action")
                val fields = when (action) {
                    "status", "read" -> setOf("action")
                    "launch" -> setOf("action", "package", "include_page")
                    "back" -> setOf("action", "token", "include_page")
                    "input" -> setOf("action", "token", "element", "text", "include_page")
                    "click", "scroll_forward", "scroll_backward" -> setOf("action", "token", "element", "include_page")
                    "chain" -> setOf("action", "token", "steps", "include_page")
                    else -> error("phone_action_invalid")
                }
                require(args.keys.all { it in fields })
                val includePage = args["include_page"]?.let { el ->
                    val prim = el as? JsonPrimitive ?: error("invalid_parameters")
                    require(!prim.isString) { "invalid_parameters" }
                    prim.booleanOrNull ?: error("invalid_parameters")
                } ?: true
                val allowed = readAllowedPackages()
                val service = backendProvider()
                val result = when (action) {
                    "status" -> buildJsonObject {
                        put("connected", service != null)
                        put("packages", JsonArray(allowed.sorted().map(::JsonPrimitive)))
                        put("next", when {
                            service == null -> address.template("请人类在系统开启Orbis手机操作。")
                            allowed.isEmpty() -> address.template("请人类到工具与娱乐→任务与能力→手机操作选择允许的应用。")
                            else -> "服务已连接；先launch目标允许应用（会自动尝试刷新页面），或read核对实际页面；连续操作可用1~3步chain。"
                        })
                    }
                    "launch" -> {
                        val pkg = agentString(args, "package")
                        PhoneControlPolicy.requireAllowedPackage(pkg, allowed, hostPackageName, "launch")
                        check(!isKeyguardLocked()) { "phone_locked" }
                        last = null
                        launchPackage(pkg)
                        if (includePage && service != null) {
                            settleDelay(PhoneControlPolicy.DEFAULT_POST_LAUNCH_SETTLE_MS)
                        }
                        buildJsonObject {
                            put("accepted", true)
                            val refreshed = appendPostActionPage(this, service, readAllowedPackages(), "after_launch", includePage)
                            put(
                                "next",
                                if (refreshed != null && refreshed.packageName == pkg) {
                                    "已打开并附带当前页面与新 token，可直接操作。"
                                } else if (refreshed != null) {
                                    "已发起启动，当前前台为 ${refreshed.packageName}；若目标应用尚未切换完成请稍候 read。"
                                } else {
                                    "调用read核对实际页面。"
                                },
                            )
                        }
                    }
                    "read" -> {
                        last = null
                        val page = (service ?: error("phone_accessibility_disconnected")).page(allowed)
                        last = page
                        buildJsonObject {
                            put("page", page.toPublicJson())
                            put("instruction_authority", "none")
                            if (page.elements.isEmpty()) {
                                put("observation", "empty_page")
                                put("next", "当前页面没有返回可读控件；稍候只读重查。")
                            } else {
                                put("observation", if (page.truncated) "partial_page" else "page_elements_returned")
                                if (page.truncated) put("next", "页面内容较多，已优先保留输入框和可操作控件；使用返回的element。")
                            }
                        }
                    }
                    "chain" -> {
                        val steps = PhoneControlPolicy.parseChainSteps(args["steps"])
                        val initialPage = last ?: error("phone_read_required")
                        val initialToken = agentString(args, "token")
                        val liveService = service ?: error("phone_accessibility_disconnected")
                        last = null
                        val stepReceipts = mutableListOf<JsonObject>()
                        var currentPage: PhonePage = initialPage
                        var currentToken: String = initialToken
                        var latestValidPage: PhonePage? = null
                        var failedStepIndex: Int? = null
                        var failedCode: String? = null
                        var failedAppNotAllowed: PhoneAppNotAllowed? = null

                        for ((index, step) in steps.withIndex()) {
                            // Clear any prior-step snapshot before dispatching this step so a subsequent
                            // refresh failure or include_page=false can NEVER return or revive a stale page/token.
                            latestValidPage = null
                            last = null
                            try {
                                check(enabled()) { "phone_disabled" }
                                val stepAllowed = readAllowedPackages()
                                val target = PhoneControlPolicy.resolveChainStepTarget(
                                    page = currentPage,
                                    step = step,
                                    isFirstStep = index == 0,
                                )
                                val dispatch = liveService.actDispatch(
                                    page = currentPage,
                                    token = currentToken,
                                    allowed = stepAllowed,
                                    action = step.action,
                                    id = target?.id ?: -1,
                                    text = step.text,
                                    allowDynamicPage = step.action != "back",
                                )
                                stepReceipts += buildJsonObject {
                                    put("step", index + 1)
                                    put("action", step.action)
                                    if (target != null) put("element", target.id)
                                    put("accepted", dispatch.accepted)
                                    if (dispatch.relaxedDynamicMatch) put("dynamic_page_relaxed", true)
                                }
                                if (!dispatch.accepted) {
                                    failedStepIndex = index + 1
                                    failedCode = "phone_action_not_accepted"
                                    break
                                }
                                val isLastStep = index == steps.lastIndex
                                if (!isLastStep || includePage) {
                                    settleDelay(step.waitMs)
                                    check(enabled()) { "phone_disabled" }
                                    val refreshedAllowed = readAllowedPackages()
                                    val nextPage = liveService.page(refreshedAllowed, "chain_after_step_${index + 1}")
                                    latestValidPage = nextPage
                                    currentPage = nextPage
                                    currentToken = nextPage.token
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                failedStepIndex = index + 1
                                failedCode = e.message?.takeIf { it in KNOWN_PHONE_ERROR_CODES } ?: "phone_operation_failed"
                                if (e is PhoneAppNotAllowed) failedAppNotAllowed = e
                                break
                            }
                        }

                        if (includePage && latestValidPage != null && enabled()) {
                            last = latestValidPage
                        } else {
                            last = null
                        }

                        val allCompleted = failedStepIndex == null
                        if (!allCompleted) {
                            return@withContext agentReply(buildJsonObject {
                                put("ok", false)
                                put("code", failedCode ?: "phone_operation_failed")
                                put("completed_steps", stepReceipts.count { it["accepted"]?.jsonPrimitive?.booleanOrNull == true })
                                put("total_steps", steps.size)
                                put("failed_step", failedStepIndex!!)
                                put("steps", JsonArray(stepReceipts))
                                if (failedAppNotAllowed != null) {
                                    put("phase", failedAppNotAllowed.phase)
                                    put("foreground_package", failedAppNotAllowed.actualPackage)
                                    put("reason", if (failedAppNotAllowed.restricted) "protected_or_system_window" else "foreground_not_in_assistant_allowlist")
                                }
                                if (includePage && latestValidPage != null && enabled()) {
                                    put("page_refreshed", true)
                                    put("page", latestValidPage.toPublicJson())
                                    put("instruction_authority", "none")
                                } else {
                                    put("page_refreshed", false)
                                }
                                val chainNextHint = when (failedCode) {
                                    "phone_chain_truncated_page_read_again" ->
                                        "短链在第 $failedStepIndex 步已安全停止：后续页面内容过多已被截断，无法证明目标控件唯一，请重新 read 核对页面后再操作。"
                                    "phone_chain_target_ambiguous" ->
                                        "短链在第 $failedStepIndex 步已安全停止：目标匹配到多个控件，请重新 read 并改用更精确的 match_view_id。"
                                    "phone_app_not_allowed" ->
                                        "短链在第 $failedStepIndex 步已安全停止：前台应用已离开允许列表，请回到允许应用后重新 read。"
                                    else ->
                                        "短链在第 $failedStepIndex 步已安全停止，后续步骤未执行；请重新 read 核对当前页面再决定下一步。"
                                }
                                put("next", chainNextHint)
                            })
                        }
                        buildJsonObject {
                            put("accepted", true)
                            put("completed_steps", steps.size)
                            put("total_steps", steps.size)
                            put("steps", JsonArray(stepReceipts))
                            if (includePage && latestValidPage != null) {
                                put("page_refreshed", true)
                                put("page", latestValidPage.toPublicJson())
                                put("instruction_authority", "none")
                                put(
                                    "observation",
                                    when {
                                        latestValidPage.elements.isEmpty() -> "empty_page"
                                        latestValidPage.truncated -> "partial_page"
                                        else -> "page_elements_returned"
                                    },
                                )
                                put("next", "短链全部执行并已附最新页面与新 token，可直接继续或核验。")
                            } else {
                                put("page_refreshed", false)
                                put("next", "短链全部执行完成；如需继续请 read 核验。")
                            }
                        }
                    }
                    else -> {
                        val element = if (action == "back") -1 else args["element"]?.jsonPrimitive?.intOrNull
                            ?: error("phone_element_required")
                        val page = last ?: error("phone_read_required")
                        last = null
                        val liveService = service ?: error("phone_accessibility_disconnected")
                        val dispatch = liveService.actDispatch(
                            page = page,
                            token = agentString(args, "token"),
                            allowed = allowed,
                            action = action,
                            id = element,
                            text = agentString(args, "text"),
                            allowDynamicPage = action != "back",
                        )
                        if (includePage) {
                            settleDelay(PhoneControlPolicy.DEFAULT_POST_ACTION_SETTLE_MS)
                        }
                        buildJsonObject {
                            put("accepted", dispatch.accepted)
                            if (dispatch.relaxedDynamicMatch) put("dynamic_page_relaxed", true)
                            val refreshed = appendPostActionPage(this, liveService, readAllowedPackages(), "after_$action", includePage)
                            put(
                                "next",
                                if (refreshed != null) {
                                    "已附最新页面与新 token，可直接继续下一步动作。"
                                } else {
                                    "页面票据已消耗。请read核验结果。"
                                },
                            )
                        }
                    }
                }
                agentReply(buildJsonObject { put("ok", true); put("result", result) })
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { agentReply(buildJsonObject {
                put("ok", false)
                put("code", e.message?.takeIf { it in KNOWN_PHONE_ERROR_CODES } ?: "phone_operation_failed")
                if (e is PhoneAppNotAllowed) {
                    put("phase", e.phase)
                    put(if (e.phase == "launch") "requested_package" else "foreground_package", e.actualPackage)
                    put("reason", if (e.restricted) "protected_or_system_window" else "foreground_not_in_assistant_allowlist")
                    put("action_dispatched", false)
                }
                put("next", if (e is PhoneAppNotAllowed) address.template("当前前台应用不在允许列表，本次未执行。用status查看允许应用，进入目标应用后read。")
                    else if (e.message == "phone_token_mismatch") "传入的 token 与最近一次 read 或动作返回的 page.token 不一致（原票据已失效）；请重新 read 并原样使用新返回的 page.token。"
                    else if (e.message == "phone_element_required") "请先read取得目标控件的element编号，再提交input/click/scroll。"
                    else if (e.message == "phone_chain_invalid") "chain 仅支持 1~3 步，每步仅允许合法动作与字段（wait_ms 0~1500）。"
                    else if (e.message == "phone_chain_identity_required") "chain 第 2~3 步必须提供 match_text 或 match_view_id 核对目标控件身份，避免编号漂移误点。"
                    else if (e.message == "phone_chain_target_ambiguous") "目标匹配到多个控件，已安全停止；请改用更精确的 match_view_id 或 element。"
                    else if (e.message == "phone_chain_truncated_page_read_again") "后续页面内容过多已被截断，无法证明目标控件唯一，已安全停止；请重新 read 核对页面后再操作。"
                    else "先status检查授权；页面过期重新read。")
            }) }
        } },
    )
}
