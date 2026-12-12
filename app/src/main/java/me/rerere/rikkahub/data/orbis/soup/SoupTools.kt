package me.rerere.rikkahub.data.orbis.soup

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.HostUserAddress
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class SoupToolArgs(val sessionId: String? = null, val text: String? = null)

/** Public current is available locally by default; mutations require LocalSoup opt-in and approval. */
internal fun createOrbisSoupTools(context: Context, address: HostUserAddress = HostUserAddress()): List<Tool> = createSoupTools(address) { action, args ->
    withContext(Dispatchers.IO) {
        val repository = LocalSoup.open(context.applicationContext)
        val settings = org.koin.core.context.GlobalContext.get().get<SettingsStore>()
        when (action) {
            "ask", "submit" -> {
                repository.propose(requireNotNull(args.sessionId),
                    if (action == "ask") SoupAction.ASK else SoupAction.SUBMIT,
                    requireNotNull(args.text))
            }
            "hint" -> repository.hint(requireNotNull(args.sessionId))
            "reveal" -> repository.reveal(requireNotNull(args.sessionId))
        }
        val state = repository.snapshot()
        buildJsonObject {
            put("active", state.active != null)
            state.active?.let { put("game", soupPublicSession(it, address)) }
            val host = state.hostModelId?.let { runCatching {
                LocalSoupDmSettings.open(context).selectionOrNull(it) ?: soupModelSelection(settings.settingsFlow.value, it)
            }.getOrNull() }
            if (host != null) put("independent_host", buildJsonObject { put("model", host.label); put("endpoint", host.endpoint) })
            put("note", address.template("你是共同猜题的伙伴。只使用公开记录；一次推进一步后回到对话。ask/submit保存待确认建议；请等人类在本机游戏页面确认，再用current查询真实结果。提示和揭底须先得到当前人类同意。没有活跃局时请由人类在游戏页面开始。"))
        }
    }
}

internal fun createSoupTools(address: HostUserAddress = HostUserAddress(), execute: suspend (String, SoupToolArgs) -> JsonObject): List<Tool> {
    val mutationUsed = AtomicBoolean(false)
    return listOf("current", "ask", "hint", "submit", "reveal").map { action ->
        Tool(name = "orbis_soup_$action", description = when (action) {
            "current" -> "查询本机海龟汤当前对局、汤面、已公开问答、提示和评分；揭底后还可读取汤底、评分要素与评语。"
            "ask" -> "保存一个给主持的是非问题建议。人类在游戏页面确认发送后，用current读取答案。答案为是/否/是也不是/无关，发送后消耗伙伴额度。每轮推进一步。"
            "hint" -> "解锁下一条本机预设提示，消耗共享提示，一次一步。"
            "submit" -> "保存完整推理的待评分建议。人类在游戏页面确认发送后，用current查询评分。每局正式提交一次，评分权重为40/30/30。"
            else -> "揭示本机当前局汤底并结束猜题。"
        }, parameters = { InputSchema.Obj(buildJsonObject {
            if (action != "current") put("session_id", buildJsonObject { put("type", "string") })
            if (action in setOf("ask", "submit")) put("text", buildJsonObject { put("type", "string"); put("maxLength", if (action == "ask") 1000 else 6000) })
        }, required = when (action) { "current" -> emptyList(); "ask", "submit" -> listOf("session_id", "text"); else -> listOf("session_id") }) },
            needsApproval = { action != "current" },
            hostApproval = if (action == "current") null else HostToolApproval("orbis:soup:$action", "local-soup-v1",
                when (action) { "ask" -> "海龟汤 · 保存提问建议（等待页面确认）"; "submit" -> "海龟汤 · 保存推理建议（等待页面确认）"; "hint" -> "海龟汤 · 使用共享提示"; else -> "海龟汤 · 揭示汤底" }),
            execute = { raw ->
                var mutationReserved = false
                try {
                    val args = soupToolArgs(action, raw)
                    if (action != "current") {
                        check(mutationUsed.compareAndSet(false, true)) { "soup_one_step_per_turn" }
                        mutationReserved = true
                    }
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", true); put("storage", "local_soup"); put("result", execute(action, args))
                    }.toString()))
                } catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    // Only an explicitly classified repository prewrite rejection can
                    // return this generation's one-step permit. A cancellation or an
                    // arbitrary failure may have crossed storage and remains consumed.
                    if (mutationReserved && error is SoupPrewriteRejection) {
                        mutationUsed.compareAndSet(true, false)
                    }
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", false)
                        put("error", when (error.message) { "soup_one_step_per_turn" -> "one_step_per_turn"; "soup_invalid_parameters" -> "invalid_parameters"; else -> "operation_not_confirmed" })
                        put("note", when {
                            error.message == "soup_one_step_per_turn" -> address.template("本轮已推进一步，下一次人类参与后可继续。")
                            error is SoupPrewriteRejection && error.message == "soup_other_turn" ->
                                address.template("当前是人类提问回合，完成后由伙伴继续。")
                            else -> soupErrorText(error)
                        })
                    }.toString()))
                }
            })
    }
}

internal fun soupToolArgs(action: String, raw: JsonElement): SoupToolArgs {
    fun invalid(): Nothing = error("soup_invalid_parameters")
    val obj = raw as? JsonObject ?: invalid()
    val keys = when (action) { "current" -> emptySet(); "ask", "submit" -> setOf("session_id", "text"); "hint", "reveal" -> setOf("session_id"); else -> invalid() }
    if (obj.keys != keys) invalid()
    if (action == "current") return SoupToolArgs()
    fun text(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()
    val id = text("session_id")
    if (runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false).not()) invalid()
    val body = if ("text" in keys) text("text").trim().also { soupText(it, if (action == "ask") 1000 else 6000) } else null
    return SoupToolArgs(id, body)
}
