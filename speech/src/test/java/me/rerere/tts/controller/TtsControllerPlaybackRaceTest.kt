package me.rerere.tts.controller

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.model.PlaybackState
import me.rerere.tts.model.TTSResponse
import me.rerere.tts.provider.TTSProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.asCoroutineDispatcher

class TtsControllerPlaybackRaceTest {

    private class FakeAudioBackend(
        private val onPlay: suspend (TTSResponse, VoicePlaybackSnapshot) -> Unit,
    ) : TtsAudioBackend {
        override val playbackState: StateFlow<PlaybackState> = MutableStateFlow(PlaybackState())
        val playedChunks = CopyOnWriteArrayList<String>()
        val stopCalls = AtomicInteger(0)

        override suspend fun play(response: TTSResponse, snapshot: VoicePlaybackSnapshot) {
            playedChunks.add(String(response.audioData ?: ByteArray(0)))
            onPlay(response, snapshot)
        }

        override fun pause() {}
        override fun resume() {}
        override fun seekBy(ms: Long) {}
        override fun setOutputMuted(muted: Boolean) {}
        override fun setOutputVolume(volume: Float) {}
        override fun stop() { stopCalls.incrementAndGet() }
        override fun clear() {}
        override fun release() {}
    }

    private fun testProvider() = TTSProviderSetting.SystemTTS()

