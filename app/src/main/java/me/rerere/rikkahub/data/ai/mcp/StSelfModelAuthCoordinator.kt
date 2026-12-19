package me.rerere.rikkahub.data.ai.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.uuid.Uuid

data class StSelfModelLeaseKey(
    val assistantId: Uuid,
    val serverId: Uuid,
)

data class StSelfModelAuthPrompt(
    val id: String,
    val assistantId: Uuid,
    val assistantName: String,
    val conversationId: String,
    val serverId: Uuid,
    val serverName: String,
    val serverDisplayTitle: String,
    val endpointLabel: String,
    val mode: StSelfModelDirectMode,
    val reason: String?,
    val expiresAtEpochMillis: Long,
)

sealed interface StSelfModelAuthOutcome {
    data class Authorized(val lease: StSelfModelDirectLease) : StSelfModelAuthOutcome
    data object Cancelled : StSelfModelAuthOutcome
    data object Expired : StSelfModelAuthOutcome
    data object OwnerChanged : StSelfModelAuthOutcome
}

/**
 * Coordinates in-memory Module 1 direct write-context leases and chat-originated native password prompts.
 *
 * Isolation rules:
 * - Leases are strictly scoped by `(assistantId, serverId)` so switching assistants or binding multiple ST
 *   instances can never mix contexts.
 * - Chat prompts are strictly scoped by `(assistantId, conversationId)` and expire automatically if unanswered
 *   or if the originating assistant/conversation/MCP binding becomes invalid.
 * - Zero secrets (passwords, MCP tokens, `grant_ref`) are stored here or written to disk.
 */
