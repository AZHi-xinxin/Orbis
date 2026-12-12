package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.IdentityHashMap
import java.util.UUID
import kotlin.uuid.Uuid

data class McpElicitationOwner(
    val assistantId: String,
    val conversationId: String,
    val stillValid: suspend () -> Boolean = { true },
)

data class McpElicitationPrompt(
    val id: String,
    val serverId: Uuid,
    val serverName: String,
    val toolName: String,
    val assistantId: String,
    val conversationId: String,
    val message: String,
    val form: McpElicitationForm,
    val expiresAtEpochMillis: Long,
)

/** Pending human input belongs to an in-flight tool call, never to the currently visible chat. */
class McpElicitationBroker(
    private val epochMillis: () -> Long = System::currentTimeMillis,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val callTimeoutMillis: Long = 120_000,
    private val formTimeoutMillis: Long = 90_000,
    private val maxPendingPerCall: Int = 8,
    private val maxPendingTotal: Int = 32,
) {
    private class Call(
        val serverId: Uuid,
        val serverName: String,
        val toolName: String,
        val owner: McpElicitationOwner?,
        val job: Job,
        val startedAt: Long,
    ) {
        val requestIds = mutableSetOf<String>()
    }

    private class Request(
        val call: Call,
        val requestId: String,
        val prompt: McpElicitationPrompt,
        val deadline: Long,
        val answer: CompletableDeferred<ElicitResult> = CompletableDeferred(),
    )

    private val lock = Any()
    private val calls = IdentityHashMap<Any, Call>()
    private val requests = linkedMapOf<String, Request>()
    private val mutablePending = MutableStateFlow<List<McpElicitationPrompt>>(emptyList())
    val pending: StateFlow<List<McpElicitationPrompt>> = mutablePending.asStateFlow()

    init {
        require(callTimeoutMillis > 0 && formTimeoutMillis > 0)
        require(maxPendingPerCall > 0 && maxPendingTotal > 0)
    }

    /** The caller serializes tools on this connection; unrelated connections remain independent. */
    suspend fun <T> withCall(
        connection: Any,
        serverId: Uuid,
        serverName: String,
        toolName: String,
        owner: McpElicitationOwner?,
        block: suspend () -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        val call = Call(serverId, serverName, toolName, owner, currentCoroutineContext().job, monotonicMillis())
        synchronized(lock) {
            check(!calls.containsKey(connection)) { "MCP calls on one connection must be serialized" }
            calls[connection] = call
        }
        return try {
            block()
        } finally {
            synchronized(lock) { finishCallLocked(connection, call) }
        }
    }

    /** Raw params retain schema constraints that the SDK's typed decoder may otherwise discard. */
    suspend fun elicit(connection: Any, requestId: String, params: JsonObject): ElicitResult {
        currentCoroutineContext().ensureActive()
        val mode = params["mode"]
        if (mode != null && (mode !is JsonPrimitive || !mode.isString || mode.content != "form")) {
            invalidParams("Only form elicitation is supported")
        }
        if (params.containsKey("task")) invalidParams("Task-based elicitation is not supported")
        val message = (params["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: invalidParams("Elicitation message must be a string")
        if (message.length > 16_384) invalidParams("Elicitation message is too long")
        val schema = params["requestedSchema"] as? JsonObject
            ?: invalidParams("Elicitation requestedSchema must be an object")
        val form = try {
            parseMcpElicitationForm(schema)
        } catch (error: IllegalArgumentException) {
            invalidParams(error.message ?: "Unsupported elicitation form")
        }
        val call = synchronized(lock) {
            calls[connection]?.takeIf { callIsActiveLocked(connection, it) }
                ?: throw McpException(RPCError.ErrorCode.INVALID_REQUEST, "No active tool call for elicitation")
        }
        val owner = call.owner
            ?: throw McpException(RPCError.ErrorCode.INVALID_REQUEST, "Elicitation requires a conversation owner")
        val ownerCheckMillis = synchronized(lock) { remainingCallMillis(call, monotonicMillis()) }
        val ownerValid = withTimeoutOrNull(ownerCheckMillis.coerceAtLeast(0)) { ownerIsValid(owner) }
            ?: return cancelled()
        if (!ownerValid) {
            throw McpException(RPCError.ErrorCode.INVALID_REQUEST, "Elicitation conversation is no longer available")
        }

        val request = synchronized(lock) {
            if (!callIsActiveLocked(connection, call)) return cancelled()
            if (requestId in call.requestIds) invalidParams("Duplicate active elicitation request ID")
            if (call.requestIds.size >= maxPendingPerCall || requests.size >= maxPendingTotal) {
                invalidParams("Too many pending elicitation requests")
            }
            val now = monotonicMillis()
            val waitMillis = minOf(formTimeoutMillis, remainingCallMillis(call, now))
            if (waitMillis <= 0) return cancelled()
            Request(
                call = call,
                requestId = requestId,
                prompt = McpElicitationPrompt(
                    id = UUID.randomUUID().toString(),
                    serverId = call.serverId,
                    serverName = call.serverName,
                    toolName = call.toolName,
                    assistantId = owner.assistantId,
                    conversationId = owner.conversationId,
                    message = message,
                    form = form,
                    expiresAtEpochMillis = epochMillis() + waitMillis,
                ),
                deadline = now + waitMillis,
            ).also {
                call.requestIds += requestId
                requests[it.prompt.id] = it
                publishLocked()
            }
        }
        return try {
            val remaining = synchronized(lock) { request.deadline - monotonicMillis() }
            val answer = if (remaining > 0) {
                withTimeoutOrNull(remaining) { request.answer.await() } ?: cancelled()
            } else {
                cancelled()
            }
            val checkMillis = synchronized(lock) { request.deadline - monotonicMillis() }
            if (withTimeoutOrNull(checkMillis.coerceAtLeast(0)) { ownerIsValid(owner) } != true) return cancelled()
            synchronized(lock) {
                if (callIsActiveLocked(connection, call) && monotonicMillis() < request.deadline) {
                    answer
                } else {
                    cancelled()
                }
            }
        } finally {
            synchronized(lock) { removeRequestLocked(request) }
        }
    }

    /** Claims a visible prompt once; invalid content leaves it available for correction. */
    fun respond(
        id: String,
        assistantId: String,
        conversationId: String,
        action: ElicitResult.Action,
        content: JsonObject? = null,
    ): Boolean = synchronized(lock) {
        val request = requests[id] ?: return false
        val prompt = request.prompt
        if (prompt.assistantId != assistantId || prompt.conversationId != conversationId) return false
        if (request.answer.isCompleted) return false
        if (!request.call.job.isActive || monotonicMillis() >= request.deadline) {
            removeRequestLocked(request)
            return false
        }
        if (action == ElicitResult.Action.Accept) {
            if (content == null || validateMcpElicitationForm(prompt.form, content).isNotEmpty()) return false
        } else if (content != null) {
            return false
        }
        val claimed = request.answer.complete(ElicitResult(action, content))
        publishLocked()
        claimed
    }

    fun disconnect(connection: Any) {
        synchronized(lock) { calls[connection]?.let { finishCallLocked(connection, it) } }
    }

    private fun callIsActiveLocked(connection: Any, call: Call): Boolean =
        calls[connection] === call && call.job.isActive && remainingCallMillis(call, monotonicMillis()) > 0

    private fun remainingCallMillis(call: Call, now: Long): Long =
        callTimeoutMillis - (now - call.startedAt).coerceAtLeast(0)

    private fun finishCallLocked(connection: Any, call: Call) {
        if (calls[connection] === call) calls.remove(connection)
        requests.values.filter { it.call === call }.forEach(::removeRequestLocked)
    }

    private fun removeRequestLocked(request: Request) {
        if (requests[request.prompt.id] !== request) return
        requests.remove(request.prompt.id)
        request.call.requestIds.remove(request.requestId)
        request.answer.complete(cancelled())
        publishLocked()
    }

    private fun publishLocked() {
        mutablePending.value = requests.values.filterNot { it.answer.isCompleted }.map { it.prompt }
    }

    private fun cancelled() = ElicitResult(ElicitResult.Action.Cancel)

    private suspend fun ownerIsValid(owner: McpElicitationOwner): Boolean = try {
        owner.stillValid()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        throw McpException(
            RPCError.ErrorCode.INTERNAL_ERROR,
            "Unable to verify the conversation for elicitation",
            cause = error,
        )
    }

    private fun invalidParams(message: String): Nothing = throw McpException(RPCError.ErrorCode.INVALID_PARAMS, message)
}
