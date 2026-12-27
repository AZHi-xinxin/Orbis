package me.rerere.rikkahub.data.orbis.integration

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** The fixture is synthetic; no application credentials, network services or user content. */
class OrbisAtlasMigrationClientTest {
    private val token = "test-human-" + "x".repeat(40)
    private val id = UUID.randomUUID().toString()
    private val raw = "2026-12-23 09:00 AI: 我还记得那天的雪。"
    private val result = """{"request_id":"$id","phase":"running","total":3,"completed":2,
        "stored":1,"skipped":0,"failed":0,"unknown":1,"error":"","details":[{"index":2,"code":"请核对"}]}"""
    private fun input(kind: String = "file", library: Boolean = false, format: String = "txt",
        modelUrl: String = "https://model.invalid/v1", sourceUrl: String = "https://library.invalid/ob",
        key: String = "fake-model", prompt: String = "按第一人称整理。",
        preview: ChatPreview? = null, selected: Set<Int> = emptySet()) =
        MigrationInput(library, true, kind, format, raw.toByteArray(), "正文", sourceUrl, "old-password",
            modelUrl, "synthetic", key, prompt, preview, selected)

    private class Fixture(code: Int, data: String) : AutoCloseable {
        val lines = CopyOnWriteArrayList<String>()
        val bodies = CopyOnWriteArrayList<String>()
        val headers = CopyOnWriteArrayList<com.sun.net.httpserver.Headers>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                headers.add(exchange.requestHeaders)
                val body = exchange.requestBody.use { it.readBytes().decodeToString() }
                bodies.add(body)
                lines.add("${exchange.requestMethod} ${exchange.requestURI} ${exchange.requestHeaders.getFirst("Authorization")}")
                val bytes = data.toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.responseHeaders.set("Retry-After", "0")
                exchange.responseHeaders.set("Location", "/other")
                exchange.sendResponseHeaders(if (exchange.requestURI.path == "/other") 200 else code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val root = "http://127.0.0.1:${server.address.port}/st/main/v1/"
        override fun close() = server.stop(0)
    }

    @Test fun templateAndStatusUseHumanOnlyAndKeepPathPrefix() = runBlocking {
        Fixture(200, """{"max_bytes":4194304,"default_prompt":"请用第一人称。"}""").use {
            val client = OrbisAtlasMigrationClient(it.root, token)
            val opts = client.options()
            assertEquals("请用第一人称。", opts.recommended[false])
            assertEquals("请用第一人称。", opts.recommended[true])
            assertEquals(MIGRATION_MAX_BYTES, opts.maxBytes)
            assertNull(opts.chatPreview)
            assertEquals("GET /st/main/v1/st/migration/options Bearer $token", it.lines.single())
            assertEquals("", it.bodies.single())
            assertFalse(client.toString().contains(token))
        }
        Fixture(200, result).use {
            val status = OrbisAtlasMigrationClient(it.root, token).status()
            assertTrue(status.inProgress)
            assertEquals(2, status.completed)
            assertEquals(1, status.unknown)
            assertEquals("第 2 批 · 请核对", status.details.single())
            assertEquals("GET /st/main/v1/st/migration/status Bearer $token", it.lines.single())
        }
    }

    @Test fun separateTemplatesOverrideLegacyDefaultAndOnlyTheSelectedPromptIsSent() = runBlocking {
        val options = """{"max_bytes":4194304,"default_prompt":"旧版共用",
            "default_prompts":{"chat":"从聊天整理","library":"保留原文"}}"""
        val setup = Fixture(200, options).use { OrbisAtlasMigrationClient(it.root, token).options() }
        Fixture(200, result).use { peer ->
            val client = OrbisAtlasMigrationClient(peer.root, token)
            for (library in listOf(false, true)) {
                client.start(input(library = library, prompt = setup.recommended[library]), setup.maxBytes, id)
                val body = Json.parseToJsonElement(peer.bodies.last()).jsonObject
                assertEquals(if (library) "library" else "chat", body.bootstrapString("mode"))
                assertEquals(if (library) "保留原文" else "从聊天整理", body.getValue("model").jsonObject.bootstrapString("prompt"))
                assertFalse(body.toString().contains(setup.recommended[!library]))
            }
        }
    }

