package me.rerere.rikkahub.ui.pages.orbis

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicLong
import me.rerere.rikkahub.data.orbis.ORBIS_MINIGAME_DM_DEFAULT_MAX_CALLS
import me.rerere.rikkahub.data.orbis.ORBIS_MINIGAME_DM_MIN_INTERVAL_MS
import me.rerere.rikkahub.data.orbis.ORBIS_MINIGAME_EVENT_DM_TURN
import me.rerere.rikkahub.data.orbis.OrbisMiniGameDmRequest
import me.rerere.rikkahub.data.orbis.OrbisMiniGameDmResult
import me.rerere.rikkahub.data.orbis.parseOrbisMiniGameDmRequest

internal data class OrbisMiniGameDmSnapshot(
    val enabled: Boolean,
    val configured: Boolean,
    val busy: Boolean,
    val callsUsed: Int,
    val maxCalls: Int,
)

/**
 * Human-opt-in, single-in-flight, cooldown- and budget-bounded gate for HTML mini-game independent DM calls (#51).
 *
 * Completely separated from [OrbisMiniGameCoPlayGate] so an assistant can play alongside the human
 * while an independent DM API narrates/referees without mixing memory, credentials, or turn budgets.
 */
internal class OrbisMiniGameDmGate(
    private val maxCalls: Int = ORBIS_MINIGAME_DM_DEFAULT_MAX_CALLS,
    private val minIntervalMs: Long = ORBIS_MINIGAME_DM_MIN_INTERVAL_MS,
    initialCallsUsed: Int = 0,
    private val reservePersistentCall: (() -> Int)? = null,
    private val deferCallAccountingToDispatch: Boolean = false,
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
    private val onRequestDm: (OrbisMiniGameDmRequest) -> Unit,
    private val onDeliverEvent: (eventName: String, detailJson: String) -> Unit,
    private val onStateChange: (OrbisMiniGameDmSnapshot) -> Unit = {},
) {
    private val lock = Any()
    private var open: Boolean = true
    private var enabled: Boolean = false
    private var configured: Boolean = false
    private var callsUsed: Int = initialCallsUsed.coerceAtLeast(0)
    private var inFlightRequestId: String? = null
    private var inFlightTurnToken: Long = 0L
    private var nextTurnToken: Long = 0L
    private var lastAcceptedElapsedMs: Long = Long.MIN_VALUE

    fun isRequestActive(requestId: String, turnToken: Long): Boolean = synchronized(lock) {
        open && enabled && turnToken > 0L && inFlightRequestId == requestId && inFlightTurnToken == turnToken
    }

    fun snapshot(): OrbisMiniGameDmSnapshot = synchronized(lock) {
        OrbisMiniGameDmSnapshot(
            enabled = open && enabled,
            configured = configured,
            busy = open && inFlightRequestId != null,
            callsUsed = callsUsed,
            maxCalls = maxCalls,
        )
    }

    fun setConfigured(value: Boolean) {
        val (abortedId, snap) = synchronized(lock) {
            if (!open) return
            configured = value
            val aborted = if (!value) {
                enabled = false
                inFlightTurnToken = 0L
                inFlightRequestId.also { inFlightRequestId = null }
            } else null
            aborted to OrbisMiniGameDmSnapshot(
                enabled = open && enabled,
                configured = configured,
                busy = open && inFlightRequestId != null,
                callsUsed = callsUsed,
                maxCalls = maxCalls,
            )
        }
        onStateChange(snap)
        if (abortedId != null) {
            onDeliverEvent(
                ORBIS_MINIGAME_EVENT_DM_TURN,
                buildJsonObject {
                    put("ok", false)
                    put("request_id", abortedId)
                    put("error", "dm_not_configured")
                }.toString(),
            )
        }
    }

    fun setEnabled(value: Boolean): Boolean {
        val (accepted, cancelledId, snap) = synchronized(lock) {
            if (!open) return false
            if (value && !configured) {
                return false
            }
            enabled = value
            val aborted = if (!value) {
                inFlightTurnToken = 0L
                inFlightRequestId.also { inFlightRequestId = null }
            } else null
            Triple(
                true,
                aborted,
                OrbisMiniGameDmSnapshot(
                    enabled = enabled,
                    configured = configured,
                    busy = inFlightRequestId != null,
                    callsUsed = callsUsed,
                    maxCalls = maxCalls,
                ),
            )
        }
        onStateChange(snap)
        if (cancelledId != null) {
            onDeliverEvent(
                ORBIS_MINIGAME_EVENT_DM_TURN,
                buildJsonObject {
                    put("ok", false)
                    put("request_id", cancelledId)
                    put("error", "dm_disabled_by_human")
                }.toString(),
            )
        }
        return accepted
    }

    fun cancelInFlight(): Boolean {
        val (cancelledId, snap) = synchronized(lock) {
            val active = inFlightRequestId ?: return false
            inFlightRequestId = null
            inFlightTurnToken = 0L
            active to OrbisMiniGameDmSnapshot(
                enabled = open && enabled,
                configured = configured,
                busy = false,
                callsUsed = callsUsed,
                maxCalls = maxCalls,
            )
        }
        onStateChange(snap)
        onDeliverEvent(
            ORBIS_MINIGAME_EVENT_DM_TURN,
            buildJsonObject {
                put("ok", false)
                put("request_id", cancelledId)
                put("error", "dm_cancelled")
            }.toString(),
        )
        return true
    }

    fun close() {
        val snap = synchronized(lock) {
            open = false
            enabled = false
            inFlightRequestId = null
            inFlightTurnToken = 0L
            OrbisMiniGameDmSnapshot(
                enabled = false,
                configured = configured,
                busy = false,
                callsUsed = callsUsed,
                maxCalls = maxCalls,
            )
        }
        onStateChange(snap)
    }

    fun status(): String = synchronized(lock) {
        buildJsonObject {
            put("ok", true)
            put("enabled", open && enabled)
            put("configured", configured)
            put("busy", open && inFlightRequestId != null)
            put("calls_used", callsUsed)
            put("max_calls", maxCalls)
            put("remaining", (maxCalls - callsUsed).coerceAtLeast(0))
            put("cooldown_ms", minIntervalMs)
        }.toString()
    }

    fun requestDm(payload: String): String {
        val parsed = try {
            parseOrbisMiniGameDmRequest(payload)
        } catch (_: Exception) {
            return buildJsonObject {
                put("ok", false)
                put("error", "dm_invalid_request")
            }.toString()
        }

        val acceptedPair: Pair<OrbisMiniGameDmRequest, OrbisMiniGameDmSnapshot> = synchronized(lock) {
            if (!open) {
                return buildJsonObject { put("ok", false); put("error", "game_frame_closed") }.toString()
            }
            if (!configured) {
                return buildJsonObject { put("ok", false); put("error", "dm_not_configured") }.toString()
            }
            if (!enabled) {
                return buildJsonObject { put("ok", false); put("error", "dm_disabled_by_human") }.toString()
            }
            if (inFlightRequestId != null) {
                return buildJsonObject { put("ok", false); put("error", "dm_turn_already_running") }.toString()
            }
            if (callsUsed >= maxCalls) {
                return buildJsonObject {
                    put("ok", false)
                    put("error", "dm_budget_exhausted")
                    put("calls_used", callsUsed)
                    put("max_calls", maxCalls)
                }.toString()
            }
            val now = elapsedClock()
            if (lastAcceptedElapsedMs != Long.MIN_VALUE && now - lastAcceptedElapsedMs < minIntervalMs) {
                val waitMs = (minIntervalMs - (now - lastAcceptedElapsedMs)).coerceAtLeast(1L)
                return buildJsonObject {
                    put("ok", false)
                    put("error", "dm_cooldown")
                    put("retry_after_ms", waitMs)
                }.toString()
            }
            val nextCount = if (deferCallAccountingToDispatch) {
                callsUsed
            } else if (reservePersistentCall != null) {
                try {
                    reservePersistentCall.invoke()
                } catch (e: Exception) {
                    val errCode = if (e.message == "dm_budget_exhausted") "dm_budget_exhausted" else "dm_storage_unavailable"
                    return buildJsonObject {
                        put("ok", false)
                        put("error", errCode)
                        put("calls_used", callsUsed)
                        put("max_calls", maxCalls)
                    }.toString()
                }
            } else {
                callsUsed + 1
            }
            val token = ++nextTurnToken
            inFlightRequestId = parsed.requestId
            inFlightTurnToken = token
            lastAcceptedElapsedMs = now
            if (!deferCallAccountingToDispatch) {
                callsUsed = nextCount.coerceAtLeast(callsUsed + 1)
            }
            val taggedRequest = parsed.copy(turnToken = token)
            taggedRequest to OrbisMiniGameDmSnapshot(
                enabled = true,
                configured = true,
                busy = true,
                callsUsed = callsUsed,
                maxCalls = maxCalls,
            )
        }

        val (taggedRequest, acceptedSnap) = acceptedPair
        onStateChange(acceptedSnap)
        if (!isRequestActive(taggedRequest.requestId, taggedRequest.turnToken)) {
            return buildJsonObject { put("ok", false); put("error", "dm_cancelled") }.toString()
        }
        try {
            onRequestDm(taggedRequest)
        } catch (_: Exception) {
            failTurn(taggedRequest.requestId, "dm_dispatch_failed", taggedRequest.turnToken)
            return buildJsonObject { put("ok", false); put("error", "dm_dispatch_failed") }.toString()
        }
        return buildJsonObject {
            put("ok", true)
            put("accepted", true)
            put("request_id", taggedRequest.requestId)
            put("calls_used", acceptedSnap.callsUsed)
            put("remaining", (acceptedSnap.maxCalls - acceptedSnap.callsUsed).coerceAtLeast(0))
        }.toString()
    }

    /**
     * Persistently commits one DM call right before upstream dispatch, strictly AFTER the caller has
     * verified source identity and while `(requestId, turnToken)` is still the active turn (#51).
     */
    fun commitPersistentCall(requestId: String, turnToken: Long): Int {
        val (committedCount, snap) = synchronized(lock) {
            check(open && enabled && turnToken > 0L && inFlightRequestId == requestId && inFlightTurnToken == turnToken) {
                "dm_cancelled"
            }
            if (callsUsed >= maxCalls) {
                error("dm_budget_exhausted")
            }
            val reserved = if (reservePersistentCall != null) {
                try {
                    reservePersistentCall.invoke()
                } catch (e: Exception) {
                    if (e.message == "dm_budget_exhausted") error("dm_budget_exhausted")
                    else error("dm_storage_unavailable")
                }
            } else {
                callsUsed + 1
            }
            callsUsed = reserved.coerceAtLeast(callsUsed + 1)
            callsUsed to OrbisMiniGameDmSnapshot(
                enabled = true,
                configured = configured,
                busy = true,
                callsUsed = callsUsed,
                maxCalls = maxCalls,
            )
        }
        onStateChange(snap)
        return committedCount
    }

    /**
     * Atomically verifies `(requestId, expectedTurnToken)`, immediately disables/pauses the gate
     * (before any async config refresh), clears in-flight state, and delivers [errorCode].
     */
    fun pauseAndFailTurn(requestId: String, errorCode: String, expectedTurnToken: Long): Boolean {
        val snap = synchronized(lock) {
            if (!open || inFlightRequestId != requestId || expectedTurnToken <= 0L || inFlightTurnToken != expectedTurnToken) {
                return false
            }
            enabled = false
            inFlightRequestId = null
            inFlightTurnToken = 0L
            OrbisMiniGameDmSnapshot(
                enabled = false,
                configured = configured,
                busy = false,
                callsUsed = callsUsed,
                maxCalls = maxCalls,
            )
        }
        onStateChange(snap)
        val safeCode = errorCode.takeIf { it.matches(Regex("[a-z0-9_]{1,64}")) } ?: "dm_request_failed"
        onDeliverEvent(
            ORBIS_MINIGAME_EVENT_DM_TURN,
            buildJsonObject {
                put("ok", false)
                put("request_id", requestId)
                put("error", safeCode)
            }.toString(),
        )
        return true
    }

    fun completeTurn(result: OrbisMiniGameDmResult, expectedTurnToken: Long? = null): Boolean {
        val snap = synchronized(lock) {
            if (!open || !enabled || inFlightRequestId != result.requestId) return false
            if (expectedTurnToken != null && inFlightTurnToken != expectedTurnToken) return false
            inFlightRequestId = null
            inFlightTurnToken = 0L
            OrbisMiniGameDmSnapshot(
                enabled = true,
                configured = configured,
                busy = false,
                callsUsed = callsUsed,
                maxCalls = maxCalls,
            )
        }
        onStateChange(snap)
        onDeliverEvent(
            ORBIS_MINIGAME_EVENT_DM_TURN,
            buildJsonObject {
                put("ok", true)
                put("request_id", result.requestId)
                put("narrative", result.narrative)
                result.structuredJson?.let { rawJson ->
                    runCatching { Json.parseToJsonElement(rawJson) }.getOrNull()?.let { put("data", it) }
                }
            }.toString(),
        )
        return true
    }

    fun failTurn(requestId: String, errorCode: String, expectedTurnToken: Long? = null): Boolean {
        val snap = synchronized(lock) {
            if (inFlightRequestId != requestId) return false
            if (expectedTurnToken != null && inFlightTurnToken != expectedTurnToken) return false
            inFlightRequestId = null
            inFlightTurnToken = 0L
            OrbisMiniGameDmSnapshot(
                enabled = open && enabled,
                configured = configured,
                busy = false,
                callsUsed = callsUsed,
                maxCalls = maxCalls,
            )
        }
        onStateChange(snap)
        if (!snap.enabled) return false
        val safeCode = errorCode.takeIf { it.matches(Regex("[a-z0-9_]{1,64}")) } ?: "dm_request_failed"
        onDeliverEvent(
            ORBIS_MINIGAME_EVENT_DM_TURN,
            buildJsonObject {
                put("ok", false)
                put("request_id", requestId)
                put("error", safeCode)
            }.toString(),
        )
        return true
    }
}

/**
 * Monotonic generation guard for async DM source refreshes (#51).
 * Never swallows [CancellationException] into `null` (preventing a cancelled stale refresh from
 * calling `setConfigured(false)` on a newly confirmed turn) and allows only the latest refresh to apply.
 */
internal class OrbisMiniGameDmRefreshGuard {
    private val generation = AtomicLong(0L)

    fun beginRefresh(): Long = generation.incrementAndGet()

    fun invalidatePending(): Long = generation.incrementAndGet()

    fun isCurrent(gen: Long): Boolean = gen > 0L && generation.get() == gen

    suspend fun <T> runLatest(
        resolve: suspend () -> T?,
        onApply: (T?) -> Unit,
    ): Boolean {
        val myGen = beginRefresh()
        val value = try {
            resolve()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        if (!isCurrent(myGen)) return false
        onApply(value)
        return true
    }
}
