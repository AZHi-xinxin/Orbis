package me.rerere.rikkahub.data.recovery

import me.rerere.rikkahub.utils.MAX_CRASH_REPORT_LENGTH
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Base64

internal enum class EmergencySavedCrashState { CAPTURED, NOT_CAPTURED, UNAVAILABLE }
internal data class EmergencySavedCrashReport(
    val state: EmergencySavedCrashState, val source: String = "none", val text: String? = null,
    val diagnostics: List<EmergencyCrashFileDiagnostic> = emptyList(),
)
/** Values are fixed classifications, never exception messages or arbitrary filesystem paths. */
internal data class EmergencyCrashFileDiagnostic(
    val source: String, val state: EmergencySavedCrashState, val stage: String,
    val reason: String, val bytes: Long? = null, val format: String = "unknown",
    val sha256: String? = null, val text: String? = null, val rawBase64: String? = null,
)
private const val MAX_SAVED_CRASH_XML_BYTES = 1_048_576
private const val MAX_RAW_CRASH_BYTES = 196_608
// Some saved XML strings contain a few trailing indentation characters after the writer's
// 32,000-character report. Their origin cannot be proved from the saved value, so preserve
// them exactly instead of trimming. This read-only allowance does not raise the writer limit.
private const val MAX_SAVED_CRASH_TAIL_WHITESPACE = 16
private const val MAX_SAVED_CRASH_REPORT_LENGTH = MAX_CRASH_REPORT_LENGTH + MAX_SAVED_CRASH_TAIL_WHITESPACE
internal const val EMERGENCY_RAW_CRASH_SECTION = "[原始异常文件（Base64，仅供开发者核查）]"

private fun savedCrashReportLengthIsSupported(text: CharSequence): Boolean {
    if (text.length > MAX_SAVED_CRASH_REPORT_LENGTH) return false
    for (index in MAX_CRASH_REPORT_LENGTH until text.length) {
        if (text[index] !in " \t\r\n") return false
    }
    return true
}

private fun crashFileAttributes(file: File): BasicFileAttributes? = try {
    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
} catch (_: NoSuchFileException) { null }

/** Fresh reads of exactly two known crash-report files. Never use SharedPreferences (which can
 * restore/delete .bak), change a flag, acquire a business fence, or enumerate other preferences.
 * Both candidates are labelled separately; a readable primary is not promoted over a bad backup.
 * Raw bytes are exported only for a stable regular crash file which fails decoding/parsing.
 * No raw content is retained when the read or identity/size/mtime checks fail. */
internal fun readEmergencySavedCrashReport(directory: File): EmergencySavedCrashReport {
    val backup = readCrashFile(directory, "crash_handler.xml.bak", "saved_backup")
    val primary = readCrashFile(directory, "crash_handler.xml", "saved_primary", requireBackupAbsent = backup.reason == "missing")
    val selected = if (backup.reason == "missing") primary else backup
    return EmergencySavedCrashReport(selected.state,
        if (selected.state == EmergencySavedCrashState.UNAVAILABLE) "none" else selected.source,
        selected.text, listOf(backup, primary))
}

