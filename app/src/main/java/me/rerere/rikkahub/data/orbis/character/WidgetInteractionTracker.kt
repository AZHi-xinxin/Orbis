package me.rerere.rikkahub.data.orbis.character

import android.content.Context
import android.util.AtomicFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

enum class WidgetTouchZone(val eventName: String) {
    HEAD(EVENT_WIDGET_HEAD),
    HAND(EVENT_WIDGET_HAND),
}

const val EVENT_WIDGET_HEAD = "widget_head"
const val EVENT_WIDGET_HAND = "widget_hand"
const val EVENT_WIDGET_POKE_BURST = "widget_poke_burst"

private val widgetClockHmRegex = Regex("([01][0-9]|2[0-3]):[0-5][0-9]")

fun isValidWidgetClockHm(raw: String): Boolean = widgetClockHmRegex.matches(raw.trim())

fun parseWidgetClockHm(raw: String?): LocalTime? {
    val trimmed = raw?.trim().orEmpty()
    if (!widgetClockHmRegex.matches(trimmed)) return null
    val hour = trimmed.substring(0, 2).toInt()
    val minute = trimmed.substring(3, 5).toInt()
    return LocalTime.of(hour, minute)
}

/**
 * Pure per-owner widget touch throttler and burst detector (#34).
 * - Each zone (`widget_head`, `widget_hand`) fires at most once per 30s.
 * - 3+ taps within 10s fire `widget_poke_burst` at most once per 60s.
 * - Uses per-owner monotonic high-water timestamp clamping so concurrent / slightly reordered
 *   timestamps (e.g. `1100, 1000, 1200`) never bypass zone cooldown or drop burst counts.
 */
object WidgetTouchThrottle {
    const val ZONE_COOLDOWN_MS = 30_000L
    const val BURST_WINDOW_MS = 10_000L
    const val BURST_THRESHOLD = 3
    const val BURST_COOLDOWN_MS = 60_000L

    private class OwnerTouchBucket {
        var highWaterMs: Long = Long.MIN_VALUE
        val recentTaps = ArrayDeque<Long>()
        val lastEmitted = mutableMapOf<String, Long>()
    }

    private val buckets = ConcurrentHashMap<String, OwnerTouchBucket>()

    @Synchronized
    fun recordTap(owner: String, zone: WidgetTouchZone, nowMs: Long = System.currentTimeMillis()): List<String> {
        if (owner.isBlank()) return emptyList()
        val bucket = buckets.computeIfAbsent(owner) { OwnerTouchBucket() }
        val effectiveNow = if (bucket.highWaterMs == Long.MIN_VALUE) nowMs else maxOf(nowMs, bucket.highWaterMs)
        bucket.highWaterMs = effectiveNow

        while (bucket.recentTaps.isNotEmpty() && effectiveNow - bucket.recentTaps.first() > BURST_WINDOW_MS) {
            bucket.recentTaps.removeFirst()
        }
        bucket.recentTaps.addLast(effectiveNow)

        val emitted = mutableListOf<String>()
        val lastZoneAt = bucket.lastEmitted[zone.eventName]
        if (lastZoneAt == null || effectiveNow - lastZoneAt >= ZONE_COOLDOWN_MS) {
            bucket.lastEmitted[zone.eventName] = effectiveNow
            emitted.add(zone.eventName)
        }

        if (bucket.recentTaps.size >= BURST_THRESHOLD) {
            val lastBurstAt = bucket.lastEmitted[EVENT_WIDGET_POKE_BURST]
            if (lastBurstAt == null || effectiveNow - lastBurstAt >= BURST_COOLDOWN_MS) {
                bucket.lastEmitted[EVENT_WIDGET_POKE_BURST] = effectiveNow
                bucket.recentTaps.clear()
                emitted.add(EVENT_WIDGET_POKE_BURST)
            }
        }
        return emitted
    }

    @Synchronized
    fun resetForTest() {
        buckets.clear()
    }
}

@Serializable
data class WidgetUnlockOwnerState(
    val date: String = "",
    val count: Int = 0,
    val lastRefreshAtMs: Long = 0L,
    val lastGreetingIndex: Int = -1,
    /** Legacy field retained for JSON compatibility only; display always derives from current greetings pool. */
    val lastGreetingText: String = "",
)

@Serializable
internal data class WidgetUnlockStoreData(
    val owners: Map<String, WidgetUnlockOwnerState> = emptyMap(),
)

