package me.rerere.rikkahub.data.orbis.sentinel

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.orbis.OrbisEventBinding
import me.rerere.rikkahub.data.orbis.OrbisEventInbox
import me.rerere.rikkahub.data.orbis.OrbisIncomingEvent
import org.junit.Assert.*
import org.junit.Test

/** Synthetic in-memory ledgers only; never observes a device or calls a model. */
class OrbisSentinelDiagnosticsTest {
    private val binding = OrbisSentinelBinding("11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222")
    private fun rule() = OrbisSentinelRule(id = "test-rule", assistantId = binding.assistantId,
        conversationId = binding.conversationId, type = OrbisSentinelType.INTERVAL,
        prompt = "synthetic prompt", enabled = true, intervalMs = 60_000, createdAtMs = 1)
    private class Disk {
        var text: String? = null
        var failBeforeWrite = false
        var failAfterWrite = false
        fun open() = OrbisSentinelRuleStore({ text }, {
            if (failBeforeWrite) throw IOException("PRIVATE_PATH")
            text = it
            if (failAfterWrite) throw IOException("PRIVATE_PATH_AFTER_COMMIT")
        })
    }
    private fun failure(stage: SentinelFailureStage, error: Exception): Exception = try {
        sentinelStep(stage) { throw error }
    } catch (e: Exception) { e }

    @Test fun `all stages preserve exact whitelisted code but no raw exception or payload`() {
        SentinelFailureStage.entries.forEach { stage ->
            val diagnostic = sentinelFailureDiagnostic(failure(stage,
                IllegalStateException("PRIVATE CHAT KEY", IllegalArgumentException("event_inbox_full"))), SentinelFailureStage.SCHEDULER, 123)
            assertEquals(stage, diagnostic.stage); assertEquals("event_inbox_full", diagnostic.code)
            assertFalse(Json.encodeToString(diagnostic).contains("PRIVATE"))
            assertTrue(stage.location.startsWith("OrbisSentinels.kt#") || stage.location.startsWith("OrbisSentinelService.kt#"))
            diagnostic.validate()
        }
        val privateCode = sentinelFailureDiagnostic(IOException("https://PRIVATE_SECRET/path"), SentinelFailureStage.BIND, 1)
        assertEquals("local_io_failed", privateCode.code)
        assertFalse(Json.encodeToString(privateCode).contains("PRIVATE"))
        assertEquals("unexpected_exception", sentinelFailureDiagnostic(
            IllegalStateException("event_inbox_full PRIVATE_PAYLOAD"), SentinelFailureStage.ACCEPT, 1).code)
        assertEquals("message_node_storage_limit", sentinelFailureDiagnostic(
            me.rerere.rikkahub.data.db.MessageNodeCapacityException("message_node_storage_limit"), SentinelFailureStage.BIND, 1).code)
    }

    @Test fun `nested steps retain inner failing stage and cancellation is identical`() {
        val inner = failure(SentinelFailureStage.ACCEPT, IllegalStateException("event_inbox_verify_failed"))
        val nested = failure(SentinelFailureStage.SCHEDULER, inner)
        assertSame(inner, nested)
        assertEquals(SentinelFailureStage.ACCEPT, sentinelFailureDiagnostic(nested, SentinelFailureStage.SCHEDULER, 1).stage)
        val cancelled = CancellationException("PRIVATE")
        assertSame(cancelled, failure(SentinelFailureStage.BIND, cancelled))
        var calls = 0
        assertEquals(42, sentinelStep(SentinelFailureStage.COMPLETE) { calls++; 42 })
        assertEquals(1, calls)
    }

    @Test fun `pre-reservation target failure persists without creating event or changing schedule`() {
        val disk = Disk(); val store = disk.open(); val original = store.create(rule())
        val diagnosis = OrbisSentinelDiagnostic(100, SentinelFailureStage.TARGET, "message_node_storage_limit")
        store.recordFailure(original.id, binding, null, diagnosis)
        val restored = disk.open().get(original.id)!!
        assertEquals(original, restored.copy(lastDiagnostic = null))
        assertEquals(diagnosis, restored.lastDiagnostic)
        assertNull(restored.lastError); assertTrue(store.executions().isEmpty())
    }