    @Test fun clearingOneDraftAndRestoringAnotherPreserveIndependentEdits() {
        val recommended = MigrationPrompts("聊天推荐", "旧库推荐")
        var drafts = recommended.edited(false, "聊天草稿").edited(true, "旧库草稿")
        assertEquals("聊天草稿", drafts[false])
        assertEquals("旧库草稿", drafts[true])
        drafts = drafts.edited(false, "")
        assertEquals("旧库草稿", drafts[true])
        assertEquals("", drafts[false])
        assertThrows(MigrationProblem::class.java) { input(prompt = drafts[false]).validate(MIGRATION_MAX_BYTES) }
        drafts = drafts.edited(true, recommended[true])
        assertEquals("旧库推荐", drafts[true])
        assertEquals("", drafts[false])
        drafts = drafts.edited(true, "").edited(false, recommended[false])
        assertEquals("聊天推荐", drafts[false])
        assertEquals("", drafts[true])
        assertEquals("旧库推荐", recommended[true])
    }

    @Test fun eachModeMustHaveAValidTemplate() {
        for (invalid in listOf("\"\"", "33", "null", "\"" + "a".repeat(8001) + "\"")) {
            val json = """{"max_bytes":4194304,"default_prompts":{"chat":"按天","library":$invalid}}"""
            Fixture(200, json).use { peer ->
                assertThrows(MigrationProblem::class.java) { runBlocking { OrbisAtlasMigrationClient(peer.root, token).options() } }
            }
        }
    }

    @Test fun startWithChatBytesAndCancelOnlyThatJob() = runBlocking {
        Fixture(202, result).use { peer ->
            val client = OrbisAtlasMigrationClient(peer.root, token)
            assertEquals(id, client.start(input(), MIGRATION_MAX_BYTES, id).id)
            val json = Json.parseToJsonElement(peer.bodies.single()).jsonObject
            assertFalse(json.toString().contains(token))
            assertFalse(json.toString().contains("old-password"))
            assertEquals("chat", json.bootstrapString("mode"))
            assertEquals("day", json.bootstrapString("group_by"))
            assertTrue(json.getValue("consent").jsonPrimitive.boolean)
            val source = json.getValue("source").jsonObject
            assertTrue(source.getValue("read_consent").jsonPrimitive.boolean)
            assertEquals(raw, Base64.getDecoder().decode(source.bootstrapString("base64")).decodeToString())
            assertEquals("按第一人称整理。", json.getValue("model").jsonObject.bootstrapString("prompt"))
            assertEquals("POST /st/main/v1/st/migration/start Bearer $token", peer.lines.single())
            client.cancel(id)
            assertEquals("""{"request_id":"$id"}""", peer.bodies.last())
            assertEquals("POST /st/main/v1/st/migration/cancel Bearer $token", peer.lines.last())
        }
    }

    @Test fun librarySelectsOneSourceAndKeepsCredentialRolesSeparate() {
        for (kind in listOf("url", "ombre", "ombre_password")) {
            val json = input(kind, true, "json").body(id, MIGRATION_MAX_BYTES)
            assertEquals("library", json.bootstrapString("mode"))
            val source = json.getValue("source").jsonObject
            assertEquals(kind, source.bootstrapString("kind"))
            assertEquals("old-password", source.bootstrapString("key"))
            assertFalse("base64" in source)
            assertFalse(source.toString().contains("fake-model"))
            assertFalse(json.getValue("model").toString().contains("old-password"))
            if (kind == "url") assertEquals("正文", source.bootstrapString("text_field"))
        }
        val zip = input("file", true, "zip").body(id, MIGRATION_MAX_BYTES)
        assertEquals("zip", zip.getValue("source").jsonObject.bootstrapString("format"))
    }

    @Test fun rejectsInvalidSourcesTargetsAndMixedSecretsLocally() {
        for (data in listOf(input("url"), input("unknown", true), input(format = "zip"),
            input(modelUrl = "http://model.invalid"), input(sourceUrl = "https://token@private.invalid", kind = "url", library = true),
            input(key = ""), input(prompt = ""))) {
            assertThrows(MigrationProblem::class.java) { data.validate(MIGRATION_MAX_BYTES) }
        }
        assertThrows(MigrationProblem::class.java) { input().validate(4) }
        for (addr in listOf("http://10.0.0.1", "http://st.invalid", "https://st.invalid/?auth=xxx", "https://st.invalid/v1/../x"))
            assertThrows(MigrationProblem::class.java) { OrbisAtlasMigrationClient(addr, token) }
        assertThrows(MigrationProblem::class.java) { OrbisAtlasMigrationClient("https://st.invalid", "orb_atlas_" + "a".repeat(43)) }
        Fixture(200, result).use {
            val client = OrbisAtlasMigrationClient(it.root, token)
            assertThrows(MigrationProblem::class.java) { runBlocking { client.start(input(key = token), MIGRATION_MAX_BYTES, id) } }
            assertTrue(it.lines.isEmpty())
        }
    }