    private fun manualWorkerDispatcher(): Pair<CoroutineDispatcher, () -> Int> {
        val pending = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                pending.add(block)
            }
        }
        val drain: () -> Int = {
            var count = 0
            while (true) {
                val task = pending.poll() ?: break
                task.run()
                count++
            }
            count
        }
        return dispatcher to drain
    }

    @Test
    fun speakPublishesIsSpeakingSynchronouslyBeforeWorkerRuns() = runBlocking {
        val (workerDispatcher, drainWorker) = manualWorkerDispatcher()
        val releasePlayback = CompletableDeferred<Unit>()
        val played = CompletableDeferred<Unit>()
        val backend = FakeAudioBackend { _, _ ->
            played.complete(Unit)
            releasePlayback.await()
        }
        val controller = TtsController(
            audio = backend,
            synthesizeChunk = { _, chunk ->
                TTSResponse(audioData = chunk.text.toByteArray(), format = AudioFormat.PCM)
            },
            workerDispatcher = workerDispatcher,
            synthesisDispatcher = Dispatchers.Unconfined,
            systemInputLimitProvider = { 4_000 },
        )
        try {
            controller.setProvider(testProvider())
            controller.speak("你好世界")

            // Before the worker dispatcher has run a single queued task, isSpeaking MUST already be true.
            assertTrue("isSpeaking must be synchronously true immediately after speak()", controller.isSpeaking.value)

            val waiter = async(Dispatchers.Default) {
                combine(controller.isSpeaking, controller.error) { speaking, error ->
                    check(error == null) { error.orEmpty() }
                    !speaking
                }.first { it }
            }

            delay(40)
            assertFalse("Voice call waiter must not exit before worker starts", waiter.isCompleted)

            drainWorker()
            withTimeout(2_000) { played.await() }
            assertFalse("Waiter must still wait while audio is playing", waiter.isCompleted)

            releasePlayback.complete(Unit)
            drainWorker()
            withTimeout(2_000) { waiter.await() }

            assertEquals(listOf("你好世界"), backend.playedChunks.toList())
            assertFalse(controller.isSpeaking.value)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun speakAndAwaitWaitsForDelayedMainThreadAndCompletesFullPlayback() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val workerDispatcher = executor.asCoroutineDispatcher()
        val unblockWorkerThread = CompletableDeferred<Unit>()
        val workerBusy = CompletableDeferred<Unit>()
        // Occupy the single-threaded worker (simulating a busy Android Main Looper).
        executor.execute {
            workerBusy.complete(Unit)
            runBlocking { unblockWorkerThread.await() }
        }
        workerBusy.await()

        val backend = FakeAudioBackend { _, _ -> delay(25) }
        val controller = TtsController(
            audio = backend,
            synthesizeChunk = { _, chunk ->
                TTSResponse(audioData = chunk.text.toByteArray(), format = AudioFormat.PCM)
            },
            workerDispatcher = workerDispatcher,
            synthesisDispatcher = Dispatchers.Default,
            systemInputLimitProvider = { 4_000 },
        )
        try {
            controller.setProvider(testProvider())
            val speakJob = launch(Dispatchers.Default) {
                controller.speakAndAwait("这一整句不能因为主线程忙就吞掉声音")
            }
            delay(50)
            assertFalse("speakAndAwait must not return early while Main thread is busy", speakJob.isCompleted)
            assertTrue(controller.isSpeaking.value)

            unblockWorkerThread.complete(Unit)
            withTimeout(3_000) { speakJob.join() }

            assertEquals(listOf("这一整句不能因为主线程忙就吞掉声音"), backend.playedChunks.toList())
            assertFalse(controller.isSpeaking.value)
        } finally {
            controller.dispose()
            executor.shutdownNow()
        }
    }

    @Test
    fun speakAndAwaitPropagatesSynthesisErrorAndStopsRemainingChunks() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val workerDispatcher = executor.asCoroutineDispatcher()
        val synthCalls = AtomicInteger(0)
        val backend = FakeAudioBackend { _, _ -> }
        val controller = TtsController(
            audio = backend,
            synthesizeChunk = { _, _ ->
                synthCalls.incrementAndGet()
                throw IllegalStateException("MiniMax quota exceeded")
            },
            workerDispatcher = workerDispatcher,
            synthesisDispatcher = Dispatchers.Default,
            systemInputLimitProvider = { 4 },
            retryBaseDelayMs = 1L,
        )
        try {
            controller.setProvider(testProvider())
            try {
                withTimeout(3_000) {
                    controller.speakAndAwait("第一句。第二句。")
                }
                fail("Expected speakAndAwait to throw synthesis error")
            } catch (e: IllegalStateException) {
                assertTrue(e.message.orEmpty().contains("MiniMax quota exceeded"))
            }
            assertFalse(controller.isSpeaking.value)
            assertNotNull(controller.error.value)
        } finally {
            controller.dispose()
            executor.shutdownNow()
        }
    }

    @Test
    fun speakAndAwaitUnblocksCleanlyOnExternalStopAndOnCallerCancel() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val workerDispatcher = executor.asCoroutineDispatcher()
        val started = CompletableDeferred<Unit>()
        val backend = FakeAudioBackend { _, _ ->
            started.complete(Unit)
            delay(10_000)
        }
        val controller = TtsController(
            audio = backend,
            synthesizeChunk = { _, chunk ->
                TTSResponse(audioData = chunk.text.toByteArray(), format = AudioFormat.PCM)
            },
            workerDispatcher = workerDispatcher,
            synthesisDispatcher = Dispatchers.Default,
        )
        try {
            controller.setProvider(testProvider())
            val speakJob = launch(Dispatchers.Default) {
                controller.speakAndAwait("测试手动停止")
            }
            withTimeout(2_000) { started.await() }
            controller.stop()
            withTimeout(2_000) { speakJob.join() }
            assertFalse(controller.isSpeaking.value)

            val started2 = CompletableDeferred<Unit>()
            val backend2 = FakeAudioBackend { _, _ ->
                started2.complete(Unit)
                delay(10_000)
            }
            val controller2 = TtsController(
                audio = backend2,
                synthesizeChunk = { _, chunk ->
                    TTSResponse(audioData = chunk.text.toByteArray(), format = AudioFormat.PCM)
                },
                workerDispatcher = workerDispatcher,
                synthesisDispatcher = Dispatchers.Default,
            )
            try {
                controller2.setProvider(testProvider())
                val cancelJob = launch(Dispatchers.Default) {
                    controller2.speakAndAwait("测试取消")
                }
                withTimeout(2_000) { started2.await() }
                cancelJob.cancel()
                withTimeout(2_000) { cancelJob.join() }
                assertFalse(controller2.isSpeaking.value)
                assertTrue(backend2.stopCalls.get() >= 1)
            } finally {
                controller2.dispose()
            }
        } finally {
            controller.dispose()
            executor.shutdownNow()
        }
    }

    @Test
    fun appendFlushFalseNeverStrandsQueuedChunk() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val workerDispatcher = executor.asCoroutineDispatcher()
        val backend = FakeAudioBackend { _, _ -> delay(10) }
        val controller = TtsController(
            audio = backend,
            synthesizeChunk = { _, chunk ->
                TTSResponse(audioData = chunk.text.toByteArray(), format = AudioFormat.PCM)
            },
            workerDispatcher = workerDispatcher,
            synthesisDispatcher = Dispatchers.Default,
        )
        try {
            controller.setProvider(testProvider())
            controller.speak("第一段", flush = true)
            controller.speak("第二段", flush = false)
            withTimeout(3_000) {
                controller.isSpeaking.first { !it }
            }
            assertEquals(listOf("第一段", "第二段"), backend.playedChunks.toList())
        } finally {
            controller.dispose()
            executor.shutdownNow()
        }
    }

    @Test
    fun concurrentAppendBeforeLazyWorkerStartsReusesSingleWorkerAndPublishesEndOnce() = runBlocking {
        val (workerDispatcher, drainWorker) = manualWorkerDispatcher()
        val concurrentPlays = AtomicInteger(0)
        val maxConcurrentPlays = AtomicInteger(0)
        val releaseFirst = CompletableDeferred<Unit>()
        val firstStarted = CompletableDeferred<Unit>()
        val backend = FakeAudioBackend { response, _ ->
            val current = concurrentPlays.incrementAndGet()
            maxConcurrentPlays.accumulateAndGet(current, ::maxOf)
            try {
                if (String(response.audioData ?: ByteArray(0)) == "第一段") {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
            } finally {
                concurrentPlays.decrementAndGet()
            }
        }
        val controller = TtsController(
            audio = backend,
            synthesizeChunk = { _, chunk ->
                TTSResponse(audioData = chunk.text.toByteArray(), format = AudioFormat.PCM)
            },
            workerDispatcher = workerDispatcher,
            synthesisDispatcher = Dispatchers.Unconfined,
            systemInputLimitProvider = { 4_000 },
        )
        try {
            controller.setProvider(testProvider())
            // Enqueue both rounds BEFORE the first LAZY worker has ever run.
            controller.speak("第一段", flush = true)
            controller.speak("第二段", flush = false)
            assertTrue(controller.isSpeaking.value)

            drainWorker()
            withTimeout(2_000) { firstStarted.await() }
            assertEquals("Must never spawn two concurrent workers", 1, maxConcurrentPlays.get())
            assertTrue("Must remain speaking while first chunk plays", controller.isSpeaking.value)

            releaseFirst.complete(Unit)
            drainWorker()
            withTimeout(2_000) {
                controller.isSpeaking.first { !it }
            }
            assertEquals(1, maxConcurrentPlays.get())
            assertEquals(listOf("第一段", "第二段"), backend.playedChunks.toList())
            assertFalse(controller.isSpeaking.value)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun speakStreamAndAwaitPlaysFillerImmediatelyThenAppendsPostToolSentencesAcrossIdleGap() = runBlocking {
        val played = CopyOnWriteArrayList<String>()
        val firstPlayed = CompletableDeferred<Unit>()
        val backend = FakeAudioBackend { response, _ ->
            val text = String(response.audioData ?: ByteArray(0))
            played.add(text)
            if (text == "我想一下，我查一下。") firstPlayed.complete(Unit)
        }
        val controller = TtsController(
            audio = backend,
            synthesizeChunk = { _, chunk ->
                TTSResponse(audioData = chunk.text.toByteArray(), format = AudioFormat.PCM)
            },
            workerDispatcher = Dispatchers.Default,
            synthesisDispatcher = Dispatchers.Unconfined,
            systemInputLimitProvider = { 4_000 },
        )
        try {
            controller.setProvider(testProvider())
            val sentences = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val streamJob = async {
                controller.speakStreamAndAwait(sentences)
            }
            // Filler sentence arrives BEFORE the lookup tool finishes.
            sentences.send("我想一下，我查一下。")
            withTimeout(2_000) { firstPlayed.await() }
            // Simulate a brief pause while the lookup tool executes and playback finishes the filler.
            delay(80)
            assertTrue("Stream playback must remain open until channel closes", streamJob.isActive)

            // Post-tool reply sentences arrive and append seamlessly.
            sentences.send("查到了，上周三咱们去吃过火锅。")
            sentences.send("你还说汤底挺香的。")
            sentences.close()

            withTimeout(3_000) { streamJob.await() }
            assertEquals(
                listOf("我想一下，我查一下。", "查到了，上周三咱们去吃过火锅。", "你还说汤底挺香的。"),
                played.toList(),
            )
            assertFalse(controller.isSpeaking.value)
        } finally {
            controller.dispose()
        }
    }
}