    @Test fun `staged diagnosis survives reopen and keeps pending identity text and old error`() {
        val disk = Disk(); val store = disk.open(); store.create(rule())
        store.reserveFire("test-rule", "event-1", 100)
        val staged = store.stageEventText("test-rule", "event-1", "synthetic frozen text")
        val diagnostic = OrbisSentinelDiagnostic(101, SentinelFailureStage.BIND, "event_inbox_full")
        store.recordFailure(staged.id, binding, "event-1", diagnostic, "observation_or_delivery_failed")
        val reopened = disk.open()
        assertEquals(staged, reopened.get(staged.id)!!.copy(lastError = null, lastDiagnostic = null))
        val execution = reopened.executions().single()
        assertEquals(OrbisSentinelExecutionStatus.STAGED, execution.status)
        assertEquals("observation_or_delivery_failed", execution.detail); assertEquals(diagnostic, execution.diagnostic)
        assertNull(execution.receivedAtMs)
    }

    @Test fun `accepted inbox then failed completion remains one event and can reconcile exact receipt`() {
        val disk = Disk(); val store = disk.open(); store.create(rule())
        store.reserveFire("test-rule", "event-1", 100)
        store.stageEventText("test-rule", "event-1", "synthetic frozen text")
        var inboxText: String? = null
        val inbox = OrbisEventInbox({ inboxText }, { inboxText = it })
        val target = OrbisEventBinding(binding.assistantId, binding.conversationId)
        val source = "native_sentinel.test-rule"
        inbox.bind(setOf(source), target)
        val input = OrbisIncomingEvent("event-1", source, "synthetic frozen text")
        val accepted = inbox.accept(input, target, 110, independentDelivery = true).first
        disk.failBeforeWrite = true
        val error = try {
            sentinelStep(SentinelFailureStage.COMPLETE) { store.completeFire("test-rule", "event-1", accepted.receivedAt) }
            error("expected failure")
        } catch (e: Exception) { e }
        val diagnostic = sentinelFailureDiagnostic(error, SentinelFailureStage.SCHEDULER, 111)
        assertEquals(SentinelFailureStage.COMPLETE, diagnostic.stage)
        assertEquals("local_io_failed", diagnostic.code)
        disk.failBeforeWrite = false
        store.recordFailure("test-rule", binding, "event-1", diagnostic, "observation_or_delivery_failed")
        assertEquals(1, inbox.state.value.events.size)
        assertEquals(OrbisSentinelExecutionStatus.STAGED, store.executions().single().status)
        val receipt = OrbisEventInbox({ inboxText }, { inboxText = it }).receipt(source, "event-1")!!
        val reopened = disk.open()
        reopened.completeFire("test-rule", "event-1", receipt.receivedAt)
        assertNull(reopened.get("test-rule")!!.pendingEventId)
        assertNull(reopened.get("test-rule")!!.lastDiagnostic)
        assertEquals(diagnostic, reopened.executions().single().diagnostic) // historical fact retained
        assertEquals(OrbisSentinelExecutionStatus.ACCEPTED, reopened.executions().single().status)
        assertTrue(inbox.accept(input, target, 120, independentDelivery = true).second)
        assertEquals(1, inbox.state.value.events.size)
    }

