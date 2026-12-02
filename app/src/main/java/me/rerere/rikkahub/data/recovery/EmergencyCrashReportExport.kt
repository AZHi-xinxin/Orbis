package me.rerere.rikkahub.data.recovery

import me.rerere.rikkahub.utils.MAX_CRASH_REPORT_LENGTH
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** An immutable copy of the already-saved report, never a new crash capture or a data backup. */
internal class EmergencyCrashReportExport private constructor(val text: String, val previewText: String = text) {
    private val bytes = text.toByteArray(Charsets.UTF_8)

    fun writeTo(output: OutputStream) = output.write(bytes)

    fun saveVerified(openDestination: () -> OutputStream, reopenDestination: () -> InputStream): EmergencyArchiveExport.Receipt {
        openDestination().use(::writeTo)
        reopenDestination().use(::verify)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return EmergencyArchiveExport.Receipt(bytes.size.toLong(), digest)
    }

    /** A provider accepting a write is not enough: detect truncation, alterations and appended data. */
    fun verify(input: InputStream) {
        val buffer = ByteArray(4096)
        var offset = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            check(count > 0 && count <= bytes.size - offset) { "crash_report_readback_mismatch" }
            repeat(count) { index ->
                check(buffer[index] == bytes[offset + index]) { "crash_report_readback_mismatch" }
            }
            offset += count
        }
        check(offset == bytes.size) { "crash_report_readback_mismatch" }
    }

    companion object {
        const val MIME_TYPE = "text/plain"
        const val MAX_DIAGNOSTIC_LENGTH = 600_000

        /** Saved stack plus bounded system metadata; never truncate either part. */
        fun fromDiagnostics(text: String, previewText: String = text): EmergencyCrashReportExport {
            require(text.isNotBlank() && text.length <= MAX_DIAGNOSTIC_LENGTH) { "crash_report_size_limit" }
            require(previewText.isNotBlank() && previewText.length <= MAX_DIAGNOSTIC_LENGTH)
            return EmergencyCrashReportExport(text, previewText)
        }

        fun fromSaved(text: String?): EmergencyCrashReportExport? {
            if (text.isNullOrBlank()) return null
            // Do not silently re-truncate a stored report, especially its innermost cause.
            require(text.length <= MAX_CRASH_REPORT_LENGTH) { "crash_report_size_limit" }
            return EmergencyCrashReportExport(text)
        }
    }
}

/** Only publishes a newly created Downloads item after an exact readback. */
internal fun saveEmergencyCrashReportDownload(report: EmergencyCrashReportExport, destination: EmergencyDownloadDestination): EmergencyDownloadReceipt {
    try {
        val receipt = report.saveVerified(destination::openNew, destination::readBack)
        return EmergencyDownloadReceipt(destination.publish(receipt), receipt)
    } catch (error: Throwable) {
        runCatching { destination.discardIncomplete() }
        throw error
    }
}
