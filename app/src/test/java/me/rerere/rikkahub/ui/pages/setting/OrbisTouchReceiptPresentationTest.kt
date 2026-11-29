package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.data.orbis.sentinel.SentinelIngressReceipt
import org.junit.Assert.*
import org.junit.Test

class OrbisTouchReceiptPresentationTest {
    private fun receipt(reason: String? = null) = SentinelIngressReceipt("touch", "event", "hash", 1000, 2000,
        status = "no_rules", reason = reason)

    @Test fun staleEventDoesNotClaimThereAreNoEnabledRules() {
        val text = touchReceiptOutcome(receipt("event_before_rule_activation"))
        assertTrue(text.contains("早于规则生效时间"))
        assertFalse(text.contains("没有启用"))
        assertTrue(text.contains("旧事件不会补发"))
    }

    @Test fun legacyReceiptStatesItsDiagnosticLimit() {
        val text = touchReceiptOutcome(receipt())
        assertTrue(text.contains("旧回执未记录具体原因"))
        assertFalse(text.contains("没有启用的触摸规则"))
    }

    @Test fun noRulesRefersToReceiptTimeAndAcceptedDoesNotClaimReply() {
        assertTrue(touchReceiptOutcome(receipt("no_enabled_touch_rules")).startsWith("收到触摸时"))
        val accepted = touchReceiptOutcome(receipt().copy(status = "accepted", delivered = 2))
        assertTrue(accepted.contains("2 条规则"))
        assertTrue(accepted.contains("不代表 AI 已回复"))
    }
}
