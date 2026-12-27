package me.rerere.rikkahub.data.orbis.theme

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class ThemeCustomFontTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun openRepo(owner: String = "assistant-1"): ThemeRepository {
        val dir = File(File(temp.root, "orbis-themes"), owner).apply { mkdirs() }
        return ThemeRepository(dir) { 512L * 1024 * 1024 }
    }

    private fun parseToolResult(parts: List<UIMessagePart>) =
        Json.parseToJsonElement((parts.first() as UIMessagePart.Text).text).jsonObject

    @Test
    fun inspectFontBytesValidatesTtfAndOtfAndExtractsFamilyName() {
        val ttf = buildSyntheticSfnt(isOtf = false, familyName = "星辰体")
        val inspectedTtf = strictMarketFontCheck(ttf, expectedExtension = "ttf", expectedMediaType = "font/ttf")
        assertEquals("ttf", inspectedTtf.extension)
        assertEquals("font/ttf", inspectedTtf.mediaType)
        assertEquals(3, inspectedTtf.numGlyphs)
        assertEquals(1000, inspectedTtf.unitsPerEm)
        assertEquals("星辰体", inspectedTtf.familyName)

        val otf = buildSyntheticSfnt(isOtf = true, familyName = "Youji Sans")
        val inspectedOtf = strictMarketFontCheck(otf, expectedExtension = "otf", expectedMediaType = "font/otf")
        assertEquals("otf", inspectedOtf.extension)
        assertEquals("font/otf", inspectedOtf.mediaType)
        assertEquals("Youji Sans", inspectedOtf.familyName)
    }

    @Test
    fun inspectFontBytesRejectsMalformedOrMismatchedFonts() {
        val ttf = buildSyntheticSfnt(isOtf = false, familyName = "Valid")
        val otf = buildSyntheticSfnt(isOtf = true, familyName = "Valid")

        // Bad magic
        val badMagic = ttf.copyOf().also { it[0] = 0x50; it[1] = 0x4B; it[2] = 0x03; it[3] = 0x04 }
        assertThrowsIllegal { inspectFontBytes(badMagic) }

        // Extension mismatch
        assertThrowsIllegal { inspectFontBytes(ttf, expectedExtension = "otf") }
        assertThrowsIllegal { inspectFontBytes(otf, expectedMediaType = "font/ttf") }

        // Truncated file
        assertThrowsIllegal { inspectFontBytes(ttf.copyOf(ttf.size - 16)) }

        // Corrupted head magicNumber
        val badHead = ttf.copyOf()
        val headOffset = findTableOffset(badHead, "head")
        badHead[headOffset + 12] = 0x00
        assertThrowsIllegal { inspectFontBytes(badHead) }

        // Overlapping table spans
        val overlap = ttf.copyOf()
        // Point table 1 offset to table 0 offset
        System.arraycopy(overlap, 12 + 8, overlap, 12 + 16 + 8, 4)
        assertThrowsIllegal { inspectFontBytes(overlap) }

        // Oversize (>10 MiB)
        val huge = ByteArray(THEME_FONT_MAX_BYTES + 1)
        assertThrowsIllegal { inspectFontBytes(huge) }
    }

    @Test
    fun repositoryImportsAppliesProtectsActiveAndBacksUpFonts() {
        val filesRoot = temp.newFolder("files-live")
        val ownerDir = File(File(filesRoot, "orbis-themes"), "assistant-a").apply { mkdirs() }
        val repo = ThemeRepository(ownerDir) { 512L * 1024 * 1024 }
        val ttf = buildSyntheticSfnt(isOtf = false, familyName = "星辰体")

        val asset = repo.importFont(ttf, "ttf")
        assertTrue(asset.matches(themeFontAssetRegex))
        assertEquals(listOf(asset), repo.fonts())

        val font = ThemeCustomFont(asset = asset, name = "星辰体", scope = THEME_FONT_SCOPE_ASSISTANT_ONLY)
        repo.setCustomFont(font)
        assertEquals(font, repo.snapshot().customFont)

        // Cannot delete active custom font
        val inUseErr = runCatching { repo.deleteFont(asset) }.exceptionOrNull()
        assertEquals("theme_font_in_use", inUseErr?.message)

        // Backup stage + validate + merge round-trip preserves font & customFont
        val stagedRoot = temp.newFolder("backup-stage")
        val stagedFiles = File(stagedRoot, "files").apply { mkdirs() }
        val staged = ThemeBackup.stageSnapshot(filesRoot, stagedFiles)
        assertTrue(staged.any { it.first.endsWith("/$asset") })
        ThemeBackup.validateStaged(stagedRoot)

        val restoreLive = temp.newFolder("files-restore")
        ThemeBackup.prepareBeforeJournal(stagedRoot, restoreLive)
        val restoredRepo = ThemeRepository(File(File(stagedFiles, "orbis-themes"), "assistant-a"))
        assertEquals(font, restoredRepo.snapshot().customFont)
        assertTrue(restoredRepo.fontAsset(asset).isFile)

        // Clearing custom font unlocks deletion
        repo.setCustomFont(null)
        assertNull(repo.snapshot().customFont)
        assertTrue(repo.deleteFont(asset))
        assertTrue(repo.fonts().isEmpty())
    }

    @Test
    fun themeToolHandlesFontStarterImportApplyScopesClearDeleteAndRollback() = runBlocking {
        val repo = openRepo("assistant-tool")
        val ttf = buildSyntheticSfnt(isOtf = false, familyName = "星辰体")
        val otf = buildSyntheticSfnt(isOtf = true, familyName = "又及体")
        val installedId = "11111111-2222-3333-4444-555555555555"
        val otfAsset = repo.importFont(otf, "otf")

        var acceptFont = true
        val tool = themeTool(
            open = { repo },
            enabled = { true },
            fontStarter = {
                buildJsonObject {
                    put("version", 1)
                    put("language", "python3")
                    put("source", "# xiaobi")
                    put("sha256", "a".repeat(64))
                    put("example", buildJsonObject { put("name", "一山一水") })
                    put("instructions", "run xiaobi")
                    put("command", "python3 xiaobi.py example.json font.ttf")
                }
            },
            resolveInstalledFont = { id -> if (id == installedId) otfAsset to "又及体" else null },
            verifyFontFile = { acceptFont },
        ) { path ->
            when (path) {
                "/workspace/xingchen.ttf" -> ttf
                else -> error("workspace_missing")
            }
        }

        // Read-only actions require no approval; mutating actions require approval
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "font_list") }))
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "font_starter") }))
        assertTrue(tool.needsApproval(buildJsonObject { put("action", "font_import"); put("path", "/workspace/xingchen.ttf") }))
        assertTrue(tool.needsApproval(buildJsonObject { put("action", "font_apply"); put("asset", otfAsset) }))
        assertTrue(tool.needsApproval(buildJsonObject { put("action", "font_clear") }))
        assertTrue(tool.needsApproval(buildJsonObject { put("action", "font_delete"); put("asset", otfAsset) }))

        // font_starter returns structured starter
        val starterRes = parseToolResult(tool.execute(buildJsonObject { put("action", "font_starter") }))
        assertTrue(starterRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals("python3", starterRes["starter"]!!.jsonObject["language"]!!.jsonPrimitive.content)

        // guide(topic="fonts") works
        val guideRes = parseToolResult(tool.execute(buildJsonObject { put("action", "guide"); put("topic", "fonts") }))
        assertTrue(guideRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(guideRes["content"]!!.jsonPrimitive.content.contains("font_starter"))

        // Reject traversal path
        val badPathRes = parseToolResult(tool.execute(buildJsonObject {
            put("action", "font_import"); put("path", "/workspace/../secret.ttf")
        }))
        assertFalse(badPathRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals("theme_font_invalid", badPathRes["code"]!!.jsonPrimitive.content)

        // Rollback newly imported file if runtime Typeface verification fails
        acceptFont = false
        val rejectedRes = parseToolResult(tool.execute(buildJsonObject {
            put("action", "font_import"); put("path", "/workspace/xingchen.ttf")
        }))
        assertFalse(rejectedRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals(listOf(otfAsset), repo.fonts())
        acceptFont = true

        // Successful import from /workspace does not auto-apply
        val importRes = parseToolResult(tool.execute(buildJsonObject {
            put("action", "font_import"); put("path", "/workspace/xingchen.ttf")
        }))
        assertTrue(importRes["ok"]!!.jsonPrimitive.boolean)
        assertFalse(importRes["applied"]!!.jsonPrimitive.boolean)
        val ttfAsset = importRes["asset"]!!.jsonPrimitive.content
        assertEquals("星辰体", importRes["name"]!!.jsonPrimitive.content)
        assertNull(repo.snapshot().customFont)

        // Apply assistant_only by asset
        val applyAssistant = parseToolResult(tool.execute(buildJsonObject {
            put("action", "font_apply")
            put("asset", ttfAsset)
            put("scope", "assistant_only")
            put("name", "星辰体")
        }))
        assertTrue(applyAssistant["ok"]!!.jsonPrimitive.boolean)
        assertEquals(ThemeCustomFont(ttfAsset, "星辰体", "assistant_only"), repo.snapshot().customFont)

        // Switch to global via market installation_id
        val applyGlobal = parseToolResult(tool.execute(buildJsonObject {
            put("action", "font_apply")
            put("installation_id", installedId)
            put("scope", "global")
        }))
        assertTrue(applyGlobal["ok"]!!.jsonPrimitive.boolean)
        assertEquals(ThemeCustomFont(otfAsset, "又及体", "global"), repo.snapshot().customFont)

        // font_list shows active font and both stored fonts
        val listRes = parseToolResult(tool.execute(buildJsonObject { put("action", "font_list") }))
        assertTrue(listRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals(2, listRes["fonts"]!!.jsonArray.size)
        assertEquals("global", listRes["active_font"]!!.jsonObject["scope"]!!.jsonPrimitive.content)

        // Active font cannot be deleted; inactive font can be deleted
        val failDel = parseToolResult(tool.execute(buildJsonObject { put("action", "font_delete"); put("asset", otfAsset) }))
        assertFalse(failDel["ok"]!!.jsonPrimitive.boolean)
        assertEquals("theme_font_in_use", failDel["code"]!!.jsonPrimitive.content)

        val delInactive = parseToolResult(tool.execute(buildJsonObject { put("action", "font_delete"); put("asset", ttfAsset) }))
        assertTrue(delInactive["ok"]!!.jsonPrimitive.boolean)
        assertTrue(delInactive["deleted"]!!.jsonPrimitive.boolean)

        // font_clear restores default while keeping file stored
        val clearRes = parseToolResult(tool.execute(buildJsonObject { put("action", "font_clear") }))
        assertTrue(clearRes["ok"]!!.jsonPrimitive.boolean)
        assertNull(repo.snapshot().customFont)
        assertTrue(repo.fontAsset(otfAsset).isFile)
    }

    private fun assertThrowsIllegal(block: () -> Unit) {
        val err = runCatching(block).exceptionOrNull()
        assertNotNull("Expected validation failure", err)
    }

    private fun findTableOffset(sfnt: ByteArray, tag: String): Int {
        val count = ((sfnt[4].toInt() and 0xFF) shl 8) or (sfnt[5].toInt() and 0xFF)
        for (i in 0 until count) {
            val rec = 12 + i * 16
            val t = String(sfnt, rec, 4, Charsets.US_ASCII)
            if (t == tag) {
                return ((sfnt[rec + 8].toInt() and 0xFF) shl 24) or
                    ((sfnt[rec + 9].toInt() and 0xFF) shl 16) or
                    ((sfnt[rec + 10].toInt() and 0xFF) shl 8) or
                    (sfnt[rec + 11].toInt() and 0xFF)
            }
        }
        error("table $tag not found")
    }
}

internal fun buildSyntheticSfnt(isOtf: Boolean, familyName: String = "TestFont"): ByteArray {
    fun be16(v: Int) = byteArrayOf(((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
    fun be32(v: Long) = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte(),
    )

    val numGlyphs = 3
    val numHMetrics = 3
    val head = ByteArray(54).also {
        // magicNumber = 0x5F0F3CF5 at +12
        System.arraycopy(be32(0x5F0F3CF5L), 0, it, 12, 4)
        // unitsPerEm = 1000 at +18
        System.arraycopy(be16(1000), 0, it, 18, 2)
        // indexToLocFormat = 0 (short) at +50
        System.arraycopy(be16(0), 0, it, 50, 2)
    }
    val hhea = ByteArray(36).also {
        System.arraycopy(be16(numHMetrics), 0, it, 34, 2)
    }
    val hmtx = ByteArray(2 * (numGlyphs + numHMetrics))
    val maxp = if (isOtf) {
        ByteArray(6).also {
            System.arraycopy(be32(0x00005000L), 0, it, 0, 4)
            System.arraycopy(be16(numGlyphs), 0, it, 4, 2)
        }
    } else {
        ByteArray(32).also {
            System.arraycopy(be32(0x00010000L), 0, it, 0, 4)
            System.arraycopy(be16(numGlyphs), 0, it, 4, 2)
        }
    }
    val os2 = ByteArray(78)
    val post = ByteArray(32)
    val cmap = ByteArray(12).also {
        System.arraycopy(be16(0), 0, it, 0, 2) // version 0
        System.arraycopy(be16(1), 0, it, 2, 2) // 1 subtable
    }
    val encodedName = familyName.toByteArray(Charsets.UTF_16BE)
    val name = ByteArrayOutputStream().apply {
        write(be16(0)) // format
        write(be16(1)) // count
        write(be16(6 + 12)) // stringOffset
        write(be16(3)) // platformID = Windows
        write(be16(1)) // encodingID = Unicode BMP
        write(be16(0x0409)) // lang
        write(be16(1)) // nameID = Font Family
        write(be16(encodedName.size))
        write(be16(0))
        write(encodedName)
    }.toByteArray()

    val tables = linkedMapOf(
        "OS/2" to os2,
        "cmap" to cmap,
        "head" to head,
        "hhea" to hhea,
        "hmtx" to hmtx,
        "maxp" to maxp,
        "name" to name,
        "post" to post,
    )
    if (isOtf) {
        tables["CFF "] = ByteArray(16) { 1 }
    } else {
        tables["glyf"] = ByteArray(16)
        tables["loca"] = ByteArray((numGlyphs + 1) * 2)
    }

    val sorted = tables.entries.sortedBy { it.key }
    val numTables = sorted.size
    val selector = 31 - Integer.numberOfLeadingZeros(numTables)
    val searchRange = 16 shl selector
    val rangeShift = numTables * 16 - searchRange

    val dirSize = 12 + numTables * 16
    var offset = dirSize
    val offsets = linkedMapOf<String, Int>()
    sorted.forEach { (tag, data) ->
        offsets[tag] = offset
        offset += (data.size + 3) and 3.inv()
    }

    val out = ByteArrayOutputStream()
    out.write(be32(if (isOtf) 0x4F54544FL else 0x00010000L))
    out.write(be16(numTables))
    out.write(be16(searchRange))
    out.write(be16(selector))
    out.write(be16(rangeShift))
    sorted.forEach { (tag, data) ->
        out.write(tag.toByteArray(Charsets.US_ASCII))
        out.write(be32(0L))
        out.write(be32(offsets.getValue(tag).toLong()))
        out.write(be32(data.size.toLong()))
    }
    sorted.forEach { (_, data) ->
        out.write(data)
        val pad = ((data.size + 3) and 3.inv()) - data.size
        if (pad > 0) out.write(ByteArray(pad))
    }
    return out.toByteArray()
}
