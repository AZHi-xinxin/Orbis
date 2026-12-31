package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.data.orbis.theme.ThemeRepository
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

class PluginSizeAndImportDiagnosticsTest {
    @get:Rule val temp = TemporaryFolder()

    private fun baseManifest(
        name: String = "diag_plugin",
        pageHtml: String? = null,
        code: String = "return 1;",
        modules: Map<String, String> = emptyMap(),
        introduction: String = "用于边界与诊断验证的合成插件。",
    ) = PluginManifest(
        name = name,
        title = "诊断验证插件",
        summary = "合成诊断校验",
        introduction = introduction,
        code = code,
        modules = modules,
        pageHtml = pageHtml,
    )

    private fun rawPackageJson(manifest: PluginManifest): ByteArray =
        pluginJson.encodeToString(PluginPackage(manifest = manifest)).toByteArray(Charsets.UTF_8)

    private fun proposeParams(
        manifest: PluginManifest,
        id: String? = null,
        expectedRevision: Int = 0,
    ): JsonObject = buildJsonObject {
        put("action", "propose")
        if (id != null) put("id", id)
        put("expected_revision", expectedRevision)
        put("manifest", pluginJson.encodeToJsonElement(manifest))
    }

    @Test
    fun pageHtmlExactUtf8BoundaryPassesForAsciiThreeByteAndFourByteChars() {
        val exactAscii = "a".repeat(PLUGIN_PAGE_HTML_BYTES)
        assertEquals(262_144, exactAscii.toByteArray(Charsets.UTF_8).size)

        // 87381 * 3 + 1 = 262144 bytes while UTF-16 length is only 87382.
        val exactCjk = "中".repeat(87_381) + "a"
        assertEquals(87_382, exactCjk.length)
        assertEquals(262_144, exactCjk.toByteArray(Charsets.UTF_8).size)

        // 65536 * 4 = 262144 bytes while UTF-16 length is 131072.
        val exactEmoji = "🎵".repeat(65_536)
        assertEquals(262_144, exactEmoji.toByteArray(Charsets.UTF_8).size)

        val repo = PluginRepository(File(temp.newFolder("exact-page"), "orbis-plugins/owner"))
        listOf("ascii_ok" to exactAscii, "cjk_ok" to exactCjk, "emoji_ok" to exactEmoji).forEach { (name, html) ->
            val manifest = baseManifest(name = name, pageHtml = html)
            manifest.validate()
            val encoded = encodePluginPackage(manifest).toByteArray(Charsets.UTF_8)
            assertTrue(encoded.size <= PLUGIN_PACKAGE_BYTES)
            assertEquals(manifest, decodePluginPackage(encoded))
            assertEquals(manifest, decodePluginPackage(ByteArrayInputStream(encoded)))
            val entry = proposePluginFromToolArgs(repo, proposeParams(manifest))
            assertEquals(manifest, entry.latest().body)
        }
    }

    @Test
    fun pageHtmlOverflowReportsFieldActualBytesAndLimitInFileImportAndAiPropose() {
        val cases = listOf(
            "ascii_over" to ("a".repeat(PLUGIN_PAGE_HTML_BYTES) + "b") to 262_145,
            "cjk_plus_1" to ("中".repeat(87_381) + "aa") to 262_145,
            "cjk_plus_2" to ("中".repeat(87_382)) to 262_146,
            "emoji_plus_1" to ("🎵".repeat(65_536) + "x") to 262_145,
        )
        val repo = PluginRepository(File(temp.newFolder("over-page"), "orbis-plugins/owner"))

        cases.forEach { (pair, expectedBytes) ->
            val (name, html) = pair
            assertEquals(expectedBytes, html.toByteArray(Charsets.UTF_8).size)
            val manifest = baseManifest(name = name, pageHtml = html)

            // 1) File import path (streaming read -> decodePluginPackage -> manifest.validate)
            val pkgBytes = rawPackageJson(manifest)
            assertTrue("Whole package should stay under 384 KiB to isolate pageHtml check", pkgBytes.size <= PLUGIN_PACKAGE_BYTES)
            val importError = assertThrows(IllegalArgumentException::class.java) {
                decodePluginPackage(ByteArrayInputStream(pkgBytes))
            }
            assertTrue(importError is PluginSizeLimitException)
            assertEquals("plugin_page_html_size", pluginError(importError))
            val importMessage = pluginErrorText(importError)
            assertTrue(importMessage, importMessage.contains("manifest.pageHtml"))
            assertTrue(importMessage, importMessage.contains(expectedBytes.toString()))
            assertTrue(importMessage, importMessage.contains("256 KiB"))
            assertTrue(importMessage, importMessage.contains("262144"))
            assertFalse(importMessage, importMessage.contains("检查输入字段和按钮"))
            assertFalse(importMessage, importMessage.contains("宿主能力"))

            // 2) AI propose path (proposePluginFromToolArgs -> pluginToolFailureReceipt)
            val proposeError = assertThrows(IllegalArgumentException::class.java) {
                proposePluginFromToolArgs(repo, proposeParams(manifest))
            }
            assertEquals("plugin_page_html_size", pluginError(proposeError))
            val receipt = pluginToolFailureReceipt(proposeError)
            assertFalse(receipt["ok"]!!.jsonPrimitive.boolean)
            assertEquals("plugin_page_html_size", receipt["error"]!!.jsonPrimitive.content)
            val proposeMessage = receipt["message"]!!.jsonPrimitive.content
            assertTrue(proposeMessage, proposeMessage.contains("manifest.pageHtml"))
            assertTrue(proposeMessage, proposeMessage.contains(expectedBytes.toString()))
            assertTrue(proposeMessage, proposeMessage.contains("256 KiB"))
            assertTrue(proposeMessage, proposeMessage.contains("262144"))
            assertFalse(proposeMessage, proposeMessage.contains("检查输入字段和按钮"))
        }
        assertTrue(repo.snapshot().entries.isEmpty())
    }

