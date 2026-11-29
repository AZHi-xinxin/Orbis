package me.rerere.rikkahub.data.ai

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class ToolTimingTest {
    private var nanos = 10_000_000_000L
    private var instant = Instant.parse("2026-11-28T04:05:06Z")
    private var zone = ZoneId.of("Asia/Shanghai")
    private fun timing() = ToolTiming({ nanos }, { instant }, { zone })

    @Test fun eachToolHasItsOwnDurationAndTheRunIncludesEarlierWork() {
        val timing = timing()
        nanos += 2_000_000_000L
        val first = timing.beginTool()
        nanos += 250_000_000L
        val firstFacts = timing.finishTool(first, ToolTimingOutcome.COMPLETED)
        assertEquals(250_000_000L, firstFacts.toolElapsedNanos)
        assertEquals(2_250_000_000L, firstFacts.generationElapsedNanos)
        nanos += 750_000_000L
        val second = timing.beginTool()
        nanos += 1_125_000_000L
        val secondFacts = timing.finishTool(second, ToolTimingOutcome.COMPLETED)
        assertEquals(1_125_000_000L, secondFacts.toolElapsedNanos)
        assertEquals(4_125_000_000L, secondFacts.generationElapsedNanos)
        assertEquals("调用已返回；工具用时1.125 秒；本次处理已过4.125 秒；回执时间：2026-11-28 12:05:06 +08:00 [Asia/Shanghai]", secondFacts.format())
    }

    @Test fun wallClockIsReceiptTimeAndCannotAlterMonotonicDurations() {
        val timing = timing()
        val start = timing.beginTool()
        instant = Instant.parse("2026-01-01T00:00:00Z")
        nanos += 3_000_000_000L
        val facts = timing.finishTool(start, ToolTimingOutcome.COMPLETED)
        assertEquals(3_000_000_000L, facts.toolElapsedNanos)
        assertEquals(3_000_000_000L, facts.generationElapsedNanos)
        assertEquals("2026-01-01 08:00:00 +08:00 [Asia/Shanghai]", facts.phoneTime)
        assertFalse(facts.format().contains("开始时间"))
    }

    @Test fun receiptReflectsCurrentZoneOffsetIncludingDaylightSaving() {
        val timing = timing()
        val start = timing.beginTool()
        instant = Instant.parse("2026-07-01T12:00:00Z")
        zone = ZoneId.of("America/Los_Angeles")
        assertEquals("2026-07-01 05:00:00 -07:00 [America/Los_Angeles]", timing.finishTool(start, ToolTimingOutcome.COMPLETED).phoneTime)
        instant = Instant.parse("2026-12-01T12:00:00Z")
        assertEquals("2026-12-01 04:00:00 -08:00 [America/Los_Angeles]", timing.finishTool(start, ToolTimingOutcome.COMPLETED).phoneTime)
        zone = ZoneId.of("UTC")
        assertEquals("2026-12-01 12:00:00 +00:00 [UTC]", timing.finishTool(start, ToolTimingOutcome.COMPLETED).phoneTime)
    }

    @Test fun lastConfirmedCompletionRateIncludesWholeAttemptAndNeverUsesCharacters() {
        val timing = timing()
        val start = timing.beginTool()
        assertNull(timing.finishTool(start, ToolTimingOutcome.COMPLETED).previousResponseRate)
        timing.recordSuccessfulResponse(120, 2_500_000_000L)
        val facts = timing.finishTool(start, ToolTimingOutcome.COMPLETED)
        assertEquals(120L, facts.previousResponseRate!!.completionTokens)
        assertEquals(48.0, facts.previousResponseRate!!.tokensPerSecond, 0.0)
        assertTrue(facts.format().endsWith("上一响应平均48.00 token/s（含等待）"))
        assertFalse(facts.format().contains("解码"))
        assertFalse(facts.format().contains("字符"))
    }

    @Test fun latestSuccessfulResponseWithoutReliableUsageClearsOlderRate() {
        val timing = timing()
        for (tokens in listOf<Long?>(null, 0, -1)) {
            timing.recordSuccessfulResponse(60, 2_000_000_000L)
            assertNotNull(timing.finishTool(null, ToolTimingOutcome.NOT_EXECUTED).previousResponseRate)
            timing.recordSuccessfulResponse(tokens, 2_000_000_000L)
            val facts = timing.finishTool(null, ToolTimingOutcome.NOT_EXECUTED)
            assertNull(facts.previousResponseRate)
            assertFalse(facts.format().contains("token/s"))
        }
    }

    @Test fun invalidAttemptElapsedOmitsRateWithoutInventingSpeed() {
        val timing = timing()
        for (elapsed in listOf(-1L, 0L, 999_999L, 86_400_000_000_001L, Long.MAX_VALUE)) {
            timing.recordSuccessfulResponse(10, 1_000_000_000L)
            timing.recordSuccessfulResponse(10, elapsed)
            assertNull(timing.finishTool(null, ToolTimingOutcome.NOT_EXECUTED).previousResponseRate)
        }
        timing.recordSuccessfulResponse(10, 1_000_000L)
        assertNotNull(timing.finishTool(null, ToolTimingOutcome.NOT_EXECUTED).previousResponseRate)
        timing.recordSuccessfulResponse(10, 86_400_000_000_000L)
        assertNotNull(timing.finishTool(null, ToolTimingOutcome.NOT_EXECUTED).previousResponseRate)
    }

    @Test fun failedCancelledAndUnexecutedToolsNeverClaimCompletion() {
        val timing = timing()
        val start = timing.beginTool()
        nanos += 500_000_000L
        val failed = timing.finishTool(start, ToolTimingOutcome.FAILED)
        val cancelled = timing.finishTool(start, ToolTimingOutcome.CANCELLED)
        val unexecuted = timing.finishTool(start, ToolTimingOutcome.NOT_EXECUTED)
        assertTrue(failed.format().startsWith("调用异常；工具用时0.500 秒"))
        assertTrue(cancelled.format().startsWith("工具已取消；工具用时0.500 秒"))
        assertTrue(unexecuted.format().startsWith("工具未执行；本次处理已过0.500 秒"))
        for (facts in listOf(failed, cancelled, unexecuted)) assertFalse(facts.format().contains("调用已返回"))
        assertNull(unexecuted.toolElapsedNanos)
        assertFalse(unexecuted.format().contains("工具用时"))
    }

    @Test fun failedToolDoesNotReplaceTheLastSuccessfulProviderRate() {
        val timing = timing()
        timing.recordSuccessfulResponse(90, 3_000_000_000L)
        val failed = timing.finishTool(timing.beginTool(), ToolTimingOutcome.FAILED)
        assertEquals(30.0, failed.previousResponseRate!!.tokensPerSecond, 0.0)
        timing.recordSuccessfulResponse(80, 2_000_000_000L)
        assertEquals(40.0, timing.finishTool(null, ToolTimingOutcome.NOT_EXECUTED).previousResponseRate!!.tokensPerSecond, 0.0)
        assertEquals(30.0, failed.previousResponseRate!!.tokensPerSecond, 0.0)
    }

    @Test fun resumedProcessingStartsFreshAndForeignToolMarkDoesNotLeakElapsed() {
        val old = timing()
        val oldMark = old.beginTool()
        old.recordSuccessfulResponse(12, 1_000_000_000L)
        nanos += 10_000_000_000L
        val resumed = timing()
        nanos += 1_000_000_000L
        val facts = resumed.finishTool(oldMark, ToolTimingOutcome.COMPLETED)
        assertNull(facts.toolElapsedNanos)
        assertEquals(1_000_000_000L, facts.generationElapsedNanos)
        assertNull(facts.previousResponseRate)
        assertTrue(facts.format().contains("工具用时不可确认"))
    }

    @Test fun monotonicRegressionOrOverflowIsUnknownRatherThanNegativeOrZero() {
        val timing = timing()
        val start = timing.beginTool()
        nanos -= 1
        val facts = timing.finishTool(start, ToolTimingOutcome.COMPLETED)
        assertNull(facts.toolElapsedNanos)
        assertNull(facts.generationElapsedNanos)
        assertTrue(facts.format().contains("本次处理已过不可确认"))
        nanos = Long.MIN_VALUE
        val overflow = timing()
        val mark = overflow.beginTool()
        nanos = Long.MAX_VALUE
        assertNull(overflow.finishTool(mark, ToolTimingOutcome.COMPLETED).generationElapsedNanos)
    }

    @Test fun longProcessingAndSleepAreNotDiscardedByRateValidityLimits() {
        val timing = timing()
        val start = timing.beginTool()
        nanos += 172_800_123_000_000L
        val facts = timing.finishTool(start, ToolTimingOutcome.COMPLETED)
        assertEquals(172_800_123_000_000L, facts.toolElapsedNanos)
        assertEquals(172_800_123_000_000L, facts.generationElapsedNanos)
        assertTrue(facts.format().contains("172800.123 秒"))
    }

    @Test fun missingClockMetadataDoesNotForgeTimeOrBreakBusinessOutcome() {
        val timing = ToolTiming({ error("synthetic secret clock error") }, { error("synthetic secret wall error") }, { zone })
        val facts = timing.finishTool(timing.beginTool(), ToolTimingOutcome.COMPLETED)
        assertNull(facts.toolElapsedNanos)
        assertNull(facts.generationElapsedNanos)
        assertNull(facts.phoneTime)
        assertEquals("调用已返回；工具用时不可确认；本次处理已过不可确认；回执时间：不可确认", facts.format())
        assertFalse(facts.format().contains("secret"))
    }

    @Test fun cancellationFromInjectedClockIsNotSilentlySwallowed() {
        val timing = ToolTiming({ nanos }, { throw CancellationException("cancel") }, { zone })
        try {
            timing.finishTool(null, ToolTimingOutcome.CANCELLED)
            fail("clock cancellation must propagate")
        } catch (_: CancellationException) { }
    }

    @Test fun decimalFormattingDoesNotDependOnPhoneLocale() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val timing = timing()
            val start = timing.beginTool()
            nanos += 12_345_000L
            timing.recordSuccessfulResponse(25, 2_000_000_000L)
            val text = timing.finishTool(start, ToolTimingOutcome.COMPLETED).format()
            assertTrue(text.contains("工具用时0.012 秒"))
            assertTrue(text.contains("上一响应平均12.50 token/s（含等待）"))
        } finally {
            Locale.setDefault(old)
        }
    }
}
