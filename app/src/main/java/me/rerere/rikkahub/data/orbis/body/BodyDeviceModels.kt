package me.rerere.rikkahub.data.orbis.body

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlin.math.roundToLong

/**
 * Objective phone-side interaction and motion facts observed by Orbis.
 * Never infers subjective human labels (e.g. "sleeping"); interpretation belongs solely to AI rules.
 */
object BodyDeviceScreen {
    const val SCREEN_OFF = "screen_off"
    const val SCREEN_ON_LOCKED = "screen_on_locked"
    const val UNLOCKED_ORBIS = "unlocked_orbis"
    const val UNLOCKED_OTHER = "unlocked_other"
    val ALL = setOf(SCREEN_OFF, SCREEN_ON_LOCKED, UNLOCKED_ORBIS, UNLOCKED_OTHER)
}

object BodyDeviceMotion {
    const val STILL = "still"
    const val MOVING = "moving"
    const val UNKNOWN = "unknown"
    val ALL = setOf(STILL, MOVING, UNKNOWN)
}

object BodyDeviceEffectMode {
    const val ADD = "add"
    const val MULTIPLY_ABSENCE = "multiply_absence"
    const val OVERRIDE = "override"
    val ALL = setOf(ADD, MULTIPLY_ABSENCE, OVERRIDE)
}

object BodyDeviceEventTrigger {
    const val ON_ENTER = "on_enter"
    const val ON_EXIT = "on_exit"
    val ALL = setOf(ON_ENTER, ON_EXIT)
}

@Serializable
data class BodyDeviceSnapshot(
    val screen: String,
    val motion: String = BodyDeviceMotion.UNKNOWN,
    val charging: Boolean? = null,
    val inCall: Boolean = false,
)

@Serializable
data class BodyDeviceSegment(
    val startAt: Long,
    val snapshot: BodyDeviceSnapshot,
)

/**
 * Chronologically ordered, deduplicated ring buffer of phone-state transitions.
 * Supports exact analytical interval queries for continuous condition streaks.
 */
