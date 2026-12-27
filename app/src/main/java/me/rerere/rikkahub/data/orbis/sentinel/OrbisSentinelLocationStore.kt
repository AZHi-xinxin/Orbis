package me.rerere.rikkahub.data.orbis.sentinel

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

@Serializable
data class SentinelTrip(
    val key: String, val ruleId: String, val sessionId: String,
    val origin: String = "安全区域", val destination: String = "安全区域",
    val departedAtMs: Long = 0, val away: Boolean = true, val reported: Boolean = false,
    val firstSentAtMs: Long? = null, val distanceAtMs: Long? = null,
    /** A completed/paused trip cannot be reopened by a delayed departure from that same session. */
    val closedAtMs: Long? = null,
)
@Serializable
data class SentinelLocationJob(
    val eventId: String, val ruleId: String, val tripKey: String, val kind: String,
    val dueAtMs: Long, val occurredAtMs: Long, val status: String = "pending",
)
@Serializable
private data class SentinelLocationState(
    val version: Int = 1, val seen: Set<String> = emptySet(),
    val trips: List<SentinelTrip> = emptyList(), val jobs: List<SentinelLocationJob> = emptyList(),
)

/** Coordinate-free local replacement for the old remote trip/report/distance jobs. */
class OrbisSentinelLocationStore(
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val fingerprint: (() -> Any?)? = null,
) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private var existed = false
    private var cachedFingerprint: Any? = null
    private var cachedRaw: String? = null
    private var cachedState: SentinelLocationState? = null

    @Synchronized fun accept(ruleId: String, raw: String, now: Long, allowNotices: Boolean): Boolean {
        val event = json.parseToJsonElement(raw).jsonObject
        fun required(key: String) = event[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: error("invalid_location_event")
        val id = required("event_id")
        val session = required("away_session_id")
        val type = required("type")
        require(id.length <= 180 && session.length <= 180)
        val occurred = event["occurred_at"]?.jsonPrimitive?.longOrNull ?: error("invalid_location_time")
        require(occurred in 1..now + 300_000)
        val label = event["zone_label"]?.jsonPrimitive?.contentOrNull.orEmpty().filterNot { it.isISOControl() }.take(24)
            .ifBlank { "安全区域" }
        val override = event["reported_override"]?.jsonPrimitive?.booleanOrNull == true
        val before = load()
        val seenKey = sentinelIdentityHash("$ruleId\n$id")
        if (seenKey in before.seen) return false
        val key = sentinelIdentityHash("$ruleId\n$session")
        var trip = before.trips.firstOrNull { it.key == key } ?: SentinelTrip(key, ruleId, session, departedAtMs = occurred)
        var jobs = before.jobs
        fun cancelChecks() { jobs = jobs.map { if (it.tripKey == key && it.kind in CHECKS && it.status == "pending") it.copy(status = "cancelled") else it } }
        fun schedule(kind: String, at: Long) {
            if (!allowNotices) return
            val eventId = "geo:" + sentinelIdentityHash("$ruleId\n$session\n$kind")
            if (jobs.none { it.eventId == eventId }) jobs = jobs + SentinelLocationJob(eventId, ruleId, key, kind, at, occurred)
        }
        when (type) {
            "zone_exit_confirmed" -> {
                if (trip.closedAtMs == null) {
                    trip = trip.copy(origin = label, departedAtMs = occurred, away = true, reported = trip.reported || override)
                    if (trip.reported) cancelChecks() else schedule("initial", maxOf(now, occurred))
                }
            }
            "distance_tier_crossed" -> {
                trip = trip.copy(distanceAtMs = occurred)
                if (trip.away && !trip.reported && trip.firstSentAtMs != null) schedule("distance", maxOf(now, occurred, checkNotNull(trip.firstSentAtMs) + SECOND_DELAY))
            }
            "zone_enter_confirmed", "offline_trip_summary" -> {
                val wasClosed = trip.closedAtMs != null
                trip = trip.copy(away = false, destination = label, reported = trip.reported || override,
                    closedAtMs = maxOf(trip.closedAtMs ?: 0, occurred))
                cancelChecks()
                if (!wasClosed) schedule(if (type == "zone_enter_confirmed") "arrival" else "offline", now)
            }
            "report_acknowledged" -> {
                trip = trip.copy(reported = true)
                cancelChecks()
                if (trip.firstSentAtMs != null) schedule("correction", now)
            }
            "tracking_paused", "location_degraded" -> {
                // Privacy stop cancels pending speculative safety notices; degraded fixes are diagnostics.
                if (type == "tracking_paused") {
                    trip = trip.copy(away = false, closedAtMs = occurred)
                    cancelChecks()
                }
            }
            else -> error("invalid_location_type")
        }
        save(before.copy(seen = before.seen + seenKey, trips = before.trips.filterNot { it.key == key } + trip, jobs = jobs))
        return true
    }

    @Synchronized fun due(now: Long): List<SentinelLocationJob> = load().jobs.filter { it.status == "pending" && it.dueAtMs <= now }
    @Synchronized fun pendingForRule(ruleId: String): List<SentinelLocationJob> =
        load().jobs.filter { it.ruleId == ruleId && it.status == "pending" }
    @Synchronized fun job(eventId: String): SentinelLocationJob? = load().jobs.firstOrNull { it.eventId == eventId }
    @Synchronized fun initialJobForTrip(tripKey: String): SentinelLocationJob? =
        load().jobs.firstOrNull { it.tripKey == tripKey && it.kind == "initial" }
    @Synchronized fun trip(job: SentinelLocationJob): SentinelTrip? = load().trips.firstOrNull { it.key == job.tripKey }

    /**
     * Reconciles a previously accepted location delivery whose inbox receipt later became
     * unknown/failed/cancelled asynchronously. Never resends the delivery; clears [firstSentAtMs]
     * and cancels any pending distance reminder if the initial departure delivery did not settle.
     */
    @Synchronized fun reconcileDeliveredReceipt(eventId: String, receiptState: String?): Boolean {
        val mapped = sentinelLocationJobStatusFromReceipt(receiptState)
        if (mapped !in setOf("unknown", "cancelled")) return false
        val before = load()
        val existing = before.jobs.firstOrNull { it.eventId == eventId } ?: return false
        if (existing.status != "accepted") return false
        var jobs = before.jobs.map { if (it.eventId == eventId) it.copy(status = mapped) else it }
        var trips = before.trips
        if (existing.kind == "initial") {
            trips = trips.map { if (it.key == existing.tripKey) it.copy(firstSentAtMs = null) else it }
            jobs = jobs.map {
                if (it.tripKey == existing.tripKey && it.kind == "distance" && it.status == "pending") {
                    it.copy(status = "cancelled")
                } else it
            }
        }
        save(before.copy(trips = trips, jobs = jobs))
        return true
    }

    /** Latest arrival/closure timestamp for an earlier trip of the same rule before [beforeMs]. */
    @Synchronized fun latestClosedAtBefore(ruleId: String, beforeMs: Long, excludeTripKey: String? = null): Long? =
        load().trips.asSequence()
            .filter { it.ruleId == ruleId && it.key != excludeTripKey }
            .mapNotNull { it.closedAtMs }
            .filter { it < beforeMs }
            .maxOrNull()

    @Synchronized fun mark(job: SentinelLocationJob, status: String, now: Long) {
        require(status in setOf("accepted", "cancelled", "reported", "unknown"))
        val before = load()
        val existing = before.jobs.firstOrNull { it.eventId == job.eventId } ?: return
        if (existing.status != "pending") return
        var jobs = before.jobs.map { if (it.eventId == job.eventId) it.copy(status = status) else it }
        var trips = before.trips
        val trip = before.trips.firstOrNull { it.key == job.tripKey }
        if (trip != null) {
            var updated = trip
            if (status == "reported") {
                updated = trip.copy(reported = true)
                jobs = jobs.map { if (it.tripKey == trip.key && it.kind in CHECKS && it.status == "pending") it.copy(status = "reported") else it }
            } else if (status == "accepted" && job.kind == "initial") {
                updated = trip.copy(firstSentAtMs = now)
                if (trip.distanceAtMs != null && trip.away && !trip.reported) {
                    val id = "geo:" + sentinelIdentityHash("${trip.ruleId}\n${trip.sessionId}\ndistance")
                    if (jobs.none { it.eventId == id }) jobs += SentinelLocationJob(id, trip.ruleId, trip.key, "distance", now + SECOND_DELAY, checkNotNull(trip.distanceAtMs))
                }
            }
            trips = trips.map { if (it.key == trip.key) updated else it }
        }
        save(before.copy(trips = trips, jobs = jobs))
    }

    @Synchronized fun cancelInactive(activeRuleIds: Set<String>, resumedAtMs: Long?) {
        val before = load()
        val jobs = before.jobs.map {
            if (it.status == "pending" && (it.ruleId !in activeRuleIds || (resumedAtMs != null && it.occurredAtMs < resumedAtMs))) it.copy(status = "cancelled") else it
        }
        if (jobs != before.jobs) save(before.copy(jobs = jobs))
    }

    private fun load(): SentinelLocationState {
        val fp = fingerprint?.invoke()
        val cached = cachedState
        if (fp != null && fp == cachedFingerprint && cached != null) return cached
        val raw = read() ?: run {
            check(!existed) { "sentinel_locations_disappeared" }
            cachedFingerprint = null
            cachedRaw = null
            cachedState = null
            return SentinelLocationState()
        }
        if (cached != null && raw == cachedRaw) {
            cachedFingerprint = fp
            return cached
        }
        val state = json.decodeFromString<SentinelLocationState>(raw)
        val seenJobs = HashSet<String>(state.jobs.size + 1)
        require(state.version == 1 && state.jobs.all { seenJobs.add(it.eventId) })
        existed = true
        cachedRaw = raw
        cachedState = state
        cachedFingerprint = fp
        return state
    }
    private fun save(state: SentinelLocationState) {
        val encoded = json.encodeToString(state)
        cachedFingerprint = null
        cachedRaw = null
        cachedState = null
        write(encoded)
        check(read() == encoded) { "sentinel_locations_write_unverified" }
        existed = true
        cachedRaw = encoded
        cachedState = state
        cachedFingerprint = fingerprint?.invoke()
    }
    companion object {
        const val SECOND_DELAY = 15 * 60_000L
        const val PRE_DEPARTURE_REPORT_LOOKBACK_MS = 2 * 3_600_000L
        val CHECKS = setOf("initial", "distance")
    }
}

