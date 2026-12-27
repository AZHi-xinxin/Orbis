package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException

internal enum class VoiceCallAudioMode { NORMAL, COMMUNICATION, OTHER }
enum class VoiceCallAudioDeviceKind { EXTERNAL, SPEAKER, OTHER }
enum class VoiceCallAudioDeviceRole { BLUETOOTH, WIRED, USB, SPEAKER, EARPIECE, OTHER }

data class VoiceCallAudioDevice(
    val id: Int,
    val kind: VoiceCallAudioDeviceKind,
    val role: VoiceCallAudioDeviceRole = when (kind) {
        VoiceCallAudioDeviceKind.SPEAKER -> VoiceCallAudioDeviceRole.SPEAKER
        VoiceCallAudioDeviceKind.EXTERNAL -> VoiceCallAudioDeviceRole.OTHER
        VoiceCallAudioDeviceKind.OTHER -> VoiceCallAudioDeviceRole.EARPIECE
    },
    val name: String = "",
)

data class VoiceCallAudioRouteSnapshot(
    val activeOutput: VoiceCallAudioDevice? = null,
    val availableOutputs: List<VoiceCallAudioDevice> = emptyList(),
    val manualSelection: Boolean = false,
    val selectedDeviceId: Int? = null,
    val confirmed: Boolean = false,
    val modernRouting: Boolean = true,
    val legacySpeakerOn: Boolean? = null,
    val legacyHeadsetConnected: Boolean = false,
    val legacyUnconfirmedBluetooth: Boolean = false,
)

/** No volume-index/gain API belongs here. Only the human's volume keys change volume. */
internal interface VoiceCallAudioBackend {
    val modernRouting: Boolean
    var mode: VoiceCallAudioMode
    val currentDevice: VoiceCallAudioDevice?
    val availableDevices: List<VoiceCallAudioDevice>
    fun selectDevice(id: Int): Boolean
    fun clearDevice()
    val legacyHeadsetConnected: Boolean
    /** A connected Bluetooth media device without an active communication route. */
    val legacyUnconfirmedBluetooth: Boolean
    var speakerphoneOn: Boolean
}

internal fun preferredVoiceCallDevice(
    available: List<VoiceCallAudioDevice>, current: VoiceCallAudioDevice?,
): VoiceCallAudioDevice? = available.firstOrNull {
    it.id == current?.id && it.kind == VoiceCallAudioDeviceKind.EXTERNAL
} ?: available.firstOrNull { it.kind == VoiceCallAudioDeviceKind.EXTERNAL }
    ?: available.firstOrNull { it.kind == VoiceCallAudioDeviceKind.SPEAKER }

/**
 * A main-thread call-scoped lease. getCommunicationDevice is the effective system route,
 * NOT this app's previous selection: do not restore it with a new, persistent app request.
 * Clearing our request hands routing back to Android (and any other route owner).
 */
internal class VoiceCallAudioRouting(private val backend: VoiceCallAudioBackend) {
    private var started = false
    private var closed = false
    private var ownsMode = false
    private var ownsDevice = false
    private var previousSpeaker: Boolean? = null
    private var lastSpeaker: Boolean? = null
    private var requestedDevice: VoiceCallAudioDevice? = null
    private var lastConfirmedExternal = false
    private var lastConfirmedDevice: VoiceCallAudioDevice? = null
    private var requestedLegacySpeaker: Boolean? = null
    private var manualDeviceId: Int? = null
    private var legacyManualSpeaker: Boolean? = null
    private var closeFailures: List<String> = emptyList()

    private fun peekDesiredModernDevice(
        available: List<VoiceCallAudioDevice>,
        current: VoiceCallAudioDevice?,
    ): VoiceCallAudioDevice? {
        val manual = manualDeviceId
        if (manual != null) {
            available.firstOrNull { it.id == manual }?.let { return it }
        }
        return preferredVoiceCallDevice(available, current)
    }

    fun canSelectManualDevice(deviceId: Int): Boolean = runCatching {
        started && !closed && backend.modernRouting && backend.mode != VoiceCallAudioMode.OTHER &&
            backend.availableDevices.any { it.id == deviceId }
    }.getOrDefault(false)