    @Test fun redirectsAndRetryAfterNeverReplayStartOrLeakKeys() {
        for (code in listOf(307, 408, 503)) Fixture(code, """{"error":"$token"}""").use {
            val client = OrbisAtlasMigrationClient(it.root, token)
            val error = assertThrows(MigrationProblem::class.java) {
                runBlocking { client.start(input(), MIGRATION_MAX_BYTES, id) }
            }
            assertEquals(1, it.lines.size)
            assertFalse(error.toString().contains(token))
        }
    }

    @Test fun wrongRequestOrUnknownPhaseNeverConfirmsAWrite() {
        for (data in listOf(result.replace(id, UUID.randomUUID().toString()), result.replace("running", "accepted"))) {
            Fixture(200, data).use {
                val client = OrbisAtlasMigrationClient(it.root, token)
                assertThrows(MigrationProblem::class.java) { runBlocking { client.cancel(id) } }
            }
        }
    }

    private val capability = """{"max_bytes":268435456,"max_data_bytes":67108864,
        "formats":["auto","zip","db","json","jsonl","txt","md","../unknown"],
        "frontends":["DeepSeek","Operit","Claude"],"ttl_seconds":900}"""
    private val receipt = """{"upload_id":"$id","source_type":"DeepSeek","sessions":[
        {"index":0,"title":"雪","messages":2},{"index":1,"title":"海","messages":1}]}"""
    private val features = ChatPreviewOptions.decode(Json.parseToJsonElement(capability).jsonObject)

    @Test fun serverAdvertisesPreviewAndOnlyKnownUploadFormatsAreUsed() = runBlocking {
        Fixture(200, """{"max_bytes":4194304,"default_prompt":"旧版提示词","chat_preview":$capability}""").use {
            val opts = checkNotNull(OrbisAtlasMigrationClient(it.root, token).options().chatPreview)
            assertEquals(268435456L, opts.maxBytes)
            assertEquals(67108864L, opts.maxDataBytes)
            assertTrue(opts.formats.all { format -> opts.uploadLimit(format) == opts.maxBytes })
            assertEquals(900, opts.ttlSeconds)
            assertEquals(listOf("DeepSeek", "Operit", "Claude"), opts.frontends)
            assertEquals(listOf("auto", "zip", "db", "json", "jsonl", "txt", "md"), opts.formats)
            assertEquals("db", opts.inferFormat("kelivo.sqlite"))
            assertEquals("md", opts.inferFormat("对话.MD"))
            assertEquals("auto", opts.inferFormat("导出"))
        }
    }

    @Test fun archiveDatabaseAndTextLimitsComeFromStAndKeepTheLegacyFallback() = runBlocking {
        val newer = capability.replace("\"max_data_bytes\":67108864",
            """"max_archive_bytes":1073741824,"max_db_bytes":402653184,"max_data_bytes":134217728""")
        Fixture(200, """{"max_bytes":4194304,"default_prompt":"迁入","chat_preview":$newer}""").use {
            val opts = checkNotNull(OrbisAtlasMigrationClient(it.root, token).options().chatPreview)
            assertEquals(268435456L, opts.maxBytes)
            assertEquals(1073741824L, opts.uploadLimit("zip"))
            assertEquals(1073741824L, opts.uploadLimit("auto"))
            assertEquals(402653184L, opts.uploadLimit("db"))
            for (fmt in listOf("json", "jsonl", "txt", "md")) assertEquals(134217728L, opts.uploadLimit(fmt))
            assertEquals("1 GiB", uploadSize(opts.uploadLimit("zip")))
            assertEquals("384 MiB", uploadSize(opts.uploadLimit("db")))
            assertEquals("128 MiB", uploadSize(opts.uploadLimit("json")))
            // Exercise the actual request body length at the new boundary without allocating or sending 1 GiB.
            withChatUpload(1073741824L, opts.uploadLimit("zip"), File("."), { error("not opened yet") }) { body ->
                assertEquals(1073741824L, body.contentLength())
                assertTrue(body.isOneShot())
            }
        }
        val partial = ChatPreviewOptions.decode(Json.parseToJsonElement(
            newer.replace("\"max_db_bytes\":402653184,", "")).jsonObject)
        assertEquals(partial.maxBytes, partial.uploadLimit("db"))
        for (invalid in listOf(newer.replace("1073741824", "0"), newer.replace("402653184", "-1"))) {
            assertThrows(IllegalArgumentException::class.java) {
                ChatPreviewOptions.decode(Json.parseToJsonElement(invalid).jsonObject)
            }
        }
    }

