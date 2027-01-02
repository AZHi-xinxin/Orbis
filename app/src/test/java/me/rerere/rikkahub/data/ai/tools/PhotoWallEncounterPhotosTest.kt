package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.encounter.*
import me.rerere.rikkahub.data.orbis.spaces.OrbisCompanionSpacesStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import java.util.Base64
import java.util.UUID

class PhotoWallEncounterPhotosTest {
    @get:Rule val temp = TemporaryFolder()
    private val owner = UUID.randomUUID().toString()
    private val chat = UUID.randomUUID().toString()
    private val session = "encounter:$owner"
    private val host = EncounterConversationHost.createForTest(dispatchWake = { _, _, _, _, _ -> })
    private val store by lazy { OrbisCompanionSpacesStore(File(temp.root, "orbis-companion-spaces/$owner")) }
    private val bytes by lazy {
        System.getenv("ORBIS_ENCOUNTER_JPEG_FIXTURE")?.let { File(it).readBytes() } ?: run {
            val image = BufferedImage(320, 320, BufferedImage.TYPE_INT_RGB)
            val random = java.util.Random(42)
            for (x in 0 until 320) for (y in 0 until 320) image.setRGB(x, y, random.nextInt())
            ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
        }
    }
    private fun bounds(data: ByteArray) = ImageIO.read(data.inputStream()).let { it.width to it.height }
    private var current = true
    private var id = "vow:1234"
    private val ticket = "ticket-only-in-webview"
    private val requests = mutableListOf<String>()
    private var change: suspend (String, JsonObject) -> JsonObject = { _, result -> result }
    private val bridge = object : EncounterWebBridge {
        override val isAlive get() = true
        override suspend fun invokeCompanion(toolName: String, args: JsonObject, timeoutMs: Long): JsonObject {
            if (toolName == ENCOUNTER_TOOL_JOIN) return buildJsonObject { put("ok", true) }
            assertEquals("__orbis_wall", toolName)
            assertEquals(JsonPrimitive(EncounterPolicy.deriveOpaqueAssistantId(owner)), args["assistant"])
            assertEquals(JsonPrimitive("123456"), args["room"])
            assertFalse(args.toString().contains(owner))
            val action = args.getValue("action").jsonPrimitive.content
            requests += action
            val result = buildJsonObject {
                put("ok", true)
                when (action) {
                    "list" -> put("photos", buildJsonArray {
                        add(buildJsonObject { put("id", id); put("name", "婚礼合照") })
                    })
                    "prepare" -> {
                        assertEquals(JsonPrimitive(id), args["id"])
                        put("ticket", ticket); put("id", id); put("name", "婚礼合照")
                        put("bytes", bytes.size); put("mime", "image/jpeg")
                    }
                    "part" -> {
                        assertEquals(JsonPrimitive(ticket), args["ticket"])
                        val offset = args.getValue("offset").jsonPrimitive.int
                        val slice = bytes.copyOfRange(offset, minOf(bytes.size, offset + 24_576))
                        put("offset", offset)
                        put("data", Base64.getEncoder().encodeToString(slice))
                    }
                    "release" -> assertEquals(JsonPrimitive(ticket), args["ticket"])
                    else -> error("Unknown action")
                }
            }
            val wire = buildJsonObject { put("type", "call_result"); put("reqId", "x"); put("result", result) }
            val inbound = EncounterPolicy.parseIncomingBridgeMessage(wire.toString()) as EncounterBridgeIncomingMessage.CallResult
            return change(action, inbound.result)
        }
    }

    private suspend fun join() {
        host.attachBridge(session, bridge)
        host.openOrBind(session, owner, "伙伴", chat, "测试对话")
        host.callTool(owner, chat, ENCOUNTER_TOOL_JOIN, buildJsonObject { put("room", "123456") })
        assertNotNull(host.currentSeatedBinding(owner, chat))
    }