    fun selectManualDevice(deviceId: Int): Boolean {
        if (!canSelectManualDevice(deviceId)) return false
        val previousManual = manualDeviceId
        val previousRequested = requestedDevice
        manualDeviceId = deviceId
        val ok = resume(allowSpeakerFallback = true)
        if (!ok) {
            manualDeviceId = previousManual
            requestedDevice = previousRequested
        }
        return ok
    }

    fun selectLegacySpeaker(speaker: Boolean): Boolean {
        if (!started || closed || backend.modernRouting || backend.mode == VoiceCallAudioMode.OTHER) return false
        if (!speaker && !backend.legacyHeadsetConnected && backend.legacyUnconfirmedBluetooth) return false
        val previousManual = legacyManualSpeaker
        val previousRequested = requestedLegacySpeaker
        legacyManualSpeaker = speaker
        val ok = resume(allowSpeakerFallback = true)
        if (!ok) {
            legacyManualSpeaker = previousManual
            requestedLegacySpeaker = previousRequested
        }
        return ok
    }

    fun restoreAutoRoute(): Boolean {
        if (!started || closed || backend.mode == VoiceCallAudioMode.OTHER) return false
        val previousManual = manualDeviceId
        val previousLegacy = legacyManualSpeaker
        val previousRequested = requestedDevice
        val previousLegacyRequested = requestedLegacySpeaker
        manualDeviceId = null
        legacyManualSpeaker = null
        val ok = resume(allowSpeakerFallback = true)
        if (!ok) {
            manualDeviceId = previousManual
            legacyManualSpeaker = previousLegacy
            requestedDevice = previousRequested
            requestedLegacySpeaker = previousLegacyRequested
        }
        return ok
    }

    fun snapshot(): VoiceCallAudioRouteSnapshot = runCatching {
        val modern = backend.modernRouting
        val available = if (modern) backend.availableDevices else emptyList()
        val active = if (modern) backend.currentDevice else null
        VoiceCallAudioRouteSnapshot(
            activeOutput = active,
            availableOutputs = available,
            manualSelection = manualDeviceId != null || legacyManualSpeaker != null,
            selectedDeviceId = manualDeviceId,
            confirmed = isConfirmed(),
            modernRouting = modern,
            legacySpeakerOn = if (!modern && started && !closed) backend.speakerphoneOn else null,
            legacyHeadsetConnected = !modern && backend.legacyHeadsetConnected,
            legacyUnconfirmedBluetooth = !modern && backend.legacyUnconfirmedBluetooth,
        )
    }.getOrDefault(VoiceCallAudioRouteSnapshot())

    fun start(): Boolean {
        if (started || closed || backend.mode != VoiceCallAudioMode.NORMAL) return false
        started = true
        previousSpeaker = if (backend.modernRouting) null else backend.speakerphoneOn
        return resume()
    }

    fun resume(allowSpeakerFallback: Boolean = true): Boolean {
        if (!started || closed) return false
        return runCatching {
            if (backend.mode == VoiceCallAudioMode.NORMAL) {
                ownsMode = true
                backend.mode = VoiceCallAudioMode.COMMUNICATION
            }
            // setMode can be silently refused by Android; assignment is not confirmation.
            backend.mode == VoiceCallAudioMode.COMMUNICATION && refresh(allowSpeakerFallback)
        }.getOrDefault(false)
    }