    @Test fun `paused pending remains blocked and stale or cross owner diagnostics do nothing`() {
        val disk = Disk(); val store = disk.open(); store.create(rule())
        store.reserveFire("test-rule", "event-1", 100)
        store.stageEventText("test-rule", "event-1", "synthetic frozen text")
        store.setHumanEnabled(false, 105)
        val before = store.refresh()
        val diagnostic = OrbisSentinelDiagnostic(106, SentinelFailureStage.ACCEPT, "event_target_changed")
        assertNull(store.recordFailure("test-rule", binding.copy(assistantId = binding.conversationId), "event-1", diagnostic))
        assertNull(store.recordFailure("test-rule", binding, "stale-event", diagnostic))
        assertEquals(before, store.refresh())
        store.recordFailure("test-rule", binding, "event-1", diagnostic)
        val after = disk.open().refresh()
        assertFalse(after.enabled); assertTrue(after.rules.single().pendingBlocked)
        assertEquals(before.masterGeneration, after.masterGeneration)
        assertEquals(OrbisSentinelExecutionStatus.BLOCKED, after.executions.single().status)
        assertEquals("human_disabled", after.rules.single().lastError)
    }

    @Test fun `uncertain completion write that actually committed is diagnosed without reserving it again`() {
        val disk = Disk(); val store = disk.open(); store.create(rule())
        store.reserveFire("test-rule", "event-1", 100)
        store.stageEventText("test-rule", "event-1", "synthetic frozen text")
        disk.failAfterWrite = true
        val error = try {
            sentinelStep(SentinelFailureStage.COMPLETE) { store.completeFire("test-rule", "event-1", 110) }
            error("expected failure")
        } catch (e: Exception) { e }
        disk.failAfterWrite = false
        val reopened = disk.open()
        assertNull(reopened.get("test-rule")!!.pendingEventId)
        val diagnostic = sentinelFailureDiagnostic(error, SentinelFailureStage.SCHEDULER, 111)
        reopened.recordFailure("test-rule", binding, null, diagnostic)
        assertEquals(110L, reopened.get("test-rule")!!.lastFiredAtMs)
        assertEquals(diagnostic, reopened.get("test-rule")!!.lastDiagnostic)
        assertEquals(OrbisSentinelExecutionStatus.ACCEPTED, reopened.executions().single().status)
        reopened.completeFire("test-rule", "event-1", 110) // existing acknowledgement is idempotent
        assertEquals(1, reopened.executions().size)
        assertEquals("event-1", reopened.executions().single().eventId)
    }

    @Test fun `invalid diagnosis or configuration forgery is rejected and old json remains readable`() {
        val disk = Disk(); val store = disk.open(); val original = store.create(rule())
        assertNull(Json.decodeFromString<OrbisSentinelRule>(Json.encodeToString(original)).lastDiagnostic)
        val before = disk.text
        val bad = OrbisSentinelDiagnostic(100, SentinelFailureStage.ACCEPT, "PRIVATE_TOKEN")
        assertTrue(runCatching { store.recordFailure(original.id, binding, null, bad) }.isFailure)
        assertEquals(before, disk.text)
        val good = bad.copy(code = "event_inbox_full")
        assertTrue(runCatching { store.update(original.id, binding, 100) { it.copy(lastDiagnostic = good) } }.isFailure)
        assertTrue(runCatching { disk.open().create(rule().copy(id = "forged", lastDiagnostic = good)) }.isFailure)
        assertEquals(before, disk.text)
    }

