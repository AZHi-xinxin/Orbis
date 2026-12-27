package me.rerere.rikkahub.data.ai.transformers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessage
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.orbis.diagnostics.PREVIOUS_TURN_ERROR_RECEIPT_TTL_MS
import me.rerere.rikkahub.data.orbis.diagnostics.PreviousTurnErrorReceiptStore
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId
import kotlin.uuid.Uuid

class PreviousTurnErrorReceiptTest {
    private val assistantA = Uuid.parse("11111111-1111-4111-8111-111111111111")
    private val assistantB = Uuid.parse("22222222-2222-4222-8222-222222222222")
    private val conv1 = Uuid.parse("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
    private val conv2 = Uuid.parse("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")

    @Test
    fun recordsSanitizedFailureExcludesCancellationAndIsolatesByAssistantAndConversation() {
        var now = 1_700_000_000_000L
        val store = PreviousTurnErrorReceiptStore(clock = { now })

        // Manual cancellation is never recorded.
        assertNull(store.recordFailure(assistantA, conv1, CancellationException("user stopped")))
        assertNull(store.peek(assistantA, conv1))

        // Upstream error with secret URL / token / body is sanitized strictly to closed code + HTTP status.
        val failure = HttpException(
            message = "HTTP 429 from https://secret.example.com/v1 Bearer sk-PRIVATE-KEY body=TOP_SECRET",
            httpStatus = 429,
        )
        val recorded = store.recordFailure(assistantA, conv1, failure)!!
        assertEquals("model_rate_limited", recorded.code)
        assertEquals(429, recorded.httpStatus)

        // Strictly isolated by (assistantId, conversationId).
        assertEquals(recorded, store.peek(assistantA, conv1))
        assertNull(store.peek(assistantB, conv1))
        assertNull(store.peek(assistantA, conv2))

        // Expires strictly after 30 minutes.
        now += PREVIOUS_TURN_ERROR_RECEIPT_TTL_MS
        assertEquals(recorded, store.peek(assistantA, conv1))
        now += 1L
        assertNull(store.peek(assistantA, conv1))
    }

    @Test
    fun clearIfMatchingClearsResolvedReceiptWithoutWipingNewerFailure() {
        var now = 1_700_000_000_000L
        val store = PreviousTurnErrorReceiptStore(clock = { now })
        val first = store.recordCode(assistantA, conv1, "model_network_failed")!!
        now += 5_000L
        val second = store.recordCode(assistantA, conv1, "model_server_failed", httpStatus = 502)!!

        // Clearing stale ID must not erase the newer failure.
        assertFalse(store.clearIfMatching(assistantA, conv1, first.id))
        assertEquals(second, store.peek(assistantA, conv1))

        // Clearing exact current ID clears cleanly.
        assertTrue(store.clearIfMatching(assistantA, conv1, second.id))
        assertNull(store.peek(assistantA, conv1))
    }

    @Test
    fun tailProjectionPreservesEarlierPrefixSeparatesTenseIsIdempotentAndLeaksNoSecrets() {
        val now = 1_700_000_000_000L
        val store = PreviousTurnErrorReceiptStore(clock = { now })
        val receipt = store.recordFailure(
            assistantA,
            conv1,
            HttpException("HTTP 503 https://private-gateway.local Bearer sk-secret-123", httpStatus = 503),
        )!!

        val prefixUser = UIMessage.user("早安，先聊点别的。")
        val prefixAssistant = UIMessage.assistant("早安！")
        val currentUser = UIMessage.user("刚才怎么报错了？")
        val originalMessages = listOf(prefixUser, prefixAssistant, currentUser)

        val projectedAt = now + 95_000L
        val once = applyPreviousTurnErrorReceipt(
            messages = originalMessages,
            receipt = receipt,
            projectedAtMs = projectedAt,
            zoneId = ZoneId.of("Asia/Shanghai"),
        )
        // Earlier prefix messages stay reference/byte-identical (cache safe).
        assertSame(prefixUser, once[0])
        assertSame(prefixAssistant, once[1])
        // Original current user message is never mutated in place.
        assertEquals(1, currentUser.parts.size)
        assertEquals(2, once[2].parts.size)

        val injectedText = (once[2].parts[1] as UIMessagePart.Text).text
        assertTrue(injectedText.contains("<orbis_previous_turn_error_receipt>"))
        assertTrue(injectedText.contains("【上一轮】"))
        assertTrue(injectedText.contains("【当前这一轮】用户输入已正常送达模型、目前未报错"))
        assertTrue(injectedText.contains("切勿重复重做上一轮可能已执行过的写入类工具"))
        assertTrue(injectedText.contains("model_server_failed"))
        assertTrue(injectedText.contains("HTTP 503"))
        assertTrue(injectedText.contains("约 1 分钟前"))
        assertFalse(injectedText.contains("private-gateway"))
        assertFalse(injectedText.contains("sk-secret-123"))

        // Multi-step tool turn with frozen projectedAtMs produces byte-identical projection when bound to currentUser.id.
        val step2Input = once + UIMessage.assistant("让我查一下")
        val step2Projected = applyPreviousTurnErrorReceipt(
            messages = step2Input,
            receipt = receipt,
            projectedAtMs = projectedAt,
            zoneId = ZoneId.of("Asia/Shanghai"),
            targetMessageId = currentUser.id,
        )
        assertEquals(once[2], step2Projected[2])
        assertEquals(2, step2Projected[2].parts.size)

        // Null or expired receipt strips any old marker cleanly.
        val cleared = applyPreviousTurnErrorReceipt(once, receipt = null, projectedAtMs = projectedAt)
        assertEquals(1, cleared[2].parts.size)
        val expired = applyPreviousTurnErrorReceipt(once, receipt = receipt, projectedAtMs = now + PREVIOUS_TURN_ERROR_RECEIPT_TTL_MS + 1L)
        assertEquals(1, expired[2].parts.size)
    }

    @Test
    fun sentinelVisualAndPatTurnsNeverMutateOlderHumanMessageOrConsumeReceipt() {
        val now = 1_700_000_000_000L
        val store = PreviousTurnErrorReceiptStore(clock = { now })
        val receipt = store.recordFailure(assistantA, conv1, HttpException("failure", httpStatus = 429))!!

        val oldHuman = UIMessage.user("old")
        val oldReply = UIMessage.assistant("response")
        val sentinelEvent = UIMessage.user("timer").copy(
            orbisEvent = me.rerere.ai.ui.OrbisEventMetadata("stub", "sentinel", "stub", now + 100L),
        )
        val syntheticVisual = UIMessage.user("frame").copy(
            isSynthetic = true,
            orbisVoiceCallKind = "visual",
        )
        val silentPat = UIMessage.user("pat").copy(
            orbisPat = me.rerere.ai.ui.OrbisPatMetadata(
                patId = "pat-1",
                actor = "human",
                target = "ai",
                note = "拍了拍",
                createdAtMs = now + 150L,
            ),
        )

        val voiceOpeningSystem = UIMessage.system("开场白").copy(
            isSynthetic = true,
            orbisVoiceCallKind = "opening",
        )

        for (tail in listOf(sentinelEvent, syntheticVisual, silentPat, voiceOpeningSystem)) {
            val input = listOf(oldHuman, oldReply, tail)
            assertNull(resolveEligiblePreviousTurnErrorTargetMessageId(input))
            assertNull(resolveEligiblePreviousTurnErrorTargetMessageId(input, expectedIncomingMessageId = tail.id))
            val projected = applyPreviousTurnErrorReceipt(input, receipt, now + 300L)
            assertEquals("Non-human tail must not mutate any message (including index 0)", input, projected)
        }

        // Real human turn targets ONLY index 2 (new human message), leaving index 0 untouched.
        val newHuman = UIMessage.user("now")
        val humanInput = listOf(oldHuman, oldReply, newHuman)
        assertEquals(newHuman.id, resolveEligiblePreviousTurnErrorTargetMessageId(humanInput))
        assertEquals(newHuman.id, resolveEligiblePreviousTurnErrorTargetMessageId(humanInput, expectedIncomingMessageId = newHuman.id))
        assertNull(resolveEligiblePreviousTurnErrorTargetMessageId(humanInput, expectedIncomingMessageId = oldHuman.id))
        val humanProjected = applyPreviousTurnErrorReceipt(humanInput, receipt, now + 300L)
        assertSame(oldHuman, humanProjected[0])
        assertSame(oldReply, humanProjected[1])
        assertEquals(2, humanProjected[2].parts.size)
        // Explicit targetMessageId mismatch never projects.
        val mismatchProjected = applyPreviousTurnErrorReceipt(
            humanInput,
            receipt,
            now + 300L,
            targetMessageId = oldHuman.id,
        )
        assertEquals(humanInput, mismatchProjected)

        // ChatGptPlanFailure kinds take precedence over generic 403 status (403 HTML=NETWORK, 403 quota=LIMIT).
        val planNetwork = me.rerere.ai.provider.chatgpt.ChatGptPlanFailure.from(java.net.SocketTimeoutException("timeout"))
        assertEquals("model_network_failed", store.recordFailure(assistantA, conv2, planNetwork)!!.code)

        val plan403Html = me.rerere.ai.provider.chatgpt.ChatGptPlanFailure.http(
            error = null,
            response = okhttp3.Response.Builder()
                .request(okhttp3.Request.Builder().url("https://chatgpt.com/backend-api/codex/responses").build())
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(403)
                .message("Forbidden")
                .body(okhttp3.ResponseBody.create(null, "<html>blocked</html>"))
                .build(),
        )
        assertEquals("model_network_failed", store.recordFailure(assistantA, conv2, plan403Html)!!.code)

        val plan403Limit = me.rerere.ai.provider.chatgpt.ChatGptPlanFailure.from(
            HttpException(message = "quota", httpStatus = 403, code = "subscription_sharing_usage_limit_exceeded"),
        )
        assertEquals("model_rate_limited", store.recordFailure(assistantA, conv2, plan403Limit)!!.code)

        // Codeless HTTP 402 wrapped in ChatGptPlanFailure retains dedicated model_payment_required classification.
        val plan402 = me.rerere.ai.provider.chatgpt.ChatGptPlanFailure.from(HttpException(message = "payment", httpStatus = 402))
        assertEquals("model_payment_required", store.recordFailure(assistantA, conv2, plan402)!!.code)

        // ScreenShareFrameRevokedException is NEVER recorded as a failure receipt (independent of mayContinue).
        assertNull(store.recordFailure(assistantA, conv2, ScreenShareFrameRevokedException()))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun delayedSentinelSaveFailureAfterNewHumanSendNeverOverwritesHumanReceipt() = runTest {
        for (mode in listOf("normal", "fail_before_human", "fail_after_human")) {
            val base = me.rerere.rikkahub.data.model.Conversation(
                assistantId = Uuid.random(),
                messageNodes = emptyList(),
            )
            val shared = kotlinx.coroutines.flow.MutableStateFlow(base)
            val store = PreviousTurnErrorReceiptStore(clock = { 1000L })
            val oldReceipt = store.recordFailure(base.assistantId, base.id, HttpException("rate_limit", httpStatus = 429))!!

            val sentinel = me.rerere.rikkahub.data.orbis.OrbisInboxEvent(
                eventId = "fresh",
                source = "native_sentinel.test",
                text = "timer",
                wake = true,
                assistantId = base.assistantId.toString(),
                conversationId = base.id.toString(),
                receivedAt = 100L,
                independentDelivery = true,
            )
            val trigger = UIMessage.user(sentinel.text).copy(
                id = Uuid.parse(sentinel.id),
                orbisEvent = me.rerere.ai.ui.OrbisEventMetadata(sentinel.id, sentinel.source, sentinel.eventId, sentinel.receivedAt),
            )
            val human = UIMessage.user("next human")
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val bytes = object : me.rerere.rikkahub.data.ai.checkpoint.GenerationCheckpointStore {
                override fun read(conversationId: Uuid): ByteArray? = null
                override fun writeAtomic(conversationId: Uuid, bytes: ByteArray) {}
                override fun delete(conversationId: Uuid) {}
            }
            var saves = 0
            var saveFailures = 0
            var genFailures = 0
            val io = me.rerere.rikkahub.service.HumanContinuationContextStore(
                base, base, Uuid.random(), kotlinx.coroutines.sync.Mutex(),
                me.rerere.rikkahub.data.ai.checkpoint.HumanContinuationJournal(bytes),
                read = { base },
                proveBaseline = { _, _ -> false },
                commit = { _, _ -> error("expected live save") },
                canWrite = { true },
                project = { it },
                latest = { shared.value },
                onStored = {},
                onRebased = { _, _ -> },
                retireOldJournal = {},
                saveLatest = { snapshot ->
                    if (++saves == 1) gate.await()
                    snapshot
                },
            )
            val lane = me.rerere.rikkahub.service.HumanContinuationLane(
                baseline = base,
                scope = backgroundScope,
                persist = { io.save(it) },
                onFailure = { error("onFailure fallback must not be called when split callbacks are wired") },
                onSaveFailure = { saveFailures++ },
                onGenerationFailure = { turnSnapshot, turnInput, failure ->
                    genFailures++
                    recordHumanContinuationGenerationFailureIfEligible(store, turnSnapshot, turnInput, failure)
                },
                contextStore = io,
                sharedState = shared,
            )
            val reservation = lane.reserveSentinel(sentinel, true, true)!!
            lane.sendSentinel(reservation, trigger, true) { s, _, p ->
                p(s.copy(messageNodes = s.messageNodes + UIMessage.assistant("event answer").toMessageNode()))
            }!!
            runCurrent()
            assertEquals(1, saves)
            if (mode == "fail_before_human") {
                gate.completeExceptionally(IllegalStateException("late disk error before human"))
                runCurrent()
            }
            lane.send(human) { s, _, p ->
                p(s.copy(messageNodes = s.messageNodes + UIMessage.assistant("human answer").toMessageNode()))
            }
            runCurrent()
            if (mode == "normal") gate.complete(Unit)
            if (mode == "fail_after_human") gate.completeExceptionally(IllegalStateException("late disk error after human"))
            runCurrent()

            val currentReceipt = store.peek(base.assistantId, base.id)!!
            assertEquals("Mode $mode must preserve original human 429 receipt", oldReceipt.id, currentReceipt.id)
            assertEquals("model_rate_limited", currentReceipt.code)
            assertEquals(0, genFailures)
            assertEquals(if (mode == "normal") 0 else 1, saveFailures)
        }

        // Genuine human generation failure DOES record via onGenerationFailure, while sentinel generation failure does NOT.
        val base = me.rerere.rikkahub.data.model.Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        val store = PreviousTurnErrorReceiptStore(clock = { 2000L })
        val oldReceipt = store.recordFailure(base.assistantId, base.id, HttpException("rate_limit", httpStatus = 429))!!
        val sentinel = me.rerere.rikkahub.data.orbis.OrbisInboxEvent(
            eventId = "ev-fail",
            source = "native_sentinel.test",
            text = "timer",
            wake = true,
            assistantId = base.assistantId.toString(),
            conversationId = base.id.toString(),
            receivedAt = 100L,
            independentDelivery = true,
        )
        val trigger = UIMessage.user(sentinel.text).copy(
            id = Uuid.parse(sentinel.id),
            orbisEvent = me.rerere.ai.ui.OrbisEventMetadata(sentinel.id, sentinel.source, sentinel.eventId, sentinel.receivedAt),
        )
        val lane = me.rerere.rikkahub.service.HumanContinuationLane(
            baseline = base,
            scope = backgroundScope,
            persist = { true },
            onFailure = {},
            onSaveFailure = {},
            onGenerationFailure = { turnSnapshot, turnInput, failure ->
                recordHumanContinuationGenerationFailureIfEligible(store, turnSnapshot, turnInput, failure)
            },
        )
        val res = lane.reserveSentinel(sentinel, true, true)!!
        lane.sendSentinel(res, trigger, true) { _, _, _ -> throw java.net.SocketTimeoutException("sentinel timeout") }!!
        runCurrent()
        assertEquals("Sentinel generation failure must not overwrite human receipt", oldReceipt.id, store.peek(base.assistantId, base.id)!!.id)

        val human = UIMessage.user("real question")
        lane.send(human) { _, _, _ -> throw java.net.SocketTimeoutException("human timeout") }
        runCurrent()
        assertEquals("model_network_failed", store.peek(base.assistantId, base.id)!!.code)
    }
}