data class TimedHumanMessage(val timestampMs: Long, val text: String)

fun sentinelHumanReportWindowStartMs(
    departedAtMs: Long,
    previousClosedAtMs: Long?,
    lookbackMs: Long = OrbisSentinelLocationStore.PRE_DEPARTURE_REPORT_LOOKBACK_MS,
): Long {
    val lookbackStart = (departedAtMs - lookbackMs).coerceAtLeast(0L)
    return if (previousClosedAtMs != null && previousClosedAtMs < departedAtMs) {
        maxOf(lookbackStart, previousClosedAtMs)
    } else {
        lookbackStart
    }
}

private const val TRAVEL_ACTION_PATTERN =
    "出门|外出|出发|离开|回家|回学校|回宿舍|去学校|去公司|返程|到家|到学校|到宿舍|到公司|到了|在外面|报备"
private const val PHYSICAL_PLACE_PATTERN =
    "家|这里|这儿|学校|宿舍|公司|单位|教室|实验室|图书馆|安全区|安全区域"

private const val SELF_SUBJECT_PATTERN =
    "(?:我|咱)(?![爸妈爹娘哥姐弟妹爷奶叔姨姑舅嫂侄娃孩儿女媳夫妻对象伴侣男友女友朋友同学室友同事老板领导老师猫狗])"