    @Test
    fun wholePackageExactBoundaryAndOverflowWithBoundedStreamingReadAndMultibyteChars() {
        // Construct a manifest whose individual fields are all within their own limits
        // (pageHtml <= 256 KiB, code <= 96 KiB, modules <= 96 KiB) and whose encoded package
        // sits exactly on the 384 KiB (393216 bytes) boundary with multi-byte UTF-8 characters.
        val pageHtml = "中".repeat(70_000) // 210,000 bytes (<= 256 KiB)
        val code = "//" + "c".repeat(90_000) // 90,002 bytes (<= 96 KiB)
        val template = baseManifest(
            name = "exact_pkg",
            pageHtml = pageHtml,
            code = code,
            modules = mapOf("helper" to "//"),
        )
        val baseSize = rawPackageJson(template).size
        val needed = PLUGIN_PACKAGE_BYTES - baseSize
        assertTrue("Expected positive padding to reach 384 KiB, baseSize=$baseSize", needed in 100..(PLUGIN_CODE_BYTES - 10))
        val exactModule = "//" + "x".repeat(needed)
        val exactManifest = template.copy(modules = mapOf("helper" to exactModule))
        val exactBytes = rawPackageJson(exactManifest)
        assertEquals(PLUGIN_PACKAGE_BYTES, exactBytes.size)
        assertEquals(exactManifest, decodePluginPackage(exactBytes))
        assertEquals(exactManifest, decodePluginPackage(ByteArrayInputStream(exactBytes)))
        assertEquals(PLUGIN_PACKAGE_BYTES, encodePluginPackage(exactManifest).toByteArray(Charsets.UTF_8).size)

        // Adding 1 byte (or replacing 1 ASCII byte with a 3-byte Chinese char, +2 bytes) crosses 384 KiB.
        val overByOneManifest = template.copy(modules = mapOf("helper" to (exactModule + "y")))
        val overByOneBytes = rawPackageJson(overByOneManifest)
        assertEquals(PLUGIN_PACKAGE_BYTES + 1, overByOneBytes.size)

        val overMultibyteManifest = template.copy(modules = mapOf("helper" to (exactModule.dropLast(1) + "中")))
        val overMultibyteBytes = rawPackageJson(overMultibyteManifest)
        assertEquals(PLUGIN_PACKAGE_BYTES + 2, overMultibyteBytes.size)

        // 1) ByteArray decode & encode report exact outer-package size limit (never host-request message).
        for ((manifest, bytes) in listOf(overByOneManifest to overByOneBytes, overMultibyteManifest to overMultibyteBytes)) {
            val decodeErr = assertThrows(IllegalArgumentException::class.java) { decodePluginPackage(bytes) }
            assertEquals("plugin_package_size", pluginError(decodeErr))
            val decodeMsg = pluginErrorText(decodeErr)
            assertTrue(decodeMsg, decodeMsg.contains("插件整包（含 format/version 外壳）"))
            assertTrue(decodeMsg, decodeMsg.contains(bytes.size.toString()))
            assertTrue(decodeMsg, decodeMsg.contains("384 KiB"))
            assertTrue(decodeMsg, decodeMsg.contains("393216"))
            assertFalse(decodeMsg, decodeMsg.contains("传入的 manifest JSON"))
            assertFalse(decodeMsg, decodeMsg.contains("发给宿主能力"))

            val encodeErr = assertThrows(IllegalArgumentException::class.java) { encodePluginPackage(manifest) }
            assertEquals("plugin_package_size", pluginError(encodeErr))
            val encodeMsg = pluginErrorText(encodeErr)
            assertTrue(encodeMsg, encodeMsg.contains("插件整包（含 format/version 外壳）"))
            assertTrue(encodeMsg, encodeMsg.contains(bytes.size.toString()))
        }

        // 2) Streaming file import stops strictly at PLUGIN_PACKAGE_BYTES + 1 bytes on a huge stream.
        var bytesConsumed = 0L
        val hugeStream = object : InputStream() {
            private val totalLimit = 4L * 1024 * 1024
            override fun read(): Int {
                if (bytesConsumed >= totalLimit) return -1
                bytesConsumed++
                return 'a'.code
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (bytesConsumed >= totalLimit) return -1
                val step = minOf(len.toLong(), totalLimit - bytesConsumed).toInt()
                b.fill('a'.code.toByte(), off, off + step)
                bytesConsumed += step
                return step
            }
        }
        val streamErr = assertThrows(IllegalArgumentException::class.java) {
            decodePluginPackage(hugeStream)
        }
        assertEquals("plugin_package_size", pluginError(streamErr))
        assertTrue("Streaming import must remain bounded; consumed=$bytesConsumed", bytesConsumed <= PLUGIN_PACKAGE_BYTES + 1L)
        val streamMsg = pluginErrorText(streamErr)
        assertTrue(streamMsg, streamMsg.contains("插件包文件（含 format/version 外壳）"))
        assertTrue(streamMsg, streamMsg.contains("384 KiB"))
        assertTrue(streamMsg, streamMsg.contains("393216"))
        assertFalse(streamMsg, streamMsg.contains("传入的 manifest JSON"))
        assertFalse(streamMsg, streamMsg.contains("发给宿主能力"))

        // 3) AI propose path with >384 KiB manifest JSON (including multi-byte UTF-8) keeps plugin_package_size
        //    and explicitly names the measured subject ("传入的 manifest JSON") rather than outer file wrapper.
        val repo = PluginRepository(File(temp.newFolder("over-propose"), "orbis-plugins/owner"))
        val bigProposeManifest = template.copy(
            modules = mapOf("helper" to ("//" + "中".repeat(31_000))), // 93,002 bytes <= 96 KiB; total manifest > 384 KiB
        )
        val rawManifestBytes = pluginJson.encodeToJsonElement(bigProposeManifest).toString().toByteArray(Charsets.UTF_8).size
        assertTrue("rawManifestBytes=$rawManifestBytes should exceed 384 KiB", rawManifestBytes > PLUGIN_PACKAGE_BYTES)
        val proposeErr = assertThrows(IllegalArgumentException::class.java) {
            proposePluginFromToolArgs(repo, proposeParams(bigProposeManifest))
        }
        assertEquals("plugin_package_size", pluginError(proposeErr))
        val receipt = pluginToolFailureReceipt(proposeErr)
        assertEquals("plugin_package_size", receipt["error"]!!.jsonPrimitive.content)
        val proposeMsg = receipt["message"]!!.jsonPrimitive.content
        assertTrue(proposeMsg, proposeMsg.contains("传入的 manifest JSON"))
        assertTrue(proposeMsg, proposeMsg.contains(rawManifestBytes.toString()))
        assertTrue(proposeMsg, proposeMsg.contains("384 KiB"))
        assertTrue(proposeMsg, proposeMsg.contains("393216"))
        assertFalse(proposeMsg, proposeMsg.contains("format/version 外壳"))
        assertFalse(proposeMsg, proposeMsg.contains("发给宿主能力"))
    }

