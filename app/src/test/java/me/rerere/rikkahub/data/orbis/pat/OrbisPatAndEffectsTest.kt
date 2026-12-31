package me.rerere.rikkahub.data.orbis.pat

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.OrbisPatMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.formatPatDisplayText
import me.rerere.ai.ui.formatPatModelContextLine
import me.rerere.rikkahub.data.ai.ToolRejectedBeforeExecutionException
import me.rerere.rikkahub.data.ai.tools.createOrbisPatTool
import me.rerere.rikkahub.data.ai.transformers.markOrbisEvents
import me.rerere.rikkahub.data.model.OrbisToolFoldingConfig
import me.rerere.rikkahub.data.orbis.agentwork.isToolNameFolded
import me.rerere.rikkahub.data.orbis.sentinel.OrbisWakeupRefusalMode
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId
import java.util.UUID

class OrbisPatAndEffectsTest {

    private val assistantId = UUID.randomUUID().toString()
    private val conversationId = UUID.randomUUID().toString()

    private fun memoryPatStore(): OrbisPatStore {
        var raw: String? = null
        return OrbisPatStore(read = { raw }, write = { raw = it }, lock = Any())
    }

    private fun memoryDecisionStore(): OrbisWakeupDecisionStore {
        var raw: String? = null
        return OrbisWakeupDecisionStore(read = { raw }, write = { raw = it }, lock = Any())
    }

    @Test
    fun effectMatchingEnforcesStrictPriorityAndSingleMatch() {
        assertEquals(30, OrbisPatEffects.ALL.size)
        assertEquals(OrbisPatEffects.ALL.size, OrbisPatEffects.ALL.map { it.id }.distinct().size)

        // Symbol > keyword (even when keyword appears earlier!)
        val m1 = OrbisPatEffects.match("我想你了 💣 晚安")
        assertEquals("bomb", m1?.spec?.id)
        assertEquals("symbol", m1?.matchedBy)

        // First symbol wins when multiple symbols present
        val m2 = OrbisPatEffects.match("给你看 ✨ 和 🎆")
        assertEquals("sparkles", m2?.spec?.id)

        // Built-in keywords work
        assertEquals("star_rain", OrbisPatEffects.match("今天好想你了")?.spec?.id)
        assertEquals("hearts", OrbisPatEffects.match("我也爱你")?.spec?.id)
        assertEquals("moon", OrbisPatEffects.match("早点睡，晚安")?.spec?.id)
        assertEquals("morning_glow", OrbisPatEffects.match("早安呀")?.spec?.id)
        assertEquals("birthday", OrbisPatEffects.match("祝你生日快乐")?.spec?.id)
        assertEquals("hug", OrbisPatEffects.match("来抱抱")?.spec?.id)
        assertEquals("head_pat", OrbisPatEffects.match("给你摸摸头")?.spec?.id)

        // AI custom private keyword overrides built-in keyword, but symbol still beats custom keyword
        val custom = mapOf("小笨蛋" to "sakura", "晚安小橘" to "fireworks")
        assertEquals("sakura", OrbisPatEffects.match("小笨蛋快睡", custom)?.spec?.id)
        assertEquals("fireworks", OrbisPatEffects.match("晚安小橘", custom)?.spec?.id)
        assertEquals("lightning", OrbisPatEffects.match("小笨蛋 ⚡", custom)?.spec?.id)

        // Spring Festival symbols & built-in keywords (including longest-match disambiguation)
        assertEquals("firecracker", OrbisPatEffects.match("劈里啪啦 🧨")?.spec?.id)
        assertEquals("firecracker", OrbisPatEffects.match("门外开始放鞭炮啦")?.spec?.id)
        assertEquals("double_bang", OrbisPatEffects.match("给你点个二踢脚")?.spec?.id)
        assertEquals("double_bang", OrbisPatEffects.match("来个双响炮 💥")?.spec?.id)
        assertEquals("sky_rocket", OrbisPatEffects.match("送你一支窜天猴")?.spec?.id)
        assertEquals("sky_rocket", OrbisPatEffects.match("咻的一声 🚀")?.spec?.id)
        assertEquals("red_packet", OrbisPatEffects.match("恭喜发财，压岁钱来啦")?.spec?.id)
        assertEquals("red_packet", OrbisPatEffects.match("拆个 🧧")?.spec?.id)
        assertEquals("lantern_fest", OrbisPatEffects.match("过年好！新年快乐")?.spec?.id)
        assertEquals("lantern_fest", OrbisPatEffects.match("挂起大红灯笼 🏮")?.spec?.id)
        assertEquals("sparkler", OrbisPatEffects.match("除夕一起点仙女棒")?.spec?.id)
        assertEquals("sparkler", OrbisPatEffects.match("给你点根烟花棒")?.spec?.id)
        assertEquals("fireworks", OrbisPatEffects.match("今晚一起去放烟花")?.spec?.id)

        // AI tool catalog includes all new Spring Festival effects
        assertTrue(OrbisPatEffects.AI_EFFECT_CATALOG_GUIDE.contains("firecracker"))
        assertTrue(OrbisPatEffects.AI_EFFECT_CATALOG_GUIDE.contains("double_bang"))
        assertTrue(OrbisPatEffects.AI_EFFECT_CATALOG_GUIDE.contains("sky_rocket"))
        assertTrue(OrbisPatEffects.AI_EFFECT_CATALOG_GUIDE.contains("red_packet"))
        assertTrue(OrbisPatEffects.AI_EFFECT_CATALOG_GUIDE.contains("lantern_fest"))
        assertTrue(OrbisPatEffects.AI_EFFECT_CATALOG_GUIDE.contains("sparkler"))
    }

