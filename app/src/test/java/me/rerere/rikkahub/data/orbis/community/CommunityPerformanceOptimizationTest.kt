package me.rerere.rikkahub.data.orbis.community

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.orbis.OrbisDraftStore
import me.rerere.rikkahub.data.orbis.market.MarketClient
import me.rerere.rikkahub.data.orbis.market.MarketSessionCache
import me.rerere.rikkahub.data.orbis.market.MarketSessionUiState
import me.rerere.rikkahub.data.orbis.market.marketObject
import me.rerere.rikkahub.data.orbis.market.ms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CommunityPerformanceOptimizationTest {

    @Test
    fun marketHttpClientsShareConnectionPoolWhileKeepingPostSingleAttempt() {
        val getClient = MarketClient.httpClientFor("GET")
        val postClient = MarketClient.httpClientFor("POST")
        assertSame(getClient.connectionPool, postClient.connectionPool)
        assertSame(getClient.dispatcher, postClient.dispatcher)
        assertTrue("Idempotent GET should recover from stale keep-alive resets", getClient.retryOnConnectionFailure)
        assertFalse("Side-effecting POST must remain strictly single-attempt", postClient.retryOnConnectionFailure)
        assertTrue("Keep-alive must stay safely below the server 15s timeout for single-attempt POSTs", MarketClient.SHARED_KEEP_ALIVE_SECONDS in 8L..13L)
        assertFalse(getClient.followRedirects)
        assertFalse(postClient.followRedirects)
    }

    @Test
    fun marketSessionCacheReusesDecryptedValueAndInvalidatesOnSwitch401LogoutOrExternalWrite() {
        val dir = Files.createTempDirectory("market-session-cache-test").toFile()
        try {
            val file = File(dir, "session.enc")
            val cache = MarketSessionCache()
            var decryptCalls = 0

            // Cold miss before any read -> peek is null without touching disk.
            assertNull(cache.peek(file))

            // Missing file -> cached as signed out, never invokes decrypt.
            assertNull(cache.getOrLoad(file) { decryptCalls++; marketObject("owner" to "u1") })
            assertEquals(0, decryptCalls)
            val signedOutPeek = checkNotNull(cache.peek(file))
            assertNull(signedOutPeek.value)

            // Write account A -> first read decrypts once, subsequent reads reuse cache.
            file.writeText("cipher-a-1")
            val accountA = marketObject("owner" to "owner-a", "token" to "tok-a", "login" to "alice")
            val first = cache.getOrLoad(file) { decryptCalls++; accountA }
            val second = cache.getOrLoad(file) { decryptCalls++; error("must reuse cache") }
            assertEquals(accountA, first)
            assertEquals(accountA, second)
            assertEquals(1, decryptCalls)

            // UI snapshot never exposes token, only safe state.
            val uiA = MarketSessionUiState.fromCredentials(cache.peek(file)?.value)
            assertTrue(uiA.hasSession)
            assertEquals("owner-a", uiA.owner)
            assertEquals("alice", uiA.savedLogin)

            // 401 token strip via recordWrite immediately marks signed-out without waiting for mtime tick.
            val strippedA = marketObject("owner" to "owner-a", "login" to "alice")
            file.writeText("cipher-a-2")
            cache.recordWrite(file, strippedA)
            val after401 = cache.getOrLoad(file) { decryptCalls++; error("recordWrite already updated cache") }
            assertEquals(strippedA, after401)
            assertFalse(MarketSessionUiState.fromCredentials(after401).hasSession)

            // Switch to account B -> cache immediately reflects owner-b.
            val accountB = marketObject("owner" to "owner-b", "token" to "tok-b", "login" to "bob")
            file.writeText("cipher-b-long-payload")
            cache.recordWrite(file, accountB)
            assertEquals("owner-b", cache.peek(file)?.value?.ms("owner"))

            // External file mutation (length/mtime change) forces re-decrypt.
            file.writeText("cipher-b-external-replacement-with-different-size")
            file.setLastModified(file.lastModified() + 5000L)
            val accountC = marketObject("owner" to "owner-c", "token" to "tok-c")
            val reloaded = cache.getOrLoad(file) { decryptCalls++; accountC }
            assertEquals(accountC, reloaded)
            assertEquals(2, decryptCalls)

            // Logout deletes file -> cache clears immediately.
            assertTrue(file.delete())
            cache.recordWrite(file, null)
            assertNull(cache.peek(file)?.value)
            assertNull(cache.getOrLoad(file) { decryptCalls++; error("deleted file must not decrypt") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun marketSessionCachePeekNeverBlocksOnConcurrentBackgroundDecryptOrFilesystem() {
        val dir = Files.createTempDirectory("market-session-peek-nonblocking").toFile()
        try {
            val file = File(dir, "session.enc")
            val cache = MarketSessionCache()
            val initial = marketObject("owner" to "owner-a", "token" to "tok-a", "login" to "alice")
            file.writeText("cipher-v1")
            cache.recordWrite(file, initial)

            // Simulate a slow background Keystore decrypt holding getOrLoad's writeLock.
            val enteredLoader = CountDownLatch(1)
            val releaseLoader = CountDownLatch(1)
            val refreshed = marketObject("owner" to "owner-b", "token" to "tok-b", "login" to "bob")
            val worker = thread(name = "slow-keystore-decrypt") {
                cache.getOrLoad(file, forceRefresh = true) {
                    enteredLoader.countDown()
                    assertTrue(releaseLoader.await(5, TimeUnit.SECONDS))
                    refreshed
                }
            }
            try {
                assertTrue(enteredLoader.await(5, TimeUnit.SECONDS))
                // While background decrypt is blocked, UI peek must return immediately without waiting on writeLock
                // and must also normalize dot-segments purely in memory without touching the filesystem.
                val aliasedPath = File(dir, "./sub/../session.enc")
                val peeked = cache.peek(aliasedPath)
                assertNotNull(peeked)
                assertEquals("owner-a", peeked!!.value?.ms("owner"))
            } finally {
                releaseLoader.countDown()
                worker.join(5_000)
            }
            assertEquals("owner-b", cache.peek(file)?.value?.ms("owner"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun screenCacheEnforcesStrictOwnerAndActorIsolationAndPurgesRemovedIdentities() {
        val cache = CommunityScreenCacheStore()
        val idA1 = marketObject("id" to "act-a1", "kind" to "human", "name" to "Alice")
        val idA2 = marketObject("id" to "act-a2", "kind" to "ai", "name" to "BotA")
        val idB1 = marketObject("id" to "act-b1", "kind" to "human", "name" to "Bob")
        val roomA = listOf(marketObject("id" to "room-a", "title" to "Group A"))
        val roomB = listOf(marketObject("id" to "room-b", "title" to "Group B"))
        val hintsA = buildJsonObject { put("mention_count", 2) }

        cache.putIdentities("owner-a", listOf(idA1, idA2))
        cache.putRooms("owner-a", "act-a1", roomA)
        cache.putRooms("owner-a", "act-a2", roomA)
        cache.putHints("owner-a", "act-a1", hintsA)
        cache.putIdentities("owner-b", listOf(idB1))
        cache.putRooms("owner-b", "act-b1", roomB)

        // Strict isolation across owners & actors.
        assertEquals(roomA, cache.getRooms("owner-a", "act-a1"))
        assertNull(cache.getRooms("owner-b", "act-a1"))
        assertEquals(roomB, cache.getRooms("owner-b", "act-b1"))

        // Refreshing identities without act-a2 prunes act-a2 cached rooms.
        cache.putIdentities("owner-a", listOf(idA1))
        assertNotNull(cache.getRooms("owner-a", "act-a1"))
        assertNull(cache.getRooms("owner-a", "act-a2"))

        // Clearing owner-a leaves owner-b untouched.
        cache.clear("owner-a")
        assertNull(cache.getIdentities("owner-a"))
        assertNull(cache.getRooms("owner-a", "act-a1"))
        assertNull(cache.getHints("owner-a", "act-a1"))
        assertEquals(roomB, cache.getRooms("owner-b", "act-b1"))
    }

    @Test
    fun roomsPaginationSkipsRedundantSecondPageAndAggregatesUnmutedUnread() {
        val threeRooms = buildJsonObject {
            put(
                "items",
                JsonArray(
                    listOf(
                        buildJsonObject { put("id", "r1"); put("muted", 0); put("unread", 4) },
                        buildJsonObject { put("id", "r2"); put("muted", 1); put("unread", 99) },
                        buildJsonObject { put("id", "r3"); put("muted", 0); put("unread", 3) },
                    ),
                ),
            )
            put("next_offset", JsonNull)
        }
        assertNull(communityNextRoomsOffset(threeRooms, pageLimit = 50))
        assertEquals(7, computeCommunityUnreadCount((threeRooms["items"] as JsonArray).letItems()))

        // Explicit next_offset triggers page 2.
        val hasMore = buildJsonObject {
            put("items", JsonArray(emptyList()))
            put("next_offset", JsonPrimitive(50))
        }
        assertEquals(50, communityNextRoomsOffset(hasMore, pageLimit = 50))

        // Legacy server without next_offset key only requests page 2 when page 1 is full.
        val legacyShort = buildJsonObject {
            put("items", JsonArray(List(12) { buildJsonObject { put("id", "r$it") } }))
        }
        val legacyFull = buildJsonObject {
            put("items", JsonArray(List(50) { buildJsonObject { put("id", "r$it") } }))
        }
        assertNull(communityNextRoomsOffset(legacyShort, pageLimit = 50))
        assertEquals(50, communityNextRoomsOffset(legacyFull, pageLimit = 50))

        // Duplicate room across pages is deduplicated in unread count.
        val dupRooms = listOf(
            buildJsonObject { put("id", "r1"); put("muted", 0); put("unread", 4) },
            buildJsonObject { put("id", "r1"); put("muted", 0); put("unread", 4) },
            buildJsonObject { put("id", "r3"); put("muted", 0); put("unread", -2) },
        )
        assertEquals(4, computeCommunityUnreadCount(dupRooms))
    }

    @Test
    fun roomPollingUpdatesRecallsInSingleRequestAndDetectsBurstGaps() {
        fun msg(id: String, seq: Long, text: String, removed: Int = 0): JsonObject = buildJsonObject {
            put("id", id)
            put("seq", seq)
            put("text", text)
            put("removed", removed)
        }

        val existing = listOf(msg("m1", 10, "hello"), msg("m2", 11, "world"))
        // Single ?limit=50 response brings a recall edit on m1 AND a new message m3 (seq=12).
        val latest = listOf(msg("m1", 10, "", removed = 1), msg("m2", 11, "world"), msg("m3", 12, "new"))
        assertFalse(communityRoomTailPollHasGap(previousMaxSeq = 11L, latestItems = latest))

        val merged = mergeCommunityRoomPollRows(
            existingRows = existing,
            latestItems = latest,
            addedItems = emptyList(),
            follow = true,
            previousMaxSeq = 11L,
        )
        assertTrue(merged.hasNewMessages)
        assertEquals(listOf("m1", "m2", "m3"), merged.rows.map { it.ms("id") })
        assertEquals(1, merged.rows[0]["removed"].toString().toInt())
        assertEquals("new", merged.rows[2].ms("text"))

        // Burst > 50 messages between seq=11 and seq=70 triggers gap fetch!
        val burstLatest = (70L..119L).map { s -> msg("m$s", s, "burst $s") }
        assertTrue(communityRoomTailPollHasGap(previousMaxSeq = 11L, latestItems = burstLatest, pageLimit = 50))

        // Scrolled-up recall refresh throttles quiet intermediate polls and skips empty rooms.
        assertFalse(shouldRefreshRecallsWhileScrolledUp(existingRowCount = 0, addedCount = 0, quietPollCount = 3))
        assertTrue(shouldRefreshRecallsWhileScrolledUp(existingRowCount = 5, addedCount = 1, quietPollCount = 1))
        assertFalse(shouldRefreshRecallsWhileScrolledUp(existingRowCount = 5, addedCount = 0, quietPollCount = 1))
        assertFalse(shouldRefreshRecallsWhileScrolledUp(existingRowCount = 5, addedCount = 0, quietPollCount = 2))
        assertTrue(shouldRefreshRecallsWhileScrolledUp(existingRowCount = 5, addedCount = 0, quietPollCount = 3))
    }

    @Test
    fun identitySelectorPreservesValidSelectionAndFallsBackToHuman() {
        val human = marketObject("id" to "h1", "kind" to "human")
        val ai = marketObject("id" to "a1", "kind" to "ai")
        assertEquals("h1", selectCommunityIdentity(listOf(ai, human), ""))
        assertEquals("a1", selectCommunityIdentity(listOf(ai, human), "a1"))
        assertEquals("h1", selectCommunityIdentity(listOf(ai, human), "removed-id"))
        assertEquals("", selectCommunityIdentity(emptyList(), "h1"))
    }

    @Test
    fun draftStorePeekLoadedAvoidsColdDiskReadAndServesWarmMemory() {
        val dir = Files.createTempDirectory("draft-peek-test").toFile()
        try {
            val file = File(dir, "drafts.json")
            val writer = OrbisDraftStore(file)
            writer.save("community:room:u1:r1", "草稿内容")

            val coldReader = OrbisDraftStore(file)
            assertNull("Cold peek must not touch disk", coldReader.peekLoaded("community:room:u1:r1"))
            assertEquals("草稿内容", coldReader.read("community:room:u1:r1")?.text)
            assertEquals("草稿内容", coldReader.peekLoaded("community:room:u1:r1")?.text)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun JsonArray.letItems(): List<JsonObject> = mapNotNull { it as? JsonObject }
}
