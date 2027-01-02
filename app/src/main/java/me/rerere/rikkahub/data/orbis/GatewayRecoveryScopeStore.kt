package me.rerere.rikkahub.data.orbis

import java.util.UUID

enum class GatewayRecoveryScopeStatus { LEGACY, MATCH, MISMATCH, UNAVAILABLE }
enum class GatewayRecoveryScopeSummary { NONE, SINGLE, CONFLICT, UNAVAILABLE }

/** Immutable review identity. Only labels derived from matching local settings reach the UI. */
internal data class GatewayConflictSnapshot(
    val conversationId: String,
    val owner: String?,
    val fingerprints: List<String>,
    val legacyRemainder: Boolean,
    val revision: String,
    val isSingleScope: Boolean = false,
) {
    override fun toString() = "GatewayConflictSnapshot(redacted)"
}

/** No endpoints, credentials, request nonces or chat content. Keep the v1 conflict key so older
 * clients still block automatic admission even when they cannot enumerate the destinations. */
class GatewayRecoveryScopeStore(private val storage: OrbisQueuePauseStore) {
    fun hasUnresolvedScope(conversationId: String): Boolean? = when (summary(conversationId)) {
        GatewayRecoveryScopeSummary.UNAVAILABLE -> null
        GatewayRecoveryScopeSummary.NONE -> false
        else -> true
    }

    @Synchronized
    fun summary(conversationId: String): GatewayRecoveryScopeSummary = try {
        val conflict = storage.pauseReason(conflictId(conversationId))
        val single = storage.pauseReason(conversationId)
        when {
            conflict != null -> GatewayRecoveryScopeSummary.CONFLICT
            single != null -> GatewayRecoveryScopeSummary.SINGLE
            else -> GatewayRecoveryScopeSummary.NONE
        }
    } catch (_: Exception) { GatewayRecoveryScopeSummary.UNAVAILABLE }

    @Synchronized
    fun status(conversationId: String, fingerprint: String): GatewayRecoveryScopeStatus = try {
        validate(fingerprint)
        if (storage.pauseReason(conflictId(conversationId)) != null) GatewayRecoveryScopeStatus.MISMATCH
        else when (storage.pauseReason(conversationId)) {
            null -> GatewayRecoveryScopeStatus.LEGACY
            PREFIX + fingerprint -> GatewayRecoveryScopeStatus.MATCH
            else -> GatewayRecoveryScopeStatus.MISMATCH
        }
    } catch (_: Exception) { GatewayRecoveryScopeStatus.UNAVAILABLE }

    @Synchronized
    fun record(conversationId: String, fingerprint: String, assistantId: String? = null) {
        validate(fingerprint)
        val cid = conflictId(conversationId)
        val oid = key("owner", conversationId)
        val owner = assistantId?.let { "owner_" + UUID.fromString(it).toString().replace("-", "") }
        storage.editScopeEntries(conversationId, conflictId(conversationId)) { entries ->
            val first = entries[conversationId]
            if (first == null) {
                check(cid !in entries && oid !in entries)
                entries[conversationId] = PREFIX + fingerprint
                if (owner != null) entries[oid] = owner
                return@editScopeEntries
            }
            val previous = snapshot(conversationId, entries)
            val knownOwner = entries[oid]
            if (owner != null) {
                // A v1 origin must still match the first fingerprint, even after tracking a new owner.
                when (knownOwner) {
                    null -> entries[oid] = "prior_$owner"
                    owner, "prior_$owner" -> Unit
                    else -> entries[oid] = MIXED
                }
            }
            if (previous == null && first == PREFIX + fingerprint && entries[oid] != MIXED) return@editScopeEntries
            val targets = previous?.fingerprints ?: listOf(decode(first))
            val add = fingerprint !in targets
            val count = targets.size + if (add) 1 else 0
            if (add) entries[key("target-${targets.size}", conversationId)] = PREFIX + fingerprint
            // Rotate even for a repeated failure at an already listed destination.
            val kind = if (previous?.legacyRemainder == true) "legacy" else "list"
            entries[cid] = "${kind}_${count}_" + UUID.randomUUID().toString().replace("-", "")
        }
    }

    @Synchronized
    internal fun conflict(conversationId: String): GatewayConflictSnapshot? {
        var result: GatewayConflictSnapshot? = null
        storage.editScopeEntries(conversationId, conflictId(conversationId)) { result = snapshot(conversationId, it) }
        return result
    }

