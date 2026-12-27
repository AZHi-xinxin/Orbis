package me.rerere.rikkahub.data.model

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES
import me.rerere.rikkahub.data.ai.tools.createOrbisOfferActionTool
import me.rerere.rikkahub.data.ai.tools.createOrbisSelfConfigurationTool
import me.rerere.rikkahub.data.ai.transformers.selectVideoCallTurnFrames
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.OrbisMiniGameState
import me.rerere.rikkahub.data.orbis.voice.OrbisVideoFrame
import me.rerere.rikkahub.service.PreparedHumanAudioInput
import me.rerere.rikkahub.ui.components.message.ORBIS_ACTION_CARD_MARKER
import me.rerere.rikkahub.ui.components.message.applyOrbisQuickFix
import me.rerere.rikkahub.ui.components.message.humanVisibleAudioParts
import me.rerere.rikkahub.ui.components.message.isHiddenAudioObservation
import me.rerere.rikkahub.ui.components.message.resolveOrbisQuickFixPreview
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.PI
import kotlin.math.sin
import kotlin.uuid.Uuid

/**
 * Offline unit & wire-contract tests for:
 * - #28 Single-turn multi-voice-note native audio stitching (max 4 clips / <=60s -> 1 MP3 <=1.2 MiB)
 * - #19 Live voice/video call native audio passthrough, multi-frame speaking burst (<=4 frames),
 *       and strict capability-gated AI action cards & inspect discovery.
 */
