package me.rerere.rikkahub.ui.pages.orbis

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayConflictDialogTest {
    @Test fun matchingLabelsAndLegacyRemainderEachRequireTheirOwnConfirmation() {
        val rows = listOf("旧连接", "旧连接", "旧版其余明细未保存")
        assertFalse(gatewayReviewComplete(rows, emptySet()))
        assertFalse(gatewayReviewComplete(rows, setOf(0, 1)))
        assertFalse(gatewayReviewComplete(rows, setOf(0, 2)))
        assertFalse(gatewayReviewComplete(rows, setOf(0, 2, 3)))
        assertFalse(gatewayReviewComplete(rows, setOf(-1, 0, 1, 2)))
        assertTrue(gatewayReviewComplete(rows, setOf(2, 0, 1)))
    }

    @Test fun missingOrBlankDetailsCannotBeConfirmed() {
        assertFalse(gatewayReviewComplete(emptyList(), emptySet()))
        assertFalse(gatewayReviewComplete(listOf("旧连接", "  "), setOf(0, 1)))
    }

    @Test fun dualConfirmationRequiresBothAllGatewayRowsAndLocalHoldAck() {
        val rows = listOf("旧连接 A", "旧连接 B")
        assertFalse(gatewayReviewComplete(rows, setOf(0, 1), requireLocalHoldAck = true, localHoldChecked = false))
        assertFalse(gatewayReviewComplete(rows, setOf(0), requireLocalHoldAck = true, localHoldChecked = true))
        assertTrue(gatewayReviewComplete(rows, setOf(0, 1), requireLocalHoldAck = true, localHoldChecked = true))
    }
}