class StSelfModelAuthCoordinator(
    private val epochMillis: () -> Long = System::currentTimeMillis,
    private val promptTimeoutMillis: Long = 180_000L,
    private val maxPendingPrompts: Int = 16,
) {
    private class PendingEntry(
        val prompt: StSelfModelAuthPrompt,
        val stillValid: suspend () -> Boolean,
        val result: CompletableDeferred<StSelfModelAuthOutcome> = CompletableDeferred(),
    )

    private val lock = Any()
    private val leaseMap = linkedMapOf<StSelfModelLeaseKey, StSelfModelDirectLease>()
    private val pendingEntries = linkedMapOf<String, PendingEntry>()

    private val mutableLeases = MutableStateFlow<Map<StSelfModelLeaseKey, StSelfModelDirectLease>>(emptyMap())
    val leases: StateFlow<Map<StSelfModelLeaseKey, StSelfModelDirectLease>> = mutableLeases.asStateFlow()

    private val mutablePending = MutableStateFlow<List<StSelfModelAuthPrompt>>(emptyList())
    val pending: StateFlow<List<StSelfModelAuthPrompt>> = mutablePending.asStateFlow()

    fun activeLease(assistantId: Uuid, serverId: Uuid): StSelfModelDirectLease? {
        val now = epochMillis()
        synchronized(lock) {
            pruneExpiredLeasesLocked(now)
            return leaseMap[StSelfModelLeaseKey(assistantId, serverId)]
        }
    }

    fun recordLease(lease: StSelfModelDirectLease) {
        val now = epochMillis()
        synchronized(lock) {
            pruneExpiredLeasesLocked(now)
            if (!lease.isExpired(now)) {
                leaseMap[StSelfModelLeaseKey(lease.assistantId, lease.serverId)] = lease
            }
            publishLeasesLocked()
        }
    }

    fun clearLease(assistantId: Uuid, serverId: Uuid) {
        synchronized(lock) {
            if (leaseMap.remove(StSelfModelLeaseKey(assistantId, serverId)) != null) {
                publishLeasesLocked()
            }
        }
    }

    fun clearForServer(serverId: Uuid) {
        val affected = mutableListOf<PendingEntry>()
        synchronized(lock) {
            val removedLease = leaseMap.keys.removeAll { it.serverId == serverId }
            if (removedLease) publishLeasesLocked()
            val toRemove = pendingEntries.values.filter { it.prompt.serverId == serverId }
            toRemove.forEach {
                pendingEntries.remove(it.prompt.id)
                affected += it
            }
            if (toRemove.isNotEmpty()) publishPendingLocked()
        }
        affected.forEach { it.result.complete(StSelfModelAuthOutcome.OwnerChanged) }
    }

    fun clearForAssistant(assistantId: Uuid) {
        val affected = mutableListOf<PendingEntry>()
        synchronized(lock) {
            val removedLease = leaseMap.keys.removeAll { it.assistantId == assistantId }
            if (removedLease) publishLeasesLocked()
            val toRemove = pendingEntries.values.filter { it.prompt.assistantId == assistantId }
            toRemove.forEach {
                pendingEntries.remove(it.prompt.id)
                affected += it
            }
            if (toRemove.isNotEmpty()) publishPendingLocked()
        }
        affected.forEach { it.result.complete(StSelfModelAuthOutcome.OwnerChanged) }
    }

    fun pruneUnavailableServers(enabledServerIds: Set<Uuid>) {
        val affected = mutableListOf<PendingEntry>()
        synchronized(lock) {
            val removedLease = leaseMap.keys.removeAll { it.serverId !in enabledServerIds }
            if (removedLease) publishLeasesLocked()
            val toRemove = pendingEntries.values.filter { it.prompt.serverId !in enabledServerIds }
            toRemove.forEach {
                pendingEntries.remove(it.prompt.id)
                affected += it
            }
            if (toRemove.isNotEmpty()) publishPendingLocked()
        }
        affected.forEach { it.result.complete(StSelfModelAuthOutcome.OwnerChanged) }
    }

    suspend fun requestHumanAuthorization(
        assistantId: Uuid,
        assistantName: String,
        conversationId: String,
        serverId: Uuid,
        serverName: String,
        serverDisplayTitle: String,
        endpointLabel: String,
        mode: StSelfModelDirectMode,
        reason: String?,
        stillValid: suspend () -> Boolean,
    ): StSelfModelAuthOutcome {
        currentCoroutineContext().ensureActive()
        if (!safeStillValid(stillValid)) return StSelfModelAuthOutcome.OwnerChanged

        val now = epochMillis()
        val prompt = StSelfModelAuthPrompt(
            id = UUID.randomUUID().toString(),
            assistantId = assistantId,
            assistantName = assistantName.ifBlank { "当前助手" },
            conversationId = conversationId,
            serverId = serverId,
            serverName = serverName,
            serverDisplayTitle = serverDisplayTitle.ifBlank { serverName },
            endpointLabel = endpointLabel,
            mode = mode,
            reason = reason?.trim()?.takeIf { it.isNotEmpty() }?.take(200),
            expiresAtEpochMillis = now + promptTimeoutMillis,
        )
        val entry = PendingEntry(prompt, stillValid)
        val evicted = mutableListOf<PendingEntry>()
        synchronized(lock) {
            pruneExpiredPromptsLocked(now, evicted)
            if (pendingEntries.size >= maxPendingPrompts) {
                return StSelfModelAuthOutcome.Expired
            }
            pendingEntries[prompt.id] = entry
            publishPendingLocked()
        }
        evicted.forEach { it.result.complete(StSelfModelAuthOutcome.Expired) }

        return try {
            val outcome = withTimeoutOrNull(promptTimeoutMillis) {
                entry.result.await()
            } ?: StSelfModelAuthOutcome.Expired
            if (outcome is StSelfModelAuthOutcome.Authorized && !safeStillValid(stillValid)) {
                clearLease(assistantId, serverId)
                StSelfModelAuthOutcome.OwnerChanged
            } else {
                outcome
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            synchronized(lock) {
                if (pendingEntries.remove(prompt.id) != null) {
                    publishPendingLocked()
                }
            }
        }
    }

    suspend fun completeAuthorized(
        promptId: String,
        assistantId: Uuid,
        conversationId: String,
        lease: StSelfModelDirectLease,
    ): Boolean {
        val entry = synchronized(lock) {
            val found = pendingEntries[promptId] ?: return false
            if (found.prompt.assistantId != assistantId ||
                found.prompt.conversationId != conversationId ||
                found.prompt.serverId != lease.serverId ||
                lease.assistantId != assistantId
            ) {
                return false
            }
            if (epochMillis() >= found.prompt.expiresAtEpochMillis) {
                pendingEntries.remove(promptId)
                publishPendingLocked()
                found.result.complete(StSelfModelAuthOutcome.Expired)
                return false
            }
            found
        }
        if (!safeStillValid(entry.stillValid)) {
            synchronized(lock) {
                pendingEntries.remove(promptId)
                publishPendingLocked()
            }
            clearLease(assistantId, lease.serverId)
            entry.result.complete(StSelfModelAuthOutcome.OwnerChanged)
            return false
        }
        recordLease(lease)
        synchronized(lock) {
            pendingEntries.remove(promptId)
            publishPendingLocked()
        }
        return entry.result.complete(StSelfModelAuthOutcome.Authorized(lease))
    }

    fun cancelPrompt(
        promptId: String,
        assistantId: Uuid,
        conversationId: String,
    ): Boolean {
        val entry = synchronized(lock) {
            val found = pendingEntries[promptId] ?: return false
            if (found.prompt.assistantId != assistantId || found.prompt.conversationId != conversationId) {
                return false
            }
            pendingEntries.remove(promptId)
            publishPendingLocked()
            found
        }
        return entry.result.complete(StSelfModelAuthOutcome.Cancelled)
    }

    private fun pruneExpiredLeasesLocked(now: Long) {
        val removed = leaseMap.entries.removeAll { it.value.isExpired(now) }
        if (removed) publishLeasesLocked()
    }

    private fun pruneExpiredPromptsLocked(now: Long, out: MutableList<PendingEntry>) {
        val expired = pendingEntries.values.filter { now >= it.prompt.expiresAtEpochMillis }
        expired.forEach {
            pendingEntries.remove(it.prompt.id)
            out += it
        }
        if (expired.isNotEmpty()) publishPendingLocked()
    }

    private fun publishLeasesLocked() {
        mutableLeases.value = leaseMap.toMap()
    }

    private fun publishPendingLocked() {
        mutablePending.value = pendingEntries.values.map { it.prompt }
    }

    private suspend fun safeStillValid(check: suspend () -> Boolean): Boolean = try {
        check()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}
