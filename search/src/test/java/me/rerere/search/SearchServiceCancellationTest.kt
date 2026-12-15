package me.rerere.search

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SearchServiceCancellationTest {
    @Test
    fun isConcurrencySafeExcludesStatefulLocalAndJsBackends() {
        assertFalse(SearchService.isConcurrencySafe(SearchServiceOptions.BingLocalOptions()))
        assertFalse(SearchService.isConcurrencySafe(SearchServiceOptions.CustomJsOptions()))

        assertTrue(SearchService.isConcurrencySafe(SearchServiceOptions.TavilyOptions()))
        assertTrue(SearchService.isConcurrencySafe(SearchServiceOptions.BochaOptions()))
        assertTrue(SearchService.isConcurrencySafe(SearchServiceOptions.ExaOptions()))
        assertTrue(SearchService.isConcurrencySafe(SearchServiceOptions.ZhipuOptions()))
        assertTrue(SearchService.isConcurrencySafe(SearchServiceOptions.SearXNGOptions()))
        assertTrue(SearchService.isConcurrencySafe(SearchServiceOptions.BraveOptions()))
        assertTrue(SearchService.isConcurrencySafe(SearchServiceOptions.SerperOptions()))
        assertTrue(SearchService.isConcurrencySafe(SearchServiceOptions.JinaOptions()))
    }

    @Test
    fun callAwaitCancelsUnderlyingOkHttpCallWhenCoroutineIsCancelled() = runBlocking {
        val accepted = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        ServerSocket(0).use { server ->
            val acceptThread = Thread {
                runCatching {
                    server.accept().use { socket ->
                        accepted.countDown()
                        releaseServer.await(5, TimeUnit.SECONDS)
                        socket.close()
                    }
                }
            }.apply { isDaemon = true; start() }

            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder()
                .url("http://127.0.0.1:${server.localPort}/hang")
                .build()
            val call = client.newCall(request)

            val job = async(Dispatchers.IO) {
                call.await().use { it.body.string() }
            }

            assertTrue("Loopback server should accept the in-flight HTTP request", accepted.await(3, TimeUnit.SECONDS))
            val cancelStartMs = System.currentTimeMillis()
            job.cancel(CancellationException("user_stopped_generation"))

            val threwCancelled = withTimeout(2_000L) {
                try {
                    job.await()
                    false
                } catch (_: CancellationException) {
                    true
                }
            }
            val elapsedAfterCancelMs = System.currentTimeMillis() - cancelStartMs
            releaseServer.countDown()
            acceptThread.join(1_000L)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()

            assertTrue("Cancelled await() must propagate CancellationException", threwCancelled)
            assertTrue("Underlying OkHttp Call must be canceled on coroutine cancellation", call.isCanceled())
            assertTrue("Cancellation must return promptly (was ${elapsedAfterCancelMs}ms)", elapsedAfterCancelMs < 1_500L)
        }
    }
}
