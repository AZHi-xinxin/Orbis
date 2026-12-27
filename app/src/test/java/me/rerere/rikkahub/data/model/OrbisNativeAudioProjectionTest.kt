package me.rerere.rikkahub.data.model

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.orbis.audioanalysis.AUDIO_OBSERVATION_KEY
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES
import me.rerere.rikkahub.data.datastore.Settings
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.uuid.Uuid

/**
 * Offline unit & production-serialization tests for Orbis current-turn-only native audio projection.
 * Uses pure synthetic audio fixtures only — never real user audio or credentials.
 */
class OrbisNativeAudioProjectionTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val prettyJson = Json { prettyPrint = true }

    private fun writeSyntheticToneWav(name: String, freqHz: Double = 440.0, durationMs: Int = 180): File {
        val sampleRate = 16_000
        val sampleCount = (sampleRate * durationMs) / 1000
        val pcm = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val angle = 2.0 * PI * freqHz * i / sampleRate
            pcm.putShort((sin(angle) * 9000.0).toInt().toShort())
        }
        val wavBytes = pcm16MonoWav(pcm.array(), sampleRate)
        return tempFolder.newFile(name).apply { writeBytes(wavBytes) }
    }

    private fun voiceNote(file: File, transcript: String, durationMs: Long = 180L): UIMessagePart.Audio =
        UIMessagePart.Audio(
            url = file.toURI().toString(),
            metadata = orbisVoiceNoteMetadata(transcript = transcript, original = transcript, durationMs = durationMs),
        )

    private val syntheticOrbisTimeTool = Tool(
        name = "orbis_time",
        description = "Return the current synthetic clock time in ISO-8601 format.",
        parameters = { InputSchema.Obj(properties = JsonObject(emptyMap()), required = emptyList()) },
        execute = { emptyList() },
    )

    private fun serializeStOpenAiRequest(
        messages: List<UIMessage>,
        model: Model,
        nativeAudioActive: Boolean,
        tools: List<Tool> = listOf(syntheticOrbisTimeTool),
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
            tools = tools,
            enableNativeAudioInput = nativeAudioActive,
        )
        return method.invoke(api, messages, params, provider, true, true) as JsonObject
    }

    @Test
    fun bothSwitchesDefaultOffAndCanPickAudioRequiresBothOnNonGoogle() {
        val modelId = Uuid.random()
        val assistantId = Uuid.random()
        val defaultAssistant = Assistant(id = assistantId, chatModelId = modelId)
        val defaultModel = Model(id = modelId, modelId = "gemini-4-argon")
        assertFalse(defaultAssistant.orbisNativeAudioInputEnabled)
        assertFalse(defaultModel.supportsAudioInput)
        assertEquals(1, ORBIS_NATIVE_AUDIO_MAX_PARTS_PER_TURN)
        assertEquals(1_258_291L, ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES)

        val openAiProvider = ProviderSetting.OpenAI(models = listOf(defaultModel))
        val baseSettings = Settings(init = false, chatModelId = modelId, providers = listOf(openAiProvider), assistants = listOf(defaultAssistant))
        assertFalse(canPickAudioAttachment(openAiProvider, baseSettings, defaultAssistant))

        // Only assistant enabled -> still false because model.supportsAudioInput is false.
        val assistantOnSettings = baseSettings.withAssistantNativeAudioInput(assistantId, true)
        val assistantOn = assistantOnSettings.assistants.single()
        assertTrue(assistantOn.orbisNativeAudioInputEnabled)
        assertFalse(canPickAudioAttachment(openAiProvider, assistantOnSettings, assistantOn))

        // Both enabled -> true.
        val audioModel = defaultModel.copy(supportsAudioInput = true)
        val bothOnProvider = openAiProvider.copy(models = listOf(audioModel))
        val bothOnSettings = assistantOnSettings.copy(providers = listOf(bothOnProvider))
        assertTrue(canPickAudioAttachment(bothOnProvider, bothOnSettings, assistantOn))

        // Only model enabled, assistant off -> false.
        val modelOnlySettings = baseSettings.copy(providers = listOf(bothOnProvider))
        assertFalse(canPickAudioAttachment(bothOnProvider, modelOnlySettings, defaultAssistant))
    }

    @Test
    fun switchingToNativeAfterAnAnalysisDoesNotResendTheRecording() = runBlocking {
        val audio = voiceNote(writeSyntheticToneWav("already-observed.wav"), "第一条")
        for (status in listOf("completed", "failed", "unconfirmed")) {
            val observed = audio.copy(metadata = buildJsonObject {
                audio.metadata?.forEach { (key, value) -> put(key, value) }
                put(AUDIO_OBSERVATION_KEY, buildJsonObject {
                    put("schema", 1)
                    put("status", status)
                    put("observation", "语速较慢")
                })
            })
            val message = UIMessage(role = MessageRole.USER, parts = listOf(observed))
            val result = projectOrbisNativeAudioForRequest(listOf(message), nativeAudioEnabled = true) {
                error("second audio dispatch")
            }.single().withVoiceNoteTranscripts()
            assertTrue(result.parts.all { it is UIMessagePart.Text })
            val text = result.parts.filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
            assertTrue(text.contains("第一条"))
            assertEquals(status == "completed", text.contains("语速较慢"))
            assertSame(observed, message.parts.single())
        }
    }

    @Test
    fun currentTurnOnlyProjectionKeepsCompanionTextDegradesHistoryAndNeverSendsAiAudio() = runBlocking {
        val oldWav = writeSyntheticToneWav("old-turn.wav", freqHz = 330.0)
        val oldAttach = writeSyntheticToneWav("old-attach.wav", freqHz = 392.0)
        val aiWav = writeSyntheticToneWav("ai-voice.wav", freqHz = 523.0)
        val currentWav = writeSyntheticToneWav("current-turn.wav", freqHz = 440.0)

        val rawHistory = listOf(
            UIMessage.system("system rules"),
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    voiceNote(oldWav, "第一轮语音转写"),
                    UIMessagePart.Audio(oldAttach.toURI().toString()),
                ),
            ),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Text("第一轮回复"),
                    UIMessagePart.Tool(
                        toolCallId = "call_voice_1",
                        toolName = "orbis_voice_note",
                        input = """{"text":"AI语音回复"}""",
                        output = listOf(voiceNote(aiWav, "AI语音回复")),
                    ),
                ),
            ),
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    voiceNote(currentWav, "当前轮语音转写"),
                ),
            ),
        )

        val projected = projectOrbisNativeAudioForRequest(
            messages = rawHistory,
            nativeAudioEnabled = true,
            degradeOrdinaryAudioWhenDisabled = true,
            prepareWireAudio = { audio -> PreparedNativeAudioResult.Ready(audio.url, "wav") },
        ).map { it.withVoiceNoteTranscripts() }

        // Old user turn: 0 raw audio parts; transcript + historical placeholder text only.
        assertTrue(projected[1].parts.none { it is UIMessagePart.Audio })
        assertTrue(projected[1].toText().contains("[语音条转写] 第一轮语音转写"))
        assertTrue(projected[1].toText().contains("历史音频附件"))

        // Assistant turn: tool audio degraded to transcript text only; never raw audio.
        val assistantTool = projected[2].parts[1] as UIMessagePart.Tool
        assertTrue(assistantTool.output.none { it is UIMessagePart.Audio })
        assertEquals("[语音条转写] AI语音回复", (assistantTool.output.single() as UIMessagePart.Text).text)

        // Current user turn: retains companion transcript text AND attaches exactly one prepared native audio part.
        val currentParts = projected[3].parts
        assertEquals(2, currentParts.size)
        assertEquals("[语音条转写] 当前轮语音转写", (currentParts[0] as UIMessagePart.Text).text)
        val preparedAudio = currentParts[1] as UIMessagePart.Audio
        assertTrue(preparedAudio.isPreparedNativeAudioPart())
        assertEquals(currentWav.toURI().toString(), preparedAudio.url)

        // Stored original history was never mutated.
        assertEquals(1, rawHistory[3].parts.size)
        assertFalse((rawHistory[3].parts.single() as UIMessagePart.Audio).isPreparedNativeAudioPart())
    }

    @Test
    fun consecutiveUserMessagesNeverBacktrackToOlderAudioAndSingleMessageCapsAtOneAudio() = runBlocking {
        val wav1 = writeSyntheticToneWav("older-adjacent.wav", freqHz = 330.0)
        val wav2 = writeSyntheticToneWav("latest-second.wav", freqHz = 587.0)

        // Adjacent USER messages: old voice note + new follow-up text -> must NOT backtrack to wav1.
        val adjacentUsers = listOf(
            UIMessage.system("system"),
            UIMessage(role = MessageRole.USER, parts = listOf(voiceNote(wav1, "上一条相邻语音"))),
            UIMessage.user("紧接着补发的新纯文字"),
        )
        val adjacentProjected = projectOrbisNativeAudioForRequest(
            messages = adjacentUsers,
            nativeAudioEnabled = true,
            degradeOrdinaryAudioWhenDisabled = true,
            prepareWireAudio = { audio -> PreparedNativeAudioResult.Ready(audio.url, "wav") },
        ).map { it.withVoiceNoteTranscripts() }

        assertEquals(setOf(2), findCurrentNativeAudioUserTurnIndices(adjacentUsers))
        assertTrue(adjacentProjected.all { msg -> msg.parts.none { it is UIMessagePart.Audio } })
        assertTrue(adjacentProjected[1].toText().contains("[语音条转写] 上一条相邻语音"))

        // Intervening sentinel/event wake after a human voice turn -> must NOT resend stale raw audio.
        val afterSentinel = listOf(
            UIMessage.system("system"),
            UIMessage(role = MessageRole.USER, parts = listOf(voiceNote(wav1, "上一轮语音"))),
            UIMessage.assistant("已回复语音"),
            UIMessage.user("定时哨兵提醒").copy(
                orbisEvent = OrbisEventMetadata("rec-s1", "native_sentinel.rule-1", "ev-s1", 1_797_670_600_000L),
            ),
        )
        val afterSentinelProjected = projectOrbisNativeAudioForRequest(
            messages = afterSentinel,
            nativeAudioEnabled = true,
            degradeOrdinaryAudioWhenDisabled = true,
            prepareWireAudio = { error("must not prepare stale voice audio on intervening sentinel wake") },
        ).map { it.withVoiceNoteTranscripts() }
        assertEquals(emptySet<Int>(), findCurrentNativeAudioUserTurnIndices(afterSentinel))
        assertTrue(afterSentinelProjected.all { msg -> msg.parts.none { it is UIMessagePart.Audio } })
        assertTrue(afterSentinelProjected[1].toText().contains("[语音条转写] 上一轮语音"))

        // Single latest USER message with two audio items -> sends ONLY the first audio, keeps second as text.
        val multiInOne = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    voiceNote(wav1, "第一段主原声"),
                    voiceNote(wav2, "第二段保留转写"),
                ),
            )
        )
        val multiProjected = projectOrbisNativeAudioForRequest(
            messages = multiInOne,
            nativeAudioEnabled = true,
            prepareWireAudio = { audio -> PreparedNativeAudioResult.Ready(audio.url, "wav") },
        ).map { it.withVoiceNoteTranscripts() }

        val sentAudios = multiProjected.single().parts.filterIsInstance<UIMessagePart.Audio>()
        assertEquals(1, sentAudios.size)
        assertEquals(wav1.toURI().toString(), sentAudios.single().url)
        val multiText = multiProjected.single().toText()
        assertTrue(multiText.contains("[语音条转写] 第一段主原声"))
        assertTrue(multiText.contains("[语音条转写] 第二段保留转写"))
        assertTrue(multiText.contains("单轮最多直传 1 段原始音频"))

        // Skipped/oversized audio degrades cleanly without throwing.
        val failedProjected = projectOrbisNativeAudioForRequest(
            messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(voiceNote(wav1, "体积超限语音")))),
            nativeAudioEnabled = true,
            prepareWireAudio = { PreparedNativeAudioResult.Skipped("音频体积超出当轮直传上限（1.2 MiB）") },
        ).map { it.withVoiceNoteTranscripts() }

        assertTrue(failedProjected.single().parts.none { it is UIMessagePart.Audio })
        assertTrue(failedProjected.single().toText().contains("[语音条转写] 体积超限语音"))
        assertTrue(failedProjected.single().toText().contains("1.2 MiB"))
    }

    @Test
    fun productionSerializationMatchesAllSixCrossEndContractScenariosAndExportsSamples() = runBlocking {
        val turn2Wav = writeSyntheticToneWav("synthetic-current-turn.wav", freqHz = 440.0, durationMs = 150)
        val secondWav = writeSyntheticToneWav("synthetic-second-audio.wav", freqHz = 660.0, durationMs = 120)
        val audioCapableModel = Model(
            modelId = "gemini-4-argon",
            abilities = listOf(ModelAbility.TOOL),
            supportsAudioInput = true,
        )

        val basePrefix = listOf(
            UIMessage.system("Orbis synthetic cross-end contract test (no secrets, no real speech)."),
            UIMessage.user("上一轮纯文字问候"),
            UIMessage.assistant("上一轮纯文字回复"),
        )
        val turn2UserVoice = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("请直接听一下这段合成提示音"),
                voiceNote(turn2Wav, "合成提示音测试转写", durationMs = 150L),
            ),
        )
        val turn2ToolContinuation = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call_synthetic_clock_1",
                    toolName = "orbis_time",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("""{"iso":"2026-12-10T15:30:00Z"}""")),
                )
            ),
        )
        val turn2CompletedAssistant = UIMessage.assistant("已收到当轮合成音频并完成工具查询。")
        val turn3NextUser = UIMessage.user("下一轮新的纯文字问题，请不再携带上一轮的原始音频。")

        suspend fun projectAndSerialize(messages: List<UIMessage>, enabled: Boolean): JsonObject {
            val projected = projectOrbisNativeAudioForRequest(
                messages = messages,
                nativeAudioEnabled = enabled,
                degradeOrdinaryAudioWhenDisabled = true,
                prepareWireAudio = { audio -> PreparedNativeAudioResult.Ready(audio.url, "wav") },
            ).map { it.withVoiceNoteTranscripts() }
            return serializeStOpenAiRequest(
                messages = projected,
                model = if (enabled) audioCapableModel else audioCapableModel.copy(supportsAudioInput = false),
                nativeAudioActive = enabled,
            )
        }

        // Scenario 1: Current turn (dual switches ON) -> tools declared + text + exactly 1 input_audio on latest user turn.
        val sample1CurrentTurn = projectAndSerialize(basePrefix + turn2UserVoice, enabled = true)
        assertEquals(
            "orbis_time",
            sample1CurrentTurn["tools"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content,
        )
        val s1UserContent = sample1CurrentTurn["messages"]!!.jsonArray[3].jsonObject["content"]!!.jsonArray
        val s1AudioBlocks = s1UserContent.filter { it.jsonObject["type"]!!.jsonPrimitive.content == "input_audio" }
        assertEquals(1, s1AudioBlocks.size)
        val s1AudioBlock = s1AudioBlocks.single().jsonObject
        val s1AudioData = s1AudioBlock["input_audio"]!!.jsonObject["data"]!!.jsonPrimitive.content
        assertEquals("wav", s1AudioBlock["input_audio"]!!.jsonObject["format"]!!.jsonPrimitive.content)
        assertTrue(s1UserContent.any {
            it.jsonObject["type"]!!.jsonPrimitive.content == "text" &&
                it.jsonObject["text"]!!.jsonPrimitive.content.contains("[语音条转写] 合成提示音测试转写")
        })

        // Scenario 2: Tool continuation within same turn -> same tool declaration + byte-identical single audio for prompt caching.
        val sample2ToolContinuation = projectAndSerialize(
            basePrefix + turn2UserVoice + turn2ToolContinuation,
            enabled = true,
        )
        assertEquals(sample1CurrentTurn["tools"], sample2ToolContinuation["tools"])
        val s2UserContent = sample2ToolContinuation["messages"]!!.jsonArray[3].jsonObject["content"]!!.jsonArray
        val s2AudioBlocks = s2UserContent.filter { it.jsonObject["type"]!!.jsonPrimitive.content == "input_audio" }
        assertEquals(1, s2AudioBlocks.size)
        assertEquals(s1AudioBlock, s2AudioBlocks.single().jsonObject)
        assertEquals(s1AudioData, s2AudioBlocks.single().jsonObject["input_audio"]!!.jsonObject["data"]!!.jsonPrimitive.content)

        // Scenario 3: Next human turn -> previous turn degrades to text-only, zero input_audio anywhere.
        val sample3NextTurn = projectAndSerialize(
            basePrefix + turn2UserVoice + turn2CompletedAssistant + turn3NextUser,
            enabled = true,
        )
        assertFalse(sample3NextTurn.toString().contains("input_audio"))
        assertTrue(sample3NextTurn["messages"]!!.jsonArray[3].toString().contains("[语音条转写] 合成提示音测试转写"))

        // Scenario 4: Switches disabled -> even current turn emits text-only, zero input_audio anywhere.
        val sample4Disabled = projectAndSerialize(basePrefix + turn2UserVoice, enabled = false)
        assertFalse(sample4Disabled.toString().contains("input_audio"))
        assertTrue(sample4Disabled["messages"]!!.jsonArray[3].toString().contains("[语音条转写] 合成提示音测试转写"))

        // Scenario 5: Adjacent consecutive USER messages [U_old(voice), U_latest("new text")] -> no backtrack, 0 input_audio.
        val sample5ConsecutiveUsers = projectAndSerialize(
            basePrefix + turn2UserVoice + UIMessage.user("补发一句纯文字，旧语音不应再传原声"),
            enabled = true,
        )
        assertFalse(sample5ConsecutiveUsers.toString().contains("input_audio"))
        assertTrue(sample5ConsecutiveUsers["messages"]!!.jsonArray[3].toString().contains("[语音条转写] 合成提示音测试转写"))

        // Scenario 6: Single latest USER message with 2 audio parts -> strictly 1 input_audio, 2nd stays text/transcript.
        val multiAudioUser = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                voiceNote(turn2Wav, "第一段合成音频转写", durationMs = 150L),
                voiceNote(secondWav, "第二段音频仅保留文字转写", durationMs = 120L),
            ),
        )
        val sample6MultiAudioCap = projectAndSerialize(basePrefix + multiAudioUser, enabled = true)
        val s6UserContent = sample6MultiAudioCap["messages"]!!.jsonArray[3].jsonObject["content"]!!.jsonArray
        val s6AudioBlocks = s6UserContent.filter { it.jsonObject["type"]!!.jsonPrimitive.content == "input_audio" }
        assertEquals(1, s6AudioBlocks.size)
        assertEquals(s1AudioData, s6AudioBlocks.single().jsonObject["input_audio"]!!.jsonObject["data"]!!.jsonPrimitive.content)
        assertTrue(sample6MultiAudioCap.toString().contains("[语音条转写] 第二段音频仅保留文字转写"))

        // Optional sample export for cross-end ST integration testing when requested via JVM property or env var.
        val exportDirPath = (System.getProperty("orbis.exportNativeAudioSamplesDir")
            ?: System.getenv("ORBIS_EXPORT_NATIVE_AUDIO_SAMPLES_DIR"))
            ?.takeIf { it.isNotBlank() }
        if (exportDirPath != null) {
            val dir = File(exportDirPath).apply { mkdirs() }
            File(dir, "01-current-turn-wav.json").writeText(prettyJson.encodeToString(sample1CurrentTurn) + "\n")
            File(dir, "02-tool-continuation-same-audio.json").writeText(prettyJson.encodeToString(sample2ToolContinuation) + "\n")
            File(dir, "03-next-human-turn-text-only.json").writeText(prettyJson.encodeToString(sample3NextTurn) + "\n")
            File(dir, "04-switches-disabled-text-only.json").writeText(prettyJson.encodeToString(sample4Disabled) + "\n")
            File(dir, "05-consecutive-user-no-backtrack.json").writeText(prettyJson.encodeToString(sample5ConsecutiveUsers) + "\n")
            File(dir, "06-multi-audio-single-cap.json").writeText(prettyJson.encodeToString(sample6MultiAudioCap) + "\n")
        }
    }
}
