package me.rerere.rikkahub.data.orbis.body

import me.rerere.ai.ui.HostUserAddress
import java.math.BigDecimal
import java.math.RoundingMode
import kotlinx.coroutines.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.isOrbisVoiceNote
import me.rerere.rikkahub.data.model.voiceNoteTranscript
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRecord
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallStatus

data class BodyStatusOptions(val enabled: Boolean, val keywordsEnabled: Boolean)

/** Bridges accepted human input to model input without blocking acceptance or replaying events.
 * Only short reports live in RAM. Existing atomic body receipts recover the same wake on restart.
 */
class BodyStatusRuntime(
    private val scope: CoroutineScope,
    private val options: (String) -> BodyStatusOptions?,
    private val open: (String) -> BodyRepository,
    private val waitMillis: Long = 1500,
) {
    private data class Key(val owner: String, val conversation: String, val message: String)
    private val reports = LinkedHashMap<Key, CompletableDeferred<String?>>()
    private val ownerTail = mutableMapOf<String, CompletableDeferred<String?>>()

    private fun enabled(owner: String) = options(owner)?.enabled == true

    /** Register synchronously BEFORE launching generation. Disk work remains off the UI thread. */
    fun recordHuman(owner: String, conversation: String, message: UIMessage) {
        if (!message.isBodyHuman()) return
        recordAcceptedHuman(owner, conversation, message, message.bodyHumanText())
    }

    /** Host-owned microphone record only; never scan the sentinel prompt or a previous turn. */
    internal fun recordVoiceWake(owner: String, conversation: String, message: UIMessage,
        record: OrbisVoiceCallRecord) {
        if (!message.isBodyVoiceWake() || record.id != message.orbisVoiceCallId ||
            record.assistantId != owner || record.conversationId != conversation ||
            record.status != OrbisVoiceCallStatus.ACTIVE || record.wakeBoundaryMessageId != null ||
            record.wakePhrase == null) return
        val turn = record.wakeTurns.singleOrNull { it.eventId == message.orbisEvent?.eventId } ?: return
        val text = record.transcript.singleOrNull { it.id == turn.transcriptId && it.role == "USER" }
            ?.content?.takeIf { it.isNotBlank() } ?: return
        recordAcceptedHuman(owner, conversation, message, text.take(32000))
    }

    private fun recordAcceptedHuman(owner: String, conversation: String, message: UIMessage, text: String) {
        if (!enabled(owner)) return
        val key = Key(owner, conversation, message.id.toString())
        val result = CompletableDeferred<String?>()
        val previous: CompletableDeferred<String?>?
        synchronized(reports) {
            if (reports.containsKey(key)) return
            previous = ownerTail.put(owner, result)
            remember(key, result)
        }
        val job = scope.launch(Dispatchers.IO) {
            try {
                previous?.await() // Keep accepted human inputs in order for this owner.
                val current = options(owner)
                if (current?.enabled != true) return@launch
                val repo = open(owner)
                result.complete(synchronized(repo) {
                    repo.human(conversation, key.message, text, current.keywordsEnabled)
                    // A duplicate from a fork must not borrow the original window's state.
                    if (repo.receiptSeq("human:${key.message}") != null) repo.statusForHuman(conversation, key.message)
                    else repo.viewSnapshot().let { state ->
                        // Paused manual definitions do not create human receipts. They may still
                        // report their frozen values now, but never backfill an old input later.
                        state.versions.lastOrNull()?.definition?.takeIf {
                            !state.running && it.triggerMode == "manual" && !state.injectionConfig().enabled
                        }
                            ?.let { formatBodyStatus(it, BodyRules.values(state.snapshot, conversation, it)) }
                    }
                })
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Optional simulator failures cannot fail a chat. */ }
            finally {
                result.complete(null)
                synchronized(reports) { if (ownerTail[owner] === result) ownerTail.remove(owner) }
            }
        }
        job.invokeOnCompletion { result.complete(null) }
    }

    /** Never scan old text here: retries, approvals and process recovery are read-only. */
    suspend fun begin(
        owner: String,
        conversation: String,
        messages: List<UIMessage>,
        address: HostUserAddress = HostUserAddress(),
        assistantName: String = "",
    ): BodyStatusTurn? {
        if (!enabled(owner)) return null
        val human = messages.lastOrNull { it.role == MessageRole.USER }
            ?.takeIf { it.isBodyHuman() || it.isBodyVoiceWake() } ?: return null
        val key = Key(owner, conversation, human.id.toString())
        val result = synchronized(reports) {
            reports[key] ?: CompletableDeferred<String?>().also { deferred ->
                remember(key, deferred)
                val job = scope.launch(Dispatchers.IO) {
                    try {
                        if (enabled(owner)) deferred.complete(open(owner).statusForHuman(conversation, key.message))
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Missing/corrupt state is not a fabricated status. */ }
                    finally { deferred.complete(null) }
                }
                job.invokeOnCompletion { deferred.complete(null) }
            }
        }
        val report = withTimeoutOrNull(waitMillis) { result.await() } ?: return null
        if (!enabled(owner)) return null
        return BodyStatusTurn(addressBodyStatusReport(report, address, assistantName)) { enabled(owner) }
    }

    private fun remember(key: Key, result: CompletableDeferred<String?>) {
        reports[key] = result
        while (reports.size > 256) reports.remove(reports.keys.first())
    }
}

/** Each section has its own permission. Revoked text stays out for the rest of this turn. */
class BodyStatusTurn private constructor(private val sections: List<Section>) {
    internal constructor(report: String, enabled: () -> Boolean) : this(listOf(Section(report, enabled)))

