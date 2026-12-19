package me.rerere.rikkahub.data.orbis.market

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.plugins.PluginRepository
import me.rerere.rikkahub.data.orbis.theme.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream

class CreationAvatarFrameTest {
    @get:Rule val temporary = TemporaryFolder()

    /** Pure-JVM PNG/JPEG/WebP header parser (real width/height/mime without Android BitmapFactory). */
    private val realImageInspect: (ByteArray) -> CreationImageInfo = { bytes ->
        when {
            bytes.size >= 24 &&
                bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() -> {
                val buf = ByteBuffer.wrap(bytes, 16, 8)
                CreationImageInfo(buf.int, buf.int, "image/png")
            }
            bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> {
                val img = javax.imageio.ImageIO.read(bytes.inputStream()) ?: error("invalid_jpeg")
                CreationImageInfo(img.width, img.height, "image/jpeg")
            }
            bytes.size >= 30 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> {
                val chunk = String(bytes, 12, 4, Charsets.US_ASCII)
                when (chunk) {
                    "VP8X" -> {
                        val w = 1 + ((bytes[24].toInt() and 0xFF) or ((bytes[25].toInt() and 0xFF) shl 8) or ((bytes[26].toInt() and 0xFF) shl 16))
                        val h = 1 + ((bytes[27].toInt() and 0xFF) or ((bytes[28].toInt() and 0xFF) shl 8) or ((bytes[29].toInt() and 0xFF) shl 16))
                        CreationImageInfo(w, h, "image/webp")
                    }
                    "VP8L" -> {
                        val b0 = bytes[21].toInt() and 0xFF
                        val b1 = bytes[22].toInt() and 0xFF
                        val b2 = bytes[23].toInt() and 0xFF
                        val b3 = bytes[24].toInt() and 0xFF
                        val w = 1 + (b0 or ((b1 and 0x3F) shl 8))
                        val h = 1 + ((b1 shr 6) or (b2 shl 2) or ((b3 and 0x0F) shl 10))
                        CreationImageInfo(w, h, "image/webp")
                    }
                    else -> {
                        val w = ((bytes[26].toInt() and 0xFF) or ((bytes[27].toInt() and 0xFF) shl 8)) and 0x3FFF
                        val h = ((bytes[28].toInt() and 0xFF) or ((bytes[29].toInt() and 0xFF) shl 8)) and 0x3FFF
                        CreationImageInfo(w, h, "image/webp")
                    }
                }
            }
            else -> error("unsupported_test_image")
        }
    }

    private fun library(owner: String = "owner") = CreationLocalLibrary(
        File(temporary.root, "orbis-creations/$owner"),
        ThemeRepository(File(temporary.root, "orbis-themes/$owner")),
        PluginRepository(File(temporary.root, "orbis-plugins/$owner")),
        realImageInspect,
    )

    private fun source(version: Int = 1, id: String = "avatar_frame", sha: String = "1".repeat(64)) =
        CreationSourceRef(
            "12345678-1234-4234-8234-123456789abc",
            version,
            id,
            sha,
            "CM000099",
            "human:12345678-1234-4234-8234-123456789abc",
        )

