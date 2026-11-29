package me.rerere.rikkahub.data.orbis.body

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.*
import me.rerere.rikkahub.data.orbis.sentinel.*
import me.rerere.rikkahub.service.ChatService
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/** Private local scheduler. No rules/values/prompts are sent to the human sentinel UI. */
class BodyDriveHost private constructor(private val context: Context) {
    private val history = BodyDriveDecisionHistory.open(context)
    private val file = AtomicFile(File(context.noBackupFilesDir, "orbis-body-drives-v1.json"))
    val store = BodyDriveStore(
        read = { if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) file.openRead().use { it.readBytes().toString(Charsets.UTF_8) } else null },
        write = { text ->
            val out = file.startWrite()
            try { out.write(text.toByteArray(Charsets.UTF_8)); file.finishWrite(out) }
            catch (error: Throwable) { file.failWrite(out); throw error }
        },
    ).also { store ->
        store.recover()
        // Carry only still-verifiable terminal receipts across this upgrade. Unknown work is
        // never turned into a remembered choice, and deleted/overwritten receipts are not invented.
        store.snapshot().rules.filter { it.eventId != null && it.lastFiredAt != null &&
            it.outcome in setOf("quiet", "continue", "accepted") }
            .groupBy { Triple(it.assistantId, it.conversationId, it.eventId) }.values.forEach { claims ->
                if (claims.map { it.outcome == "quiet" }.distinct().size == 1) runCatching {
                    history.record(decisionMemory(claims, claims.first().outcome != "quiet", legacy = true))
                }
            }
    }
    private fun decisionMemory(claims: List<BodyDriveRule>, proceed: Boolean, legacy: Boolean = false): BodyDriveDecisionMemory {
        val first = claims.first()
        val at = checkNotNull(first.lastFiredAt)
        return BodyDriveDecisionMemory(checkNotNull(first.eventId), first.assistantId, first.conversationId,
            at, if (proceed) "CONTINUE" else "NO_ACTION", claims.map { BodyDriveReminder(it.id, it.prompt) },
            decidedAt = if (legacy) null else System.currentTimeMillis().takeIf { it >= at },
            origin = if (legacy) "existing_receipt" else "live")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val deciding = ConcurrentHashMap.newKeySet<String>()
    private data class Permit(val rules: List<BodyDriveRule>, val prompt: String, val bodyVersion: Int, val generation: Long) {
        val first get() = rules.first()
        val actionPrompt get() = bodyDriveActionPrompt(prompt)
    }
    // Process-local evidence deliberately expires on restart. An old delivery cannot be replayed.
    private val permits = ConcurrentHashMap<String, Permit>()
    private val runner = ProactiveDecisionRunner(context)
    private fun body(rule: BodyDriveRule): BodyState? {
        val settings = GlobalContext.get().get<SettingsStore>().settingsFlow.value
        if (settings.init || settings.assistants.none { it.id.toString() == rule.assistantId && it.orbisBodyEnabled }) return null
        return OrbisBody.open(context, rule.assistantId).viewSnapshot().takeIf { it.running }
    }
    fun hasActiveRules(): Boolean = store.snapshot().rules.any { it.enabled && body(it) != null }
    private fun valid(p: Permit): Boolean {
        val master = OrbisSentinels.open(context).rules.refresh()
        return master.enabled && master.masterGeneration == p.generation && p.rules.all { claim ->
            val r = store.get(claim.id)
            r != null && r.enabled && r.revision == claim.revision && r.eventId == claim.eventId &&
                r.outcome in setOf("checking", "continue", "accepted")
        } && body(p.first)?.versions?.lastOrNull()?.version == p.bodyVersion
    }
    fun accepts(input: OrbisIncomingEvent, binding: OrbisEventBinding): Boolean {
        val p = permits[input.event_id] ?: return false
        return valid(p) && p.rules.all { store.get(it.id)?.outcome in setOf("continue", "accepted") } &&
            input.source == "body_drive.${p.first.id}" && input.text == p.actionPrompt && input.wake &&
            input.occurred_at == p.first.lastFiredAt && binding.assistantId == p.first.assistantId &&
            binding.conversationId == p.first.conversationId && input.localImage == null && input.workshopImages.isEmpty()
    }
    fun accepts(event: OrbisInboxEvent): Boolean = accepts(OrbisIncomingEvent(event.eventId, event.source,
        event.text, event.wake, event.occurredAt, event.localImage, event.workshopImages),
        OrbisEventBinding(event.assistantId, event.conversationId))

    fun tick(owner: OrbisSentinels, chat: ChatService) {
        permits.entries.removeAll { !valid(it.value) }
        val master = owner.rules.refresh()
        if (!master.enabled) return
        val windows = store.snapshot().rules.filter { it.enabled }.groupBy { it.assistantId to it.conversationId }
        for (rules in windows.values) {
            val rule = rules.first()
            val state = body(rule) ?: continue
            val version = state.versions.lastOrNull() ?: continue
            val values = BodyRules.values(state.snapshot, rule.conversationId, version.definition)
            val now = System.currentTimeMillis()
            // Rearm below threshold even while busy; spent/cooling rules never occupy a window.
            rules.forEach { r -> values[r.dimension]?.let { if (!r.matches(it)) store.reserve(r.id, it, now) } }
            val due = rules.filter { r -> values[r.dimension]?.let { r.isDue(it, now) } == true }
            if (due.isEmpty()) continue
            if (!deciding.add(rule.conversationId)) continue
            scope.launch {
                var claims = emptyList<BodyDriveRule>()
                try {
                    var adapter = OrbisSentinelRule(id = rule.id, assistantId = rule.assistantId,
                        conversationId = rule.conversationId, type = OrbisSentinelType.INTERVAL, prompt = rule.prompt)
                    val conversation = chat.bodyDriveDecisionConversation(Uuid.parse(rule.conversationId),
                        Uuid.parse(rule.assistantId)) ?: return@launch
                    if (!chat.mayRunBodyDriveDecision(conversation.id, conversation.assistantId, conversation)) return@launch
                    val fingerprint = runner.fingerprint(adapter, conversation) ?: return@launch
                    // Re-read after suspension; never reserve an edited rule or an obsolete body version.
                    if (body(rule)?.versions?.lastOrNull()?.version != version.version) return@launch
                    val live = body(rule) ?: return@launch
                    val currentValues = BodyRules.values(live.snapshot, rule.conversationId, version.definition)
                    claims = store.reserveBatch(due, currentValues, System.currentTimeMillis())
                    if (claims.isEmpty()) return@launch
                    val prompt = if (claims.size == 1) claims.single().prompt else
                        "以下 ${claims.size} 条私人驱动同轮触发，合并提醒一次；请综合决定是否行动。\n\n" +
                            claims.joinToString("\n\n") { "[驱动 ${it.id}]\n${it.prompt}" }
                    val p = Permit(claims, prompt, version.version, master.masterGeneration)
                    adapter = adapter.copy(id = p.first.id, prompt = p.prompt)
                    val eventId = checkNotNull(p.first.eventId)
                    permits[eventId] = p
                    val answer = withTimeout(90_000) { runner.decide(adapter, conversation, bodyDrive = true) {
                        check(valid(p) && chat.mayRunBodyDriveDecision(conversation.id, conversation.assistantId, conversation)) { "body_drive_changed" }
                    } }
                    val current = chat.bodyDriveDecisionConversation(conversation.id, conversation.assistantId)
                    val sameContext = current != null && runner.fingerprint(adapter, current) == fingerprint
                    if (!valid(p) || !sameContext || !chat.mayRunBodyDriveDecision(conversation.id, conversation.assistantId, conversation)) {
                        store.finishBatch(claims, "changed"); return@launch
                    }
                    if (answer != null) history.record(decisionMemory(claims, answer))
                    if (answer != true) {
                        if (!store.finishBatch(claims, if (answer == false) "quiet" else "unknown")) store.finishBatch(claims, "changed")
                        return@launch
                    }
                    if (!store.finishBatch(claims, "continue")) { store.finishBatch(claims, "changed"); return@launch }
                    val source = "body_drive.${p.first.id}"
                    chat.bindOrbisEvents(setOf(source), OrbisEventBinding(rule.assistantId, rule.conversationId))
                    if (!valid(p)) { store.finishBatch(claims, "changed"); return@launch }
                    chat.acceptOrbisEvent(OrbisIncomingEvent(eventId, source, p.actionPrompt,
                        occurred_at = p.first.lastFiredAt), expectedSentinelGeneration = p.generation)
                    store.finishBatch(claims, "accepted")
                } catch (cancel: CancellationException) { store.finishBatch(claims, "unknown"); throw cancel }
                catch (_: Exception) { store.finishBatch(claims, "unknown") }
                finally { deciding.remove(rule.conversationId) }
            }
        }
    }

    fun tool(owner: String, conversation: String, action: String, args: JsonObject, invocationKey: String?): JsonObject {
        if (action !in setOf("drive_rules", "drive_history")) require(invocationKey != null) { "body_invocation_missing" }
        fun text(name: String) = (args[name] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("body_parameters_invalid")
        fun revision() = (args["expected_revision"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: error("body_parameters_invalid")
        if (action == "drive_history") {
            fun number(name: String, default: Int) = args[name]?.let {
                (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.intOrNull ?: error("body_parameters_invalid")
            } ?: default
            val page = history.page(owner, conversation, number("offset", 0), number("limit", 20), args["id"]?.let { text("id") })
            return buildJsonObject {
                put("ok", true); put("total", page.total); put("offset", page.offset)
                put("decisions", Json.encodeToJsonElement(page.records))
                put("policy", "仅供本窗口AI读取的私人经历，含真实选择和原始提醒，不编造原因；CONTINUE不是已完成行动。修改/删除驱动保留经历。最近8条简短记录进入后续上下文，完整历史可分页或按id/短编号查询。人类聊天、通知不显示。")
            }
        }
        when (action) {
            "drive_set" -> {
                val spec = args["drive"] as? JsonObject ?: error("body_parameters_invalid")
                require(spec.keys.all { it in setOf("id", "dimension", "threshold", "prompt", "direction", "cooldownMinutes", "rearm", "enabled") }) { "body_parameters_invalid" }
                fun str(name: String, default: String? = null) = spec[name]?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: error("body_parameters_invalid") } ?: default ?: error("body_parameters_invalid")
                val threshold = (spec["threshold"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull ?: error("body_parameters_invalid")
                val cooldown = spec["cooldownMinutes"]?.let { (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.intOrNull ?: error("body_parameters_invalid") } ?: 0
                val enabled = spec["enabled"]?.let { (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.booleanOrNull ?: error("body_parameters_invalid") } ?: true
                val definition = OrbisBody.open(context, owner).snapshot().versions.lastOrNull()?.definition ?: error("body_definition_empty")
                store.put(BodyDriveRule(id = str("id", UUID.nameUUIDFromBytes(checkNotNull(invocationKey).toByteArray()).toString()),
                    assistantId = owner, conversationId = conversation, dimension = str("dimension"), threshold = threshold,
                    prompt = str("prompt"), direction = str("direction", "above"), cooldownMinutes = cooldown,
                    rearm = str("rearm", "after_reset"), enabled = enabled), revision(), definition)
            }
            "drive_delete" -> store.delete(text("id"), owner, conversation, revision())
            "drive_rules" -> Unit
            else -> error("body_parameters_invalid")
        }
        if (action != "drive_rules") OrbisSentinels.open(context).reschedule()
        val state = store.snapshot()
        return buildJsonObject {
            put("ok", true); put("revision", state.revision)
            put("rules", Json.encodeToJsonElement(state.rules.filter { it.assistantId == owner && it.conversationId == conversation }))
            put("policy", "私人驱动设置仅供本窗口AI读取。可用原id修改阈值等完整配置，drive_delete只删驱动、保留身体设计。新增指标先发布身体定义再挂驱动。同窗同轮多条触发合并一次、共享eventId；你可以选择NO_ACTION保持安静，quiet才是已确认的安静结果。默认跌回阈值外才重新武装，不持续催促；after_cooldown须指定cooldownMinutes。身体暂停、模块关闭、哨兵总暂停均不触发。人类状态仅依已有上下文和约定判断。")
        }
    }
    companion object {
        @Volatile private var instance: BodyDriveHost? = null
        fun get(context: Context): BodyDriveHost = instance ?: synchronized(this) {
            instance ?: BodyDriveHost(context.applicationContext).also { instance = it }
        }
    }
}
