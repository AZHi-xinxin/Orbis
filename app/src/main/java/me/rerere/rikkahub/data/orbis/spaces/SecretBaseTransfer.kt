package me.rerere.rikkahub.data.orbis.spaces

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal enum class SecretBaseExportFormat(
    val id: String,
    val label: String,
    val extension: String,
    val mimeType: String,
) {
    TXT("txt", "纯文本 .txt（默认）", "txt", "text/plain"),
    MARKDOWN("md", "Markdown (.md)", "md", "text/markdown"),
    HTML("html", "HTML 离线书页 (.html)", "html", "text/html"),
    JSON("json", "原样 JSON (.json)", "json", "application/json"),
}

internal enum class SecretBaseBatchExportFormat(
    val id: String,
    val label: String,
    val extension: String,
    val mimeType: String,
) {
    TXT("txt", "合集 .txt（默认）", "txt", "text/plain"),
    MARKDOWN("md", "合集 Markdown (.md)", "md", "text/markdown"),
    HTML("html", "合集 HTML 书页 (.html)", "html", "text/html"),
    JSON("json", "无损 JSON (.json)", "json", "application/json"),
    ZIP("zip", "分篇打包 (.zip)", "zip", "application/zip"),
}

@Serializable
internal data class SecretBaseExportStoryRecord(
    val title: String,
    val prompt: String,
    val body: String = "",
    val paper: String = "letter",
    val pinned: Boolean = false,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

@Serializable
internal data class SecretBaseExportBundle(
    val format: String = SECRET_BASE_EXPORT_FORMAT,
    val ownerName: String = "",
    val exportedAt: Long = 0L,
    val stories: List<SecretBaseExportStoryRecord> = emptyList(),
)

data class SpaceStoryImportCandidate(
    val title: String,
    val prompt: String,
    val body: String = "",
    val paper: String = "letter",
    val pinned: Boolean = false,
)

internal const val SECRET_BASE_EXPORT_FORMAT = "orbis-secret-base-stories/1"
internal const val SECRET_BASE_ZIP_MANIFEST_NAME = "orbis-secret-base-stories.json"
internal const val SECRET_BASE_IMPORT_DEFAULT_PROMPT = "外部导入的番外"
private const val SECRET_BASE_MAX_IMPORT_FILE_BYTES = 16 * 1024 * 1024
private const val SECRET_BASE_MAX_ZIP_ENTRIES = 500
private const val SECRET_BASE_MAX_ZIP_BYTES = 32L * 1024 * 1024

private val secretBaseExportJson = Json {
    encodeDefaults = true
    prettyPrint = true
    ignoreUnknownKeys = true
}

private val secretBaseTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

private val paperLabels = mapOf(
    "letter" to "星笺",
    "kraft" to "牛皮纸",
    "floral" to "花笺",
    "journal" to "手账",
    "midnight" to "夜航",
)

private val paperLabelToId = paperLabels.entries.associate { (k, v) -> v to k } + mapOf(
    "信笺" to "letter",
    "手账点阵" to "journal",
    "午夜星纸" to "midnight",
)

internal fun secretBaseSafeFileStem(raw: String, fallback: String = "番外", maxUnits: Int = 60): String {
    val cleaned = raw
        .filterNot(Char::isISOControl)
        .replace(Regex("""[/\\:*?"<>|]+"""), "_")
        .replace(Regex("""\s+"""), " ")
        .trim('.', ' ', '_')
    val bounded = secretBaseCodePointPrefix(cleaned, maxUnits).trim('.', ' ', '_')
    return bounded.ifBlank { fallback }
}

internal fun secretBaseSuggestedSingleFileName(title: String, format: SecretBaseExportFormat): String =
    "${secretBaseSafeFileStem(title, fallback = "秘密基地番外")}.${format.extension}"

internal fun secretBaseSuggestedBatchFileName(ownerName: String, format: SecretBaseBatchExportFormat): String {
    val stem = secretBaseSafeFileStem(ownerName.ifBlank { "秘密基地" }, fallback = "秘密基地", maxUnits = 30)
    return if (format == SecretBaseBatchExportFormat.ZIP) "$stem-全部番外分篇.zip"
    else "$stem-全部番外合集.${format.extension}"
}

private fun secretBaseCodePointPrefix(text: String, maxCodePoints: Int): String {
    if (maxCodePoints <= 0 || text.isEmpty()) return ""
    val count = text.codePointCount(0, text.length)
    if (count <= maxCodePoints) return text
    return text.substring(0, text.offsetByCodePoints(0, maxCodePoints))
}

private fun secretBaseEscapeHtml(raw: String): String = buildString(raw.length + 16) {
    for (ch in raw) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(ch)
        }
    }
}