    @Test
    fun avatarFramePackageImportLocalReadAndJournalRoundTrip() {
        val lib = library("roundtrip")
        val pngBytes = transparentPng(128, 128, 3)
        val assetName = lib.themes.importAsset(pngBytes, "png")
        val frame = ThemeAvatarFrame(
            asset = assetName,
            drawing = ORBIS_BUILTIN_AVATAR_FRAME_PRESETS.first().frame.drawing,
            motion = ThemeMotion(
                durationMs = 5000,
                alternate = true,
                frames = listOf(ThemeKeyframe(0f, scale = 0.98f), ThemeKeyframe(1f, scale = 1.03f)),
            ),
            scale = 1.48f,
            shape = "circle",
        )
        lib.themes.setStandaloneAvatarFrame("assistant", frame)

        val candidate = lib.candidates().first { it.kind == "avatar_frame" && it.id == "standalone:assistant" }
        val meta = CreationMetadata("浮光双层头像框", "透明图素叠动态矢量圈", "CC0-1.0", "", CreationProvenance("original", "原创"))
        val prepared = lib.prepareCandidate(candidate, meta)
        assertEquals("avatar_frame", prepared.kind)
        assertEquals(setOf("avatar_frame.json", "assets/$assetName"), prepared.archive.files.keys)
        assertEquals(frame, prepared.avatarFrame)

        // Submission journal accepts avatar_frame kind
        val journal = CreationSubmissionJournal(File(temporary.root, "journal"), "12345678-1234-4234-8234-123456789abc")
        val pending = journal.begin(
            prepared.packageFile,
            prepared.sha256,
            prepared.title,
            prepared.kind,
            "human:12345678-1234-4234-8234-123456789abc",
            null,
            null,
        )
        assertEquals("avatar_frame", pending["kind"]?.jsonPrimitive?.content)

        // Import into a fresh assistant library simulating market download (requesting itemId = "avatar_frame")
        val receiver = library("receiver")
        val downloaded = receiver.prepareDownloaded(
            prepared.manifest,
            prepared.archive.files,
            setOf("avatar_frame"),
            source(id = "avatar_frame", sha = prepared.sha256),
        )
        val importer = CreationImporter(receiver)
        val imported = importer.importNew(importer.inspect(downloaded))
        assertEquals(frame, imported.avatarFrame)
        assertEquals(listOf(assetName), imported.assetNames)
        assertTrue(receiver.themes.asset(assetName).isFile)

        // AI local_catalog + local_read returns avatar_frame definition AND base64 image preview
        val localAccess = CreationMarketLocalAccess(receiver, enabled = { true })
        val catalogParts = localAccess.execute(
            parseCreationMarketRequest(buildJsonObject { put("action", "local_catalog"); put("kind", "avatar_frame") }),
            supportsImages = true,
        )
        val catalogJson = Json.parseToJsonElement((catalogParts.single() as UIMessagePart.Text).text).jsonObject
        val row = catalogJson["items"]!!.jsonArray.single().jsonObject
        val installId = row["installation_id"]!!.jsonPrimitive.content
        val snapshot = row["expected_snapshot"]!!.jsonPrimitive.content

        val readParts = localAccess.execute(
            parseCreationMarketRequest(
                buildJsonObject {
                    put("action", "local_read")
                    put("installation_id", installId)
                    put("expected_snapshot", snapshot)
                },
            ),
            supportsImages = true,
        )
        assertEquals(2, readParts.size)
        val detailJson = Json.parseToJsonElement((readParts[0] as UIMessagePart.Text).text).jsonObject
        assertEquals(assetName, detailJson["asset"]?.jsonPrimitive?.content)
        assertEquals(true, detailJson["preview_attached"]?.jsonPrimitive?.boolean)
        assertTrue((readParts[1] as UIMessagePart.Image).url.startsWith("data:image/png;base64,"))

        // Parameter parser accepts download item_id=avatar_frame and catalog kind=avatar_frame
        val dlReq = parseCreationMarketRequest(
            buildJsonObject {
                put("action", "download")
                put("creation_id", "12345678-1234-4234-8234-123456789abc")
                put("version", 1)
                put("item_id", "avatar_frame")
            },
        )
        assertEquals("avatar_frame", dlReq.itemId)
        val catReq = parseCreationMarketRequest(buildJsonObject { put("action", "catalog"); put("kind", "avatar_frame") })
        assertEquals("avatar_frame", catReq.kind)
    }

