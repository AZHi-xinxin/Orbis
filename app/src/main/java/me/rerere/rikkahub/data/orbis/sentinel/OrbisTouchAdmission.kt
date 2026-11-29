package me.rerere.rikkahub.data.orbis.sentinel

/** First-receipt selection only; cooldown, target availability and delivery stay in the runtime. */
internal data class OrbisTouchAdmission(
    val observedAtMs: Long?,
    val rules: List<OrbisSentinelRule> = emptyList(),
    val reason: String? = null,
) {
    val terminalStatus: String? get() = when (reason) {
        "event_clock_invalid" -> "rejected"
        "human_master_paused", "event_before_human_resume" -> "suppressed"
        "no_enabled_touch_rules", "event_before_rule_activation" -> "no_rules"
        else -> null
    }
}

internal fun sentinelTouchAdmission(
    state: OrbisSentinelState,
    occurredAtMs: Long,
    receivedAtMs: Long,
): OrbisTouchAdmission {
    val observed = sentinelTouchObservedAtMs(occurredAtMs, receivedAtMs)
        ?: return OrbisTouchAdmission(null, reason = "event_clock_invalid")
    if (!state.enabled) return OrbisTouchAdmission(observed, reason = "human_master_paused")
    if (state.resumedAtMs?.let { observed < it } == true)
        return OrbisTouchAdmission(observed, reason = "event_before_human_resume")
    val enabled = state.rules.filter { it.enabled && it.type == OrbisSentinelType.TOUCH }
    if (enabled.isEmpty()) return OrbisTouchAdmission(observed, reason = "no_enabled_touch_rules")
    val selected = enabled.filter { observed >= it.scheduleSinceMs }
    if (selected.isEmpty()) return OrbisTouchAdmission(observed, reason = "event_before_rule_activation")
    return OrbisTouchAdmission(observed, selected)
}
