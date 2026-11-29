package me.rerere.rikkahub.ui.pages.orbis

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.model.pcm16MonoWav
import me.rerere.tts.controller.AudioPlayer
import me.rerere.tts.controller.VoiceMixer
import me.rerere.tts.controller.VoiceMixerConfig
import me.rerere.tts.model.PlaybackStatus
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class VoiceEnvelopeDeviceTest {
    @Test fun filePlaybackFollowsSilentAndLoudSegmentsAndStopsOnPauseAndEnd() = runBlocking {
        val inst=InstrumentationRegistry.getInstrumentation()
        check(inst is IsolatedGenerationLoopRunner)
        val pcm=ByteArray(16000*2*5)
        // One second silence, three seconds tone, one second silence. Emulator only.
        for(i in 16000 until 64000) {
            val n=(kotlin.math.sin(i*2*Math.PI*220/16000)*16000).toInt()
            pcm[i*2]=n.toByte(); pcm[i*2+1]=(n shr 8).toByte()
        }
        val file=File.createTempFile("envelope-fixture-", ".wav", inst.targetContext.cacheDir)
        file.writeBytes(pcm16MonoWav(pcm,16000))
        VoiceMixer.apply(VoiceMixerConfig())
        val player=withContext(Dispatchers.Main) { AudioPlayer(inst.targetContext, observeAmplitude=true) }
        val job=launch { player.playFile(file) }
        try {
            withTimeout(15000) { player.playbackState.first { it.status==PlaybackStatus.Playing && it.positionMs in 100..800 } }
            assertEquals(0f, player.audioLevel.value, .001f)
            withTimeout(10000) { player.audioLevel.first { it > .2f } }
            assertTrue(player.playbackState.value.positionMs in 900..3900)
            player.pause()
            withTimeout(3000) { player.playbackState.first { it.status==PlaybackStatus.Paused } }
            assertEquals(0f,player.audioLevel.value,0f)
            player.resume()
            withTimeout(3000) { player.audioLevel.first { it > .2f } }
            player.setOutputMuted(true)
            withTimeout(3000) { player.audioLevel.first { it==0f } }
            player.setOutputMuted(false)
            withTimeout(15000) { job.join() }
            assertEquals(PlaybackStatus.Ended,player.playbackState.value.status)
            assertEquals(0f,player.audioLevel.value,0f)
        } finally {
            job.cancelAndJoin(); withContext(Dispatchers.Main) { player.release() }; file.delete()
        }
    }
}
