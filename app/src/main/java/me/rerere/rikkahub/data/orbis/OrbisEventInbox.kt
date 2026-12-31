@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package me.rerere.rikkahub.data.orbis

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.UUID
import me.rerere.rikkahub.data.orbis.external.ExternalChatDelivery
import me.rerere.rikkahub.data.orbis.external.isExternalChatSource

val ORBIS_EVENT_SOURCES = setOf("rikka_sentinel", "lc_sentinel", "self_reminder", "legacy_sentinel")

/** Native rule identities are internal only; HTTP routes retain their static source allow-list. */
fun isNativeSentinelSource(source: String): Boolean = source.startsWith("native_sentinel.") &&
    Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}").matches(source.removePrefix("native_sentinel."))
fun isImageWorkshopSource(source: String): Boolean = source.startsWith("image_workshop.") &&
    Regex("[a-f0-9-]{36}").matches(source.removePrefix("image_workshop."))
fun isPetEventSource(source: String) = source.startsWith("pet_room.") &&
    Regex("[a-f0-9-]{36}").matches(source.removePrefix("pet_room."))
fun isMarketEventSource(source: String) = source.startsWith("market.") && runCatching {
    UUID.fromString(source.removePrefix("market.")).toString() == source.removePrefix("market.")
}.getOrDefault(false)
fun isGatheringEventSource(source: String) = source.startsWith("gathering.") && runCatching {
    UUID.fromString(source.removePrefix("gathering.")).toString() == source.removePrefix("gathering.")
}.getOrDefault(false)
fun isTabletopEventSource(source:String)=source.startsWith("tabletop.") &&
    source.removePrefix("tabletop.").split('.').let { ids -> ids.size==2 && ids.all { id ->
        runCatching { UUID.fromString(id).toString()==id }.getOrDefault(false)
    } }
fun isVoiceArchiveEventSource(source: String): Boolean = source.startsWith("voice_archive.") &&
    Regex("[A-Za-z0-9_-]{1,128}").matches(source.removePrefix("voice_archive."))
fun isVoiceWakeEventSource(source: String): Boolean = source.startsWith("voice_wake.") && runCatching {
    UUID.fromString(source.removePrefix("voice_wake.")).toString() == source.removePrefix("voice_wake.")
}.getOrDefault(false)
fun isBodyDriveEventSource(source: String): Boolean = source.startsWith("body_drive.") && runCatching {
    UUID.fromString(source.removePrefix("body_drive.")).toString() == source.removePrefix("body_drive.")
}.getOrDefault(false)
fun isHumanPatEventSource(source: String): Boolean = source.startsWith("human_pat.") && runCatching {
    UUID.fromString(source.removePrefix("human_pat.")).toString() == source.removePrefix("human_pat.")
}.getOrDefault(false)
fun isAppLockUnlockEventSource(source: String): Boolean = source.startsWith("app_lock_unlock.") &&
    source.removePrefix("app_lock_unlock.").split('.').let { ids ->
        ids.size == 2 && ids.all { id ->
            runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
        }
    }
fun isEncounterEventSource(source: String): Boolean = source.startsWith("encounter.") &&
    source.removePrefix("encounter.").split('.').let { ids ->
        ids.size == 2 && ids.all { id ->
            runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
        }
    }
private fun validEventSource(source: String) = source in ORBIS_EVENT_SOURCES || isDeviceEventSource(source) || isExternalChatSource(source) || isBodyDriveEventSource(source) || isHumanPatEventSource(source) || isAppLockUnlockEventSource(source) || isEncounterEventSource(source) || isVoiceWakeEventSource(source) || isVoiceArchiveEventSource(source) || isNativeSentinelSource(source) || isImageWorkshopSource(source) || isPetEventSource(source) || isMarketEventSource(source) || isTabletopEventSource(source) || isGatheringEventSource(source)

class OrbisEventCancelledBeforeAcceptException : IllegalStateException("event_cancelled_before_accept")

@Serializable
data class OrbisEventBinding(val assistantId: String, val conversationId: String, val enabled: Boolean = true)

