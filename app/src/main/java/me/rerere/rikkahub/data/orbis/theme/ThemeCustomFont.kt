package me.rerere.rikkahub.data.orbis.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.os.Build
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.security.MessageDigest

internal const val THEME_FONT_MAX_BYTES = 10 * 1024 * 1024
internal val themeFontAssetRegex = Regex("[a-f0-9]{64}\\.(ttf|otf)")
internal const val THEME_FONT_SCOPE_ASSISTANT_ONLY = "assistant_only"
internal const val THEME_FONT_SCOPE_GLOBAL = "global"
internal val themeFontScopes = setOf(THEME_FONT_SCOPE_ASSISTANT_ONLY, THEME_FONT_SCOPE_GLOBAL)

@Serializable
internal data class ThemeCustomFont(
    val asset: String,
    val name: String = "",
    val scope: String = THEME_FONT_SCOPE_ASSISTANT_ONLY,
) {
    fun validate() {
        require(asset.matches(themeFontAssetRegex)) { "theme_font_invalid" }
        require(scope in themeFontScopes) { "theme_font_scope_invalid" }
        require(
            name.codePointCount(0, name.length) <= 80 &&
                name.none { it == '\u0000' || it.isISOControl() },
        ) { "theme_font_invalid" }
    }
}

internal data class InspectedFont(
    val extension: String,
    val mediaType: String,
    val numTables: Int,
    val numGlyphs: Int,
    val unitsPerEm: Int,
    val familyName: String? = null,
)

private data class SfntTableRecord(
    val tag: String,
    val offset: Int,
    val length: Int,
)