    @Test fun requestsHonorEachAdvertisedLimitForKnownAndUnknownStreams() = runBlocking {
        val tiny = ChatPreviewOptions.decode(Json.parseToJsonElement(capability
            .replace("268435456", "4").replace("\"max_data_bytes\":67108864",
                """"max_archive_bytes":8,"max_db_bytes":6,"max_data_bytes":2""")).jsonObject)
        val cache = Files.createTempDirectory("preview-cache").toFile()
        try {
            Fixture(200, receipt).use { peer ->
                val client = OrbisAtlasMigrationClient(peer.root, token)
                for ((format, limit) in mapOf("auto" to 8, "zip" to 8, "db" to 6, "txt" to 2)) {
                    for (known in listOf(true, false)) {
                        val bytes = "a".repeat(limit).toByteArray()
                        client.preview(tiny, format, if (known) limit.toLong() else null, cache) { bytes.inputStream() }
                        assertEquals(bytes.size.toString(), peer.headers.last().getFirst("Content-Length"))
                        assertEquals("POST /st/main/v1/st/migration/preview/$format Bearer $token", peer.lines.last())
                        assertThrows(MigrationProblem::class.java) {
                            runBlocking {
                                client.preview(tiny, format, if (known) limit + 1L else null, cache) {
                                    check(!known)
                                    ByteArray(limit + 1).inputStream()
                                }
                            }
                        }
                        assertTrue(cache.listFiles()!!.isEmpty())
                    }
                }
                assertEquals(8, peer.lines.size)
            }
        } finally { cache.deleteRecursively() }
    }

    @Test fun unknownLengthStopsOnLowSpaceAndCleansUpOnCancellation() {
        val cache = Files.createTempDirectory("preview-cache").toFile()
        try {
            val lowSpace = object : File(cache.absolutePath) {
                var checks = 0
                override fun getUsableSpace() = if (++checks < 3) Long.MAX_VALUE else 0L
            }
            val bytes = ByteArray(128 * 1024)
            val problem = assertThrows(MigrationProblem::class.java) {
                runBlocking {
                    withChatUpload(null, features.maxBytes, lowSpace, { bytes.inputStream() }) { fail("unexpected upload") }
                }
            }
            assertTrue(problem.message!!.contains("空间不足"))
            assertEquals(3, lowSpace.checks)
            assertTrue(cache.listFiles()!!.isEmpty())
            assertThrows(CancellationException::class.java) {
                runBlocking {
                    withChatUpload<Unit>(null, features.maxBytes, cache, { bytes.inputStream() }) {
                        assertTrue(cache.listFiles()!!.isEmpty())
                        throw CancellationException("stopped")
                    }
                }
            }
            assertTrue(cache.listFiles()!!.isEmpty())
        } finally { cache.deleteRecursively() }
    }