    @Test
    fun nativeFormPageErrorAndRuntimeRequestSizeErrorArePreserved() {
        // Native PluginPage invalid field still yields plugin_page_invalid -> "检查输入字段和按钮"
        val badForm = baseManifest().copy(
            page = PluginPage(title = "表单", fields = listOf("missing_field")),
        )
        val formErr = assertThrows(IllegalArgumentException::class.java) { badForm.validate() }
        assertEquals("plugin_page_invalid", pluginError(formErr))
        assertEquals("插件页面定义有误，请检查输入字段和按钮。", pluginErrorText(formErr))

        // Normal runtime host request error keeps plugin_request_size untouched
        assertTrue("plugin_request_size" in PLUGIN_RUNNER_ERROR_CODES)
        assertEquals(
            "发给宿主能力的请求体积超出限制，已停止本次调用。",
            pluginErrorText("plugin_request_size"),
        )
        assertEquals(
            "发给宿主能力的请求体积超出限制，已停止本次调用。",
            pluginErrorText(IllegalStateException("plugin_request_size")),
        )
    }

    @Test
    fun pluginNameExistsHasClearUserMessageAndGuidesUpdateFlow() {
        val repo = PluginRepository(File(temp.newFolder("dup-name"), "orbis-plugins/owner"))
        val first = repo.propose(baseManifest(name = "same_name"), null, 0)

        val dupErr = assertThrows(IllegalStateException::class.java) {
            repo.propose(baseManifest(name = "same_name").copy(title = "同名新文件"), null, 0)
        }
        assertEquals("plugin_name_exists", pluginError(dupErr))
        val msg = pluginErrorText(dupErr)
        assertFalse(msg, msg.contains("操作未完成（plugin_name_exists）"))
        assertTrue(msg, msg.contains("name"))
        assertTrue(msg, msg.contains("read"))
        assertTrue(msg, msg.contains("propose"))

        val receipt = pluginToolFailureReceipt(dupErr)
        assertEquals("plugin_name_exists", receipt["error"]!!.jsonPrimitive.content)
        assertEquals(msg, receipt["message"]!!.jsonPrimitive.content)

        // Updating via original id + revision still works cleanly
        val updated = proposePluginFromToolArgs(
            repo,
            proposeParams(baseManifest(name = "same_name", code = "return 2;"), id = first.id, expectedRevision = first.revision),
        )
        assertEquals(first.id, updated.id)
        assertEquals(2, updated.latest().number)
    }

