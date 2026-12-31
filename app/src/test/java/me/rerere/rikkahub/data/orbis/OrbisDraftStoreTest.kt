package me.rerere.rikkahub.data.orbis

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OrbisDraftStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `persists isolated drafts across restart and clears blank or sent entries`() {
        val file = File(tempFolder.root, OrbisDraftStore.FILE_NAME)
        var now = 1_000L
        val store1 = OrbisDraftStore(file) { now++ }

        val chatA = OrbisDraftStore.chatKey("conv-a")
        val chatB = OrbisDraftStore.chatKey("conv-b")
        val commRoom = OrbisDraftStore.communityRoomKey("actor-1", "room-9")
        val aiGroup = OrbisDraftStore.aiGroupKey("group-2")
        val hubRoom = OrbisDraftStore.techHubKey("general")

        store1.save(chatA, "写到一半的长消息", "顺带记一句心里话")
        store1.save(chatB, "另一个窗口的草稿")
        store1.save(commRoom, "群里准备发的话")
        store1.save(aiGroup, "多AI群草稿")
        store1.save(hubRoom, "TechHub草稿")

        // Simulate app restart / process death by opening a brand-new store on the same file.
        val store2 = OrbisDraftStore(file) { now++ }
        assertEquals("写到一半的长消息", store2.read(chatA)?.text)
        assertEquals("顺带记一句心里话", store2.read(chatA)?.thought)
        assertEquals("另一个窗口的草稿", store2.read(chatB)?.text)
        assertEquals("群里准备发的话", store2.read(commRoom)?.text)
        assertEquals("多AI群草稿", store2.read(aiGroup)?.text)
        assertEquals("TechHub草稿", store2.read(hubRoom)?.text)

        // Blank save or explicit clear removes only the target entry.
        store2.save(chatA, "   ", "")
        store2.clear(commRoom)

        val store3 = OrbisDraftStore(file) { now++ }
        assertNull(store3.read(chatA))
        assertNull(store3.read(commRoom))
        assertEquals("另一个窗口的草稿", store3.read(chatB)?.text)
        assertEquals("多AI群草稿", store3.read(aiGroup)?.text)
        assertEquals("TechHub草稿", store3.read(hubRoom)?.text)
    }

    @Test
    fun `enforces LRU eviction and length caps and recovers safely from corrupt file`() {
        val file = File(tempFolder.root, OrbisDraftStore.FILE_NAME)
        var now = 10_000L
        val store = OrbisDraftStore(file) { now += 10L; now }

        for (i in 0 until OrbisDraftStore.MAX_ENTRIES + 5) {
            store.save(OrbisDraftStore.chatKey("c-$i"), "draft-$i")
        }
        val reopened = OrbisDraftStore(file) { now }
        assertNull(reopened.read(OrbisDraftStore.chatKey("c-0")))
        assertNull(reopened.read(OrbisDraftStore.chatKey("c-4")))
        assertEquals("draft-5", reopened.read(OrbisDraftStore.chatKey("c-5"))?.text)
        assertEquals(
            "draft-${OrbisDraftStore.MAX_ENTRIES + 4}",
            reopened.read(OrbisDraftStore.chatKey("c-${OrbisDraftStore.MAX_ENTRIES + 4}"))?.text,
        )

        val oversized = "a".repeat(OrbisDraftStore.MAX_TEXT_CHARS + 500)
        reopened.save("oversized", oversized, "b".repeat(OrbisDraftStore.MAX_THOUGHT_CHARS + 200))
        val capped = OrbisDraftStore(file).read("oversized")!!
        assertEquals(OrbisDraftStore.MAX_TEXT_CHARS, capped.text.length)
        assertEquals(OrbisDraftStore.MAX_THOUGHT_CHARS, capped.thought.length)

        // Corrupt JSON file must fail safely without throwing.
        file.writeText("{not valid json")
        val corruptStore = OrbisDraftStore(file)
        assertNull(corruptStore.read("oversized"))
        corruptStore.save("recovered", "fresh")
        assertEquals("fresh", OrbisDraftStore(file).read("recovered")?.text)
    }
}
