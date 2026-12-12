package me.rerere.rikkahub.data.ai.compaction

import me.rerere.ai.ui.CompactionPair

/** Recognise complete top-level authored pairs; callers retain the whole input on ambiguity. */
internal fun parseCompactionTextPairs(text: String): List<CompactionPair>? {
    data class Marker(val name: String, val start: Int, val contentStart: Int)
    val markers = mutableListOf<Marker>()
    val markerPattern = Regex("^(我想|正文)[：:]")
    val fencePattern = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")
    val listPattern = Regex("^ {0,3}(?:[-+*]|[0-9]{1,9}[.)])\\s+.*")
    var fenceChar: Char? = null
    var fenceLength = 0
    var quotedParagraph = false
    var offset = 0
    text.splitToSequence('\n').forEach { lineWithCr ->
        val line = lineWithCr.removeSuffix("\r")
        val trimmed = line.trimStart()
        if (fenceChar != null) {
            val candidate = fencePattern.matchEntire(line)
            if (candidate != null && candidate.groupValues[1].first() == fenceChar &&
                candidate.groupValues[1].length >= fenceLength && candidate.groupValues[2].isBlank()) {
                fenceChar = null
            }
        } else if (line.isBlank()) {
            quotedParagraph = false
        } else if (trimmed.startsWith('>') || listPattern.matches(line)) {
            quotedParagraph = true
        } else if (!quotedParagraph && !line.startsWith("    ") && !line.startsWith('\t')) {
            val fence = fencePattern.matchEntire(line)
            if (fence != null) {
                fenceChar = fence.groupValues[1].first()
                fenceLength = fence.groupValues[1].length
            } else {
                markerPattern.find(line)?.let {
                    markers += Marker(it.groupValues[1], offset, offset + it.range.last + 1)
                }
            }
        }
        offset += lineWithCr.length + 1
    }
    if (fenceChar != null || markers.isEmpty() || markers.size % 2 != 0 ||
        text.substring(0, markers.first().start).isNotBlank() ||
        markers.withIndex().any { (index, marker) -> marker.name != (if (index % 2 == 0) "我想" else "正文") }) {
        return null
    }
    fun content(index: Int): String {
        val marker = markers[index]
        val next = markers.getOrNull(index + 1)
        val raw = text.substring(marker.contentStart, next?.start ?: text.length)
        // Remove only the delimiter's line break. Authored whitespace and all inner text remain.
        val afterLabel = if (raw.startsWith("\r\n")) raw.substring(2) else raw.removePrefix("\n")
        return if (next == null) afterLabel else if (afterLabel.endsWith("\r\n")) afterLabel.dropLast(2)
            else afterLabel.removeSuffix("\n")
    }
    return markers.indices.step(2).map { index ->
        val thought = content(index).let { if (it.isBlank()) "" else it }
        val summary = content(index + 1)
        if (summary.isBlank()) return null
        CompactionPair(thought, summary)
    }
}