private fun u16(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

private fun u32(bytes: ByteArray, offset: Int): Long =
    ((bytes[offset].toLong() and 0xFFL) shl 24) or
        ((bytes[offset + 1].toLong() and 0xFFL) shl 16) or
        ((bytes[offset + 2].toLong() and 0xFFL) shl 8) or
        (bytes[offset + 3].toLong() and 0xFFL)

/**
 * Pure structural SFNT validation shared by local /workspace imports, ThemeRepository,
 * ThemeBackup and Orbis Font Market (`orbis-creation v1 kind=font`).
 */
internal fun inspectFontBytes(
    bytes: ByteArray,
    expectedExtension: String? = null,
    expectedMediaType: String? = null,
    strictMarket: Boolean = false,
): InspectedFont {
    require(bytes.size in 12..THEME_FONT_MAX_BYTES) {
        if (bytes.size > THEME_FONT_MAX_BYTES) "theme_font_size" else "theme_font_invalid"
    }
    val signature = u32(bytes, 0)
    val (extension, mediaType) = when (signature) {
        0x00010000L -> "ttf" to "font/ttf"
        0x4F54544FL -> "otf" to "font/otf"
        else -> error("theme_font_invalid")
    }
    if (expectedExtension != null) require(extension == expectedExtension) { "theme_font_invalid" }
    if (expectedMediaType != null) require(mediaType == expectedMediaType) { "theme_font_invalid" }

    val numTables = u16(bytes, 4)
    require(numTables in 1..128) { "theme_font_invalid" }
    val directoryEnd = 12L + numTables.toLong() * 16L
    require(directoryEnd <= bytes.size.toLong()) { "theme_font_invalid" }

    if (strictMarket) {
        val selector = 31 - Integer.numberOfLeadingZeros(numTables)
        val searchRange = 16 shl selector
        val rangeShift = numTables * 16 - searchRange
        require(
            u16(bytes, 6) == searchRange &&
                u16(bytes, 8) == selector &&
                u16(bytes, 10) == rangeShift,
        ) { "theme_font_invalid" }
    }

    val tables = linkedMapOf<String, SfntTableRecord>()
    val spans = mutableListOf<Pair<Long, Long>>()
    for (index in 0 until numTables) {
        val rec = 12 + index * 16
        val b0 = bytes[rec].toInt() and 0xFF
        val b1 = bytes[rec + 1].toInt() and 0xFF
        val b2 = bytes[rec + 2].toInt() and 0xFF
        val b3 = bytes[rec + 3].toInt() and 0xFF
        require(b0 in 0x20..0x7E && b1 in 0x20..0x7E && b2 in 0x20..0x7E && b3 in 0x20..0x7E) { "theme_font_invalid" }
        val tag = charArrayOf(b0.toChar(), b1.toChar(), b2.toChar(), b3.toChar()).concatToString()
        require(tag !in tables) { "theme_font_invalid" }
        val offset = u32(bytes, rec + 8)
        val length = u32(bytes, rec + 12)
        if (strictMarket) require(offset % 4L == 0L) { "theme_font_invalid" }
        require(offset >= directoryEnd && offset + length <= bytes.size.toLong()) { "theme_font_invalid" }
        tables[tag] = SfntTableRecord(tag, offset.toInt(), length.toInt())
        if (length > 0L) spans += offset to (offset + length)
    }

    var cursor = directoryEnd
    for ((start, stop) in spans.sortedBy { it.first }) {
        require(start >= cursor) { "theme_font_invalid" }
        cursor = stop
    }
    if (strictMarket) {
        require(bytes.size.toLong() - cursor <= 3L) { "theme_font_invalid" }
    }

    val requiredMinimums = linkedMapOf(
        "head" to 54,
        "maxp" to 6,
        "hhea" to 36,
        "hmtx" to 4,
        "name" to 6,
        "cmap" to 12,
    )
    if (strictMarket) {
        requiredMinimums["OS/2"] = 78
        requiredMinimums["post"] = 32
    }
    for ((tag, minLen) in requiredMinimums) {
        val table = tables[tag] ?: error("theme_font_invalid")
        require(table.length >= minLen) { "theme_font_invalid" }
    }

    val hasGlyf = "glyf" in tables
    val hasLoca = "loca" in tables
    val hasCff = "CFF " in tables
    val hasCff2 = "CFF2" in tables
    if (extension == "otf") {
        require((hasCff xor hasCff2) && !hasGlyf && !hasLoca) { "theme_font_invalid" }
    } else {
        require(hasGlyf && hasLoca && !hasCff && !hasCff2 && tables.getValue("maxp").length >= 32) {
            "theme_font_invalid"
        }
    }

    val head = tables.getValue("head")
    require(u32(bytes, head.offset + 12) == 0x5F0F3CF5L) { "theme_font_invalid" }
    val unitsPerEm = u16(bytes, head.offset + 18)
    require(unitsPerEm in 16..16384) { "theme_font_invalid" }

    val maxp = tables.getValue("maxp")
    val maxpVersion = u32(bytes, maxp.offset)
    if (strictMarket) {
        if (extension == "ttf") require(maxpVersion == 0x00010000L) { "theme_font_invalid" }
        else require(maxpVersion == 0x00005000L) { "theme_font_invalid" }
    }
    val numGlyphs = u16(bytes, maxp.offset + 4)
    require(numGlyphs in 2..65535) { "theme_font_invalid" }

    val hhea = tables.getValue("hhea")
    val numberOfHMetrics = u16(bytes, hhea.offset + 34)
    require(numberOfHMetrics in 1..numGlyphs) { "theme_font_invalid" }
    val hmtx = tables.getValue("hmtx")
    val expectedHmtx = 2L * (numGlyphs.toLong() + numberOfHMetrics.toLong())
    if (strictMarket) {
        require(hmtx.length.toLong() == expectedHmtx) { "theme_font_invalid" }
    } else {
        require(hmtx.length.toLong() >= expectedHmtx) { "theme_font_invalid" }
    }

    if (extension == "ttf") {
        val indexToLocFormat = u16(bytes, head.offset + 50)
        require(indexToLocFormat == 0 || indexToLocFormat == 1) { "theme_font_invalid" }
        val expectedLoca = (numGlyphs.toLong() + 1L) * (if (indexToLocFormat == 0) 2L else 4L)
        val loca = tables.getValue("loca")
        if (strictMarket) {
            require(loca.length.toLong() == expectedLoca) { "theme_font_invalid" }
        } else {
            require(loca.length.toLong() >= expectedLoca) { "theme_font_invalid" }
        }
    }

    val cmap = tables.getValue("cmap")
    val cmapVersion = u16(bytes, cmap.offset)
    val cmapSubtables = u16(bytes, cmap.offset + 2)
    require(cmapVersion == 0 && cmapSubtables in 1..64) { "theme_font_invalid" }

    val nameTable = tables.getValue("name")
    val familyName = extractSfntFamilyName(bytes, nameTable.offset, nameTable.length)
    return InspectedFont(
        extension = extension,
        mediaType = mediaType,
        numTables = numTables,
        numGlyphs = numGlyphs,
        unitsPerEm = unitsPerEm,
        familyName = familyName,
    )
}

internal fun strictMarketFontCheck(
    bytes: ByteArray,
    expectedExtension: String,
    expectedMediaType: String,
): InspectedFont = inspectFontBytes(
    bytes = bytes,
    expectedExtension = expectedExtension,
    expectedMediaType = expectedMediaType,
    strictMarket = true,
)

private fun extractSfntFamilyName(bytes: ByteArray, tableOffset: Int, tableLength: Int): String? {
    if (tableLength < 6) return null
    val count = u16(bytes, tableOffset + 2)
    val stringOffset = u16(bytes, tableOffset + 4)
    if (count !in 1..512 || stringOffset >= tableLength) return null
    var preferred: String? = null
    var fallback: String? = null
    val tableEnd = tableOffset + tableLength
    val storageBase = tableOffset + stringOffset
    for (i in 0 until count) {
        val rec = tableOffset + 6 + i * 12
        if (rec + 12 > tableEnd) break
        val platformId = u16(bytes, rec)
        val encodingId = u16(bytes, rec + 2)
        val nameId = u16(bytes, rec + 6)
        if (nameId != 1 && nameId != 16) continue
        val length = u16(bytes, rec + 8)
        val offset = u16(bytes, rec + 10)
        if (length !in 1..512) continue
        val start = storageBase + offset
        if (start < tableOffset || start + length > tableEnd) continue
        val decoded = when {
            platformId == 3 && (encodingId == 1 || encodingId == 10) || platformId == 0 ->
                runCatching { String(bytes, start, length, Charsets.UTF_16BE) }.getOrNull()
            platformId == 1 && encodingId == 0 ->
                runCatching { String(bytes, start, length, Charset.forName("ISO-8859-1")) }.getOrNull()
            else -> null
        }?.trim()?.filterNot { it == '\u0000' || it.isISOControl() }?.takeIf { it.isNotBlank() }
            ?.take(80)
        if (decoded != null) {
            if (nameId == 16 || (preferred == null && platformId == 3)) preferred = decoded
            if (fallback == null) fallback = decoded
        }
    }
    return preferred ?: fallback
}

internal fun sanitizeCustomFontDisplayName(raw: String?, fallback: String = "自定义字体"): String {
    val cleaned = raw.orEmpty()
        .replace('\n', ' ')
        .replace('\r', ' ')
        .filterNot { it == '\u0000' || it.isISOControl() }
        .trim()
    if (cleaned.isEmpty()) return fallback
    val builder = StringBuilder()
    var count = 0
    var i = 0
    while (i < cleaned.length && count < 80) {
        val cp = cleaned.codePointAt(i)
        builder.appendCodePoint(cp)
        i += Character.charCount(cp)
        count++
    }
    return builder.toString().ifBlank { fallback }
}

/** Runtime sanity check that Android's font engine can actually parse this file. */
internal fun verifyAndroidFontFile(file: File): Boolean = runCatching {
    if (!file.isFile || file.length() !in 1L..THEME_FONT_MAX_BYTES.toLong()) return@runCatching false
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val f = Font.Builder(file).build()
        val fam = FontFamily.Builder(f).build()
        Typeface.CustomFallbackBuilder(fam).setSystemFallback("sans-serif").build() != null
    } else {
        Typeface.createFromFile(file) != null
    }
}.getOrDefault(false)