private fun secretBaseUtf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
    .onMalformedInput(CodingErrorAction.REPORT)
    .onUnmappableCharacter(CodingErrorAction.REPORT)
    .decode(ByteBuffer.wrap(bytes))
    .toString()
    .removePrefix("\uFEFF")

private fun formatStoryTimestamp(epochMs: Long, zone: ZoneId): String =
    if (epochMs > 0L) secretBaseTimeFormatter.format(Instant.ofEpochMilli(epochMs).atZone(zone)) else ""

private fun formatSingleStoryTxt(story: SpaceStory, zone: ZoneId): String = buildString {
    appendLine("《${story.title}》")
    appendLine("========================================")
    val paperName = paperLabels[story.paper] ?: story.paper
    appendLine("[信纸] $paperName")
    val timeText = formatStoryTimestamp(story.updatedAt, zone)
    if (timeText.isNotBlank()) appendLine("[更新时间] $timeText")
    appendLine()
    appendLine("【原番外指令】")
    appendLine(story.prompt.trimEnd())
    appendLine()
    appendLine("【番外正文】")
    appendLine(story.body.trimEnd().ifBlank { "（尚未落笔）" })
}

private fun formatSingleStoryMarkdown(story: SpaceStory, zone: ZoneId): String = buildString {
    appendLine("# ${story.title}")
    appendLine()
    val paperName = paperLabels[story.paper] ?: story.paper
    val timeText = formatStoryTimestamp(story.updatedAt, zone)
    val meta = listOfNotNull("信纸：$paperName", timeText.takeIf { it.isNotBlank() }?.let { "更新时间：$it" }).joinToString(" · ")
    appendLine("> $meta")
    appendLine()
    appendLine("## 原番外指令")
    appendLine()
    appendLine(story.prompt.trimEnd())
    appendLine()
    appendLine("## 番外正文")
    appendLine()
    appendLine(story.body.trimEnd().ifBlank { "（尚未落笔）" })
}

private fun paperColorsCss(paper: String): Pair<String, String> = when (paper) {
    "kraft" -> "#E8D6B6" to "#493F43"
    "floral" -> "#F9F0F2" to "#493F43"
    "journal" -> "#F0F2E8" to "#493F43"
    "midnight" -> "#252A43" to "#F5EBD9"
    else -> "#FBF7EE" to "#493F43"
}

private fun renderStoryArticleHtml(story: SpaceStory, anchorId: String, zone: ZoneId): String {
    val (bg, ink) = paperColorsCss(story.paper)
    val paperName = paperLabels[story.paper] ?: story.paper
    val timeText = formatStoryTimestamp(story.updatedAt, zone)
    val meta = listOfNotNull(paperName, timeText.takeIf { it.isNotBlank() }).joinToString(" · ")
    fun blocks(raw: String): String = raw.replace("\r\n", "\n").split("\n").joinToString("\n") { line ->
        if (line.isBlank()) "<div class=\"spacer\"></div>"
        else "<p>${secretBaseEscapeHtml(line)}</p>"
    }
    return """<article id="$anchorId" class="paper" style="background:$bg;color:$ink">
  <header>
    <h2>${secretBaseEscapeHtml(story.title)}</h2>
    <div class="meta">${secretBaseEscapeHtml(meta)}</div>
  </header>
  <section class="prompt">
    <div class="label">原番外指令</div>
    ${blocks(story.prompt.trimEnd())}
  </section>
  <section class="body">
    <div class="label">番外正文</div>
    ${blocks(story.body.trimEnd().ifBlank { "（尚未落笔）" })}
  </section>
</article>"""
}

