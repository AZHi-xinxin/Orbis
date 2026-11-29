package me.rerere.rikkahub.data.orbis.wake

import android.app.Application
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.providers.transcribeCapturedVoice
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Actual websocket packets, local synthetic PCM only. Any microphone/system-service use fails. */
@RunWith(AndroidJUnit4::class)
class CapturedWakeAsrDeviceTest {
    @Test fun dashscopeUploadsOneCaptureAndWaitsForFinalSession()=verify("dash")
    @Test fun openaiUsesExplicitCommitInsteadOfSplittingUtteranceWithVad()=verify("openai")
    @Test fun volcengineUploadsAllPcmBeforeLastFrame()=verify("volc")
    @Test fun volcengineFinalSentenceDoesNotDiscardTheRestOfTheCapture()=verify("volc", sentenceFirst=true)
    @Test fun volcengineClosedSocketWithoutFinalResultRejectsPartialWords()=verify("volc", incomplete=true, sentenceFirst=true)
    @Test fun closedSocketWithPartialTranscriptIsNotAccepted()=verify("dash",incomplete=true)
    private fun verify(kind:String,incomplete:Boolean=false,sentenceFirst:Boolean=false)= runBlocking {
        val i=InstrumentationRegistry.getInstrumentation()
        check(i is IsolatedGenerationLoopRunner && i.targetContext.applicationContext.javaClass==Application::class.java)
        check(i.targetContext.packageName=="org.orbis.agent.bodylab")
        val context=object: ContextWrapper(i.targetContext) {
            override fun getSystemService(name:String):Any?=error("No recorder or device service is allowed: $name")
        }
        val pcm=ByteArray(16000) { if(kind=="openai") (if(it%2==0) 0xd2 else 4).toByte() else (it%23).toByte() }
        Peer(kind,incomplete,sentenceFirst).use { peer ->
            val url="ws://127.0.0.1:${peer.port}/fixture"
            val provider=when(kind) {
                "dash"->ASRProviderSetting.DashScope(websocketUrl=url)
                "openai"->ASRProviderSetting.OpenAIRealtime(websocketUrl=url,sampleRate=24000)
                else->ASRProviderSetting.Volcengine(websocketUrl=url)
            }
            val client=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
                .dns { host->check(host=="127.0.0.1");listOf(InetAddress.getByName("127.0.0.1")) }.build()
            try {
                val result=runCatching {withTimeout(8000) {transcribeCapturedVoice(context,client,provider,pcm)}}
                if(incomplete) assertTrue(result.isFailure) else assertEquals("synthetic complete utterance",result.getOrThrow())
                peer.worker.join(2000)
                peer.failure.get()?.let {throw AssertionError("Websocket fixture failed",it)}
                assertArrayEquals(if(kind=="openai") ByteArray(24000) {(if(it%2==0) 0xd2 else 4).toByte()} else pcm,peer.audio.toByteArray())
                assertTrue(peer.finished)
                if(kind=="openai") assertTrue(peer.vadDisabled)
            } finally {client.dispatcher.executorService.shutdown();client.connectionPool.evictAll()}
        }
    }
    private class Peer(val kind:String,val incomplete:Boolean,val sentenceFirst:Boolean):Closeable {
        private val server=ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))
        val port=server.localPort
        val failure=AtomicReference<Throwable?>()
        val audio=ByteArrayOutputStream()
        @Volatile var finished=false
        @Volatile var vadDisabled=false
        @Volatile private var socket:Socket?=null
        val worker=thread(name="wake-asr-loopback") {
            try {server.accept().use {s->
                socket=s;s.soTimeout=7000
                val input=DataInputStream(s.getInputStream());val output=s.getOutputStream()
                fun line():String {val bytes=ByteArrayOutputStream();while(true){val b=input.read();check(b>=0);if(b==10)break; if(b!=13)bytes.write(b)};return bytes.toString("UTF-8")}
                check(line().startsWith("GET /fixture"))
                val headers=mutableMapOf<String,String>();while(true){val l=line();if(l.isEmpty())break;headers[l.substringBefore(':').lowercase()]=l.substringAfter(':').trim()}
                val key=checkNotNull(headers["sec-websocket-key"])+"258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
                val accept=Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(key.toByteArray()))
                output.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray());output.flush()
                fun send(bytes:ByteArray,opcode:Int=1) {output.write(0x80 or opcode);if(bytes.size<126)output.write(bytes.size) else {output.write(126);output.write(bytes.size shr 8);output.write(bytes.size and 255)};output.write(bytes);output.flush()}
                var firstSentenceSent=false
                while(!finished) {
                    val first=input.readUnsignedByte();val second=input.readUnsignedByte();val opcode=first and 15
                    var length=second and 127;if(length==126)length=input.readUnsignedShort();check(length<65536 && length!=127)
                    val mask=if(second and 128!=0)ByteArray(4).also(input::readFully) else null
                    val payload=ByteArray(length).also(input::readFully);if(mask!=null)for(j in payload.indices)payload[j]=(payload[j].toInt() xor mask[j%4].toInt()).toByte()
                    if(opcode==8)break
                    if(opcode==2) {
                        val type=payload[1].toInt() ushr 4;val last=payload[1].toInt() and 2 != 0
                        if(type==2) {
                            audio.write(payload,8,payload.size-8);if(last)finished=true
                            if(sentenceFirst && !firstSentenceSent && !last) {
                                // A finalized first sentence is not the final response packet.
                                val body="""{"result":{"text":"synthetic","utterances":[{"text":"synthetic","definite":true,"start_time":0,"end_time":100}]}}""".toByteArray()
                                send(byteArrayOf(0x11,0x90.toByte(),0x10,0)+ByteBuffer.allocate(4).putInt(body.size).array()+body,2)
                                firstSentenceSent=true
                            }
                        }
                    } else {
                        val event=JSONObject(String(payload));when(event.getString("type")) {
                            "session.update" -> if(kind=="openai") vadDisabled=event.getJSONObject("session").getJSONObject("audio").getJSONObject("input").isNull("turn_detection")
                            "input_audio_buffer.append" -> audio.write(Base64.getDecoder().decode(event.getString("audio")))
                            "session.finish","input_audio_buffer.commit" -> finished=true
                        }
                    }
                }
                check(finished)
                if(kind=="volc" && incomplete) {
                    send(byteArrayOf(3,-24),8)
                } else if(kind=="volc") {
                    val body="""{"result":{"text":"synthetic complete utterance"}}""".toByteArray()
                    send(byteArrayOf(0x11,0x92.toByte(),0x10,0)+ByteBuffer.allocate(4).putInt(body.size).array()+body,2)
                } else if(incomplete) {
                    send("""{"type":"conversation.item.input_audio_transcription.delta","item_id":"one","delta":"partial result"}""".toByteArray())
                    send(byteArrayOf(3,-24),8)
                } else {
                    send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"one","transcript":"synthetic complete utterance"}""".toByteArray())
                    if(kind=="dash")send("""{"type":"session.finished"}""".toByteArray())
                }
                Thread.sleep(100)
            }} catch(t:Throwable){if(!server.isClosed)failure.set(t)}
        }
        override fun close(){server.close();socket?.close();worker.join(2000)}
    }
}
