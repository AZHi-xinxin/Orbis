package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.STREAMING_VISUAL_EMISSION_INTERVAL_NANOS
import me.rerere.rikkahub.data.ai.shouldEmitStreamingVisualProgress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingThrottlePolicyTest {
    @Test
    fun visualProgress_emitsFirstTokenImmediately_thenEnforces10HzCap() {
        assertTrue(
            shouldEmitStreamingVisualProgress(
                pluginChecksActive = false,
                lastVisualEmissionNanos = 0L,
                nowNanos = 5_000_000L,
            )
        )
        assertFalse(
            shouldEmitStreamingVisualProgress(
                pluginChecksActive = false,
                lastVisualEmissionNanos = 1_000_000_000L,
                nowNanos = 1_000_000_000L + STREAMING_VISUAL_EMISSION_INTERVAL_NANOS - 1L,
            )
        )
        assertTrue(
            shouldEmitStreamingVisualProgress(
                pluginChecksActive = false,
                lastVisualEmissionNanos = 1_000_000_000L,
                nowNanos = 1_000_000_000L + STREAMING_VISUAL_EMISSION_INTERVAL_NANOS,
            )
        )
        assertFalse(
            shouldEmitStreamingVisualProgress(
                pluginChecksActive = true,
                lastVisualEmissionNanos = 0L,
                nowNanos = 10_000_000_000L,
            )
        )
    }

    @Test
    fun journalCheckpoint_throttlesIntermediateStreamingTo1Hz_butFlushesAllBoundariesImmediately() {
        // First streaming progress flushes immediately
        assertTrue(
            shouldPersistStreamingJournalCheckpoint(
                isStreamingProgress = true,
                hasToolTransition = false,
                isConsultationTurn = false,
                lastPersistedNanos = 0L,
                nowNanos = 50_000_000L,
            )
        )
        // Intermediate streaming progress within 1s skips redundant disk journal flush
        assertFalse(
            shouldPersistStreamingJournalCheckpoint(
                isStreamingProgress = true,
                hasToolTransition = false,
                isConsultationTurn = false,
                lastPersistedNanos = 2_000_000_000L,
                nowNanos = 2_000_000_000L + STREAMING_JOURNAL_CHECKPOINT_INTERVAL_NANOS - 1L,
            )
        )
        // Streaming progress at >= 1s flushes to disk journal
        assertTrue(
            shouldPersistStreamingJournalCheckpoint(
                isStreamingProgress = true,
                hasToolTransition = false,
                isConsultationTurn = false,
                lastPersistedNanos = 2_000_000_000L,
                nowNanos = 2_000_000_000L + STREAMING_JOURNAL_CHECKPOINT_INTERVAL_NANOS,
            )
        )
        // Non-streaming boundary (step finish / tool receipt / terminal metadata) always flushes
        assertTrue(
            shouldPersistStreamingJournalCheckpoint(
                isStreamingProgress = false,
                hasToolTransition = false,
                isConsultationTurn = false,
                lastPersistedNanos = 2_000_000_000L,
                nowNanos = 2_000_000_100L,
            )
        )
        // Tool transition always flushes immediately
        assertTrue(
            shouldPersistStreamingJournalCheckpoint(
                isStreamingProgress = true,
                hasToolTransition = true,
                isConsultationTurn = false,
                lastPersistedNanos = 2_000_000_000L,
                nowNanos = 2_000_000_100L,
            )
        )
        // Consultation turn always flushes immediately
        assertTrue(
            shouldPersistStreamingJournalCheckpoint(
                isStreamingProgress = true,
                hasToolTransition = false,
                isConsultationTurn = true,
                lastPersistedNanos = 2_000_000_000L,
                nowNanos = 2_000_000_100L,
            )
        )
    }
}