private fun renderStoriesHtmlPage(
    pageTitle: String,
    stories: List<SpaceStory>,
    zone: ZoneId,
): String {
    val toc = if (stories.size > 1) buildString {
        append("<nav class=\"toc\"><div class=\"toc-title\">目录（共 ${stories.size} 篇）</div><ol>")
        stories.forEachIndexed { idx, s ->
            append("<li><a href=\"#story-${idx + 1}\">${secretBaseEscapeHtml(s.title)}</a></li>")
        }
        append("</ol></nav>")
    } else ""
    val articles = stories.mapIndexed { idx, story ->
        renderStoryArticleHtml(story, "story-${idx + 1}", zone)
    }.joinToString("\n")
    return """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>${secretBaseEscapeHtml(pageTitle)}</title>
<style>
  body { margin: 0; padding: 24px 16px 60px; font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Noto Sans CJK SC", serif; background: #F4EFE8; color: #3D3538; line-height: 1.85; }
  main { max-width: 740px; margin: 0 auto; display: flex; flex-direction: column; gap: 22px; }
  h1 { margin: 0 4px 2px; font-size: 1.45rem; }
  .toc { background: #FFFDF9; border: 1px solid #E6DCCF; border-radius: 16px; padding: 16px 20px; }
  .toc-title { font-weight: 600; margin-bottom: 8px; font-size: 0.95rem; }
  .toc ol { margin: 0; padding-left: 20px; }
  .toc a { color: inherit; text-decoration: none; }
  .toc a:hover { text-decoration: underline; }
  .paper { border-radius: 20px; padding: 26px 22px; box-shadow: 0 8px 24px rgba(45,35,30,0.08); }
  .paper h2 { margin: 0 0 6px; font-size: 1.32rem; line-height: 1.4; }
  .meta { opacity: 0.72; font-size: 0.84rem; margin-bottom: 18px; }
  .label { font-size: 0.8rem; letter-spacing: 0.06em; opacity: 0.68; margin-bottom: 8px; font-weight: 600; }
  .prompt { padding: 14px 16px; border-radius: 12px; background: rgba(128,128,128,0.09); margin-bottom: 18px; }
  p { margin: 0 0 10px; white-space: pre-wrap; word-break: break-word; }
  .spacer { height: 10px; }
</style>
</head>
<body>
<main>
  <h1>${secretBaseEscapeHtml(pageTitle)}</h1>
  $toc
  $articles
</main>
</body>
</html>
"""
}