@Serializable
data class OrbisIncomingEvent(val event_id: String, val source: String, val text: String, val wake: Boolean = true,
    val occurred_at: Long? = null, val localImage: String? = null,
    val workshopImages: List<String> = emptyList(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val externalChat: ExternalChatDelivery? = null)

@Serializable
data class OrbisInboxEvent(
    val id: String = UUID.randomUUID().toString(),
    val eventId: String,
    val source: String,
    val text: String,
    val wake: Boolean,
    val assistantId: String,
    val conversationId: String,
    val receivedAt: Long,
    val state: String = "accepted",
    val error: String? = null,
    val occurredAt: Long? = null,
    val localImage: String? = null,
    val sentinelGeneration: Long? = null,
    // New deliveries are visible independently of model admission. Legacy receipts never opt in.
    val independentDelivery: Boolean = false,
    val attemptStarted: Boolean = false,
    val historyCommitted: Boolean = false,
    val workshopImages: List<String> = emptyList(),
    val updatedAt: Long? = null,
    // Presentation only: closing a notification never acknowledges or replays its work.
    val notificationDismissed: Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val externalChat: ExternalChatDelivery? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val externalCallbackStatus: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val externalResult: me.rerere.rikkahub.data.orbis.external.ExternalChatResult? = null,
)

fun OrbisInboxEvent.needsIndependentDispatch(): Boolean =
    independentDelivery && !attemptStarted && state == "accepted"

fun OrbisInboxEvent.isConversationNotification(assistant: String, conversation: String): Boolean =
    !isBodyDriveEventSource(source) && independentDelivery && !historyCommitted && !notificationDismissed && assistantId == assistant && conversationId == conversation &&
        state !in setOf("suppressed", "target_invalid")

@Serializable
data class OrbisInboxState(val version: Int = 1,
    val bindings: Map<String, OrbisEventBinding> = emptyMap(),
    val events: List<OrbisInboxEvent> = emptyList(),
    val historyReceipts: List<OrbisEventHistoryReceipt> = emptyList(),
    val lastCleanup: OrbisHistoryCleanupReceipt? = null)

/** Metadata is retained for deduplication and scheduler high-water marks; original text is gone. */
@Serializable
data class OrbisEventHistoryReceipt(val event: OrbisInboxEvent, val contentHash: String)

fun OrbisInboxState.lastWakeAt(conversationId: String): Long =
    (events.asSequence() + historyReceipts.asSequence().map { it.event }).filter {
        it.conversationId == conversationId && it.state !in setOf("suppressed", "skipped", "failed", "target_invalid")
    }.maxOfOrNull { it.receivedAt } ?: 0L

/** One durable receipt per source/id. The state is committed before publishing or queueing.
 * Read/serialization/storage failures never silently replace the existing inbox with an empty one.
 * History cleanup is explicit or human opt-in and always retains terminal deduplication receipts.
 */
class OrbisEventInbox(private val read: () -> String?, private val write: (String) -> Unit) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutable = MutableStateFlow(read()?.let {
        require(it.toByteArray().size <= MAX_BYTES) { "event_inbox_too_large" }
        json.decodeFromString<OrbisInboxState>(it).also { state ->
            require(state.version == 1) { "event_inbox_version_unsupported" }
        }
    } ?: OrbisInboxState())
    val state = mutable.asStateFlow()
    private val statusListeners = java.util.concurrent.CopyOnWriteArrayList<(OrbisInboxEvent) -> Unit>()
    private var recoveryNeeded = false

    fun addStatusListener(listener: (OrbisInboxEvent) -> Unit) {
        statusListeners.addIfAbsent(listener)
    }

    /** A failed read-back blocks mutations until the committed disk state can be recovered. */
    private fun ensureReadable() {
        if (!recoveryNeeded) return
        val raw = read() ?: run {
            check(mutable.value == OrbisInboxState()) { "event_inbox_recovery_required" }
            recoveryNeeded = false
            return
        }
        require(raw.toByteArray().size <= MAX_BYTES) { "event_inbox_too_large" }
        val value = json.decodeFromString<OrbisInboxState>(raw)
        require(value.version == 1) { "event_inbox_version_unsupported" }
        mutable.value = value
        recoveryNeeded = false
    }

    @Synchronized
    fun bind(sources: Set<String>, binding: OrbisEventBinding) {
        ensureReadable()
        require(sources.isNotEmpty() && sources.all(::validEventSource)) { "invalid_event_source" }
        UUID.fromString(binding.assistantId); UUID.fromString(binding.conversationId)
        commit(state.value.copy(bindings = state.value.bindings + sources.associateWith { binding }))
    }

    @Synchronized
    fun binding(source: String): OrbisEventBinding? { ensureReadable(); return state.value.bindings[source]?.takeIf { it.enabled } }

    @Synchronized
    fun accept(input: OrbisIncomingEvent, expected: OrbisEventBinding, now: Long, sentinelGeneration: Long? = null,
        independentDelivery: Boolean = false,
        beforeCommitNew: (((String, String) -> OrbisInboxEvent?) -> Boolean)? = null): Pair<OrbisInboxEvent, Boolean> {
        ensureReadable()
        require(validEventSource(input.source)) { "invalid_event_source" }
        require((input.externalChat != null) == isExternalChatSource(input.source)) { "invalid_external_chat_payload" }
        require(input.localImage == null || (isNativeSentinelSource(input.source) &&
            Regex("[a-f0-9]{64}\\.jpg").matches(input.localImage))) { "invalid_event_attachment" }
        require(input.workshopImages.isEmpty() || (isImageWorkshopSource(input.source) &&
            input.workshopImages.size <= 16 && input.workshopImages.distinct().size == input.workshopImages.size &&
            input.workshopImages.all { Regex("[a-f0-9]{64}\\.(png|jpg|webp)").matches(it) })) { "invalid_event_attachment" }
        require(input.event_id.length in 1..180 && input.event_id.all { it.isLetterOrDigit() || it in ":._-" }) { "invalid_event_id" }
        // A trusted body batch can carry all 64 individually bounded private reminders.
        // ChatService verifies its process-local permit before this storage entry point.
        val textLimit = if (isExternalChatSource(input.source)) MAX_BYTES else if (isBodyDriveEventSource(input.source)) 1024 * 1024 else 64 * 1024
        require(input.text.isNotBlank() && input.text.toByteArray().size <= textLimit) { "invalid_event_text" }
        require(input.occurred_at == null || (input.occurred_at in 1L..253402300799999L &&
            input.occurred_at <= now.coerceAtMost(Long.MAX_VALUE - 300_000L) + 300_000L)) { "invalid_event_time" }
        state.value.events.firstOrNull { it.source == input.source && it.eventId == input.event_id }?.let {
            require(it.text == input.text && it.wake == input.wake && it.localImage == input.localImage &&
                it.workshopImages == input.workshopImages &&
                it.externalChat?.fingerprint == input.externalChat?.fingerprint) { "event_id_conflict" }
            // Compatibility replays may lack a timestamp. Never backfill or alter the first receipt.
            require(it.occurredAt == null || input.occurred_at == null || it.occurredAt == input.occurred_at) { "event_id_conflict" }
            return it to true
        }
        state.value.historyReceipts.firstOrNull { it.event.source == input.source && it.event.eventId == input.event_id }?.let {
            require(it.contentHash == contentHash(input.text, input.wake, input.localImage, input.workshopImages) &&
                it.event.externalChat?.fingerprint == input.externalChat?.fingerprint) { "event_id_conflict" }
            require(it.event.occurredAt == null || input.occurred_at == null || it.event.occurredAt == input.occurred_at) { "event_id_conflict" }
            return it.event to true
        }
        require(binding(input.source) == expected) { "event_target_changed" }
        require(isExternalChatSource(input.source) || state.value.events.size < 2000) { "event_inbox_full" }
        if (beforeCommitNew != null && !beforeCommitNew { src, eid -> receipt(src, eid) }) {
            throw OrbisEventCancelledBeforeAcceptException()
        }
        val event = OrbisInboxEvent(eventId = input.event_id, source = input.source,
            text = input.text, wake = input.wake, assistantId = expected.assistantId,
            conversationId = expected.conversationId, receivedAt = now, occurredAt = input.occurred_at,
            localImage = input.localImage, sentinelGeneration = sentinelGeneration,
            independentDelivery = independentDelivery, workshopImages = input.workshopImages, externalChat = input.externalChat)
        commit(state.value.copy(events = state.value.events + event))
        return event to false
    }

    @Synchronized
    fun saveExternalResult(id: String, result: me.rerere.rikkahub.data.orbis.external.ExternalChatResult) {
        ensureReadable()
        val event = state.value.events.firstOrNull { it.id == id } ?: return
        if (event.externalResult != null || event.externalChat == null) return
        commit(state.value.copy(events = state.value.events.map {
            if (it.id == id) it.copy(externalResult = result) else it
        }))
    }

    @Synchronized
    fun markExternalCallback(id: String, status: String) {
        ensureReadable()
        commit(state.value.copy(events = state.value.events.map {
            if (it.id == id && it.externalChat != null) it.copy(externalCallbackStatus = status) else it
        }))
    }

    @Synchronized
    fun get(id: String): OrbisInboxEvent? { ensureReadable(); return state.value.events.firstOrNull { it.id == id }
        ?: state.value.historyReceipts.firstOrNull { it.event.id == id }?.event }

    @Synchronized
    fun dismissNotification(id: String, assistantId: String, conversationId: String) {
        val event = get(id) ?: return
        require(event.assistantId == assistantId && event.conversationId == conversationId) { "event_target_changed" }
        if (!event.independentDelivery || event.notificationDismissed) return
        commit(state.value.copy(events = state.value.events.map {
            if (it.id == id) it.copy(notificationDismissed = true) else it
        }))
    }

    /** Commit the one-shot claim BEFORE starting a coroutine/model. Crashes cannot replay it. */
    @Synchronized
    fun claimIndependentDispatch(id: String): Boolean {
        val event = get(id) ?: return false
        if (!event.needsIndependentDispatch() || !targetStillMatches(event)) return false
        commit(state.value.copy(events = state.value.events.map {
            if (it.id == id) it.copy(attemptStarted = true, state = "queued", error = null) else it
        }))
        return true
    }

    /** Recovery authority requires a disk read-back, not only the published in-memory receipts. */
    @Synchronized
    fun verifySuppressed(conversationId: String, ids: Set<String>): Boolean = try {
        val raw = read()
        val persisted = if (raw == null) {
            check(state.value == OrbisInboxState())
            OrbisInboxState()
        } else {
            require(raw.toByteArray().size <= MAX_BYTES)
            json.decodeFromString<OrbisInboxState>(raw)
        }
        persisted == state.value && ids.all { id -> persisted.events.any {
            it.id == id && it.conversationId == conversationId && it.state == "suppressed"
        } }
    } catch (_: Exception) { false }

    @Synchronized
    fun receipt(source: String, eventId: String): OrbisInboxEvent? { ensureReadable(); return state.value.events.firstOrNull {
        it.source == source && it.eventId == eventId
    } ?: state.value.historyReceipts.firstOrNull { it.event.source == source && it.event.eventId == eventId }?.event }

    @Synchronized
    fun mark(id: String, status: String, error: String? = null, now: Long = System.currentTimeMillis()) {
        ensureReadable()
        require(status in STATES)
        // A late callback can never recreate a cleaned-up terminal delivery.
        if (state.value.historyReceipts.any { it.event.id == id }) return
        check(state.value.events.any { it.id == id }) { "event_missing" }
        // A late cancelled/completed coroutine must not overwrite an explicit human suppression.
        if (state.value.events.first { it.id == id }.state in setOf("suppressed", "skipped")) return
        var updatedEvent: OrbisInboxEvent? = null
        commit(state.value.copy(events = state.value.events.map {
            if (it.id == id) {
                it.copy(state = status, error = error, updatedAt = maxOf(now, it.receivedAt, it.updatedAt ?: 0),
                    historyCommitted = it.historyCommitted || it.independentDelivery &&
                        status in setOf("displayed", "generating", "replied", "pending_tool")).also { next ->
                    updatedEvent = next
                }
            } else it
        }))
        updatedEvent?.let { ev ->
            statusListeners.forEach { listener -> runCatching { listener(ev) } }
        }
    }

    @Synchronized
    fun targetStillMatches(event: OrbisInboxEvent): Boolean = binding(event.source)?.let {
        it.assistantId == event.assistantId && it.conversationId == event.conversationId
    } == true

    /** Only proven completed notifications. Recovery evidence and workshop jobs stay untouched. */
    private fun candidates(before: OrbisInboxState, cutoff: Long, protectedEventIds: Set<String>) = before.events.filter {
        it.receivedAt < cutoff && (it.updatedAt ?: it.receivedAt) < cutoff &&
            it.eventId !in protectedEventIds && !isImageWorkshopSource(it.source) &&
            (it.state == "replied" || it.state == "displayed" && !it.wake) &&
            (!it.independentDelivery || it.historyCommitted)
    }

    @Synchronized
    fun historyPreview(now: Long, keepDays: Int, protectedEventIds: Set<String> = emptySet()): OrbisHistoryPreview {
        ensureReadable()
        val before = state.value
        val found = candidates(before, historyCutoff(now, keepDays), protectedEventIds)
        return OrbisHistoryPreview(found.size, before.events.size - found.size, json.encodeToString(before).toByteArray().size)
    }

    private fun retainRecentHistoryReceipts(
        receipts: List<OrbisEventHistoryReceipt>,
        now: Long,
        receiptKeepDays: Int = ORBIS_HISTORY_RECEIPT_RETENTION_DAYS,
    ): List<OrbisEventHistoryReceipt> {
        val cutoff = historyCutoff(now, receiptKeepDays)
        if (cutoff <= 0L) return receipts
        return receipts.filter { receipt ->
            maxOf(receipt.event.receivedAt, receipt.event.updatedAt ?: 0L) >= cutoff
        }
    }

    /** Prunes archived inbox history receipts older than [keepDays]. */
    @Synchronized
    fun pruneExpiredHistoryReceipts(
        now: Long,
        keepDays: Int = ORBIS_HISTORY_RECEIPT_RETENTION_DAYS,
    ): Int {
        ensureReadable()
        val before = state.value
        val kept = retainRecentHistoryReceipts(before.historyReceipts, now, keepDays)
        val removed = before.historyReceipts.size - kept.size
        if (removed > 0) {
            commit(before.copy(historyReceipts = kept))
        }
        return removed
    }

    /** Receipt and history replacement are one atomic-file commit. Retrying an operation is safe. */
    @Synchronized
    fun cleanHistory(now: Long, keepDays: Int, protectedEventIds: Set<String>, operationId: String): OrbisHistoryCleanupReceipt {
        ensureReadable()
        require(runCatching { UUID.fromString(operationId).toString() == operationId }.getOrDefault(false)) { "invalid_cleanup_operation" }
        val before = state.value
        before.lastCleanup?.takeIf { it.operationId == operationId }?.let { return it }
        val found = candidates(before, historyCutoff(now, keepDays), protectedEventIds)
        val ids = found.map { it.id }.toSet()
        val combinedReceipts = before.historyReceipts + found.map {
            OrbisEventHistoryReceipt(it.copy(text = "", error = null, externalResult = null, externalChat = it.externalChat?.copy(parts = emptyList(), callbackUrl = null, callbackHeaders = emptyMap())), contentHash(it.text, it.wake, it.localImage, it.workshopImages))
        }
        val after = before.copy(
            events = before.events.filterNot { it.id in ids },
            historyReceipts = retainRecentHistoryReceipts(combinedReceipts, now),
        )
        var result = OrbisHistoryCleanupReceipt(operationId, found.size, after.events.size, before.events.size - found.size,
            json.encodeToString(before).toByteArray().size, 0, now)
        // Include the persisted operation receipt itself in the actual serialized-byte count.
        repeat(3) { result = result.copy(bytesAfter = json.encodeToString(after.copy(lastCleanup = result)).toByteArray().size) }
        commit(after.copy(lastCleanup = result))
        return result
    }

    private fun contentHash(text: String, wake: Boolean, image: String?, images: List<String>): String {
        val canonical = json.encodeToString(listOf(text, wake.toString(), image) + images)
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun commit(value: OrbisInboxState) {
        val serialized = json.encodeToString(value)
        require(serialized.toByteArray().size <= MAX_BYTES) { "event_inbox_full" }
        try {
            write(serialized)
            check(read() == serialized) { "event_inbox_verify_failed" }
            mutable.value = value
        } catch (error: Exception) {
            recoveryNeeded = true
            // A write may have succeeded before throwing. Recover if readable; otherwise stay locked.
            runCatching { ensureReadable() }
            throw error
        }
    }

    companion object {
        private const val MAX_BYTES = 8 * 1024 * 1024
        val STATES = setOf("accepted", "queued", "displayed", "generating", "replied", "pending_tool", "unknown", "target_invalid", "failed", "suppressed", "skipped")
        fun tokenMatches(expected: String, actual: String?): Boolean = expected.length >= 32 &&
            actual != null && actual.length <= 256 && MessageDigest.isEqual(expected.toByteArray(), actual.toByteArray())
    }
}
