package me.rerere.rikkahub.data.orbis.gallery

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal enum class GalleryExportFormat(
    val id: String,
    val label: String,
    val extension: String,
    val mimeType: String,
) {
    HTML("html", "HTML（默认）", "html", "text/html"),
    TXT("txt", "纯文本 (.txt)", "txt", "text/plain"),
    MARKDOWN("md", "Markdown (.md)", "md", "text/markdown"),
    JSON("json", "原样 JSON (.json)", "json", "application/json"),
}

@Serializable
internal data class GalleryExportAnswerSummary(
    val actor: String,
    val revision: Int,
    val createdAt: Long,
    val answers: Map<String, List<String>>,
)

@Serializable
internal data class GalleryItemExportDocument(
    val format: String = GALLERY_ITEM_EXPORT_FORMAT,
    val title: String,
    val kind: String,
    val content: String,
    val favorite: Boolean = false,
    val pinned: Boolean = false,
    val revision: Int = 1,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val answers: List<GalleryExportAnswerSummary> = emptyList(),
)

@Serializable
internal data class GalleryZipManifestEntry(
    val file: String,
    val title: String,
    val kind: String,
    val favorite: Boolean = false,
    val pinned: Boolean = false,
    val originalFile: String? = null,
)

@Serializable
internal data class GalleryZipManifest(
    val format: String = GALLERY_ZIP_MANIFEST_FORMAT,
    val shelfName: String = "",
    val exportFormat: String = GalleryExportFormat.HTML.id,
    val exportedAt: Long = 0L,
    val items: List<GalleryZipManifestEntry> = emptyList(),
)

internal data class GalleryImportCandidate(
    val title: String,
    val kind: String,
    val content: String,
    val favorite: Boolean = false,
    val pinned: Boolean = false,
)

internal data class GalleryBatchImportResult(
    val imported: Int,
    val skipped: Int,
)

internal const val GALLERY_ITEM_EXPORT_FORMAT = "orbis-gallery-item/1"
internal const val GALLERY_ZIP_MANIFEST_FORMAT = "orbis-gallery-zip/1"
internal const val GALLERY_ZIP_MANIFEST_NAME = "orbis-gallery-manifest.json"
private const val GALLERY_ZIP_MAX_ENTRIES = 600
private const val GALLERY_ZIP_MAX_UNCOMPRESSED_BYTES = 64L * 1024 * 1024

private val galleryExportPrettyJson = Json {
    encodeDefaults = true
    prettyPrint = true
    ignoreUnknownKeys = true
}

private val galleryDateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

internal fun gallerySafeFileStem(raw: String, fallback: String = "作品", maxUnits: Int = 60): String {
    val cleaned = raw
        .filterNot(Char::isISOControl)
        .replace(Regex("""[/\\:*?"<>|]+"""), "_")
        .replace(Regex("""\s+"""), " ")
        .trim('.', ' ', '_')
    val bounded = galleryTextPrefix(cleaned, maxUnits).trim('.', ' ', '_')
    return bounded.ifBlank { fallback }
}

internal fun gallerySuggestedSingleFileName(title: String, format: GalleryExportFormat): String =
    "${gallerySafeFileStem(title, fallback = "格子作品")}.${format.extension}"

internal fun gallerySuggestedBatchFileName(shelfTitle: String, format: GalleryExportFormat): String =
    "${gallerySafeFileStem(shelfTitle, fallback = "格子")}-${format.extension}-全部导出.zip"