    @Test fun `network IOException subtypes are separated from local_io_failed and keep Dev419 rollback compatibility`() {
        val timeout = sentinelFailureDiagnostic(
            java.net.SocketTimeoutException("https://PRIVATE_HOST/v1/chat Bearer sk-secret"),
            SentinelFailureStage.PROACTIVE,
            1000L,
        )
        assertEquals(SentinelFailureStage.PROACTIVE, timeout.stage)
        assertEquals("unexpected_exception", timeout.code)
        assertEquals("network_timeout", timeout.detailCode)
        assertFalse(Json.encodeToString(timeout).contains("PRIVATE_HOST"))
        assertFalse(Json.encodeToString(timeout).contains("sk-secret"))

        val wrappedTimeout = sentinelFailureDiagnostic(
            IOException("wrapper PRIVATE", java.net.SocketTimeoutException("read timed out")),
            SentinelFailureStage.PROACTIVE,
            1001L,
        )
        assertEquals("unexpected_exception", wrappedTimeout.code)
        assertEquals("network_timeout", wrappedTimeout.detailCode)

        val dns = sentinelFailureDiagnostic(
            java.net.UnknownHostException("private.example.com"),
            SentinelFailureStage.PROACTIVE,
            1002L,
        )
        assertEquals("unexpected_exception", dns.code)
        assertEquals("network_dns_failed", dns.detailCode)

        val tls = sentinelFailureDiagnostic(
            javax.net.ssl.SSLHandshakeException("cert mismatch PRIVATE"),
            SentinelFailureStage.PROACTIVE,
            1003L,
        )
        assertEquals("unexpected_exception", tls.code)
        assertEquals("network_tls_failed", tls.detailCode)

        val connect = sentinelFailureDiagnostic(
            java.net.ConnectException("Connection refused 10.0.0.1"),
            SentinelFailureStage.PROACTIVE,
            1004L,
        )
        assertEquals("unexpected_exception", connect.code)
        assertEquals("network_connection_failed", connect.detailCode)

        val protocol = sentinelFailureDiagnostic(
            java.net.ProtocolException("unexpected end of stream"),
            SentinelFailureStage.PROACTIVE,
            1005L,
        )
        assertEquals("unexpected_exception", protocol.code)
        assertEquals("network_protocol_failed", protocol.detailCode)

        val httpError = sentinelFailureDiagnostic(
            me.rerere.ai.util.HttpException(message = "Bad Gateway PRIVATE_BODY", httpStatus = 502),
            SentinelFailureStage.PROACTIVE,
            1006L,
        )
        assertEquals("unexpected_exception", httpError.code)
        assertEquals("http_error", httpError.detailCode)

        // Synthetic OkHttp-originated plain EOFException / IOException classifies as network, not local file IO.
        val okhttpEof = java.io.EOFException("PRIVATE_STREAM_EOF").apply {
            stackTrace = arrayOf(
                StackTraceElement("okhttp3.internal.http1.Http1ExchangeCodec", "readResponseHeaders", "Http1ExchangeCodec.kt", 190),
                StackTraceElement("me.rerere.ai.provider.providers.OpenAIAPI", "generateText", "OpenAIAPI.kt", 42),
            )
        }
        val eofDiag = sentinelFailureDiagnostic(okhttpEof, SentinelFailureStage.PROACTIVE, 1007L)
        assertEquals("unexpected_exception", eofDiag.code)
        assertEquals("network_stream_eof", eofDiag.detailCode)

        val okhttpGenericIo = IOException("PRIVATE_OKHTTP_IO").apply {
            stackTrace = arrayOf(
                StackTraceElement("okhttp3.internal.connection.RealCall", "execute", "RealCall.kt", 154),
            )
        }
        val netIoDiag = sentinelFailureDiagnostic(okhttpGenericIo, SentinelFailureStage.PROACTIVE, 1008L)
        assertEquals("unexpected_exception", netIoDiag.code)
        assertEquals("network_io_failed", netIoDiag.detailCode)

        // True local file IO stays local_io_failed with null detailCode (byte-identical Dev419 JSON).
        val localFileNotFound = sentinelFailureDiagnostic(
            java.io.FileNotFoundException("/data/user/0/private/rules.json"),
            SentinelFailureStage.PROACTIVE,
            1009L,
        )
        assertEquals("local_io_failed", localFileNotFound.code)
        assertNull(localFileNotFound.detailCode)
        assertFalse(Json.encodeToString(localFileNotFound).contains("detailCode"))

        // Forged detailCode is rejected by validate().
        val badDetail = OrbisSentinelDiagnostic(1010L, SentinelFailureStage.PROACTIVE, "unexpected_exception", detailCode = "PRIVATE_CODE")
        assertTrue(runCatching { badDetail.validate() }.isFailure)

        // Sanitized log line contains stage/location/code/detail/exception class chain and zero raw secrets.
        val logLine = formatSentinelFailureLogLine("65d070ae", wrappedTimeout, IOException("Bearer sk-SECRET https://evil.test", java.net.SocketTimeoutException("PRIVATE_MSG")))
        assertTrue(logLine.contains("rule=65d070ae"))
        assertTrue(logLine.contains("stage=proactive"))
        assertTrue(logLine.contains("code=unexpected_exception"))
        assertTrue(logLine.contains("detail=network_timeout"))
        assertTrue(logLine.contains("ex=IOException->SocketTimeoutException"))
        assertFalse(logLine.contains("SECRET"))
        assertFalse(logLine.contains("PRIVATE"))
        assertFalse(logLine.contains("https://"))

        // ChatGptPlanFailure preserves detailCode for NETWORK and HTTP 502.
        val planNet = sentinelFailureDiagnostic(
            me.rerere.ai.provider.chatgpt.ChatGptPlanFailure.from(java.net.SocketTimeoutException("timeout")),
            SentinelFailureStage.PROACTIVE,
            1011L,
        )
        assertEquals("unexpected_exception", planNet.code)
        assertEquals("network_io_failed", planNet.detailCode)

        val plan502 = sentinelFailureDiagnostic(
            me.rerere.ai.provider.chatgpt.ChatGptPlanFailure.from(
                me.rerere.ai.util.HttpException(message = "server", httpStatus = 502),
                status = 502,
            ),
            SentinelFailureStage.PROACTIVE,
            1012L,
        )
        assertEquals("unexpected_exception", plan502.code)
        assertEquals("http_error", plan502.detailCode)

        // Status-less local ChatGptPlanFailure(SIGN_IN) is NOT mislabeled as a remote http_error.
        val planLocalSignIn = sentinelFailureDiagnostic(
            me.rerere.ai.provider.chatgpt.ChatGptPlanFailure.from(IllegalStateException("siwc_not_signed_in")),
            SentinelFailureStage.PROACTIVE,
            1017L,
        )
        assertEquals("unexpected_exception", planLocalSignIn.code)
        assertNull(planLocalSignIn.detailCode)

        // Spoofed message matching internal code NEVER overrides trusted SocketTimeoutException or HttpException.
        val spoofedTimeout = sentinelFailureDiagnostic(
            java.net.SocketTimeoutException("database_failed"),
            SentinelFailureStage.PROACTIVE,
            1013L,
        )
        assertEquals("unexpected_exception", spoofedTimeout.code)
        assertEquals("network_timeout", spoofedTimeout.detailCode)

        val spoofedHttp = sentinelFailureDiagnostic(
            me.rerere.ai.util.HttpException(message = "local_io_failed", httpStatus = 200),
            SentinelFailureStage.PROACTIVE,
            1014L,
        )
        assertEquals("unexpected_exception", spoofedHttp.code)
        assertEquals("http_error", spoofedHttp.detailCode)

        // Plain non-network InterruptedIOException stays local_io_failed, while OkHttp InterruptedIOException becomes network_timeout.
        val localInterrupted = sentinelFailureDiagnostic(
            java.io.InterruptedIOException("file"),
            SentinelFailureStage.COMPLETE,
            1015L,
        )
        assertEquals("local_io_failed", localInterrupted.code)
        assertNull(localInterrupted.detailCode)

        val okhttpInterrupted = java.io.InterruptedIOException("timeout").apply {
            stackTrace = arrayOf(
                StackTraceElement("okio.AsyncTimeout", "newTimeoutException", "AsyncTimeout.kt", 120),
                StackTraceElement("okhttp3.internal.connection.RealCall", "execute", "RealCall.kt", 154),
            )
        }
        val netInterrupted = sentinelFailureDiagnostic(okhttpInterrupted, SentinelFailureStage.PROACTIVE, 1016L)
        assertEquals("unexpected_exception", netInterrupted.code)
        assertEquals("network_timeout", netInterrupted.detailCode)
    }
}
