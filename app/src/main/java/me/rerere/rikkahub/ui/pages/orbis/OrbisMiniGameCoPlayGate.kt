package me.rerere.rikkahub.ui.pages.orbis

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.orbis.ORBIS_MINIGAME_COPLAY_DEFAULT_MAX_CALLS
import me.rerere.rikkahub.data.orbis.ORBIS_MINIGAME_EVENT_AI_ACTION
import me.rerere.rikkahub.data.orbis.ORBIS_MINIGAME_EVENT_AI_TURN
import me.rerere.rikkahub.data.orbis.OrbisMiniGameAiTurnRequest
import me.rerere.rikkahub.data.orbis.OrbisMiniGameAiTurnResult
import me.rerere.rikkahub.data.orbis.parseOrbisMiniGameAiTurnRequest

internal data class OrbisMiniGameCoPlaySnapshot(
    val enabled: Boolean,
    val busy: Boolean,
    val callsUsed: Int,
    val maxCalls: Int,
)

/**
 * Human-opt-in, single-in-flight, budget-bounded gate for HTML mini-game AI co-play turns.
 *
 * Untrusted HTML/JS can NEVER trigger a model call until the human flips "AI 同局" ON, can only
 * have 1 turn in flight at a time, and stops immediately when the frame closes or the user turns
 * co-play OFF.
 */