private val REPORT_CANCEL_INLINE_REGEX = Regex(
    "$SELF_SUBJECT_PATTERN.*(?:不出门(?:了|啦|咯)?|不出去了?|不去了|不走了|(?:不打算|不想)(?:出门|出去|去了|走了)(?:了|啦|咯)?)|" +
        "$SELF_SUBJECT_PATTERN.*(?<!不打算)(?<!不想)(?<!不会)(?<!不要)(?<!没打算)(?<!没有)取消.*(?:出门|外出|出发|行程|返程)(?:了|啦|咯)?"
)
private val REPORT_CANCEL_CLAUSE_REGEX = Regex(
    "^(?:还是|先|暂时|决定|临时|突然|那就|干脆|算了)?(?:不出门(?:了|啦|咯)?|不出去了?|不去了|不走了|(?:不打算|不想)(?:出门|出去|去了|走了)(?:了|啦|咯)?|(?:已经|已)?取消.*(?:出门|外出|出发|行程|返程)(?:了|啦|咯)?)$"
)
private val REPORT_NEGATIVE_REGEXES = listOf(
    "我.*(不出门了|不出去了|不去了|不走了)",
    "我.*取消.*(出门|外出|出发|行程|返程)",
    "如果我.*($TRAVEL_ACTION_PATTERN)",
    "假如我.*($TRAVEL_ACTION_PATTERN)",
    "不是我.*(出门|外出|出发|离开|回家|返程|报备)",
    "我.*($TRAVEL_ACTION_PATTERN).*(吗|么|没|没有|\\?|？)$",
).map(::Regex)
private val REPORT_DEPARTURE_POSITIVE_REGEXES = listOf(
    "我(已经|刚刚|刚|现在|已)?(出门|出发|离开($PHYSICAL_PLACE_PATTERN))了?",
    "我(已经|现在)?在外面",
    "我(今天|现在|一会儿|等会儿|待会儿|马上|稍后)?(要|准备|打算|计划|会)(出门|出发|离开($PHYSICAL_PLACE_PATTERN)|去学校|去公司|回家|回学校|回宿舍)",
    "我(一会儿|等会儿|待会儿|马上|稍后)(出门|出发|离开($PHYSICAL_PLACE_PATTERN)|去学校|去公司|回家|回学校|回宿舍)",
    "我已(经)?(向.*)?报备(?:过了|完了|过|完|了)?$",
    "我已(经)?(向.*)?报备(?:过了|完了|过|完|了)?(出门|外出|出发|离开($PHYSICAL_PLACE_PATTERN)|行程|去向|返程|回家|回学校|回宿舍|去学校|去公司)",
    "我已(经)?向.*(说明|告诉).*(出门|外出|出发|离开($PHYSICAL_PLACE_PATTERN)|行程|去向|返程|回家|回学校|回宿舍|去学校|去公司)",
    "我已(经)?(告诉|告知)(你|对方|联系人).*(出门|外出|出发|离开($PHYSICAL_PLACE_PATTERN)|行程|去向|返程|回家|回学校|回宿舍|去学校|去公司)",
).map(::Regex)
private val REPORT_ARRIVAL_POSITIVE_REGEXES = listOf(
    "我(已经|刚刚|刚|现在|已)?(到家|到学校|到宿舍|到公司|到了)了?",
).map(::Regex)

