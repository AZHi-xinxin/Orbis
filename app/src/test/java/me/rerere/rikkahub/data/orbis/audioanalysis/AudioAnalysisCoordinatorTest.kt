package me.rerere.rikkahub.data.orbis.audioanalysis

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata
import me.rerere.rikkahub.data.model.pcm16MonoWav
import me.rerere.rikkahub.data.model.withVoiceNoteTranscripts
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class AudioAnalysisCoordinatorTest {
    @get:Rule val temp = TemporaryFolder()
    private fun config(model: String = "selected-model") = AudioAnalysisConfig("assistant-a", model, "Synthetic Omni",
        AudioAnalysisEndpoint("qwen_omni", "http://127.0.0.1/unused", "qwen3.8-omni-flash", "synthetic-key", emptyList()))
    private fun wav(root: File, name: String = "sample.wav", zero: Boolean = false): File =
        File(root, "upload/$name").also { it.parentFile.mkdirs()
            it.writeBytes(pcm16MonoWav(ByteArray(1600).also { bytes -> if (!zero) bytes[20] = 1 }, 16000)) }
    private fun message(file: File) = UIMessage(role = MessageRole.USER, parts = listOf(
        UIMessagePart.Text("人类补充文字"), UIMessagePart.Audio(file.toURI().toString(),
            JsonObject(orbisVoiceNoteMetadata("用户最终编辑", "原ASR", noteId = "synthetic-note") + ("acoustic_v1" to JsonPrimitive("unchanged"))))))
    private fun metadata(message: UIMessage) = (message.parts[1] as UIMessagePart.Audio).metadata!!.getValue(AUDIO_OBSERVATION_KEY).jsonObject

    @Test fun completedResultSurvivesReopenAndConfigChangeWithoutChangingAnyOriginalText() = runBlocking {
        val root = temp.newFolder(); val tasks = temp.newFolder(); val input = message(wav(root)); var requests = 0
        val transport = AudioAnalysisTransport { _, _ -> requests++; AudioAnalysisResult("有一处停顿，原因不明。", "我、我是说……") }
        val first = AudioAnalysisCoordinator(tasks, root, transport, clock = { 1234 }).prepare(config(), "conversation-a", input)
        val second = AudioAnalysisCoordinator(tasks, root, transport).prepare(config("another-model"), "conversation-a", input)
        assertEquals(first, second); assertEquals(1, requests)
        assertEquals(input.parts[0], first.parts[0])
        val before = (input.parts[1] as UIMessagePart.Audio).metadata!!
        val after = (first.parts[1] as UIMessagePart.Audio).metadata!!
        before.forEach { (key, value) -> assertEquals(value, after[key]) }
        assertEquals("completed", metadata(first)["status"]!!.jsonPrimitive.content)
        assertEquals(audioSha256(File(java.net.URI((input.parts[1] as UIMessagePart.Audio).url)).readBytes()), metadata(first)["source_sha256"]!!.jsonPrimitive.content)
        assertFalse(tasks.walkTopDown().filter { it.isFile }.any { it.readText().contains("synthetic-key") })
    }

    private fun callMessage(file: File): UIMessage {
        val audio = UIMessagePart.Audio(file.toURI().toString(), buildJsonObject { put("orbis_audio_observation_only", true) })
        return UIMessage.user(me.rerere.rikkahub.data.orbis.voice.voiceTurnForModel("call-a", "原样保留这一句"))
            .copy(orbisVoiceCallId = "call-a", orbisVoiceCallKind = "turn").let { it.copy(parts = it.parts + audio) }
    }

    @Test fun callResultIsCompactedOnceAndReusesIdentityAcrossRestartAndChangedConfig() = runBlocking {
        val root = temp.newFolder(); val tasks = temp.newFolder(); val input = callMessage(wav(root)); var requests = 0
        val coordinator = AudioAnalysisCoordinator(tasks, root, AudioAnalysisTransport { chosen, _ ->
            assertTrue(chosen.callObservation); requests++
            AudioAnalysisResult("说话者有轻笑。" + "其余说明".repeat(30), "额外转写")
        })
        val first = coordinator.prepare(config(), "conversation-a", input)
        assertEquals("说话者有轻笑。", metadata(first)["observation"]!!.jsonPrimitive.content)
        assertEquals("", metadata(first)["transcript"]!!.jsonPrimitive.content)
        assertEquals(CALL_AUDIO_PROMPT_VERSION, metadata(first)["prompt_version"]!!.jsonPrimitive.content)
        assertEquals(input.parts.first(), first.parts.first())
        val second = AudioAnalysisCoordinator(tasks, root, AudioAnalysisTransport { _, _ -> error("must not pay again") })
            .prepare(config("changed-model"), "conversation-a", input)
        assertEquals(first, second); assertEquals(1, requests)
    }

    @Test fun callTimeoutFreezesFailureAndNextMessageCannotReceiveLateObservation() = runBlocking {
        val root = temp.newFolder(); val tasks = temp.newFolder(); val first = callMessage(wav(root)); var requests = 0
        val core = AudioAnalysisCoordinator(tasks, root, AudioAnalysisTransport { _, _ ->
            requests++; delay(1000); AudioAnalysisResult("late", "")
        }, timeoutMs = 60)
        val timed = core.prepare(config(), "c", first)
        assertEquals("unconfirmed", metadata(timed)["status"]!!.jsonPrimitive.content)
        assertFalse(metadata(timed).containsKey("observation"))
        assertEquals(timed, core.prepare(config(), "c", first)); assertEquals(1, requests)
        val second = first.copy(id = kotlin.uuid.Uuid.random())
        val ready = AudioAnalysisCoordinator(tasks, root, AudioAnalysisTransport { _, _ -> AudioAnalysisResult("第二句轻笑。", "") })
            .prepare(config(), "c", second)
        assertEquals("第二句轻笑。", metadata(ready)["observation"]!!.jsonPrimitive.content)
        assertNotEquals(metadata(timed)["task_id"], metadata(ready)["task_id"])
    }

    @Test fun queuedCallDisabledBeforeModelAdmissionMakesNoRequestAndKeepsOriginalWords() = runBlocking {
        val root = temp.newFolder(); val tasks = temp.newFolder(); val input = callMessage(wav(root)); var requests = 0
        val core = AudioAnalysisCoordinator(tasks, root, AudioAnalysisTransport { _, _ -> requests++; error("disabled") })
        val result = withContext(me.rerere.ai.provider.ModelAccessContext { error("call_audio_analysis_disabled") }) {
            core.prepare(config(), "conversation-a", input)
        }
        assertEquals(0, requests)
        assertEquals("model_not_allowed", metadata(result)["error_code"]!!.jsonPrimitive.content)
        assertEquals(input.parts.first(), result.parts.first())
        assertEquals(listOf(input.parts.first()), result.withVoiceNoteTranscripts().parts)
        assertEquals(result, core.prepare(config(), "conversation-a", input)); assertEquals(0, requests)
    }

    @Test fun disabledAssistantAndNonHumanOrNestedAudioNeverCreateARequestOrTask() = runBlocking {
        val root = temp.newFolder(); val tasks = temp.newFolder(); val input = message(wav(root)); var requests = 0
        val core = AudioAnalysisCoordinator(tasks, root, AudioAnalysisTransport { _, _ -> requests++; error("not expected") })
        assertSame(input, core.prepare(null, "conversation-a", input))
        val ai = input.copy(role = MessageRole.ASSISTANT)
        assertSame(ai, core.prepare(config(), "conversation-a", ai))
        val nested = input.copy(parts = listOf(UIMessagePart.Tool("call", "audio", "{}", input.parts)))
        assertSame(nested, core.prepare(config(), "conversation-a", nested))
        assertEquals(0, requests); assertTrue(tasks.listFiles()!!.isEmpty())
    }

    @Test fun cancellationAndPersistentStartedStateNeverAutomaticallyResubmit() = runBlocking {
        val root = temp.newFolder(); val tasks = temp.newFolder(); val input = message(wav(root))
        val entered = CompletableDeferred<Unit>(); val requests = AtomicInteger()
        val transport = AudioAnalysisTransport { _, _ -> requests.incrementAndGet(); entered.complete(Unit); awaitCancellation() }
        val pending = launch { AudioAnalysisCoordinator(tasks, root, transport).prepare(config(), "c", input) }
        withTimeout(5000) { entered.await() }; pending.cancelAndJoin()
        val retry = AudioAnalysisCoordinator(tasks, root, transport).prepare(config(), "c", input)
        assertEquals("unconfirmed", metadata(retry)["status"]!!.jsonPrimitive.content)
        assertEquals(1, requests.get())
        // Simulate abrupt process death after the durable reservation and before a final receipt.
        val file = tasks.listFiles()!!.single { it.extension == "json" }
        val record = Json.parseToJsonElement(file.readText()).jsonObject
        file.writeText(JsonObject(record + ("status" to JsonPrimitive("started"))).toString())
        val restarted = AudioAnalysisCoordinator(tasks, root, transport).prepare(config(), "c", input)
        assertEquals("previous_request_unconfirmed", metadata(restarted)["error_code"]!!.jsonPrimitive.content)
        assertEquals(1, requests.get())
    }

    @Test fun concurrentSamePartPaysOnceAndLaterReadsCommittedResult() = runBlocking {
        val root = temp.newFolder(); val tasks = temp.newFolder(); val input = message(wav(root))
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val requests = AtomicInteger()
        val transport = AudioAnalysisTransport { _, _ -> requests.incrementAndGet(); entered.complete(Unit); release.await(); AudioAnalysisResult("声音较轻。", "你好") }
        val first = async { AudioAnalysisCoordinator(tasks, root, transport).prepare(config(), "c", input) }
        withTimeout(5000) { entered.await() }
        val duplicate = AudioAnalysisCoordinator(tasks, root, transport).prepare(config(), "c", input)
        assertEquals("unconfirmed", metadata(duplicate)["status"]!!.jsonPrimitive.content)
        release.complete(Unit)
        val completed = first.await()
        assertEquals(completed, AudioAnalysisCoordinator(tasks, root, transport).prepare(config(), "c", input))
        assertEquals(1, requests.get())
    }

    @Test fun timeoutAndRemoteUrlsFailHonestlyWithoutPaidRetry() = runBlocking {
        val root = temp.newFolder(); val tasks = temp.newFolder(); val input = message(wav(root)); var requests = 0
        val transport = AudioAnalysisTransport { _, _ -> requests++; delay(10_000); error("must time out") }
        val core = AudioAnalysisCoordinator(tasks, root, transport, timeoutMs = 500)
        val timed = core.prepare(config(), "c", input)
        assertEquals("unconfirmed", metadata(timed)["status"]!!.jsonPrimitive.content)
        core.prepare(config(), "c", input); assertEquals(1, requests)
        val remote = input.copy(id = kotlin.uuid.Uuid.random(), parts = listOf(input.parts[0], UIMessagePart.Audio("https://not-contacted.example/private.wav")))
        val failed = core.prepare(config(), "c", remote)
        assertEquals("audio_not_managed", metadata(failed)["error_code"]!!.jsonPrimitive.content)
        assertEquals(1, requests)
    }

    @Test fun onlyVerifiedAllZeroPcmSkipsTheModelAndChangedSourceIsNotReused() = runBlocking {
        val root = temp.newFolder(); val tasks = temp.newFolder(); val original = wav(root, zero = true); val input = message(original)
        var requests = 0
        val core = AudioAnalysisCoordinator(tasks, root, AudioAnalysisTransport { _, _ -> requests++; AudioAnalysisResult("", "") })
        val result = core.prepare(config(), "c", input)
        assertEquals("pcm_zero_test", metadata(result)["origin"]!!.jsonPrimitive.content); assertEquals(0, requests)
        assertTrue(isAllZeroPcm16Wav(original.readBytes()))
        assertFalse(isAllZeroPcm16Wav(wav(root, "near-zero.wav").readBytes()))
        assertFalse(isAllZeroPcm16Wav(original.readBytes().dropLast(1).toByteArray()))
        assertFalse(isAllZeroPcm16Wav(original.readBytes().also { it[20] = 3 })) // IEEE float is not PCM16.
        val changed = input.copy(parts = listOf(input.parts[0], UIMessagePart.Audio(wav(root, "replacement.wav").toURI().toString())))
        assertEquals("source_changed", metadata(core.prepare(config(), "c", changed))["error_code"]!!.jsonPrimitive.content)
        original.writeBytes(wav(root, "different-content.wav").readBytes())
        assertEquals("source_changed", metadata(core.prepare(config(), "c", input))["error_code"]!!.jsonPrimitive.content)
        assertEquals(0, requests)
    }

    @Test fun videoAudioAnalysisReusesDurableLedgerWithoutDoubleBillingAndIsolatesFromVoiceSlot() = runBlocking {
        val root = temp.newFolder(); val tasks = temp.newFolder()
        val videoWav = File(root, "orbis-audio-analysis-input/video_clip.wav").also {
            it.parentFile.mkdirs()
            it.writeBytes(pcm16MonoWav(ByteArray(3200).also { b -> b[12] = 7 }, 16000))
        }
        val silentWav = File(root, "orbis-audio-analysis-input/video_silent.wav").also {
            it.writeBytes(pcm16MonoWav(ByteArray(3200), 16000))
        }
        var requests = 0
        val coordinator = AudioAnalysisCoordinator(tasks, root, AudioAnalysisTransport { _, audio ->
            assertEquals("wav", audio.format)
            requests++
            AudioAnalysisResult("视频原声里有清晰轻笑和背景风声。", "你看这个窗外。")
        })
        assertNull(coordinator.analyzeManagedVideoAudio(null, "conv-1", "msg-1", 0, videoWav))
        assertEquals(0, requests)

        val first = coordinator.analyzeManagedVideoAudio(config(), "conv-1", "msg-1", 0, videoWav, truncatedByDurationCap = true)!!
        assertEquals("completed", first.status)
        assertEquals("视频原声里有清晰轻笑和背景风声。", first.observation)
        assertEquals("你看这个窗外。", first.transcript)
        assertTrue(first.truncatedByDurationCap)
        assertEquals(1, requests)

        // Retry / continuation with a different config MUST reuse durable ledger without billing again.
        val second = AudioAnalysisCoordinator(tasks, root, AudioAnalysisTransport { _, _ -> error("must not double-bill") })
            .analyzeManagedVideoAudio(config("other-model"), "conv-1", "msg-1", 0, videoWav, truncatedByDurationCap = true)!!
        assertEquals(first, second)
        assertEquals(1, requests)

        // All-zero PCM WAV short-circuits locally without calling upstream model.
        val silent = AudioAnalysisCoordinator(tasks, root, AudioAnalysisTransport { _, _ -> error("must skip zero PCM") })
            .analyzeManagedVideoAudio(config(), "conv-1", "msg-2", 0, silentWav)!!
        assertEquals("completed", silent.status)
        assertEquals("pcm_zero_test", silent.origin)

        // Voice-note audio attachment at partIndex=0 on the SAME message has its own independent task key.
        val voiceFile = wav(root, "voice_same_msg.wav")
        val sameMsgVoice = UIMessage(
            id = kotlin.uuid.Uuid.random(),
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Audio(voiceFile.toURI().toString())),
        )
        var voiceCalls = 0
        val voiceCoord = AudioAnalysisCoordinator(tasks, root, AudioAnalysisTransport { _, _ ->
            voiceCalls++; AudioAnalysisResult("语音条独立观察。", "语音条原文。")
        })
        voiceCoord.analyzeManagedVideoAudio(config(), "conv-same", sameMsgVoice.id.toString(), 0, videoWav)
        voiceCoord.prepare(config(), "conv-same", sameMsgVoice)
        assertEquals(2, voiceCalls)
    }
}
