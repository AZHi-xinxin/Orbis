package me.rerere.rikkahub.data.orbis.community

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkahub.data.orbis.market.ma
import me.rerere.rikkahub.data.orbis.market.mi
import me.rerere.rikkahub.data.orbis.market.ms

/**
 * Strictly owner- and actor-scoped in-process stale-while-revalidate cache for community screens.
 * Never persists sensitive credentials, never crosses accounts, and is wiped on logout/401/switch.
 */
internal class CommunityScreenCacheStore {
    private data class ActorKey(val owner: String, val actorId: String)

    private val lock = Any()
    private val identitiesByOwner = mutableMapOf<String, List<JsonObject>>()
    private val roomsByActor = mutableMapOf<ActorKey, List<JsonObject>>()
    private val hintsByActor = mutableMapOf<ActorKey, JsonObject>()

    fun getIdentities(owner: String): List<JsonObject>? = synchronized(lock) {
        if (owner.isBlank()) return@synchronized null
        identitiesByOwner[owner]
    }

    fun putIdentities(owner: String, items: List<JsonObject>) = synchronized(lock) {
        if (owner.isBlank()) return@synchronized
        identitiesByOwner[owner] = items.toList()
        val validActors = items.map { it.ms("id") }.toSet()
        roomsByActor.keys.removeAll { it.owner == owner && it.actorId !in validActors }
        hintsByActor.keys.removeAll { it.owner == owner && it.actorId !in validActors }
    }

    fun getRooms(owner: String, actorId: String): List<JsonObject>? = synchronized(lock) {
        if (owner.isBlank() || actorId.isBlank()) return@synchronized null
        roomsByActor[ActorKey(owner, actorId)]
    }

    fun putRooms(owner: String, actorId: String, items: List<JsonObject>) = synchronized(lock) {
        if (owner.isBlank() || actorId.isBlank()) return@synchronized
        roomsByActor[ActorKey(owner, actorId)] = items.toList()
    }

    fun getHints(owner: String, actorId: String): JsonObject? = synchronized(lock) {
        if (owner.isBlank() || actorId.isBlank()) return@synchronized null
        hintsByActor[ActorKey(owner, actorId)]
    }

    fun putHints(owner: String, actorId: String, value: JsonObject) = synchronized(lock) {
        if (owner.isBlank() || actorId.isBlank()) return@synchronized
        hintsByActor[ActorKey(owner, actorId)] = value
    }

    fun clear(owner: String? = null) = synchronized(lock) {
        if (owner == null) {
            identitiesByOwner.clear()
            roomsByActor.clear()
            hintsByActor.clear()
        } else {
            identitiesByOwner.remove(owner)
            roomsByActor.keys.removeAll { it.owner == owner }
            hintsByActor.keys.removeAll { it.owner == owner }
        }
    }
}

internal object CommunityScreenCache {
    private val store = CommunityScreenCacheStore()

    fun getIdentities(owner: String): List<JsonObject>? = store.getIdentities(owner)
    fun putIdentities(owner: String, items: List<JsonObject>) = store.putIdentities(owner, items)
    fun getRooms(owner: String, actorId: String): List<JsonObject>? = store.getRooms(owner, actorId)
    fun putRooms(owner: String, actorId: String, items: List<JsonObject>) = store.putRooms(owner, actorId, items)
    fun getHints(owner: String, actorId: String): JsonObject? = store.getHints(owner, actorId)
    fun putHints(owner: String, actorId: String, value: JsonObject) = store.putHints(owner, actorId, value)
    fun clear(owner: String? = null) = store.clear(owner)
}

/** Keeps [currentSelected] if still valid in [identities], else chooses the human identity or first entry. */
internal fun selectCommunityIdentity(identities: List<JsonObject>, currentSelected: String): String {
    if (currentSelected.isNotBlank() && identities.any { it.ms("id") == currentSelected }) {
        return currentSelected
    }
    return (identities.firstOrNull { it.ms("kind") == "human" } ?: identities.firstOrNull())?.ms("id").orEmpty()
}

/**
 * Determines whether a second `/rooms` page should be fetched for unread counting.
 * Avoids sending an unconditional `offset=50` request when the first page already returned all rooms.
 */
internal fun communityNextRoomsOffset(page: JsonObject, pageLimit: Int = 50): Int? {
    if ("next_offset" in page) {
        val raw = page["next_offset"]
        if (raw == null || raw is JsonNull) return null
        val parsed = (raw as? JsonPrimitive)?.intOrNull ?: return null
        return parsed.takeIf { it > 0 }
    }
    return pageLimit.takeIf { page.ma("items").size >= pageLimit }
}

/** Deduplicates rooms across pages and totals unread counts for unmuted groups. */
internal fun computeCommunityUnreadCount(rooms: List<JsonObject>): Int =
    rooms.distinctBy { it.ms("id") }
        .filter { it.mi("muted") == 0 }
        .sumOf { it.mi("unread").coerceAtLeast(0) }

internal data class CommunityRoomPollMergeResult(
    val rows: List<JsonObject>,
    val hasNewMessages: Boolean,
    val trimmedOldestSeq: String?,
)

/**
 * True when a single latest-tail `?limit=50` poll missed intermediate messages after [previousMaxSeq]
 * (e.g. a burst of >50 messages within one poll interval) and needs a bridging `?after=` fetch.
 */
internal fun communityRoomTailPollHasGap(
    previousMaxSeq: Long,
    latestItems: List<JsonObject>,
    pageLimit: Int = 50,
): Boolean {
    if (previousMaxSeq <= 0L || latestItems.size < pageLimit) return false
    val minReturnedSeq = latestItems.minOfOrNull { it.cl("seq") } ?: return false
    return minReturnedSeq > previousMaxSeq + 1L
}

/**
 * Merges refreshed tail items (which include both new arrivals and recall/quote edits) and optional
 * delta items into existing room rows, preserving sequence order and the 200-row follow window.
 */
internal fun mergeCommunityRoomPollRows(
    existingRows: List<JsonObject>,
    latestItems: List<JsonObject>,
    addedItems: List<JsonObject>,
    follow: Boolean,
    previousMaxSeq: Long,
    maxFollowRows: Int = 200,
): CommunityRoomPollMergeResult {
    // Later entries override earlier entries with the same id so recall/quote updates always win.
    val merged = (existingRows + addedItems + latestItems)
        .associateBy { it.ms("id") }
        .values
        .sortedBy { it.cl("seq") }
    val trimmed = if (follow && merged.size > maxFollowRows) merged.takeLast(maxFollowRows) else merged
    val trimmedNext = if (follow && merged.size > maxFollowRows) trimmed.firstOrNull()?.ms("seq") else null
    val maxMergedSeq = trimmed.maxOfOrNull { it.cl("seq") } ?: previousMaxSeq
    return CommunityRoomPollMergeResult(
        rows = trimmed,
        hasNewMessages = maxMergedSeq > previousMaxSeq,
        trimmedOldestSeq = trimmedNext,
    )
}

/**
 * Decides whether a scrolled-up (`follow == false`) poll should also pull `?limit=50` to refresh
 * recall state on visible rows without doubling every quiet poll tick.
 */
internal fun shouldRefreshRecallsWhileScrolledUp(
    existingRowCount: Int,
    addedCount: Int,
    quietPollCount: Int,
    quietRefreshInterval: Int = 3,
): Boolean {
    if (existingRowCount <= 0) return false
    if (addedCount > 0) return true
    return quietRefreshInterval <= 1 || quietPollCount % quietRefreshInterval == 0
}
