package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class McpElicitationBrokerTest {
    @Test fun `accept is explicit and preserves a false boolean without applying defaults`() = runTest {
        val fixture = Fixture(this)
        val result = question(fixture, params = form(default = true))
        runCurrent()
        val prompt = fixture.broker.pending.value.single()
        assertEquals(fixture.owner.assistantId, prompt.assistantId)
        assertEquals(fixture.owner.conversationId, prompt.conversationId)
        assertEquals("synthetic_tool", prompt.toolName)
        assertEquals(90_000L, prompt.expiresAtEpochMillis - fixture.epochOffset)
        assertFalse(result.isCompleted)
        assertFalse(fixture.respond(prompt, ElicitResult.Action.Accept))
        assertFalse(fixture.respond(prompt, ElicitResult.Action.Accept, JsonObject(emptyMap())))
        assertEquals(1, fixture.broker.pending.value.size)

        assertTrue(fixture.respond(prompt, ElicitResult.Action.Accept, approved(false)))
        assertFalse(fixture.respond(prompt, ElicitResult.Action.Accept, approved(true)))
        assertEquals(ElicitResult(ElicitResult.Action.Accept, approved(false)), result.await())
        assertTrue(fixture.broker.pending.value.isEmpty())
    }

    @Test fun `decline and cancel have distinct actions and no content`() = runTest {
        val fixture = Fixture(this)
        for (action in listOf(ElicitResult.Action.Decline, ElicitResult.Action.Cancel)) {
            val result = question(fixture)
            runCurrent()
            val prompt = fixture.broker.pending.value.single()
            assertFalse(fixture.respond(prompt, action, approved(true)))
            assertTrue(fixture.respond(prompt, action))
            assertEquals(ElicitResult(action), result.await())
            assertTrue(fixture.broker.pending.value.isEmpty())
        }
    }

    @Test fun `another assistant or conversation cannot claim the prompt`() = runTest {
        val fixture = Fixture(this)
        val result = question(fixture)
        runCurrent()
        val prompt = fixture.broker.pending.value.single()
        assertFalse(fixture.broker.respond(prompt.id, "other-ai", prompt.conversationId, ElicitResult.Action.Accept, approved(true)))
        assertFalse(fixture.broker.respond(prompt.id, prompt.assistantId, "other-chat", ElicitResult.Action.Accept, approved(true)))
        assertFalse(fixture.broker.respond("unknown", prompt.assistantId, prompt.conversationId, ElicitResult.Action.Cancel))
        assertEquals(1, fixture.broker.pending.value.size)
        assertTrue(fixture.respond(prompt, ElicitResult.Action.Accept, approved(true)))
        assertEquals(ElicitResult.Action.Accept, result.await().action)
    }

    @Test fun `unknown fields and wrong field types do not consume the prompt`() = runTest {
        val fixture = Fixture(this)
        val result = question(fixture)
        runCurrent()
        val prompt = fixture.broker.pending.value.single()
        assertFalse(fixture.respond(prompt, ElicitResult.Action.Accept, buildJsonObject { put("approved", "true") }))
        assertFalse(fixture.respond(prompt, ElicitResult.Action.Accept, buildJsonObject {
            put("approved", true)
            put("extra", "not requested")
        }))
        assertTrue(fixture.respond(prompt, ElicitResult.Action.Accept, approved(true)))
        assertEquals(approved(true), result.await().content)
    }

    @Test fun `unsolicited and ownerless requests fail without displaying a prompt`() = runTest {
        val fixture = Fixture(this)
        assertRpc(RPCError.ErrorCode.INVALID_REQUEST) {
            fixture.broker.elicit(fixture.connection, "outside-call", form())
        }
        fixture.call(owner = null) {
            assertRpc(RPCError.ErrorCode.INVALID_REQUEST) {
                fixture.broker.elicit(fixture.connection, "ownerless", form())
            }
        }
        assertTrue(fixture.broker.pending.value.isEmpty())
    }

    @Test fun `invalidated owner is rejected before any prompt is shown`() = runTest {
        val fixture = Fixture(this)
        fixture.call(owner = fixture.owner.copy(stillValid = { false })) {
            assertRpc(RPCError.ErrorCode.INVALID_REQUEST) {
                fixture.broker.elicit(fixture.connection, "deleted", form())
            }
        }
        assertTrue(fixture.broker.pending.value.isEmpty())
    }

    @Test fun `owner transfer between display and reply never returns accepted content`() = runTest {
        val fixture = Fixture(this)
        var valid = true
        val result = question(fixture, owner = fixture.owner.copy(stillValid = { valid }))
        runCurrent()
        val prompt = fixture.broker.pending.value.single()
        valid = false
        // The synchronous UI claim is provisional until the bound owner has been rechecked.
        assertTrue(fixture.respond(prompt, ElicitResult.Action.Accept, approved(true)))
        assertEquals(ElicitResult(ElicitResult.Action.Cancel), result.await())
        assertTrue(fixture.broker.pending.value.isEmpty())
    }

    @Test fun `call ending while owner check is suspended cannot create a stale prompt`() = runTest {
        val fixture = Fixture(this)
        val finish = CompletableDeferred<Unit>()
        val ownerCheck = CompletableDeferred<Boolean>()
        val call = launch { fixture.call(owner = fixture.owner.copy(stillValid = { ownerCheck.await() })) { finish.await() } }
        runCurrent()
        val response = async { fixture.broker.elicit(fixture.connection, "late-owner", form()) }
        runCurrent()
        finish.complete(Unit)
        call.join()
        ownerCheck.complete(true)
        assertEquals(ElicitResult.Action.Cancel, response.await().action)
        assertTrue(fixture.broker.pending.value.isEmpty())
    }

    @Test fun `two connection identities remain isolated even when their equals methods match`() = runTest {
        val fixture = Fixture(this)
        val connectionA = EqualConnection()
        val connectionB = EqualConnection()
        val ownerB = McpElicitationOwner("assistant-b", "conversation-b")
        val responseA = question(fixture, connectionA)
        val responseB = question(fixture, connectionB, ownerB)
        runCurrent()
        assertEquals(2, fixture.broker.pending.value.size)
        val promptA = fixture.broker.pending.value.single { it.assistantId == fixture.owner.assistantId }
        val promptB = fixture.broker.pending.value.single { it.assistantId == ownerB.assistantId }
        fixture.broker.disconnect(connectionA)
        assertEquals(ElicitResult.Action.Cancel, responseA.await().action)
        assertEquals(listOf(promptB), fixture.broker.pending.value)
        assertFalse(fixture.respond(promptA, ElicitResult.Action.Accept, approved(true)))
        assertTrue(fixture.respond(promptB, ElicitResult.Action.Decline))
        assertEquals(ElicitResult.Action.Decline, responseB.await().action)
    }

    @Test fun `overlapping calls on one connection are rejected without replacing the original scope`() = runTest {
        val fixture = Fixture(this)
        val finish = CompletableDeferred<Unit>()
        val original = launch { fixture.call { finish.await() } }
        runCurrent()
        val error = runCatching { fixture.call { Unit } }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        val response = async { fixture.broker.elicit(fixture.connection, "original", form()) }
        runCurrent()
        assertTrue(fixture.respond(fixture.broker.pending.value.single(), ElicitResult.Action.Decline))
        assertEquals(ElicitResult.Action.Decline, response.await().action)
        finish.complete(Unit)
        original.join()
    }

    @Test fun `call cancellation revokes its card and a later call accepts no old reply`() = runTest {
        val fixture = Fixture(this)
        val finish = CompletableDeferred<Unit>()
        val original = launch { fixture.call { finish.await() } }
        runCurrent()
        val response = async { fixture.broker.elicit(fixture.connection, "original", form()) }
        runCurrent()
        val oldPrompt = fixture.broker.pending.value.single()
        original.cancelAndJoin()
        assertEquals(ElicitResult.Action.Cancel, response.await().action)
        assertTrue(fixture.broker.pending.value.isEmpty())

        val later = question(fixture)
        runCurrent()
        val newPrompt = fixture.broker.pending.value.single()
        assertNotEquals(oldPrompt.id, newPrompt.id)
        assertFalse(fixture.respond(oldPrompt, ElicitResult.Action.Accept, approved(true)))
        assertTrue(fixture.respond(newPrompt, ElicitResult.Action.Cancel))
        assertEquals(ElicitResult.Action.Cancel, later.await().action)
    }

    @Test fun `server cancellation removes only its request and permits another question`() = runTest {
        val fixture = Fixture(this)
        val finish = CompletableDeferred<Unit>()
        val call = launch { fixture.call { finish.await() } }
        runCurrent()
        val first = async { fixture.broker.elicit(fixture.connection, "request", form()) }
        runCurrent()
        val oldPrompt = fixture.broker.pending.value.single()
        first.cancelAndJoin()
        assertTrue(fixture.broker.pending.value.isEmpty())
        assertFalse(fixture.respond(oldPrompt, ElicitResult.Action.Accept, approved(true)))

        val next = async { fixture.broker.elicit(fixture.connection, "request", form()) }
        runCurrent()
        assertTrue(fixture.respond(fixture.broker.pending.value.single(), ElicitResult.Action.Decline))
        assertEquals(ElicitResult.Action.Decline, next.await().action)
        finish.complete(Unit)
        call.join()
    }

    @Test fun `old call cleanup does not remove a replacement connection scope`() = runTest {
        val fixture = Fixture(this)
        val finishOld = CompletableDeferred<Unit>()
        val oldCall = launch { fixture.call { finishOld.await() } }
        runCurrent()
        fixture.broker.disconnect(fixture.connection)
        val replacement = question(fixture, owner = McpElicitationOwner("new-ai", "new-chat"))
        runCurrent()
        finishOld.complete(Unit)
        oldCall.join()
        val prompt = fixture.broker.pending.value.single()
        assertEquals("new-ai", prompt.assistantId)
        assertTrue(fixture.respond(prompt, ElicitResult.Action.Accept, approved(true)))
        assertEquals(ElicitResult.Action.Accept, replacement.await().action)
    }

    @Test fun `form wait expires at ninety seconds even if the wall clock moves backwards`() = runTest {
        val fixture = Fixture(this)
        val result = question(fixture)
        runCurrent()
        val prompt = fixture.broker.pending.value.single()
        fixture.epochOffset -= 3_600_000
        advanceTimeBy(89_999)
        runCurrent()
        assertFalse(result.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(ElicitResult.Action.Cancel, result.await().action)
        assertTrue(fixture.broker.pending.value.isEmpty())
        assertFalse(fixture.respond(prompt, ElicitResult.Action.Accept, approved(true)))
    }

    @Test fun `late question uses the remaining original one hundred twenty second call budget`() = runTest {
        val fixture = Fixture(this)
        val result = async {
            fixture.call {
                delay(100_000)
                fixture.broker.elicit(fixture.connection, "late", form())
            }
        }
        runCurrent()
        advanceTimeBy(100_000)
        runCurrent()
        val prompt = fixture.broker.pending.value.single()
        assertEquals(fixture.epochOffset + 120_000, prompt.expiresAtEpochMillis)
        advanceTimeBy(19_999)
        runCurrent()
        assertFalse(result.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(ElicitResult.Action.Cancel, result.await().action)
    }

    @Test fun `ordinary ownerless tool calls are not limited by the form timeout`() = runTest {
        val fixture = Fixture(this)
        assertEquals("ordinary result", fixture.call(owner = null) { delay(100_000); "ordinary result" })
        assertTrue(fixture.broker.pending.value.isEmpty())
    }

    @Test fun `duplicate request ids and per call capacity cannot create extra cards`() = runTest {
        val fixture = Fixture(this, maxPerCall = 1)
        val finish = CompletableDeferred<Unit>()
        val call = launch { fixture.call { finish.await() } }
        runCurrent()
        val first = async { fixture.broker.elicit(fixture.connection, "same-id", form()) }
        runCurrent()
        assertRpc(RPCError.ErrorCode.INVALID_PARAMS) { fixture.broker.elicit(fixture.connection, "same-id", form()) }
        assertRpc(RPCError.ErrorCode.INVALID_PARAMS) { fixture.broker.elicit(fixture.connection, "other-id", form()) }
        assertEquals(1, fixture.broker.pending.value.size)
        assertTrue(fixture.respond(fixture.broker.pending.value.single(), ElicitResult.Action.Cancel))
        first.await()
        finish.complete(Unit)
        call.join()
    }

    @Test fun `global capacity preserves existing requests on other connections`() = runTest {
        val fixture = Fixture(this, maxTotal = 1)
        val first = question(fixture)
        runCurrent()
        val otherConnection = Any()
        fixture.call(connection = otherConnection) {
            assertRpc(RPCError.ErrorCode.INVALID_PARAMS) { fixture.broker.elicit(otherConnection, "other", form()) }
        }
        assertEquals(1, fixture.broker.pending.value.size)
        assertTrue(fixture.respond(fixture.broker.pending.value.single(), ElicitResult.Action.Cancel))
        assertEquals(ElicitResult.Action.Cancel, first.await().action)
    }

    @Test fun `unsupported raw modes tasks and schema constraints fail explicitly`() = runTest {
        val fixture = Fixture(this)
        fixture.call {
            for (params in listOf(
                Json.parseToJsonElement("""{"mode":"url","message":"Open","url":"https://synthetic.invalid/"}""") as JsonObject,
                JsonObject(form() + ("task" to JsonObject(emptyMap()))),
                Json.parseToJsonElement("""{"message":false,"requestedSchema":{"type":"object","properties":{}}}""") as JsonObject,
                Json.parseToJsonElement("""{"message":"nested","requestedSchema":{"type":"object","properties":{"nested":{"type":"object"}}}}""") as JsonObject,
                JsonObject(form() + ("requestedSchema" to JsonObject((form()["requestedSchema"] as JsonObject) + ("unknownConstraint" to JsonPrimitive(true))))),
            )) {
                assertRpc(RPCError.ErrorCode.INVALID_PARAMS) { fixture.broker.elicit(fixture.connection, "invalid", params) }
            }
        }
        assertTrue(fixture.broker.pending.value.isEmpty())
    }

    @Test fun `owner verification failures never expose accepted content or leak the card`() = runTest {
        val fixture = Fixture(this)
        var checks = 0
        val owner = fixture.owner.copy(stillValid = {
            checks++
            if (checks == 2) error("private storage detail")
            true
        })
        val response = async {
            runCatching { fixture.call(owner = owner) { fixture.broker.elicit(fixture.connection, "owner-failure", form()) } }
        }
        runCurrent()
        assertTrue(fixture.respond(fixture.broker.pending.value.single(), ElicitResult.Action.Accept, approved(true)))
        val error = response.await().exceptionOrNull() as McpException
        assertEquals(RPCError.ErrorCode.INTERNAL_ERROR, error.code)
        assertFalse(error.message.orEmpty().contains("private storage detail"))
        assertTrue(fixture.broker.pending.value.isEmpty())
    }

    private class Fixture(scope: TestScope, maxPerCall: Int = 8, maxTotal: Int = 32) {
        var epochOffset = 1_800_000_000_000L
        val broker = McpElicitationBroker(
            epochMillis = { epochOffset + scope.testScheduler.currentTime },
            monotonicMillis = { scope.testScheduler.currentTime },
            maxPendingPerCall = maxPerCall,
            maxPendingTotal = maxTotal,
        )
        val connection = Any()
        val owner = McpElicitationOwner("assistant-a", "conversation-a")
        private val serverId = Uuid.parse("00000000-0000-4000-8000-000000000001")

        suspend fun <T> call(
            connection: Any = this.connection,
            owner: McpElicitationOwner? = this.owner,
            block: suspend () -> T,
        ): T = broker.withCall(connection, serverId, "Synthetic MCP", "synthetic_tool", owner, block)

        fun respond(prompt: McpElicitationPrompt, action: ElicitResult.Action, content: JsonObject? = null) =
            broker.respond(prompt.id, prompt.assistantId, prompt.conversationId, action, content)
    }

    private fun TestScope.question(
        fixture: Fixture,
        connection: Any = fixture.connection,
        owner: McpElicitationOwner = fixture.owner,
        params: JsonObject = form(),
    ): Deferred<ElicitResult> = async {
        fixture.call(connection, owner) { fixture.broker.elicit(connection, "request", params) }
    }

    private suspend fun assertRpc(code: Int, block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected MCP error $code, got $failure", failure is McpException)
        assertEquals(code, (failure as McpException).code)
    }

    private class EqualConnection {
        override fun equals(other: Any?) = other is EqualConnection
        override fun hashCode() = 0
    }

    companion object {
        private fun approved(value: Boolean) = buildJsonObject { put("approved", value) }

        private fun form(default: Boolean? = null): JsonObject = Json.parseToJsonElement(
            """{"message":"Synthetic confirmation; no command executes","requestedSchema":{"type":"object","properties":{"approved":{"type":"boolean"${default?.let { ",\"default\":$it" }.orEmpty()}}},"required":["approved"]}}""",
        ) as JsonObject
    }
}