    @Test
    fun guideDocumentsExactPageHtmlAndPackageLimitsAndSameNameUpdateDistinction() {
        val combinedGuide = "$PLUGIN_EXTENSION_GUIDE\n\n$PLUGIN_API_GUIDE"
        assertTrue(combinedGuide.contains("256KiB"))
        assertTrue(combinedGuide.contains("262144"))
        assertTrue(combinedGuide.contains("384KiB"))
        assertTrue(combinedGuide.contains("393216"))
        assertEquals(1, Regex("plugin_name_exists").findAll(combinedGuide).count())
        assertTrue(combinedGuide.contains("文件导入新建待确认版本。同名返回 plugin_name_exists，改 manifest.name 可另存。"))
        assertTrue(combinedGuide.contains("更新请先 read，再用原 id、原 name 和 expected_revision=revision 调用 propose。"))
    }

    @Test
    fun marketPluginPreparationAndImportRemainCompatibleAtUtf8Boundaries() {
        val root = temp.newFolder("market-compat")
        val library = CreationLocalLibrary(
            File(root, "orbis-creations/owner"),
            ThemeRepository(File(root, "orbis-themes/owner")),
            PluginRepository(File(root, "orbis-plugins/owner")),
            imageInspector = { CreationImageInfo(16, 16, "image/png") },
        )
        val metadata = CreationMetadata("边界兼容插件", "验证市场打包与导入兼容")

        // Valid multi-byte pageHtml right at exact 256 KiB succeeds end-to-end through market packaging & import
        val validManifest = baseManifest(name = "market_boundary_ok", pageHtml = "中".repeat(87_381) + "a")
        val prepared = library.prepareFile(encodePluginPackage(validManifest).toByteArray(Charsets.UTF_8), metadata)
        assertEquals("plugin", prepared.kind)
        val decoded = decodeCreationPackage(prepared.packageFile.readBytes()) { CreationImageInfo(16, 16, "image/png") }
        assertEquals(validManifest, decoded.plugin)
        val importer = CreationImporter(library)
        val imported = importer.importNew(importer.inspect(prepared))
        assertEquals("imported_pending_confirmation", imported.status)
        assertEquals(validManifest, library.plugins.snapshot().entries.single().latest().body)

        // Market rejects >256 KiB pageHtml inside plugin JSON cleanly via PluginSizeLimitException (IllegalArgumentException)
        val badManifest = baseManifest(name = "market_boundary_bad", pageHtml = "中".repeat(87_382))
        val badErr = assertThrows(IllegalArgumentException::class.java) {
            library.prepareFile(rawPackageJson(badManifest), metadata)
        }
        assertEquals("plugin_page_html_size", pluginError(badErr))
    }
}