    fun refresh(allowSpeakerFallback: Boolean = true): Boolean {
        if (!started || closed || backend.mode != VoiceCallAudioMode.COMMUNICATION) return false
        return runCatching {
            if (backend.modernRouting) {
                val available = backend.availableDevices
                val manual = manualDeviceId
                val manualTarget = manual?.let { id -> available.firstOrNull { it.id == id } }
                if (manual != null && manualTarget == null) {
                    // Manually chosen external device disconnected: clear stale pin, then
                    // enforce allowSpeakerFallback so unplugging never blasts private audio.
                    manualDeviceId = null
                }
                val desired = manualTarget ?: preferredVoiceCallDevice(available, backend.currentDevice)
                    ?: return false
                if (!allowSpeakerFallback && desired.kind == VoiceCallAudioDeviceKind.SPEAKER &&
                    (lastConfirmedExternal || requestedDevice?.kind == VoiceCallAudioDeviceKind.EXTERNAL)) return false
                requestedDevice = desired
                if (backend.currentDevice?.id == desired.id) return true
                // Acceptance is not proof of a completed Bluetooth handshake. Duplex capture
                // continues to use the runtime's separate, actual-route check.
                backend.selectDevice(desired.id).also { accepted -> if (accepted) ownsDevice = true }
            } else {
                // API 26–30: do not force speaker over a wired or Bluetooth route. Do not
                // invent an SCO connection from device presence or mutate global SCO state.
                val headset = backend.legacyHeadsetConnected
                val manualLegacy = legacyManualSpeaker
                // A2DP presence is not SCO. Do not silently substitute earpiece or speaker.
                if (manualLegacy == null && !headset && backend.legacyUnconfirmedBluetooth) return false
                if (manualLegacy == false && !headset && backend.legacyUnconfirmedBluetooth) return false
                val speaker = manualLegacy ?: !headset
                if (speaker && !allowSpeakerFallback && lastConfirmedExternal && manualLegacy != true) return false
                requestedLegacySpeaker = speaker
                if (backend.speakerphoneOn != speaker) {
                    lastSpeaker = speaker
                    backend.speakerphoneOn = speaker
                }
                backend.speakerphoneOn == speaker
            }
        }.getOrDefault(false)
    }

    /** Only actual communication-device readback, never setCommunicationDevice's acceptance. */
    fun isConfirmed(): Boolean = runCatching {
        if (!started || closed || backend.mode != VoiceCallAudioMode.COMMUNICATION) return false
        if (backend.modernRouting) {
            val requested = requestedDevice ?: return false
            val actual = backend.currentDevice
            val ready = actual?.id == requested.id && backend.availableDevices.any { it.id == requested.id }
            if (ready) {
                lastConfirmedExternal = requested.kind == VoiceCallAudioDeviceKind.EXTERNAL
                lastConfirmedDevice = requested
            }
            ready
        } else {
            val speaker = requestedLegacySpeaker ?: return false
            val ready = backend.speakerphoneOn == speaker && when {
                legacyManualSpeaker == true -> true
                legacyManualSpeaker == false -> !backend.legacyUnconfirmedBluetooth || backend.legacyHeadsetConnected
                speaker -> !backend.legacyHeadsetConnected && !backend.legacyUnconfirmedBluetooth
                else -> backend.legacyHeadsetConnected
            }
            if (ready) lastConfirmedExternal = !speaker && backend.legacyHeadsetConnected
            ready
        }
    }.getOrDefault(false)

    fun isPreferredAndConfirmed(): Boolean = isConfirmed() && (!backend.modernRouting ||
        peekDesiredModernDevice(backend.availableDevices, backend.currentDevice)?.id == requestedDevice?.id)

    /**
     * Any already-confirmed modern communication route (speaker, earpiece, Bluetooth, wired/USB)
     * can survive Android 15/16's periodic idle communication-mode release without cancelling
     * in-flight TTS synthesis or ASR turn handoffs, provided the exact same device is still
     * available and remains the desired route (never covering headset unplug, new-device takeover,
     * or another phone call taking AudioMode.OTHER).
     * Re-checked during confirmation so a real device change still pauses playback promptly.
     */
    fun mayPreserveConfirmedIdleOutput(): Boolean = runCatching {
        if (!started || closed || !ownsMode || !backend.modernRouting ||
            backend.mode == VoiceCallAudioMode.OTHER) return false
        val confirmed = lastConfirmedDevice ?: return false
        val available = backend.availableDevices
        requestedDevice == confirmed &&
            available.any { it.id == confirmed.id } &&
            peekDesiredModernDevice(available, backend.currentDevice) == confirmed
    }.getOrDefault(false)