    /** Read-only snapshot of a single recorded scope (when no multi-route conflict exists). */
    @Synchronized
    internal fun singleSnapshot(conversationId: String): GatewayConflictSnapshot? {
        var result: GatewayConflictSnapshot? = null
        storage.editScopeEntries(conversationId, conflictId(conversationId)) { entries ->
            if (conflictId(conversationId) in entries) return@editScopeEntries
            val raw = entries[conversationId] ?: return@editScopeEntries
            val fp = decode(raw)
            val owner = entries[key("owner", conversationId)]
            result = GatewayConflictSnapshot(
                conversationId = conversationId,
                owner = owner,
                fingerprints = listOf(fp),
                legacyRemainder = false,
                revision = raw,
                isSingleScope = true,
            )
        }
        return result
    }

    private fun snapshot(id: String, entries: Map<String, String>): GatewayConflictSnapshot? {
        val marker = entries[conflictId(id)] ?: return null
        val old = marker == "multiple_unconfirmed_scopes"
        val count = if (old) 1 else {
            check(marker.matches(Regex("(list|legacy)_[1-9][0-9]{0,3}_[0-9a-f]{32}")))
            marker.split('_')[1].toInt()
        }
        val targets = List(count) { index -> decode(entries.getValue(if (index == 0) id else key("target-$index", id))) }
        val owner = entries[key("owner", id)]
        val legacy = old || marker.startsWith("legacy_")
        check(targets.distinct().size == count && (legacy || count > 1 || owner == MIXED))
        return GatewayConflictSnapshot(id, owner, targets, legacy, marker)
    }

    /** One-lane idle evidence never clears conflicting origins. */
    @Synchronized
    fun clearAfterConfirmedIdle(conversationId: String, fingerprint: String) {
        validate(fingerprint)
        storage.editScopeEntries(conversationId, conflictId(conversationId)) { entries ->
            check(conflictId(conversationId) !in entries)
            val single = entries[conversationId] ?: return@editScopeEntries
            check(single == PREFIX + fingerprint)
            entries.remove(conversationId)
            entries.remove(key("owner", conversationId))
        }
    }

    /** Manual review only, after the service's owner, local-idle and gateway-idle checks. */
    @Synchronized
    internal fun clearReviewedConflict(expected: GatewayConflictSnapshot) {
        val id = expected.conversationId
        storage.editScopeEntries(id, conflictId(id)) { entries ->
            check(snapshot(id, entries) == expected && expected.owner != MIXED) { "gateway_scope_changed" }
            entries.remove(id)
            entries.remove(conflictId(id))
            entries.remove(key("owner", id))
            for (index in 1 until expected.fingerprints.size) entries.remove(key("target-$index", id))
        }
    }

    /**
     * Explicit human cleanup ONLY after verifying the conversation is permanently deleted from Room,
     * has no active sentinel rules, and has no live generation or voice call.
     */
    @Synchronized
    internal fun clearDeletedConversationScope(conversationId: String) {
        val cid = conflictId(conversationId)
        val oid = key("owner", conversationId)
        storage.editScopeEntries(conversationId, cid) { entries ->
            val count = runCatching { snapshot(conversationId, entries)?.fingerprints?.size ?: 0 }.getOrDefault(0)
            entries.remove(conversationId)
            entries.remove(cid)
            entries.remove(oid)
            for (index in 1 until maxOf(count, 16)) {
                entries.remove(key("target-$index", conversationId))
            }
        }
    }

    private fun decode(value: String): String {
        check(value.startsWith(PREFIX))
        return value.removePrefix(PREFIX).also(::validate)
    }
    private fun validate(value: String) = require(value.matches(Regex("[0-9a-f]{64}")))
    private fun conflictId(id: String): String {
        require(UUID.fromString(id).toString() == id)
        return key("conflict", id)
    }
    private fun key(kind: String, id: String) =
        UUID.nameUUIDFromBytes(("orbis-gateway-scope-$kind:" + id).toByteArray(Charsets.UTF_8)).toString()

    companion object {
        const val FILE_NAME = "orbis-gateway-recovery-scopes-v1.json"
        private const val PREFIX = "scope_"
        private const val MIXED = "mixed_owners"
    }
}