    @Test fun fixedLengthStreamAndUnknownLengthCleanup() = runBlocking {
        val cache = Files.createTempDirectory("preview-cache").toFile()
        val bytes = raw.repeat(5000).toByteArray()
        try {
            Fixture(200, receipt).use { peer ->
                val client = OrbisAtlasMigrationClient(peer.root, token)
                var opens = 0
                for (length in listOf(bytes.size.toLong(), null)) {
                    val preview = client.preview(features, "auto", length, cache) {
                        opens++
                        bytes.inputStream()
                    }
                    assertTrue(cache.listFiles()!!.isEmpty())
                    assertEquals("DeepSeek", preview.sourceType)
                    assertEquals("雪", preview.sessions.first().title)
                    assertTrue(preview.initialSelection.isEmpty())
                    assertEquals(setOf(0, 1), preview.indices)
                    assertEquals("POST /st/main/v1/st/migration/preview/auto Bearer $token", peer.lines.last())
                    assertEquals("application/octet-stream", peer.headers.last().getFirst("Content-Type"))
                    assertEquals(bytes.size.toString(), peer.headers.last().getFirst("Content-Length"))
                    assertNull(peer.headers.last().getFirst("Transfer-Encoding"))
                    assertArrayEquals(bytes, peer.bodies.last().toByteArray())
                }
                assertEquals(2, opens)
                val tiny = ChatPreviewOptions.decode(Json.parseToJsonElement(capability.replace("268435456", "4")).jsonObject)
                for (size in listOf(null, 0L, 5L)) {
                    assertThrows(MigrationProblem::class.java) {
                        runBlocking { client.preview(tiny, "zip", size, cache) { bytes.inputStream() } }
                    }
                    assertTrue(cache.listFiles()!!.isEmpty())
                }
                assertThrows(MigrationProblem::class.java) {
                    runBlocking { client.preview(features, "../start", null, cache) { bytes.inputStream() } }
                }
                assertEquals(2, peer.lines.size)
            }
        } finally { cache.deleteRecursively() }
    }

    @Test fun previewSelectionSendsOnlyIndicesAndSupportsDiscard() = runBlocking {
        val preview = ChatPreview.decode(Json.parseToJsonElement(receipt).jsonObject)
        val single = ChatPreview.decode(Json.parseToJsonElement(
            """{"upload_id":"$id","source_type":"JSON","sessions":[{"index":0,"title":"","messages":1}]}""").jsonObject)
        assertEquals(setOf(0), single.initialSelection)
        for (bad in listOf(input("preview"), input("preview", preview = preview),
            input("preview", preview = preview, selected = setOf(2)),
            input("preview", library = true, preview = preview, selected = setOf(0)))) {
            assertThrows(MigrationProblem::class.java) { bad.validate(MIGRATION_MAX_BYTES) }
        }
        Fixture(200, result).use { peer ->
            val client = OrbisAtlasMigrationClient(peer.root, token)
            client.start(input("preview", preview = preview, selected = setOf(1)), MIGRATION_MAX_BYTES, id)
            val data = Json.parseToJsonElement(peer.bodies.single()).jsonObject
            assertEquals("chat", data.bootstrapString("mode"))
            assertEquals("day", data.bootstrapString("group_by"))
            assertEquals(Json.parseToJsonElement(
                """{"kind":"preview","upload_id":"$id","selected":[1],"read_consent":true}"""), data.getValue("source"))
            assertFalse(data.toString().contains("old-password"))
        }
        Fixture(200, """{"ok":true}""").use { peer ->
            OrbisAtlasMigrationClient(peer.root, token).discard(preview)
            assertEquals("POST /st/main/v1/st/migration/discard Bearer $token", peer.lines.single())
            assertEquals("""{"upload_id":"$id"}""", peer.bodies.single())
        }
    }

    @Test fun malformedPreviewReceiptsAndRejectionsDoNotRetryOrLeaveCopies() {
        val cache = Files.createTempDirectory("preview-cache").toFile()
        try {
            for ((code, json) in listOf(400 to """{"error":"识别失败"}""", 413 to "{}",
                200 to receipt.replace(id, "invalid"), 200 to receipt.replace("\"index\":1", "\"index\":0"),
                200 to receipt.replace("\"messages\":2", "\"messages\":-1"), 307 to "{}")) {
                Fixture(code, json).use { peer ->
                    val client = OrbisAtlasMigrationClient(peer.root, token)
                    val problem = assertThrows(MigrationProblem::class.java) {
                        runBlocking { client.preview(features, "json", null, cache) { raw.byteInputStream() } }
                    }
                    if (code == 400) assertEquals("识别失败", problem.message)
                    if (code == 413) assertTrue(problem.message!!.contains("文件超过"))
                    assertTrue(cache.listFiles()!!.isEmpty())
                    assertEquals(1, peer.lines.size)
                }
            }
        } finally { cache.deleteRecursively() }
    }