    /**
     * True when Android transiently released either idle communication mode (`NORMAL`, e.g.
     * Android 15/16's 6s idle timeout) OR an idle communication device route (e.g. Bluetooth HFP
     * SCO sleep via `onBluetoothHfpAudioDisconnected` while mode remains `COMMUNICATION`) even
     * though the exact same confirmed device is still connected in `availableDevices` and remains
     * the desired route.
     */
    fun isConfirmedIdleModeRelease(): Boolean = runCatching {
        mayPreserveConfirmedIdleOutput() &&
            (backend.mode == VoiceCallAudioMode.NORMAL || backend.currentDevice?.id != lastConfirmedDevice?.id)
    }.getOrDefault(false)

    /** A muted, already-confirmed built-in speaker can survive Android's idle mode release.
     * This does not permit switching from headphones to speaker or accepting a new route.
     * Used again during confirmation so a real device change still stops playback promptly.
     */
    fun mayPreserveMutedSpeakerOutput(microphoneMuted: Boolean): Boolean = runCatching {
        microphoneMuted && mayPreserveConfirmedIdleOutput() &&
            lastConfirmedDevice?.kind == VoiceCallAudioDeviceKind.SPEAKER
    }.getOrDefault(false)

    fun isMutedSpeakerIdleRelease(microphoneMuted: Boolean): Boolean = runCatching {
        mayPreserveMutedSpeakerOutput(microphoneMuted) && backend.mode == VoiceCallAudioMode.NORMAL
    }.getOrDefault(false)

    fun suspendRouting() {
        if (!started || closed) return
        releaseDevice()
    }

    private fun releaseDevice(): List<String> {
        val cleanup = VoiceCallCleanup()
        if (ownsDevice) {
            // clearCommunicationDevice cancels this process's selection, not another app's.
            if (cleanup.attempt("AUDIO_DEVICE_RELEASE") { backend.clearDevice() }) ownsDevice = false
        }
        val last = lastSpeaker
        val previous = previousSpeaker
        if (last != null && previous != null) {
            cleanup.attempt("AUDIO_SPEAKER_RESTORE") {
                if (backend.mode == VoiceCallAudioMode.COMMUNICATION && backend.speakerphoneOn == last) {
                    backend.speakerphoneOn = previous
                    check(backend.speakerphoneOn == previous)
                }
            }
            lastSpeaker = null
        }
        return cleanup.failures
    }

    fun close(): List<String> {
        if (closed) return closeFailures
        // Fence synchronous platform callbacks before any release can trigger them. An old
        // lease never retries later and cannot reset the mode of a subsequent Orbis call.
        closed = true
        manualDeviceId = null
        legacyManualSpeaker = null
        val cleanup = VoiceCallCleanup()
        cleanup.include(releaseDevice())
        if (ownsMode) cleanup.attempt("AUDIO_MODE_RELEASE") {
            // Only withdraw our communication-mode request. OTHER is never overwritten.
            if (backend.mode == VoiceCallAudioMode.COMMUNICATION) {
                backend.mode = VoiceCallAudioMode.NORMAL
                // The global effective mode can also belong to another app. Record a
                // non-confirmation, not proof of failure; do not keep forcing NORMAL.
                if (backend.mode == VoiceCallAudioMode.COMMUNICATION) {
                    cleanup.include(listOf("AUDIO_MODE_RELEASE_UNCONFIRMED"))
                }
            }
        }
        closeFailures = cleanup.failures
        return closeFailures
    }
}

/** Wake on both real route changes and device-list changes; timeout/cancellation never means ready. */
internal class VoiceCallRouteConfirmation(private val timeoutMillis: Long = 3_000L) {
    private val changes = MutableStateFlow(0L)
    fun changed() { changes.value++ }
    suspend fun awaitReady(isConfirmed: () -> Boolean, mayContinue: () -> Boolean = { true }): Boolean = withTimeoutOrNull(timeoutMillis) {
        changes.first { !checked(mayContinue) || checked(isConfirmed) }
        checked(mayContinue) && checked(isConfirmed)
    } ?: false

    private fun checked(predicate: () -> Boolean): Boolean = try {
        predicate()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}

/** A call must not be swallowed by the optional chat-volume-key scrolling feature. */
internal fun dispatchChatVolumeKey(
    callActive: Boolean, down: Boolean, volumeUp: Boolean?, chatHandler: (Boolean) -> Boolean,
): Boolean = !callActive && down && volumeUp != null && chatHandler(volumeUp)
