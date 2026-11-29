package me.rerere.rikkahub.data.orbis.sentinel

import org.junit.Assert.*
import org.junit.Test

class OrbisTouchAdmissionTest {
    private val now = 1_790_000_000_000L
    private fun rule(id: String = "touch", since: Long = now - 100) = OrbisSentinelRule(
        id = id, assistantId = "assistant", conversationId = "conversation",
        type = OrbisSentinelType.TOUCH, enabled = true, createdAtMs = since,
    )
    private fun state(vararg rules: OrbisSentinelRule) = OrbisSentinelState(rules = rules.toList())

    @Test fun enabledRuleWithOlderEventHasSpecificDiagnosis() {
        val result = sentinelTouchAdmission(state(rule(since = now)), now - 1, now)
        assertEquals("no_rules", result.terminalStatus)
        assertEquals("event_before_rule_activation", result.reason)
        assertTrue(result.rules.isEmpty())
    }

    @Test fun missingAndDisabledRulesRemainDistinctFromStaleEvent() {
        for (rules in listOf(state(), state(rule().copy(enabled = false)), state(rule().copy(type = OrbisSentinelType.ONCE)))) {
            val result = sentinelTouchAdmission(rules, now, now)
            assertEquals("no_rules", result.terminalStatus)
            assertEquals("no_enabled_touch_rules", result.reason)
        }
    }

    @Test fun exactActivationTimeAndMixedRulesSelectOnlyExistingEligibleRules() {
        val old = rule("old", now)
        val future = rule("future", now + 1)
        val result = sentinelTouchAdmission(state(old, future), now, now)
        assertNull(result.terminalStatus)
        assertNull(result.reason)
        assertEquals(listOf(old), result.rules)
    }

    @Test fun humanPauseAndResumeReasonsTakePrecedenceOverRuleSelection() {
        val paused = sentinelTouchAdmission(state(rule()).copy(enabled = false), now, now)
        assertEquals("suppressed", paused.terminalStatus)
        assertEquals("human_master_paused", paused.reason)
        val resumed = sentinelTouchAdmission(state(rule()).copy(resumedAtMs = now), now - 1, now)
        assertEquals("suppressed", resumed.terminalStatus)
        assertEquals("event_before_human_resume", resumed.reason)
        assertNull(sentinelTouchAdmission(state(rule()).copy(resumedAtMs = now), now, now).terminalStatus)
    }

    @Test fun clockToleranceDoesNotLetSenderTimeCrossActivation() {
        assertEquals("event_before_rule_activation",
            sentinelTouchAdmission(state(rule(since = now + 1)), now + 5_000, now).reason)
        assertEquals("event_clock_invalid",
            sentinelTouchAdmission(state(rule()), now + 5_001, now).reason)
        assertNull(sentinelTouchAdmission(state(rule()), now + 5_000, now).terminalStatus)
    }

    @Test fun secondsMistakenForMillisecondsAreNotReinterpretedAsFreshTouch() {
        val result = sentinelTouchAdmission(state(rule()), now / 1000, now)
        assertEquals("no_rules", result.terminalStatus)
        assertEquals("event_before_rule_activation", result.reason)
        assertEquals(now / 1000, result.observedAtMs)
    }
}
