package me.rerere.rikkahub.data.orbis.pat

import android.content.Context
import android.util.AtomicFile
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.orbis.sentinel.readSentinelAtomicText
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Private AI wakeup decision record across agreement, screen_unlock, human_pat, and body_drive
 * (14581 §4, 14586 §7).
 * - Individual records are visible ONLY to AI.
 * - Human UI receives ONLY the aggregated weekly 3-column summary (spoke / pat / quiet).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class OrbisWakeupDecisionRecord(
    val eventId: String,
    val assistantId: String,
    val conversationId: String,
    /** "agreement" | "screen_unlock" | "human_pat" | "body_drive" */
    val sourceKind: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val ruleId: String? = null,
    val atMs: Long,
    /** "CONTINUE" | "PAT" | "NO_ACTION" | "FORCED_DEADLINE" */
    val decision: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val patTarget: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val patNote: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val excerpt: String? = null,
)

@Serializable
data class OrbisWakeupDecisionState(
    val version: Int = 1,
    val records: List<OrbisWakeupDecisionRecord> = emptyList(),
)

data class WakeupWeeklySummary(
    val spokeCount: Int,
    val patCount: Int,
    val quietCount: Int,
) {
    val total: Int get() = spokeCount + patCount + quietCount
}

data class WakeupStatsSince(
    val spokeCount: Int,
    val patCount: Int,
    val quietCount: Int,
)

class OrbisWakeupDecisionStore(
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val lock: Any = LOCK,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun record(entry: OrbisWakeupDecisionRecord) = synchronized(lock) {
        val state = load()
        if (state.records.any { it.eventId == entry.eventId }) return@synchronized
        val next = (state.records + entry).takeLast(MAX_RECORDS)
        write(json.encodeToString(state.copy(records = next)))
    }

    /** Consecutive trailing NO_ACTION decisions in this window (resets on CONTINUE / PAT / FORCED_DEADLINE). */
    fun consecutiveQuietCount(assistantId: String, conversationId: String, sinceHumanMs: Long = 0L): Int = synchronized(lock) {
        val sorted = load().records
            .filter { it.assistantId == assistantId && it.conversationId == conversationId && it.atMs >= sinceHumanMs }
            .sortedByDescending { it.atMs }
        var count = 0
        for (r in sorted) {
            if (r.decision == "NO_ACTION") count++ else break
        }
        count
    }

    fun statsSince(assistantId: String, conversationId: String, sinceMs: Long): WakeupStatsSince = synchronized(lock) {
        val filtered = load().records.filter {
            it.assistantId == assistantId && it.conversationId == conversationId && it.atMs >= sinceMs
        }
        WakeupStatsSince(
            spokeCount = filtered.count { it.decision == "CONTINUE" || it.decision == "FORCED_DEADLINE" },
            patCount = filtered.count { it.decision == "PAT" },
            quietCount = filtered.count { it.decision == "NO_ACTION" },
        )
    }

    /** Human-visible weekly 3-column summary (last 7 days, no per-item details exposed). */
    fun weeklySummary(assistantId: String, nowMs: Long = System.currentTimeMillis()): WakeupWeeklySummary = synchronized(lock) {
        val cutoff = (nowMs - 7L * 24 * 60 * 60 * 1000L).coerceAtLeast(0L)
        val filtered = load().records.filter { it.assistantId == assistantId && it.atMs >= cutoff && it.atMs <= nowMs }
        WakeupWeeklySummary(
            spokeCount = filtered.count { it.decision == "CONTINUE" || it.decision == "FORCED_DEADLINE" },
            patCount = filtered.count { it.decision == "PAT" },
            quietCount = filtered.count { it.decision == "NO_ACTION" },
        )
    }

    /** Private AI-only report for non-body-drive hidden decisions (agreement / screen_unlock / human_pat). */
    fun privateReport(
        assistantId: String,
        conversationId: String,
        zone: ZoneId = ZoneId.systemDefault(),
        limit: Int = 8,
    ): String? = synchronized(lock) {
        val recent = load().records
            .filter { it.assistantId == assistantId && it.conversationId == conversationId && it.sourceKind != "body_drive" }
            .sortedByDescending { it.atMs }
            .take(limit)
            .reversed()
        if (recent.isEmpty()) return@synchronized null
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(zone)
        "【我的私人唤醒判断经历】\n" + recent.joinToString("\n") { r ->
            val kindLabel = when (r.sourceKind) {
                "agreement" -> "约定唤醒"
                "screen_unlock" -> "刚解锁唤醒"
                "human_pat" -> "她拍了拍你"
                else -> r.sourceKind
            }
            val actionLabel = when (r.decision) {
                "NO_ACTION" -> "我选择保持安静。"
                "PAT" -> {
                    val t = if (r.patTarget == "self" || r.patTarget == "ai") "自己" else "她"
                    val n = r.patNote?.takeIf { it.isNotBlank() }?.let { "「$it」" } ?: ""
                    "我选择只拍一拍（拍了拍$t$n）。"
                }
                "FORCED_DEADLINE" -> "触发自设底线，直接继续行动。"
                else -> "我选择继续行动。"
            }
            "${fmt.format(Instant.ofEpochMilli(r.atMs))} [$kindLabel]：$actionLabel"
        }
    }

    private fun load(): OrbisWakeupDecisionState {
        val raw = read() ?: return OrbisWakeupDecisionState()
        return runCatching { json.decodeFromString<OrbisWakeupDecisionState>(raw) }.getOrDefault(OrbisWakeupDecisionState())
    }

    companion object {
        private val LOCK = Any()
        private const val MAX_RECORDS = 2000
        @Volatile private var instance: OrbisWakeupDecisionStore? = null

        fun open(context: Context): OrbisWakeupDecisionStore = instance ?: synchronized(this) {
            instance ?: run {
                val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, "orbis-wakeup-decisions-v1.json"))
                OrbisWakeupDecisionStore(
                    read = { readSentinelAtomicText(file.baseFile) { file.openRead() } },
                    write = { text ->
                        val out = file.startWrite()
                        try {
                            out.write(text.toByteArray(Charsets.UTF_8))
                            file.finishWrite(out)
                        } catch (error: Throwable) {
                            file.failWrite(out)
                            throw error
                        }
                    },
                ).also { instance = it }
            }
        }
    }
}
