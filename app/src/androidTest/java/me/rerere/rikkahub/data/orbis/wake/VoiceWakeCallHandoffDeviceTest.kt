package me.rerere.rikkahub.data.orbis.wake

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.media.AudioManager
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.asr.*
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.*
import me.rerere.rikkahub.testutil.ShellComposeActivityRule
import me.rerere.tts.provider.TTSProviderSetting
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid

/** Disposable app only: real wake AudioRecord/FGS, synthetic call ASR, no model or remote client. */
@RunWith(AndroidJUnit4::class)
class VoiceWakeCallHandoffDeviceTest {
    @get:Rule val shell = ShellComposeActivityRule()

    @Test fun actualWakeRecorderYieldsToCallThenResumesAfterHangup() {
        val i = InstrumentationRegistry.getInstrumentation()
        val context = i.targetContext.applicationContext
        check(i is IsolatedGenerationLoopRunner && context.javaClass == Application::class.java)
        check(context.packageName == "org.orbis.agent.bodylab" && GlobalContext.getOrNull() == null)
        check(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val dormant = AppScope().also { it.cancel() }
        val asr = ASRProviderSetting.Volcengine(websocketUrl = "ws://127.0.0.1:1/unused")
        val tts = TTSProviderSetting.OpenAI(baseUrl = "http://127.0.0.1:1/unused", strictEndpoint = true)
        val settings = SettingsStore(context, dormant).also { it.settingsFlow.value = Settings(
            assistants = emptyList(), providers = emptyList(), mcpServers = emptyList(),
            asrProviders = listOf(asr), selectedASRProviderId = asr.id,
            ttsProviders = listOf(tts), selectedTTSProviderId = tts.id) }
        startKoin { modules(module { single<SettingsStore> { settings } }) }
        val wake = VoiceWakeSettings.get(context)
        val listener = VoiceWakeRuntime.get(context)
        val call = OrbisVoiceCallRuntime.get(context)
        val audio = context.getSystemService(AudioManager::class.java)
        val id = "synthetic-handoff-${UUID.randomUUID()}"
        val began = AtomicBoolean(false)
        val ended = AtomicBoolean(false)
        check(wake.state.value.bindings.isEmpty() && !call.callState.value.isActive)
        check(audio.activeRecordingConfigurations.isEmpty())
        try {
            wake.save(VoiceWakeConfig(listOf(VoiceWakeBinding(phrase = "今天测试紫色月光小河",
                assistantId = UUID.randomUUID().toString(), conversationId = UUID.randomUUID().toString(), windowName = "synthetic"))))
            i.runOnMainSync { VoiceWakeService.start(shell.activity) }
            await { listener.state.value.running && audio.activeRecordingConfigurations.isNotEmpty() }
            i.runOnMainSync {
                assertTrue(call.start(id, Uuid.random(), "Synthetic handoff", createAsr = { FakeAsr() },
                    enqueueMessage = { error("No utterance or model allowed") }, speak = null, stopSpeaking = {},
                    onConnected = { began.set(true) }, onEnded = { ended.set(true) }))
            }
            await { began.get() || ended.get() }
            assertTrue("Call failed: ${call.callState.value.error}", began.get())
            assertTrue(listener.state.value.running)
            assertTrue(listener.microphoneHandoff.isPaused)
            assertTrue("The wake microphone must have released before ASR start", audio.activeRecordingConfigurations.isEmpty())
            i.runOnMainSync { call.hangUp() }
            await { ended.get() && !call.callState.value.ending }
            await { audio.activeRecordingConfigurations.isNotEmpty() }
            assertFalse(listener.microphoneHandoff.isPaused)
            assertTrue(listener.state.value.running)
        } finally {
            i.runOnMainSync {
                if (call.callState.value.callId == id && call.callState.value.isActive) call.hangUp()
                VoiceWakeService.stop(context)
            }
            await { !listener.state.value.running && !call.callState.value.ending && audio.activeRecordingConfigurations.isEmpty() }
            wake.save(VoiceWakeConfig())
            stopKoin(); dormant.cancel()
        }
    }

    private class FakeAsr : ASRController {
        override val state = MutableStateFlow(ASRState())
        override fun start(onTranscriptChange: (String) -> Unit) { state.value = ASRState(status = ASRStatus.Listening) }
        override fun pauseCapture() {}
        override fun stop() { state.value = ASRState() }
        override fun dispose() { stop() }
    }
    private fun await(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!condition()) { check(System.currentTimeMillis() < end) { "Audio handoff timed out" }; Thread.sleep(30) }
    }
}
