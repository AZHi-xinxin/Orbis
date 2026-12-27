package me.rerere.rikkahub.data.orbis.observation

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.memory.latestMemoryHuman
import java.time.Instant
import kotlin.uuid.Uuid

/** Opt-in metadata only; never reads message bodies or sends additional model/network requests. */
class AiObservationRuntime(private val context: Context, private val db: AppDatabase,
    private val settings: SettingsStore) {
    suspend fun report(snapshot: Settings, assistant: Assistant, conversation: Uuid?,
        messages: List<UIMessage>, model: String, modelChanged: Boolean?): String? =
        begin(snapshot, assistant, conversation, messages, model, modelChanged)?.report

    /** Timeline is independent of the optional 250 ms overview/statistics report. */
    internal suspend fun modelTimelineTurn(snapshot: Settings, assistant: Assistant, conversation: Uuid?,
        receipt: me.rerere.ai.ui.ConfiguredModelReceipt?, scopeSupported: Boolean,
        currentModelRejectionReason: String? = null): ModelTimelineTurn? {
        if (snapshot.init || !snapshot.aiGlobalObservation || conversation == null) return null
        return try {
            withContext(Dispatchers.IO) {
                fun allowed() = settings.settingsFlow.value.let { current ->
                    !current.init && current.aiGlobalObservation && current.assistants.any { it.id == assistant.id }
                }
                if (!allowed()) return@withContext null
                val owner = assistant.id.toString()
                if (db.conversationDao().getSummaryOfAssistant(conversation.toString(), owner) == null)
                    return@withContext null
                val queue = ThemeReturnObservationQueue.open(context)
                queue.initializeConsent(true, settings.settingsFlow.value.readRevision)
                val epoch = queue.enabledEpoch(settings.settingsFlow.value.readRevision) ?: return@withContext null
                ModelTimelineTurn(owner, conversation.toString(), receipt, snapshot.aiModelTimelineAwareness,
                    allowed = { allowed() && withContext(Dispatchers.IO) { queue.isCurrent(epoch) } },
                    aware = { settings.settingsFlow.value.aiModelTimelineAwareness },
                    scopeSupported = scopeSupported,
                    currentRequestRejectionReason = currentModelRejectionReason)
            }
        } catch (cancel: CancellationException) { throw cancel
        } catch (_: Exception) { null }
    }

    internal suspend fun begin(snapshot: Settings, assistant: Assistant, conversation: Uuid?,
        messages: List<UIMessage>, model: String, modelChanged: Boolean?,
        modelIdRejectionReason: String? = null): AiObservationTurn? {
        if (snapshot.init || !snapshot.aiGlobalObservation || conversation == null) return null
        return try {
            withTimeoutOrNull(250) {
                withContext(Dispatchers.IO) {
                    fun allowed() = settings.settingsFlow.value.let { current ->
                        !current.init && current.aiGlobalObservation && current.assistants.any { it.id == assistant.id }
                    }
                    if (!allowed()) return@withContext null
                    val dao = db.conversationDao()
                    val owner = assistant.id.toString()
                    val header = dao.getSummaryOfAssistant(conversation.toString(), owner) ?: return@withContext null
                    val stats = ObservationMeter(context)
                    val longest = stats.durations().sortedByDescending { it.second }.firstNotNullOfOrNull { (id, _) ->
                        dao.getObservationTitle(id)
                    }
                    val lastActive = dao.observationLastActive(owner)
                    val facts = ObservationFacts(
                        header.title.ifBlank { "未命名" }, assistant.name.ifBlank { "未命名" }, model,
                        modelChanged, stats.regenerations(conversation.toString(), latestMemoryHuman(messages)?.id?.toString()),
                        stats.deleted(), db.orbisCompactionDao().observationCount(owner, conversation.toString()),
                        longest, dao.observationWindowCount(owner), snapshot.assistants.size,
                        lastActive?.let { Instant.ofEpochMilli(it).toString() }, observationTts(snapshot),
                        observationToolModels(snapshot),
                        modelIdRejectionReason = modelIdRejectionReason,
                    )
                    if (!allowed()) return@withContext null
                    val queue = ThemeReturnObservationQueue.open(context)
                    queue.initializeConsent(true, settings.settingsFlow.value.readRevision)
                    // A proactive/event wake must not borrow a previous human message to consume this.
                    val claim = queue.claim(owner, conversation.toString(), isThemeReturnHumanTurn(messages),
                        settings.settingsFlow.value.readRevision)
                        ?: return@withContext null
                    AiObservationTurn(observationReport(facts.copy(themeReturn = claim.notice))) {
                        allowed() && withContext(Dispatchers.IO) {
                            runCatching { queue.isCurrent(claim.epoch) }.getOrDefault(false)
                        }
                    }
                }
            }
        } catch (cancel: CancellationException) { throw cancel
        } catch (_: Exception) { null }
    }
}

internal fun isThemeReturnHumanTurn(messages: List<UIMessage>): Boolean {
    val lastUser = messages.lastOrNull { it.role == MessageRole.USER } ?: return false
    return latestMemoryHuman(listOf(lastUser)) != null
}

/** Frozen for one generation. A revoked consent epoch never resumes in the same tool/retry chain. */
internal class AiObservationTurn(val report: String, private val allowed: suspend () -> Boolean) {
    private var revoked = false
    suspend fun project(messages: List<UIMessage>): List<UIMessage> {
        if (!allowed()) revoked = true
        // GenerationInputSnapshot already owns placement and rebase. Leave every prepared byte
        // alone while allowed; revocation removes only its exact host-owned observation parts.
        return if (revoked) removeObservationProjection(messages) else messages
    }
}

/** Small counters, no content or credentials. Collection is gated at each production caller. */
internal class ObservationMeter(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("orbis-observation-v1", Context.MODE_PRIVATE)
    fun regenerate(window: String, human: String) = add("r:$window:$human", 1)
    fun delete(count: Long) { if (count > 0) add("deleted", count) }
    fun visible(window: String, millis: Long) { if (millis > 0) add("v:$window", millis.coerceAtMost(60_000)) }
    fun deleted(): Long = prefs.getLong("deleted", 0)
    fun regenerations(window: String, human: String?): Long =
        if (human == null) 0 else prefs.getLong("r:$window:$human", 0)
    fun durations(): List<Pair<String, Long>> = prefs.all.entries.mapNotNull { (key, value) ->
        if (key.startsWith("v:") && value is Long && value > 0) key.removePrefix("v:") to value else null
    }
    private fun add(key: String, amount: Long) = synchronized(lock) {
        val previous = prefs.getLong(key, 0).coerceAtLeast(0)
        prefs.edit().putLong(key, previous + amount.coerceAtMost(Long.MAX_VALUE - previous)).apply()
    }
    companion object { private val lock = Any() }
}