internal fun galleryEscapeHtml(raw: String): String = buildString(raw.length + 16) {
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

private fun formatGalleryTimestamp(epochMs: Long, zone: ZoneId): String =
    if (epochMs > 0L) galleryDateFormatter.format(Instant.ofEpochMilli(epochMs).atZone(zone)) else ""

private fun htmlToReadablePlainText(html: String): String {
    val doc = Jsoup.parse(html)
    doc.select("script,style,noscript,template").remove()
    doc.outputSettings(Document.OutputSettings().prettyPrint(false))
    doc.select("br").append("\\n")
    doc.select("p,div,section,article,header,footer,h1,h2,h3,h4,h5,h6,li,tr,blockquote,hr").prepend("\\n")
    val extracted = doc.text()
        .replace("\\n", "\n")
        .lines()
        .map { it.trimEnd() }
        .joinToString("\n")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
    return extracted.ifBlank { html.trim() }
}

private fun formatQuestionnairePlainText(
    title: String,
    form: GalleryQuestionnaire,
    answers: List<GalleryAnswers>,
    zone: ZoneId,
    markdown: Boolean,
): String = buildString {
    if (markdown) appendLine("# $title") else appendLine(title)
    appendLine()
    val respondentLabel = if (form.respondent == "ai") "由 AI 填写" else "由人类填写"
    appendLine(if (markdown) "> 问卷 · $respondentLabel · 共 ${form.questions.size} 题" else "类型：问卷（$respondentLabel，共 ${form.questions.size} 题）")
    if (form.description.isNotBlank()) {
        appendLine()
        appendLine(form.description.trim())
    }
    appendLine()
    appendLine(if (markdown) "## 题目" else "【题目】")
    appendLine()
    form.questions.forEachIndexed { idx, q ->
        val req = if (q.required) "（必填）" else ""
        val typeLabel = when (q.type) {
            "single" -> "单选"
            "multiple" -> "多选"
            else -> "问答"
        }
        appendLine("${idx + 1}. [$typeLabel] ${q.text}$req")
        q.options.forEach { opt -> appendLine("   - $opt") }
    }
    if (answers.isNotEmpty()) {
        appendLine()
        appendLine(if (markdown) "## 已提交答案（${answers.size} 份）" else "【已提交答案（${answers.size} 份）】")
        answers.forEachIndexed { idx, sub ->
            appendLine()
            val who = if (sub.ref.actor == "human") "人类本人" else "AI"
            val whenText = formatGalleryTimestamp(sub.ref.createdAt, zone)
            val header = "第 ${idx + 1} 份 · $who · 第 ${sub.ref.revision} 版" + if (whenText.isNotBlank()) " · $whenText" else ""
            appendLine(if (markdown) "### $header" else "--- $header ---")
            sub.questions.forEachIndexed { qIdx, q ->
                val ans = sub.answers[q.id].orEmpty().joinToString("；").ifBlank { "未填写" }
                appendLine("${qIdx + 1}. ${q.text}")
                appendLine("   答：$ans")
            }
        }
    }
}

private fun renderTextAsHtml(
    title: String,
    author: String,
    revision: Int,
    updatedAt: Long,
    body: String,
    zone: ZoneId,
): String {
    val who = if (author == "ai") "伙伴创作" else "人类导入"
    val timeText = formatGalleryTimestamp(updatedAt, zone)
    val meta = listOfNotNull("第 $revision 版", who, timeText.takeIf { it.isNotBlank() }).joinToString(" · ")
    val paragraphs = body
        .replace("\r\n", "\n")
        .split("\n")
        .joinToString("\n") { line ->
            if (line.isBlank()) "<div class=\"spacer\"></div>"
            else "<p>${galleryEscapeHtml(line)}</p>"
        }
    return """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>${galleryEscapeHtml(title)}</title>
<style>
  :root { color-scheme: light dark; }
  body { margin: 0; padding: 28px 18px 56px; font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Noto Sans CJK SC", sans-serif; background: #FAF6F0; color: #3D3538; line-height: 1.82; }
  main { max-width: 720px; margin: 0 auto; background: #FFFDF9; border: 1px solid #EAE0D5; border-radius: 18px; padding: 28px 24px; box-shadow: 0 8px 26px rgba(61,53,56,0.06); }
  h1 { margin: 0 0 8px; font-size: 1.45rem; line-height: 1.35; }
  .meta { color: #8A7D82; font-size: 0.85rem; margin-bottom: 20px; padding-bottom: 14px; border-bottom: 1px solid #EFE6DC; }
  p { margin: 0 0 10px; white-space: pre-wrap; word-break: break-word; }
  .spacer { height: 10px; }
  @media (prefers-color-scheme: dark) {
    body { background: #191B24; color: #ECE6DF; }
    main { background: #222533; border-color: #35394D; box-shadow: none; }
    .meta { color: #A6A0B0; border-bottom-color: #35394D; }
  }
</style>
</head>
<body>
<main>
  <h1>${galleryEscapeHtml(title)}</h1>
  <div class="meta">${galleryEscapeHtml(meta)}</div>
  <article>$paragraphs</article>
</main>
</body>
</html>
"""
}

private fun renderQuestionnaireAsHtml(
    title: String,
    form: GalleryQuestionnaire,
    answers: List<GalleryAnswers>,
    revision: Int,
    updatedAt: Long,
    zone: ZoneId,
): String {
    val respondentLabel = if (form.respondent == "ai") "由 AI 填写" else "由人类填写"
    val timeText = formatGalleryTimestamp(updatedAt, zone)
    val meta = listOfNotNull("问卷 · $respondentLabel", "第 $revision 版", "${form.questions.size} 道题", timeText.takeIf { it.isNotBlank() }).joinToString(" · ")
    val questionsHtml = buildString {
        form.questions.forEachIndexed { idx, q ->
            val req = if (q.required) "<span class=\"tag\">必填</span>" else ""
            append("<div class=\"q\"><h3>${idx + 1}. ${galleryEscapeHtml(q.text)} $req</h3>")
            if (q.options.isNotEmpty()) {
                append("<ul>")
                q.options.forEach { opt -> append("<li>${galleryEscapeHtml(opt)}</li>") }
                append("</ul>")
            }
            append("</div>\n")
        }
    }
    val answersHtml = if (answers.isEmpty()) "" else buildString {
        append("<section class=\"answers\"><h2>已提交答案（${answers.size} 份）</h2>")
        answers.forEachIndexed { idx, sub ->
            val who = if (sub.ref.actor == "human") "人类本人" else "AI"
            val whenText = formatGalleryTimestamp(sub.ref.createdAt, zone)
            append("<div class=\"card\"><div class=\"submeta\">第 ${idx + 1} 份 · ${galleryEscapeHtml(who)} · 第 ${sub.ref.revision} 版${if (whenText.isNotBlank()) " · ${galleryEscapeHtml(whenText)}" else ""}</div>")
            sub.questions.forEachIndexed { qIdx, q ->
                val ans = sub.answers[q.id].orEmpty().joinToString("；").ifBlank { "未填写" }
                append("<div class=\"qa\"><div class=\"qtext\">${qIdx + 1}. ${galleryEscapeHtml(q.text)}</div><div class=\"atext\">${galleryEscapeHtml(ans)}</div></div>")
            }
            append("</div>")
        }
        append("</section>")
    }
    val descHtml = if (form.description.isBlank()) "" else "<p class=\"desc\">${galleryEscapeHtml(form.description.trim())}</p>"
    return """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>${galleryEscapeHtml(title)}</title>
<style>
  :root { color-scheme: light dark; }
  body { margin: 0; padding: 28px 18px 56px; font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Noto Sans CJK SC", sans-serif; background: #F5F2FB; color: #342E42; line-height: 1.7; }
  main { max-width: 740px; margin: 0 auto; background: #FFFFFF; border: 1px solid #E5DFF2; border-radius: 18px; padding: 28px 24px; }
  h1 { margin: 0 0 8px; font-size: 1.45rem; }
  h2 { margin: 28px 0 12px; font-size: 1.15rem; }
  h3 { margin: 0 0 6px; font-size: 1rem; font-weight: 600; }
  .meta, .submeta { color: #7C7390; font-size: 0.85rem; }
  .meta { margin-bottom: 16px; padding-bottom: 14px; border-bottom: 1px solid #EFEBF7; }
  .desc { background: #F8F6FC; padding: 12px 14px; border-radius: 12px; white-space: pre-wrap; }
  .q { margin: 14px 0; padding: 12px 14px; border-radius: 12px; background: #FAF9FD; }
  .q ul { margin: 6px 0 0 18px; padding: 0; }
  .tag { display: inline-block; font-size: 0.72rem; padding: 1px 6px; border-radius: 99px; background: #EDE5FA; color: #5D4299; vertical-align: middle; }
  .card { margin: 12px 0; padding: 14px 16px; border: 1px solid #E5DFF2; border-radius: 14px; }
  .qa { margin-top: 10px; }
  .qtext { font-weight: 600; font-size: 0.92rem; }
  .atext { margin-top: 3px; white-space: pre-wrap; color: #4A425A; }
  @media (prefers-color-scheme: dark) {
    body { background: #181722; color: #EDE9F5; }
    main { background: #222031; border-color: #383450; }
    .meta, .submeta { color: #A9A1BE; border-bottom-color: #383450; }
    .desc, .q { background: #2A273D; }
    .card { border-color: #383450; }
    .atext { color: #D7D1E6; }
  }
</style>
</head>
<body>
<main>
  <h1>${galleryEscapeHtml(title)}</h1>
  <div class="meta">${galleryEscapeHtml(meta)}</div>
  $descHtml
  <section>$questionsHtml</section>
  $answersHtml
</main>
</body>
</html>
"""
}

internal fun exportGalleryItemBytes(
    item: GalleryItem,
    revision: Int,
    body: String,
    answers: List<GalleryAnswers>,
    format: GalleryExportFormat,
    zone: ZoneId = ZoneId.systemDefault(),
): ByteArray {
    val text = when (format) {
        GalleryExportFormat.HTML -> when (item.kind) {
            "html" -> body
            "questionnaire" -> {
                val form = runCatching { parseGalleryQuestionnaire(body) }.getOrNull()
                if (form != null) renderQuestionnaireAsHtml(item.title, form, answers, revision, item.updatedAt, zone)
                else renderTextAsHtml(item.title, item.author, revision, item.updatedAt, body, zone)
            }
            else -> renderTextAsHtml(item.title, item.author, revision, item.updatedAt, body, zone)
        }
        GalleryExportFormat.TXT -> when (item.kind) {
            "html" -> buildString {
                appendLine(item.title)
                appendLine("=".repeat(minOf(item.title.length * 2, 40).coerceAtLeast(8)))
                appendLine()
                appendLine(htmlToReadablePlainText(body))
            }
            "questionnaire" -> {
                val form = runCatching { parseGalleryQuestionnaire(body) }.getOrNull()
                if (form != null) formatQuestionnairePlainText(item.title, form, answers, zone, markdown = false)
                else body
            }
            else -> buildString {
                appendLine(item.title)
                appendLine("=".repeat(minOf(item.title.length * 2, 40).coerceAtLeast(8)))
                appendLine()
                appendLine(body)
            }
        }
        GalleryExportFormat.MARKDOWN -> when (item.kind) {
            "html" -> buildString {
                appendLine("# ${item.title}")
                appendLine()
                appendLine(htmlToReadablePlainText(body))
            }
            "questionnaire" -> {
                val form = runCatching { parseGalleryQuestionnaire(body) }.getOrNull()
                if (form != null) formatQuestionnairePlainText(item.title, form, answers, zone, markdown = true)
                else "# ${item.title}\n\n```json\n$body\n```\n"
            }
            else -> buildString {
                appendLine("# ${item.title}")
                appendLine()
                appendLine(body)
            }
        }
        GalleryExportFormat.JSON -> {
            val doc = GalleryItemExportDocument(
                title = item.title,
                kind = item.kind,
                content = body,
                favorite = item.favorite,
                pinned = item.pinned,
                revision = revision,
                createdAt = item.createdAt,
                updatedAt = item.updatedAt,
                answers = answers.map {
                    GalleryExportAnswerSummary(
                        actor = it.ref.actor,
                        revision = it.ref.revision,
                        createdAt = it.ref.createdAt,
                        answers = it.answers,
                    )
                },
            )
            galleryExportPrettyJson.encodeToString(doc)
        }
    }
    return text.toByteArray(Charsets.UTF_8)
}

internal fun exportGalleryShelfZip(
    repo: GalleryRepository,
    shelfTitle: String,
    format: GalleryExportFormat,
    output: OutputStream,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): Int {
    val snapshot = repo.snapshot()
    val activeItems = snapshot.items.filter { it.deletedAt == null }.sortedWith(galleryItemOrder)
    require(activeItems.isNotEmpty()) { "gallery_export_empty" }

    val usedNames = mutableSetOf<String>()
    val manifestEntries = mutableListOf<GalleryZipManifestEntry>()

    ZipOutputStream(output).use { zip ->
        activeItems.forEachIndexed { idx, item ->
            val revision = item.current.revision
            val body = repo.body(item.id, revision)
            val itemAnswers = if (item.kind == "questionnaire") {
                snapshot.answers
                    .filter { it.itemId == item.id }
                    .mapNotNull { ref -> runCatching { repo.answers(ref.id) }.getOrNull() }
            } else emptyList()

            val prefix = "%02d".format(idx + 1)
            val stem = gallerySafeFileStem(item.title, fallback = "作品$prefix", maxUnits = 48)
            var fileName = "$prefix-$stem.${format.extension}"
            var suffix = 2
            while (!usedNames.add(fileName.lowercase())) {
                fileName = "$prefix-$stem-$suffix.${format.extension}"
                suffix++
            }

            val exportedBytes = exportGalleryItemBytes(item, revision, body, itemAnswers, format, zone)
            zip.putNextEntry(ZipEntry(fileName))
            zip.write(exportedBytes)
            zip.closeEntry()

            val losslessDirectly = (format == GalleryExportFormat.HTML && item.kind == "html") ||
                format == GalleryExportFormat.JSON
            val rawFile = if (losslessDirectly) null else ".orbis-raw/$prefix-${item.id}.txt"
            if (rawFile != null) {
                zip.putNextEntry(ZipEntry(rawFile))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }

            manifestEntries += GalleryZipManifestEntry(
                file = fileName,
                title = item.title,
                kind = item.kind,
                favorite = item.favorite,
                pinned = item.pinned,
                originalFile = rawFile,
            )
        }

        val manifest = GalleryZipManifest(
            shelfName = shelfTitle,
            exportFormat = format.id,
            exportedAt = nowMs,
            items = manifestEntries,
        )
        val manifestBytes = galleryExportPrettyJson.encodeToString(manifest).toByteArray(Charsets.UTF_8)
        zip.putNextEntry(ZipEntry(GALLERY_ZIP_MANIFEST_NAME))
        zip.write(manifestBytes)
        zip.closeEntry()
    }
    return activeItems.size
}

internal fun exportGalleryShelfZipBytes(
    repo: GalleryRepository,
    shelfTitle: String,
    format: GalleryExportFormat,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): ByteArray = ByteArrayOutputStream().also { out ->
    exportGalleryShelfZip(repo, shelfTitle, format, out, nowMs, zone)
}.toByteArray()

internal fun isLikelyZipBytes(bytes: ByteArray, fileName: String? = null): Boolean {
    if (fileName?.endsWith(".zip", ignoreCase = true) == true) return true
    if (bytes.size < 4) return false
    return bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
        ((bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()) ||
            (bytes[2] == 0x05.toByte() && bytes[3] == 0x06.toByte()))
}

internal fun parseGalleryImportFile(rawName: String?, rawBytes: ByteArray): List<GalleryImportCandidate> {
    if (isLikelyZipBytes(rawBytes, rawName)) {
        return parseGalleryZipInputStream(ByteArrayInputStream(rawBytes))
    }
    require(rawBytes.size <= GalleryLimits.BODY_BYTES) { "gallery_file_too_large" }
    val content = galleryImportText(galleryUtf8(rawBytes))
    require(content.isNotBlank()) { "gallery_body_empty" }
    val fallbackTitle = rawName
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.substringBeforeLast('.')
        ?.filterNot(Char::isISOControl)
        ?.let { galleryTextPrefix(it, 100) }
        ?.ifBlank { null }
        ?: "导入的作品"
    return listOf(parseGallerySingleTextCandidate(fallbackTitle, rawName, content))
}

private fun parseGallerySingleTextCandidate(
    fallbackTitle: String,
    rawName: String?,
    content: String,
): GalleryImportCandidate {
    val trimmed = content.trimStart()
    if (trimmed.startsWith("{")) {
        val exportedDoc = runCatching {
            galleryExportPrettyJson.decodeFromString<GalleryItemExportDocument>(trimmed)
        }.getOrNull()
        if (exportedDoc != null && exportedDoc.format == GALLERY_ITEM_EXPORT_FORMAT && exportedDoc.kind in GalleryLimits.kinds && exportedDoc.content.isNotBlank()) {
            val cleanTitle = exportedDoc.title.filterNot(Char::isISOControl).let { galleryTextPrefix(it.trim(), 120) }.ifBlank { fallbackTitle }
            if (exportedDoc.kind == "questionnaire") parseGalleryQuestionnaire(exportedDoc.content)
            return GalleryImportCandidate(
                title = cleanTitle,
                kind = exportedDoc.kind,
                content = exportedDoc.content,
                favorite = exportedDoc.favorite,
                pinned = exportedDoc.pinned,
            )
        }
        if (runCatching { parseGalleryQuestionnaire(trimmed) }.isSuccess) {
            return GalleryImportCandidate(
                title = fallbackTitle,
                kind = "questionnaire",
                content = trimmed,
            )
        }
    }
    val ext = rawName?.substringAfterLast('.', "")?.lowercase().orEmpty()
    val kind = when {
        ext == "html" || ext == "htm" -> "html"
        ext == "txt" || ext == "md" -> if (trimmed.startsWith("<!doctype", ignoreCase = true) || trimmed.startsWith("<html", ignoreCase = true)) "html" else "text"
        trimmed.startsWith("<") -> "html"
        else -> "text"
    }
    return GalleryImportCandidate(title = fallbackTitle, kind = kind, content = content)
}

internal fun parseGalleryZipInputStream(input: InputStream): List<GalleryImportCandidate> {
    val files = linkedMapOf<String, ByteArray>()
    var totalUncompressed = 0L
    var entryCount = 0

    ZipInputStream(input).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            entryCount++
            require(entryCount <= GALLERY_ZIP_MAX_ENTRIES) { "gallery_zip_too_many_entries" }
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
                totalUncompressed += read
                require(totalUncompressed <= GALLERY_ZIP_MAX_UNCOMPRESSED_BYTES) { "gallery_file_too_large" }
                require(out.size() + read <= GalleryLimits.BODY_BYTES) { "gallery_file_too_large" }
                out.write(buf, 0, read)
            }
            zip.closeEntry()
            files[normalizedName] = out.toByteArray()
        }
    }

    val manifestBytes = files[GALLERY_ZIP_MANIFEST_NAME]
    if (manifestBytes != null) {
        val manifest = runCatching {
            galleryExportPrettyJson.decodeFromString<GalleryZipManifest>(galleryImportText(galleryUtf8(manifestBytes)))
        }.getOrNull()
        if (manifest != null && manifest.format == GALLERY_ZIP_MANIFEST_FORMAT) {
            val result = mutableListOf<GalleryImportCandidate>()
            for (item in manifest.items) {
                if (item.kind !in GalleryLimits.kinds) continue
                val sourcePath = item.originalFile?.takeIf { it in files } ?: item.file
                val raw = files[sourcePath] ?: continue
                val text = runCatching { galleryImportText(galleryUtf8(raw)) }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
                val cleanTitle = item.title.filterNot(Char::isISOControl).let { galleryTextPrefix(it.trim(), 120) }.ifBlank { "导入的作品" }
                if (item.originalFile == null && sourcePath.endsWith(".json", ignoreCase = true)) {
                    val unwrapped = runCatching {
                        galleryExportPrettyJson.decodeFromString<GalleryItemExportDocument>(text.trimStart())
                    }.getOrNull()
                    if (unwrapped != null && unwrapped.format == GALLERY_ITEM_EXPORT_FORMAT && unwrapped.kind in GalleryLimits.kinds && unwrapped.content.isNotBlank()) {
                        if (unwrapped.kind == "questionnaire" && runCatching { parseGalleryQuestionnaire(unwrapped.content) }.isFailure) continue
                        result += GalleryImportCandidate(
                            title = cleanTitle,
                            kind = unwrapped.kind,
                            content = unwrapped.content,
                            favorite = item.favorite || unwrapped.favorite,
                            pinned = item.pinned || unwrapped.pinned,
                        )
                        continue
                    }
                }
                if (item.kind == "questionnaire" && runCatching { parseGalleryQuestionnaire(text) }.isFailure) continue
                result += GalleryImportCandidate(
                    title = cleanTitle,
                    kind = item.kind,
                    content = text,
                    favorite = item.favorite,
                    pinned = item.pinned,
                )
            }
            return result
        }
    }

    val supportedExts = setOf("html", "htm", "txt", "md", "json")
    val candidates = mutableListOf<GalleryImportCandidate>()
    for ((name, raw) in files.entries.sortedBy { it.key }) {
        if (name.startsWith(".orbis-raw/") || name == GALLERY_ZIP_MANIFEST_NAME) continue
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in supportedExts) continue
        val text = runCatching { galleryImportText(galleryUtf8(raw)) }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
        val baseTitle = name.substringAfterLast('/').substringBeforeLast('.')
            .filterNot(Char::isISOControl)
            .let { galleryTextPrefix(it.trim(), 100) }
            .ifBlank { "导入的作品" }
        runCatching { parseGallerySingleTextCandidate(baseTitle, name, text) }
            .getOrNull()
            ?.let { candidates += it }
    }
    return candidates
}

internal fun importGalleryCandidates(
    repo: GalleryRepository,
    candidates: List<GalleryImportCandidate>,
): GalleryBatchImportResult {
    var imported = 0
    var skipped = 0
    for (candidate in candidates) {
        val saved = runCatching {
            val item = repo.save(candidate.title, candidate.kind, candidate.content, actor = "human")
            if (candidate.favorite) repo.favorite(item.id, true)
            if (candidate.pinned) repo.setPinned(item.id, true)
            item
        }.getOrNull()
        if (saved != null) imported++ else skipped++
    }
    return GalleryBatchImportResult(imported = imported, skipped = skipped)
}
