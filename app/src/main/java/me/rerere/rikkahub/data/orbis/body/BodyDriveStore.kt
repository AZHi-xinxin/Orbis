package me.rerere.rikkahub.data.orbis.body

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/** AI-owned configuration. No human presentation or general sentinel rule list reads this store. */
@Serializable data class BodyDriveRule(
    val id: String, val assistantId: String, val conversationId: String,
    val dimension: String, val threshold: Double, val prompt: String,
    val direction: String = "above", val cooldownMinutes: Int = 0,
    val rearm: String = "after_reset", val enabled: Boolean = true,
    val revision: Long = 1, val armed: Boolean = true, val lastFiredAt: Long? = null,
    val eventId: String? = null, val outcome: String? = null,
)
@Serializable data class BodyDriveState(val schema: Int = 1, val revision: Long = 0,
    val rules: List<BodyDriveRule> = emptyList())

fun BodyDriveRule.matches(value: Double): Boolean = value.isFinite() &&
    if (direction == "above") value >= threshold else value <= threshold

fun BodyDriveRule.isDue(value: Double, now: Long): Boolean = enabled && matches(value) &&
    now >= (lastFiredAt ?: 0) && (armed || rearm == "after_cooldown") &&
    (lastFiredAt == null || now - lastFiredAt >= cooldownMinutes * 60_000L)