class OrbisCallMultimodalAndMultiClipAudioTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun writeSyntheticToneWav(
        name: String,
        freqHz: Double = 440.0,
        durationMs: Int = 220,
        sampleRate: Int = 16_000,
    ): File {
        val sampleCount = (sampleRate * durationMs) / 1000
        val pcm = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val angle = 2.0 * PI * freqHz * i / sampleRate
            pcm.putShort((sin(angle) * 10_000.0).toInt().toShort())
        }
        val wavBytes = pcm16MonoWav(pcm.array(), sampleRate)
        return tempFolder.newFile(name).apply { writeBytes(wavBytes) }
    }

    private fun voiceNote(file: File, transcript: String, durationMs: Long = 2_000L): UIMessagePart.Audio =
        UIMessagePart.Audio(
            url = file.toURI().toString(),
            metadata = orbisVoiceNoteMetadata(transcript = transcript, original = transcript, durationMs = durationMs),
        )

    private fun callNativeAudioPart(file: File, callId: String = "call-1", durationMs: Long = 1_500L): UIMessagePart.Audio =
        UIMessagePart.Audio(
            url = file.toURI().toString(),
            metadata = buildJsonObject {
                put(ORBIS_CALL_NATIVE_AUDIO_KEY, true)
                put("call_id", callId)
                put("duration_ms", durationMs)
            },
        )

    private fun serializeStOpenAiRequest(
        messages: List<UIMessage>,
        model: Model,
        enableNativeAudioInput: Boolean,
    ): JsonObject {
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaObjectType,
        ).apply { isAccessible = true }
        val provider = ProviderSetting.OpenAI(
            baseUrl = "https://st-gateway.example.invalid/v1",
            apiKey = "REDACTED_SYNTHETIC_KEY",
        )
        val params = TextGenerationParams(
            model = model,
            tools = emptyList(),
            enableNativeAudioInput = enableNativeAudioInput,
        )
        return method.invoke(api, messages, params, provider, true, true) as JsonObject
    }

    private fun tinyJpegDataUrl(): String {
        val fakeJpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01,
            0xFF.toByte(), 0xD9.toByte(),
        )
        return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(fakeJpeg)
    }

    // -------------------------------------------------------------------------
    // #28: Multi-voice-note stitching into 1 ST-compliant MP3 wire audio block
    // -------------------------------------------------------------------------

    @Test
    fun selectStitchedNativeAudioIndicesRespectsMaxClipsAndSixtySecondBudget() {
        val dummy = writeSyntheticToneWav("idx-dummy.wav", durationMs = 100)
        val fiveShort = (1..5).map { voiceNote(dummy, "第$it 条", durationMs = 10_000L) }
        assertEquals(listOf(0, 1, 2, 3), selectStitchedNativeAudioIndices(fiveShort))

        val overDuration = listOf(
            voiceNote(dummy, "一", durationMs = 25_000L),
            voiceNote(dummy, "二", durationMs = 25_000L),
            voiceNote(dummy, "三", durationMs = 20_000L),
        )
        assertEquals(listOf(0, 1), selectStitchedNativeAudioIndices(overDuration))

        // First clip alone > 60s still stays selected at index 0 (single-clip path handles size check).
        val firstLong = listOf(
            voiceNote(dummy, "长语音", durationMs = 70_000L),
            voiceNote(dummy, "短语音", durationMs = 5_000L),
        )
        assertEquals(listOf(0), selectStitchedNativeAudioIndices(firstLong))
    }

    @Test
    fun threeVoiceNotesStitchIntoSingleCompliantMp3AndStayByteIdenticalAcrossContinuation() = runBlocking {
        val wav1 = writeSyntheticToneWav("clip1.wav", freqHz = 330.0, durationMs = 200, sampleRate = 16_000)
        val wav2 = writeSyntheticToneWav("clip2.wav", freqHz = 440.0, durationMs = 220, sampleRate = 24_000)
        val wav3 = writeSyntheticToneWav("clip3.wav", freqHz = 550.0, durationMs = 180, sampleRate = 16_000)
        val stitchedOut = tempFolder.newFile("stitched-3.mp3")

        val audioModel = Model(
            modelId = "gemini-4-argon",
            abilities = listOf(ModelAbility.TOOL),
            supportsAudioInput = true,
        )

        val currentUser = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                voiceNote(wav1, "第一条语音", durationMs = 5_000L),
                voiceNote(wav2, "第二条语音", durationMs = 6_000L),
                voiceNote(wav3, "第三条语音", durationMs = 4_000L),
            ),
        )
        val baseMessages = listOf(
            UIMessage.system("system"),
            currentUser,
        )

        val stitcher: suspend (List<UIMessagePart.Audio>) -> PreparedNativeAudioResult = { clips ->
            val files = clips.map { File(java.net.URI(it.url)) }
            stitchLocalAudioFilesToMp3(files, stitchedOut)
            PreparedNativeAudioResult.Ready(
                url = stitchedOut.toURI().toString(),
                format = "mp3",
                includedClipCount = clips.size,
            )
        }

        val projected = projectOrbisNativeAudioForRequest(
            messages = baseMessages,
            nativeAudioEnabled = true,
            prepareCombinedWireAudio = stitcher,
            prepareWireAudio = { error("single prepareWireAudio should not run when stitch succeeds") },
        ).map { it.withVoiceNoteTranscripts() }

        val userParts = projected[1].parts
        val wireAudios = userParts.filterIsInstance<UIMessagePart.Audio>()
        assertEquals(1, wireAudios.size)
        assertTrue(wireAudios.single().isPreparedNativeAudioPart())
        assertTrue(stitchedOut.length() in 1L..ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES)

        val combinedText = projected[1].toText()
        assertTrue(combinedText.contains("[语音条转写] 第一条语音"))
        assertTrue(combinedText.contains("[语音条转写] 第二条语音"))
        assertTrue(combinedText.contains("[语音条转写] 第三条语音"))
        assertTrue(combinedText.contains("前 3 条语音按顺序合成"))

        // Production OpenAI/ST serialization: EXACTLY 1 input_audio block, format="mp3", decoded <= 1.2 MiB.
        val payload = serializeStOpenAiRequest(projected, audioModel, enableNativeAudioInput = true)
        val userPayload = payload["messages"]!!.jsonArray[1].jsonObject
        val contentArr = userPayload["content"]!!.jsonArray
        val inputAudios = contentArr.filter { it.jsonObject["type"]?.jsonPrimitive?.content == "input_audio" }
        assertEquals(1, inputAudios.size)
        val inputAudioObj = inputAudios.single().jsonObject["input_audio"]!!.jsonObject
        assertEquals("mp3", inputAudioObj["format"]?.jsonPrimitive?.content)
        val decodedBytes = Base64.getDecoder().decode(inputAudioObj["data"]!!.jsonPrimitive.content)
        assertTrue(decodedBytes.size.toLong() in 1L..ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES)

        // In-turn tool continuation: byte-identical input_audio (cache stability).
        val continuationMessages = baseMessages + UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("thinking before tool")),
        )
        val continuationProjected = projectOrbisNativeAudioForRequest(
            messages = continuationMessages,
            nativeAudioEnabled = true,
            prepareCombinedWireAudio = { clips ->
                // Reuses deterministic cached output
                PreparedNativeAudioResult.Ready(stitchedOut.toURI().toString(), "mp3", clips.size)
            },
            prepareWireAudio = { error("unused") },
        ).map { it.withVoiceNoteTranscripts() }
        val continuationPayload = serializeStOpenAiRequest(continuationProjected, audioModel, enableNativeAudioInput = true)
        val contAudioData = continuationPayload["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray
            .single { it.jsonObject["type"]?.jsonPrimitive?.content == "input_audio" }
            .jsonObject["input_audio"]!!.jsonObject["data"]!!.jsonPrimitive.content
        assertEquals(inputAudioObj["data"]!!.jsonPrimitive.content, contAudioData)

        // Next human turn: old 3-clip turn degrades completely to 0 input_audio while keeping transcripts.
        val nextTurn = baseMessages + listOf(
            UIMessage.assistant("听到了三段语音"),
            UIMessage.user("下一轮纯文字"),
        )
        val nextTurnProjected = projectOrbisNativeAudioForRequest(
            messages = nextTurn,
            nativeAudioEnabled = true,
            prepareCombinedWireAudio = { error("must not stitch historical turn") },
            prepareWireAudio = { error("must not prepare historical turn") },
        ).map { it.withVoiceNoteTranscripts() }
        assertTrue(nextTurnProjected.all { msg -> msg.parts.none { it is UIMessagePart.Audio } })
        assertTrue(nextTurnProjected[1].toText().contains("第一条语音"))
        assertTrue(nextTurnProjected[1].toText().contains("第三条语音"))
    }

    @Test
    fun fiveClipsAndDuplicatePartsStitchOnlyPrefixAndEmitLimitNoteForOverflow() = runBlocking {
        val wav = writeSyntheticToneWav("dup-clip.wav", durationMs = 150)
        val stitchedOut = tempFolder.newFile("stitched-4.mp3")
        // Intentionally use identical UIMessagePart.Audio objects to verify index-based tracking!
        val identicalPart = voiceNote(wav, "重复语音", durationMs = 5_000L)
        val msg = UIMessage(
            role = MessageRole.USER,
            parts = listOf(identicalPart, identicalPart, identicalPart, identicalPart, voiceNote(wav, "第五条超限", durationMs = 5_000L)),
        )
        val projected = projectOrbisNativeAudioForRequest(
            messages = listOf(msg),
            nativeAudioEnabled = true,
            prepareCombinedWireAudio = { clips ->
                assertEquals(4, clips.size)
                stitchLocalAudioFilesToMp3(clips.map { File(java.net.URI(it.url)) }, stitchedOut)
                PreparedNativeAudioResult.Ready(stitchedOut.toURI().toString(), "mp3", includedClipCount = 4)
            },
            prepareWireAudio = { error("unused") },
        ).map { it.withVoiceNoteTranscripts() }

        val wireAudios = projected.single().parts.filterIsInstance<UIMessagePart.Audio>()
        assertEquals(1, wireAudios.size)
        val text = projected.single().toText()
        assertTrue(text.contains("前 4 条语音按顺序合成"))
        assertTrue(text.contains("第五条超限"))
        assertTrue(text.contains("超出单轮原声直传上限"))
    }

    // -------------------------------------------------------------------------
    // #19: Live voice/video call native audio & multi-frame speaking burst
    // -------------------------------------------------------------------------

    @Test
    fun callNativeAudioGatingDistinguishesDeepSeekDirectGoogleAndStTriState() {
        val deepSeek = Model(modelId = "deepseek-reasoner", supportsAudioInput = false)
        val gemini = Model(modelId = "gemini-4-argon", supportsAudioInput = true)
        val openAiSt = ProviderSetting.OpenAI(name = "ST", enabled = true, baseUrl = "https://st.example.invalid/v1", apiKey = "k")
        val google = ProviderSetting.Google(name = "Google", enabled = true, apiKey = "k")
        val assistantOff = Assistant(name = "A", orbisCallNativeAudioEnabled = false)
        val assistantOn = Assistant(name = "A", orbisCallNativeAudioEnabled = true)

        // DeepSeek is ALWAYS false regardless of switch or ST flag.
        assertFalse(assistantOn.canUseCallNativeAudio(deepSeek, openAiSt, stAudioEnabled = true, isStRoute = true))
        assertFalse(assistantOn.callNativeAudioActive(deepSeek, openAiSt, stAudioEnabled = true, isStRoute = true))

        // Switch off -> active is false even when model supports audio.
        assertTrue(assistantOff.canUseCallNativeAudio(gemini, google))
        assertFalse(assistantOff.callNativeAudioActive(gemini, google))

        // Direct Google + switch on -> true (ignores stAudioEnabled).
        assertTrue(assistantOn.callNativeAudioActive(gemini, google, stAudioEnabled = false, isStRoute = false))

        // ST OpenAI route: strictly requires stAudioEnabled == true (null or false falls back to ASR text!).
        assertFalse(assistantOn.callNativeAudioActive(gemini, openAiSt, stAudioEnabled = null, isStRoute = true))
        assertFalse(assistantOn.callNativeAudioActive(gemini, openAiSt, stAudioEnabled = false, isStRoute = true))
        assertTrue(assistantOn.callNativeAudioActive(gemini, openAiSt, stAudioEnabled = true, isStRoute = true))
    }

    @Test
    fun callNativeAudioAttachesOnCurrentTurnOnlyHidesFromHumanUiAndSerializesWithFourVideoFrames() = runBlocking {
        val wav = writeSyntheticToneWav("call-utterance.wav", durationMs = 200)
        val callPart = callNativeAudioPart(wav, callId = "call-99")
        assertTrue(callPart.isCallNativeAudio())
        assertTrue(callPart.isHiddenAudioObservation())

        val before = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("【通话中】【人类原话】你看我手里拿的什么")),
            orbisVoiceCallId = "call-99",
            orbisVoiceCallKind = "turn",
        )
        val after = before.copy(parts = before.parts + callPart)
        // Human UI visibility hides host-attached call audio part.
        assertEquals(1, after.parts.humanVisibleAudioParts().size)
        // PreparedHumanAudioInput permits appending orbis_call_native_audio_v1.
        val preparedInput = PreparedHumanAudioInput(before, after)
        assertEquals(2, preparedInput.applyTo(before).parts.size)
        // withVoiceNoteTranscripts drops it silently when not projected as wire audio.
        assertEquals(1, after.withVoiceNoteTranscripts().parts.size)

        // Disabled callNativeAudioEnabled (even with nativeAudioEnabled=false & degrade=false) strips it silently.
        val disabledProjected = projectOrbisNativeAudioForRequest(
            messages = listOf(after),
            nativeAudioEnabled = false,
            callNativeAudioEnabled = false,
            degradeOrdinaryAudioWhenDisabled = false,
            prepareWireAudio = { error("must not prepare when callNativeAudioEnabled is false") },
        )
        assertTrue(disabledProjected.single().parts.none { it is UIMessagePart.Audio })
        assertEquals(1, disabledProjected.single().parts.size)

        // Hardening #2 (Axu 15360): unbound turn, mismatched call_id, or ended/unpermitted call MUST strip silently!
        val unboundUser = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("普通文字"), callPart))
        val mismatchedCallTurn = before.copy(orbisVoiceCallId = "call-OTHER", parts = before.parts + callPart)
        for (badMsg in listOf(unboundUser, mismatchedCallTurn)) {
            val badProjected = projectOrbisNativeAudioForRequest(
                messages = listOf(UIMessage.system("sys"), badMsg),
                nativeAudioEnabled = false,
                callNativeAudioEnabled = true,
                isCallNativeAudioPermitted = { _, _ -> true },
                prepareWireAudio = { error("must not prepare unbound or mismatched call audio") },
            ).map { it.withVoiceNoteTranscripts() }
            assertTrue(badProjected[1].parts.none { it is UIMessagePart.Audio })
            assertEquals(1, badProjected[1].parts.size)
        }
        // Live call ended / permission denied -> strips silently even when call_id matches!
        val endedProjected = projectOrbisNativeAudioForRequest(
            messages = listOf(UIMessage.system("sys"), after),
            nativeAudioEnabled = false,
            callNativeAudioEnabled = true,
            isCallNativeAudioPermitted = { _, _ -> false },
            prepareWireAudio = { error("must not prepare ended call audio") },
        ).map { it.withVoiceNoteTranscripts() }
        assertTrue(endedProjected[1].parts.none { it is UIMessagePart.Audio })
        assertEquals(1, endedProjected[1].parts.size)

        // Enabled on current turn: attaches 1 wire audio + coexists cleanly with 4 video frames in ST OpenAI payload!
        val videoTurnMsg = after.copy(
            parts = after.parts + List(4) { UIMessagePart.Image(tinyJpegDataUrl()) },
        )
        val enabledProjected = projectOrbisNativeAudioForRequest(
            messages = listOf(UIMessage.system("sys"), videoTurnMsg),
            nativeAudioEnabled = false, // Notice: chat voice-note native audio is OFF, only call native audio is ON!
            callNativeAudioEnabled = true,
            isCallNativeAudioPermitted = { _, callId -> callId == "call-99" },
            prepareWireAudio = { audio -> PreparedNativeAudioResult.Ready(audio.url, "wav") },
        ).map { it.withVoiceNoteTranscripts() }

        val videoModel = Model(
            modelId = "gemini-4-argon",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            supportsAudioInput = true,
        )
        val payload = serializeStOpenAiRequest(enabledProjected, videoModel, enableNativeAudioInput = true)
        val contentArr = payload["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray
        val texts = contentArr.filter { it.jsonObject["type"]?.jsonPrimitive?.content == "text" }
        val images = contentArr.filter { it.jsonObject["type"]?.jsonPrimitive?.content == "image_url" }
        val audios = contentArr.filter { it.jsonObject["type"]?.jsonPrimitive?.content == "input_audio" }
        assertTrue(texts.isNotEmpty())
        assertEquals(4, images.size)
        assertEquals(1, audios.size)

        // Next turn: historical call native audio is stripped completely (0 audio, 0 noisy placeholder).
        val nextTurn = listOf(UIMessage.system("sys"), after, UIMessage.assistant("看到了"), UIMessage.user("下一句"))
        val nextProjected = projectOrbisNativeAudioForRequest(
            messages = nextTurn,
            nativeAudioEnabled = false,
            callNativeAudioEnabled = true,
            prepareWireAudio = { error("must not resend previous call audio") },
        ).map { it.withVoiceNoteTranscripts() }
        assertTrue(nextProjected[1].parts.none { it is UIMessagePart.Audio })
        assertEquals(1, nextProjected[1].parts.size)
    }

    @Test
    fun selectVideoCallTurnFramesCapsAtFourChronologicalFramesWithinWindow() {
        val now = 100_000L
        val frames = listOf(
            OrbisVideoFrame("f-old", now - 25_000L, 1000),
            OrbisVideoFrame("f-1", now - 14_000L, 1000),
            OrbisVideoFrame("f-2", now - 10_000L, 1000),
            OrbisVideoFrame("f-3", now - 6_000L, 1000),
            OrbisVideoFrame("f-4", now - 2_000L, 1000),
            OrbisVideoFrame("f-5", now - 500L, 1000),
        )
        // Burst OFF -> only lastFrameId (1 frame).
        val single = selectVideoCallTurnFrames(frames, lastFrameId = "f-5", burstEnabled = false, nowMs = now)
        assertEquals(listOf("f-5"), single.map { it.id })

        // Burst ON -> last 4 frames within 15s window in strict chronological order (f-old excluded, max 4).
        val burst = selectVideoCallTurnFrames(frames.shuffled(), lastFrameId = "f-5", burstEnabled = true, nowMs = now)
        assertEquals(listOf("f-2", "f-3", "f-4", "f-5"), burst.map { it.id })

        // Hardening #1 (Axu 15360): flipping/pausing camera clears lastFrameId & bumps cameraGeneration/validFromMs.
        // Pre-flip front frames must NEVER be returned when zero rear frames exist OR mixed with rear1!
        val flipAt = now - 3_000L
        val mixedLensFrames = listOf(
            OrbisVideoFrame("front-1", now - 9_000L, 1000, cameraGeneration = 0),
            OrbisVideoFrame("front-2", now - 5_000L, 1000, cameraGeneration = 0),
            OrbisVideoFrame("rear-1", now - 1_000L, 1000, cameraGeneration = 1),
        )
        val afterFlipZeroRear = selectVideoCallTurnFrames(
            frames = mixedLensFrames.take(2),
            lastFrameId = null,
            burstEnabled = true,
            nowMs = now,
            requiredCameraGeneration = 1,
            validFromMs = flipAt,
        )
        assertTrue("Zero frames after camera flip must return empty", afterFlipZeroRear.isEmpty())

        val afterFlipOneRear = selectVideoCallTurnFrames(
            frames = mixedLensFrames,
            lastFrameId = "rear-1",
            burstEnabled = true,
            nowMs = now,
            requiredCameraGeneration = 1,
            validFromMs = flipAt,
        )
        assertEquals(listOf("rear-1"), afterFlipOneRear.map { it.id })
    }

    @Test
    fun stitchBudgetEnforcesDecodedSixtySecondCapWithoutMetadataAndNeverCountsEmptyWav() = runBlocking {
        // Hardening #3 (Axu 15360): two 35s WAVs WITHOUT duration_ms metadata would sum to 70.3s (>60s).
        // Decoded sample-budget stitcher must include ONLY clip 1 (35s <= 60s), never >60s!
        val wav35a = writeSyntheticToneWav("long-35a.wav", freqHz = 330.0, durationMs = 35_000, sampleRate = 16_000)
        val wav35b = writeSyntheticToneWav("long-35b.wav", freqHz = 440.0, durationMs = 35_000, sampleRate = 16_000)
        val outLong = tempFolder.newFile("stitched-long-cap.mp3")
        val longResult = stitchLocalAudioFilesToMp3WithBudget(
            files = listOf(wav35a, wav35b),
            outputFile = outLong,
            maxTotalDurationMs = ORBIS_NATIVE_AUDIO_MAX_STITCHED_DURATION_MS,
        )
        assertEquals(1, longResult.includedClipCount)
        assertTrue("Stitched duration must stay <= 60s", longResult.totalDurationMs in 34_500L..60_000L)
        assertTrue(outLong.length() in 1L..ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES)

        // Verify projection keeps BOTH transcripts while marking only clip 1 as included!
        val noMetaNoteA = UIMessagePart.Audio(
            url = wav35a.toURI().toString(),
            metadata = buildJsonObject {
                put("orbis_voice_note", true)
                put("transcript", "第一段三十五秒无时长")
            },
        )
        val noMetaNoteB = UIMessagePart.Audio(
            url = wav35b.toURI().toString(),
            metadata = buildJsonObject {
                put("orbis_voice_note", true)
                put("transcript", "第二段三十五秒无时长")
            },
        )
        val projectedLong = projectOrbisNativeAudioForRequest(
            messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(noMetaNoteA, noMetaNoteB))),
            nativeAudioEnabled = true,
            prepareCombinedWireAudio = { _ ->
                PreparedNativeAudioResult.Ready(
                    url = outLong.toURI().toString(),
                    format = "mp3",
                    includedClipCount = longResult.includedClipCount,
                )
            },
            prepareWireAudio = { error("unused") },
        ).map { it.withVoiceNoteTranscripts() }
        assertEquals(1, projectedLong.single().parts.filterIsInstance<UIMessagePart.Audio>().size)
        val longText = projectedLong.single().toText()
        assertTrue(longText.contains("第一段三十五秒无时长"))
        assertTrue(longText.contains("第二段三十五秒无时长"))
        assertTrue(longText.contains("超出单轮原声直传上限"))

        // Empty 0-sample WAV as clip 2 must NEVER be counted in includedClipCount!
        val validShort = writeSyntheticToneWav("valid-short.wav", durationMs = 200, sampleRate = 16_000)
        val emptyWav = tempFolder.newFile("empty-pcm.wav").apply { writeBytes(pcm16MonoWav(ByteArray(0), 16_000)) }
        val outWithEmpty = tempFolder.newFile("stitched-with-empty.mp3")
        val emptyResult = stitchLocalAudioFilesToMp3WithBudget(
            files = listOf(validShort, emptyWav),
            outputFile = outWithEmpty,
        )
        assertEquals(1, emptyResult.includedClipCount)
    }

    @Test
    fun capabilityGatedActionCardsAndInspectBlockDeepSeekAndAllowAudioVisionModels() = runBlocking {
        val deepSeekModel = Model(
            modelId = "deepseek-reasoner",
            displayName = "DeepSeek R1",
            type = ModelType.CHAT,
            inputModalities = listOf(Modality.TEXT),
            supportsAudioInput = false,
        )
        val geminiModel = Model(
            modelId = "gemini-4-argon",
            displayName = "Gemini 4 Argon",
            type = ModelType.CHAT,
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            supportsAudioInput = true,
        )
        val provider = ProviderSetting.OpenAI(
            name = "ST",
            enabled = true,
            baseUrl = "https://st.example.invalid/v1",
            apiKey = "secret-never-leaked",
            models = listOf(deepSeekModel, geminiModel),
        )
        val assistant = Assistant(
            id = Uuid.random(),
            name = "测试助手",
            chatModelId = deepSeekModel.id,
        )
        var settings = Settings(
            init = false,
            assistantId = assistant.id,
            chatModelId = deepSeekModel.id,
            assistants = listOf(assistant),
            providers = listOf(provider),
        )

        val offerTool = createOrbisOfferActionTool(
            assistantId = assistant.id.toString(),
            conversationId = "conv-test-1",
            readSettings = { settings },
            readMiniGameLibrary = { OrbisMiniGameState() },
        )
        val configTool = createOrbisSelfConfigurationTool(
            owner = assistant.id.toString(),
            snapshot = { settings },
            update = { transform -> settings = transform(settings); true },
            network = { _, _, _ -> error("no_network") },
        )

        // 1. On DeepSeek: inspect explicitly reports can_offer_call_native_audio=false & can_offer_video_call_burst_frames=false.
        val dsInspect = json.parseToJsonElement(
            configTool.execute(buildJsonObject { put("action", "inspect"); put("section", "current") })
                .filterIsInstance<UIMessagePart.Text>().single().text
        ).jsonObject
        val dsCaps = dsInspect["call_multimodal_capabilities"]!!.jsonObject
        assertFalse(dsCaps["can_offer_call_native_audio"]!!.jsonPrimitive.boolean)
        assertFalse(dsCaps["can_offer_video_call_burst_frames"]!!.jsonPrimitive.boolean)
        assertFalse(dsCaps["model_supports_audio"]!!.jsonPrimitive.boolean)
        assertFalse(dsCaps["model_supports_images"]!!.jsonPrimitive.boolean)

        // 2. On DeepSeek: offering enable card for call native audio or video burst is REFUSED (no misleading card!).
        val dsAudioOffer = json.parseToJsonElement(
            offerTool.execute(buildJsonObject {
                put("kind", "quick_fix")
                put("fix_kind", "toggle_call_native_audio")
                put("enabled", true)
            }).filterIsInstance<UIMessagePart.Text>().single().text
        ).jsonObject
        assertFalse(dsAudioOffer["ok"]!!.jsonPrimitive.boolean)
        assertEquals("model_lacks_audio_input", dsAudioOffer["error"]?.jsonPrimitive?.content)

        val dsVideoOffer = json.parseToJsonElement(
            offerTool.execute(buildJsonObject {
                put("kind", "quick_fix")
                put("fix_kind", "toggle_video_call_burst_frames")
                put("enabled", true)
            }).filterIsInstance<UIMessagePart.Text>().single().text
        ).jsonObject
        assertFalse(dsVideoOffer["ok"]!!.jsonPrimitive.boolean)
        assertEquals("model_lacks_image_input", dsVideoOffer["error"]?.jsonPrimitive?.content)

        // 3. Switch to Gemini: inspect reports both eligible, models list shows supports_audio, and cards succeed.
        settings = settings.copy(
            chatModelId = geminiModel.id,
            assistants = listOf(assistant.copy(chatModelId = geminiModel.id)),
        )
        val gemInspect = json.parseToJsonElement(
            configTool.execute(buildJsonObject { put("action", "inspect"); put("section", "current") })
                .filterIsInstance<UIMessagePart.Text>().single().text
        ).jsonObject
        val gemCaps = gemInspect["call_multimodal_capabilities"]!!.jsonObject
        assertTrue(gemCaps["can_offer_call_native_audio"]!!.jsonPrimitive.boolean)
        assertTrue(gemCaps["can_offer_video_call_burst_frames"]!!.jsonPrimitive.boolean)

        val modelsInspect = json.parseToJsonElement(
            configTool.execute(buildJsonObject { put("action", "inspect"); put("section", "models") })
                .filterIsInstance<UIMessagePart.Text>().single().text
        ).jsonObject
        val modelEntries = modelsInspect["items"]!!.jsonArray.map { it.jsonObject }
        assertFalse(modelEntries.single { it["model"]?.jsonPrimitive?.content == "deepseek-reasoner" }["supports_audio"]!!.jsonPrimitive.boolean)
        assertTrue(modelEntries.single { it["model"]?.jsonPrimitive?.content == "gemini-4-argon" }["supports_audio"]!!.jsonPrimitive.boolean)

        val gemAudioOffer = json.parseToJsonElement(
            offerTool.execute(buildJsonObject {
                put("kind", "quick_fix")
                put("fix_kind", "toggle_call_native_audio")
                put("enabled", true)
            }).filterIsInstance<UIMessagePart.Text>().single().text
        ).jsonObject
        assertTrue(gemAudioOffer["ok"]!!.jsonPrimitive.boolean)
        assertEquals(ORBIS_ACTION_CARD_MARKER, gemAudioOffer["marker"]?.jsonPrimitive?.content)

        val previewBefore = resolveOrbisQuickFixPreview(
            fixKind = "toggle_call_native_audio",
            settings = settings,
            assistant = settings.assistants.single(),
            desiredEnabled = true,
            ownerAssistantId = assistant.id.toString(),
        )
        assertTrue(previewBefore.actionable)

        // Apply enable on Gemini -> succeeds idempotently.
        val (afterEnable, msgEnable) = applyOrbisQuickFix(
            settings = settings,
            assistantId = assistant.id,
            fixKind = "toggle_call_native_audio",
            desiredEnabled = true,
            expectedOwnerAssistantId = assistant.id.toString(),
        )
        assertTrue(afterEnable.assistants.single().orbisCallNativeAudioEnabled)
        assertTrue(msgEnable.contains("开启"))

        val (afterVideoEnable, _) = applyOrbisQuickFix(
            settings = afterEnable,
            assistantId = assistant.id,
            fixKind = "toggle_video_call_burst_frames",
            desiredEnabled = true,
            expectedOwnerAssistantId = assistant.id.toString(),
        )
        assertTrue(afterVideoEnable.assistants.single().orbisVideoCallBurstFramesEnabled)

        // 4. Even if user later switches back to DeepSeek, tapping an old "enable" card refuses to enable,
        //    while tapping a "disable" card is still permitted!
        val swappedBackToDsOff = settings.copy(
            chatModelId = deepSeekModel.id,
            assistants = listOf(assistant.copy(chatModelId = deepSeekModel.id, orbisCallNativeAudioEnabled = false)),
        )
        val (refusedSettings, refusedMsg) = applyOrbisQuickFix(
            settings = swappedBackToDsOff,
            assistantId = assistant.id,
            fixKind = "toggle_call_native_audio",
            desiredEnabled = true,
            expectedOwnerAssistantId = assistant.id.toString(),
        )
        assertFalse(refusedSettings.assistants.single().orbisCallNativeAudioEnabled)
        assertTrue(refusedMsg.contains("未开启"))

        val swappedBackToDsOn = afterEnable.copy(
            chatModelId = deepSeekModel.id,
            assistants = listOf(afterEnable.assistants.single().copy(chatModelId = deepSeekModel.id)),
        )
        val (disabledOnDs, disabledMsg) = applyOrbisQuickFix(
            settings = swappedBackToDsOn,
            assistantId = assistant.id,
            fixKind = "toggle_call_native_audio",
            desiredEnabled = false,
            expectedOwnerAssistantId = assistant.id.toString(),
        )
        assertFalse(disabledOnDs.assistants.single().orbisCallNativeAudioEnabled)
        assertTrue(disabledMsg.contains("关闭"))
    }

    @Test
    fun nextCallNativeAudioExpiryDelayMsTracksEarliestRemainingFileAcrossBothDirs() {
        val fakeCache = tempFolder.newFolder("call-audio-expiry-cache")
        val fakeCtx = object : android.content.ContextWrapper(null) {
            override fun getCacheDir(): File = fakeCache
        }
        org.junit.Assert.assertNull(nextCallNativeAudioExpiryDelayMs(fakeCtx, nowMs = 1_000_000L))

        val wavDir = File(fakeCache, CALL_NATIVE_AUDIO_DIR).apply { mkdirs() }
        val wireDir = File(fakeCache, CALL_NATIVE_AUDIO_WIRE_CACHE_DIR).apply { mkdirs() }
        val wavFile = File(wavDir, "c1-a.wav").apply { writeBytes(byteArrayOf(1, 2, 3)); setLastModified(900_000L) }
        val wireFile = File(wireDir, "c1-b.mp3").apply { writeBytes(byteArrayOf(4, 5, 6)); setLastModified(800_000L) }

        // Earliest file modified at 800_000L -> expires at 1_400_000L -> at now=1_000_000L remaining delay is 400_000L.
        assertEquals(400_000L, nextCallNativeAudioExpiryDelayMs(fakeCtx, nowMs = 1_000_000L))
        assertTrue(wavFile.exists() && wireFile.exists())

        // After sweep at 1_400_000L, wireFile expires while wavFile remains with 100_000L left.
        assertEquals(1, cleanupCallNativeAudioCache(fakeCtx, nowMs = 1_400_000L))
        assertEquals(100_000L, nextCallNativeAudioExpiryDelayMs(fakeCtx, nowMs = 1_400_000L))

        // After deleteAll sweep, delay returns null.
        assertEquals(1, cleanupCallNativeAudioCache(fakeCtx, nowMs = 1_400_000L, deleteAll = true))
        org.junit.Assert.assertNull(nextCallNativeAudioExpiryDelayMs(fakeCtx, nowMs = 1_400_000L))
    }
}