private fun readCrashFile(directory: File, name: String, source: String, requireBackupAbsent: Boolean = false): EmergencyCrashFileDiagnostic {
    var stage = "parent_stat"
    var size: Long? = null
    var stableBytes: ByteArray? = null
    var format = "unknown"
    try {
        val parent = crashFileAttributes(directory)
            ?: return EmergencyCrashFileDiagnostic(source, EmergencySavedCrashState.NOT_CAPTURED, stage, "missing")
        stage = "parent_type"
        check(parent.isDirectory && !parent.isSymbolicLink)
        val backup = File(directory, "crash_handler.xml.bak")
        stage = "backup_stat"
        val backupBefore = crashFileAttributes(backup)
        stage = "verify_priority"
        check(!requireBackupAbsent || backupBefore == null)
        val file = File(directory, name)
        stage = "file_stat"
        val before = crashFileAttributes(file)
            ?: return EmergencyCrashFileDiagnostic(source, EmergencySavedCrashState.NOT_CAPTURED, stage, "missing")
        size = before.size()
        stage = "file_type"
        check(before.isRegularFile && !before.isSymbolicLink)
        stage = "file_size"
        check(before.size() in 0..MAX_SAVED_CRASH_XML_BYTES.toLong())
        stage = "open"
        val bytes = Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
            stage = "read"
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(count > 0 && count <= MAX_SAVED_CRASH_XML_BYTES - output.size())
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        stage = "verify_source"
        val after = checkNotNull(crashFileAttributes(file))
        val parentAfter = checkNotNull(crashFileAttributes(directory))
        check(parentAfter.isDirectory && !parentAfter.isSymbolicLink && parent.fileKey() == parentAfter.fileKey())
        check(after.isRegularFile && !after.isSymbolicLink && before.fileKey() == after.fileKey() &&
            before.size() == after.size() && before.lastModifiedTime() == after.lastModifiedTime() && bytes.size.toLong() == after.size())
        val backupAfter = crashFileAttributes(backup)
        check((backupBefore == null) == (backupAfter == null))
        if (backupBefore != null && backupAfter != null) {
            check(backupBefore.fileKey() == backupAfter.fileKey() && backupBefore.size() == backupAfter.size() &&
                backupBefore.lastModifiedTime() == backupAfter.lastModifiedTime())
        }
        stableBytes = bytes
        format = when {
            bytes.size >= 4 && bytes[0] == 65.toByte() && bytes[1] == 66.toByte() && bytes[2] == 88.toByte() && bytes[3] == 0.toByte() -> "android_binary_xml"
            bytes.isEmpty() -> "empty"
            else -> "unclassified"
        }
        stage = "decode_utf8"
        val xml = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        if (format == "unclassified") format = if (xml.trimStart().startsWith("<")) "text_xml" else "utf8_other"
        stage = "parse_xml"
        val text = parseSavedCrashXml(xml)?.takeUnless { it.isBlank() }
        return EmergencyCrashFileDiagnostic(source,
            if (text == null) EmergencySavedCrashState.NOT_CAPTURED else EmergencySavedCrashState.CAPTURED,
            "complete", if (text == null) "empty_report" else "ok", size, format, crashBytesSha(bytes), text)
    } catch (error: Exception) {
        val reason = when (error) {
            is java.nio.charset.CharacterCodingException -> "invalid_utf8"
            is SecurityException, is java.nio.file.AccessDeniedException -> "access_denied"
            is UnsupportedOperationException -> "unsupported_operation"
            is java.io.IOException -> "io_error"
            else -> when (stage) {
                "parent_type", "file_type" -> "not_regular_or_symlink"
                "file_size" -> "size_limit"
                "verify_source", "verify_priority" -> "source_changed"
                "parse_xml" -> "invalid_xml_or_report"
                else -> "check_failed"
            }
        }
        val raw = stableBytes?.takeIf { stage in setOf("decode_utf8", "parse_xml") && it.size <= MAX_RAW_CRASH_BYTES }
        return EmergencyCrashFileDiagnostic(source, EmergencySavedCrashState.UNAVAILABLE, stage, reason,
            size, format, stableBytes?.let(::crashBytesSha), rawBase64 = raw?.let { Base64.getEncoder().encodeToString(it) })
    }
}

private fun crashBytesSha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }

private fun parseSavedCrashXml(xml: String): String? {
    check('\u0000' !in xml && !Regex("<!\\s*(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(xml))
    val parser = XmlPullParserFactory.newInstance().newPullParser().apply {
        try { setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) } catch (_: Exception) {
            check(!getFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL))
        }
        setInput(StringReader(xml))
    }
    var rootSeen = false; var rootClosed = false; var reportSeen = false; var inReport = false
    val report = StringBuilder()
    var token = parser.eventType
    while (token != XmlPullParser.END_DOCUMENT) {
        when (token) {
            XmlPullParser.DOCDECL -> error("saved_crash_declaration_rejected")
            XmlPullParser.START_TAG -> {
                check(!rootClosed && parser.depth <= 2)
                if (parser.depth == 1) { check(!rootSeen && parser.name == "map"); rootSeen = true }
                else if (parser.getAttributeValue(null, "name") == "stacktrace") {
                    check(parser.name == "string" && !reportSeen); reportSeen = true; inReport = true
                }
            }
            XmlPullParser.END_TAG -> {
                if (parser.depth == 2) inReport = false
                if (parser.depth == 1) { check(rootSeen && parser.name == "map"); rootClosed = true }
            }
            XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF -> {
                if (inReport) {
                    val text = checkNotNull(parser.text)
                    check(text.length <= MAX_SAVED_CRASH_REPORT_LENGTH - report.length)
                    report.append(text)
                } else if (parser.depth == 0) check(parser.text.isNullOrBlank())
            }
        }
        token = parser.nextToken()
    }
    check(rootSeen && rootClosed)
    check(savedCrashReportLengthIsSupported(report))
    return if (reportSeen) report.toString() else null
}

