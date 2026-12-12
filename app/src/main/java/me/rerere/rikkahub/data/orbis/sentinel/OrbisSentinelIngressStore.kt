package me.rerere.rikkahub.data.orbis.sentinel

import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class SentinelIngressReceipt(
    val source: String,
    val eventId: String,
    val payloadHash: String,
    val occurredAtMs: Long,
    val receivedAtMs: Long,
    /** A crash-left processing record is uncertain, not permission to dispatch again. */
    val status: String = "processing",
    val delivered: Int = 0,
    /** Static first-attempt diagnosis, never inferred from today's rules for an old receipt. */
    val reason: String? = null,
)

@Serializable
private data class SentinelIngressState(val version: Int = 1, val receipts: List<SentinelIngressReceipt> = emptyList())

/** Event metadata only: no coordinates, screenshot, authored prompt or credentials. */
class OrbisSentinelIngressStore(
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val fingerprint: (() -> Any?)? = null,
) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private var existed = false
    private var cachedFingerprint: Any? = null
    private var cachedRaw: String? = null
    private var cachedState: SentinelIngressState? = null

    @Synchronized fun receipt(source: String, id: String): SentinelIngressReceipt? =
        load().receipts.firstOrNull { it.source == source && it.eventId == id }

    @Synchronized fun latest(source: String): SentinelIngressReceipt? =
        load().receipts.filter { it.source == source }.maxByOrNull { it.receivedAtMs }

    /** Returns existing receipts unchanged. Only duplicate=false authorizes first dispatch. */
    @Synchronized fun begin(source: String, id: String, payload: String, occurredAtMs: Long, nowMs: Long): Pair<SentinelIngressReceipt, Boolean> {
        require(source in setOf("touch", "lc_location", "lc_visual", "lc_rest", "lc_manual_test")) { "invalid_sentinel_ingress_source" }
        require(id.matches(Regex("[A-Za-z0-9:._-]{1,180}"))) { "invalid_event_id" }
        require(occurredAtMs in 1..(nowMs + 300_000)) { "invalid_event_time" }
        val before = load()
        val hash = sentinelIdentityHash(payload)
        before.receipts.firstOrNull { it.source == source && it.eventId == id }?.let {
            require(it.payloadHash == hash && it.occurredAtMs == occurredAtMs) { "event_id_conflict" }
            return it to true
        }
        val entry = SentinelIngressReceipt(source, id, hash, occurredAtMs, nowMs)
        save(before.copy(receipts = before.receipts + entry))
        return entry to false
    }

    @Synchronized fun finish(source: String, id: String, status: String, delivered: Int = 0,
        reason: String? = null): SentinelIngressReceipt {
        require(status in setOf("accepted", "suppressed", "no_rules", "unknown", "rejected") && delivered >= 0)
        require(reason == null || (source == "touch" && when (reason) {
            "event_clock_invalid" -> status == "rejected"
            "human_master_paused", "event_before_human_resume" -> status == "suppressed"
            "no_enabled_touch_rules", "event_before_rule_activation" -> status == "no_rules"
            else -> false
        })) { "invalid_touch_receipt_reason" }
        val before = load()
        val entry = checkNotNull(before.receipts.firstOrNull { it.source == source && it.eventId == id })
        if (entry.status != "processing") return entry
        val result = entry.copy(status = status, delivered = delivered, reason = reason)
        save(before.copy(receipts = before.receipts.map { if (it.source == source && it.eventId == id) result else it }))
        return result
    }

    /** A durable downstream execution receipt can resolve an ambiguous result, never re-send it. */
    @Synchronized fun reconcile(source: String, id: String, delivered: Int): SentinelIngressReceipt {
        require(delivered >= 0)
        val before = load()
        val old = checkNotNull(before.receipts.firstOrNull { it.source == source && it.eventId == id })
        if (old.status !in setOf("processing", "unknown")) return old
        val result = old.copy(status = if (delivered > 0) "accepted" else "suppressed", delivered = delivered)
        save(before.copy(receipts = before.receipts.map { if (it.source == source && it.eventId == id) result else it }))
        return result
    }

    private fun load(): SentinelIngressState {
        val fp = fingerprint?.invoke()
        val cached = cachedState
        if (fp != null && fp == cachedFingerprint && cached != null) return cached
        val raw = read() ?: run {
            check(!existed) { "sentinel_ingress_disappeared" }
            cachedFingerprint = null
            cachedRaw = null
            cachedState = null
            return SentinelIngressState()
        }
        if (cached != null && raw == cachedRaw) {
            cachedFingerprint = fp
            return cached
        }
        val value = json.decodeFromString<SentinelIngressState>(raw)
        val seenKeys = HashSet<Pair<String, String>>(value.receipts.size + 1)
        require(value.version == 1 && value.receipts.all { seenKeys.add(it.source to it.eventId) })
        existed = true
        cachedRaw = raw
        cachedState = value
        cachedFingerprint = fp
        return value
    }
    private fun save(state: SentinelIngressState) {
        val encoded = json.encodeToString(state)
        cachedFingerprint = null
        cachedRaw = null
        cachedState = null
        write(encoded)
        check(read() == encoded) { "sentinel_ingress_write_unverified" }
        existed = true
        cachedRaw = encoded
        cachedState = state
        cachedFingerprint = fingerprint?.invoke()
    }
}

fun sentinelIdentityHash(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