data class WidgetUnlockDecision(
    val refreshed: Boolean,
    val reason: String,
    val nextState: WidgetUnlockOwnerState,
    /** True when the widget must re-render even if [refreshed] is false (e.g., midnight rollover cleared yesterday's count). */
    val displayChanged: Boolean = refreshed,
)

const val WIDGET_UNLOCK_COOLDOWN_MS = 15 * 60_000L
const val WIDGET_UNLOCK_DAILY_CAP = 24
private const val WIDGET_UNLOCK_RETENTION_MS = 48 * 60 * 60_000L

/** Returns true when [localTime] lies inside [startHm, endHm), supporting midnight wrap-around. */
fun isInWidgetQuietHours(localTime: LocalTime, startHm: String?, endHm: String?): Boolean {
    val start = parseWidgetClockHm(startHm) ?: return false
    val end = parseWidgetClockHm(endHm) ?: return false
    if (start == end) return false
    return if (start < end) {
        !localTime.isBefore(start) && localTime.isBefore(end)
    } else {
        !localTime.isBefore(start) || localTime.isBefore(end)
    }
}

fun formatWidgetUnlockBanner(greeting: String, todayCount: Int): String {
    val clean = greeting.trim().ifEmpty { "又见面啦" }
    return "$clean · 今日第 $todayCount 次见面"
}

/**
 * Renders the current day's unlock banner dynamically from the CURRENT [greetings] pool / [fallbackGreeting]
 * so deleting or editing a greeting immediately takes effect instead of replaying stale stored text.
 */
fun resolveWidgetUnlockBanner(
    state: WidgetUnlockOwnerState,
    todayDate: String,
    greetings: List<String>,
    fallbackGreeting: String,
): String? {
    if (state.date != todayDate || state.count <= 0) return null
    val pool = greetings.map { it.trim() }.filter { it.isNotEmpty() }
    val baseLine = if (pool.isNotEmpty()) {
        val idx = if (state.lastGreetingIndex >= 0) state.lastGreetingIndex % pool.size else 0
        pool[idx]
    } else {
        fallbackGreeting.trim().ifEmpty { "又见面啦" }
    }
    return formatWidgetUnlockBanner(baseLine, state.count)
}

/**
 * Pure policy evaluator for screen-unlock widget greeting refresh (#34):
 * - Enforces quiet hours, 15-minute cooldown (preserved across midnight rollover!), 24/day cap,
 *   date rollover (clearing yesterday's counter and signaling [WidgetUnlockDecision.displayChanged]),
 *   and preset rotation without persisting stale greeting prose.
 */
fun evaluateWidgetUnlockRefresh(
    previous: WidgetUnlockOwnerState,
    nowMs: Long,
    todayDate: String,
    localTime: LocalTime,
    greetings: List<String>,
    fallbackGreeting: String,
    quietStart: String?,
    quietEnd: String?,
): WidgetUnlockDecision {
    val dayRolledOver = previous.date != todayDate
    val hadYesterdayDisplay = dayRolledOver && previous.count > 0
    // Keep lastRefreshAtMs across midnight so 23:59 -> 00:01 still honors the 15-minute cooldown!
    val rolled = if (!dayRolledOver) {
        previous
    } else {
        WidgetUnlockOwnerState(
            date = todayDate,
            count = 0,
            lastRefreshAtMs = previous.lastRefreshAtMs,
            lastGreetingIndex = -1,
            lastGreetingText = "",
        )
    }
    if (isInWidgetQuietHours(localTime, quietStart, quietEnd)) {
        return WidgetUnlockDecision(
            refreshed = false,
            reason = "quiet_hours",
            nextState = rolled,
            displayChanged = hadYesterdayDisplay,
        )
    }
    if (rolled.count >= WIDGET_UNLOCK_DAILY_CAP) {
        return WidgetUnlockDecision(
            refreshed = false,
            reason = "daily_cap",
            nextState = rolled,
            displayChanged = hadYesterdayDisplay,
        )
    }
    if (rolled.lastRefreshAtMs > 0L && nowMs >= rolled.lastRefreshAtMs &&
        nowMs - rolled.lastRefreshAtMs < WIDGET_UNLOCK_COOLDOWN_MS
    ) {
        return WidgetUnlockDecision(
            refreshed = false,
            reason = "cooldown",
            nextState = rolled,
            displayChanged = hadYesterdayDisplay,
        )
    }

    val pool = greetings.map { it.trim() }.filter { it.isNotEmpty() }
    val nextIndex = if (pool.isNotEmpty()) (rolled.lastGreetingIndex + 1) % pool.size else 0
    val nextCount = rolled.count + 1
    val nextState = WidgetUnlockOwnerState(
        date = todayDate,
        count = nextCount,
        lastRefreshAtMs = nowMs,
        lastGreetingIndex = nextIndex,
        lastGreetingText = "",
    )
    return WidgetUnlockDecision(
        refreshed = true,
        reason = "refreshed",
        nextState = nextState,
        displayChanged = true,
    )
}

