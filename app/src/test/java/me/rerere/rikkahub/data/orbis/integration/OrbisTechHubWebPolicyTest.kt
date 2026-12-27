package me.rerere.rikkahub.data.orbis.integration

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class OrbisTechHubWebPolicyTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val syntheticToken = "synthetic-human-token-for-techhub-webview-tests-1234"

    @Test
    fun normalizeTechHubBaseUrlStripsCommonUiSuffixesWhileEnforcingSecurityBoundaries() {
        assertEquals("http://192.168.1.50:8791", normalizeTechHubBaseUrl("http://192.168.1.50:8791/ui"))
        assertEquals("http://192.168.1.50:8791", normalizeTechHubBaseUrl("http://192.168.1.50:8791/ui/"))
        assertEquals("http://100.71.10.2:8791", normalizeTechHubBaseUrl("http://100.71.10.2:8791/ui/login"))
        assertEquals("https://hub.example.com", normalizeTechHubBaseUrl("https://hub.example.com/rooms/"))
        assertEquals("https://hub.example.com", normalizeTechHubBaseUrl("https://hub.example.com/board"))
        assertEquals("https://hub.example.com", normalizeTechHubBaseUrl("https://hub.example.com/health"))
        assertEquals("https://hub.example.com/team", normalizeTechHubBaseUrl("https://hub.example.com/team/ui"))
        assertEquals("https://hub.example.com/team", normalizeTechHubBaseUrl("https://hub.example.com/team/ui/login"))

        listOf(
            "http://hub.example.com/ui",
            "https://user:pass@hub.example.com/ui",
            "https://hub.example.com/ui?token=leak",
            "https://hub.example.com/ui#frag",
            "https://hub.example.com/a%2fb/ui",
            "http://169.254.169.254/ui",
        ).forEach { bad ->
            assertTrue("Expected failure for $bad", runCatching { normalizeTechHubBaseUrl(bad) }.isFailure)
        }
    }

    @Test
    fun sameOriginAndAttachmentDownloadBoundariesRejectExternalOrMalformedUrls() {
        val base = "http://192.168.1.50:8791"
        val validId = "0123456789abcdef0123456789abcdef"

        assertTrue(OrbisTechHubWebPolicy.isSameOrigin("$base/ui", base))
        assertTrue(OrbisTechHubWebPolicy.isSameOrigin("$base/attachments/$validId?download=1", base))
        assertFalse(OrbisTechHubWebPolicy.isSameOrigin("https://github.com/AZHi-xinxin/tech-hub", base))
        assertFalse(OrbisTechHubWebPolicy.isSameOrigin("http://192.168.1.50:8792/ui", base))
        assertFalse(OrbisTechHubWebPolicy.isSameOrigin("https://192.168.1.50:8791/ui", base))
        assertFalse(OrbisTechHubWebPolicy.isSameOrigin("javascript:alert(1)", base))
        assertFalse(OrbisTechHubWebPolicy.isSameOrigin("file:///etc/passwd", base))

        assertTrue(OrbisTechHubWebPolicy.isAllowedAttachmentDownload("$base/attachments/$validId?download=1", base))
        assertFalse(OrbisTechHubWebPolicy.isAllowedAttachmentDownload("$base/attachments/$validId", base))
        assertFalse(OrbisTechHubWebPolicy.isAllowedAttachmentDownload("$base/attachments/not-32-hex?download=1", base))
        assertFalse(OrbisTechHubWebPolicy.isAllowedAttachmentDownload("https://evil.example/attachments/$validId?download=1", base))
        assertFalse(OrbisTechHubWebPolicy.isAllowedAttachmentDownload("$base/attachments/$validId?download=1#hash", base))

        // Subpath proxy prefix boundary
        val subBase = "https://hub.example.com/tea"
        assertTrue(OrbisTechHubWebPolicy.isSameOrigin("https://hub.example.com/tea/ui", subBase))
        assertFalse(OrbisTechHubWebPolicy.isSameOrigin("https://hub.example.com/other/ui", subBase))
        assertTrue(OrbisTechHubWebPolicy.isAllowedAttachmentDownload("https://hub.example.com/tea/attachments/$validId?download=1", subBase))
        assertFalse(OrbisTechHubWebPolicy.isAllowedAttachmentDownload("https://hub.example.com/attachments/$validId?download=1", subBase))
    }

    @Test
    fun dispositionDecodingAndVoiceUrlSanitizationPreserveUtf8AndBlockTraversal() {
        assertEquals(
            "会议纪要+汇总.pdf",
            OrbisTechHubWebPolicy.decodeDispositionFilename("attachment; filename*=UTF-8''%E4%BC%9A%E8%AE%AE%E7%BA%AA%E8%A6%81+%E6%B1%87%E6%80%BB.pdf"),
        )
        assertEquals(
            "report.txt",
            OrbisTechHubWebPolicy.decodeDispositionFilename("attachment; filename=\"report.txt\""),
        )
        val cleaned = OrbisTechHubWebPolicy.safeDownloadName("../../etc/passwd")
        assertFalse(cleaned.contains('/'))
        assertFalse(cleaned.contains('\\'))
        assertFalse(cleaned.startsWith('.'))
        assertTrue(cleaned.endsWith("etc_passwd"))
        assertEquals("agy,codex", OrbisTechHubWebPolicy.sanitizeVoiceToCsv(" agy , codex, ../bad, agy "))
        assertEquals("abc-123", OrbisTechHubWebPolicy.sanitizeVoiceReplyTo(" abc-123 "))
        assertEquals("", OrbisTechHubWebPolicy.sanitizeVoiceReplyTo("../inject"))
        assertThrows(OrbisTechHubWebException::class.java) {
            OrbisTechHubWebPolicy.sanitizeVoiceRoom("../general")
        }
        val voiceUrl = OrbisTechHubWebPolicy.buildVoiceUploadUrl(
            boundBaseUrl = "http://127.0.0.1:8791/ui",
            room = "general",
            filename = "clip.m4a",
            durationMs = 2400L,
            toCsv = "agy,codex",
            replyTo = "00000000-0000-4000-8000-000000000001",
        )
        assertTrue(voiceUrl.startsWith("http://127.0.0.1:8791/rooms/general/voice?"))
        assertTrue(voiceUrl.contains("duration_ms=2400"))
        assertTrue(voiceUrl.contains("to=agy%2Ccodex"))
    }

    @Test
    fun loopbackWireLoginDownloadAndVoiceUploadHonorCookieAndRejectRedirects() {
        val validId = "abcdef0123456789abcdef0123456789"
        val samplePayload = "Orbis embedded TechHub payload 测试 123".toByteArray(Charsets.UTF_8)

        // 1. /ui/login -> 303 + Set-Cookie
        LoopbackServer(
            statusLine = "HTTP/1.1 303 See Other",
            headers = listOf("Location: /ui", "Set-Cookie: techhub_session=sess1234567890; HttpOnly; Path=/; SameSite=Lax"),
            body = ByteArray(0),
        ).use { srv ->
            val setCookie = OrbisTechHubWebClient().createUiSession("${srv.baseUrl}/ui", syntheticToken)
            assertTrue(setCookie.startsWith("techhub_session=sess1234567890"))
            val req = srv.requests.single()
            assertEquals("POST /ui/login HTTP/1.1", req.firstLine)
            assertTrue(req.headers.any { it.equals("X-Requested-With: XMLHttpRequest", ignoreCase = true) })
            assertTrue(req.body.decodeToString().contains("token="))
        }

        // 2. /ui/login 401 -> unauthorized without leaking token
        LoopbackServer(statusLine = "HTTP/1.1 401 Unauthorized", headers = emptyList(), body = ByteArray(0)).use { srv ->
            val err = assertThrows(OrbisTechHubWebException::class.java) {
                OrbisTechHubWebClient().createUiSession(srv.baseUrl, syntheticToken)
            }
            assertEquals("unauthorized", err.code)
            assertFalse(OrbisTechHubWebPolicy.formatConnectionError(err, srv.baseUrl).contains(syntheticToken))
            assertTrue(OrbisTechHubWebPolicy.formatConnectionError(err, srv.baseUrl).contains("human Token"))
        }

        // 3. Attachment download -> streams bytes with Cookie and decodes filename
        LoopbackServer(
            statusLine = "HTTP/1.1 200 OK",
            headers = listOf(
                "Content-Type: text/plain; charset=utf-8",
                "Content-Disposition: attachment; filename*=UTF-8''%E6%B5%8B%E8%AF%95.txt",
            ),
            body = samplePayload,
        ).use { srv ->
            val dest = File(temp.root, "dl.tmp")
            val meta = OrbisTechHubWebClient().downloadAttachment(
                url = "${srv.baseUrl}/attachments/$validId?download=1",
                boundBaseUrl = srv.baseUrl,
                cookieHeader = "other=1; techhub_session=sess1234567890",
                destination = dest,
            )
            assertEquals("text/plain", meta.mimeType)
            assertEquals("测试.txt", OrbisTechHubWebPolicy.decodeDispositionFilename(meta.contentDisposition))
            assertArrayEquals(samplePayload, dest.readBytes())
            val req = srv.requests.single()
            assertEquals("GET /attachments/$validId?download=1 HTTP/1.1", req.firstLine)
            assertTrue(req.headers.any { it == "Cookie: techhub_session=sess1234567890" })
        }

        // 4. Attachment download refuses 302 redirect
        LoopbackServer(
            statusLine = "HTTP/1.1 302 Found",
            headers = listOf("Location: https://evil.example/steal"),
            body = ByteArray(0),
        ).use { srv ->
            val err = assertThrows(OrbisTechHubWebException::class.java) {
                OrbisTechHubWebClient().downloadAttachment(
                    url = "${srv.baseUrl}/attachments/$validId?download=1",
                    boundBaseUrl = srv.baseUrl,
                    cookieHeader = "techhub_session=sess1234567890",
                    destination = File(temp.root, "dl-redir.tmp"),
                )
            }
            assertEquals("redirect_refused", err.code)
        }

        // 5. Voice upload -> POST /rooms/general/voice with Cookie + CSRF + Idempotency-Key + audio/mp4
        LoopbackServer(
            statusLine = "HTTP/1.1 200 OK",
            headers = listOf("Content-Type: application/json"),
            body = """{"ok":true,"seq":42}""".toByteArray(Charsets.UTF_8),
        ).use { srv ->
            val clip = File(temp.root, "voice.m4a").apply { writeBytes(byteArrayOf(0, 1, 2, 3, 4, 5)) }
            val resp = OrbisTechHubWebClient().uploadVoice(
                boundBaseUrl = srv.baseUrl,
                cookieHeader = "techhub_session=sess1234567890",
                room = "general",
                file = clip,
                durationMs = 1500L,
                toCsv = "agy",
            )
            assertTrue(resp.contains("\"ok\":true"))
            val req = srv.requests.single()
            assertTrue(req.firstLine.startsWith("POST /rooms/general/voice?"))
            assertTrue(req.headers.any { it == "Cookie: techhub_session=sess1234567890" })
            assertTrue(req.headers.any { it.equals("X-Requested-With: XMLHttpRequest", ignoreCase = true) })
            assertTrue(req.headers.any { it.startsWith("Idempotency-Key: ", ignoreCase = true) })
            assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4, 5), req.body)
        }
    }

    @Test
    fun plainChineseErrorsExplainCommonFailureModesClearly() {
        val lan = "http://192.168.1.50:8791"
        assertTrue(OrbisTechHubWebPolicy.formatConnectionError(ConnectException("refused"), lan).contains("Tailscale"))
        assertTrue(OrbisTechHubWebPolicy.formatConnectionError(UnknownHostException("bad.host"), "https://bad.host").contains("解析不到"))
        assertTrue(OrbisTechHubWebPolicy.formatConnectionError(OrbisConnectionInputException("https_required"), "http://example.com").contains("https://"))
        assertTrue(OrbisTechHubWebPolicy.formatConnectionError(OrbisTechHubWebException("not_found", 404), lan).contains("/ui/login"))
        assertNull(OrbisTechHubWebPolicy.sessionCookie("a=1; techhub_session=bad\r\nX: 1"))
        assertNotNull(OrbisTechHubWebPolicy.sessionCookie("a=1; techhub_session=good123"))

        assertEquals(
            "局域网" to "Tailscale",
            OrbisTechHubWebPolicy.routeDisplayLabels("http://192.168.1.50:8791", "http://100.71.10.2:8791"),
        )
        assertEquals(
            "局域网" to "公网",
            OrbisTechHubWebPolicy.routeDisplayLabels("http://192.168.1.50:8791", "https://hub.example.com"),
        )
        assertEquals(
            "主地址" to "备用地址",
            OrbisTechHubWebPolicy.routeDisplayLabels("http://192.168.1.50:8791", "http://192.168.1.60:8791"),
        )
    }

    private data class CapturedRequest(val firstLine: String, val headers: List<String>, val body: ByteArray)

    private class LoopbackServer(
        private val statusLine: String,
        private val headers: List<String>,
        private val body: ByteArray,
    ) : AutoCloseable {
        private val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val baseUrl: String = "http://127.0.0.1:${socket.localPort}"
        val requests: MutableList<CapturedRequest> = Collections.synchronizedList(mutableListOf())
        private val done = CountDownLatch(1)

        init {
            thread(isDaemon = true, name = "techhub-web-policy-test") {
                try {
                    socket.soTimeout = 5_000
                    socket.accept().use { client ->
                        client.soTimeout = 5_000
                        val input = client.getInputStream()
                        val rawHeaders = ByteArrayOutputStream()
                        var prev = 0
                        while (true) {
                            val b = input.read()
                            if (b < 0) break
                            rawHeaders.write(b)
                            val arr = rawHeaders.toByteArray()
                            if (arr.size >= 4 &&
                                arr[arr.size - 4] == '\r'.code.toByte() &&
                                arr[arr.size - 3] == '\n'.code.toByte() &&
                                arr[arr.size - 2] == '\r'.code.toByte() &&
                                arr[arr.size - 1] == '\n'.code.toByte()
                            ) break
                            prev++
                            if (prev > 65_536) break
                        }
                        val lines = rawHeaders.toByteArray().decodeToString().split("\r\n").filter { it.isNotEmpty() }
                        val contentLen = lines.drop(1)
                            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                        val reqBody = ByteArray(contentLen)
                        var read = 0
                        while (read < contentLen) {
                            val n = input.read(reqBody, read, contentLen - read)
                            if (n < 0) break
                            read += n
                        }
                        requests += CapturedRequest(lines.firstOrNull().orEmpty(), lines.drop(1), reqBody)

                        val out = client.getOutputStream()
                        val respHeader = buildString {
                            append(statusLine).append("\r\n")
                            headers.forEach { append(it).append("\r\n") }
                            append("Content-Length: ").append(body.size).append("\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(respHeader.toByteArray(Charsets.UTF_8))
                        out.write(body)
                        out.flush()
                    }
                } catch (_: Exception) {
                } finally {
                    done.countDown()
                }
            }
        }

        override fun close() {
            runCatching { done.await(2, TimeUnit.SECONDS) }
            runCatching { socket.close() }
        }
    }
}