internal fun formatEmergencyCrashDiagnostics(saved: EmergencySavedCrashReport, systemExitMetadata: String, includeRawFiles: Boolean = true): String {
    require(systemExitMetadata.length <= 20_000)
    require(saved.text == null || savedCrashReportLengthIsSupported(saved.text))
    return buildString {
        appendLine("Orbis 闪退诊断 v2")
        appendLine("只读取已保存异常和本应用系统退出摘要；未打开聊天、未修改数据或暂停业务。")
        appendLine("异常文字可能包含私人输入或路径。请本人先查看，仅私发开发者，不要发群；不需要上传完整备份。")
        appendLine("已保存异常可能来自较早的故障，请对照其日期与此次闪退时间。")
        appendLine()
        appendLine("[已保存的异常]")
        appendLine("saved_report_state=${saved.state.name.lowercase()}; source=${saved.source}")
        when (saved.state) {
            EmergencySavedCrashState.CAPTURED -> appendLine(checkNotNull(saved.text))
            EmergencySavedCrashState.NOT_CAPTURED -> appendLine("未捕获已保存的异常；不代表没有发生闪退。可能在异常处理器启动前或原生层退出，请一并查看下面的系统摘要。")
            EmergencySavedCrashState.UNAVAILABLE -> appendLine("暂未能完整读取已保存异常（可能正被更新、损坏或超出范围）；原文件保持。未捕获报告不代表没有闪退。")
        }
        if (saved.diagnostics.isNotEmpty()) {
            appendLine(); appendLine("[异常读取详情]")
            appendLine("两个固定异常文件分别只读检查；候选不代表最新故障，请核对 Captured 时间。")
            saved.diagnostics.forEach { item ->
                appendLine("file=${item.source}; state=${item.state.name.lowercase()}; stage=${item.stage}; reason=${item.reason}")
                appendLine("bytes=${item.bytes ?: "unknown"}; format=${item.format}; sha256=${item.sha256 ?: "unavailable"}")
                if (item.text != null && (item.source != saved.source || item.text != saved.text)) {
                    appendLine("[独立候选异常：${item.source}，未替代优先文件]")
                    appendLine(item.text)
                }
                if (item.state == EmergencySavedCrashState.UNAVAILABLE) {
                    appendLine("raw_snapshot=${if (item.rawBase64 != null) "included_base64" else "not_available_or_over_limit"}")
                }
            }
        }
        appendLine(); appendLine("[系统退出摘要]"); appendLine(systemExitMetadata)
        val rawFiles = saved.diagnostics.filter { it.rawBase64 != null }
        if (rawFiles.isNotEmpty() && !includeRawFiles) {
            appendLine("原始异常文件已附在完整诊断 TXT 末尾（Base64，非加密）；此处仅显示概要。请保存 TXT 私发开发者。")
        }
        if (rawFiles.isNotEmpty() && includeRawFiles) {
            appendLine(); appendLine(EMERGENCY_RAW_CRASH_SECTION)
            appendLine("仅包含上面读取失败的固定异常文件，不是聊天库或完整备份；Base64 不是加密。仅私发开发者。")
            rawFiles.forEach { item ->
                appendLine("BEGIN ${item.source}; bytes=${item.bytes}; sha256=${item.sha256}")
                appendLine(item.rawBase64)
                appendLine("END ${item.source}")
            }
        }
    }
}