/**
 * Device-local AtomicFile persistence for unlock greeting counters under `noBackupFilesDir`.
 * Excluded from portable character packs and system backups.
 */
class WidgetUnlockStateStore(private val baseDir: File) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val atomicFile = AtomicFile(File(baseDir, "orbis-widget-unlock-v1.json"))

    @Synchronized
    fun readOwner(owner: String): WidgetUnlockOwnerState = load().owners[owner] ?: WidgetUnlockOwnerState()

    @Synchronized
    fun todayCount(owner: String, todayDate: String): Int {
        val state = readOwner(owner)
        return if (state.date == todayDate) state.count else 0
    }

    @Synchronized
    fun currentBannerForToday(
        owner: String,
        todayDate: String,
        greetings: List<String>,
        fallbackGreeting: String,
    ): String? = resolveWidgetUnlockBanner(readOwner(owner), todayDate, greetings, fallbackGreeting)

    @Synchronized
    fun recordUnlock(
        owner: String,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        greetings: List<String>,
        fallbackGreeting: String,
        quietStart: String?,
        quietEnd: String?,
    ): WidgetUnlockDecision {
        val zoned = Instant.ofEpochMilli(nowMs).atZone(zoneId)
        val todayDate = zoned.toLocalDate().toString()
        val data = load()
        val prev = data.owners[owner] ?: WidgetUnlockOwnerState()
        val decision = evaluateWidgetUnlockRefresh(
            previous = prev,
            nowMs = nowMs,
            todayDate = todayDate,
            localTime = zoned.toLocalTime(),
            greetings = greetings,
            fallbackGreeting = fallbackGreeting,
            quietStart = quietStart,
            quietEnd = quietEnd,
        )
        if (decision.refreshed || decision.nextState != prev) {
            // Preserve other owners' recent cooldown state across midnight (48h retention).
            val retained = data.owners.filterValues { entry ->
                entry.date == todayDate ||
                    (entry.lastRefreshAtMs > 0L && nowMs - entry.lastRefreshAtMs in 0L..WIDGET_UNLOCK_RETENTION_MS)
            } + (owner to decision.nextState)
            save(WidgetUnlockStoreData(owners = retained))
        }
        return decision
    }

    @Synchronized
    fun clearOwner(owner: String) {
        val data = load()
        if (owner !in data.owners) return
        save(WidgetUnlockStoreData(owners = data.owners - owner))
    }

    private fun load(): WidgetUnlockStoreData = runCatching {
        if (!atomicFile.baseFile.exists() && !File(atomicFile.baseFile.path + ".bak").exists()) {
            return WidgetUnlockStoreData()
        }
        val text = atomicFile.openRead().use { it.readBytes().toString(Charsets.UTF_8) }
        json.decodeFromString<WidgetUnlockStoreData>(text)
    }.getOrDefault(WidgetUnlockStoreData())

    private fun save(data: WidgetUnlockStoreData) {
        runCatching {
            if (!baseDir.isDirectory) baseDir.mkdirs()
            val encoded = json.encodeToString(data).toByteArray(Charsets.UTF_8)
            val out = atomicFile.startWrite()
            try {
                out.write(encoded)
                atomicFile.finishWrite(out)
            } catch (e: Throwable) {
                atomicFile.failWrite(out)
                throw e
            }
        }
    }

    companion object {
        private val instances = ConcurrentHashMap<String, WidgetUnlockStateStore>()

        fun forContext(context: Context): WidgetUnlockStateStore {
            val dir = context.applicationContext.noBackupFilesDir.canonicalFile
            return instances.computeIfAbsent(dir.path) { WidgetUnlockStateStore(dir) }
        }
    }
}
