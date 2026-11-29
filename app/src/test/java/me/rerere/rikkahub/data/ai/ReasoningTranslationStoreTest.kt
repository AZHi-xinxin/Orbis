package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.*
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class ReasoningTranslationStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val settings = Settings(init = true, providers = emptyList())

    @Test fun `concurrent readers share completed result and reopening uses disk cache`() = runBlocking {
        var calls = 0
        val directory = temporary.newFolder()
        val store = ReasoningTranslationStore(directory) { _, _, _ -> calls++; delay(40); "中文译文" }
        val results = (1..4).map { async { store.get(settings, "original thought", "zh-CN") } }.awaitAll()
        assertEquals(List(4) { "中文译文" }, results)
        assertEquals(1, calls)
        val restarted = ReasoningTranslationStore(directory) { _, _, _ -> error("must use cache") }
        assertEquals("中文译文", restarted.get(settings, "original thought", "zh-CN"))
        assertFalse(directory.listFiles()!!.single().readText().contains("original thought"))
    }

    @Test fun `language source model and prompt changes never reuse unrelated translation`() = runBlocking {
        var calls = 0
        val store = ReasoningTranslationStore(temporary.newFolder()) { _, _, _ -> "result ${++calls}" }
        store.get(settings, "source", "zh-CN")
        store.get(settings, "source", "en")
        store.get(settings, "changed", "en")
        store.get(settings.copy(translateModeId = Uuid.random()), "source", "en")
        store.get(settings.copy(translatePrompt = "different prompt"), "source", "en")
        assertEquals(5, calls)
    }

    @Test fun `failed and cancelled requests are not cached and can be retried`() = runBlocking {
        var calls = 0
        val directory = temporary.newFolder()
        val store = ReasoningTranslationStore(directory) { _, _, _ ->
            when (++calls) { 1 -> error("synthetic failure"); 2 -> throw CancellationException(); else -> "complete" }
        }
        repeat(2) { assertTrue(runCatching { store.get(settings, "source", "zh-CN") }.isFailure) }
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertEquals("complete", store.get(settings, "source", "zh-CN"))
        assertEquals(3, calls)
    }

    @Test fun `empty response is identified and never cached as success`() = runBlocking {
        val directory = temporary.newFolder()
        var output = "  "
        val store = ReasoningTranslationStore(directory) { _, _, _ -> output }
        val failure = runCatching { store.get(settings, "source", "zh-CN") }.exceptionOrNull()
        assertTrue(failure is EmptyReasoningTranslationException)
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        output = "译文"
        assertEquals(output, store.get(settings, "source", "zh-CN"))
    }
}