    private fun tool(assistantId: String = owner, conversationId: String = chat, readBounds: (ByteArray) -> Pair<Int, Int> = ::bounds) =
        createOrbisCompanionSpaceTools(encounterPhotos = PhotoWallEncounterPhotos(
            host, assistantId, conversationId, { current }, readBounds,
        )) { store }.single { it.name == "orbis_photo_wall" }

    private val list = buildJsonObject { put("action", "encounter_photos") }
    private fun save(code: String, note: String = "", album: String = "default") = buildJsonObject {
        put("action", "save_encounter"); put("image_code", code); put("text", note); put("album_id", album)
    }

    private suspend fun runTool(args: JsonObject, target: me.rerere.ai.core.Tool = tool()): JsonObject {
        val out = (target.execute(args).single() as UIMessagePart.Text).text
        assertFalse(out.contains(ticket) || out.contains(id) || out.contains(owner) || out.contains(chat))
        assertFalse(out.contains("base64") || out.contains("/9j/"))
        return Json.parseToJsonElement(out).jsonObject
    }

    private suspend fun code(): String {
        val row = runTool(list).getValue("items").jsonArray.single().jsonObject
        assertEquals(setOf("image_code", "name"), row.keys)
        assertEquals(JsonPrimitive("婚礼合照"), row["name"])
        return row.getValue("image_code").jsonPrimitive.content
    }

    @Test fun approvedSaveChunksExactlyOnceAndRetainsOriginalAlbumAndNote() = runBlocking {
        join()
        val album = store.createAlbum("我们的婚礼")
        val code = code()
        assertFalse(tool().needsApproval(list))
        assertTrue(tool().needsApproval(save(code)))
        assertEquals(listOf("list"), requests)
        val first = runTool(save(code, "礼成", album.id))
        assertEquals(JsonPrimitive(false), first["already_saved"])
        val partCount = (bytes.size + 24_575) / 24_576
        assertTrue(partCount > 1)
        assertEquals(listOf("list", "list", "prepare") + List(partCount) { "part" } + "release", requests)
        id = "same-photo-different-id"
        val second = runTool(save(code(), "另一条备注"))
        assertEquals(first["id"], second["id"])
        assertEquals(JsonPrimitive(true), second["already_saved"])
        val photo = store.snapshot().photos.single()
        assertEquals("礼成", photo.note)
        assertEquals(album.id, photo.albumId)
        assertArrayEquals(bytes, store.imageBytes(photo.mediaId).second)
    }

    @Test fun requiresSeatedOwnerCurrentConversationAndExistingAlbum() = runBlocking {
        assertEquals(JsonPrimitive(false), runTool(list)["ok"])
        join()
        assertEquals(JsonPrimitive(false), runTool(list, tool(assistantId = "other"))["ok"])
        assertEquals(JsonPrimitive(false), runTool(list, tool(conversationId = "other"))["ok"])
        assertTrue(requests.isEmpty())
        val code = code()
        assertEquals(JsonPrimitive(false), runTool(save(code, album = "missing"))["ok"])
        assertEquals(JsonPrimitive(false), runTool(save(code, "x".repeat(10001)))["ok"])
        assertEquals(JsonPrimitive(false), runTool(JsonObject(save(code) + ("room" to JsonPrimitive("000001"))))["ok"])
        id = "replaced"
        assertEquals(JsonPrimitive(false), runTool(save(code))["ok"])
        current = false
        assertEquals(JsonPrimitive(false), runTool(list)["ok"])
        assertFalse(requests.contains("prepare"))
        assertTrue(store.snapshot().photos.isEmpty())
    }