    /** Optional integration against an isolated local ST fixture with synthetic model responses. */
    @Test fun localStGatewayImportsBothModesAndSkipsDuplicate() = runBlocking {
        val fixture = System.getenv("ORBIS_MIGRATION_FIXTURE_FILE").orEmpty()
        org.junit.Assume.assumeTrue(fixture.isNotBlank())
        val (address, credential) = java.io.File(fixture).readLines()
        require(Regex("http://127[.]0[.]0[.]1:[0-9]+/?").matches(address))
        val client = OrbisAtlasMigrationClient(address, credential)
        val setup = client.options()
        assertTrue(setup.recommended[false].isNotBlank())
        assertTrue(setup.recommended[true].isNotBlank())
        println("fixture distinct chat/library defaults: ${setup.recommended[false] != setup.recommended[true]}")
        assertFalse(client.status().inProgress)
        val chat = """[
          {"role":"user","content":"昨天我们一起去海边散步。 $id","timestamp":"2026-12-22T07:20:00Z"},
          {"role":"assistant","content":"我记得码头的雪，海水和风。","timestamp":"2026-12-22T07:21:00Z"}
        ]"""
        val library = """[{"id":"$id","content":"我记得一起收养小橘猫的冬夜。 $id","date":"2026-12-21"}]"""
        for ((index, data) in listOf(chat, library, library).withIndex()) {
            val requestId = UUID.randomUUID().toString()
            val source = MigrationInput(index > 0, true, "file", "json", data.toByteArray(), "content",
                "", "", "https://model.example/v1", "fixture", "synthetic-organizer-key", setup.recommended[index > 0])
            assertEquals(requestId, client.start(source, setup.maxBytes, requestId).id)
            val reconnect = OrbisAtlasMigrationClient(address, credential)
            val status = withTimeout(15000) {
                var current = reconnect.status()
                while (current.inProgress) {
                    delay(80)
                    current = reconnect.status()
                }
                current
            }
            println("fixture #$index: ${status.phase}, stored=${status.stored}, skipped=${status.skipped}, failed=${status.failed}, unknown=${status.unknown}")
            assertEquals(requestId, status.id)
            assertEquals(status.error, "done", status.phase)
            assertEquals(0, status.failed + status.unknown)
            assertEquals(if (index == 2) 0 else 1, status.stored)
            assertEquals(if (index == 2) 1 else 0, status.skipped)
        }
        val options = setup.chatPreview
        if (options != null) {
            val chats = """[
                {"id":"skip","current_message_id":1,"messages":[
                  {"id":1,"parent_id":null,"role":"USER","fragments":[{"type":"REQUEST","content":"SKIP-UNSELECTED"}]}]},
                {"id":"keep","current_message_id":2,"messages":[
                  {"id":1,"parent_id":null,"role":"USER","fragments":[{"type":"REQUEST","content":"昨天我们一起去海边散步。预览选择 $id"}]},
                  {"id":2,"parent_id":1,"role":"ASSISTANT","fragments":[{"type":"THINK","content":"SKIP-THINK"},
                   {"type":"RESPONSE","content":"我记得码头的雪，海水和风。"}]}]}
            ]""".toByteArray()
            val cache = Files.createTempDirectory("preview-fixture").toFile()
            try {
                val temporary = client.preview(options, "json", null, cache) { chats.inputStream() }
                assertEquals("DeepSeek", temporary.sourceType)
                client.discard(temporary)
                val preview = client.preview(options, "auto", chats.size.toLong(), cache) { chats.inputStream() }
                assertEquals(listOf(1, 2), preview.sessions.map { it.messages })
                assertTrue(preview.initialSelection.isEmpty())
                assertNotEquals(temporary.uploadId, preview.uploadId)
                val source = MigrationInput(false, false, "preview", "", null, "", "", "",
                    "https://model.example/v1", "fixture", "synthetic-organizer-key",
                    setup.recommended[false], preview, setOf(1))
                val requestId = UUID.randomUUID().toString()
                val result = withTimeout(15000) {
                    var current = client.start(source, setup.maxBytes, requestId)
                    while (current.inProgress) {
                        delay(80)
                        current = client.status()
                    }
                    current
                }
                println("fixture preview: ${preview.sourceType}, sessions=${preview.sessions.size}, selected=1, stored=${result.stored}")
                assertEquals(requestId, result.id)
                assertEquals(result.error, "done", result.phase)
                assertEquals(1, result.total)
                assertEquals(1, result.stored)
                assertEquals(0, result.failed + result.unknown)
                assertTrue(cache.listFiles()!!.isEmpty())
            } finally { cache.deleteRecursively() }
        }
    }
}
