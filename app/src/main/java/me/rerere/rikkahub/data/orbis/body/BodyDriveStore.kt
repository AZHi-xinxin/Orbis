package me.rerere.rikkahub.data.orbis.body

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.util.UUID

/** AI-owned configuration. No human presentation or general sentinel rule list reads this store. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class BodyDriveRule(
    val id: String, val assistantId: String, val conversationId: String,
    val dimension: String, val threshold: Double, val prompt: String,
    val direction: String = "above", val cooldownMinutes: Int = 0,
    val rearm: String = "after_reset", val enabled: Boolean = true,
    val revision: Long = 1, val armed: Boolean = true, val lastFiredAt: Long? = null,
    val eventId: String? = null, val outcome: String? = null,
    val upperThreshold: Double? = null,
    val upperInclusive: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val devicePolicies: List<BodyDriveDevicePolicy> = emptyList(),
)
@Serializable data class BodyDriveState(val schema: Int = 1, val revision: Long = 0,
    val rules: List<BodyDriveRule> = emptyList())

fun BodyDriveRule.matches(value: Double): Boolean {
    if (!value.isFinite()) return false
    val upper = upperThreshold
    if (upper != null) {
        return value >= threshold && if (upperInclusive) value <= upper else value < upper
    }
    return if (direction == "above") value >= threshold else value <= threshold
}

fun BodyDriveRule.isDue(value: Double, now: Long): Boolean = enabled && matches(value) &&
    now >= (lastFiredAt ?: 0) && (armed || rearm == "after_cooldown") &&
    (lastFiredAt == null || now - lastFiredAt >= cooldownMinutes * 60_000L)

fun BodyDriveRule.isDue(value: Double, now: Long, deviceTimeline: BodyDeviceTimeline?): Boolean {
    if (!enabled || !matches(value) || now < (lastFiredAt ?: 0) || !(armed || rearm == "after_cooldown")) return false
    val resolved = BodyDeviceRules.resolveDrivePolicy(this, deviceTimeline, now)
    if (resolved != null) {
        if (resolved.suppressed) return false
        return lastFiredAt == null || now - lastFiredAt >= resolved.effectiveCooldownMs
    }
    return lastFiredAt == null || now - lastFiredAt >= cooldownMinutes * 60_000L
}

internal fun parseBodyDriveRule(spec: JsonObject, owner: String, conversation: String, defaultId: String): BodyDriveRule {
    require(spec.keys.all { it in setOf("id", "dimension", "threshold", "upperThreshold", "upperInclusive", "prompt", "direction", "cooldownMinutes", "rearm", "enabled", "devicePolicies") }) { "body_parameters_invalid" }
    fun str(name: String, default: String? = null) = spec[name]?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: error("body_parameters_invalid") } ?: default ?: error("body_parameters_invalid")
    val threshold = (spec["threshold"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull ?: error("body_parameters_invalid")
    val upperThreshold = when (val rawUpper = spec["upperThreshold"]) {
        null, JsonNull -> null
        is JsonPrimitive -> rawUpper.takeUnless { it.isString }?.doubleOrNull ?: error("body_parameters_invalid")
        else -> error("body_parameters_invalid")
    }
    val upperInclusive = spec["upperInclusive"]?.let { (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.booleanOrNull ?: error("body_parameters_invalid") } ?: false
    val cooldown = spec["cooldownMinutes"]?.let { (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.intOrNull ?: error("body_parameters_invalid") } ?: 0
    val enabled = spec["enabled"]?.let { (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.booleanOrNull ?: error("body_parameters_invalid") } ?: true
    val devicePolicies = when (val rawPolicies = spec["devicePolicies"]) {
        null, JsonNull -> emptyList()
        else -> runCatching { BodyRules.json.decodeFromJsonElement<List<BodyDriveDevicePolicy>>(rawPolicies) }
            .getOrElse { error("body_drive_policy_invalid") }
    }
    BodyDeviceRules.validateDrivePolicies(devicePolicies)
    return BodyDriveRule(
        id = str("id", defaultId),
        assistantId = owner,
        conversationId = conversation,
        dimension = str("dimension"),
        threshold = threshold,
        prompt = str("prompt"),
        direction = str("direction", "above"),
        cooldownMinutes = cooldown,
        rearm = str("rearm", "after_reset"),
        enabled = enabled,
        upperThreshold = upperThreshold,
        upperInclusive = upperInclusive,
        devicePolicies = devicePolicies,
    )
}

class BodyDriveStore(private val read: () -> String?, private val write: (String) -> Unit) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }
    private var state = read()?.let { json.decodeFromString<BodyDriveState>(it).also(::validate) } ?: BodyDriveState()
    private fun validate(s: BodyDriveState) {
        require(s.schema == 1 && s.revision >= 0 && s.rules.map { it.id }.distinct().size == s.rules.size) { "body_drive_store_invalid" }
        s.rules.forEach { r ->
            require(listOf(r.id, r.assistantId, r.conversationId).all { runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) }) { "body_drive_identity_invalid" }
            require(BodyRules.id(r.dimension) && r.threshold.isFinite() && r.direction in setOf("above", "below") &&
                ((r.upperThreshold == null && !r.upperInclusive) ||
                    (r.upperThreshold != null && r.direction == "above" && r.upperThreshold.isFinite() && r.upperThreshold > r.threshold)) &&
                r.prompt.isNotBlank() && r.prompt.length <= 4000 && r.revision > 0 && r.cooldownMinutes >= 0 &&
                r.rearm in setOf("after_reset", "after_cooldown") && (r.rearm != "after_cooldown" || r.cooldownMinutes > 0)) { "body_drive_rule_invalid" }
            BodyDeviceRules.validateDrivePolicies(r.devicePolicies)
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
    @Synchronized fun listOwned(owner: String) = snapshot().rules.filter { it.assistantId == owner }

    /**
     * Atomically migrates enabled (or matching) body drives owned by [owner] from stale windows to [targetConversationId].
     * Preserves authored prompts, thresholds, cooldowns, device policies, lastFiredAt, and armed/reset state
     * so already-fired `after_reset` drives never re-fire immediately at the same value after migration.
     */
    @Synchronized fun rebindConversation(
        owner: String,
        targetConversationId: String,
        fromConversationId: String? = null,
        enabledOnly: Boolean = true,
        ruleIds: Set<String>? = null,
    ): Int {
        ensureReadable()
        require(listOf(owner, targetConversationId).all { runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) }) {
            "body_drive_identity_invalid"
        }
        var moved = 0
        val nextRules = state.rules.map { rule ->
            val eligible = rule.assistantId == owner &&
                rule.conversationId != targetConversationId &&
                (fromConversationId == null || rule.conversationId == fromConversationId) &&
                (!enabledOnly || rule.enabled) &&
                (ruleIds == null || rule.id in ruleIds)
            if (!eligible) rule else {
                moved++
                rule.copy(
                    conversationId = targetConversationId,
                    revision = rule.revision + 1,
                    eventId = null,
                    outcome = null,
                )
            }
        }
        if (moved > 0) {
            save(state.copy(revision = state.revision + 1, rules = nextRules))
        }
        return moved
    }
    @Synchronized fun put(rule: BodyDriveRule, expected: Long, definition: BodyDefinition): BodyDriveRule {
        ensureReadable()
        require(state.revision == expected) { "body_drive_revision_changed" }
        val dimension = definition.dimensions.singleOrNull { it.id == rule.dimension } ?: error("body_drive_dimension_missing")
        require(rule.threshold in dimension.min..dimension.max) { "body_drive_threshold_invalid" }
        if (rule.upperThreshold != null) {
            require(rule.direction == "above") { "body_drive_rule_invalid" }
            require(rule.upperThreshold.isFinite() && rule.upperThreshold > rule.threshold &&
                rule.upperThreshold in dimension.min..dimension.max) { "body_drive_threshold_invalid" }
        } else {
            require(!rule.upperInclusive) { "body_drive_rule_invalid" }
        }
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
    @Synchronized fun reserveBatch(
        expected: List<BodyDriveRule>,
        values: Map<String, Double>,
        now: Long,
        deviceTimeline: BodyDeviceTimeline? = null,
    ): List<BodyDriveRule> {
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
            current.takeIf { it.isDue(value, now, deviceTimeline) }?.copy(armed = false, lastFiredAt = now,
                eventId = eventId, outcome = "checking")
        }
        if (claims.isNotEmpty()) replaceAll(claims)
        return claims
    }

    @Synchronized fun finish(claim: BodyDriveRule, outcome: String): Boolean = finishBatch(listOf(claim), outcome)

    @Synchronized fun finishBatch(claims: List<BodyDriveRule>, outcome: String): Boolean {
        ensureReadable()
        require(outcome in setOf("quiet", "pat", "continue", "accepted", "changed", "unknown"))
        val matching = claims.mapNotNull { claim -> get(claim.id)?.takeIf { r ->
            r.revision == claim.revision && r.eventId == claim.eventId && r.outcome in setOf("checking", "continue")
        } }
        if (matching.isEmpty() || (outcome !in setOf("changed", "unknown") && matching.size != claims.size)) return false
        // If one member was edited/deleted in flight, only retire the unchanged members.
        // Never overwrite the edit or publish a partial batch as a completed decision.
        replaceAll(matching.map { it.copy(outcome = outcome) })
        return matching.size == claims.size
    }

    /**
     * Reverts an un-delivered `checking` batch back to its pre-reserve state ONLY when a body-drive
     * decision was deferred solely due to concurrent historical reasoning optimization (never after
     * an inbox event or PAT has been committed), so `after_reset` rules remain armed for the next tick.
     */
    @Synchronized fun deferBatchForReasoning(
        claims: List<BodyDriveRule>,
        priorSnapshots: Map<String, BodyDriveRule>,
    ): Boolean {
        ensureReadable()
        if (claims.isEmpty()) return false
        val matching = claims.mapNotNull { claim ->
            get(claim.id)?.takeIf { r ->
                r.revision == claim.revision && r.eventId == claim.eventId && r.outcome == "checking"
            }
        }
        if (matching.size != claims.size) return false
        replaceAll(matching.map { current ->
            val prior = priorSnapshots[current.id]
            current.copy(
                armed = prior?.armed ?: true,
                lastFiredAt = prior?.lastFiredAt,
                eventId = prior?.eventId,
                outcome = prior?.outcome,
            )
        })
        return true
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
