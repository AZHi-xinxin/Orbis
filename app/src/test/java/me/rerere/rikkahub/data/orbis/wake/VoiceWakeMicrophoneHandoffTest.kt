package me.rerere.rikkahub.data.orbis.wake

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VoiceWakeMicrophoneHandoffTest {
    @Test fun `call waits for actual release and wake cannot reopen while call owns audio`() = runTest {
        val handoff = VoiceWakeMicrophoneHandoff()
        val capture = handoff.acquireCapture()!!
        handoff.pauseForCall("call")
        val ready = async { handoff.awaitCaptureReleased(); true }
        runCurrent()
        assertFalse(ready.isCompleted)
        assertNull(handoff.acquireCapture())
        handoff.releaseCapture(capture)
        assertTrue(ready.await())
        assertNull(handoff.acquireCapture())
        handoff.resumeAfterCall("call")
        assertNotNull(handoff.acquireCapture())
    }

    @Test fun `call arriving before recorder construction prevents capture`() = runTest {
        val handoff = VoiceWakeMicrophoneHandoff()
        handoff.pauseForCall("call")
        handoff.awaitCaptureReleased()
        assertNull(handoff.acquireCapture())
        handoff.resumeAfterCall("call")
        assertNotNull(handoff.acquireCapture())
    }

    @Test fun `late stop from old recorder cannot release a newer capture`() = runTest {
        val handoff = VoiceWakeMicrophoneHandoff()
        val old = handoff.acquireCapture()!!
        handoff.releaseCapture(old)
        val newer = handoff.acquireCapture()!!
        handoff.pauseForCall("call")
        handoff.releaseCapture(old)
        val ready = async { handoff.awaitCaptureReleased() }
        runCurrent()
        assertFalse(ready.isCompleted)
        handoff.releaseCapture(newer)
        ready.await()
    }

    @Test fun `old call cleanup cannot restart wake during a newer call`() {
        val handoff = VoiceWakeMicrophoneHandoff()
        handoff.pauseForCall("old")
        handoff.pauseForCall("new")
        handoff.resumeAfterCall("old")
        assertTrue(handoff.isPaused)
        assertNull(handoff.acquireCapture())
        handoff.resumeAfterCall("new")
        assertFalse(handoff.isPaused)
        assertNotNull(handoff.acquireCapture())
    }

    @Test fun `handoff timeout does not pretend microphone released`() = runTest {
        val handoff = VoiceWakeMicrophoneHandoff()
        val capture = handoff.acquireCapture()!!
        handoff.pauseForCall("call")
        assertNull(withTimeoutOrNull(3000) { handoff.awaitCaptureReleased(); true })
        handoff.resumeAfterCall("call")
        assertNull(handoff.acquireCapture())
        handoff.releaseCapture(capture)
        assertNotNull(handoff.acquireCapture())
    }
}
