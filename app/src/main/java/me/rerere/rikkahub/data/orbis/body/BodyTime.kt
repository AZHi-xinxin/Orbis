package me.rerere.rikkahub.data.orbis.body

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/** Pure analytic integration: opening/refreshing a panel cannot multiply time-driven changes. */
object BodyTime {
    fun anchor(state: BodyState, at: Long): BodyTimeline = BodyTimeline(at,
        state.snapshot.sessions.keys.associateWith { at }, at)

    fun reset(state: BodyState): BodyState = state.copy(timeline = anchor(state, state.clock.wallMs))

    fun human(state: BodyState, conversation: String): BodyState {
        val t = state.timeline ?: anchor(state, state.clock.wallMs)
        return state.copy(timeline = t.copy(humanAt = t.humanAt + (conversation to t.at), sharedHumanAt = t.at))
    }

    fun gap(state: BodyState, conversation: String, now: Long): Long =
        BodyRules.gap(state.timeline?.humanAt?.get(conversation) ?: 0, now)

    fun settle(old: BodyState, clock: BodyClock): BodyState = settle(old, clock, BodyDeviceTimeline.EMPTY)

    fun settle(old: BodyState, clock: BodyClock, deviceTimeline: BodyDeviceTimeline): BodyState {
        val t = old.timeline ?: anchor(old, clock.wallMs)
        // A backwards clock is held at its last committed point, never counted a second time.
        val at = maxOf(t.at, clock.wallMs)
        val nextClock = clock.copy(wallMs = at)
        val def = old.versions.lastOrNull()?.definition
        if (!old.running || def == null) return old.copy(clock = nextClock,
            timeline = t.copy(at = at))

        val useDevice = def.deviceEffects.isNotEmpty() && deviceTimeline.segments.isNotEmpty()
        val effectIntervalsByEffect: Map<String, List<Pair<Long, Long>>> = if (useDevice) {
            def.deviceEffects.associate { effect ->
                effect.id to deviceTimeline.conditionActiveIntervals(effect.condition, t.at, at)
            }
        } else emptyMap()
        val effectsByDim: Map<String, List<BodyDeviceEffect>> = if (useDevice) {
            def.deviceEffects.groupBy { it.dimension }
        } else emptyMap()

        fun plus(a: Long, b: Long) = a + minOf(b, Long.MAX_VALUE - a)

        fun effectivePerHour(
            baseAbsence: Double,
            activeEffects: List<BodyDeviceEffect>,
            probeValue: Double,
        ): Double {
            if (activeEffects.isEmpty()) return baseAbsence
            val matched = activeEffects.filter { it.matchesValue(probeValue) }
            if (matched.isEmpty()) return baseAbsence
            val overrides = matched.filter { it.mode == BodyDeviceEffectMode.OVERRIDE }
            if (overrides.isNotEmpty()) {
                val winner = overrides.maxBy { it.priority }
                return winner.perHour
            }
            var mul = 1.0
            var addSum = 0.0
            matched.forEach { e ->
                when (e.mode) {
                    BodyDeviceEffectMode.MULTIPLY_ABSENCE -> mul *= e.factor
                    BodyDeviceEffectMode.ADD -> addSum += e.perHour
                }
            }
            return (baseAbsence * mul + addSum).coerceIn(-200_000.0, 200_000.0)
        }

        fun integrateConstantRegime(
            startVal: Double,
            d: BodyDimension,
            k: Double,
            dtMs: Long,
            baseAbsence: Double,
            activeEffects: List<BodyDeviceEffect>,
        ): Pair<Double, Double> {
            val hasValueSegments = activeEffects.any { it.minValue != null || it.maxValue != null }
            if (!hasValueSegments) {
                val perHour = effectivePerHour(baseAbsence, activeEffects, startVal)
                val drift = perHour / 3_600_000.0
                val decay = exp(-k * dtMs.toDouble())
                val next = (d.baseline + (startVal - d.baseline) * decay + drift / k * (1.0 - decay))
                    .coerceIn(d.min, d.max)
                return next to maxOf(startVal, next)
            }

            val boundaries = (listOf(d.min, d.max) +
                activeEffects.flatMap { listOfNotNull(it.minValue, it.maxValue) }.filter { it in d.min..d.max })
                .distinct().sorted()
            val span = (d.max - d.min).coerceAtLeast(1e-9)
            val eps = span * 1e-11
            var y = startVal.coerceIn(d.min, d.max)
            var peak = y
            var remMs = dtMs.toDouble()
            val maxSteps = (boundaries.size + 2) * 3
            var step = 0

            while (remMs > 1e-6 && step < maxSteps) {
                step++
                val exactBoundary = boundaries.firstOrNull { abs(it - y) <= eps }
                val upper = boundaries.firstOrNull { it > y + eps }
                val lower = boundaries.lastOrNull { it < y - eps }

                // When sitting directly on a threshold boundary, inspect the rate on both sides
                // to handle monotonic crossing cleanly and pin sliding/attractor equilibria without oscillation.
                val perHour: Double
                if (exactBoundary != null) {
                    val rightProbe = upper?.let { minOf(exactBoundary + eps, (exactBoundary + it) * 0.5) }
                    val leftProbe = lower?.let { maxOf(exactBoundary - eps, (exactBoundary + it) * 0.5) }
                    val rateRight = rightProbe?.let { effectivePerHour(baseAbsence, activeEffects, it) }
                    val rateLeft = leftProbe?.let { effectivePerHour(baseAbsence, activeEffects, it) }
                    val eqRight = rateRight?.let { d.baseline + (it / 3_600_000.0) / k }
                    val eqLeft = rateLeft?.let { d.baseline + (it / 3_600_000.0) / k }
                    val pushesUpFromRight = eqRight != null && eqRight > exactBoundary + eps
                    val pushesDownFromLeft = eqLeft != null && eqLeft < exactBoundary - eps
                    val pushesUpFromLeft = eqLeft != null && eqLeft > exactBoundary + eps
                    val pushesDownFromRight = eqRight != null && eqRight < exactBoundary - eps

                    perHour = when {
                        // Both sides pull into exactBoundary -> stable sliding equilibrium, stay pinned here.
                        pushesUpFromLeft && pushesDownFromRight -> {
                            y = exactBoundary
                            peak = maxOf(peak, y)
                            break
                        }
                        // Unstable repeller -> follow the exact author-declared inclusive/exclusive regime at exactBoundary.
                        pushesDownFromLeft && pushesUpFromRight -> effectivePerHour(baseAbsence, activeEffects, exactBoundary)
                        pushesUpFromRight -> rateRight!!
                        pushesDownFromLeft -> rateLeft!!
                        else -> effectivePerHour(baseAbsence, activeEffects, exactBoundary)
                    }
                } else {
                    perHour = effectivePerHour(baseAbsence, activeEffects, y)
                }

                val drift = perHour / 3_600_000.0
                val yStar = d.baseline + drift / k
                val decay = exp(-k * remMs)
                val yEnd = d.baseline + (y - d.baseline) * decay + drift / k * (1.0 - decay)

                if (yStar > y + eps && upper != null && yEnd > upper) {
                    val ratio = (yStar - upper) / (yStar - y)
                    val tCross = if (ratio > 0.0 && ratio < 1.0) -ln(ratio) / k else 0.0
                    if (tCross > 0.0 && tCross < remMs) {
                        y = upper
                        peak = maxOf(peak, y)
                        remMs -= tCross
                        continue
                    }
                } else if (yStar < y - eps && lower != null && yEnd < lower) {
                    val ratio = (lower - yStar) / (y - yStar)
                    val tCross = if (ratio > 0.0 && ratio < 1.0) -ln(ratio) / k else 0.0
                    if (tCross > 0.0 && tCross < remMs) {
                        y = lower
                        peak = maxOf(peak, y)
                        remMs -= tCross
                        continue
                    }
                }

                y = yEnd.coerceIn(d.min, d.max)
                peak = maxOf(peak, y)
                break
            }
            return y to peak
        }

        fun integrate(value: Double, d: BodyDimension, humanAt: Long?): Pair<Double, Double> {
            if (at <= t.at) return value to value
            val rate = def.absence.perHour[d.id] ?: 0.0
            val start = humanAt?.let { plus(it, def.absence.graceMinutes * 60_000L) }
            val end = start?.let { plus(it, def.absence.capHours * 3_600_000L) }
            val dimEffects = effectsByDim[d.id].orEmpty()

            val extraSplits = mutableListOf<Long>()
            if (start != null && start > t.at && start < at) extraSplits += start
            if (end != null && end > t.at && end < at) extraSplits += end
            dimEffects.forEach { effect ->
                effectIntervalsByEffect[effect.id].orEmpty().forEach { (a, b) ->
                    if (a > t.at && a < at) extraSplits += a
                    if (b > t.at && b < at) extraSplits += b
                }
            }
            val points = (listOf(t.at, at) + extraSplits).distinct().sorted()
            var current = value.coerceIn(d.min, d.max)
            var peak = current
            val k = ln(2.0) / (d.halfLifeMinutes * 60_000.0)

            for ((from, to) in points.zipWithNext()) {
                val baseAbsence = if (start != null && end != null && from >= start && from < end) rate else 0.0
                if (dimEffects.isEmpty()) {
                    val drift = baseAbsence / 3_600_000.0
                    val decay = exp(-k * (to - from).toDouble())
                    current = (d.baseline + (current - d.baseline) * decay + drift / k * (1 - decay))
                        .coerceIn(d.min, d.max)
                    peak = maxOf(peak, current)
                } else {
                    val active = dimEffects.filter { effect ->
                        effectIntervalsByEffect[effect.id].orEmpty().any { (a, b) -> from >= a && to <= b }
                    }
                    val (nextVal, segPeak) = integrateConstantRegime(current, d, k, to - from, baseAbsence, active)
                    current = nextVal
                    peak = maxOf(peak, segPeak)
                }
            }
            return current to peak
        }

        val persistentDims = def.dimensions.filter { it.scope == "persistent" }
        val sessionDims = def.dimensions.filter { it.scope == "session" }
        val persistentResult = persistentDims.associate { d -> d.id to integrate(
            old.snapshot.persistent[d.id] ?: d.baseline, d, t.sharedHumanAt.takeIf { it > 0 }) }
        fun peaks(before: Map<String, Double>, values: Map<String, Pair<Double, Double>>) = values.mapValues { (id, value) ->
            maxOf(before[id] ?: value.second, value.second)
        }
        val sessions = old.snapshot.sessions.mapValues { (id, session) ->
            val result = sessionDims.associate { d -> d.id to integrate(
                session.values[d.id] ?: d.baseline, d, t.humanAt[id]) }
            session.copy(values = result.mapValues { it.value.first }, peaks = peaks(session.peaks, result))
        }
        return old.copy(clock = nextClock, timeline = t.copy(at = at), snapshot = old.snapshot.copy(
            persistent = persistentResult.mapValues { it.value.first }, peaks = peaks(old.snapshot.peaks, persistentResult), sessions = sessions))
    }
}
