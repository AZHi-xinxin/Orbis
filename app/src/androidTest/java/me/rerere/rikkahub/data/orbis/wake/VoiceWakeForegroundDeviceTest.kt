package me.rerere.rikkahub.data.orbis.wake

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.media.AudioManager
import androidx.core.content.ContextCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.asr.ASRProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.VoiceWakeRuntime
import me.rerere.rikkahub.service.VoiceWakeService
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

/** A few seconds of local microphone capture in the newly installed disposable bodylab only.
 * No ChatService/client/model credentials are bound, so a false keyword cannot reach the network. */
@RunWith(AndroidJUnit4::class)
class VoiceWakeForegroundDeviceTest {
    @get:Rule val shell=ShellComposeActivityRule()
    @Test fun microphoneSurvivesActivityBackgroundAndNotificationStopReleasesIt() {
        val i=InstrumentationRegistry.getInstrumentation();val context=i.targetContext.applicationContext
        check(i is IsolatedGenerationLoopRunner && context.javaClass==Application::class.java)
        check(context.packageName=="org.orbis.agent.bodylab" && GlobalContext.getOrNull()==null)
        check(ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)
        val dormant=AppScope().also {it.cancel()}
        val asr=ASRProviderSetting.OpenAIRealtime(websocketUrl="ws://127.0.0.1:1/unused")
        val peer=SilentSpeechPeer()
        val tts=TTSProviderSetting.OpenAI(baseUrl="http://127.0.0.1:${peer.server.localPort}/v1",strictEndpoint=true)
        val settings=SettingsStore(context,dormant).also {it.settingsFlow.value=Settings(
            assistants=emptyList(),providers=emptyList(),mcpServers=emptyList(),asrProviders=listOf(asr),selectedASRProviderId=asr.id,
            ttsProviders=listOf(tts),selectedTTSProviderId=tts.id)}
        val manager=me.rerere.tts.provider.TTSManager(context)
        startKoin {modules(module {single<SettingsStore>{settings};single {manager}})}
        val runtime=VoiceWakeRuntime.get(context)
        val wake=VoiceWakeSettings.get(context)
        check(wake.state.value.bindings.isEmpty())
        val audio=context.getSystemService(AudioManager::class.java)
        check(audio.activeRecordingConfigurations.isEmpty())
        try {
            wake.save(VoiceWakeConfig(listOf(VoiceWakeBinding(phrase="今天测试紫色月光小河",assistantId=UUID.randomUUID().toString(),conversationId=UUID.randomUUID().toString(),windowName="synthetic-no-chat"))))
            i.runOnMainSync {VoiceWakeService.start(shell.activity)}
            await {runtime.state.value.running && audio.activeRecordingConfigurations.isNotEmpty()}
            i.runOnMainSync {shell.activity.finish()}
            Thread.sleep(1800)
            assertTrue(runtime.state.value.toString(),runtime.state.value.running)
            assertTrue(audio.activeRecordingConfigurations.isNotEmpty())
            // No activity collector exists now. The real tool must await actual audio completion.
            runBlocking {
                val record=me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRecord(
                    id=UUID.randomUUID().toString(),assistantId=UUID.randomUUID().toString(),
                    conversationId=UUID.randomUUID().toString(),startedAtMs=System.currentTimeMillis(),wakePhrase="测试")
                runtime.claim(record)
                val tool=me.rerere.rikkahub.data.ai.tools.local.buildTextToSpeechTool(
                    me.rerere.rikkahub.data.event.AppEventBus(),manager,settings) {
                    runtime.speak(record.id,record.assistantId,record.conversationId,it)
                }
                val call=async(Dispatchers.Default) {tool.execute(buildJsonObject {put("text","Synthetic silent playback")})}
                withTimeout(8000) {while(!peer.received.get())delay(20)}
                assertFalse("Speech receipt must await synthesis and playback",call.isCompleted)
                val began=System.nanoTime();peer.allowResponse.countDown()
                val receipt=withTimeout(10000) {call.await()}.toString()
                assertTrue(receipt.contains("playback_completed"))
                assertTrue("Returned before the 1 second silent audio finished",System.nanoTime()-began>700_000_000)
                assertEquals(1,runtime.spokenCount)
                runtime.release(record.id)
                assertTrue(runCatching {tool.execute(buildJsonObject {put("text","Stale reply")})}.isFailure)
            }
            peer.checkResult()
            val manager=context.getSystemService(NotificationManager::class.java)
            val notification=manager.activeNotifications.single {it.id==2880}.notification
            val stop=notification.actions.single {it.title.toString()=="关闭"}.actionIntent
            i.runOnMainSync {stop.send()}
            await {!runtime.state.value.running && audio.activeRecordingConfigurations.isEmpty()}
            Thread.sleep(300)
            assertFalse(runtime.state.value.running)
            assertNull(runtime.state.value.error)
        } finally {
            i.runOnMainSync {VoiceWakeService.stop(context)}
            await {!runtime.state.value.running}
            wake.save(VoiceWakeConfig())
            stopKoin();dormant.cancel();peer.close()
        }
    }
    private class SilentSpeechPeer : java.io.Closeable {
        val server=java.net.ServerSocket(0,1,java.net.InetAddress.getByName("127.0.0.1"))
        val received=java.util.concurrent.atomic.AtomicBoolean(false)
        val allowResponse=java.util.concurrent.CountDownLatch(1)
        @Volatile private var failure:Throwable?=null
        private val worker=kotlin.concurrent.thread(name="local-silent-tts") {
            try {server.accept().use {socket ->
                socket.soTimeout=12000
                val input=socket.getInputStream().bufferedReader(Charsets.UTF_8)
                check(input.readLine()=="POST /v1/audio/speech HTTP/1.1")
                var length=0
                while(true) {val line=checkNotNull(input.readLine());if(line.isEmpty())break
                    if(line.startsWith("Content-Length:",true))length=line.substringAfter(':').trim().toInt()}
                val body=CharArray(length);var read=0
                while(read<length) {val count=input.read(body,read,length-read);check(count>0);read+=count}
                check(String(body).contains("Synthetic silent playback"))
                received.set(true);check(allowResponse.await(8,java.util.concurrent.TimeUnit.SECONDS))
                val size=16000*2
                val wav=java.nio.ByteBuffer.allocate(44+size).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
                    put("RIFF".toByteArray());putInt(36+size);put("WAVEfmt ".toByteArray());putInt(16)
                    putShort(1);putShort(1);putInt(16000);putInt(32000);putShort(2);putShort(16)
                    put("data".toByteArray());putInt(size)
                }.array()
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: ${wav.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(wav);flush()
                }
            }}catch(e:Throwable){failure=e}
        }
        fun checkResult(){worker.join(2000);check(!worker.isAlive);failure?.let {throw AssertionError(it)}}
        override fun close(){allowResponse.countDown();server.close();worker.join(2000)}
    }
    private fun await(test:()->Boolean) {
        val end=System.currentTimeMillis()+12000
        while(!test()) {check(System.currentTimeMillis()<end) {"Foreground wake condition timed out"};Thread.sleep(50)}
    }
}
