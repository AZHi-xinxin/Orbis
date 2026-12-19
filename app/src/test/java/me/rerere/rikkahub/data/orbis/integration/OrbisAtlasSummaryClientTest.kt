package me.rerere.rikkahub.data.orbis.integration

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

/** Loopback & synthetic credentials only; verifies exact ST /v1/st/atlas/summary contract. */
class OrbisAtlasSummaryClientTest {
    private val gatewayKey = "synthetic-gateway-key-" + "g".repeat(40)
    private val deviceToken = "orb_atlas_" + "A".repeat(43)
    private val starId = "1".repeat(64)
    private val proof get() = computeAtlasSummaryProof("https://st.example.test", deviceToken, gatewayKey)

    private fun summaryJson(id: String = starId, lineJson: String = "\"那年初雪，让陌生的小城有了家的温度。\"") =
        """{"schema":"orbis.st.atlas-summary-result/1","id":"$id","line":$lineJson}"""

    @Test fun proofMatchesExactStHmacSha256Formula() {
        val v = MessageDigest.getInstance("SHA-256")
            .digest(deviceToken.toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it) }
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(gatewayKey.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
        }
        val expected = mac.doFinal("orbis.st.atlas-summary/1\n$v".toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it) }
        val actual = computeAtlasSummaryProof("https://st.example.test/proxy", deviceToken, gatewayKey)
        assertEquals(64, actual.length)
        assertEquals(expected, actual)
        assertTrue(ATLAS_HEX64_REGEX.matches(actual))
    }

    @Test fun rejectsInvalidGatewayKeysAndNonDeviceTokensBeforeNetworking() {
        listOf("", "short-key", "orb_atlas_" + "x".repeat(43), "$gatewayKey,$gatewayKey", "https://st.example.test/$gatewayKey")
            .forEach { badKey ->
                val url = if (badKey.startsWith("https://")) badKey else "https://st.example.test"
                val key = if (badKey.startsWith("https://")) gatewayKey else badKey
                val err = runCatching { computeAtlasSummaryProof(url, deviceToken, key) }.exceptionOrNull()
                assertTrue("Expected invalid_key for $badKey", err is OrbisAtlasSummaryException)
                assertEquals("invalid_key", (err as OrbisAtlasSummaryException).reason)
                assertFalse(err.toString().contains(gatewayKey))
            }
        listOf("", "manual-token-" + "x".repeat(40), "orb_atlas_short").forEach { badToken ->
            val err = runCatching { computeAtlasSummaryProof("https://st.example.test", badToken, gatewayKey) }.exceptionOrNull()
            assertTrue(err is OrbisAtlasSummaryException)
            assertEquals("invalid_token", (err as OrbisAtlasSummaryException).reason)
        }
    }

    @Test fun parsesNullBlankValid58CodePointsAndRejects59OrUnsafeCharacters() {
        assertNull(parseOrbisAtlasSummary(summaryJson(ATLAS_SUMMARY_PROBE_ID, "null").toByteArray(), ATLAS_SUMMARY_PROBE_ID))
        assertNull(parseOrbisAtlasSummary(summaryJson(starId, "null").toByteArray(), starId))
        assertNull(parseOrbisAtlasSummary(summaryJson(starId, "\"   \"").toByteArray(), starId))

        // 58 code points including astral emoji surrogate pairs
        val exact58 = "星".repeat(56) + "\uD83C\uDF1F\uD83C\uDF1F"
        assertEquals(58, exact58.codePointCount(0, exact58.length))
        assertEquals(exact58, parseOrbisAtlasSummary(summaryJson(starId, "\"$exact58\"").toByteArray(), starId))

        // ST l133 first-sentence fallback with Unicode horizontal ellipsis (U+2026) at exact 58 code points
        val fallback58 = "那年初雪落在旧屋檐上，" + "风".repeat(46) + "\u2026"
        assertEquals(58, fallback58.codePointCount(0, fallback58.length))
        assertEquals(fallback58, parseOrbisAtlasSummary(summaryJson(starId, "\"$fallback58\"").toByteArray(), starId))

        val tooLong59 = "星".repeat(59)
        listOf(
            summaryJson(ATLAS_SUMMARY_PROBE_ID, "\"非空探针\""), // probe must return null!
            summaryJson(starId, "\"$tooLong59\""),
            summaryJson(starId, "\"<script>alert(1)</script>\""),
            summaryJson(starId, "\"a > b\""),
            summaryJson(starId, "\"第一行\\n第二行\""),
            summaryJson(starId, "\"tab\\tchar\""),
            summaryJson(starId, "\"bidi\\u202Etext\""),
            summaryJson(starId, "\"zero\\u200Dwidth\""),
            summaryJson(starId, "\"line\\u2028sep\""),
            summaryJson(starId, "\"para\\u2029sep\""),
            summaryJson("2".repeat(64), "\"id mismatch\""), // mismatched id
            """{"schema":"orbis.st.atlas-summary-result/2","id":"$starId","line":null}""",
            """{"schema":"orbis.st.atlas-summary-result/1","id":"$starId","line":null,"extra":"x"}""",
            """{"schema":"orbis.st.atlas-summary-result/1","id":"$starId"}""",
            """{"schema":"orbis.st.atlas-summary-result/1","id":"$starId","line":"a","line":"b"}""",
            """{"schema":"orbis.st.atlas-summary-result/1","id":"$starId","line":123}""",
        ).forEach { bad ->
            val err = runCatching {
                val expected = if (bad.contains(ATLAS_SUMMARY_PROBE_ID)) ATLAS_SUMMARY_PROBE_ID else starId
                parseOrbisAtlasSummary(bad.toByteArray(Charsets.UTF_8), expected)
            }.exceptionOrNull()
            assertTrue("Expected rejection for $bad", err is OrbisAtlasSummaryException)
            assertEquals("invalid_response", (err as OrbisAtlasSummaryException).reason)
        }
        // Lone surrogate rejected directly
        assertFalse(isValidAtlasSummaryLine("bad\uD800surrogate"))
    }

    @Test fun authorizeProbeAndStarLookupSendExactHeadersAndJsonBody() = runBlocking {
        Fixture(summaryJson(ATLAS_SUMMARY_PROBE_ID, "null")).use { server ->
            val derived = withTimeout(5_000) {
                OrbisAtlasClient().authorizeSummary(server.root + "/proxy", deviceToken, gatewayKey)
            }
            assertEquals(proof, derived)
            val headers = server.request.get()!!
            assertEquals("POST /proxy/v1/st/atlas/summary HTTP/1.1", headers.first())
            assertTrue(headers.any { it.equals("Authorization: Bearer $deviceToken", ignoreCase = true) })
            assertTrue(headers.any { it.equals("X-Atlas-Summary-Proof: $derived", ignoreCase = true) })
            assertTrue(headers.any { it.equals("Accept: application/json", ignoreCase = true) })
            assertTrue(headers.any { it.equals("Accept-Encoding: identity", ignoreCase = true) })
            assertTrue(headers.any { it.equals("Cache-Control: no-store", ignoreCase = true) })
            assertFalse(headers.any { it.startsWith("Cookie:", ignoreCase = true) || it.startsWith("Origin:", ignoreCase = true) })
            assertFalse(headers.any { it.contains(gatewayKey) })
            val body = Json.parseToJsonElement(server.body.get()!!).jsonObject
            assertEquals(setOf("schema", "id"), body.keys)
            assertEquals("orbis.st.atlas-summary/1", body.getValue("schema").jsonPrimitive.content)
            assertEquals(ATLAS_SUMMARY_PROBE_ID, body.getValue("id").jsonPrimitive.content)
        }

        Fixture(summaryJson(starId, "\"那年初雪，让陌生的小城有了家的温度。\"")).use { server ->
            val line = withTimeout(5_000) {
                OrbisAtlasClient().loadSummary(server.root, deviceToken, proof, starId)
            }
            assertEquals("那年初雪，让陌生的小城有了家的温度。", line)
            val body = Json.parseToJsonElement(server.body.get()!!).jsonObject
            assertEquals(starId, body.getValue("id").jsonPrimitive.content)
        }
    }

    @Test fun httpStatusesMapToOldStUnsupportedUnauthorizedRateLimitedAndUnavailableWithoutLeakingSecrets() = runBlocking {
        listOf(
            401 to "unauthorized",
            403 to "unauthorized",
            404 to "unsupported",
            405 to "unsupported",
            429 to "rate_limited",
            503 to "unavailable",
            302 to "unavailable",
        ).forEach { (status, expectedReason) ->
            Fixture(gatewayKey + deviceToken, status = status, extraHeaders = listOf("Location: http://127.0.0.1:1/x")).use { server ->
                val err = runCatching {
                    withTimeout(5_000) { OrbisAtlasClient().loadSummary(server.root, deviceToken, proof, starId) }
                }.exceptionOrNull()
                assertTrue("status=$status", err is OrbisAtlasSummaryException)
                val ex = err as OrbisAtlasSummaryException
                assertEquals("status=$status", expectedReason, ex.reason)
                assertNull(ex.cause)
                assertFalse(ex.toString().contains(gatewayKey))
                assertFalse(ex.toString().contains(deviceToken))
                assertFalse(ex.toString().contains(proof))
            }
        }
    }

    @Test fun nonJsonOversizeAndCancellationFailClosed() = runBlocking {
        Fixture(summaryJson(), contentType = "text/plain").use { server ->
            val err = runCatching { OrbisAtlasClient().loadSummary(server.root, deviceToken, proof, starId) }.exceptionOrNull()
            assertEquals("invalid_response", (err as? OrbisAtlasSummaryException)?.reason)
        }
        Fixture(" ".repeat(ATLAS_SUMMARY_RESPONSE_LIMIT + 1)).use { server ->
            val err = runCatching { OrbisAtlasClient().loadSummary(server.root, deviceToken, proof, starId) }.exceptionOrNull()
            assertEquals("invalid_response", (err as? OrbisAtlasSummaryException)?.reason)
        }
        val release = CountDownLatch(1)
        Fixture(summaryJson(), release = release).use { server ->
            val finished = CompletableDeferred<String?>()
            val task = async { finished.complete(OrbisAtlasClient().loadSummary(server.root, deviceToken, proof, starId)) }
            withTimeout(5_000) { server.accepted.await() }
            task.cancelAndJoin()
            release.countDown()
            assertFalse(finished.isCompleted)
            assertTrue(task.isCancelled)
        }
    }

    @Test fun orbitParsesLongIdentitySkipsUnknownMergeEscapesLineSeparatorsAndAllows404Fallback() = runBlocking {
        val id0 = "a".repeat(64)
        val id1 = "b".repeat(64)
        val unknownId = "c".repeat(64)
        val longLine = "星".repeat(1200) + "\u2028\u2029…"
        val orbitJson = """{
            "identity":["s1","s2","s3","s4","s5","s6"],
            "identityMore":false,
            "merges":[
                {"id":"$id1","t":1765800000000,"count":3},
                {"id":"$id0","t":null,"count":2},
                {"id":"$unknownId","t":1765800000000,"count":4}
            ],
            "transient":[{"t":1765800000000,"expires":1765801800000,"line":"$longLine"}]
        }"""
        val projected = parseOrbisAtlasOrbit(orbitJson.toByteArray(Charsets.UTF_8), listOf(id0, id1))
        assertFalse(projected.contains("\u2028"))
        assertFalse(projected.contains("\u2029"))
        assertTrue(projected.contains("\\u2028"))
        val obj = Json.parseToJsonElement(projected).jsonObject
        assertEquals(5, obj.getValue("identity").let { it as kotlinx.serialization.json.JsonArray }.size)
        assertEquals("true", obj.getValue("identityMore").jsonPrimitive.content)
        val merges = obj.getValue("merges") as kotlinx.serialization.json.JsonArray
        assertEquals(2, merges.size)
        assertEquals("1", merges[0].jsonObject.getValue("into").jsonPrimitive.content)
        assertEquals("0", merges[1].jsonObject.getValue("into").jsonPrimitive.content)
        assertTrue(merges[1].jsonObject.getValue("t") is kotlinx.serialization.json.JsonNull)

        // HTTP 200 GET /v1/st/atlas/orbit with Bearer + X-Atlas-Summary-Proof
        Fixture(orbitJson).use { server ->
            val loaded = withTimeout(5_000) {
                OrbisAtlasClient().loadOrbit(server.root, deviceToken, proof, listOf(id0, id1))
            }
            assertNotNull(loaded)
            val headers = server.request.get()!!
            assertEquals("GET /v1/st/atlas/orbit HTTP/1.1", headers.first())
            assertTrue(headers.any { it.equals("Authorization: Bearer $deviceToken", ignoreCase = true) })
            assertTrue(headers.any { it.equals("X-Atlas-Summary-Proof: $proof", ignoreCase = true) })
        }

        // Old ST without /v1/st/atlas/orbit returns 404/405 -> null without error
        listOf(404, 405).forEach { code ->
            Fixture("""{"error":"not_found"}""", status = code).use { server ->
                val loaded = withTimeout(5_000) {
                    OrbisAtlasClient().loadOrbit(server.root, deviceToken, proof, listOf(id0, id1))
                }
                assertNull("Expected null fallback for HTTP $code", loaded)
            }
        }
    }

    private class Fixture(
        responseBody: String,
        status: Int = 200,
        contentType: String? = "application/json; charset=utf-8",
        extraHeaders: List<String> = emptyList(),
        private val release: CountDownLatch? = null,
    ) : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private val peer = AtomicReference<Socket?>()
        val root = "http://127.0.0.1:${server.localPort}"
        val accepted = CompletableDeferred<Unit>()
        val request = AtomicReference<List<String>?>()
        val body = AtomicReference<String?>()
        private val worker = thread(isDaemon = true, name = "atlas-summary-loopback") {
            try {
                server.accept().use { socket ->
                    peer.set(socket)
                    socket.soTimeout = 5_000
                    val reader = socket.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
                    val headers = buildList {
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            add(line)
                        }
                    }
                    val length = headers.firstOrNull { it.startsWith("Content-Length:", true) }
                        ?.substringAfter(':')?.trim()?.toInt() ?: 0
                    val buf = CharArray(length)
                    var off = 0
                    while (off < length) {
                        val n = reader.read(buf, off, length - off)
                        if (n <= 0) break
                        off += n
                    }
                    request.set(headers)
                    body.set(String(buf, 0, off))
                    accepted.complete(Unit)
                    release?.await(5, TimeUnit.SECONDS)
                    val raw = responseBody.toByteArray(Charsets.UTF_8)
                    val head = buildString {
                        append("HTTP/1.1 $status Fixture\r\n")
                        contentType?.let { append("Content-Type: $it\r\n") }
                        append("Content-Length: ${raw.size}\r\n")
                        append("Connection: close\r\n")
                        extraHeaders.forEach { append("$it\r\n") }
                        append("\r\n")
                    }
                    socket.getOutputStream().apply {
                        write(head.toByteArray(StandardCharsets.US_ASCII))
                        write(raw)
                        flush()
                    }
                }
            } catch (_: Exception) {
            } finally {
                peer.set(null)
            }
        }

        override fun close() {
            release?.countDown()
            peer.get()?.runCatching { close() }
            server.close()
            worker.join(1_000)
        }
    }
}