private val REPORT_CLAUSE_SPLIT_REGEX = Regex("(?<=[，,。！？!?;；\\n])")
private val REPORT_TRAILING_NON_QUESTION_PUNCT = Regex("[，,。！!;；\\n]+$")

private fun splitReportClauses(raw: String): List<String> =
    raw.split(REPORT_CLAUSE_SPLIT_REGEX)
        .map { it.replace(Regex("\\s+"), "").replace(REPORT_TRAILING_NON_QUESTION_PUNCT, "") }
        .filter { it.isNotEmpty() }

private fun isReportCancelClause(clause: String): Boolean =
    !clause.endsWith("?") && !clause.endsWith("？") &&
        (REPORT_CANCEL_INLINE_REGEX.containsMatchIn(clause) || REPORT_CANCEL_CLAUSE_REGEX.matches(clause))

fun sentinelLocationJobStatusFromReceipt(receiptState: String?): String = when (receiptState) {
    null, "unknown", "failed", "target_invalid" -> "unknown"
    "suppressed", "skipped" -> "cancelled"
    else -> "accepted"
}

/** Human messages only are passed here; sentinel/assistant text must never count as reporting. */
fun sentinelHumanReported(messages: List<String>, includeArrivalPhrases: Boolean = true): Boolean {
    var remaining = 6000
    for (raw in messages.takeLast(20).asReversed()) {
        if (remaining == 0) break
        val bounded = raw.takeLast(remaining)
        remaining -= bounded.length
        for (clause in splitReportClauses(bounded).asReversed()) {
            if (isReportCancelClause(clause)) return false
            if (REPORT_NEGATIVE_REGEXES.any { it.containsMatchIn(clause) }) continue
            if (REPORT_DEPARTURE_POSITIVE_REGEXES.any { it.containsMatchIn(clause) }) return true
            if (includeArrivalPhrases && REPORT_ARRIVAL_POSITIVE_REGEXES.any { it.containsMatchIn(clause) }) return true
        }
    }
    return false
}