/**
 * Renders a 1200x900 single-frame PNG specimen for Orbis Font Market (`preview.png`, <=10 MiB).
 * Uses CustomFallbackBuilder on API 29+ so partial fonts display cleanly with system fallback
 * and OpenType `calt` contextual alternates are shaped natively by Android HarfBuzz.
 */
internal fun renderFontPreviewPng(fontFile: File, title: String): ByteArray? = runCatching {
    if (!fontFile.isFile || fontFile.length() !in 1L..THEME_FONT_MAX_BYTES.toLong()) return@runCatching null
    val customTypeface: Typeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val f = Font.Builder(fontFile).build()
        val fam = FontFamily.Builder(f).build()
        Typeface.CustomFallbackBuilder(fam).setSystemFallback("sans-serif").build()
    } else {
        Typeface.createFromFile(fontFile) ?: return@runCatching null
    }
    val width = 1200
    val height = 900
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.parseColor("#FAF6F0"))
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFFDF9")
            style = Paint.Style.FILL
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#DED5C8")
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        val card = RectF(56f, 56f, width - 56f, height - 56f)
        canvas.drawRoundRect(card, 32f, 32f, cardPaint)
        canvas.drawRoundRect(card, 32f, 32f, borderPaint)

        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#766E76")
            textSize = 28f
            typeface = Typeface.SANS_SERIF
        }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#2B3548")
            textSize = 60f
            typeface = customTypeface
        }
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#303C56")
            textSize = 52f
            typeface = customTypeface
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4B5568")
            textSize = 40f
            typeface = customTypeface
        }
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E6DDD0")
            strokeWidth = 2f
        }

        val displayTitle = sanitizeCustomFontDisplayName(title, "Orbis 字体样张")
        val extLabel = fontFile.extension.uppercase().ifBlank { "FONT" }
        canvas.drawText("ORBIS FONT SPECIMEN · $extLabel", 104f, 134f, labelPaint)
        canvas.drawText(displayTitle.take(22), 104f, 224f, titlePaint)
        canvas.drawLine(104f, 268f, width - 104f, 268f, dividerPaint)

        val samples = listOf(
            "春风吹过窗台 · 落笔生花",
            "星星 · 啊啊啊啊啊",
            "一山一水　一日一月",
            "Aa Bb Cc Dd 0123456789",
        )
        var y = 368f
        samples.forEach { sample ->
            canvas.drawText(sample, 104f, y, linePaint)
            y += 98f
        }
        canvas.drawText("愿文字替你留住此刻的心意。", 104f, 770f, subPaint)

        val out = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return@runCatching null
        val png = out.toByteArray()
        png.takeIf { it.size in 1..THEME_FONT_MAX_BYTES }
    } finally {
        bitmap.recycle()
    }
}.getOrNull()

/**
 * Loads the bundled pure-Python stdlib font authoring starter (`xiaobi.py` + `example.json` + README)
 * matching `GET /creations/guide?kind=font`'s `starter` contract so AI can create TTFs offline.
 */
internal fun loadBundledFontStarter(context: Context): JsonObject {
    val assets = context.assets
    val sourceBytes = assets.open("orbis-font-starter/xiaobi.py").use { it.readBytes() }
    val sourceText = sourceBytes.toString(Charsets.UTF_8)
    val exampleText = assets.open("orbis-font-starter/example.json").use { it.readBytes() }.toString(Charsets.UTF_8)
    val readmeText = assets.open("orbis-font-starter/README.md").use { it.readBytes() }.toString(Charsets.UTF_8)
    val sha256 = MessageDigest.getInstance("SHA-256").digest(sourceBytes).joinToString("") { "%02x".format(it) }
    val exampleObj = Json.parseToJsonElement(exampleText).jsonObject
    return buildJsonObject {
        put("version", 1)
        put("language", "python3")
        put("source", sourceText)
        put("sha256", sha256)
        put("example", exampleObj)
        put("instructions", readmeText)
        put("command", "python3 xiaobi.py example.json font.ttf")
    }
}
