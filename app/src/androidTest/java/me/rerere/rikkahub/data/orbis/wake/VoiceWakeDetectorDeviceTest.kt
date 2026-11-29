package me.rerere.rikkahub.data.orbis.wake

import android.app.Application
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** Official non-private audio fixtures only; never opens microphone or makes a network call. */
@RunWith(AndroidJUnit4::class)
class VoiceWakeDetectorDeviceTest {
    private fun fixture(block: (android.content.Context) -> Unit) {
        val i=InstrumentationRegistry.getInstrumentation()
        check(i is IsolatedGenerationLoopRunner && i.targetContext.applicationContext.javaClass==Application::class.java)
        check(i.targetContext.packageName=="org.orbis.agent.bodylab")
        val root=File(i.targetContext.cacheDir,"wake-native-${UUID.randomUUID()}").also {check(it.mkdir())}
        val context=object: ContextWrapper(i.targetContext) { override fun getNoBackupFilesDir()=root }
        try { block(context) } finally { check(root.deleteRecursively()) }
    }
    private fun bindings(vararg words:String):List<VoiceWakeBinding> {
        val owner=UUID.randomUUID().toString();val window=UUID.randomUUID().toString()
        return words.map {VoiceWakeBinding(phrase=it,assistantId=owner,conversationId=window,windowName="synthetic")}
    }
    @Test fun customChineseNamesLoadNativeModelAndSilenceNeverWakes()=fixture { context ->
        VoiceWakeDetector(context,bindings("阿止在吗","阿止","沈止戈")).use { detector ->
            repeat(30) { assertNull(detector.accept(ShortArray(1600),1600)) }
            detector.reset()
            repeat(10) { assertNull(detector.accept(ShortArray(1600),1600)) }
        }
    }
    @Test fun differentSensitivityLevelsReachTheNativeDetectorWithoutChangingBindings()=fixture { context ->
        val words = bindings("阿止", "老公", "沈止戈").mapIndexed { index, value -> value.copy(sensitivity = listOf(5, 3, 1)[index]) }
        VoiceWakeDetector(context, words).use { detector ->
            val lines = File(context.noBackupFilesDir, "voice-wake-model-v1/active-keywords.txt").readLines()
            val expected = listOf(":2.5 #0.12", ":1.5 #0.25", ":1.0 #0.5")
            words.forEachIndexed { index, word ->
                val matches = lines.filter { it.endsWith("@${word.id}") }
                assertTrue(matches.isNotEmpty()); assertTrue(matches.all { expected[index] in it })
            }
            repeat(40) { assertNull(detector.accept(ShortArray(1600), 1600)) }
        }
    }
    @Test fun officialChineseSpeechMatchesConfiguredWordsWithRealNativeInference()=fixture { context ->
        val words=bindings("文森特卡索","法国","周望军")
        val detected=mutableSetOf<String>()
        VoiceWakeDetector(context,words).use { detector ->
            for(index in 0..6) {
                val bytes=InstrumentationRegistry.getInstrumentation().context.assets.open("voice-wake-test/zh_$index.wav").use {it.readBytes()}
                val header=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                check(String(bytes,0,4)=="RIFF" && String(bytes,8,4)=="WAVE")
                var at=12;var pcm:ByteArray?=null
                while(at+8<=bytes.size) {
                    val length=header.getInt(at+4);val tag=String(bytes,at,4)
                    if(tag=="fmt ") {check(header.getShort(at+8).toInt()==1);check(header.getShort(at+10).toInt()==1);check(header.getInt(at+12)==16000)}
                    if(tag=="data") {pcm=bytes.copyOfRange(at+8,at+8+length);break}
                    at+=8+length+(length%2)
                }
                val data=checkNotNull(pcm);val audio=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val samples=ShortArray(audio.remaining());audio.get(samples)
                for(offset in samples.indices step 1600) {
                    val frame=samples.copyOfRange(offset,minOf(offset+1600,samples.size))
                    detector.accept(frame,frame.size)?.let(detected::add)
                }
                repeat(10) {detector.accept(ShortArray(1600),1600)?.let(detected::add)}
                detector.reset()
            }
        }
        assertEquals(words.map {it.id}.toSet(),detected)
    }
}
