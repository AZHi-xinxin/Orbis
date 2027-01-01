package me.rerere.rikkahub.service

import me.rerere.rikkahub.ui.floating.floatingReplyPlaceholder
import me.rerere.rikkahub.ui.floating.floatingReplySendDescription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueSendWhileGeneratingPolicyTest {
    private fun decide(
        queueSendEnabled: Boolean = true,
        hasUnfinishedJobs: Boolean = true,
        hasSubmittingMessage: Boolean = false,
        humanContinuationActive: Boolean = false,
        manualContextWriteInProgress: Boolean = false,
        generationRecoveryBlocked: Boolean = false,
        queuePaused: Boolean = false,
        queueResetting: Boolean = false,
        gatewayBlocked: Boolean = false,
        hasUnexecutedTools: Boolean = false,
    ): Boolean = shouldQueueHumanSendWhileGenerating(
        queueSendEnabled = queueSendEnabled,
        hasUnfinishedJobs = hasUnfinishedJobs,
        hasSubmittingMessage = hasSubmittingMessage,
        humanContinuationActive = humanContinuationActive,
        manualContextWriteInProgress = manualContextWriteInProgress,
        generationRecoveryBlocked = generationRecoveryBlocked,
        queuePaused = queuePaused,
        queueResetting = queueResetting,
        gatewayBlocked = gatewayBlocked,
        hasUnexecutedTools = hasUnexecutedTools,
    )

    @Test
    fun defaultOffAlwaysInterruptsAsBefore() {
        assertFalse(decide(queueSendEnabled = false))
        assertFalse(decide(queueSendEnabled = false, hasSubmittingMessage = true))
    }

    @Test
    fun enabledQueuesOnlyDuringHealthyActiveGeneration() {
        assertTrue(decide(queueSendEnabled = true, hasUnfinishedJobs = true))
        assertTrue(decide(queueSendEnabled = true, hasUnfinishedJobs = false, hasSubmittingMessage = true))
        assertFalse(decide(queueSendEnabled = true, hasUnfinishedJobs = false, hasSubmittingMessage = false))
    }

    @Test
    fun blockedOrRecoveryStatesNeverTrapHumanInputInQueue() {
        assertFalse(decide(humanContinuationActive = true))
        assertFalse(decide(manualContextWriteInProgress = true))
        assertFalse(decide(generationRecoveryBlocked = true))
        assertFalse(decide(queuePaused = true))
        assertFalse(decide(queueResetting = true))
        assertFalse(decide(gatewayBlocked = true))
        assertFalse(decide(hasUnexecutedTools = true))
    }

    @Test
    fun floatingReplyCopyMatchesActualSendMode() {
        assertEquals("回一句…", floatingReplyPlaceholder(generating = false, queueSendWhileGenerating = false))
        assertEquals("回一句…", floatingReplyPlaceholder(generating = false, queueSendWhileGenerating = true))
        assertEquals("插话发送（将打断当前回复）…", floatingReplyPlaceholder(generating = true, queueSendWhileGenerating = false))
        assertEquals("排队发送一句…", floatingReplyPlaceholder(generating = true, queueSendWhileGenerating = true))

        assertEquals("发送", floatingReplySendDescription(generating = false, queueSendWhileGenerating = false))
        assertEquals("插话发送", floatingReplySendDescription(generating = true, queueSendWhileGenerating = false))
        assertEquals("排队发送", floatingReplySendDescription(generating = true, queueSendWhileGenerating = true))
    }
}
