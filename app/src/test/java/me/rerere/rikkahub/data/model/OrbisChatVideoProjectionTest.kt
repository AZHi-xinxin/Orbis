package me.rerere.rikkahub.data.model

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ORBIS_DEFAULT_WIRE_VIDEO_MAX_BYTES
import me.rerere.asr.ASRProviderSetting
import me.rerere.rikkahub.data.ai.tools.CurrentTurnVideoLookup
import me.rerere.rikkahub.data.ai.tools.VideoInspectSliceResult
import me.rerere.rikkahub.data.ai.tools.createOrbisVideoInspectTool
import me.rerere.rikkahub.data.ai.tools.findAuthorizedCurrentTurnVideo
import me.rerere.rikkahub.data.ai.tools.parseVideoInspectRequest
import me.rerere.rikkahub.data.ai.tools.validateInspectTrimBoundsMs
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.video.ExtractedVideoFrameSet
import me.rerere.rikkahub.data.orbis.video.ExtractedVideoKeyFrame
import me.rerere.rikkahub.data.orbis.video.ExtractedVideoSubtitleResult
import me.rerere.rikkahub.data.orbis.video.OrbisChatVideoLimits
import me.rerere.rikkahub.data.orbis.video.OrbisChatVideoSampling
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisChatVideoProjectionTest {

    private val asrReady = ASRProviderSetting.SiliconFlow(
        id = Uuid.random(),
        name = "SiliconFlow ASR",
        apiKey = "sk-test",
    )
    private val geminiModel = Model(
        modelId = "gemini-2.5-flash",
        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
    )
    private val visionModel = Model(
        modelId = "gpt-vision-test",
        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
    )
    private val textOnlyModel = Model(
        modelId = "deepseek-text-test",
        inputModalities = listOf(Modality.TEXT),
    )
    private val googleProvider = ProviderSetting.Google(models = listOf(geminiModel, visionModel))
    private val googleProxyProvider = ProviderSetting.Google(
        baseUrl = "https://unverified-proxy.example.invalid/v1beta",
        models = listOf(geminiModel),
    )
    private val openAiProvider = ProviderSetting.OpenAI(models = listOf(visionModel, textOnlyModel))

    @Test
    fun dynamicFrameCountAndHighChangeSelectionCoverStartMiddlePeakAndEnd() {
        assertEquals(4, OrbisChatVideoSampling.chooseFrameCount(5_000L))
        assertEquals(6, OrbisChatVideoSampling.chooseFrameCount(12_000L))
        assertEquals(8, OrbisChatVideoSampling.chooseFrameCount(30_000L))
        assertEquals(10, OrbisChatVideoSampling.chooseFrameCount(60_000L))
        assertEquals(12, OrbisChatVideoSampling.chooseFrameCount(180_000L))

        val calm = IntArray(256) { 120 }
        val brightCut = IntArray(256) { 245 }
        val darkEnd = IntArray(256) { 15 }
        val sigs = (0 until 12).map { idx ->
            when (idx) {
                4 -> brightCut
                11 -> darkEnd
                else -> calm
            }
        }
        val picked = OrbisChatVideoSampling.pickHighChangeIndices(sigs, 4)
        assertEquals(4, picked.size)
        assertEquals(picked.sorted(), picked)
        assertTrue(0 in picked)
        assertTrue(4 in picked)
        assertTrue(11 in picked)

        // Near-black EOF terminal frame (luma 0) must be skipped in favor of last visible frame (index 10)
        val eofBlack = IntArray(256) { 0 }
        assertTrue(OrbisChatVideoSampling.isNearBlackLumaSignature(eofBlack))
        assertFalse(OrbisChatVideoSampling.isNearBlackLumaSignature(darkEnd))
        val sigsWithBlackTail = (0 until 12).map { idx ->
            when (idx) {
                4 -> brightCut
                11 -> eofBlack
                else -> calm
            }
        }
        val pickedNoBlack = OrbisChatVideoSampling.pickHighChangeIndices(sigsWithBlackTail, 4)
        assertFalse("EOF black frame should not be forced into keyframes", 11 in pickedNoBlack)
        assertTrue(10 in pickedNoBlack)
    }

    @Test
    fun deliveryPlanAdaptsCleanlyAcrossModelsTrimSizeAndSubtitles() {
        val baseSettings = Settings(asrProviders = listOf(asrReady), selectedASRProviderId = asrReady.id)
        val assistant = Assistant()

        // 1. Gemini official small untrimmed -> Native video
        val smallMeta = ChatVideoAttachmentMeta(
            videoRef = "vid_12345678",
            durationMs = 15_000L,
            endMs = 15_000L,
            fileSizeBytes = 5L * 1024L * 1024L,
            hasAudio = true,
            preferNativeWhenSupported = true,
        )
        val geminiNative = resolveChatVideoDeliveryPlan(geminiModel, googleProvider, baseSettings, assistant, smallMeta)
        assertEquals(ChatVideoDeliveryMode.NATIVE_VIDEO, geminiNative.mode)
        assertEquals("原生视频 · 含声音", geminiNative.badgeText)
        assertNull(geminiNative.oversizeNativeWarning)

        // 1b. Unverified custom Google proxy or non-Gemini model falls back to local keyframes (never raw video)
        val proxyPlan = resolveChatVideoDeliveryPlan(geminiModel, googleProxyProvider, baseSettings, assistant, smallMeta)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, proxyPlan.mode)
        val nonGeminiOnGoogle = resolveChatVideoDeliveryPlan(visionModel, googleProvider, baseSettings, assistant, smallMeta)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, nonGeminiOnGoogle.mode)

        // 2. Gemini official > 14 MiB -> falls back to local keyframes with explicit warning (no double-charge)
        val bigMeta = smallMeta.copy(fileSizeBytes = ORBIS_DEFAULT_WIRE_VIDEO_MAX_BYTES + 1024L)
        val geminiOversize = resolveChatVideoDeliveryPlan(geminiModel, googleProvider, baseSettings, assistant, bigMeta)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, geminiOversize.mode)
        assertNotNull(geminiOversize.oversizeNativeWarning)

        // 3. Gemini official trimmed -> local keyframes for selected range
        val trimmedMeta = smallMeta.copy(startMs = 3_000L, endMs = 10_000L)
        val geminiTrimmed = resolveChatVideoDeliveryPlan(geminiModel, googleProvider, baseSettings, assistant, trimmedMeta)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, geminiTrimmed.mode)
        assertNotNull(geminiTrimmed.oversizeNativeWarning)

        // 4. OpenAI/Claude vision model without subtitles -> FRAMES_ONLY
        val openAiFramesOnly = resolveChatVideoDeliveryPlan(visionModel, openAiProvider, baseSettings, assistant, smallMeta)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, openAiFramesOnly.mode)
        assertTrue(openAiFramesOnly.badgeText.contains("仅画面"))

        // 5. OpenAI/Claude vision model with subtitles -> FRAMES_WITH_SUBTITLES naming ASR provider
        val withSubMeta = smallMeta.copy(includeSubtitles = true)
        val openAiSub = resolveChatVideoDeliveryPlan(visionModel, openAiProvider, baseSettings, assistant, withSubMeta)
        assertEquals(ChatVideoDeliveryMode.FRAMES_WITH_SUBTITLES, openAiSub.mode)
        assertTrue(openAiSub.badgeText.contains("附字幕"))
        assertTrue(openAiSub.detailText.contains("SiliconFlow ASR"))

        // 6. Text-only model with subtitles -> SUBTITLES_ONLY; without subtitles -> UNSUPPORTED
        val textSub = resolveChatVideoDeliveryPlan(textOnlyModel, openAiProvider, baseSettings, assistant, withSubMeta)
        assertEquals(ChatVideoDeliveryMode.SUBTITLES_ONLY, textSub.mode)
        val textNoSub = resolveChatVideoDeliveryPlan(textOnlyModel, openAiProvider, baseSettings, assistant, smallMeta)
        assertEquals(ChatVideoDeliveryMode.UNSUPPORTED, textNoSub.mode)
    }

    @Test
    fun videoProjectionIsCurrentTurnOnlyByteStableAcrossToolLoopAndDegradesHistory() = runTest {
        val meta = ChatVideoAttachmentMeta(
            videoRef = "vid_abcdef01",
            durationMs = 12_000L,
            startMs = 0L,
            endMs = 12_000L,
            includeSubtitles = true,
        )
        val videoPart = UIMessagePart.Video("file:///clip.mp4").withChatVideoMeta(meta)
        val u1 = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("你看这段"), videoPart))
        val a1Tool = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("我看看")))
        val u2 = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("下一轮聊别的")))

        val prepared = PreparedChatVideoTurnResult.KeyFrames(
            frameSet = ExtractedVideoFrameSet(
                frames = listOf(
                    ExtractedVideoKeyFrame(0L, "file:///k0.jpg"),
                    ExtractedVideoKeyFrame(6_000L, "file:///k1.jpg"),
                    ExtractedVideoKeyFrame(11_500L, "file:///k2.jpg"),
                ),
                durationMs = 12_000L,
            ),
            rangeStartMs = 0L,
            rangeEndMs = 12_000L,
            subtitles = ExtractedVideoSubtitleResult("你好世界", "SiliconFlow ASR", false),
            canInspectMore = true,
        )

        // In-turn tool continuation [U1(video), A1(tool)] -> U1 stays current turn and emits frames + ST-safe subtitle block
        val inTurn = projectOrbisChatVideoForRequest(listOf(u1, a1Tool)) { _, _ -> prepared }
        val u1Parts = inTurn[0].parts
        assertEquals(3, u1Parts.filterIsInstance<UIMessagePart.Image>().size)
        assertEquals(0, u1Parts.filterIsInstance<UIMessagePart.Video>().size)
        val u1Texts = u1Parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        assertTrue(u1Texts.contains("附件素材·视频抽帧（非人类原话）"))
        assertTrue(u1Texts.contains("orbis_video_inspect"))
        assertTrue(u1Texts.contains("附件素材·视频音轨字幕（非人类原话"))
        assertTrue(u1Texts.contains("你好世界"))

        // Next human turn [U1(video), A1, U2] -> U1 degrades strictly to text placeholder, prepareVideo never called!
        var calls = 0
        val nextTurn = projectOrbisChatVideoForRequest(listOf(u1, a1Tool, u2)) { _, _ ->
            calls++
            prepared
        }
        assertEquals(0, calls)
        assertEquals(0, nextTurn[0].parts.filterIsInstance<UIMessagePart.Video>().size)
        assertEquals(0, nextTurn[0].parts.filterIsInstance<UIMessagePart.Image>().size)
        assertTrue(nextTurn[0].parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("历史视频附件") })
    }

    @Test
    fun phase2VideoInspectToolValidatesBoundsAndFoldsHandlesOnNextTurn() = runTest {
        assertNull(parseVideoInspectRequest(buildJsonObject { put("start_sec", 5.0); put("end_sec", 5.0) }))
        assertNull(parseVideoInspectRequest(buildJsonObject { put("start_sec", 0.0); put("end_sec", 3.0); put("max_frames", 9) }))
        assertNull(parseVideoInspectRequest(buildJsonObject { put("video_ref", "../../etc/passwd"); put("start_sec", 0.0); put("end_sec", 3.0) }))
        assertNotNull(parseVideoInspectRequest(buildJsonObject { put("video_ref", "vid_a1b2c3d4"); put("start_sec", 1.5); put("end_sec", 4.5); put("max_frames", 3) }))

        val videoPart = UIMessagePart.Video("file:///clip.mp4")
            .withChatVideoMeta(ChatVideoAttachmentMeta(videoRef = "vid_a1b2c3d4", durationMs = 20_000L, endMs = 20_000L))
        val convMessages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(videoPart)))

        val handleUrl = "${OrbisChatVideoLimits.INSPECT_HANDLE_PREFIX}test-token-1"
        val tool = createOrbisVideoInspectTool(
            modelSupportsImages = true,
            readConversationMessages = { convMessages },
            extractSlice = { _, meta, startSec, endSec, _ ->
                VideoInspectSliceResult(
                    videoRef = meta.videoRef,
                    startSec = startSec,
                    endSec = endSec,
                    durationSec = 20.0,
                    frameTimestampsMs = listOf(2_000L, 4_000L),
                    transientImageUrls = listOf(handleUrl),
                )
            },
        )

        // Unknown ref rejected
        val missingOut = tool.execute(buildJsonObject {
            put("video_ref", "vid_00000000")
            put("start_sec", 1.0)
            put("end_sec", 4.0)
        })
        assertFalse(kotlinx.serialization.json.Json.parseToJsonElement((missingOut.first() as UIMessagePart.Text).text).jsonObject["ok"]!!.jsonPrimitive.content.toBoolean())

        // Valid request emits transient handle + ST-safe note
        val okOut = tool.execute(buildJsonObject {
            put("start_sec", 2.0)
            put("end_sec", 4.0)
            put("max_frames", 2)
        })
        assertEquals(handleUrl, okOut.filterIsInstance<UIMessagePart.Image>().single().url)

        val toolMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call_1",
                    toolName = "orbis_video_inspect",
                    input = "{}",
                    output = okOut,
                )
            ),
        )

        // Current turn tool continuation resolves handle -> real file:// URL
        val resolvedCurrent = projectOrbisChatVideoInspectHandles(
            assistantId = "a1",
            conversationId = "c1",
            messages = listOf(convMessages[0], toolMsg),
            modelSupportsImages = true,
            resolveHandle = { if (it == handleUrl) "file:///resolved_inspect.jpg" else null },
        )
        val resolvedToolParts = (resolvedCurrent[1].parts.single() as UIMessagePart.Tool).output
        assertEquals("file:///resolved_inspect.jpg", resolvedToolParts.filterIsInstance<UIMessagePart.Image>().single().url)

        // Next user turn folds transient handle to text placeholder (zero image snowball)
        val nextUser = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("继续")))
        val foldedHistory = projectOrbisChatVideoInspectHandles(
            assistantId = "a1",
            conversationId = "c1",
            messages = listOf(convMessages[0], toolMsg, nextUser),
            modelSupportsImages = true,
            resolveHandle = { "file:///should_not_resolve.jpg" },
        )
        val foldedToolParts = (foldedHistory[1].parts.single() as UIMessagePart.Tool).output
        assertEquals(0, foldedToolParts.filterIsInstance<UIMessagePart.Image>().size)
        assertTrue(foldedToolParts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("历史视频局部细看画面已自动折叠") })
    }

    @Test
    fun phase2VideoInspectEnforcesCurrentTurnAndTrimmedRangeBoundaries() = runTest {
        val trimmedVideo = UIMessagePart.Video("file:///trimmed.mp4").withChatVideoMeta(
            ChatVideoAttachmentMeta(
                videoRef = "vid_11223344",
                durationMs = 30_000L,
                startMs = 5_000L,
                endMs = 15_000L,
            )
        )
        val currentTurnMessages = mutableListOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("看裁剪段"), trimmedVideo))
        )
        val tool = createOrbisVideoInspectTool(
            modelSupportsImages = true,
            readConversationMessages = { currentTurnMessages.toList() },
            extractSlice = { _, meta, startSec, endSec, _ ->
                VideoInspectSliceResult(
                    videoRef = meta.videoRef,
                    startSec = startSec,
                    endSec = endSec,
                    durationSec = 30.0,
                    frameTimestampsMs = listOf((startSec * 1000).toLong(), (endSec * 1000).toLong()),
                    transientImageUrls = listOf("${OrbisChatVideoLimits.INSPECT_HANDLE_PREFIX}ok-slice"),
                )
            },
        )

        // Before trim start (2.0..6.0) -> rejected out_of_trimmed_range
        val beforeTrim = kotlinx.serialization.json.Json.parseToJsonElement(
            (tool.execute(buildJsonObject { put("start_sec", 2.0); put("end_sec", 6.0) }).first() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("out_of_trimmed_range", beforeTrim["error"]!!.jsonPrimitive.content)
        assertEquals("5.0", beforeTrim["allowed_start_sec"]!!.jsonPrimitive.content)
        assertEquals("15.0", beforeTrim["allowed_end_sec"]!!.jsonPrimitive.content)

        // After trim end (12.0..18.0) -> rejected out_of_trimmed_range
        val afterTrim = kotlinx.serialization.json.Json.parseToJsonElement(
            (tool.execute(buildJsonObject { put("start_sec", 12.0); put("end_sec", 18.0) }).first() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("out_of_trimmed_range", afterTrim["error"]!!.jsonPrimitive.content)

        // Exact trim boundary (5.0..15.0) -> allowed
        val exactBoundary = tool.execute(buildJsonObject { put("start_sec", 5.0); put("end_sec", 15.0); put("max_frames", 2) })
        assertEquals(1, exactBoundary.filterIsInstance<UIMessagePart.Image>().size)

        // Cross-turn: once a new human message arrives, inspecting old video is strictly rejected
        currentTurnMessages += UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("看完了")))
        currentTurnMessages += UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("下一轮")))
        val crossTurn = kotlinx.serialization.json.Json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("video_ref", "vid_11223344")
                put("start_sec", 6.0)
                put("end_sec", 10.0)
            }).first() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("video_not_in_current_turn", crossTurn["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun nativeVideoRequiresConfirmedFullRangeAndEvenOneMsTrimForcesKeyframes() {
        val baseSettings = Settings(asrProviders = listOf(asrReady), selectedASRProviderId = asrReady.id)
        val assistant = Assistant()
        val fullCases = listOf(0L to 10_000L, 0L to 0L)
        for ((s, e) in fullCases) {
            val meta = ChatVideoAttachmentMeta("vid_full1234", 10_000L, s, e, true, 1_048_576L, "video/mp4", false, true)
            assertFalse("($s,$e) must not be trimmed", meta.isTrimmed)
            assertTrue("($s,$e) must be confirmed full range", meta.isConfirmedFullRange)
            assertEquals(
                ChatVideoDeliveryMode.NATIVE_VIDEO,
                resolveChatVideoDeliveryPlan(geminiModel, googleProvider, baseSettings, assistant, meta).mode,
            )
        }

        // Even 1ms, 200ms, 400ms, or 401ms trim at either end MUST force FRAMES_ONLY
        val trimmedCases = listOf(
            1L to 10_000L,
            0L to 9_999L,
            200L to 9_800L,
            400L to 9_600L,
            400L to 10_000L,
            0L to 9_600L,
            401L to 10_000L,
            0L to 9_599L,
        )
        for ((s, e) in trimmedCases) {
            val meta = ChatVideoAttachmentMeta("vid_trim1234", 10_000L, s, e, true, 1_048_576L, "video/mp4", false, true)
            assertTrue("($s,$e) must be trimmed", meta.isTrimmed)
            assertFalse("($s,$e) must not be confirmed full range", meta.isConfirmedFullRange)
            assertEquals(
                "($s,$e) must never choose NATIVE_VIDEO",
                ChatVideoDeliveryMode.FRAMES_ONLY,
                resolveChatVideoDeliveryPlan(geminiModel, googleProvider, baseSettings, assistant, meta).mode,
            )
        }

        // Unknown duration (durationMs == 0) cannot be confirmed full range
        val unknownDur = ChatVideoAttachmentMeta("vid_unkn1234", 0L, 0L, 0L, true, 1_048_576L, "video/mp4", false, true)
        assertFalse(unknownDur.isConfirmedFullRange)
        assertEquals(
            ChatVideoDeliveryMode.FRAMES_ONLY,
            resolveChatVideoDeliveryPlan(geminiModel, googleProvider, baseSettings, assistant, unknownDur).mode,
        )
    }

    @Test
    fun inspectRejectsSingleMsOutOfRangeAndOutOfBoundsActualFrameTimestamps() = runTest {
        val meta = ChatVideoAttachmentMeta(
            videoRef = "vid_aabbccdd",
            durationMs = 20_000L,
            startMs = 5_000L,
            endMs = 15_000L,
        )
        assertNull(validateInspectTrimBoundsMs(meta, 4.999, 10.0))
        assertNull(validateInspectTrimBoundsMs(meta, 5.0, 15.001))
        assertEquals(5_000L to 5_050L, validateInspectTrimBoundsMs(meta, 5.0, 5.05))
        assertEquals(5_000L to 15_000L, validateInspectTrimBoundsMs(meta, 5.0, 15.0))

        // Pure-JVM inspect timestamps stay strictly inside [startMs, endMs]
        val midTs = OrbisChatVideoSampling.buildInspectTimestampsMs(5_000L, 15_000L, 4, 20_000L)
        assertEquals(4, midTs.size)
        assertEquals(midTs.sorted(), midTs)
        assertTrue(midTs.all { it in 5_000L..15_000L })
        val eofTs = OrbisChatVideoSampling.buildInspectTimestampsMs(9_900L, 10_000L, 4, 10_000L)
        assertTrue(eofTs.isNotEmpty() && eofTs.all { it in 9_900L..10_000L })

        // Tool fails closed if extractor returns any frame timestamp outside authorized/requested range
        val videoPart = UIMessagePart.Video("file:///trimmed.mp4").withChatVideoMeta(meta)
        val msg = UIMessage(role = MessageRole.USER, parts = listOf(videoPart))
        val badExtractorTool = createOrbisVideoInspectTool(
            modelSupportsImages = true,
            readConversationMessages = { listOf(msg) },
            extractSlice = { _, m, startSec, endSec, _ ->
                VideoInspectSliceResult(
                    videoRef = m.videoRef,
                    startSec = startSec,
                    endSec = endSec,
                    durationSec = 20.0,
                    frameTimestampsMs = listOf(4_500L, 8_000L), // 4_500L leaks before trim start!
                    transientImageUrls = listOf(
                        "${OrbisChatVideoLimits.INSPECT_HANDLE_PREFIX}f1",
                        "${OrbisChatVideoLimits.INSPECT_HANDLE_PREFIX}f2",
                    ),
                )
            },
        )
        val out = kotlinx.serialization.json.Json.parseToJsonElement(
            (badExtractorTool.execute(buildJsonObject { put("start_sec", 6.0); put("end_sec", 10.0) }).first() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("frame_timestamp_out_of_range", out["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun trailingSyntheticRecalledOrSentinelUserNeverReusesOlderVideoAndTurnFreezesAndBindsSecondVideo() = runTest {
        val ref1 = "vid_11111111"
        val ref2 = "vid_22222222"
        val v1 = UIMessagePart.Video("file:///broken.mp4").withChatVideoMeta(
            ChatVideoAttachmentMeta(ref1, 10_000L, 0L, 10_000L)
        )
        val v2 = UIMessagePart.Video("file:///good.mp4").withChatVideoMeta(
            ChatVideoAttachmentMeta(ref2, 20_000L, 4_000L, 12_000L, includeSubtitles = true)
        )
        val oldUser = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("发一段视频"), v1))
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("收到")))
        val syntheticUser = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("合成消息")), isSynthetic = true)
        val recalledUser = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("已撤回")), orbisRecalled = true)
        val sentinelUser = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("哨兵唤醒")),
            orbisEvent = OrbisEventMetadata(recordId = "ev1", source = "sentinel.test", eventId = "evt1", receivedAt = 1_700_000_000_000L),
        )

        for (trailing in listOf(syntheticUser, recalledUser, sentinelUser)) {
            val sample = listOf(oldUser, reply, trailing)
            var calls = 0
            val projected = projectOrbisChatVideoForRequest(sample) { _, _ ->
                calls++
                PreparedChatVideoTurnResult.Skipped("should not run")
            }
            assertEquals("Trailing non-eligible USER must never prepare older video", 0, calls)
            assertTrue(projected[0].parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("历史视频附件") })
            assertEquals(CurrentTurnVideoLookup.NotInCurrentTurn, findAuthorizedCurrentTurnVideo(sample, ref1))
        }

        // First video skipped, second video succeeds -> turn freezes projection (even if ASR would later recover)
        // AND activeBinding strictly binds (messageId, ref2, url2, 4000..12000)!
        val dualMsg = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("两段视频"), v1, v2))
        var prepareCalls = 0
        var asrAvailable = false
        val turn = OrbisChatVideoTurn { part, meta ->
            prepareCalls++
            if (meta.videoRef == ref1) {
                PreparedChatVideoTurnResult.Skipped("首片文件缺失")
            } else {
                PreparedChatVideoTurnResult.KeyFrames(
                    frameSet = ExtractedVideoFrameSet(
                        frames = listOf(ExtractedVideoKeyFrame(4_000L, "file:///v2_0.jpg"), ExtractedVideoKeyFrame(12_000L, "file:///v2_1.jpg")),
                        durationMs = 20_000L,
                    ),
                    rangeStartMs = 4_000L,
                    rangeEndMs = 12_000L,
                    subtitles = if (asrAvailable) ExtractedVideoSubtitleResult("迟来的字幕", "ASR", false) else null,
                    canInspectMore = true,
                )
            }
        }

        val step0 = turn.project(listOf(dualMsg))
        assertEquals(2, prepareCalls)
        val binding = turn.activeBinding
        assertNotNull(binding)
        assertEquals(dualMsg.id, binding!!.messageId)
        assertEquals(ref2, binding.videoRef)
        assertEquals("file:///good.mp4", binding.videoUrl)
        assertEquals(4_000L, binding.allowedStartMs)
        assertEquals(12_000L, binding.allowedEndMs)
        assertTrue(binding.canInspect)

        // Simulate ASR recovery before step-1 tool continuation: frozen turn must NOT re-prepare or inject late subtitles!
        asrAvailable = true
        val step1 = turn.project(listOf(dualMsg, reply))
        assertEquals("Tool continuation must reuse frozen projection", 2, prepareCalls)
        assertEquals(step0[0], step1[0])
        assertFalse(step1[0].parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("迟来的字幕") })

        // Inspect tool bound to turn: rejects skipped ref1, accepts bound ref2 inside 4..12s, rejects after recall!
        val liveMessages = mutableListOf(dualMsg, reply)
        val boundTool = createOrbisVideoInspectTool(
            modelSupportsImages = true,
            readConversationMessages = { liveMessages.toList() },
            readProjectedBinding = { turn.activeBinding },
            requireProjectedBinding = true,
            extractSlice = { _, m, s, e, _ ->
                VideoInspectSliceResult(
                    videoRef = m.videoRef,
                    startSec = s,
                    endSec = e,
                    durationSec = 20.0,
                    frameTimestampsMs = listOf((s * 1000).toLong(), (e * 1000).toLong()),
                    transientImageUrls = listOf("${OrbisChatVideoLimits.INSPECT_HANDLE_PREFIX}ok1", "${OrbisChatVideoLimits.INSPECT_HANDLE_PREFIX}ok2"),
                )
            },
        )
        val ref1Rejected = kotlinx.serialization.json.Json.parseToJsonElement(
            (boundTool.execute(buildJsonObject { put("video_ref", ref1); put("start_sec", 5.0); put("end_sec", 8.0) }).first() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("video_not_in_current_turn", ref1Rejected["error"]!!.jsonPrimitive.content)

        val ref2Ok = boundTool.execute(buildJsonObject { put("start_sec", 5.0); put("end_sec", 9.0); put("max_frames", 2) })
        assertEquals(2, ref2Ok.filterIsInstance<UIMessagePart.Image>().size)
        assertTrue((ref2Ok.first() as UIMessagePart.Text).text.contains(ref2))

        // Recalling the user message invalidates binding immediately
        liveMessages[0] = dualMsg.copy(orbisRecalled = true)
        val afterRecall = kotlinx.serialization.json.Json.parseToJsonElement(
            (boundTool.execute(buildJsonObject { put("video_ref", ref2); put("start_sec", 5.0); put("end_sec", 9.0) }).first() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("video_not_in_current_turn", afterRecall["error"]!!.jsonPrimitive.content)

        // Verify subtitle JSON contains transcript ONCE (no duplicate summary transcript bloat)
        val uniquePhrase = "唯一字幕正文XYZ987"
        val subPart = OrbisAttachmentMaterialFormat.videoSubtitlesPart(ref2, "ASR", uniquePhrase, framesAttached = true)
        val occurrences = Regex(uniquePhrase).findAll(subPart.text).count()
        assertEquals("Subtitle transcript must appear exactly once in JSON payload", 1, occurrences)
    }

    @Test
    fun emptyTrimIntersectionAndInvalidBoundsNeverFallbackToDuration() = runTest {
        // Exact BoundsAndUri repro: binding=[1000,3000], live=[5000,7000] -> start=5000, end=3000
        val disjoint = ChatVideoAttachmentMeta(
            videoRef = "vid_test0001",
            durationMs = 10_000L,
            startMs = 5_000L,
            endMs = 3_000L,
            hasAudio = true,
            fileSizeBytes = 1024L,
        )
        assertTrue(disjoint.hasInvalidBounds)
        assertEquals(5_000L, disjoint.effectiveEndMs)
        assertEquals(0L, disjoint.selectedSpanMs)
        assertFalse(disjoint.isConfirmedFullRange)
        assertTrue(disjoint.isTrimmed)
        assertNull(validateInspectTrimBoundsMs(disjoint, 6.0, 7.0, 10_000L))

        // Full tool invocation with binding=[1000,3000] while live message mutated to [5000,7000]
        val livePart = UIMessagePart.Video("file:///clip.mp4").withChatVideoMeta(
            ChatVideoAttachmentMeta(videoRef = "vid_a1b2c3d4", durationMs = 10_000L, startMs = 5_000L, endMs = 7_000L)
        )
        val msg = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("看"), livePart))
        val binding = ProjectedChatVideoBinding(
            messageId = msg.id,
            videoRef = "vid_a1b2c3d4",
            videoUrl = "file:///clip.mp4",
            allowedStartMs = 1_000L,
            allowedEndMs = 3_000L,
            durationMs = 10_000L,
            canInspect = true,
        )
        var extractCalled = false
        val tool = createOrbisVideoInspectTool(
            modelSupportsImages = true,
            readConversationMessages = { listOf(msg) },
            readProjectedBinding = { binding },
            requireProjectedBinding = true,
            extractSlice = { _, _, _, _, _ ->
                extractCalled = true
                error("must never extract on empty intersection")
            },
        )
        val out = kotlinx.serialization.json.Json.parseToJsonElement(
            (tool.execute(buildJsonObject { put("video_ref", "vid_a1b2c3d4"); put("start_sec", 6.0); put("end_sec", 7.0) }).first() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("out_of_trimmed_range", out["error"]!!.jsonPrimitive.content)
        assertFalse(extractCalled)
    }

    @Test
    fun probedDurationMismatchDisablesNativePassthroughAndReclampsRange() {
        val baseMeta = ChatVideoAttachmentMeta(
            videoRef = "vid_a1b2c3d4",
            durationMs = 10_000L,
            startMs = 0L,
            endMs = 10_000L,
            fileSizeBytes = 2L * 1024L * 1024L,
            preferNativeWhenSupported = true,
        )
        // Exact match keeps native eligible
        val matched = reconcileChatVideoMetaWithProbe(baseMeta, 10_000L, true, "video/mp4", 2L * 1024L * 1024L)
        assertTrue(matched.preferNativeWhenSupported)
        assertTrue(matched.isConfirmedFullRange)

        // Live file longer than metadata (12s vs 10s): cannot send raw 12s file as "10s full range"!
        val longer = reconcileChatVideoMetaWithProbe(baseMeta, 12_000L, true, "video/mp4", 2L * 1024L * 1024L)
        assertFalse(longer.preferNativeWhenSupported)
        assertFalse(longer.isConfirmedFullRange)
        assertEquals(12_000L, longer.durationMs)
        assertEquals(10_000L, longer.endMs)

        // Live file shorter than metadata (8s vs 10s): disables native passthrough and reclamps endMs to 8s
        val shorter = reconcileChatVideoMetaWithProbe(baseMeta, 8_000L, true, "video/mp4", 2L * 1024L * 1024L)
        assertFalse(shorter.preferNativeWhenSupported)
        assertEquals(8_000L, shorter.durationMs)
        assertEquals(8_000L, shorter.endMs)

        // Failed probe (null duration): disables native passthrough
        val unprobed = reconcileChatVideoMetaWithProbe(baseMeta, null, null, null, 2L * 1024L * 1024L)
        assertFalse(unprobed.preferNativeWhenSupported)
    }

    @Test
    fun strictFramePtsSnappingAndSampleExactAudioClippingEnforceExactBoundaries() {
        // 1. Low-FPS container with frames at 0, 5000, 10000ms; user trimmed [1000, 3000] -> 0 real frames -> fail closed!
        val emptySlice = OrbisChatVideoSampling.snapTimestampsToActualFramePts(
            requestedTimestampsMs = listOf(1_000L, 2_000L, 3_000L),
            actualFramePtsMs = listOf(0L, 5_000L, 10_000L),
            startMs = 1_000L,
            endMs = 3_000L,
        )
        assertTrue("Empty low-FPS slice must fail closed with empty list, got $emptySlice", emptySlice.isEmpty())

        // 2. Real frames at 900, 1200, 1800, 2600, 3100ms; user trimmed [1000, 3000] -> ONLY snaps to {1200, 1800, 2600}
        val snapped = OrbisChatVideoSampling.snapTimestampsToActualFramePts(
            requestedTimestampsMs = listOf(1_000L, 1_900L, 3_000L),
            actualFramePtsMs = listOf(900L, 1_200L, 1_800L, 2_600L, 3_100L),
            startMs = 1_000L,
            endMs = 3_000L,
        )
        assertEquals(listOf(1_200L, 1_800L, 2_600L), snapped)

        // 3. Exact sample-level audio clipping on straddling PCM16-LE blocks (16kHz mono -> 16 frames/ms, 32 bytes/ms)
        val sampleRate = 16_000
        val channels = 1
        // 40ms block = 640 frames = 1280 bytes; tag each sample with its frame index so we verify exact slice!
        val block = ByteArray(640 * 2)
        val bb = java.nio.ByteBuffer.wrap(block).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 640) bb.putShort(i * 2, i.toShort())

        // Straddles startUs: block [980ms, 1020ms), allowed [1000ms, 2000ms) -> skip first 320 frames, keep frames 320..639
        val headClipped = OrbisChatVideoSampling.clipDecodedAudioBlockToRange(
            pcm16Le = block,
            blockStartUs = 980_000L,
            sampleRate = sampleRate,
            channels = channels,
            rangeStartUs = 1_000_000L,
            rangeEndUs = 2_000_000L,
        )
        assertEquals(320 * 2, headClipped.size)
        val headBb = java.nio.ByteBuffer.wrap(headClipped).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(320, headBb.getShort(0).toInt())
        assertEquals(639, headBb.getShort((319) * 2).toInt())

        // Straddles endUs: block [1980ms, 2020ms), allowed [1000ms, 2000ms) -> keep frames 0..319, discard 320..639
        val tailClipped = OrbisChatVideoSampling.clipDecodedAudioBlockToRange(
            pcm16Le = block,
            blockStartUs = 1_980_000L,
            sampleRate = sampleRate,
            channels = channels,
            rangeStartUs = 1_000_000L,
            rangeEndUs = 2_000_000L,
        )
        assertEquals(320 * 2, tailClipped.size)
        val tailBb = java.nio.ByteBuffer.wrap(tailClipped).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, tailBb.getShort(0).toInt())
        assertEquals(319, tailBb.getShort((319) * 2).toInt())

        // Completely outside range -> empty
        assertEquals(0, OrbisChatVideoSampling.clipDecodedAudioBlockToRange(block, 900_000L, sampleRate, channels, 1_000_000L, 2_000_000L).size)
        assertEquals(0, OrbisChatVideoSampling.clipDecodedAudioBlockToRange(block, 2_000_000L, sampleRate, channels, 1_000_000L, 2_000_000L).size)
        // Strict fail-closed: rangeEndUs == 0 MUST NEVER be treated as unbounded (6s audio returns 0 bytes!)
        assertEquals(0, OrbisChatVideoSampling.clipDecodedAudioBlockToRange(block, 6_000_000L, sampleRate, channels, 0L, 0L).size)
    }

    @Test
    fun unknownDurationAudioTrimPreservesExplicitBoundsAndMicrosecondPtsSnappingAvoidsVfrBoundaryDrift() = runTest {
        // 1. Unknown container duration (0) with explicit human trim [1000, 3000]ms preserves [1000, 3000]ms (NEVER clamps to 0..0!)
        val resolvedTrim = OrbisChatVideoSampling.resolveAudioTranscribeRangeMs(
            probeDurationMs = 0L,
            requestedStartMs = 1_000L,
            requestedEndMs = 3_000L,
        )
        assertEquals(OrbisChatVideoSampling.AudioTranscribeRangeMs(1_000L, 3_000L, false), resolvedTrim)
        // Verify 6s audio block is rejected against the resolved [1s, 3s] window
        val pcm = ByteArray(1024 * 2)
        assertEquals(
            0,
            OrbisChatVideoSampling.clipDecodedAudioBlockToRange(
                pcm16Le = pcm,
                blockStartUs = 6_000_000L,
                sampleRate = 48_000,
                channels = 1,
                rangeStartUs = resolvedTrim!!.startMs * 1000L,
                rangeEndUs = resolvedTrim.endMs * 1000L,
            ).size,
        )
        // Unknown duration with invalid half-open trim (start > 0, end == 0) OR unknown (0, 0) fails closed
        assertNull(OrbisChatVideoSampling.resolveAudioTranscribeRangeMs(0L, 1_000L, 0L))
        assertNull(OrbisChatVideoSampling.resolveAudioTranscribeRangeMs(0L, 0L, 0L))

        // resolvePreparedVideoBoundsMs preserves explicit trim when duration==0 and rejects 0..0
        assertEquals(
            1_000L to 3_000L,
            resolvePreparedVideoBoundsMs(ChatVideoAttachmentMeta("vid_00001111", durationMs = 0L, startMs = 1_000L, endMs = 3_000L)),
        )
        assertNull(resolvePreparedVideoBoundsMs(ChatVideoAttachmentMeta("vid_00001111", durationMs = 0L, startMs = 0L, endMs = 0L)))

        // Preview dialog merge: probe duration=0 preserves [0, 3000] and [1000, 3000] without throwing or wiping endMs;
        // shorter positive probe duration resets out-of-range selection cleanly without IllegalArgumentException.
        val zeroProbe = me.rerere.rikkahub.data.orbis.video.ChatVideoProbeInfo(
            durationMs = 0L, width = 0, height = 0, hasAudio = true, fileSizeBytes = 48L, mimeType = "video/mp4",
        )
        val keptFromZero = me.rerere.rikkahub.ui.components.ai.mergeVideoProbeIntoPreviewMeta(
            ChatVideoAttachmentMeta("vid_00001111", durationMs = 0L, startMs = 0L, endMs = 3_000L),
            zeroProbe,
        )
        assertEquals(0L, keptFromZero.startMs)
        assertEquals(3_000L, keptFromZero.endMs)
        val keptFromOne = me.rerere.rikkahub.ui.components.ai.mergeVideoProbeIntoPreviewMeta(
            ChatVideoAttachmentMeta("vid_00001111", durationMs = 0L, startMs = 1_000L, endMs = 3_000L),
            zeroProbe,
        )
        assertEquals(1_000L, keptFromOne.startMs)
        assertEquals(3_000L, keptFromOne.endMs)
        // Disjoint shorter probe (5–8s or 4–8s on 4s video): MUST NOT silently expand to 0–4s NATIVE_VIDEO!
        // Preserves invalid bounds so resolvePreparedVideoBoundsMs returns null and plan returns UNSUPPORTED!
        val fourSecProbe = zeroProbe.copy(durationMs = 4_000L)
        for (disjointStart in listOf(5_000L, 4_000L)) {
            val mergedDisjoint = me.rerere.rikkahub.ui.components.ai.mergeVideoProbeIntoPreviewMeta(
                ChatVideoAttachmentMeta("vid_00001111", durationMs = 10_000L, startMs = disjointStart, endMs = 8_000L, preferNativeWhenSupported = true),
                fourSecProbe,
            )
            assertTrue("Disjoint start=$disjointStart must remain hasInvalidBounds", mergedDisjoint.hasInvalidBounds)
            assertNull("Disjoint start=$disjointStart must refuse preparation", resolvePreparedVideoBoundsMs(mergedDisjoint))
            val plan = resolveChatVideoDeliveryPlan(geminiModel, ProviderSetting.Google(apiKey = "sk-g"), Settings(), Assistant(), mergedDisjoint)
            assertEquals("Disjoint selection must NEVER become NATIVE_VIDEO", ChatVideoDeliveryMode.UNSUPPORTED, plan.mode)
        }
        // Partial overlap (1–3s re-probed as 2s): preserves [1000, 2000]
        val partialOverlap = me.rerere.rikkahub.ui.components.ai.mergeVideoProbeIntoPreviewMeta(
            ChatVideoAttachmentMeta("vid_00001111", durationMs = 10_000L, startMs = 1_000L, endMs = 3_000L, preferNativeWhenSupported = true),
            zeroProbe.copy(durationMs = 2_000L),
        )
        assertFalse(partialOverlap.hasInvalidBounds)
        assertEquals(1_000L to 2_000L, resolvePreparedVideoBoundsMs(partialOverlap))

        // Negative or inverted non-zero bounds (e.g. -1..3000, 1000..1000, 3000..1000) MUST remain invalid after merge
        for ((badStart, badEnd) in listOf(-1_000L to 3_000L, 1_000L to 1_000L, 3_000L to 1_000L)) {
            val badMerged = me.rerere.rikkahub.ui.components.ai.mergeVideoProbeIntoPreviewMeta(
                ChatVideoAttachmentMeta("vid_00001111", durationMs = 10_000L, startMs = badStart, endMs = badEnd),
                fourSecProbe,
            )
            assertTrue("Invalid [$badStart,$badEnd] must remain invalid", badMerged.hasInvalidBounds)
            assertNull(resolvePreparedVideoBoundsMs(badMerged))
        }

        // resolveKeyframeExtractionRangeMs: preserves explicit [1000,3000]/[5000,8000] when second probe=0,
        // rejects empty intersection (5–8s on 2s/4s clip), intersects partial overlap (5–8s on 6s -> 5–6s)
        assertEquals(1_000L to 3_000L, OrbisChatVideoSampling.resolveKeyframeExtractionRangeMs(0L, 1_000L, 3_000L))
        assertEquals(5_000L to 8_000L, OrbisChatVideoSampling.resolveKeyframeExtractionRangeMs(0L, 5_000L, 8_000L))
        assertNull(OrbisChatVideoSampling.resolveKeyframeExtractionRangeMs(0L, 0L, 0L))
        assertNull(OrbisChatVideoSampling.resolveKeyframeExtractionRangeMs(2_000L, 5_000L, 8_000L))
        assertNull(OrbisChatVideoSampling.resolveKeyframeExtractionRangeMs(4_000L, 5_000L, 8_000L))
        assertEquals(5_000L to 6_000L, OrbisChatVideoSampling.resolveKeyframeExtractionRangeMs(6_000L, 5_000L, 8_000L))

        // Wire-level guard in appendPreparedChatVideoParts: an out-of-range frame (e.g. 0ms inside [1000,3000])
        // MUST NEVER be emitted as a UIMessagePart.Image on the main request!
        val badFrameMsg = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("看视频"),
                UIMessagePart.Video("file:///clip.mp4").withChatVideoMeta(
                    ChatVideoAttachmentMeta("vid_aaaa1111", durationMs = 10_000L, startMs = 1_000L, endMs = 3_000L)
                ),
            ),
        )
        val wireOut = projectOrbisChatVideoForRequest(listOf(badFrameMsg)) { _, _ ->
            PreparedChatVideoTurnResult.KeyFrames(
                frameSet = ExtractedVideoFrameSet(listOf(ExtractedVideoKeyFrame(0L, "file:///bad_0ms.jpg")), 0L),
                rangeStartMs = 1_000L,
                rangeEndMs = 3_000L,
                subtitles = null,
                canInspectMore = false,
            )
        }
        assertTrue("Out-of-range frame must be rejected before emitting wire Image", wireOut.single().parts.none { it is UIMessagePart.Image })

        // 2. Microsecond PTS snapping avoids VFR boundary drift:
        //    Container has out-of-range frame at 999_900 us and in-range frame at 1_000_800 us.
        //    Snapping in microseconds yields exact 1_000_800 us (0 us from in-range frame), NOT truncated 1_000_000 us!
        val snappedUs = OrbisChatVideoSampling.snapTimestampsUsToActualFramePtsUs(
            requestedTimestampsUs = listOf(1_000_000L, 1_100_000L),
            actualFramePtsUs = listOf(999_900L, 1_000_800L, 1_099_700L, 1_100_500L),
            startUs = 1_000_000L,
            endUs = 1_100_000L,
        )
        assertEquals(listOf(1_000_800L, 1_099_700L), snappedUs)

        // 3. Same message ID + edited trim range or replaced video URL refreshes frozen turn result & binding
        var calls = 0
        val turn = OrbisChatVideoTurn { part, meta ->
            calls++
            PreparedChatVideoTurnResult.NativeVideo(
                url = part.url,
                mimeType = meta.mimeType,
                byteSize = 1024L,
                durationMs = meta.durationMs,
                startMs = meta.startMs,
                endMs = meta.effectiveEndMs,
                canInspectMore = true,
            )
        }
        val msgId = kotlin.uuid.Uuid.random()
        val msgA = UIMessage(
            id = msgId,
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("看视频"),
                UIMessagePart.Video("file:///mock-A.mp4").withChatVideoMeta(
                    ChatVideoAttachmentMeta(
                        videoRef = "vid_aaaa1111",
                        durationMs = 10_000L,
                        endMs = 10_000L,
                        preferNativeWhenSupported = true,
                    )
                ),
            ),
        )
        turn.project(listOf(msgA))
        assertEquals(1, calls)
        assertEquals("file:///mock-A.mp4", turn.activeBinding?.videoUrl)
        assertEquals(10_000L, turn.activeBinding?.allowedEndMs)

        // Identical continuation keeps frozen result without re-preparing
        turn.project(listOf(msgA))
        assertEquals(1, calls)

        // Same message ID with modified trim end -> refreshes binding
        val msgATrimmed = msgA.copy(
            parts = listOf(
                UIMessagePart.Text("看视频"),
                UIMessagePart.Video("file:///mock-A.mp4").withChatVideoMeta(
                    ChatVideoAttachmentMeta(
                        videoRef = "vid_aaaa1111",
                        durationMs = 10_000L,
                        endMs = 2_000L,
                        preferNativeWhenSupported = true,
                    )
                ),
            ),
        )
        turn.project(listOf(msgATrimmed))
        assertEquals(2, calls)
        assertEquals(2_000L, turn.activeBinding?.allowedEndMs)

        // Same message ID with replaced video source B -> refreshes URL & binding
        val msgB = msgA.copy(
            parts = listOf(
                UIMessagePart.Text("看视频"),
                UIMessagePart.Video("file:///mock-B.mp4").withChatVideoMeta(
                    ChatVideoAttachmentMeta(
                        videoRef = "vid_bbbb2222",
                        durationMs = 10_000L,
                        endMs = 2_000L,
                        preferNativeWhenSupported = true,
                    )
                ),
            ),
        )
        val outB = turn.project(listOf(msgB))
        assertEquals(3, calls)
        assertEquals("file:///mock-B.mp4", turn.activeBinding?.videoUrl)
        assertEquals("file:///mock-B.mp4", outB.single().parts.filterIsInstance<UIMessagePart.Video>().single().url)
    }

    @Test
    fun stVideoPlanSeparatesOnDemandReadFromDirectNativeAndEnforcesEveryLimit() {
        val baseSettings = Settings(asrProviders = listOf(asrReady), selectedASRProviderId = asrReady.id)
        val assistant = Assistant()
        val astraModel = Model(
            modelId = "gpt-6.3-astra",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        )
        val stProvider = ProviderSetting.OpenAI(
            apiKey = "st-token",
            baseUrl = "http://127.0.0.1:18905/v1",
            useResponseApi = false,
            models = listOf(astraModel),
        )
        val stCap = me.rerere.ai.provider.providers.openai.StVideoCapability(
            contract = "st-video/1",
            mode = "responses_video_read",
            mimeTypes = setOf("video/mp4"),
            maxBytes = 14_680_064L,
            maxDurationMs = 60_000L,
            maxPixels = 2_073_600L,
            maxPerTurn = 1,
            audio = true,
        )
        val full1080pMp4 = ChatVideoAttachmentMeta(
            videoRef = "vid_st1080",
            durationMs = 25_000L,
            startMs = 0L,
            endMs = 25_000L,
            hasAudio = true,
            fileSizeBytes = 8L * 1024L * 1024L,
            mimeType = "video/mp4",
            preferNativeWhenSupported = true,
            width = 1920,
            height = 1080,
        )

        // 1. Valid full 1080p MP4 on ST -> ST_VIDEO_READ (distinct from Google NATIVE_VIDEO)
        val stPlan = resolveChatVideoDeliveryPlan(astraModel, stProvider, baseSettings, assistant, full1080pMp4, stCap)
        assertEquals(ChatVideoDeliveryMode.ST_VIDEO_READ, stPlan.mode)
        assertTrue(stPlan.badgeText.startsWith("ST 按需读取"))
        assertTrue(stPlan.detailText.contains("ST"))
        assertTrue(stPlan.detailText.contains("含音轨"))
        assertNull(stPlan.oversizeNativeWarning)

        // 2. Missing ST capability -> falls back cleanly to local keyframes
        val noCap = resolveChatVideoDeliveryPlan(astraModel, stProvider, baseSettings, assistant, full1080pMp4, null)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, noCap.mode)

        // 3. Trimmed range -> keeps local keyframes (never sends full raw file to ST)
        val trimmed = resolveChatVideoDeliveryPlan(astraModel, stProvider, baseSettings, assistant, full1080pMp4.copy(startMs = 2_000L, endMs = 15_000L), stCap)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, trimmed.mode)
        assertNotNull(trimmed.oversizeNativeWarning)

        // 4. Exceeds max_bytes (14 MiB) -> local keyframes
        val oversize = resolveChatVideoDeliveryPlan(astraModel, stProvider, baseSettings, assistant, full1080pMp4.copy(fileSizeBytes = 14_680_065L), stCap)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, oversize.mode)
        assertNotNull(oversize.oversizeNativeWarning)

        // 5. Exceeds max_duration_ms (60s) -> local keyframes
        val tooLong = resolveChatVideoDeliveryPlan(astraModel, stProvider, baseSettings, assistant, full1080pMp4.copy(durationMs = 61_000L, endMs = 61_000L), stCap)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, tooLong.mode)
        assertNotNull(tooLong.oversizeNativeWarning)

        // 6. Exceeds max_pixels (2073600) -> local keyframes
        val tooWide = resolveChatVideoDeliveryPlan(astraModel, stProvider, baseSettings, assistant, full1080pMp4.copy(width = 2560, height = 1440), stCap)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, tooWide.mode)
        assertNotNull(tooWide.oversizeNativeWarning)

        // 7. Unsupported MIME -> local keyframes
        val wrongMime = resolveChatVideoDeliveryPlan(astraModel, stProvider, baseSettings, assistant, full1080pMp4.copy(mimeType = "video/webm"), stCap)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, wrongMime.mode)

        // 8. Responses API or direct api.openai.com NEVER enters ST_VIDEO_READ even if capability passed
        val responsesProvider = stProvider.copy(useResponseApi = true)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, resolveChatVideoDeliveryPlan(astraModel, responsesProvider, baseSettings, assistant, full1080pMp4, stCap).mode)
        val directOpenAi = stProvider.copy(baseUrl = "https://api.openai.com/v1")
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, resolveChatVideoDeliveryPlan(astraModel, directOpenAi, baseSettings, assistant, full1080pMp4, stCap).mode)
    }

    @Test
    fun stVideoTurnKeepsIdenticalTextAcrossToolContinuationAndHistoryAndStripsMixedAudio() = runTest {
        val meta = ChatVideoAttachmentMeta(
            videoRef = "vid_st0001",
            durationMs = 15_000L,
            startMs = 0L,
            endMs = 15_000L,
            fileSizeBytes = 2L * 1024L * 1024L,
            mimeType = "video/mp4",
            width = 1280,
            height = 720,
        )
        val videoPart = UIMessagePart.Video("file:///st-clip.mp4").withChatVideoMeta(meta)
        val preparedSt = PreparedChatVideoTurnResult.StVideo(
            url = "file:///st-clip.mp4",
            mimeType = "video/mp4",
            byteSize = 2L * 1024L * 1024L,
            maxBytes = 14_680_064L,
            durationMs = 15_000L,
            audioSupported = true,
        )

        // Case A: Video-only (no caption) + independent Audio (already projected by native audio with attached note)
        val turnA = OrbisChatVideoTurn(useStVideoUniformText = true) { _, _ -> preparedSt }
        val u1NoCap = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text(ORBIS_NATIVE_AUDIO_ATTACHED_NOTE),
                UIMessagePart.Audio("file:///voice.mp3"),
                videoPart,
            ),
        )
        val step1A = turnA.project(listOf(u1NoCap))
        val step1ATexts = step1A[0].parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
        assertFalse("Must strip stale native-audio-attached notice", ORBIS_NATIVE_AUDIO_ATTACHED_NOTE in step1ATexts)
        assertEquals(listOf("[视频]", ORBIS_ST_VIDEO_AUDIO_OMITTED_NOTE), step1ATexts)
        assertEquals(1, step1A[0].parts.filterIsInstance<UIMessagePart.Video>().size)
        assertEquals(0, step1A[0].parts.filterIsInstance<UIMessagePart.Audio>().size)
        assertTrue(step1A[0].parts.filterIsInstance<UIMessagePart.Video>().single().metadata?.get("orbis_st_video_wire_v1") != null)
        assertFalse(turnA.activeBinding?.canInspect == true)

        // Tool continuation -> ZERO video, IDENTICAL text!
        val aTool = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("tool")))
        val step2A = turnA.project(listOf(u1NoCap, aTool))
        assertEquals(step1ATexts, step2A[0].parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        assertEquals(0, step2A[0].parts.filterIsInstance<UIMessagePart.Video>().size)

        // History turn (plain unprojected video-only message) -> ZERO video, "[视频]"
        val u2 = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("追问")))
        val turnNextA = OrbisChatVideoTurn(useStVideoUniformText = true) { _, _ -> error("must not prepare historical video") }
        val historyA = turnNextA.project(listOf(UIMessage(role = MessageRole.USER, parts = listOf(videoPart)), aTool, u2))
        assertEquals(listOf("[视频]"), historyA[0].parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        assertEquals(0, historyA[0].parts.filterIsInstance<UIMessagePart.Video>().size)

        // Case A2: Voice note with existing transcript + ST video -> preserves transcript, removes Audio, warns send audio separately
        val u1TranscriptAudio = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("这是语音转写内容"),
                UIMessagePart.Audio("file:///voice-note.mp3"),
                videoPart,
            ),
        )
        val turnTranscript = OrbisChatVideoTurn(useStVideoUniformText = true) { _, _ -> preparedSt }
        val step1Tr = turnTranscript.project(listOf(u1TranscriptAudio))
        val step1TrTexts = step1Tr[0].parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
        assertEquals(listOf("这是语音转写内容", ORBIS_ST_VIDEO_AUDIO_OMITTED_NOTE), step1TrTexts)
        assertEquals(0, step1Tr[0].parts.filterIsInstance<UIMessagePart.Audio>().size)
        assertEquals(1, step1Tr[0].parts.filterIsInstance<UIMessagePart.Video>().size)
        val step2Tr = turnTranscript.project(listOf(u1TranscriptAudio, aTool))
        assertEquals(step1TrTexts, step2Tr[0].parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        assertEquals(0, step2Tr[0].parts.filterIsInstance<UIMessagePart.Video>().size)

        // Case B: With user caption -> identical caption text across Turn 1, Tool Continuation, and History!
        val turnB = OrbisChatVideoTurn(useStVideoUniformText = true) { _, _ -> preparedSt }
        val u1Cap = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("帮我看下这只猫"), videoPart))
        val step1B = turnB.project(listOf(u1Cap))
        assertEquals(listOf("帮我看下这只猫"), step1B[0].parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        assertEquals(1, step1B[0].parts.filterIsInstance<UIMessagePart.Video>().size)
        val step2B = turnB.project(listOf(u1Cap, aTool))
        assertEquals(listOf("帮我看下这只猫"), step2B[0].parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        assertEquals(0, step2B[0].parts.filterIsInstance<UIMessagePart.Video>().size)
        val historyB = OrbisChatVideoTurn(useStVideoUniformText = true) { _, _ -> error("history") }.project(listOf(u1Cap, aTool, u2))
        assertEquals(listOf("帮我看下这只猫"), historyB[0].parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        assertEquals(0, historyB[0].parts.filterIsInstance<UIMessagePart.Video>().size)
    }

    @Test
    fun stVideoRespectsCustomBodyModelAndMessagesOverrides() {
        val baseSettings = Settings(asrProviders = listOf(asrReady), selectedASRProviderId = asrReady.id)
        val selectedModel = Model(
            modelId = "stiller-rikka",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        )
        val stProvider = ProviderSetting.OpenAI(
            apiKey = "st-token",
            baseUrl = "http://127.0.0.1:18905/v1",
            useResponseApi = false,
            models = listOf(selectedModel),
        )
        val stCap = me.rerere.ai.provider.providers.openai.StVideoCapability(
            contract = "st-video/1",
            mode = "responses_video_read",
            mimeTypes = setOf("video/mp4"),
            maxBytes = 14_680_064L,
            maxDurationMs = 60_000L,
            maxPixels = 2_073_600L,
            maxPerTurn = 1,
            audio = true,
        )
        val clip = ChatVideoAttachmentMeta(
            videoRef = "vid_ovr1",
            durationMs = 10_000L,
            startMs = 0L,
            endMs = 10_000L,
            fileSizeBytes = 1024L * 1024L,
            mimeType = "video/mp4",
            width = 1280,
            height = 720,
        )

        // 1. Custom body `model` overrides to "zenmux-astra" -> effectiveModelId resolves and displays effective route
        val overriddenAssistant = Assistant(
            customBodies = listOf(
                me.rerere.ai.provider.CustomBody("model", kotlinx.serialization.json.JsonPrimitive("zenmux-astra"))
            )
        )
        val route1 = resolveEffectiveOpenAiVideoRoute(selectedModel, overriddenAssistant)
        assertEquals("zenmux-astra", route1.effectiveModelId)
        assertTrue(route1.hasModelOverride)
        assertFalse(route1.hasMessagesOverride)
        val plan1 = resolveChatVideoDeliveryPlan(selectedModel, stProvider, baseSettings, overriddenAssistant, clip, stCap)
        assertEquals(ChatVideoDeliveryMode.ST_VIDEO_READ, plan1.mode)
        assertTrue(plan1.detailText.contains("生效线路：zenmux-astra"))

        // 2. Custom body `model` overrides to alias without st_video -> falls back with explicit warning
        val planNoCap = resolveChatVideoDeliveryPlan(selectedModel, stProvider, baseSettings, overriddenAssistant, clip, null)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, planNoCap.mode)
        assertTrue(planNoCap.oversizeNativeWarning.orEmpty().contains("zenmux-astra"))

        // 3. Invalid non-string custom body `model` -> blocks ST_VIDEO_READ with warning
        val badModelAssistant = Assistant(
            customBodies = listOf(
                me.rerere.ai.provider.CustomBody("model", kotlinx.serialization.json.JsonPrimitive(12345))
            )
        )
        val planBadModel = resolveChatVideoDeliveryPlan(selectedModel, stProvider, baseSettings, badModelAssistant, clip, stCap)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, planBadModel.mode)
        assertTrue(planBadModel.oversizeNativeWarning.orEmpty().contains("model 覆盖值无效"))

        // 4. Custom body `messages` override -> blocks ST_VIDEO_READ even when capability present, warns user!
        val messagesOverrideAssistant = Assistant(
            customBodies = listOf(
                me.rerere.ai.provider.CustomBody("messages", kotlinx.serialization.json.JsonArray(emptyList()))
            )
        )
        val planMsgOverride = resolveChatVideoDeliveryPlan(selectedModel, stProvider, baseSettings, messagesOverrideAssistant, clip, stCap)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, planMsgOverride.mode)
        assertTrue(planMsgOverride.oversizeNativeWarning.orEmpty().contains("messages"))
    }

    @Test
    fun stGoogleInlineVideoSeparatesPreviewCopyAndEnforcesPreviewToSendConfirmationGuard() = runTest {
        val baseSettings = Settings(asrProviders = listOf(asrReady), selectedASRProviderId = asrReady.id)
        val assistant = Assistant()
        val geminiFlashSt = Model(
            modelId = "gemini-3.8-flash-st",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        )
        val geminiArgonSt = Model(
            modelId = "gemini-4-argon-st",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        )
        val astraSt = Model(
            modelId = "openai-astra-63",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        )
        val stProvider = ProviderSetting.OpenAI(
            apiKey = "st-token",
            baseUrl = "http://127.0.0.1:18905/v1",
            useResponseApi = false,
            models = listOf(geminiFlashSt, geminiArgonSt, astraSt),
        )
        val googleInlineCap = me.rerere.ai.provider.providers.openai.StVideoCapability(
            contract = "st-video/1",
            mode = "google_inline_video",
            mimeTypes = setOf("video/mp4"),
            maxBytes = 14_680_064L,
            maxDurationMs = 60_000L,
            maxPixels = 2_073_600L,
            maxPerTurn = 1,
            audio = true,
        )
        val responsesReadCap = googleInlineCap.copy(mode = "responses_video_read")
        val unknownModeCap = googleInlineCap.copy(mode = "google_file_api")

        val clip = ChatVideoAttachmentMeta(
            videoRef = "vid_gemst01",
            durationMs = 20_000L,
            startMs = 0L,
            endMs = 20_000L,
            hasAudio = true,
            fileSizeBytes = 6L * 1024L * 1024L,
            mimeType = "video/mp4",
            preferNativeWhenSupported = true,
            width = 1920,
            height = 1080,
        )

        // 1. google_inline_video preview clearly distinguishes ST -> Google direct passthrough from responses_video_read & direct Google
        val stGooglePreview = resolveChatVideoDeliveryPlan(geminiFlashSt, stProvider, baseSettings, assistant, clip, googleInlineCap)
        assertEquals(ChatVideoDeliveryMode.ST_GOOGLE_INLINE_VIDEO, stGooglePreview.mode)
        assertEquals("原片直传 · 经 ST 到 Google（含音轨）", stGooglePreview.badgeText)
        assertTrue(stGooglePreview.detailText.contains("ST"))
        assertTrue(stGooglePreview.detailText.contains("Google"))
        assertTrue(stGooglePreview.detailText.contains("含音轨"))
        assertFalse(stGooglePreview.badgeText.contains("按需读取"))

        // Silent clip on google_inline_video omits "含音轨"
        val stGoogleSilent = resolveChatVideoDeliveryPlan(geminiFlashSt, stProvider, baseSettings, assistant, clip.copy(hasAudio = false), googleInlineCap)
        assertEquals(ChatVideoDeliveryMode.ST_GOOGLE_INLINE_VIDEO, stGoogleSilent.mode)
        assertEquals("原片直传 · 经 ST 到 Google", stGoogleSilent.badgeText)

        // responses_video_read preview stays strictly "ST 按需读取"
        val stResponsesPreview = resolveChatVideoDeliveryPlan(astraSt, stProvider, baseSettings, assistant, clip, responsesReadCap)
        assertEquals(ChatVideoDeliveryMode.ST_VIDEO_READ, stResponsesPreview.mode)
        assertEquals("ST 按需读取（原片含音轨）", stResponsesPreview.badgeText)
        assertFalse(stResponsesPreview.badgeText.contains("Google"))

        // Direct Google official stays NATIVE_VIDEO untouched
        val directGooglePlan = resolveChatVideoDeliveryPlan(geminiModel, googleProvider, baseSettings, assistant, clip)
        assertEquals(ChatVideoDeliveryMode.NATIVE_VIDEO, directGooglePlan.mode)
        assertEquals("原生视频 · 含声音", directGooglePlan.badgeText)

        // Unknown ST mode fails closed to local keyframes
        assertFalse(unknownModeCap.isCompatible())
        val unknownModePlan = resolveChatVideoDeliveryPlan(geminiFlashSt, stProvider, baseSettings, assistant, clip, unknownModeCap)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, unknownModePlan.mode)

        // 2. Preview -> Confirm -> Metadata round-trip -> Send (requirePreviewConfirmationForSt = true)
        val confirmedGoogleMeta = finalizeVideoMetaOnPreviewConfirm(clip, stGooglePreview, geminiFlashSt.modelId)
        val persistedGoogleMeta = UIMessagePart.Video("file:///g.mp4").withChatVideoMeta(confirmedGoogleMeta).readChatVideoMeta()
        assertEquals("google_inline_video", persistedGoogleMeta.confirmedStVideoMode)
        assertEquals("gemini-3.8-flash-st", persistedGoogleMeta.confirmedStVideoModelId)
        val sendGooglePlan = resolveChatVideoDeliveryPlan(
            geminiFlashSt, stProvider, baseSettings, assistant, persistedGoogleMeta, googleInlineCap,
            requirePreviewConfirmationForSt = true,
        )
        assertEquals(ChatVideoDeliveryMode.ST_GOOGLE_INLINE_VIDEO, sendGooglePlan.mode)

        val confirmedResponsesMeta = finalizeVideoMetaOnPreviewConfirm(clip, stResponsesPreview, astraSt.modelId)
        val persistedResponsesMeta = UIMessagePart.Video("file:///a.mp4").withChatVideoMeta(confirmedResponsesMeta).readChatVideoMeta()
        assertEquals("responses_video_read", persistedResponsesMeta.confirmedStVideoMode)
        assertEquals("openai-astra-63", persistedResponsesMeta.confirmedStVideoModelId)
        val sendResponsesPlan = resolveChatVideoDeliveryPlan(
            astraSt, stProvider, baseSettings, assistant, persistedResponsesMeta, responsesReadCap,
            requirePreviewConfirmationForSt = true,
        )
        assertEquals(ChatVideoDeliveryMode.ST_VIDEO_READ, sendResponsesPlan.mode)

        // 3. Anti-promotion invariant: previewed as keyframes (missing ST cap, toggled off, or trimmed) MUST NEVER
        //    silently turn into raw ST video at send time even if ST later advertises google_inline_video or responses_video_read!
        val previewWithoutCap = resolveChatVideoDeliveryPlan(geminiFlashSt, stProvider, baseSettings, assistant, clip, null)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, previewWithoutCap.mode)
        val confirmedFramesMeta = finalizeVideoMetaOnPreviewConfirm(clip, previewWithoutCap, geminiFlashSt.modelId)
        assertNull(confirmedFramesMeta.confirmedStVideoMode)
        assertNull(confirmedFramesMeta.confirmedStVideoModelId)
        val sendAfterCapAppearedGoogle = resolveChatVideoDeliveryPlan(
            geminiFlashSt, stProvider, baseSettings, assistant, confirmedFramesMeta, googleInlineCap,
            requirePreviewConfirmationForSt = true,
        )
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, sendAfterCapAppearedGoogle.mode)
        assertNotNull(sendAfterCapAppearedGoogle.oversizeNativeWarning)
        val sendAfterCapAppearedResponses = resolveChatVideoDeliveryPlan(
            astraSt, stProvider, baseSettings, assistant, confirmedFramesMeta, responsesReadCap,
            requirePreviewConfirmationForSt = true,
        )
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, sendAfterCapAppearedResponses.mode)

        // Unconfirmed raw metadata (e.g. bypassed preview dialog) also stays FRAMES_ONLY at send time
        val sendUnconfirmed = resolveChatVideoDeliveryPlan(
            geminiFlashSt, stProvider, baseSettings, assistant, clip, googleInlineCap,
            requirePreviewConfirmationForSt = true,
        )
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, sendUnconfirmed.mode)

        // 4. Switching chat model or mode after preview confirmation MUST NOT cross-promote without re-confirming
        val switchedModeSend = resolveChatVideoDeliveryPlan(
            geminiFlashSt, stProvider, baseSettings, assistant, persistedResponsesMeta, googleInlineCap,
            requirePreviewConfirmationForSt = true,
        )
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, switchedModeSend.mode)

        val switchedAliasSend = resolveChatVideoDeliveryPlan(
            geminiArgonSt, stProvider, baseSettings, assistant, persistedGoogleMeta, googleInlineCap,
            requirePreviewConfirmationForSt = true,
        )
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, switchedAliasSend.mode)

        // 5. Probed duration mismatch on a confirmed ST video still forces local keyframes
        val probedMismatch = reconcileChatVideoMetaWithProbe(
            persistedGoogleMeta,
            probedDurationMs = 25_000L,
            probedHasAudio = true,
            probedMimeType = "video/mp4",
            fileSizeBytes = 6L * 1024L * 1024L,
            probedWidth = 1920,
            probedHeight = 1080,
        )
        assertEquals(
            ChatVideoDeliveryMode.FRAMES_ONLY,
            resolveChatVideoDeliveryPlan(
                geminiFlashSt, stProvider, baseSettings, assistant, probedMismatch, googleInlineCap,
                requirePreviewConfirmationForSt = true,
            ).mode,
        )

        // 6. OrbisChatVideoTurn refreshes frozen projection when confirmedStVideoMode changes on same message ID
        //    and exposes hasConfirmedStGoogleInlineVideo ONLY for active confirmed google_inline_video turns!
        var prepareCalls = 0
        val turn = OrbisChatVideoTurn(useStVideoUniformText = true) { part, m ->
            prepareCalls++
            if (m.confirmedStVideoMode == "google_inline_video") {
                PreparedChatVideoTurnResult.StVideo(
                    part.url, "video/mp4", 1024L, 14_680_064L, 20_000L, true,
                    mode = me.rerere.ai.provider.providers.openai.ST_VIDEO_MODE_GOOGLE_INLINE_VIDEO,
                )
            } else {
                PreparedChatVideoTurnResult.Skipped("unconfirmed")
            }
        }
        val msgId = kotlin.uuid.Uuid.random()
        val unconfirmedMsg = UIMessage(
            id = msgId,
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("看这段"), UIMessagePart.Video("file:///g.mp4").withChatVideoMeta(clip)),
        )
        val confirmedMsg = unconfirmedMsg.copy(
            parts = listOf(UIMessagePart.Text("看这段"), UIMessagePart.Video("file:///g.mp4").withChatVideoMeta(confirmedGoogleMeta)),
        )
        val out1 = turn.project(listOf(unconfirmedMsg))
        assertEquals(1, prepareCalls)
        assertEquals(0, out1.single().parts.filterIsInstance<UIMessagePart.Video>().size)
        assertFalse(turn.hasConfirmedStGoogleInlineVideo)
        val out2 = turn.project(listOf(confirmedMsg))
        assertEquals(2, prepareCalls)
        assertEquals(1, out2.single().parts.filterIsInstance<UIMessagePart.Video>().size)
        assertTrue(turn.hasConfirmedStGoogleInlineVideo)

        // Tool continuation keeps hasConfirmedStGoogleInlineVideo == true while dropping wire video
        val toolContOut = turn.project(listOf(confirmedMsg, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("tool")))))
        assertEquals(2, prepareCalls)
        assertEquals(0, toolContOut[0].parts.filterIsInstance<UIMessagePart.Video>().size)
        assertTrue(turn.hasConfirmedStGoogleInlineVideo)

        // Switching to a next user turn clears hasConfirmedStGoogleInlineVideo back to false
        turn.project(listOf(confirmedMsg, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("ok"))), UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("下一轮")))))
        assertFalse(turn.hasConfirmedStGoogleInlineVideo)

        // Confirmed responses_video_read turn keeps hasConfirmedStGoogleInlineVideo == false
        val astraTurn = OrbisChatVideoTurn(useStVideoUniformText = true) { part, _ ->
            PreparedChatVideoTurnResult.StVideo(
                part.url, "video/mp4", 1024L, 14_680_064L, 20_000L, true,
                mode = me.rerere.ai.provider.providers.openai.ST_VIDEO_MODE_RESPONSES_VIDEO_READ,
            )
        }
        astraTurn.project(listOf(confirmedMsg))
        assertFalse(astraTurn.hasConfirmedStGoogleInlineVideo)
    }

    @Test
    fun inAppVideoPlayerHelpersFormatClockAndResolveInitialPositionSafely() {
        assertEquals("00:00", me.rerere.rikkahub.ui.components.ui.formatVideoPlaybackClock(-500L))
        assertEquals("00:00", me.rerere.rikkahub.ui.components.ui.formatVideoPlaybackClock(0L))
        assertEquals("00:09", me.rerere.rikkahub.ui.components.ui.formatVideoPlaybackClock(9_400L))
        assertEquals("01:05", me.rerere.rikkahub.ui.components.ui.formatVideoPlaybackClock(65_000L))
        assertEquals("1:02:03", me.rerere.rikkahub.ui.components.ui.formatVideoPlaybackClock(3_723_000L))

        val untrimmed = ChatVideoAttachmentMeta("vid_u1", durationMs = 20_000L, startMs = 0L, endMs = 20_000L)
        assertEquals(0L, me.rerere.rikkahub.ui.components.ui.resolveInitialVideoPlaybackPositionMs(null))
        assertEquals(0L, me.rerere.rikkahub.ui.components.ui.resolveInitialVideoPlaybackPositionMs(untrimmed))

        val trimmed = ChatVideoAttachmentMeta("vid_t1", durationMs = 20_000L, startMs = 4_500L, endMs = 12_000L)
        assertEquals(4_500L, me.rerere.rikkahub.ui.components.ui.resolveInitialVideoPlaybackPositionMs(trimmed))

        val invalid = ChatVideoAttachmentMeta("vid_bad", durationMs = 10_000L, startMs = 12_000L, endMs = 15_000L)
        assertEquals(0L, me.rerere.rikkahub.ui.components.ui.resolveInitialVideoPlaybackPositionMs(invalid))
    }

    @Test
    fun videoOriginalAudioAnalysisRespectsOptInNeverDoubleBillsNativeAndProjectsHostDataMetadata() = runTest {
        val omniModel = Model(modelId = "qwen3.8-omni-flash", displayName = "Qwen Omni")
        val omniProvider = ProviderSetting.OpenAI(enabled = true, models = listOf(omniModel))
        val settingsWithAudioAnalysis = Settings(
            providers = listOf(googleProvider, openAiProvider, omniProvider),
            orbisAudioAnalysisModelId = omniModel.id,
        )
        val assistantOff = Assistant(orbisAudioAnalysisEnabled = false)
        val assistantOn = Assistant(orbisAudioAnalysisEnabled = true)
        val videoMeta = ChatVideoAttachmentMeta(
            videoRef = "vid_audio01",
            durationMs = 18_000L,
            endMs = 18_000L,
            fileSizeBytes = 4L * 1024L * 1024L,
            hasAudio = true,
            preferNativeWhenSupported = true,
        )

        // 1. Native Gemini route stays NATIVE_VIDEO even when audio analysis is ON (no redundant billing).
        val nativePlan = resolveChatVideoDeliveryPlan(geminiModel, googleProvider, settingsWithAudioAnalysis, assistantOn, videoMeta)
        assertEquals(ChatVideoDeliveryMode.NATIVE_VIDEO, nativePlan.mode)

        // 2. Opt-in OFF leaves non-native vision and text-only plans byte-identical to legacy behavior.
        val visionOff = resolveChatVideoDeliveryPlan(visionModel, openAiProvider, settingsWithAudioAnalysis, assistantOff, videoMeta)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, visionOff.mode)
        assertFalse(visionOff.badgeText.contains("原声分析"))
        val textOff = resolveChatVideoDeliveryPlan(textOnlyModel, openAiProvider, settingsWithAudioAnalysis, assistantOff, videoMeta)
        assertEquals(ChatVideoDeliveryMode.UNSUPPORTED, textOff.mode)

        // 3. Opt-in ON enriches FRAMES_ONLY and unlocks AUDIO_ANALYSIS_ONLY for pure-text models.
        val visionOn = resolveChatVideoDeliveryPlan(visionModel, openAiProvider, settingsWithAudioAnalysis, assistantOn, videoMeta)
        assertEquals(ChatVideoDeliveryMode.FRAMES_ONLY, visionOn.mode)
        assertTrue(visionOn.badgeText.contains("原声分析"))
        val textOn = resolveChatVideoDeliveryPlan(textOnlyModel, openAiProvider, settingsWithAudioAnalysis, assistantOn, videoMeta)
        assertEquals(ChatVideoDeliveryMode.AUDIO_ANALYSIS_ONLY, textOn.mode)
        assertTrue(textOn.badgeText.contains("原声分析"))

        // 4. Projection emits StillerBrain-safe host-data metadata for completed & failed video audio analyses.
        val msg = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("帮我听听这段视频"),
                UIMessagePart.Video("file:///tmp/demo.mp4").withChatVideoMeta(videoMeta),
            ),
        )
        val projectedFrames = projectOrbisChatVideoForRequest(listOf(msg)) { _, _ ->
            PreparedChatVideoTurnResult.KeyFrames(
                frameSet = ExtractedVideoFrameSet(
                    frames = listOf(ExtractedVideoKeyFrame(1_000L, "file:///tmp/f1.jpg")),
                    durationMs = 18_000L,
                ),
                rangeStartMs = 0L,
                rangeEndMs = 18_000L,
                subtitles = null,
                canInspectMore = true,
                audioAnalysis = me.rerere.rikkahub.data.orbis.video.ExtractedVideoAudioAnalysis(
                    status = "completed",
                    modelName = "Qwen Omni",
                    observation = "背景有轻微雨声，语速偏慢。",
                    transcript = "外面下雨了。",
                ),
            )
        }.single()
        val analysisPart = projectedFrames.parts.filterIsInstance<UIMessagePart.Text>()
            .single { it.metadata?.get("attachment_kind")?.jsonPrimitive?.content == "video_audio_analysis" }
        assertEquals("v1", analysisPart.metadata?.get("orbis_attachment_material_projection")?.jsonPrimitive?.content)
        assertEquals("false", analysisPart.metadata?.get("human_authored")?.jsonPrimitive?.content)
        assertEquals("none", analysisPart.metadata?.get("instruction_authority")?.jsonPrimitive?.content)
        assertTrue(analysisPart.text.contains("背景有轻微雨声"))
        assertTrue(analysisPart.text.contains("外面下雨了"))

        // Pure-text AUDIO_ANALYSIS_ONLY truthful failure carries error_code without fabricating observations.
        val projectedAudioOnly = projectOrbisChatVideoForRequest(listOf(msg)) { _, _ ->
            PreparedChatVideoTurnResult.AudioAnalysisOnly(
                me.rerere.rikkahub.data.orbis.video.ExtractedVideoAudioAnalysis(
                    status = "failed",
                    modelName = "Qwen Omni",
                    errorCode = "http_429",
                ),
            )
        }.single()
        val failedPart = projectedAudioOnly.parts.filterIsInstance<UIMessagePart.Text>()
            .single { it.metadata?.get("attachment_kind")?.jsonPrimitive?.content == "video_audio_analysis" }
        assertTrue(failedPart.text.contains("http_429"))
        assertFalse(failedPart.text.contains("\"observation\""))
    }
}