    private class Section(val text: String, val enabled: () -> Boolean) {
        private var revoked = false
        fun current(): String? {
            if (!revoked && !enabled()) revoked = true
            return text.takeUnless { revoked }
        }
    }

    val report: String get() = sections.mapNotNull { it.current() }.joinToString("\n\n")
    internal fun withPrivateReport(extra: String, enabled: () -> Boolean = sections.first().enabled) =
        BodyStatusTurn(sections + Section(extra, enabled))
    internal fun project(messages: List<UIMessage>): List<UIMessage> = projectBodyStatus(messages, report)
}

/** Shared by ordinary chats and hidden decisions, including those without a body status receipt. */
internal suspend fun BodyStatusTurn?.withBodyDriveHistory(
    assistant: Assistant,
    currentOwner: () -> Assistant?,
    load: suspend () -> String?,
): BodyStatusTurn? {
    fun Assistant.allowsHistory() = orbisBodyEnabled && orbisBodyDriveHistoryAutoInject
    fun allowed() = currentOwner()?.let { it.id == assistant.id && it.allowsHistory() } == true
    if (!assistant.allowsHistory() || !allowed()) return this
    val history = load() ?: return this
    if (!allowed()) return this
    return this?.withPrivateReport(history, ::allowed) ?: BodyStatusTurn(history, ::allowed)
}

private fun UIMessage.isBodyHuman(): Boolean = role == MessageRole.USER && !isSynthetic &&
    // recordHuman is called only for newly accepted input; begin recovers an exact receipt.
    // The optional model-facing timestamp is a display preference, not proof of human input.
    orbisEvent == null && getTools().isEmpty() &&
    (orbisVoiceCallKind == null || orbisVoiceCallKind == "turn")

/** This only permits an exact stored receipt lookup; it never makes event text human-authored. */
private fun UIMessage.isBodyVoiceWake(): Boolean = role == MessageRole.USER && !isSynthetic &&
    getTools().isEmpty() && orbisVoiceCallKind == "wake" && orbisVoiceCallId != null &&
    orbisEvent?.let { it.recordId == id.toString() && it.source == "voice_wake.$orbisVoiceCallId" } == true

/** Read accepted content, not provider projections: their labels/acoustics are not human words.
 * A voice note keeps the confirmed transcript in its audio part. Never re-transcribe the file,
 * use the discarded original transcript, or scan assistant tool output as human input.
 */
private fun UIMessage.bodyHumanText(): String = parts.mapNotNull { part ->
    when (part) {
        is UIMessagePart.Text -> part.text
        is UIMessagePart.Audio -> part.takeIf { it.isOrbisVoiceNote() }?.voiceNoteTranscript()
        else -> null
    }
}.joinToString("\n").take(32000)

/** Exact message receipt, exact conversation and historical rule version. No stale window fallback. */
internal fun BodyRepository.statusForHuman(conversation: String, message: String): String? = synchronized(this) {
    val seq = receiptSeq("human:$message") ?: return@synchronized null
    val state = snapshot()
    val log = state.logs.find { it.seq == seq && it.conversation == conversation &&
        (it.event == "host_human" || it.event == "host_cooling") } ?: return@synchronized null
    log.injection?.let { return@synchronized it.report }
    val definition = state.versions.find { it.version == log.version }?.definition ?: return@synchronized null
    formatBodyStatus(definition, log.values)
}

internal fun formatBodyStatus(definition: BodyDefinition, values: Map<String, Double>): String? {
    if (definition.dimensions.isEmpty() || definition.dimensions.any { values[it.id]?.isFinite() != true }) return null
    fun number(value: Double) = BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    // Labels are assistant-defined data, not prompt instructions. Escape delimiters and controls.
    fun label(value: String) = kotlinx.serialization.json.JsonPrimitive(value).toString()
    return "【当前AI身体数据】\n【当前身体状态：" + definition.dimensions.joinToString("；") {
        "${label(it.label)}：${number(values.getValue(it.id))}${if (it.isPrivate) "（私密）" else ""}"
    } + "】" + if (definition.dimensions.any { it.isPrivate }) "" else ""
}

private const val LEGACY_BODY_STATUS_PREFIX = "【当前AI身体数据】\n"

internal fun sanitizeBodyAssistantName(assistantName: String): String =
    assistantName.replace(Regex("[\\p{Cntrl}\\r\\n]+"), " ").trim().take(64)

internal fun bodyStatusPanelTitle(assistantName: String): String {
    val name = sanitizeBodyAssistantName(assistantName)
    return if (name.isEmpty()) "此刻的身体状态" else "${name}此刻的身体状态"
}

internal fun bodyStatusOwnershipHeader(assistantName: String): String {
    val name = sanitizeBodyAssistantName(assistantName)
    return if (name.isEmpty()) "【当前AI此刻的身体状态】" else "【${name}此刻的身体状态】"
}

/** Applies assistant ownership framing at projection time; persisted receipts and authored prose stay untouched. */
internal fun addressBodyStatusReport(
    report: String,
    address: HostUserAddress,
    assistantName: String = "",
): String {
    if (report.isBlank()) return report
    val header = bodyStatusOwnershipHeader(assistantName)
    if (report.startsWith("$header\n")) return report
    val body = if (report.startsWith(LEGACY_BODY_STATUS_PREFIX)) {
        report.removePrefix(LEGACY_BODY_STATUS_PREFIX)
    } else {
        report
    }
    return "$header\n$body"
}