    @Test fun invalidTicketMetadataAndChunksReleaseWithoutStoring() = runBlocking {
        join()
        val code = code()
        for ((action, key, value) in listOf(
            Triple("prepare", "bytes", JsonPrimitive(2 * 1024 * 1024 + 1)),
            Triple("prepare", "mime", JsonPrimitive("image/png")),
            Triple("prepare", "id", JsonPrimitive("unlisted")),
            Triple("part", "offset", JsonPrimitive(24_576)),
            Triple("part", "data", JsonPrimitive("****".repeat(8192))),
            Triple("part", "data", JsonPrimitive("AAAA")),
        )) {
            change = { op, res -> if (op == action) JsonObject(res + (key to value)) else res }
            requests.clear()
            assertEquals(JsonPrimitive(false), runTool(save(code))["ok"])
            assertEquals("release", requests.last())
            assertTrue(store.snapshot().media.isEmpty())
        }
    }

    @Test fun staleConversationAndReplacedBridgeDiscardInFlightPixels() = runBlocking {
        join()
        val code = code()
        assertEquals(JsonPrimitive(false), runTool(save(code), tool { current = false; bounds(it) })["ok"])
        current = true
        change = { op, res ->
            if (op == "part") host.detachBridge(session, bridge)
            res
        }
        assertEquals(JsonPrimitive(false), runTool(save(code))["ok"])
        assertTrue(store.snapshot().media.isEmpty())
    }

    @Test fun jpegEnvelopeRejectsTruncationConcatenationMetadataAndWrongSize() {
        validateEncounterJpeg(bytes, ::bounds)
        val exif = bytes.copyOfRange(0, 2) + byteArrayOf(-1, 0xe1.toByte(), 0, 2) + bytes.copyOfRange(2, bytes.size)
        val oversized = bytes.clone()
        val frame = (0 until bytes.size - 9).first { bytes[it] == (-1).toByte() && bytes[it + 1] == 0xc0.toByte() }
        oversized[frame + 7] = 0x06
        oversized[frame + 8] = 0x41 // 1601 px
        for (bad in listOf(bytes.copyOf(bytes.size - 2), bytes + bytes, exif, oversized, ByteArray(16))) {
            assertThrows(IllegalArgumentException::class.java) { validateEncounterJpeg(bad) { fail(); 0 to 0 } }
        }
        assertThrows(IllegalArgumentException::class.java) { validateEncounterJpeg(bytes) { 1 to 1 } }
    }

    @Test fun seatLossBetweenMediaAndPhotoWritesReclaimsUnreferencedCopy() {
        var checks = 0
        assertThrows(IllegalStateException::class.java) {
            store.importEncounterPhoto(bytes, "纪念", null) { check(++checks == 1) { "space_encounter_seat" } }
        }
        assertEquals(2, checks)
        assertTrue(store.snapshot().media.isEmpty())
        assertTrue(store.snapshot().photos.isEmpty())
    }

    @Test fun oldPageAndPageErrorsRemainLocal() = runBlocking {
        join()
        change = { _, _ -> buildJsonObject { put("ok", false); put("说明", ticket) } }
        assertEquals(JsonPrimitive(false), runTool(list)["ok"])
        change = { _, _ -> buildJsonObject { put("ok", true) } }
        assertEquals(JsonPrimitive(false), runTool(list)["ok"])
        change = { _, _ -> error(ticket) }
        assertEquals(JsonPrimitive(false), runTool(list)["ok"])
    }

    @Test fun cancellationReleasesTicketAndSingleTransferSlotAcrossToolInstances() = runBlocking {
        join()
        val code = code()
        val firstPart = CompletableDeferred<Unit>()
        change = { op, res ->
            if (op == "part") { firstPart.complete(Unit); awaitCancellation() }
            res
        }
        val pending = async { runTool(save(code)) }
        withTimeout(5_000) { firstPart.await() }
        assertEquals(JsonPrimitive(false), runTool(save(code))["ok"])
        pending.cancelAndJoin()
        assertEquals("release", requests.last())
        assertTrue(store.snapshot().media.isEmpty())
        change = { _, res -> res }
        assertEquals(JsonPrimitive(true), runTool(save(code))["ok"])
    }
}