internal class OrbisMiniGameCoPlayGate(
    private val maxCalls: Int = ORBIS_MINIGAME_COPLAY_DEFAULT_MAX_CALLS,
    private val onRequestTurn: (OrbisMiniGameAiTurnRequest) -> Unit,
    private val onDeliverEvent: (eventName: String, detailJson: String) -> Unit,
    private val onStateChange: (OrbisMiniGameCoPlaySnapshot) -> Unit = {},
) {
    private val lock = Any()
    private var open: Boolean = true
    private var enabled: Boolean = false
    private var callsUsed: Int = 0
    private var inFlightRequestId: String? = null

    fun snapshot(): OrbisMiniGameCoPlaySnapshot = synchronized(lock) {
        OrbisMiniGameCoPlaySnapshot(
            enabled = open && enabled,
            busy = open && inFlightRequestId != null,
            callsUsed = callsUsed,
            maxCalls = maxCalls,
        )
    }

    fun setEnabled(value: Boolean) {
        val (cancelledId, snap) = synchronized(lock) {
            if (!open) return
            enabled = value
            val aborted = if (!value) inFlightRequestId else null
            if (!value) inFlightRequestId = null
            aborted to OrbisMiniGameCoPlaySnapshot(enabled = enabled, busy = inFlightRequestId != null, callsUsed = callsUsed, maxCalls = maxCalls)
        }
        onStateChange(snap)
        if (cancelledId != null) {
            onDeliverEvent(
                ORBIS_MINIGAME_EVENT_AI_TURN,
                buildJsonObject {
                    put("ok", false)
                    put("request_id", cancelledId)
                    put("error", "coplay_disabled_by_human")
                }.toString(),
            )
        }
    }

    fun cancelInFlight(): Boolean {
        val (cancelledId, snap) = synchronized(lock) {
            val active = inFlightRequestId ?: return false
            inFlightRequestId = null
            active to OrbisMiniGameCoPlaySnapshot(enabled = open && enabled, busy = false, callsUsed = callsUsed, maxCalls = maxCalls)
        }
        onStateChange(snap)
        onDeliverEvent(
            ORBIS_MINIGAME_EVENT_AI_TURN,
            buildJsonObject {
                put("ok", false)
                put("request_id", cancelledId)
                put("error", "coplay_cancelled")
            }.toString(),
        )
        return true
    }

    fun close() {
        val snap = synchronized(lock) {
            open = false
            enabled = false
            inFlightRequestId = null
            OrbisMiniGameCoPlaySnapshot(enabled = false, busy = false, callsUsed = callsUsed, maxCalls = maxCalls)
        }
        onStateChange(snap)
    }

    fun status(): String = synchronized(lock) {
        val isOpenEnabled = open && enabled
        buildJsonObject {
            put("ok", true)
            put("enabled", isOpenEnabled)
            put("busy", open && inFlightRequestId != null)
            put("calls_used", callsUsed)
            put("max_calls", maxCalls)
            put("remaining", (maxCalls - callsUsed).coerceAtLeast(0))
        }.toString()
    }

    fun requestTurn(payload: String): String {
        val parsed = try {
            parseOrbisMiniGameAiTurnRequest(payload)
        } catch (_: Exception) {
            return buildJsonObject {
                put("ok", false)
                put("error", "invalid_coplay_request")
            }.toString()
        }

        val acceptedSnap: OrbisMiniGameCoPlaySnapshot = synchronized(lock) {
            if (!open) {
                return buildJsonObject { put("ok", false); put("error", "game_frame_closed") }.toString()
            }
            if (!enabled) {
                return buildJsonObject { put("ok", false); put("error", "coplay_disabled_by_human") }.toString()
            }
            if (inFlightRequestId != null) {
                return buildJsonObject { put("ok", false); put("error", "coplay_turn_already_running") }.toString()
            }
            if (callsUsed >= maxCalls) {
                return buildJsonObject {
                    put("ok", false)
                    put("error", "coplay_budget_exhausted")
                    put("calls_used", callsUsed)
                    put("max_calls", maxCalls)
                }.toString()
            }
            inFlightRequestId = parsed.requestId
            callsUsed += 1
            OrbisMiniGameCoPlaySnapshot(enabled = true, busy = true, callsUsed = callsUsed, maxCalls = maxCalls)
        }

        onStateChange(acceptedSnap)
        try {
            onRequestTurn(parsed)
        } catch (_: Exception) {
            failTurn(parsed.requestId, "coplay_dispatch_failed")
            return buildJsonObject { put("ok", false); put("error", "coplay_dispatch_failed") }.toString()
        }
        return buildJsonObject {
            put("ok", true)
            put("accepted", true)
            put("request_id", parsed.requestId)
            put("calls_used", acceptedSnap.callsUsed)
            put("remaining", (acceptedSnap.maxCalls - acceptedSnap.callsUsed).coerceAtLeast(0))
        }.toString()
    }

    fun completeTurn(result: OrbisMiniGameAiTurnResult): Boolean {
        val snap = synchronized(lock) {
            if (!open || !enabled || inFlightRequestId != result.requestId) return false
            inFlightRequestId = null
            OrbisMiniGameCoPlaySnapshot(enabled = true, busy = false, callsUsed = callsUsed, maxCalls = maxCalls)
        }
        onStateChange(snap)
        onDeliverEvent(
            ORBIS_MINIGAME_EVENT_AI_TURN,
            buildJsonObject {
                put("ok", true)
                put("request_id", result.requestId)
                put("action", result.action)
                if (result.comment.isNotEmpty()) put("comment", result.comment)
            }.toString(),
        )
        return true
    }

    fun failTurn(requestId: String, errorCode: String): Boolean {
        val snap = synchronized(lock) {
            if (inFlightRequestId != requestId) return false
            inFlightRequestId = null
            OrbisMiniGameCoPlaySnapshot(enabled = open && enabled, busy = false, callsUsed = callsUsed, maxCalls = maxCalls)
        }
        onStateChange(snap)
        if (!snap.enabled) return false
        val safeCode = errorCode.takeIf { it.matches(Regex("[a-z0-9_]{1,64}")) } ?: "coplay_turn_failed"
        onDeliverEvent(
            ORBIS_MINIGAME_EVENT_AI_TURN,
            buildJsonObject {
                put("ok", false)
                put("request_id", requestId)
                put("error", safeCode)
            }.toString(),
        )
        return true
    }

    fun deliverChatAction(action: String, comment: String, revision: Long): Boolean {
        val allowed = synchronized(lock) { open && enabled }
        if (!allowed) return false
        onDeliverEvent(
            ORBIS_MINIGAME_EVENT_AI_ACTION,
            buildJsonObject {
                put("source", "chat_tool")
                put("action", action)
                put("revision", revision)
                if (comment.isNotEmpty()) put("comment", comment)
            }.toString(),
        )
        return true
    }
}
