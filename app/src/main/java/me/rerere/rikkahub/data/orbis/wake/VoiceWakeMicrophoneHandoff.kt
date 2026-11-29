package me.rerere.rikkahub.data.orbis.wake

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** Coordinates this app's wake recorder with a call; it does not override other recorders. */
internal class VoiceWakeMicrophoneHandoff {
    private val lock = Any()
    private var callOwner: String? = null
    private var nextLease = 0L
    private val capture = MutableStateFlow<Long?>(null)

    val isPaused: Boolean get() = synchronized(lock) { callOwner != null }

    fun pauseForCall(owner: String) = synchronized(lock) { callOwner = owner }

    fun resumeAfterCall(owner: String) = synchronized(lock) {
        if (callOwner == owner) callOwner = null
    }

    /** Acquire before constructing AudioRecord, so a simultaneous call sees startup too. */
    fun acquireCapture(): Long? = synchronized(lock) {
        if (callOwner != null || capture.value != null) null
        else (++nextLease).also { capture.value = it }
    }

    /** Called only after the owning AudioRecord has stopped and released. */
    fun releaseCapture(lease: Long) = synchronized(lock) {
        if (capture.value == lease) capture.value = null
    }

    suspend fun awaitCaptureReleased() { capture.first { it == null } }
}