@Serializable
data class BodyDeviceTimeline(
    val segments: List<BodyDeviceSegment> = emptyList(),
) {
    companion object {
        val EMPTY = BodyDeviceTimeline()
        const val MAX_SEGMENTS = 512
    }

    fun record(at: Long, snapshot: BodyDeviceSnapshot): BodyDeviceTimeline {
        if (at < 0L) return this
        val current = segments.lastOrNull()
        if (current == null) return BodyDeviceTimeline(listOf(BodyDeviceSegment(at, snapshot)))
        if (at < current.startAt) return this
        if (current.snapshot == snapshot) return this
        val updated = if (at == current.startAt) {
            val prev = segments.dropLast(1)
            if (prev.lastOrNull()?.snapshot == snapshot) prev else prev + BodyDeviceSegment(at, snapshot)
        } else {
            segments + BodyDeviceSegment(at, snapshot)
        }
        return BodyDeviceTimeline(if (updated.size > MAX_SEGMENTS) updated.takeLast(MAX_SEGMENTS) else updated)
    }

    fun snapshotAt(at: Long): BodyDeviceSnapshot? = segmentAt(at)?.snapshot

    fun segmentAt(at: Long): BodyDeviceSegment? {
        if (segments.isEmpty()) return null
        var idx = -1
        for (i in segments.indices) {
            if (segments[i].startAt <= at) idx = i else break
        }
        return if (idx >= 0) segments[idx] else null
    }

    /**
     * Exact wall-clock timestamp when the uninterrupted predicate match containing [at] began,
     * or null if [condition]'s snapshot predicate does not hold at [at].
     */
    fun matchStreakStart(condition: BodyDeviceCondition, at: Long): Long? {
        if (segments.isEmpty()) return null
        var idx = -1
        for (i in segments.indices) {
            if (segments[i].startAt <= at) idx = i else break
        }
        if (idx < 0 || !condition.matchesSnapshot(segments[idx].snapshot)) return null
        var start = segments[idx].startAt
        var j = idx - 1
        while (j >= 0 && condition.matchesSnapshot(segments[j].snapshot)) {
            start = segments[j].startAt
            j--
        }
        return start
    }

    fun matchesConditionAt(condition: BodyDeviceCondition, at: Long): Boolean {
        val streakStart = matchStreakStart(condition, at) ?: return false
        val elapsedMs = at - streakStart
        val after = condition.afterMs()
        val until = condition.untilMs()
        return elapsedMs >= after && (until == null || elapsedMs < until)
    }

    /**
     * Returns all disjoint, ordered half-open intervals [a, b) inside [from, to) where [condition]
     * holds continuously with elapsed streak duration inside [afterMinutes, untilMinutes).
     */
    fun conditionActiveIntervals(condition: BodyDeviceCondition, from: Long, to: Long): List<Pair<Long, Long>> {
        if (to <= from || segments.isEmpty()) return emptyList()
        val after = condition.afterMs()
        val until = condition.untilMs()
        val runs = mutableListOf<Pair<Long, Long>>()
        var runStart: Long? = null
        for (i in segments.indices) {
            val seg = segments[i]
            if (seg.startAt >= to) break
            val segEnd = segments.getOrNull(i + 1)?.startAt?.coerceAtMost(to) ?: to
            if (condition.matchesSnapshot(seg.snapshot)) {
                if (runStart == null) runStart = seg.startAt
            } else {
                if (runStart != null) {
                    runs += runStart to seg.startAt
                    runStart = null
                }
            }
            if (i == segments.lastIndex || (segments.getOrNull(i + 1)?.startAt ?: Long.MAX_VALUE) >= to) {
                if (runStart != null) {
                    runs += runStart to segEnd
                    runStart = null
                }
            }
        }
        val out = mutableListOf<Pair<Long, Long>>()
        for ((rStart, rEnd) in runs) {
            if (rEnd <= from) continue
            val activeStart = plusClamped(rStart, after)
            val activeEnd = if (until != null) minOf(rEnd, plusClamped(rStart, until)) else rEnd
            val clippedStart = maxOf(from, activeStart)
            val clippedEnd = minOf(to, activeEnd)
            if (clippedEnd > clippedStart) out += clippedStart to clippedEnd
        }
        return out
    }

    private fun plusClamped(a: Long, b: Long): Long = a + minOf(b, Long.MAX_VALUE - a)
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class BodyDeviceCondition(
    val states: List<String> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val motion: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val charging: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val inCall: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val afterMinutes: Double = 0.0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val untilMinutes: Double? = null,
) {
    fun matchesSnapshot(snapshot: BodyDeviceSnapshot): Boolean {
        if (snapshot.screen !in states) return false
        if (motion != null && snapshot.motion != motion) return false
        if (charging != null && snapshot.charging != charging) return false
        if (inCall != null && snapshot.inCall != inCall) return false
        return true
    }

    fun afterMs(): Long = (afterMinutes * 60_000.0).roundToLong().coerceAtLeast(0L)

    fun untilMs(): Long? = untilMinutes?.let { (it * 60_000.0).roundToLong().coerceAtLeast(0L) }
}

/**
 * Author-defined continuous rate rule binding any phone condition (with optional duration phase)
 * to any body dimension (with optional value-range phase). No fixed binding cap.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class BodyDeviceEffect(
    val id: String,
    val dimension: String,
    val condition: BodyDeviceCondition,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val mode: String = BodyDeviceEffectMode.ADD,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val perHour: Double = 0.0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val factor: Double = 1.0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val minValue: Double? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val maxValue: Double? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val maxInclusive: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val priority: Int = 0,
) {
    fun matchesValue(value: Double): Boolean {
        if (minValue != null && value < minValue) return false
        if (maxValue != null) {
            if (maxInclusive) {
                if (value > maxValue) return false
            } else {
                if (value >= maxValue) return false
            }
        }
        return true
    }
}

/**
 * Author-defined discrete event fired when a phone-state condition is entered or exited.
 * For on_enter, optional [afterCondition] requires a prior qualifying streak before entering
 * (handles multi-hop Android unlocks: screen_off -> screen_on_locked -> unlocked_other -> unlocked_orbis).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class BodyDeviceEvent(
    val id: String,
    val trigger: String,
    val condition: BodyDeviceCondition,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val afterCondition: BodyDeviceCondition? = null,
    val event: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val cooldownMinutes: Int = 0,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class BodyDeviceEventProgress(
    val lastFiredAt: Long = 0,
    val lastConsumedAfterAt: Long = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val watermarkAt: Long = 0,
)

/**
 * Author-defined drive cooldown / suppression override keyed by objective phone facts.
 * Never zeros accumulated body values or clears armed state.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class BodyDriveDevicePolicy(
    val id: String,
    val condition: BodyDeviceCondition,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val cooldownMultiplier: Double = 1.0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val minCooldownMinutes: Int = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val suppress: Boolean = false,
)

object BodyDeviceRules {
    fun validateCondition(condition: BodyDeviceCondition) {
        require(
            condition.states.isNotEmpty() &&
                condition.states.all { it in BodyDeviceScreen.ALL } &&
                condition.states.distinct().size == condition.states.size
        ) { "body_device_condition_invalid" }
        require(condition.motion == null || condition.motion in BodyDeviceMotion.ALL) { "body_device_condition_invalid" }
        require(condition.afterMinutes.isFinite() && condition.afterMinutes in 0.0..525600.0) { "body_device_condition_invalid" }
        val until = condition.untilMinutes
        require(until == null || (until.isFinite() && until > condition.afterMinutes && until <= 525600.0)) {
            "body_device_condition_invalid"
        }
    }

    fun validateEffects(effects: List<BodyDeviceEffect>, dimensions: List<BodyDimension>) {
        require(effects.map { it.id }.distinct().size == effects.size) { "body_device_effect_duplicate" }
        val dimsById = dimensions.associateBy { it.id }
        effects.forEach { e ->
            require(BodyRules.id(e.id)) { "body_device_effect_invalid" }
            val dim = dimsById[e.dimension] ?: error("body_device_effect_dimension_missing")
            validateCondition(e.condition)
            require(e.mode in BodyDeviceEffectMode.ALL) { "body_device_effect_invalid" }
            require(e.perHour.isFinite() && e.perHour in -20000.0..20000.0) { "body_device_effect_invalid" }
            require(e.factor.isFinite() && e.factor in -100.0..100.0) { "body_device_effect_invalid" }
            val lo = e.minValue
            val hi = e.maxValue
            if (lo != null) require(lo.isFinite() && lo in dim.min..dim.max) { "body_device_effect_range_invalid" }
            if (hi != null) require(hi.isFinite() && hi in dim.min..dim.max) { "body_device_effect_range_invalid" }
            if (lo != null && hi != null) require(hi > lo) { "body_device_effect_range_invalid" }
            if (hi == null) require(!e.maxInclusive) { "body_device_effect_range_invalid" }
        }
    }

    fun validateEvents(events: List<BodyDeviceEvent>, rules: List<BodyRule>) {
        require(events.map { it.id }.distinct().size == events.size) { "body_device_event_duplicate" }
        val ruleEvents = rules.map { it.event }.toSet()
        events.forEach { e ->
            require(BodyRules.id(e.id)) { "body_device_event_invalid" }
            require(e.trigger in BodyDeviceEventTrigger.ALL) { "body_device_event_invalid" }
            validateCondition(e.condition)
            if (e.afterCondition != null) {
                require(e.trigger == BodyDeviceEventTrigger.ON_ENTER) { "body_device_event_invalid" }
                validateCondition(e.afterCondition)
            }
            require(e.event in ruleEvents) { "body_device_event_missing_rule" }
            require(e.cooldownMinutes in 0..1440) { "body_device_event_invalid" }
        }
    }

    fun validateDrivePolicies(policies: List<BodyDriveDevicePolicy>) {
        require(policies.map { it.id }.distinct().size == policies.size) { "body_drive_policy_invalid" }
        policies.forEach { p ->
            require(BodyRules.id(p.id)) { "body_drive_policy_invalid" }
            validateCondition(p.condition)
            require(p.cooldownMultiplier.isFinite() && p.cooldownMultiplier in 0.1..100.0) { "body_drive_policy_invalid" }
            require(p.minCooldownMinutes in 0..10080) { "body_drive_policy_invalid" }
        }
    }

    fun validateProgress(progress: Map<String, BodyDeviceEventProgress>) {
        require(progress.size <= 1024 && progress.all { (k, v) ->
            BodyRules.id(k) && v.lastFiredAt >= 0L && v.lastConsumedAfterAt >= 0L && v.watermarkAt >= 0L
        }) { "body_storage_invalid" }
    }

    /**
     * Evaluates all matching drive policies at [now].
     * Returns null when no policy matches (use rule's unmodified base cooldown).
     */
    data class ResolvedDrivePolicy(
        val suppressed: Boolean,
        val effectiveCooldownMs: Long,
    )

    fun resolveDrivePolicy(
        rule: BodyDriveRule,
        timeline: BodyDeviceTimeline?,
        now: Long,
    ): ResolvedDrivePolicy? {
        if (rule.devicePolicies.isEmpty() || timeline == null || timeline.segments.isEmpty()) return null
        val matched = rule.devicePolicies.filter { timeline.matchesConditionAt(it.condition, now) }
        if (matched.isEmpty()) return null
        if (matched.any { it.suppress }) return ResolvedDrivePolicy(suppressed = true, effectiveCooldownMs = Long.MAX_VALUE)
        var multiplier = 1.0
        var minCooldownMinutes = 0
        matched.forEach { p ->
            multiplier = (multiplier * p.cooldownMultiplier).coerceIn(0.1, 1000.0)
            if (p.minCooldownMinutes > minCooldownMinutes) minCooldownMinutes = p.minCooldownMinutes
        }
        val baseMs = rule.cooldownMinutes * 60_000.0
        val scaledMs = (baseMs * multiplier).roundToLong().coerceAtLeast(0L)
        val floorMs = minCooldownMinutes * 60_000L
        return ResolvedDrivePolicy(suppressed = false, effectiveCooldownMs = maxOf(scaledMs, floorMs))
    }

    /**
     * Pure evaluator for [BodyDefinition.deviceEvents] against [timeline] at [now].
     * Returns newly fired events (in declaration order) and updated deduplication progress.
     */
    data class FiredDeviceEvent(
        val spec: BodyDeviceEvent,
        val occurredAt: Long,
    )

    data class DeviceEventEvaluation(
        val fired: List<FiredDeviceEvent>,
        val progress: Map<String, BodyDeviceEventProgress>,
    )

    fun evaluateDeviceEvents(
        definition: BodyDefinition,
        effectiveAt: Long,
        previousProgress: Map<String, BodyDeviceEventProgress>,
        timeline: BodyDeviceTimeline,
        now: Long,
    ): DeviceEventEvaluation {
        if (definition.deviceEvents.isEmpty() || timeline.segments.isEmpty()) {
            return DeviceEventEvaluation(emptyList(), previousProgress)
        }
        val activeIds = definition.deviceEvents.map { it.id }.toSet()
        val nextProgress = previousProgress.filterKeys { it in activeIds }.toMutableMap()
        val fired = mutableListOf<FiredDeviceEvent>()

        for (spec in definition.deviceEvents) {
            val prev = nextProgress[spec.id] ?: BodyDeviceEventProgress()
            if (spec.cooldownMinutes > 0 && prev.lastFiredAt > 0L && now - prev.lastFiredAt < spec.cooldownMinutes * 60_000L) {
                continue
            }
            when (spec.trigger) {
                BodyDeviceEventTrigger.ON_ENTER -> {
                    val streakStart = timeline.matchStreakStart(spec.condition, now) ?: continue
                    val afterMs = spec.condition.afterMs()
                    val untilMs = spec.condition.untilMs()
                    val elapsed = now - streakStart
                    if (elapsed < afterMs || (untilMs != null && elapsed >= untilMs)) continue
                    val enterAt = streakStart + afterMs
                    if (enterAt < effectiveAt || enterAt <= prev.watermarkAt || enterAt <= prev.lastFiredAt) continue

                    val afterCond = spec.afterCondition
                    if (afterCond != null) {
                        val searchFrom = maxOf(effectiveAt, prev.watermarkAt, prev.lastConsumedAfterAt)
                        if (streakStart <= searchFrom) continue
                        val qualifying = timeline.conditionActiveIntervals(afterCond, searchFrom, streakStart)
                        val latestAfter = qualifying.lastOrNull() ?: continue
                        fired += FiredDeviceEvent(spec, enterAt)
                        nextProgress[spec.id] = prev.copy(
                            lastFiredAt = now,
                            lastConsumedAfterAt = maxOf(latestAfter.second, streakStart),
                        )
                    } else {
                        fired += FiredDeviceEvent(spec, enterAt)
                        nextProgress[spec.id] = prev.copy(lastFiredAt = now)
                    }
                }

                BodyDeviceEventTrigger.ON_EXIT -> {
                    if (timeline.matchesConditionAt(spec.condition, now)) continue
                    val searchFrom = maxOf(effectiveAt, prev.watermarkAt, prev.lastFiredAt)
                    if (now <= searchFrom) continue
                    val intervals = timeline.conditionActiveIntervals(spec.condition, searchFrom, now)
                    val latest = intervals.lastOrNull() ?: continue
                    // Only fire when the active interval actually ended at or before [now] (not still active).
                    val exitAt = latest.second
                    if (exitAt < effectiveAt || exitAt <= prev.watermarkAt || exitAt <= prev.lastFiredAt) continue
                    fired += FiredDeviceEvent(spec, exitAt)
                    nextProgress[spec.id] = prev.copy(lastFiredAt = now)
                }
            }
        }
        return DeviceEventEvaluation(fired = fired, progress = nextProgress)
    }
}