private fun SpaceStory.toExportRecord() = SecretBaseExportStoryRecord(
    title = title,
    prompt = prompt,
    body = body,
    paper = paper,
    pinned = pinned,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun exportSecretBaseSingleStoryBytes(
    story: SpaceStory,
    ownerName: String,
    format: SecretBaseExportFormat,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): ByteArray {
    val text = when (format) {
        SecretBaseExportFormat.TXT -> formatSingleStoryTxt(story, zone)
        SecretBaseExportFormat.MARKDOWN -> formatSingleStoryMarkdown(story, zone)
        SecretBaseExportFormat.HTML -> renderStoriesHtmlPage(story.title, listOf(story), zone)
        SecretBaseExportFormat.JSON -> secretBaseExportJson.encodeToString(
            SecretBaseExportBundle(
                ownerName = ownerName,
                exportedAt = nowMs,
                stories = listOf(story.toExportRecord()),
            )
        )
    }
    return text.toByteArray(Charsets.UTF_8)
}

internal fun exportSecretBaseBatch(
    stories: List<SpaceStory>,
    ownerName: String,
    format: SecretBaseBatchExportFormat,
    output: OutputStream,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): Int {
    val ordered = stories.sortedWith(spaceStoryOrder)
    require(ordered.isNotEmpty()) { "space_export_empty" }
    val heading = if (ownerName.isBlank()) "秘密基地番外合集" else "$ownerName · 秘密基地番外合集"

    when (format) {
        SecretBaseBatchExportFormat.TXT -> {
            val text = buildString {
                appendLine(heading)
                appendLine("共 ${ordered.size} 篇 · 导出时间：${formatStoryTimestamp(nowMs, zone)}")
                appendLine()
                ordered.forEachIndexed { idx, story ->
                    appendLine("======== 第 ${idx + 1} 篇：《${story.title}》 ========")
                    append(formatSingleStoryTxt(story, zone))
                    if (idx + 1 < ordered.size) appendLine("\n")
                }
            }
            output.write(text.toByteArray(Charsets.UTF_8))
        }
        SecretBaseBatchExportFormat.MARKDOWN -> {
            val text = buildString {
                ordered.forEachIndexed { idx, story ->
                    if (idx > 0) appendLine("\n---\n")
                    append(formatSingleStoryMarkdown(story, zone))
                }
            }
            output.write(text.toByteArray(Charsets.UTF_8))
        }
        SecretBaseBatchExportFormat.HTML -> {
            val html = renderStoriesHtmlPage(heading, ordered, zone)
            output.write(html.toByteArray(Charsets.UTF_8))
        }
        SecretBaseBatchExportFormat.JSON -> {
            val json = secretBaseExportJson.encodeToString(
                SecretBaseExportBundle(
                    ownerName = ownerName,
                    exportedAt = nowMs,
                    stories = ordered.map { it.toExportRecord() },
                )
            )
            output.write(json.toByteArray(Charsets.UTF_8))
        }
        SecretBaseBatchExportFormat.ZIP -> {
            val usedNames = mutableSetOf<String>()
            ZipOutputStream(output).use { zip ->
                ordered.forEachIndexed { idx, story ->
                    val prefix = "%02d".format(idx + 1)
                    val stem = secretBaseSafeFileStem(story.title, fallback = "番外$prefix", maxUnits = 48)
                    var fileName = "$prefix-$stem.txt"
                    var suffix = 2
                    while (!usedNames.add(fileName.lowercase())) {
                        fileName = "$prefix-$stem-$suffix.txt"
                        suffix++
                    }
                    zip.putNextEntry(ZipEntry(fileName))
                    zip.write(formatSingleStoryTxt(story, zone).toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                val manifestBytes = secretBaseExportJson.encodeToString(
                    SecretBaseExportBundle(
                        ownerName = ownerName,
                        exportedAt = nowMs,
                        stories = ordered.map { it.toExportRecord() },
                    )
                ).toByteArray(Charsets.UTF_8)
                zip.putNextEntry(ZipEntry(SECRET_BASE_ZIP_MANIFEST_NAME))
                zip.write(manifestBytes)
                zip.closeEntry()
            }
        }
    }
    return ordered.size
}

internal fun exportSecretBaseBatchBytes(
    stories: List<SpaceStory>,
    ownerName: String,
    format: SecretBaseBatchExportFormat,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): ByteArray = ByteArrayOutputStream().also { out ->
    exportSecretBaseBatch(stories, ownerName, format, out, nowMs, zone)
}.toByteArray()

private fun isZipArchive(bytes: ByteArray, fileName: String?): Boolean {
    if (fileName?.endsWith(".zip", ignoreCase = true) == true) return true
    if (bytes.size < 4) return false
    return bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
        ((bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()) ||
            (bytes[2] == 0x05.toByte() && bytes[3] == 0x06.toByte()))
}

internal fun parseSecretBaseImportFile(rawName: String?, rawBytes: ByteArray): List<SpaceStoryImportCandidate> {
    if (isZipArchive(rawBytes, rawName)) {
        return parseSecretBaseZipInputStream(ByteArrayInputStream(rawBytes))
    }
    require(rawBytes.size in 1..SECRET_BASE_MAX_IMPORT_FILE_BYTES) { "space_import_invalid" }
    val text = secretBaseUtf8(rawBytes)
    require(text.isNotBlank()) { "space_story_empty" }
    val fallbackTitle = rawName
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.substringBeforeLast('.')
        ?.filterNot(Char::isISOControl)
        ?.let { secretBaseCodePointPrefix(it.trim(), 100) }
        ?.ifBlank { null }
        ?: "导入的番外"
    return parseSecretBaseTextOrJson(fallbackTitle, text)
}

private fun parseSecretBaseTextOrJson(fallbackTitle: String, rawText: String): List<SpaceStoryImportCandidate> {
    val normalized = rawText.replace("\r\n", "\n").replace("\r", "\n")
    val trimmed = normalized.trim()
    if (trimmed.isEmpty()) return emptyList()

    if (trimmed.startsWith("{")) {
        val bundle = runCatching { secretBaseExportJson.decodeFromString<SecretBaseExportBundle>(trimmed) }.getOrNull()
        if (bundle != null && bundle.format == SECRET_BASE_EXPORT_FORMAT && bundle.stories.isNotEmpty()) {
            return bundle.stories.mapNotNull { sanitizeStoryImportRecord(it, fallbackTitle) }
        }
        val single = runCatching { secretBaseExportJson.decodeFromString<SecretBaseExportStoryRecord>(trimmed) }.getOrNull()
        if (single != null && (single.title.isNotBlank() || single.prompt.isNotBlank() || single.body.isNotBlank())) {
            return listOfNotNull(sanitizeStoryImportRecord(single, fallbackTitle))
        }
    }

    // Multi-story TXT collection generated by Orbis
    val multiTxtHeader = Regex("""(?m)^======== 第 \d+ 篇：《.+》 ========\s*$""")
    val txtMatches = multiTxtHeader.findAll(normalized).toList()
    if (txtMatches.isNotEmpty()) {
        val sections = mutableListOf<String>()
        txtMatches.forEachIndexed { idx, match ->
            val start = match.range.last + 1
            val end = if (idx + 1 < txtMatches.size) txtMatches[idx + 1].range.first else normalized.length
            sections += normalized.substring(start, end).trim()
        }
        return sections.mapIndexedNotNull { idx, section ->
            parseSingleStructuredOrPlainStory("$fallbackTitle-${idx + 1}", section)
        }
    }

    // Multi-story Markdown collection generated by Orbis
    if (normalized.contains("\n---\n") && normalized.contains("## 原番外指令") && normalized.contains("## 番外正文")) {
        val sections = normalized.split(Regex("""\n---\n+(?=# )"""))
        if (sections.size > 1) {
            return sections.mapIndexedNotNull { idx, section ->
                parseSingleStructuredOrPlainStory("$fallbackTitle-${idx + 1}", section.trim())
            }
        }
    }

    return listOfNotNull(parseSingleStructuredOrPlainStory(fallbackTitle, normalized))
}

private fun sanitizeStoryImportRecord(
    record: SecretBaseExportStoryRecord,
    fallbackTitle: String,
): SpaceStoryImportCandidate? {
    val cleanTitle = record.title
        .filterNot(Char::isISOControl)
        .let { secretBaseCodePointPrefix(it.trim(), 120) }
        .ifBlank { fallbackTitle }
    val cleanPrompt = record.prompt.replace("\u0000", "").trim()
        .ifBlank { SECRET_BASE_IMPORT_DEFAULT_PROMPT }
        .let { secretBaseCodePointPrefix(it, CompanionSpaceLimits.STORY_CHARS) }
    val cleanBody = record.body.replace("\u0000", "").trimEnd()
        .let { secretBaseCodePointPrefix(it, CompanionSpaceLimits.STORY_CHARS) }
    if (cleanPrompt == SECRET_BASE_IMPORT_DEFAULT_PROMPT && cleanBody.isBlank()) return null
    val paper = record.paper.takeIf { it in CompanionSpaceLimits.papers } ?: "letter"
    return SpaceStoryImportCandidate(
        title = cleanTitle,
        prompt = cleanPrompt,
        body = cleanBody,
        paper = paper,
        pinned = record.pinned,
    )
}

private fun parseSingleStructuredOrPlainStory(
    fallbackTitle: String,
    text: String,
): SpaceStoryImportCandidate? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null

    var title = fallbackTitle
    var paper = "letter"

    val firstLine = trimmed.lineSequence().first().trim()
    if (firstLine.startsWith("《") && firstLine.endsWith("》") && firstLine.length > 2) {
        title = firstLine.removePrefix("《").removeSuffix("》").trim().ifBlank { fallbackTitle }
    } else if (firstLine.startsWith("# ")) {
        title = firstLine.removePrefix("# ").trim().ifBlank { fallbackTitle }
    }

    Regex("""(?m)^\[信纸]\s*(.+)$""").find(trimmed)?.groupValues?.get(1)?.trim()?.let { label ->
        paper = paperLabelToId[label] ?: label.takeIf { it in CompanionSpaceLimits.papers } ?: "letter"
    }
    Regex("""(?m)^>\s*信纸：([^·\n]+)""").find(trimmed)?.groupValues?.get(1)?.trim()?.let { label ->
        paper = paperLabelToId[label] ?: label.takeIf { it in CompanionSpaceLimits.papers } ?: "letter"
    }

    // Check Orbis TXT structured markers
    val txtPromptIdx = trimmed.indexOf("【原番外指令】")
    val txtBodyIdx = trimmed.indexOf("【番外正文】")
    if (txtPromptIdx >= 0 && txtBodyIdx > txtPromptIdx) {
        val promptPart = trimmed.substring(txtPromptIdx + "【原番外指令】".length, txtBodyIdx).trim()
        val rawBodyPart = trimmed.substring(txtBodyIdx + "【番外正文】".length).trim()
        val bodyPart = if (rawBodyPart == "（尚未落笔）") "" else rawBodyPart
        return sanitizeStoryImportRecord(
            SecretBaseExportStoryRecord(title = title, prompt = promptPart, body = bodyPart, paper = paper),
            fallbackTitle,
        )
    }

    // Check Orbis Markdown structured markers
    val mdPromptIdx = trimmed.indexOf("## 原番外指令")
    val mdBodyIdx = trimmed.indexOf("## 番外正文")
    if (mdPromptIdx >= 0 && mdBodyIdx > mdPromptIdx) {
        val promptPart = trimmed.substring(mdPromptIdx + "## 原番外指令".length, mdBodyIdx).trim()
        val rawBodyPart = trimmed.substring(mdBodyIdx + "## 番外正文".length).trim()
        val bodyPart = if (rawBodyPart == "（尚未落笔）") "" else rawBodyPart
        return sanitizeStoryImportRecord(
            SecretBaseExportStoryRecord(title = title, prompt = promptPart, body = bodyPart, paper = paper),
            fallbackTitle,
        )
    }

    // Plain external .txt / .md: preserve entire text as story body (strip leading `# title` line if matched)
    val bodyContent = if (firstLine.startsWith("# ")) {
        trimmed.substringAfter('\n', "").trimStart('\n').ifBlank { trimmed }
    } else trimmed
    return sanitizeStoryImportRecord(
        SecretBaseExportStoryRecord(
            title = title,
            prompt = SECRET_BASE_IMPORT_DEFAULT_PROMPT,
            body = bodyContent,
            paper = paper,
        ),
        fallbackTitle,
    )
}

internal fun parseSecretBaseZipInputStream(input: InputStream): List<SpaceStoryImportCandidate> {
    val files = linkedMapOf<String, ByteArray>()
    var totalBytes = 0L
    var entryCount = 0

    ZipInputStream(input).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            entryCount++
            require(entryCount <= SECRET_BASE_MAX_ZIP_ENTRIES) { "space_import_too_many" }
            if (entry.isDirectory) {
                zip.closeEntry()
                continue
            }
            val normalizedName = entry.name.replace('\\', '/').trim()
            if (normalizedName.isEmpty() ||
                normalizedName.startsWith("/") ||
                normalizedName.contains('\u0000') ||
                normalizedName.split('/').any { it == ".." } ||
                normalizedName.startsWith("__MACOSX/") ||
                normalizedName.substringAfterLast('/').startsWith("._")
            ) {
                zip.closeEntry()
                continue
            }
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val read = zip.read(buf)
                if (read < 0) break
                totalBytes += read
                require(totalBytes <= SECRET_BASE_MAX_ZIP_BYTES) { "space_import_too_large" }
                require(out.size() + read <= SECRET_BASE_MAX_IMPORT_FILE_BYTES) { "space_import_too_large" }
                out.write(buf, 0, read)
            }
            zip.closeEntry()
            files[normalizedName] = out.toByteArray()
        }
    }

    files[SECRET_BASE_ZIP_MANIFEST_NAME]?.let { manifestRaw ->
        val text = runCatching { secretBaseUtf8(manifestRaw) }.getOrNull()
        val bundle = text?.let { runCatching { secretBaseExportJson.decodeFromString<SecretBaseExportBundle>(it) }.getOrNull() }
        if (bundle != null && bundle.format == SECRET_BASE_EXPORT_FORMAT && bundle.stories.isNotEmpty()) {
            return bundle.stories.mapIndexedNotNull { idx, rec ->
                sanitizeStoryImportRecord(rec, "导入的番外-${idx + 1}")
            }
        }
    }

    val supportedExts = setOf("txt", "md", "json")
    val results = mutableListOf<SpaceStoryImportCandidate>()
    for ((name, raw) in files.entries.sortedBy { it.key }) {
        if (name == SECRET_BASE_ZIP_MANIFEST_NAME) continue
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in supportedExts) continue
        val text = runCatching { secretBaseUtf8(raw) }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
        val fallbackTitle = name.substringAfterLast('/').substringBeforeLast('.')
            .filterNot(Char::isISOControl)
            .let { secretBaseCodePointPrefix(it.trim(), 100) }
            .ifBlank { "导入的番外" }
        results += parseSecretBaseTextOrJson(fallbackTitle, text)
    }
    return results
}