/**
 * Trip-aware report check:
 * - For departure (`initial`), arrival phrases like "我到学校了" never suppress leaving that zone.
 * - For `distance`, arrival phrases only count if spoken AT/AFTER [departedAtMs] (the current trip).
 */
fun sentinelHumanReportedForTrip(
    messages: List<TimedHumanMessage>,
    departedAtMs: Long,
    jobKind: String,
): Boolean {
    var remaining = 6000
    for (item in messages.takeLast(20).asReversed()) {
        if (remaining == 0) break
        val bounded = item.text.takeLast(remaining)
        remaining -= bounded.length
        val allowArrival = jobKind == "distance" && item.timestampMs >= departedAtMs
        for (clause in splitReportClauses(bounded).asReversed()) {
            if (isReportCancelClause(clause)) return false
            if (REPORT_NEGATIVE_REGEXES.any { it.containsMatchIn(clause) }) continue
            if (REPORT_DEPARTURE_POSITIVE_REGEXES.any { it.containsMatchIn(clause) }) return true
            if (allowArrival && REPORT_ARRIVAL_POSITIVE_REGEXES.any { it.containsMatchIn(clause) }) return true
        }
    }
    return false
}

fun sentinelLocationFacts(job: SentinelLocationJob, trip: SentinelTrip, address: String = "用户",
    hostAddress: me.rerere.ai.ui.HostUserAddress = me.rerere.ai.ui.HostUserAddress()): String = when (job.kind) {
    "initial" -> "定位已确认${address}离开「${trip.origin}」，当前对话中尚未核对到报备。"
    "distance" -> "${address}仍在外且已越过${hostAddress.human}设定的距离，尚未核对到报备；这是本次外出的最后一次距离提醒。"
    "arrival" -> "${address}已到达「${trip.destination}」。"
    "offline" -> "离线期间完成了一次外出，现已到达「${trip.destination}」；已合并为一条播报，不补发过时的离开提醒。"
    "correction" -> "已收到本次外出的补充报备，后续提醒已取消。"
    else -> error("invalid_location_job")
}

/**
 * Dynamic notification title for geofence deliveries based on the actual triggered zone/event,
 * instead of a static rule name that may still reference a previously deleted fence (e.g. "到学校了").
 */
fun sentinelLocationNotificationTitle(job: SentinelLocationJob, trip: SentinelTrip): String {
    val origin = trip.origin.ifBlank { "安全区域" }
    val destination = trip.destination.ifBlank { "安全区域" }
    return when (job.kind) {
        "initial" -> "已离开「$origin」"
        "distance" -> "外出距离提醒"
        "arrival", "offline" -> "已到达「$destination」"
        "correction" -> "已收到外出报备"
        else -> "位置围栏播报"
    }
}