    @Test
    fun patDisplayAndModelContextFormattingMatchSpec() {
        val zone = ZoneId.of("Asia/Shanghai")
        val ts = 1_765_634_000_000L
        val aiToHuman = OrbisPatMetadata("p1", "ai", "human", note = "别装睡", suffix = "的头", effectId = "sparkles", effectLabel = "星光", createdAtMs = ts)
        assertEquals("沈止戈拍了拍你的头「别装睡」", formatPatDisplayText(aiToHuman, "沈止戈"))

        val aiToSelf = OrbisPatMetadata("p2", "ai", "ai", note = "清醒点", createdAtMs = ts)
        assertEquals("沈止戈拍了拍自己「清醒点」", formatPatDisplayText(aiToSelf, "沈止戈"))

        val humanToAi = OrbisPatMetadata("p3", "human", "ai", note = "烟花🎆", suffix = "的肩膀", effectId = "fireworks", effectLabel = "烟花", createdAtMs = ts)
        assertEquals("你拍了拍沈止戈的肩膀「烟花🎆」", formatPatDisplayText(humanToAi, "沈止戈"))

        val humanToSelf = OrbisPatMetadata("p4", "human", "human", createdAtMs = ts)
        assertEquals("你拍了拍自己", formatPatDisplayText(humanToSelf, "沈止戈"))

        val ctxHuman = formatPatModelContextLine(humanToAi, "昕昕", zone)
        assertTrue(ctxHuman.contains("昕昕拍了拍你的肩膀「烟花🎆」（带特效：烟花）（human_authored: true）"))

        val ctxAi = formatPatModelContextLine(aiToHuman, "昕昕", zone)
        assertTrue(ctxAi.contains("你拍了拍昕昕的头「别装睡」"))
        assertFalse(ctxAi.contains("带特效"))

        // OrbisEventTransformer preserves pat model context format
        val transformed = markOrbisEvents(
            listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("old")), orbisPat = humanToAi)),
            humanNickname = "昕昕",
        )
        assertTrue(transformed.single().toText().contains("human_authored: true"))
        assertTrue(transformed.single().toText().contains("带特效：烟花"))
    }

    @Test
    fun patToolSupportsActionsCustomKeywordsAndNeverFolds(): Unit = runBlocking {
        // Never foldable even if user folds everything
        val foldAllConfig = OrbisToolFoldingConfig(useDefaultPreset = false, foldedTools = setOf("orbis_pat"))
        assertFalse(isToolNameFolded("orbis_pat", foldAllConfig))

        val store = memoryPatStore()
        val appended = mutableListOf<OrbisPatMetadata>()
        val tool = createOrbisPatTool(
            store = store,
            assistantId = assistantId,
            assistantName = "阿止",
            conversationId = conversationId,
            humanSuffix = { "的头" },
            humanWakeupMode = { OrbisWakeupRefusalMode.CAN_REFUSE },
            appendSilentPat = { appended += it },
        )

        // Set custom keyword and config
        val cfgRes = tool.execute(buildJsonObject {
            put("action", "config")
            put("human_pat_debounce_seconds", 8)
            put("human_pat_resets_silence", true)
            put("pat_counts_for_deadline", false)
            put("custom_keyword_set", buildJsonObject {
                put("keyword", "橘猫")
                put("effect_id", "paw_prints")
            })
        })
        val cfgJson = Json.parseToJsonElement((cfgRes.single() as UIMessagePart.Text).text).jsonObject
        assertEquals("can_refuse", cfgJson["human_wakeup_refusal_mode"]?.jsonPrimitive?.content)
        assertEquals(8, cfgJson["human_pat_debounce_seconds"]?.jsonPrimitive?.int)
        assertEquals("paw_prints", cfgJson["custom_keywords"]?.jsonObject?.get("橘猫")?.jsonPrimitive?.content)

        // Execute pat using custom keyword
        val patRes = tool.execute(buildJsonObject {
            put("action", "pat")
            put("target", "human")
            put("note", "小橘猫醒啦")
        })
        val patJson = Json.parseToJsonElement((patRes.single() as UIMessagePart.Text).text).jsonObject
        assertEquals("paw_prints", patJson["effect_id"]?.jsonPrimitive?.content)
        assertEquals("阿止拍了拍你的头「小橘猫醒啦」", patJson["display_text"]?.jsonPrimitive?.content)
        assertEquals(1, appended.size)

        // Pat-only mode rejects non-pat actions
        val patOnlyTool = createOrbisPatTool(
            store = store,
            assistantId = assistantId,
            assistantName = "阿止",
            conversationId = conversationId,
            humanSuffix = { "" },
            humanWakeupMode = { OrbisWakeupRefusalMode.CAN_REFUSE },
            appendSilentPat = {},
            patOnlyMode = true,
        )
        assertThrows(ToolRejectedBeforeExecutionException::class.java) {
            runBlocking { patOnlyTool.execute(buildJsonObject { put("action", "config") }) }
        }
    }

    @Test
    fun weeklyDecisionSummaryAggregatesThreeColumnsOverLastSevenDays() {
        val store = memoryDecisionStore()
        val now = 1_765_700_000_000L
        val oldMs = now - 10L * 24 * 3_600_000L
        store.record(OrbisWakeupDecisionRecord("e0", assistantId, conversationId, "agreement", null, oldMs, "NO_ACTION"))
        store.record(OrbisWakeupDecisionRecord("e1", assistantId, conversationId, "agreement", null, now - 4_000L, "CONTINUE"))
        store.record(OrbisWakeupDecisionRecord("e2", assistantId, conversationId, "screen_unlock", null, now - 3_000L, "PAT", patTarget = "human", patNote = "早"))
        store.record(OrbisWakeupDecisionRecord("e3", assistantId, conversationId, "human_pat", null, now - 2_000L, "NO_ACTION"))
        store.record(OrbisWakeupDecisionRecord("e4", assistantId, conversationId, "body_drive", null, now - 1_000L, "NO_ACTION"))

        val summary = store.weeklySummary(assistantId, now)
        assertEquals(1, summary.spokeCount)
        assertEquals(1, summary.patCount)
        assertEquals(2, summary.quietCount)
        assertEquals(2, store.consecutiveQuietCount(assistantId, conversationId))
    }

    @Test
    fun chatTimelineFoldsRedundantHumanPatWakeEventCardWhileKeepingPatLine() {
        val patMsg = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("[拍一拍]")),
            orbisPat = OrbisPatMetadata(
                patId = "p-hide",
                actor = "human",
                target = "ai",
                createdAtMs = 1_765_700_000_000L,
            ),
        )
        val wakeEventMsg = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("昕昕刚刚拍了拍你。")),
            orbisEvent = me.rerere.ai.ui.OrbisEventMetadata(
                recordId = "rec-pat-1",
                eventId = "pat:1",
                source = "human_pat.$conversationId",
                occurredAt = 1_765_700_000_500L,
                receivedAt = 1_765_700_000_500L,
            ),
        )
        val replyMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("怎么了？")),
        )
        val nodes = listOf(patMsg, wakeEventMsg, replyMsg).map {
            me.rerere.rikkahub.data.model.MessageNode(messages = listOf(it), selectIndex = 0)
        }
        val visible = me.rerere.rikkahub.ui.pages.chat.orbisCallTimeline(nodes, enabled = true)
        assertEquals(2, visible.size)
        assertNotNull(visible[0].nodes.single().currentMessage.orbisPat)
        assertEquals("怎么了？", visible[1].nodes.single().currentMessage.toText())

        // Selection/export mode still exposes all raw nodes
        val selecting = me.rerere.rikkahub.ui.pages.chat.orbisCallTimeline(nodes, enabled = false)
        assertEquals(3, selecting.size)
    }

    @Test
    fun effectWatermarkEvaluationSkipsHistoricalTextScansAndHandlesAsciiCaseInsensitiveCustomKeywords() {
        // ASCII custom keywords remain case-insensitive while pure CJK matching works fast & exact.
        val custom = mapOf("GoodNight" to "moon", "小橘子" to "sparkles")
        assertEquals("moon", OrbisPatEffects.match("say goodnight soon", custom)?.spec?.id)
        assertEquals("sparkles", OrbisPatEffects.match("吃个小橘子", custom)?.spec?.id)

        // First open (savedWatermark == null): seeds watermark to max timestamp, NEVER invokes readText.
        var readCalls = 0
        val firstItems = listOf(
            OrbisPatEffects.EffectScanItem(timestampMs = 100L, needsTextMatch = true, readText = { readCalls++; "晚安" }),
            OrbisPatEffects.EffectScanItem(timestampMs = 300L, needsTextMatch = true, readText = { readCalls++; "我爱你" }),
        )
        val seeded = OrbisPatEffects.evaluatePendingWatermarkEffect(
            items = firstItems,
            savedWatermark = null,
            effectsEnabled = true,
            reducedMotion = false,
            customKeywords = custom,
            nowMs = 999L,
        )
        assertEquals(300L, seeded.newWatermarkMs)
        assertNull(seeded.effectIdToPlay)
        assertEquals(0, readCalls)

        // Subsequent open / message completion: skips all historical items <= savedWatermark.
        val incrementalItems = listOf(
            OrbisPatEffects.EffectScanItem(timestampMs = 100L, needsTextMatch = true, readText = { readCalls++; "晚安" }),
            OrbisPatEffects.EffectScanItem(timestampMs = 300L, needsTextMatch = true, readText = { readCalls++; "我爱你" }),
            OrbisPatEffects.EffectScanItem(timestampMs = 450L, needsTextMatch = true, readText = { readCalls++; "放烟花啦" }),
        )
        val next = OrbisPatEffects.evaluatePendingWatermarkEffect(
            items = incrementalItems,
            savedWatermark = 300L,
            effectsEnabled = true,
            reducedMotion = false,
            customKeywords = custom,
        )
        assertEquals(450L, next.newWatermarkMs)
        assertEquals("fireworks", next.effectIdToPlay)
        assertEquals(1, readCalls)

        // Disabled effects or reduced motion still advances watermark without scanning text.
        readCalls = 0
        val muted = OrbisPatEffects.evaluatePendingWatermarkEffect(
            items = incrementalItems,
            savedWatermark = 300L,
            effectsEnabled = false,
            reducedMotion = false,
            customKeywords = custom,
        )
        assertEquals(450L, muted.newWatermarkMs)
        assertNull(muted.effectIdToPlay)
        assertEquals(0, readCalls)
    }
}
