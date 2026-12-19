package me.rerere.rikkahub.data.orbis

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas
import me.rerere.rikkahub.data.orbis.integration.OrbisAtlasSummaryLookupResult

private val SPECTRUM_LINE_PROMPT_REGEX = Regex("(?:0|[1-9][0-9]{0,3}):[1-9][0-9]{0,8}")

/** Parse `index:nonce` from `window.prompt("spectrum.line", ...)` strictly within snapshot bounds. */
internal fun parseSpectrumLinePrompt(defaultValue: String?, starCount: Int): Pair<Int, Int>? {
    if (defaultValue == null || starCount <= 0 || starCount > 2000) return null
    if (!SPECTRUM_LINE_PROMPT_REGEX.matches(defaultValue)) return null
    val colon = defaultValue.indexOf(':')
    val index = defaultValue.substring(0, colon).toIntOrNull() ?: return null
    val nonce = defaultValue.substring(colon + 1).toIntOrNull() ?: return null
    if (index !in 0 until starCount || nonce <= 0) return null
    return index to nonce
}

internal fun formatSpectrumLineStateScript(enabled: Boolean): String =
    "typeof window.orbisLineState==='function' && window.orbisLineState($enabled)"

internal fun formatSpectrumLineScript(nonce: Int, line: String?): String {
    val encoded = if (line == null) "null" else JsonPrimitive(line).toString()
    return "typeof window.orbisLine==='function' && window.orbisLine($nonce,$encoded)"
}

internal fun formatSpectrumOrbitScript(payloadJson: String?): String {
    val encoded = payloadJson?.takeIf { it.isNotBlank() } ?: "null"
    return "typeof window.orbisOrbit==='function' && window.orbisOrbit($encoded)"
}

/**
 * Pure session coordinator for single-star summary requests inside OrbisSpectrumView.
 * Ensures only the latest star request for the active foreground snapshot & authorization can deliver.
 */
internal class OrbisSpectrumLineCoordinator(
    private val scope: CoroutineScope,
    private val isHostActive: () -> Boolean,
    private val isSummaryAuthorized: () -> Boolean,
    private val evalJs: (String) -> Unit,
    private val fetchSummary: suspend (String) -> OrbisAtlasSummaryLookupResult,
    private val fetchOrbit: suspend (List<String>) -> String? = { null },
    private val onNotice: (String) -> Unit,
) {
    private var snapshot: Atlas.Snapshot? = null
    private var snapshotEpoch: Int = 0
    private var lineEnabled: Boolean = false
    private var lastEvaluatedLineState: Boolean? = null
    private var serial: Int = 0
    private var activeJob: Job? = null
    private var orbitSerial: Int = 0
    private var orbitJob: Job? = null

    fun attachSnapshot(nextSnapshot: Atlas.Snapshot, summaryAllowed: Boolean) {
        cancelInFlight()
        cancelOrbit()
        snapshot = nextSnapshot
        snapshotEpoch++
        lastEvaluatedLineState = null
        setLineEnabled(summaryAllowed)
    }

    fun setLineEnabled(allowed: Boolean) {
        val active = isHostActive()
        val effective = allowed && snapshot != null && active && isSummaryAuthorized()
        if (lastEvaluatedLineState == effective && lineEnabled == effective) {
            return
        }
        cancelInFlight()
        cancelOrbit()
        lineEnabled = effective
        if (active) {
            lastEvaluatedLineState = effective
            if (effective) {
                evalJs(formatSpectrumLineStateScript(true))
                requestOrbit()
            } else {
                evalJs(formatSpectrumOrbitScript(null))
                evalJs(formatSpectrumLineStateScript(false))
            }
        } else {
            lastEvaluatedLineState = null
        }
    }

    fun detach() {
        cancelInFlight()
        cancelOrbit()
        snapshot = null
        snapshotEpoch++
        lineEnabled = false
        if (isHostActive()) {
            lastEvaluatedLineState = false
            evalJs(formatSpectrumOrbitScript(null))
            evalJs(formatSpectrumLineStateScript(false))
        } else {
            lastEvaluatedLineState = null
        }
    }

    fun requestLine(index: Int, nonce: Int) {
        if (nonce <= 0 || !isHostActive()) return
        val currentSnapshot = snapshot
        val currentEpoch = snapshotEpoch
        if (currentSnapshot == null || index !in currentSnapshot.stars.indices) {
            evalJs(formatSpectrumLineScript(nonce, null))
            return
        }
        cancelInFlight()
        if (!lineEnabled || !isSummaryAuthorized()) {
            cancelOrbit()
            lineEnabled = false
            lastEvaluatedLineState = false
            evalJs(formatSpectrumOrbitScript(null))
            evalJs(formatSpectrumLineStateScript(false))
            evalJs(formatSpectrumLineScript(nonce, null))
            return
        }
        val ticket = ++serial
        val starId = currentSnapshot.stars[index].id
        activeJob = scope.launch {
            val outcome = try {
                fetchSummary(starId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                OrbisAtlasSummaryLookupResult.Unavailable
            }
            if (serial != ticket || snapshotEpoch != currentEpoch || !isHostActive() || !lineEnabled) {
                return@launch
            }
            when (outcome) {
                is OrbisAtlasSummaryLookupResult.Loaded -> {
                    if (!isSummaryAuthorized()) {
                        cancelOrbit()
                        lineEnabled = false
                        lastEvaluatedLineState = false
                        evalJs(formatSpectrumOrbitScript(null))
                        evalJs(formatSpectrumLineStateScript(false))
                        evalJs(formatSpectrumLineScript(nonce, null))
                    } else {
                        evalJs(formatSpectrumLineScript(nonce, outcome.line))
                    }
                }
                is OrbisAtlasSummaryLookupResult.AuthInvalid -> {
                    cancelOrbit()
                    lineEnabled = false
                    lastEvaluatedLineState = false
                    evalJs(formatSpectrumLineScript(nonce, null))
                    evalJs(formatSpectrumOrbitScript(null))
                    evalJs(formatSpectrumLineStateScript(false))
                    if (outcome.message.isNotBlank()) onNotice(outcome.message)
                }
                OrbisAtlasSummaryLookupResult.Unavailable -> {
                    evalJs(formatSpectrumLineScript(nonce, null))
                }
            }
        }
    }

    private fun requestOrbit() {
        val currentSnapshot = snapshot ?: return
        val currentEpoch = snapshotEpoch
        if (!isHostActive() || !lineEnabled || !isSummaryAuthorized()) return
        val ticket = ++orbitSerial
        val starIds = currentSnapshot.stars.map { it.id }
        orbitJob = scope.launch {
            val payload = try {
                fetchOrbit(starIds)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (orbitSerial != ticket || snapshotEpoch != currentEpoch || !isHostActive() || !lineEnabled || !isSummaryAuthorized()) {
                return@launch
            }
            if (payload != null) {
                evalJs(formatSpectrumOrbitScript(payload))
            }
        }
    }

    private fun cancelInFlight() {
        serial++
        activeJob?.cancel()
        activeJob = null
    }

    private fun cancelOrbit() {
        orbitSerial++
        orbitJob?.cancel()
        orbitJob = null
    }
}