    @Test
    fun avatarFrameRejectsUnreferencedImageInPackage() {
        val pngBytes = transparentPng(32, 32, 7)
        val pngHash = creationSha(pngBytes)
        val frameBytes = themeJson.encodeToString(ORBIS_BUILTIN_AVATAR_FRAME_PRESETS.first().frame).toByteArray()
        val manifest = CreationManifest(
            kind = "avatar_frame",
            title = "非法附带多余图",
            summary = "矢量框不允许附带未引用的 P001",
            license = "CC0-1.0",
            attribution = "",
            provenance = CreationProvenance("original", "test"),
            tags = listOf("test"),
            items = listOf(
                CreationItem("avatar_frame", "头像框", "avatar_frame", "avatar_frame.json", creationSha(frameBytes), frameBytes.size, "application/json"),
                CreationItem("P001", "多余图", "image", "assets/$pngHash.png", pngHash, pngBytes.size, "image/png"),
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            CreationArchive(manifest, mapOf("avatar_frame.json" to frameBytes, "assets/$pngHash.png" to pngBytes)).validate(realImageInspect)
        }
    }

    @Test
    fun avatarFrameRejectsNonP001ImageIdAndLocalThemeImportRecognizesNewFields() {
        val pngBytes = transparentPng(32, 32, 5)
        val pngHash = creationSha(pngBytes)
        val frame = ThemeAvatarFrame(asset = "$pngHash.png", scale = 1.42f)
        val frameBytes = themeJson.encodeToString(frame).toByteArray()
        val manifestWithP002 = CreationManifest(
            kind = "avatar_frame",
            title = "非法编号 P002",
            summary = "头像框唯一图片必须为 P001",
            license = "CC0-1.0",
            attribution = "",
            provenance = CreationProvenance("original", "test"),
            tags = listOf("test"),
            items = listOf(
                CreationItem("avatar_frame", "头像框", "avatar_frame", "avatar_frame.json", creationSha(frameBytes), frameBytes.size, "application/json"),
                CreationItem("P002", "图素", "image", "assets/$pngHash.png", pngHash, pngBytes.size, "image/png"),
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            CreationArchive(manifestWithP002, mapOf("avatar_frame.json" to frameBytes, "assets/$pngHash.png" to pngBytes)).validate(realImageInspect)
        }

        val minimalWithProcessCard = """{"name":"折叠框极简识别测试","processCard":{"style":"frosted","opacity":0.7,"radius":14}}"""
        val parsed1 = parseLocalThemeFile(minimalWithProcessCard.toByteArray(), realImageInspect)
        assertTrue(parsed1 is LocalThemeFile.Design)
        assertEquals("frosted", (parsed1 as LocalThemeFile.Design).body.processCard?.style)

        val minimalWithFrames = """{"name":"头像框极简识别测试","avatarFrames":{"assistant":${themeJson.encodeToString(ORBIS_BUILTIN_AVATAR_FRAME_PRESETS.first().frame)}}}"""
        val parsed2 = parseLocalThemeFile(minimalWithFrames.toByteArray(), realImageInspect)
        assertTrue(parsed2 is LocalThemeFile.Design)
        assertNotNull((parsed2 as LocalThemeFile.Design).body.avatarFrames?.assistant)
    }

    @Test
    fun releaseCandidateCatalogZipsAllDecodeAndImportWhenConfigured() {
        val dirPath = System.getenv("ORBIS_AVATAR_FRAME_CANDIDATES_DIR")?.takeIf { it.isNotBlank() }
        assumeTrue("Set ORBIS_AVATAR_FRAME_CANDIDATES_DIR to verify release candidates", dirPath != null)
        val root = File(dirPath!!)
        assertTrue("Candidates dir must exist: $root", root.isDirectory)

        val indexFile = File(root, "index.json")
        assertTrue("index.json must exist in $root", indexFile.isFile)
        val indexBytes = indexFile.readBytes()
        val indexSha = creationSha(indexBytes)
        val indexEntries = Json.parseToJsonElement(indexBytes.toString(Charsets.UTF_8)).jsonArray
        assertEquals("Expected exactly 60 entries in index.json", 60, indexEntries.size)

        var themeCount = 0
        var frameCount = 0
        var previewCount = 0
        val receiptItems = mutableListOf<JsonObject>()

        for ((idx, elem) in indexEntries.withIndex()) {
            val entry = elem.jsonObject
            val folder = entry["folder"]!!.jsonPrimitive.content
            val fileName = entry["file"]!!.jsonPrimitive.content
            val expectedKind = entry["kind"]!!.jsonPrimitive.content
            val expectedSha = entry["sha256"]!!.jsonPrimitive.content
            val expectedBytes = entry["bytes"]!!.jsonPrimitive.long
            val expectedItems = entry["items"]!!.jsonArray.map { it.jsonPrimitive.content }

            val zipFile = File(File(root, folder), fileName)
            assertTrue("Missing indexed zip $folder/$fileName", zipFile.isFile)
            val bytes = zipFile.readBytes()
            assertEquals("Byte length mismatch for $folder/$fileName", expectedBytes, bytes.size.toLong())
            assertEquals("SHA-256 mismatch for $folder/$fileName", expectedSha, creationSha(bytes))

            val decoded = try {
                decodeCreationPackage(bytes, realImageInspect)
            } catch (e: Exception) {
                throw AssertionError("Failed to decode $folder/$fileName: ${e.message}", e)
            }
            assertEquals("Kind mismatch for $folder/$fileName", expectedKind, decoded.manifest.kind)
            assertEquals("Item IDs mismatch for $folder/$fileName", expectedItems, decoded.manifest.items.map { it.id })

            val preview = checkNotNull(decoded.manifest.preview) { "Missing cover preview.png in $folder/$fileName" }
            val previewBytes = checkNotNull(decoded.files["preview.png"]) { "Missing preview.png bytes in $folder/$fileName" }
            val previewInfo = realImageInspect(previewBytes)
            assertEquals("image/png", previewInfo.mediaType)
            assertEquals(preview.sha256, creationSha(previewBytes))
            previewCount++

            val primaryItemId = when (expectedKind) {
                "theme" -> { themeCount++; "theme" }
                "avatar_frame" -> { frameCount++; "avatar_frame" }
                else -> throw AssertionError("Unexpected kind $expectedKind in $fileName")
            }
            val targetLib = library("cand_$idx")
            val prepared = targetLib.prepareDownloaded(
                decoded.manifest.json(),
                decoded.files.filterKeys { it != "preview.png" },
                setOf(primaryItemId),
                source(version = 1, id = primaryItemId, sha = expectedSha),
            )
            val importer = CreationImporter(targetLib)
            val imported = importer.importNew(importer.inspect(prepared))
            assertFalse(imported.applied)
            assertFalse(imported.enabled)
            if (expectedKind == "avatar_frame") {
                val frame = checkNotNull(imported.avatarFrame) { "Missing avatarFrame in $fileName" }
                frame.asset?.let { asset ->
                    assertTrue("Missing asset $asset for $fileName", targetLib.themes.asset(asset).isFile)
                }
            } else {
                val themeId = checkNotNull(imported.themeId) { "Missing themeId in $fileName" }
                val body = targetLib.themes.snapshot().entries.single { it.id == themeId }.draft!!
                assertNotNull("Expected processCard on $fileName", body.processCard)
                body.assets.forEach { asset ->
                    assertTrue("Missing theme asset $asset for $fileName", targetLib.themes.asset(asset).isFile)
                }
            }
            receiptItems += buildJsonObject {
                put("folder", folder)
                put("file", fileName)
                put("kind", expectedKind)
                put("package_sha256", expectedSha)
                put("bytes", expectedBytes)
                put("preview_sha256", preview.sha256)
                put("preview_width", previewInfo.width)
                put("preview_height", previewInfo.height)
                put("import_status", imported.status)
                put("installation_fingerprint", imported.installations.single().fingerprint)
            }
        }
        assertEquals("Expected 36 theme zips (12 full + 24 dialogue)", 36, themeCount)
        assertEquals("Expected 24 avatar_frame zips", 24, frameCount)
        assertEquals("Expected 60 verified preview covers", 60, previewCount)

        System.getenv("ORBIS_AVATAR_FRAME_RECEIPT_FILE")?.takeIf { it.isNotBlank() }?.let { receiptPath ->
            val receiptFile = File(receiptPath).apply { parentFile?.mkdirs() }
            val receiptJson = buildJsonObject {
                put("index_sha256", indexSha)
                put("total_verified", receiptItems.size)
                put("theme_count", themeCount)
                put("avatar_frame_count", frameCount)
                put("previews_verified", previewCount)
                put("items", JsonArray(receiptItems))
            }
            receiptFile.writeText(Json { prettyPrint = true }.encodeToString(receiptJson))
        }
    }

    @Test
    fun customThemeSuiteImportAndReexportWhenConfigured() {
        val dirPath = System.getenv("ORBIS_THEME_SUITE_DIR")?.takeIf { it.isNotBlank() }
        assumeTrue("Set ORBIS_THEME_SUITE_DIR to verify suite import + re-export", dirPath != null)
        val root = File(dirPath!!)
        assertTrue("Suite dir must exist: $root", root.isDirectory)

        val indexFile = File(root, "index.json")
        assertTrue("index.json must exist", indexFile.isFile)
        val indexBytes = indexFile.readBytes()
        val indexSha = creationSha(indexBytes)
        val entries = Json.parseToJsonElement(indexBytes.toString(Charsets.UTF_8)).jsonArray
        assertEquals(4, entries.size)

        val receiptItems = mutableListOf<JsonObject>()
        for ((idx, elem) in entries.withIndex()) {
            val entry = elem.jsonObject
            val relFile = entry["file"]!!.jsonPrimitive.content
            val expectedKind = entry["kind"]!!.jsonPrimitive.content
            val expectedSha = entry["sha256"]!!.jsonPrimitive.content
            val expectedBytes = entry["bytes"]!!.jsonPrimitive.long
            val expectedItems = entry["items"]!!.jsonArray.map { it.jsonPrimitive.content }

            val zipFile = File(root, relFile)
            assertTrue("Missing $relFile", zipFile.isFile)
            val bytes = zipFile.readBytes()
            assertEquals("Bytes mismatch for $relFile", expectedBytes, bytes.size.toLong())
            assertEquals("SHA-256 mismatch for $relFile", expectedSha, creationSha(bytes))

            // 1. Decode original ZIP with real PNG/JPEG/WebP bounds check
            val decoded = decodeCreationPackage(bytes, realImageInspect)
            assertEquals(expectedKind, decoded.manifest.kind)
            assertEquals(expectedItems, decoded.manifest.items.map { it.id })

            // 2. Import via CreationImporter (market download path)
            val targetLib = library("suite_$idx")
            val primaryItemId = if (expectedKind == "theme") "theme" else "avatar_frame"
            val prepared = targetLib.prepareDownloaded(
                decoded.manifest.json(),
                decoded.files.filterKeys { it != "preview.png" },
                setOf(primaryItemId),
                source(version = 1, id = primaryItemId, sha = expectedSha),
            )
            val importer = CreationImporter(targetLib)
            val imported = importer.importNew(importer.inspect(prepared))
            assertFalse(imported.applied)
            assertFalse(imported.enabled)

            // 3. Also verify LocalThemeFile / LocalThemeDesignImport for theme ZIPs
            var localThemeImportSavedId: String? = null
            if (expectedKind == "theme") {
                val localThemeLib = library("suite_local_$idx")
                val parsedLocal = parseLocalThemeFile(bytes, realImageInspect)
                assertTrue(parsedLocal is LocalThemeFile.Design)
                val design = parsedLocal as LocalThemeFile.Design
                localThemeImportSavedId = LocalThemeDesignImport(design, localThemeLib.themes) { localThemeLib }.save()
                val savedLocal = localThemeLib.themes.snapshot().entries.single { it.id == localThemeImportSavedId }.draft!!
                assertEquals(design.body.assets.toSet(), savedLocal.assets.toSet())
            }

            // 4. Re-export via prepareCandidate and verify round-trip fidelity + strict schema compatibility
            val candidate = targetLib.candidates().first {
                it.kind == expectedKind && (if (expectedKind == "theme") it.id == imported.themeId else true)
            }
            val reexported = targetLib.prepareCandidate(candidate, decoded.manifest.metadata())
            val redecoded = decodeCreationPackage(reexported.packageFile.readBytes(), realImageInspect)
            assertEquals(expectedKind, redecoded.manifest.kind)

            val details = buildJsonObject {
                put("file", relFile)
                put("kind", expectedKind)
                put("source_sha256", expectedSha)
                put("source_bytes", expectedBytes)
                put("has_preview", decoded.manifest.preview != null)
                put("import_status", imported.status)
                put("installation_fingerprint", imported.installations.single().fingerprint)
                put("reexported_sha256", reexported.sha256)
                put("reexported_bytes", reexported.packageFile.length())
                put("reexported_item_ids", JsonArray(redecoded.manifest.items.map { JsonPrimitive(it.id) }))
                if (expectedKind == "theme") {
                    val savedBody = targetLib.themes.snapshot().entries.single { it.id == imported.themeId }.draft!!
                    val reTheme = checkNotNull(redecoded.theme)
                    val reThemeRaw = redecoded.files.getValue("theme.json").toString(Charsets.UTF_8)
                    assertEquals(savedBody.assets.toSet(), reTheme.assets.toSet())
                    assertEquals(savedBody.bubbles.assistant.imageFrame, reTheme.bubbles.assistant.imageFrame)
                    assertEquals(savedBody.bubbles.user.imageFrame, reTheme.bubbles.user.imageFrame)
                    assertEquals(savedBody.bubbles.assistant.drawing?.layers?.size, reTheme.bubbles.assistant.drawing?.layers?.size)
                    assertEquals(savedBody.bubbles.assistant.stickers.size, reTheme.bubbles.assistant.stickers.size)
                    assertEquals(savedBody.avatarFrames, reTheme.avatarFrames)
                    assertEquals(savedBody.processCard, reTheme.processCard)
                    if (savedBody.avatarFrames == null) {
                        assertFalse("Compat theme re-export must omit avatarFrames key", reThemeRaw.contains("avatarFrames"))
                    }
                    if (savedBody.processCard == null) {
                        assertFalse("Compat theme re-export must omit processCard key", reThemeRaw.contains("processCard"))
                    }
                    put("local_theme_import_ok", localThemeImportSavedId != null)
                    put("assets_count", reTheme.assets.size)
                    put("assistant_nine_slice", reTheme.bubbles.assistant.imageFrame?.mode == "nineSlice")
                    put("user_nine_slice", reTheme.bubbles.user.imageFrame?.mode == "nineSlice")
                    put("assistant_drawing_layers", reTheme.bubbles.assistant.drawing?.layers?.size ?: 0)
                    put("user_drawing_layers", reTheme.bubbles.user.drawing?.layers?.size ?: 0)
                    put("assistant_stickers_count", reTheme.bubbles.assistant.stickers.size)
                    put("assistant_sticker_has_travel", reTheme.bubbles.assistant.stickers.firstOrNull()?.travel != null)
                    put("has_avatar_frames", reTheme.avatarFrames != null)
                    put("has_process_card", reTheme.processCard != null)
                    put("compat_omits_new_keys", !reThemeRaw.contains("avatarFrames") && !reThemeRaw.contains("processCard"))
                } else {
                    val importedFrame = checkNotNull(imported.avatarFrame)
                    val reFrame = checkNotNull(redecoded.avatarFrame)
                    assertEquals(importedFrame, reFrame)
                    assertEquals(listOf("avatar_frame", "P001"), redecoded.manifest.items.map { it.id })
                    val local = CreationMarketLocalAccess(targetLib, enabled = { true })
                    val cat = Json.parseToJsonElement(
                        (local.execute(parseCreationMarketRequest(buildJsonObject { put("action", "local_catalog"); put("kind", "avatar_frame") }), true).single() as UIMessagePart.Text).text,
                    ).jsonObject
                    val row = cat["items"]!!.jsonArray.single().jsonObject
                    val readParts = local.execute(
                        parseCreationMarketRequest(buildJsonObject {
                            put("action", "local_read")
                            put("installation_id", row["installation_id"]!!.jsonPrimitive.content)
                            put("expected_snapshot", row["expected_snapshot"]!!.jsonPrimitive.content)
                        }),
                        supportsImages = true,
                    )
                    assertEquals(2, readParts.size)
                    put("asset", reFrame.asset ?: "")
                    put("scale", reFrame.scale)
                    put("shape", reFrame.shape)
                    put("drawing_layers", reFrame.drawing?.layers?.size ?: 0)
                    put("ai_local_read_image_attached", readParts.size == 2)
                }
            }
            receiptItems += details
        }

        System.getenv("ORBIS_THEME_SUITE_RECEIPT_FILE")?.takeIf { it.isNotBlank() }?.let { path ->
            val out = File(path).apply { parentFile?.mkdirs() }
            val receiptJson = buildJsonObject {
                put("index_sha256", indexSha)
                put("total_verified", receiptItems.size)
                put("items", JsonArray(receiptItems))
            }
            out.writeText(Json { prettyPrint = true }.encodeToString(receiptJson))
        }
    }

    @Test
    fun crossRuntimeBackendFixturesDecodeAndImportCleanlyWhenConfigured() {
        val dirPath = System.getenv("ORBIS_AVATAR_FRAME_FIXTURES_DIR")?.takeIf { it.isNotBlank() }
        assumeTrue("Set ORBIS_AVATAR_FRAME_FIXTURES_DIR to run cross-runtime fixture interop", dirPath != null)
        val dir = File(dirPath!!)
        assertTrue("Fixtures dir must exist: $dir", dir.isDirectory)

        val indexArray = Json.parseToJsonElement(File(dir, "index.json").readText()).jsonArray
        assertEquals(4, indexArray.size)
        for ((idx, entryElem) in indexArray.withIndex()) {
            val entry = entryElem.jsonObject
            val fileName = entry["file"]!!.jsonPrimitive.content
            val expectedKind = entry["kind"]!!.jsonPrimitive.content
            val expectedSha = entry["sha256"]!!.jsonPrimitive.content
            val bytes = File(dir, fileName).readBytes()
            assertEquals("SHA-256 mismatch for $fileName", expectedSha, creationSha(bytes))

            val decoded = decodeCreationPackage(bytes, realImageInspect)
            assertEquals("Kind mismatch for $fileName", expectedKind, decoded.manifest.kind)

            val targetLib = library("interop_$idx")
            val primaryItemId = if (expectedKind == "theme") "theme" else "avatar_frame"
            val prepared = targetLib.prepareDownloaded(
                decoded.manifest.json(),
                decoded.files.filterKeys { it != "preview.png" },
                setOf(primaryItemId),
                source(version = 1, id = primaryItemId, sha = expectedSha),
            )
            val importer = CreationImporter(targetLib)
            val imported = importer.importNew(importer.inspect(prepared))
            assertFalse(imported.applied)
            assertFalse(imported.enabled)

            if (expectedKind == "avatar_frame") {
                val frame = imported.avatarFrame
                assertNotNull("Expected parsed avatarFrame for $fileName", frame)
                frame!!.asset?.let { asset ->
                    assertTrue("Expected asset $asset imported for $fileName", targetLib.themes.asset(asset).isFile)
                }
                val local = CreationMarketLocalAccess(targetLib, enabled = { true })
                val cat = Json.parseToJsonElement(
                    (local.execute(parseCreationMarketRequest(buildJsonObject { put("action", "local_catalog"); put("kind", "avatar_frame") }), true).single() as UIMessagePart.Text).text,
                ).jsonObject
                val row = cat["items"]!!.jsonArray.single().jsonObject
                val readParts = local.execute(
                    parseCreationMarketRequest(buildJsonObject {
                        put("action", "local_read")
                        put("installation_id", row["installation_id"]!!.jsonPrimitive.content)
                        put("expected_snapshot", row["expected_snapshot"]!!.jsonPrimitive.content)
                    }),
                    supportsImages = true,
                )
                assertEquals(if (frame.asset != null) 2 else 1, readParts.size)
            } else {
                val themeId = imported.themeId
                assertNotNull("Expected imported themeId for $fileName", themeId)
                val savedTheme = targetLib.themes.snapshot().entries.single { it.id == themeId }.draft!!
                assertNotNull("Expected avatarFrames on paired theme", savedTheme.avatarFrames)
                assertNotNull("Expected processCard on paired theme", savedTheme.processCard)
                savedTheme.assets.forEach { asset ->
                    assertTrue("Expected theme asset $asset imported", targetLib.themes.asset(asset).isFile)
                }
            }
        }
    }

    @Test
    fun exportFrontendAvatarFrameAndPairedThemeFixturesWhenConfigured() {
        val outPath = System.getenv("ORBIS_AVATAR_FRAME_EXPORT_DIR")?.takeIf { it.isNotBlank() }
        assumeTrue("Set ORBIS_AVATAR_FRAME_EXPORT_DIR to emit frontend verification fixtures", outPath != null)
        val outDir = File(outPath!!).apply { mkdirs() }

        val lib = library("exporter")
        // 1. Pure-vector animated avatar frame
        val vectorFrame = ORBIS_BUILTIN_AVATAR_FRAME_PRESETS.first().frame
        lib.themes.setStandaloneAvatarFrame("assistant", vectorFrame)
        val p1 = lib.prepareCandidate(
            lib.candidates().first { it.kind == "avatar_frame" && it.id == "standalone:assistant" },
            CreationMetadata("前端导出 · 浮光泡泡动态头像框", "纯原生矢量动态头像框，反向验收", "CC0-1.0", "", CreationProvenance("original", "Orbis前端原创"), listOf("头像框", "动态")),
        )
        val f1 = File(outDir, "frontend-01-vector-frame.zip")
        p1.packageFile.copyTo(f1, overwrite = true)

        // 2. Mixed transparent PNG + vector halo avatar frame
        val pngBytes = transparentPng(128, 128, 9)
        val assetName = lib.themes.importAsset(pngBytes, "png")
        val mixedFrame = ThemeAvatarFrame(
            asset = assetName,
            drawing = ORBIS_BUILTIN_AVATAR_FRAME_PRESETS[1].frame.drawing,
            motion = ThemeMotion(
                durationMs = 6000,
                alternate = true,
                frames = listOf(ThemeKeyframe(0f, rotation = -4f, scale = 0.98f), ThemeKeyframe(1f, rotation = 4f, scale = 1.04f)),
            ),
            audioResponse = ThemeAudioResponse(scale = 0.12f, gain = 2.5f),
            scale = 1.46f,
            shape = "circle",
        )
        lib.themes.setStandaloneAvatarFrame("user", mixedFrame)
        val p2 = lib.prepareCandidate(
            lib.candidates().first { it.kind == "avatar_frame" && it.id == "standalone:user" },
            CreationMetadata("前端导出 · 叠图星轨动态头像框", "透明图素叠矢量并含音频响应，反向验收", "CC0-1.0", "", CreationProvenance("original", "Orbis前端原创"), listOf("头像框", "叠图")),
        )
        val f2 = File(outDir, "frontend-02-mixed-frame.zip")
        p2.packageFile.copyTo(f2, overwrite = true)

        // 3. Complete paired theme with dual avatarFrames + processCard
        val pairedTheme = ThemePackage(
            name = "前端导出 · 星海玻璃配套主题",
            assets = listOf(assetName),
            bubbles = ThemeBubbles(
                assistant = ThemeBubble(
                    bg = "#EEF7FF",
                    text = "#233447",
                    material = ThemeBubbleMaterial(type = "frosted", blur = 18f, tintOpacity = 0.28f),
                ),
                user = ThemeBubble(
                    bg = "#E8F1FA",
                    text = "#233447",
                    material = ThemeBubbleMaterial(type = "frosted", blur = 16f, tintOpacity = 0.30f),
                ),
            ),
            avatarFrames = ThemeAvatarFrames(assistant = vectorFrame, user = mixedFrame),
            processCard = ThemeProcessCard(bg = "#EAF4FC", text = "#233447", border = "#B9D4EC", opacity = 0.62f, radius = 14, style = "match_bubble"),
        )
        val written = lib.themes.write(themeJson.encodeToString(pairedTheme))
        val published = lib.themes.publish(written.id, written.revision)
        val p3 = lib.prepareCandidate(
            lib.candidates().first { it.kind == "theme" && it.id == published.id },
            CreationMetadata("前端导出 · 星海玻璃配套主题", "含双角色头像框与折叠框样式的完整主题，反向验收", "CC0-1.0", "", CreationProvenance("original", "Orbis前端原创"), listOf("主题", "头像框", "折叠框")),
        )
        val f3 = File(outDir, "frontend-03-paired-theme.zip")
        p3.packageFile.copyTo(f3, overwrite = true)

        val indexJson = JsonArray(
            listOf(
                Triple(f1, p1, "avatar_frame"),
                Triple(f2, p2, "avatar_frame"),
                Triple(f3, p3, "theme"),
            ).map { (file, pkg, kind) ->
                buildJsonObject {
                    put("file", file.name)
                    put("title", pkg.title)
                    put("kind", kind)
                    put("sha256", pkg.sha256)
                    put("bytes", file.length())
                    put("items", JsonArray(pkg.items.map { JsonPrimitive(it.id) }))
                }
            },
        )
        File(outDir, "index.json").writeText(Json { prettyPrint = true }.encodeToString(indexJson))
    }

    /** Generates a real valid RGBA PNG (subtle translucent golden ring) so PIL/Android decoders pass cleanly. */
    private fun transparentPng(width: Int, height: Int, seed: Int): ByteArray {
        val raw = ByteArrayOutputStream()
        val cx = (width - 1) / 2.0
        val cy = (height - 1) / 2.0
        val outerR = minOf(width, height) * 0.46
        val innerR = minOf(width, height) * 0.36
        for (y in 0 until height) {
            raw.write(0) // PNG filter None
            for (x in 0 until width) {
                val dx = x - cx
                val dy = y - cy
                val d = kotlin.math.hypot(dx, dy)
                if (d in innerR..outerR) {
                    raw.write((210 + seed * 3) and 0xFF)
                    raw.write((180 + seed * 2) and 0xFF)
                    raw.write((110 + seed * 5) and 0xFF)
                    raw.write(215)
                } else {
                    raw.write(0); raw.write(0); raw.write(0); raw.write(0)
                }
            }
        }
        val compressed = ByteArrayOutputStream().also { out ->
            DeflaterOutputStream(out).use { it.write(raw.toByteArray()) }
        }.toByteArray()
        fun chunk(type: String, data: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).apply {
                writeInt(data.size)
                val typeBytes = type.toByteArray(Charsets.US_ASCII)
                write(typeBytes)
                write(data)
                val crc = CRC32().apply { update(typeBytes); update(data) }.value.toInt()
                writeInt(crc)
            }
        }.toByteArray()
        val ihdr = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).apply {
                writeInt(width); writeInt(height)
                writeByte(8); writeByte(6); writeByte(0); writeByte(0); writeByte(0)
            }
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            write(chunk("IHDR", ihdr))
            write(chunk("IDAT", compressed))
            write(chunk("IEND", ByteArray(0)))
        }.toByteArray()
    }
}
