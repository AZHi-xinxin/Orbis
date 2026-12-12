package me.rerere.rikkahub.data.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.orbis.privateroom.PrivateRoomLoopbackResponse
import me.rerere.rikkahub.data.orbis.privateroom.PrivateRoomLoopbackServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

/** Actual Android HTTP client and production backup workflow; synthetic bytes and loopback only. */
@RunWith(AndroidJUnit4::class)
class WebDavCompatibilityDeviceTest {
    private fun response(code: Int, body: String = "") = PrivateRoomLoopbackResponse().setResponseCode(code).setBody(body)
    private fun settings(url: String) = Settings(autoBackup = AutoBackupConfig(target = "webdav"),
        webDavConfig = WebDavConfig(url, "test-only", "test-only", "archive"))

    @Test fun standardWebDavCapabilitiesFallbackButAuthenticationFailuresStayVisible() = runBlocking {
        for (code in listOf(200, 405, 501, 401, 403, 503)) {
            PrivateRoomLoopbackServer().use { server ->
                server.enqueue(response(code))
                RemoteBackupStore(settings(server.url(""))).use { store ->
                    val result = runCatching { store.supportsAtomicOverwrite() }
                    if (code in listOf(200, 405, 501)) assertEquals(false, result.getOrThrow())
                    else assertTrue("HTTP $code must not become capability absence", result.isFailure)
                }
                assertEquals("OPTIONS", server.takeRequest().method)
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test fun onlyMissingDirectoryCreatesCollection() = runBlocking {
        for (code in listOf(404, 401, 403, 500, 503)) {
            PrivateRoomLoopbackServer().use { server ->
                server.enqueue(response(code))
                if (code == 404) server.enqueue(response(201))
                RemoteBackupStore(settings(server.url(""))).use { store ->
                    assertEquals(code == 404, runCatching { store.prepare() }.isSuccess)
                }
                assertEquals("PROPFIND", server.takeRequest().method)
                if (code == 404) assertEquals("MKCOL", server.takeRequest().method)
                assertEquals(if (code == 404) 2 else 1, server.requestCount)
            }
        }
    }

    @Test fun unknownUploadReadsBackSameObjectOnceAndRestoresVerifiedPayload() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst is IsolatedGenerationLoopRunner)
        val root = Files.createTempDirectory(inst.targetContext.cacheDir.toPath(), "dav-compat-").toFile()
        try {
            PrivateRoomLoopbackServer().use { server ->
                RemoteBackupStore(settings(server.url(""))).use { store ->
                    val payload = File(root, "synthetic.zip").apply { writeText("synthetic archive bytes only") }
                    val versioned = VersionedBackup(store, root)
                    val publish = async(Dispatchers.Default) { versioned.publish(payload, false, 123456789L) }
                    val put = withContext(Dispatchers.IO) { server.takeRequest() }
                    assertEquals("PUT", put.method)
                    assertEquals("*", put.getHeader("If-None-Match"))
                    server.enqueue(response(500)) // server stored the bytes, response is inconclusive
                    val check = withContext(Dispatchers.IO) { server.takeRequest() }
                    assertEquals("GET", check.method); assertEquals(put.path, check.path)
                    server.enqueue(response(200, payload.readText()))
                    val marker = withContext(Dispatchers.IO) { server.takeRequest() }
                    assertEquals("PUT", marker.method); assertTrue(marker.path.endsWith(".complete.json"))
                    assertEquals("*", marker.getHeader("If-None-Match"))
                    server.enqueue(response(201))
                    val markerCheck = withContext(Dispatchers.IO) { server.takeRequest() }
                    assertEquals("GET", markerCheck.method); assertEquals(marker.path, markerCheck.path)
                    server.enqueue(response(200, marker.body))
                    val point = publish.await()
                    assertEquals(4, server.requestCount) // no repeated PUT or blind retry
                    server.enqueue(response(200, marker.body)); server.enqueue(response(200, payload.readText()))
                    val restored = File(root, "restored.zip")
                    versioned.download(point, restored)
                    assertArrayEquals(payload.readBytes(), restored.readBytes())
                    assertEquals("GET", server.takeRequest().method)
                    assertEquals(put.path, server.takeRequest().path)
                    assertEquals(6, server.requestCount)
                }
            }
        } finally { root.deleteRecursively() }
    }
}