class BodyDriveStore(private val read: () -> String?, private val write: (String) -> Unit) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }
    private var state = read()?.let { json.decodeFromString<BodyDriveState>(it).also(::validate) } ?: BodyDriveState()
    private fun validate(s: BodyDriveState) {
        require(s.schema == 1 && s.revision >= 0 && s.rules.map { it.id }.distinct().size == s.rules.size) { "body_drive_store_invalid" }
        s.rules.forEach { r ->
            require(listOf(r.id, r.assistantId, r.conversationId).all { runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) }) { "body_drive_identity_invalid" }
            require(BodyRules.id(r.dimension) && r.threshold.isFinite() && r.direction in setOf("above", "below") &&
                r.prompt.isNotBlank() && r.prompt.length <= 4000 && r.revision > 0 && r.cooldownMinutes >= 0 &&
                r.rearm in setOf("after_reset", "after_cooldown") && (r.rearm != "after_cooldown" || r.cooldownMinutes > 0)) { "body_drive_rule_invalid" }
        }
    }
    private var uncertain = false
    private fun ensureReadable() {
        if (!uncertain) return
        state = json.decodeFromString<BodyDriveState>(checkNotNull(read()) { "body_drive_store_unavailable" }).also(::validate)
        uncertain = false
    }
    private fun save(next: BodyDriveState) {
        validate(next)
        val text = json.encodeToString(next)
        require(text.toByteArray().size <= 4 * 1024 * 1024) { "body_drive_store_full" }
        uncertain = true
        write(text)
        check(read() == text) { "body_drive_save_unconfirmed" }
        state = next
        uncertain = false
    }
    @Synchronized fun snapshot(): BodyDriveState { ensureReadable(); return state }
    @Synchronized fun get(id: String): BodyDriveRule? { ensureReadable(); return state.rules.firstOrNull { it.id == id } }
    @Synchronized fun list(owner: String, conversation: String) = snapshot().rules.filter { it.assistantId == owner && it.conversationId == conversation }
    @Synchronized fun put(rule: BodyDriveRule, expected: Long, definition: BodyDefinition): BodyDriveRule {
        ensureReadable()
        require(state.revision == expected) { "body_drive_revision_changed" }
        val dimension = definition.dimensions.singleOrNull { it.id == rule.dimension } ?: error("body_drive_dimension_missing")
        require(rule.threshold in dimension.min..dimension.max) { "body_drive_threshold_invalid" }
        val old = get(rule.id)
        require(old == null || old.assistantId == rule.assistantId && old.conversationId == rule.conversationId) { "body_drive_owner_mismatch" }
        val next = rule.copy(revision = (old?.revision ?: 0) + 1, armed = true,
            lastFiredAt = old?.lastFiredAt, eventId = null, outcome = null)
        save(state.copy(revision = state.revision + 1, rules = state.rules.filterNot { it.id == next.id } + next))
        return next
    }
    @Synchronized fun delete(id: String, owner: String, conversation: String, expected: Long) {
        ensureReadable()
        require(state.revision == expected) { "body_drive_revision_changed" }
        val old = get(id) ?: return
        require(old.assistantId == owner && old.conversationId == conversation) { "body_drive_owner_mismatch" }
        save(state.copy(revision = state.revision + 1, rules = state.rules.filterNot { it.id == id }))
    }
    /** Commit the occurrence BEFORE calling a model. A crash never replays that decision. */
    @Synchronized fun reserve(id: String, value: Double, now: Long): BodyDriveRule? {
        val r = get(id) ?: return null
        if (!r.enabled || now < (r.lastFiredAt ?: 0)) return null
        if (!r.matches(value)) {
            if (!r.armed) replace(r.copy(armed = true))
            return null
        }
        return reserveBatch(listOf(r), mapOf(r.dimension to value), now).singleOrNull()
    }

    /** All due rules for one window share one occurrence, committed in one atomic write. */
    @Synchronized fun reserveBatch(expected: List<BodyDriveRule>, values: Map<String, Double>, now: Long): List<BodyDriveRule> {
        ensureReadable()
        if (expected.isEmpty()) return emptyList()
        require(expected.map { it.id }.distinct().size == expected.size &&
            expected.map { it.assistantId to it.conversationId }.distinct().size == 1) { "body_drive_batch_scope" }
        val eventId = UUID.randomUUID().toString()
        val claims = expected.mapNotNull { candidate ->
            val current = get(candidate.id) ?: return@mapNotNull null
            if (current.revision != candidate.revision || current.assistantId != candidate.assistantId ||
                current.conversationId != candidate.conversationId) return@mapNotNull null
            val value = values[current.dimension] ?: return@mapNotNull null
            current.takeIf { it.isDue(value, now) }?.copy(armed = false, lastFiredAt = now,
                eventId = eventId, outcome = "checking")
        }
        if (claims.isNotEmpty()) replaceAll(claims)
        return claims
    }

    @Synchronized fun finish(claim: BodyDriveRule, outcome: String): Boolean = finishBatch(listOf(claim), outcome)

    @Synchronized fun finishBatch(claims: List<BodyDriveRule>, outcome: String): Boolean {
        ensureReadable()
        require(outcome in setOf("quiet", "continue", "accepted", "changed", "unknown"))
        val matching = claims.mapNotNull { claim -> get(claim.id)?.takeIf { r ->
            r.revision == claim.revision && r.eventId == claim.eventId && r.outcome in setOf("checking", "continue")
        } }
        if (matching.isEmpty() || (outcome !in setOf("changed", "unknown") && matching.size != claims.size)) return false
        // If one member was edited/deleted in flight, only retire the unchanged members.
        // Never overwrite the edit or publish a partial batch as a completed decision.
        replaceAll(matching.map { it.copy(outcome = outcome) })
        return matching.size == claims.size
    }
    @Synchronized fun recover() {
        ensureReadable()
        val next = state.rules.map { if (it.outcome in setOf("checking", "continue")) it.copy(outcome = "unknown") else it }
        if (next != state.rules) save(state.copy(rules = next))
    }
    private fun replace(rule: BodyDriveRule) = save(state.copy(rules = state.rules.map { if (it.id == rule.id) rule else it }))
    private fun replaceAll(rules: List<BodyDriveRule>) {
        val byId = rules.associateBy { it.id }
        save(state.copy(rules = state.rules.map { byId[it.id] ?: it }))
    }
}
