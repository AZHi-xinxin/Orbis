package me.rerere.rikkahub.data.orbis.tabletop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.orbis.OrbisEventHistoryReceipt
import me.rerere.rikkahub.data.orbis.OrbisInboxEvent
import me.rerere.rikkahub.data.orbis.OrbisInboxState
import me.rerere.rikkahub.ui.pages.chat.orbisCallTimeline
import me.rerere.rikkahub.ui.pages.chat.orbisGameArchiveTimeline
import me.rerere.rikkahub.ui.pages.orbis.OrbisGatewayBinding
import me.rerere.rikkahub.ui.pages.orbis.parseOrbisGatewayDirectory
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class TabletopArchiveRecoveryTest {
    private val aiId = "11111111-1111-4111-8111-111111111111"
    private val otherAiId = "22222222-2222-4222-8222-222222222222"
    private val convId = "33333333-3333-4333-8333-333333333333"
    private val otherConvId = "44444444-4444-4444-8444-444444444444"
    private val room = "abcdef0123456789abcdef0123456789"
    private val otherRoom = "99999999999999999999999999999999"
    private val sourceTag = "tabletop.$aiId.$convId"

    private fun gameEvent(
        text: String,
        recordId: String,
        eventId: String,
        source: String = sourceTag,
    ) = UIMessage.user(text).copy(orbisEvent = OrbisEventMetadata(recordId, source, eventId, 1000L))

    private fun aiReply(text: String, finished: Boolean = true, tools: List<UIMessagePart.Tool> = emptyList()): UIMessage =
        UIMessage(
            role = MessageRole.ASSISTANT,
            parts = tools + if (text.isNotEmpty()) listOf(UIMessagePart.Text(text)) else emptyList(),
            finishedAt = if (finished) LocalDateTime(2026, 12, 11, 20, 0) else null,
        )

    private fun toolPart(name: String, pending: Boolean = false) = UIMessagePart.Tool(
        toolCallId = "call-$name-${if (pending) "p" else "d"}",
        toolName = name,
        input = "{}",
        output = if (pending) emptyList() else listOf(UIMessagePart.Text("""{"ok":true}""")),
        approvalState = if (pending) ToolApprovalState.Pending else ToolApprovalState.Auto,
    )

    private fun conversationOf(messages: List<UIMessage>, assistant: String = aiId, id: String = convId) = Conversation(
        id = Uuid.parse(id),
        assistantId = Uuid.parse(assistant),
        title = "原窗口",
        messageNodes = messages.map { it.toMessageNode() },
    )

    private fun inboxEnding(
        recordId: String = "rec-end-0",
        state: String = "unknown",
        assistant: String = aiId,
        conversation: String = convId,
        source: String = "tabletop.$assistant.$conversation",
        eventId: String = "$room:ended:12:0",
        receivedAt: Long = 2000L,
        text: String = "【Orbis 谁是卧底结束通知】平民阵营获胜。\n1号 玩家A：平民 · 苹果 · +5分",
    ) = OrbisInboxEvent(
        id = recordId,
        eventId = eventId,
        source = source,
        text = text,
        wake = true,
        assistantId = assistant,
        conversationId = conversation,
        receivedAt = receivedAt,
        state = state,
    )

    private fun toIndex(archive: TabletopArchive) = TabletopArchiveIndex(
        archive.id, archive.assistant, archive.conversation, archive.game, archive.room, archive.created,
        archive.summary.id.toString(), tabletopMessageDigest(archive.summary), archive.summary.toText(),
        archive.source.associate { it.id.toString() to tabletopMessageDigest(it) }, archive.anchorId,
    )

    @Test
    fun stuckUndercoverUnknownEndingRecoversOnceExcludesOnlyRoomTurnsAndKeepsOrdinaryChat() = runTest {
        val beforeChat = UIMessage.user("开局前先聊两句")
        val beforeReply = aiReply("好的，我去玩谁是卧底。")
        val turn1 = gameEvent("【Orbis 谁是卧底回合提醒】第1轮发言", "rec-1", "$room:cycle:1:0")
        val play1 = aiReply("我描述：这东西秋天很常见。", tools = listOf(toolPart("undercover_say")))
        val otherTurn = gameEvent("【Orbis 狼人杀回合提醒】另一局", "rec-other", "$otherRoom:cycle:1:0")
        val otherPlay = aiReply("另一局行动")
        val endNotice = gameEvent("【Orbis 谁是卧底结束通知】平民阵营获胜。", "rec-end-0", "$room:ended:12:0")
        val failedLeaveOnly = aiReply("", finished = false, tools = listOf(toolPart("undercover_leave")))
        val laterHuman = UIMessage.user("刚那局谁是卧底怎么样，帮我总结一下")
        val laterAiProse = aiReply("刚那局平民赢了，我是3号平民。")

        val messages = listOf(beforeChat, beforeReply, turn1, play1, otherTurn, otherPlay, endNotice, failedLeaveOnly, laterHuman, laterAiProse)
        val conv = conversationOf(messages)

        // Confirm Issue #10 precondition: normal gameArchiveSource ignores later ordinary-chat prose summary
        assertNull(gameArchiveSource(messages, room, "rec-end-0", aiId, convId))

        val storedArchives = linkedMapOf<String, TabletopArchive>()
        var modelCalls = 0
        var capturedTranscript = ""

        suspend fun runRecovery(): TabletopArchiveRecoveryOutcome = recoverPendingTabletopArchive(
            assistant = aiId,
            room = room,
            game = "undercover",
            pendingRecordId = "rec-end-0",
            savedConversationId = convId,
            loadInboxState = { OrbisInboxState(events = listOf(inboxEnding(recordId = "rec-end-0", state = "unknown"))) },
            loadConversation = { if (it == convId) conv else null },
            hasExistingArchive = { c -> gameDigest("$aiId:$c:$room") in storedArchives },
            saveExistingEndingSummary = { _, _, _ -> false },
            saveRecoveredSummary = { c, msgs, digests, anchorId, summaryText ->
                val id = gameDigest("$aiId:$c:$room")
                if (id in storedArchives) return@recoverPendingTabletopArchive id
                val liveOwned = tabletopOwnedRoomMessages(msgs, room, aiId, c)
                if (liveOwned.size != digests.size || liveOwned.any { digests[it.id.toString()] != tabletopMessageDigest(it) }) return@recoverPendingTabletopArchive null
                val summaryMsg = UIMessage.assistant(summaryText).copy(id = Uuid.parse(tabletopRecoverySummaryId(id)))
                storedArchives[id] = TabletopArchive(id, aiId, c, room, "undercover", 3000L, summaryMsg, liveOwned, anchorId = anchorId)
                id
            },
            generateSummary = { transcript, game ->
                modelCalls++
                capturedTranscript = transcript
                assertEquals("undercover", game)
                "本局六人纯 AI 谁是卧底已结束，平民阵营获胜，关键行动已整理。"
            },
        )

        val first = runRecovery()
        assertTrue(first is TabletopArchiveRecoveryOutcome.ArchivedRecovered)
        assertEquals(1, modelCalls)
        assertEquals(1, storedArchives.size)
        assertTrue(capturedTranscript.contains("秋天很常见"))
        assertTrue(capturedTranscript.contains("平民阵营获胜"))
        assertFalse("Transcript must never include ordinary chat", capturedTranscript.contains("开局前先聊两句"))
        assertFalse("Transcript must never include later chat", capturedTranscript.contains("刚那局谁是卧底怎么样"))
        assertFalse("Transcript must never include another room", capturedTranscript.contains("另一局行动"))

        val archive = storedArchives.values.single()
        assertEquals(listOf(turn1.id, play1.id, endNotice.id, failedLeaveOnly.id), archive.source.map { it.id })
        assertEquals(failedLeaveOnly.id.toString(), archive.anchorId)

        // Repeated recovery is strictly idempotent: 0 extra model calls, still 1 archive & 1 summary
        val second = runRecovery()
        assertTrue(second is TabletopArchiveRecoveryOutcome.AlreadyArchived)
        assertEquals(1, modelCalls)
        assertEquals(1, storedArchives.size)

        val projected = projectGameArchives(messages, listOf(archive, archive))
        val summaryMessages = projected.filter { it.toText().contains("orbis_game_record") }
        assertEquals(1, summaryMessages.size)
        assertEquals(MessageRole.ASSISTANT, summaryMessages.single().role)
        assertTrue(summaryMessages.single().toText().contains("本局记录已恢复归档"))
        assertEquals(
            listOf(beforeChat.id, beforeReply.id, otherTurn.id, otherPlay.id, summaryMessages.single().id, laterHuman.id, laterAiProse.id),
            projected.map { it.id },
        )

        val index = toIndex(archive)
        val report = gameArchiveProjectionReport(messages, listOf(index))
        assertEquals(messages.size, report["retained_chat_messages"]!!.jsonPrimitive.int)
        assertEquals(4, report["excluded_game_messages"]!!.jsonPrimitive.int)
        assertEquals(2, report["excluded_game_tool_records"]!!.jsonPrimitive.int)
        assertEquals(7, report["after_game_projection_messages"]!!.jsonPrimitive.int)
        assertEquals("ready_to_exclude", report["records"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content)
    }

    @Test
    fun recoveredArchiveDisablesOnBranchBubbleSwitchOrDeleteAndReEnablesOnOriginalBranch() {
        val turn = gameEvent("回合输入", "turn", "$room:cycle:1:0")
        val oldRed = aiReply("旧分支：选择红色")
        val freshBlue = aiReply("新分支：选择蓝色") // Distinct UUID, simulating real branch edit!
        val end = gameEvent("本局结束", "end", "$room:ended:12:0")
        val ordinaryAfter = UIMessage.user("普通聊天")

        val originalBranch = listOf(turn, oldRed, end, ordinaryAfter)
        val archiveId = gameDigest("$aiId:$convId:$room")
        val archive = TabletopArchive(
            id = archiveId,
            assistant = aiId,
            conversation = convId,
            room = room,
            game = "undercover",
            created = 1000L,
            summary = UIMessage.assistant("这局选择了红色").copy(id = Uuid.parse(tabletopRecoverySummaryId(archiveId))),
            source = listOf(turn, oldRed, end),
            anchorId = end.id.toString(),
        )
        val index = toIndex(archive)

        // 1) Original branch -> ready_to_exclude, 1 summary + ordinary chat, 1 card on timeline
        assertEquals("ready_to_exclude", archiveProjectionReason(originalBranch, index))
        val origProjected = projectGameIndexes(originalBranch, listOf(index))
        assertEquals(2, origProjected.size)
        assertTrue(origProjected[0].toText().contains("这局选择了红色"))
        assertEquals(ordinaryAfter.id, origProjected[1].id)
        val origNodes = originalBranch.map { it.toMessageNode() }
        val origTimeline = orbisGameArchiveTimeline(origNodes, orbisCallTimeline(origNodes, true), listOf(index), true)
        assertEquals(1, origTimeline.count { it.gameArchive != null })
        assertEquals(2, origTimeline.size)

        // 2) Switch middle bubble to new-ID "选蓝" -> MUST return source_changed, never fold or mix "选蓝"+"选红"
        val switchedBranch = listOf(turn, freshBlue, end, ordinaryAfter)
        assertEquals("source_changed", archiveProjectionReason(switchedBranch, index))
        val switchedProjected = projectGameIndexes(switchedBranch, listOf(index))
        assertEquals(switchedBranch, switchedProjected)
        assertFalse(switchedProjected.any { it.toText().contains("这局选择了红色") })
        val switchedNodes = switchedBranch.map { it.toMessageNode() }
        val switchedTimeline = orbisGameArchiveTimeline(switchedNodes, orbisCallTimeline(switchedNodes, true), listOf(index), true)
        assertEquals(0, switchedTimeline.count { it.gameArchive != null })
        assertEquals(4, switchedTimeline.size)

        // 3) Delete middle bubble -> MUST return source_changed, never fold
        val deletedBranch = listOf(turn, end, ordinaryAfter)
        assertEquals("source_changed", archiveProjectionReason(deletedBranch, index))
        assertEquals(deletedBranch, projectGameIndexes(deletedBranch, listOf(index)))
        val deletedNodes = deletedBranch.map { it.toMessageNode() }
        val deletedTimeline = orbisGameArchiveTimeline(deletedNodes, orbisCallTimeline(deletedNodes, true), listOf(index), true)
        assertEquals(0, deletedTimeline.count { it.gameArchive != null })
        assertEquals(3, deletedTimeline.size)

        // 4) Extra room retry turn appended -> MUST return source_changed
        val expandedBranch = listOf(turn, oldRed, end, gameEvent("重试", "end1", "$room:ended:12:1"), aiReply("原总结"))
        assertEquals("source_changed", archiveProjectionReason(expandedBranch, index))
        assertEquals(expandedBranch, projectGameIndexes(expandedBranch, listOf(index)))

        // 5) Switch back to original branch -> re-enables cleanly
        assertEquals("ready_to_exclude", archiveProjectionReason(originalBranch, index))
        assertEquals(2, projectGameIndexes(originalBranch, listOf(index)).size)
    }

    @Test
    fun upgradedOfficialArchiveReevaluatesFoldingOnEditBranchSwitchAndDelete() {
        val turn = gameEvent("回合输入", "turn", "$room:cycle:1:0")
        val oldRed = aiReply("旧分支：选择红色")
        val freshBlue = aiReply("新分支：选择蓝色")
        val end0 = gameEvent("旧结束通知", "end0", "$room:ended:12:0")
        val ordinary = UIMessage.user("穿插闲聊")
        val end1 = gameEvent("重试结束通知", "end1", "$room:ended:12:1")
        val officialSummary = aiReply("原助手正式总结：选红获胜。")

        val upgradedBranch = listOf(turn, oldRed, end0, ordinary, end1, officialSummary)
        val archiveId = gameDigest("$aiId:$convId:$room")
        val upgradedArchive = TabletopArchive(
            id = archiveId,
            assistant = aiId,
            conversation = convId,
            room = room,
            game = "undercover",
            created = 2000L,
            summary = officialSummary,
            source = listOf(turn, oldRed, end0, end1),
            anchorId = null,
        )
        val index = toIndex(upgradedArchive)

        // 1) Normal upgraded branch -> ready_to_exclude, folds to 1 card, keeps ordinary + 1 official summary
        assertEquals("ready_to_exclude", archiveProjectionReason(upgradedBranch, index))
        val normalProjected = projectGameIndexes(upgradedBranch, listOf(index))
        assertEquals(listOf(ordinary.id, officialSummary.id), normalProjected.map { it.id })
        val normalNodes = upgradedBranch.map { it.toMessageNode() }
        val normalTimeline = orbisGameArchiveTimeline(normalNodes, orbisCallTimeline(normalNodes, true), listOf(index), true)
        assertEquals(1, normalTimeline.count { it.gameArchive != null })
        assertEquals(2, normalTimeline.size)

        // 2) After upgrade, edit "选红" in-place -> source_changed, stops folding, keeps real official reply
        val editedRed = oldRed.copy(parts = listOf(UIMessagePart.Text("原地改写：选择绿色")))
        val editedBranch = listOf(turn, editedRed, end0, ordinary, end1, officialSummary)
        assertEquals("source_changed", archiveProjectionReason(editedBranch, index))
        assertEquals(editedBranch, projectGameIndexes(editedBranch, listOf(index)))
        val editedNodes = editedBranch.map { it.toMessageNode() }
        assertEquals(0, orbisGameArchiveTimeline(editedNodes, orbisCallTimeline(editedNodes, true), listOf(index), true).count { it.gameArchive != null })

        // 3) After upgrade, switch "选红" to new-ID "选蓝" -> source_changed, stops folding, keeps real official reply
        val switchedBranch = listOf(turn, freshBlue, end0, ordinary, end1, officialSummary)
        assertEquals("source_changed", archiveProjectionReason(switchedBranch, index))
        assertEquals(switchedBranch, projectGameIndexes(switchedBranch, listOf(index)))
        val switchedNodes = switchedBranch.map { it.toMessageNode() }
        assertEquals(0, orbisGameArchiveTimeline(switchedNodes, orbisCallTimeline(switchedNodes, true), listOf(index), true).count { it.gameArchive != null })

        // 4) After upgrade, delete "选红" -> source_changed, stops folding, keeps real official reply
        val deletedBranch = listOf(turn, end0, ordinary, end1, officialSummary)
        assertEquals("source_changed", archiveProjectionReason(deletedBranch, index))
        assertEquals(deletedBranch, projectGameIndexes(deletedBranch, listOf(index)))
        val deletedNodes = deletedBranch.map { it.toMessageNode() }
        assertEquals(0, orbisGameArchiveTimeline(deletedNodes, orbisCallTimeline(deletedNodes, true), listOf(index), true).count { it.gameArchive != null })

        // 5) Switch back to original "选红" branch -> folds cleanly again
        assertEquals("ready_to_exclude", archiveProjectionReason(upgradedBranch, index))
        assertEquals(1, orbisGameArchiveTimeline(normalNodes, orbisCallTimeline(normalNodes, true), listOf(index), true).count { it.gameArchive != null })
    }

    @Test
    fun existingSummaryShortcutAndSourceMatcherRejectForeignMalformedSourcesAndEarlierPendingTools() = runTest {
        // Strict window source validation (with legitimate exact legacy/test format compatibility)
        assertTrue(tabletopSourceMatchesWindow("tabletop.$aiId.$convId", aiId, convId))
        assertTrue(tabletopSourceMatchesWindow("tabletop.ai.chat", "ai", "chat"))
        assertFalse(tabletopSourceMatchesWindow("tabletop.wrong.foreign", aiId, convId))
        assertFalse(tabletopSourceMatchesWindow("tabletop.$aiId.$otherConvId", aiId, convId))
        assertFalse(tabletopSourceMatchesWindow("tabletop.$otherAiId.$convId", aiId, convId))
        assertFalse(tabletopSourceMatchesWindow("tabletop.model-name", aiId, convId))

        val endNotice = gameEvent("【Orbis 谁是卧底结束通知】平民胜", "rec-end-0", "$room:ended:12:0")
        val completedSummary = aiReply("原结束轮已完成总结。")

        // 1) Copied turn from another window + valid ending summary -> shortcut MUST reject!
        val copiedWindowMsgs = listOf(
            gameEvent("复制来的旧轮", "rec-1", "$room:cycle:1:0", source = "tabletop.$aiId.$otherConvId"),
            aiReply("行动"),
            endNotice,
            completedSummary,
        )
        assertNull(gameArchiveSource(copiedWindowMsgs, room, "rec-end-0", aiId, convId))
        val copiedOutcome = recoverPendingTabletopArchive(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", savedConversationId = convId,
            loadInboxState = { OrbisInboxState(events = listOf(inboxEnding(state = "unknown"))) },
            loadConversation = { conversationOf(copiedWindowMsgs) },
            hasExistingArchive = { false },
            saveExistingEndingSummary = { _, _, _ -> fail("Shortcut must reject foreign window turn"); false },
            saveRecoveredSummary = { _, _, _, _, _ -> fail("Must not recover"); null },
            generateSummary = { _, _ -> fail("Must not call model"); "" },
        )
        assertEquals("source_owner_mismatch", (copiedOutcome as TabletopArchiveRecoveryOutcome.Failed).code)

        // 2) Malformed tabletop source on earlier turn + valid ending summary -> shortcut MUST reject!
        val malformedMsgs = listOf(
            gameEvent("异常来源轮", "rec-1", "$room:cycle:1:0", source = "tabletop.wrong.foreign"),
            aiReply("行动"),
            endNotice,
            completedSummary,
        )
        assertNull(gameArchiveSource(malformedMsgs, room, "rec-end-0", aiId, convId))
        val malformedOutcome = recoverPendingTabletopArchive(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", savedConversationId = convId,
            loadInboxState = { OrbisInboxState(events = listOf(inboxEnding(state = "unknown"))) },
            loadConversation = { conversationOf(malformedMsgs) },
            hasExistingArchive = { false },
            saveExistingEndingSummary = { _, _, _ -> fail("Shortcut must reject malformed source"); false },
            saveRecoveredSummary = { _, _, _, _, _ -> fail("Must not recover"); null },
            generateSummary = { _, _ -> fail("Must not call model"); "" },
        )
        assertEquals("source_owner_mismatch", (malformedOutcome as TabletopArchiveRecoveryOutcome.Failed).code)

        // 3) Earlier turn has pending tool approval + valid ending summary -> shortcut MUST reject!
        val earlierPendingToolMsgs = listOf(
            gameEvent("第1轮", "rec-1", "$room:cycle:1:0"),
            aiReply("等待确认", tools = listOf(toolPart("undercover_say", pending = true))),
            endNotice,
            completedSummary,
        )
        assertNull(gameArchiveSource(earlierPendingToolMsgs, room, "rec-end-0", aiId, convId))
        val pendingToolOutcome = recoverPendingTabletopArchive(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", savedConversationId = convId,
            loadInboxState = { OrbisInboxState(events = listOf(inboxEnding(state = "unknown"))) },
            loadConversation = { conversationOf(earlierPendingToolMsgs) },
            hasExistingArchive = { false },
            saveExistingEndingSummary = { _, _, _ -> fail("Shortcut must reject earlier pending tool"); false },
            saveRecoveredSummary = { _, _, _, _, _ -> fail("Must not recover"); null },
            generateSummary = { _, _ -> fail("Must not call model"); "" },
        )
        assertEquals("pending_tool_approval", (pendingToolOutcome as TabletopArchiveRecoveryOutcome.Failed).code)

        // 4) Clean same-window control with completed ending summary -> shortcut succeeds with 0 model calls
        val cleanMsgs = listOf(gameEvent("第1轮", "rec-1", "$room:cycle:1:0"), aiReply("行动"), endNotice, completedSummary)
        var reusedRecord: String? = null
        val cleanOutcome = recoverPendingTabletopArchive(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", savedConversationId = convId,
            loadInboxState = { OrbisInboxState(events = listOf(inboxEnding(state = "unknown"))) },
            loadConversation = { conversationOf(cleanMsgs) },
            hasExistingArchive = { false },
            saveExistingEndingSummary = { _, _, rec -> reusedRecord = rec; true },
            saveRecoveredSummary = { _, _, _, _, _ -> fail("Should reuse existing summary"); null },
            generateSummary = { _, _ -> fail("Should not call model"); "" },
        )
        assertTrue(cleanOutcome is TabletopArchiveRecoveryOutcome.ArchivedExistingSummary)
        assertEquals("rec-end-0", reusedRecord)
    }

    @Test
    fun concurrentEndingRetryDuringManualRecoveryPrefersOriginalSummaryAndKeepsSingleSummaryAndOrdinaryChat() = runTest {
        val beforeChat = UIMessage.user("开局前聊天")
        val turn1 = gameEvent("第1轮提醒", "rec-1", "$room:cycle:1:0")
        val play1 = aiReply("第一轮描述：圆圆的水果")
        val end0 = gameEvent("第1次结束通知", "rec-end-0", "$room:ended:12:0")
        val midOrdinaryHuman = UIMessage.user("刚这局太有趣了")
        val midOrdinaryAi = aiReply("确实，好险！")

        var liveMessages = listOf(beforeChat, turn1, play1, end0, midOrdinaryHuman, midOrdinaryAi)
        var liveInbox = OrbisInboxState(events = listOf(inboxEnding(recordId = "rec-end-0", state = "unknown")))
        val storedArchives = linkedMapOf<String, TabletopArchive>()

        val enteredModel = CompletableDeferred<Unit>()
        val releaseModel = CompletableDeferred<Unit>()

        val job = async {
            recoverPendingTabletopArchive(
                assistant = aiId,
                room = room,
                game = "undercover",
                pendingRecordId = "rec-end-0",
                savedConversationId = convId,
                loadInboxState = { liveInbox },
                loadConversation = { conversationOf(liveMessages) },
                hasExistingArchive = { c -> gameDigest("$aiId:$c:$room") in storedArchives },
                saveExistingEndingSummary = { c, msgs, endingRec ->
                    val pair = gameArchiveSource(msgs, room, endingRec, aiId, c) ?: return@recoverPendingTabletopArchive false
                    val id = gameDigest("$aiId:$c:$room")
                    storedArchives[id] = TabletopArchive(id, aiId, c, room, "undercover", 5000L, pair.second, pair.first)
                    true
                },
                saveRecoveredSummary = { _, _, _, _, _ -> fail("Must prefer newly completed original summary, never save stale recovered archive"); null },
                generateSummary = { _, _ ->
                    enteredModel.complete(Unit)
                    releaseModel.await()
                    "恢复模型生成的第二份摘要（不应落盘）"
                },
            )
        }

        enteredModel.await()
        // While manual recovery model call is in flight, the original assistant's ending retry completes!
        val end1 = gameEvent("重试结束通知", "rec-end-1", "$room:ended:12:1")
        val originalSummary = aiReply("原助手刚完成的正式总结。")
        liveMessages = liveMessages + listOf(end1, originalSummary)
        liveInbox = OrbisInboxState(events = listOf(
            inboxEnding(recordId = "rec-end-0", state = "unknown", receivedAt = 2000L),
            inboxEnding(recordId = "rec-end-1", state = "replied", eventId = "$room:ended:12:1", receivedAt = 4000L),
        ))
        releaseModel.complete(Unit)

        val outcome = job.await()
        assertTrue(outcome is TabletopArchiveRecoveryOutcome.ArchivedExistingSummary)
        assertEquals("rec-end-1", (outcome as TabletopArchiveRecoveryOutcome.ArchivedExistingSummary).endingRecordId)
        assertEquals(1, storedArchives.size)

        val archive = storedArchives.values.single()
        assertNull("Completed original summary produces normal archive", archive.anchorId)
        assertEquals(listOf(turn1.id, play1.id, end0.id, end1.id), archive.source.map { it.id })

        val projected = projectGameArchives(liveMessages, listOf(archive))
        val summaries = projected.filter { it.toText().contains("orbis_game_record") }
        assertEquals("Exactly ONE summary must exist in projected model input", 1, summaries.size)
        assertTrue(summaries.single().toText().contains("原助手刚完成的正式总结"))
        assertFalse(projected.any { it.toText().contains("恢复模型生成的第二份摘要") })
        // Interleaved ordinary chat stays intact!
        assertEquals(listOf(beforeChat.id, midOrdinaryHuman.id, midOrdinaryAi.id, originalSummary.id), projected.map { it.id })
        // Original turns remain queryable
        assertTrue(archive.source.any { it.toText().contains("圆圆的水果") })
    }

    @Test
    fun concurrentActiveOrIncompleteRetryAbortsWhileConcurrentOrdinaryChatStillSucceeds() = runTest {
        val turn1 = gameEvent("第1轮", "rec-1", "$room:cycle:1:0")
        val play1 = aiReply("行动")
        val end0 = gameEvent("结束通知", "rec-end-0", "$room:ended:12:0")

        // 1) New retry starts generating while manual recovery is in flight -> aborts with summary_in_progress
        run {
            var inbox = OrbisInboxState(events = listOf(inboxEnding(recordId = "rec-end-0", state = "unknown")))
            val outcome = recoverPendingTabletopArchive(
                assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", savedConversationId = convId,
                loadInboxState = { inbox },
                loadConversation = { conversationOf(listOf(turn1, play1, end0)) },
                hasExistingArchive = { false }, saveExistingEndingSummary = { _, _, _ -> false },
                saveRecoveredSummary = { _, _, _, _, _ -> fail("must not save"); null },
                generateSummary = { _, _ ->
                    inbox = OrbisInboxState(events = listOf(
                        inboxEnding(recordId = "rec-end-0", state = "unknown", receivedAt = 1000L),
                        inboxEnding(recordId = "rec-end-1", state = "generating", eventId = "$room:ended:12:1", receivedAt = 2000L),
                    ))
                    "摘要"
                },
            )
            assertEquals("summary_in_progress", (outcome as TabletopArchiveRecoveryOutcome.Failed).code)
        }

        // 2) Incomplete retry message arrives for same room without summary -> aborts with source_changed
        run {
            var msgs = listOf(turn1, play1, end0)
            val outcome = recoverPendingTabletopArchive(
                assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", savedConversationId = convId,
                loadInboxState = { OrbisInboxState(events = listOf(inboxEnding(recordId = "rec-end-0", state = "unknown"))) },
                loadConversation = { conversationOf(msgs) },
                hasExistingArchive = { false }, saveExistingEndingSummary = { _, _, _ -> false },
                saveRecoveredSummary = { _, _, _, _, _ -> fail("must not save stale partial"); null },
                generateSummary = { _, _ ->
                    msgs = msgs + gameEvent("重试未完成", "rec-end-1", "$room:ended:12:1")
                    "旧摘要"
                },
            )
            assertEquals("source_changed", (outcome as TabletopArchiveRecoveryOutcome.Failed).code)
        }

        // 3) Ordinary human chat arrives mid-flight -> recovery STILL succeeds and preserves ordinary chat
        run {
            var msgs = listOf(turn1, play1, end0)
            val ordinaryHuman = UIMessage.user("顺便问一句晚饭吃什么")
            val ordinaryAi = aiReply("吃面吧")
            var savedAnchor: String? = null
            val outcome = recoverPendingTabletopArchive(
                assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", savedConversationId = convId,
                loadInboxState = { OrbisInboxState(events = listOf(inboxEnding(recordId = "rec-end-0", state = "unknown"))) },
                loadConversation = { conversationOf(msgs) },
                hasExistingArchive = { false }, saveExistingEndingSummary = { _, _, _ -> false },
                saveRecoveredSummary = { c, liveMsgs, digests, anchor, _ ->
                    val liveOwned = tabletopOwnedRoomMessages(liveMsgs, room, aiId, c)
                    assertEquals(3, liveOwned.size)
                    assertEquals(digests.keys, liveOwned.map { it.id.toString() }.toSet())
                    savedAnchor = anchor
                    gameDigest("$aiId:$c:$room")
                },
                generateSummary = { _, _ ->
                    msgs = msgs + listOf(ordinaryHuman, ordinaryAi)
                    "恢复摘要"
                },
            )
            assertTrue(outcome is TabletopArchiveRecoveryOutcome.ArchivedRecovered)
            assertEquals(end0.id.toString(), savedAnchor)
        }
    }

    @Test
    fun recoverySummaryRequestRoutesStDirectoryBindingAndPreUpgradeConfigsToAuxiliaryAndControlsZeroAuxAndOrdinary() = runTest {
        val assistantUuid = Uuid.parse(aiId)
        val oldModel = Model(modelId = "route-old", displayName = "旧路线", type = ModelType.CHAT)
        val rawStDirectoryJson = """
            {
              "object": "list",
              "data": [
                {"id": "stiller-rikka", "owned_by": "stiller-gateway"},
                {"id": "stiller-rikka--auxiliary-no-memory", "owned_by": "stiller-gateway"}
              ],
              "execution_profiles": [],
              "input_origin_contract": "st-input-origin/1",
              "busy_wait_contract": "st-busy-before-generation/1"
            }
        """.trimIndent()
        val initialProvider = ProviderSetting.OpenAI(
            name = "ST Gateway",
            enabled = true,
            apiKey = "sk-test",
            baseUrl = "http://127.0.0.1:18905/v1",
            models = listOf(oldModel),
        )
        val initialAssistant = Assistant(id = assistantUuid, name = "阿止", chatModelId = oldModel.id)
        val initialSettings = Settings(
            assistantId = assistantUuid,
            providers = listOf(initialProvider),
            assistants = listOf(initialAssistant),
            chatModelId = oldModel.id,
        )

        // 1) Real ST directory binding flow: parseOrbisGatewayDirectory -> OrbisGatewayBinding.apply
        //    Notice saved provider.models has ZERO local --auxiliary-no-memory entries!
        val selectable = parseOrbisGatewayDirectory(rawStDirectoryJson)
        assertEquals(listOf("stiller-rikka"), selectable)
        val boundSettings = OrbisGatewayBinding(initialAssistant, initialProvider, selectable)
            .apply(initialSettings, "stiller-rikka")
        val boundProvider = boundSettings.providers.single() as ProviderSetting.OpenAI
        assertEquals(listOf("route-old", "stiller-rikka"), boundProvider.models.map { it.modelId })
        assertTrue("Real ST binding does not save local auxiliary entries", boundProvider.models.none { it.modelId.endsWith("--auxiliary-no-memory") })

        // Poison the bound main model with main-chat overrides to prove stripping works too
        val poisonedMain = boundProvider.models.single { it.modelId == "stiller-rikka" }.copy(
            tools = setOf(BuiltInTools.Search),
            customHeaders = listOf(
                CustomHeader("X-ST-Thread-Id", "main-thread"),
                CustomHeader("X-Session-Id", "main-session"),
            ),
            customBodies = listOf(
                CustomBody("model", JsonPrimitive("hijacked-model")),
                CustomBody("messages", JsonArray(listOf(buildJsonObject { put("role", "user"); put("content", "hijacked") }))),
                CustomBody("tools", JsonArray(listOf(buildJsonObject { put("type", "function") }))),
            ),
        )
        val boundPoisonedSettings = boundSettings.copy(
            providers = listOf(boundProvider.copy(models = listOf(oldModel, poisonedMain)))
        )

        val liveStDirectory = parseTabletopModelDirectory(rawStDirectoryJson)
        assertTrue(liveStDirectory.isStillerGateway)
        val stReq = prepareTabletopRecoverySummaryRequest(aiId, "游戏记录正文", "undercover", boundPoisonedSettings) { liveStDirectory }
        assertTrue(stReq.auxiliaryRouted)
        assertEquals("stiller-rikka--auxiliary-no-memory", stReq.params.model.modelId)
        assertTrue(stReq.params.model.tools.isEmpty())
        assertTrue(stReq.params.model.customBodies.isEmpty())
        assertTrue(stReq.params.model.customHeaders.isEmpty())
        assertTrue(stReq.params.tools.isEmpty())
        assertTrue(stReq.params.customBody.isEmpty())
        assertTrue(stReq.params.customHeaders.isEmpty())
        assertNull(stReq.params.sessionId)
        assertNull(stReq.params.orbisConversationId)
        assertEquals(0, stReq.params.maxAutomaticContinuations)
        assertEquals(2, stReq.messages.size)
        assertTrue(stReq.messages[1].toText().contains("谁是卧底"))

        // 2) Control: ST gateway with ZERO --auxiliary-no-memory entries (detected via owned_by / ST contracts) MUST refuse!
        val zeroAuxStDir = parseTabletopModelDirectory(
            """{"object":"list","data":[{"id":"stiller-rikka","owned_by":"stiller-gateway"}],"input_origin_contract":"st-input-origin/1"}"""
        )
        assertTrue(zeroAuxStDir.isStillerGateway)
        val zeroAuxErr = runCatching {
            prepareTabletopRecoverySummaryRequest(aiId, "游戏记录正文", "undercover", boundSettings) { zeroAuxStDir }
        }.exceptionOrNull()
        assertTrue("Zero-aux ST gateway must be rejected", zeroAuxErr is IllegalStateException)
        assertTrue(zeroAuxErr!!.message.orEmpty().contains("独立无记忆辅助线路"))

        val ownerOnlyZeroAuxStDir = parseTabletopModelDirectory(
            """{"data":[{"id":"stiller-rikka","owned_by":"stiller-gateway"}]}"""
        )
        assertTrue(ownerOnlyZeroAuxStDir.isStillerGateway)
        assertTrue(
            runCatching {
                prepareTabletopRecoverySummaryRequest(aiId, "游戏记录正文", "undercover", boundSettings) { ownerOnlyZeroAuxStDir }
            }.isFailure
        )

        // 3) Control: ST gateway advertising only unrelated --auxiliary-no-memory alias MUST refuse!
        val unrelatedAuxDir = parseTabletopModelDirectory(
            """{"data":[{"id":"stiller-rikka","owned_by":"stiller-gateway"},{"id":"other-model--auxiliary-no-memory","owned_by":"stiller-auxiliary-no-memory"}]}"""
        )
        assertTrue(
            runCatching {
                prepareTabletopRecoverySummaryRequest(aiId, "游戏记录正文", "undercover", boundSettings) { unrelatedAuxDir }
            }.isFailure
        )

        // 4) Control: Directory fetch failure on OpenAI endpoint MUST refuse (never fall back to ST main model)!
        val fetchErr = runCatching {
            prepareTabletopRecoverySummaryRequest(aiId, "游戏记录正文", "undercover", boundSettings) {
                throw java.io.IOException("network_down")
            }
        }.exceptionOrNull()
        assertTrue(fetchErr is IllegalStateException)
        assertTrue(fetchErr!!.message.orEmpty().contains("模型目录"))

        // 5) Control: Explicitly configured ordinary OpenAI-compatible provider stays usable & clean!
        val ordinaryModel = Model(
            modelId = "deepseek-chat",
            displayName = "DeepSeek",
            type = ModelType.CHAT,
            customBodies = listOf(CustomBody("model", JsonPrimitive("wrong")), CustomBody("tools", JsonArray(emptyList()))),
            customHeaders = listOf(CustomHeader("X-Session-Id", "s1")),
        )
        val ordinaryProvider = ProviderSetting.OpenAI(
            name = "DeepSeek",
            enabled = true,
            apiKey = "sk-ds",
            baseUrl = "https://api.deepseek.com/v1",
            models = listOf(ordinaryModel),
        )
        val settingsOrdinary = Settings(
            providers = listOf(ordinaryProvider),
            assistants = listOf(Assistant(id = assistantUuid, name = "普通助手", chatModelId = ordinaryModel.id)),
            orbisVoiceArchiveModelId = ordinaryModel.id,
        )
        val ordinaryDir = parseTabletopModelDirectory("""{"object":"list","data":[{"id":"deepseek-chat","owned_by":"deepseek"}]}""")
        assertFalse(ordinaryDir.isStillerGateway)
        val ordReq = prepareTabletopRecoverySummaryRequest(aiId, "游戏记录正文", "undercover", settingsOrdinary) { ordinaryDir }
        assertFalse(ordReq.auxiliaryRouted)
        assertEquals("deepseek-chat", ordReq.params.model.modelId)
        assertTrue(ordReq.params.customBody.isEmpty())
        assertTrue(ordReq.params.customHeaders.isEmpty())
        assertTrue(ordReq.params.tools.isEmpty())

        // 6) Control: Non-OpenAI official Google provider stays usable without OpenAI /models discovery
        val googleModel = Model(modelId = "gemini-2.5-flash", displayName = "Gemini", type = ModelType.CHAT)
        val googleProvider = ProviderSetting.Google(name = "Google", enabled = true, apiKey = "sk-g", models = listOf(googleModel))
        val settingsGoogle = Settings(
            providers = listOf(googleProvider),
            assistants = listOf(Assistant(id = assistantUuid, name = "官方直连", chatModelId = googleModel.id)),
            orbisVoiceArchiveModelId = googleModel.id,
        )
        val googleReq = prepareTabletopRecoverySummaryRequest(aiId, "游戏记录正文", "undercover", settingsGoogle) {
            fail("Non-OpenAI official provider must not require OpenAI /models discovery")
            ordinaryDir
        }
        assertFalse(googleReq.auxiliaryRouted)
        assertEquals("gemini-2.5-flash", googleReq.params.model.modelId)
    }

    @Test
    fun stuckUnknownEndingMissingFromBranchUsesHostInboxEndingEvidenceAndAnchorsAtLastOwnedTurn() = runTest {
        val turn1 = gameEvent("【Orbis 谁是卧底回合提醒】第1轮", "rec-1", "$room:cycle:1:0")
        val play1 = aiReply("我的描述是红色的水果。")
        val laterHuman = UIMessage.user("怎么卡住了")
        val messages = listOf(turn1, play1, laterHuman)
        val conv = conversationOf(messages)
        val stored = linkedMapOf<String, TabletopArchive>()
        var seenTranscript = ""

        val outcome = recoverPendingTabletopArchive(
            assistant = aiId,
            room = room,
            game = "undercover",
            pendingRecordId = "rec-end-0",
            savedConversationId = convId,
            loadInboxState = { OrbisInboxState(historyReceipts = listOf(OrbisEventHistoryReceipt(inboxEnding(state = "unknown"), "hash"))) },
            loadConversation = { if (it == convId) conv else null },
            hasExistingArchive = { false },
            saveExistingEndingSummary = { _, _, _ -> false },
            saveRecoveredSummary = { c, msgs, digests, anchorId, text ->
                val id = gameDigest("$aiId:$c:$room")
                stored[id] = TabletopArchive(id, aiId, c, room, "undercover", 1L, UIMessage.assistant(text).copy(id = Uuid.parse(tabletopRecoverySummaryId(id))), msgs.filter { it.id.toString() in digests }, anchorId)
                id
            },
            generateSummary = { transcript, _ -> seenTranscript = transcript; "恢复摘要：平民获胜。" },
        )

        assertTrue(outcome is TabletopArchiveRecoveryOutcome.ArchivedRecovered)
        assertTrue("Host inbox ending text should supply final outcome to summary", seenTranscript.contains("平民阵营获胜"))
        val archive = stored.values.single()
        assertEquals(listOf(turn1.id, play1.id), archive.source.map { it.id })
        assertEquals(play1.id.toString(), archive.anchorId)
        val projected = projectGameArchives(messages, listOf(archive))
        assertEquals(2, projected.size)
        assertEquals(laterHuman.id, projected.last().id)
        assertTrue(projected.first().toText().contains("恢复摘要：平民获胜。"))
    }

    @Test
    fun ownershipWindowActiveRoomAndNormalEndingControlsWorkCleanly() = runTest {
        val turn1 = gameEvent("【Orbis 谁是卧底回合提醒】", "rec-1", "$room:cycle:1:0")
        val play1 = aiReply("行动")
        val endNotice = gameEvent("【Orbis 谁是卧底结束通知】", "rec-end-0", "$room:ended:12:0")
        val validMessages = listOf(turn1, play1, endNotice)

        val wrongOwner = recoverPendingTabletopArchive(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", savedConversationId = convId,
            loadInboxState = { OrbisInboxState(events = listOf(inboxEnding(state = "unknown"))) },
            loadConversation = { conversationOf(validMessages, assistant = otherAiId, id = convId) },
            hasExistingArchive = { false }, saveExistingEndingSummary = { _, _, _ -> false },
            saveRecoveredSummary = { _, _, _, _, _ -> fail("must not save"); null },
            generateSummary = { _, _ -> fail("must not call model"); "" },
        )
        assertEquals("window_owner_mismatch", (wrongOwner as TabletopArchiveRecoveryOutcome.Failed).code)

        val wrongSourceWindow = recoverPendingTabletopArchive(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", savedConversationId = convId,
            loadInboxState = { OrbisInboxState(events = listOf(inboxEnding(state = "unknown", conversation = convId, source = "tabletop.$aiId.$otherConvId"))) },
            loadConversation = { conversationOf(validMessages) },
            hasExistingArchive = { false }, saveExistingEndingSummary = { _, _, _ -> false },
            saveRecoveredSummary = { _, _, _, _, _ -> fail("must not save"); null },
            generateSummary = { _, _ -> fail("must not call model"); "" },
        )
        assertEquals("window_owner_mismatch", (wrongSourceWindow as TabletopArchiveRecoveryOutcome.Failed).code)

        val inFlight = recoverPendingTabletopArchive(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", savedConversationId = convId,
            loadInboxState = { OrbisInboxState(events = listOf(inboxEnding(state = "generating"))) },
            loadConversation = { conversationOf(validMessages) },
            hasExistingArchive = { false }, saveExistingEndingSummary = { _, _, _ -> false },
            saveRecoveredSummary = { _, _, _, _, _ -> fail("must not save"); null },
            generateSummary = { _, _ -> fail("must not call model"); "" },
        )
        assertEquals("summary_in_progress", (inFlight as TabletopArchiveRecoveryOutcome.Failed).code)

        val inProgress = recoverPendingTabletopArchive(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = null, savedConversationId = convId,
            loadInboxState = { OrbisInboxState() },
            loadConversation = { conversationOf(listOf(turn1, play1)) },
            hasExistingArchive = { false }, saveExistingEndingSummary = { _, _, _ -> false },
            saveRecoveredSummary = { _, _, _, _, _ -> fail("must not save"); null },
            generateSummary = { _, _ -> fail("must not call model"); "" },
            isActivePlayingRoom = { true },
        )
        assertEquals("game_in_progress", (inProgress as TabletopArchiveRecoveryOutcome.Failed).code)

        // Preferred ending event selects replied retry over stale unknown + normal ending still works
        val staleUnknown = inboxEnding(recordId = "rec-0", state = "unknown", eventId = "$room:ended:12:0", receivedAt = 1000L)
        val repliedRetry = inboxEnding(recordId = "rec-1", state = "replied", eventId = "$room:ended:12:1", receivedAt = 2000L)
        assertEquals("rec-1", tabletopPreferredEndingEvent(OrbisInboxState(events = listOf(staleUnknown, repliedRetry)), aiId, room, "rec-0")?.id)

        val endNormal = gameEvent("【Orbis 谁是卧底结束通知】平民胜", "rec-end-1", "$room:ended:12:1")
        val summary = aiReply("平民险胜，大家都玩得很开心。")
        val normalMsgs = listOf(turn1, play1, endNormal, summary)
        val (source, chosenSummary) = checkNotNull(gameArchiveSource(normalMsgs, room, "rec-end-1", aiId, convId))
        assertEquals(listOf(turn1, play1, endNormal), source)
        assertEquals(summary, chosenSummary)
        val normalArchive = TabletopArchive(gameDigest("$aiId:$convId:$room"), aiId, convId, room, "undercover", 3000L, chosenSummary, source)
        val projected = projectGameArchives(normalMsgs, listOf(normalArchive))
        assertEquals(listOf(summary.id), projected.map { it.id })
        assertTrue(projected.single().toText().contains("orbis_game_record"))
    }

    @Test
    fun assistantPendingReadAndSubmitSummarySupportsPaginationIdempotencyAndRejectsTampering() = runTest {
        val beforeChat = UIMessage.user("局前普通聊天")
        val turn1 = gameEvent("【Orbis 谁是卧底回合提醒】第1轮", "rec-1", "$room:cycle:1:0")
        val play1 = aiReply("我的描述：甜脆苹果🙂🙂！", tools = listOf(toolPart("undercover_say")))
        val endNotice = gameEvent("【Orbis 谁是卧底结束通知】平民阵营获胜。", "rec-end-0", "$room:ended:12:0")
        val afterChat = UIMessage.user("局后普通聊天")
        val messages = listOf(beforeChat, turn1, play1, endNotice, afterChat)
        val conv = conversationOf(messages)
        val inbox = OrbisInboxState(events = listOf(inboxEnding(recordId = "rec-end-0", state = "unknown")))

        val stored = linkedMapOf<String, TabletopArchive>()
        var writes = 0
        fun findIdx(c: String): TabletopArchiveIndex? = stored[gameDigest("$aiId:$c:$room")]?.let { a ->
            TabletopArchiveIndex(
                a.id, a.assistant, a.conversation, a.game, a.room, a.created,
                a.summary.id.toString(), tabletopMessageDigest(a.summary), a.summary.toText(),
                a.source.associate { it.id.toString() to tabletopMessageDigest(it) }, a.anchorId,
                archiveKind = a.archiveKind, submitRequestId = a.submitRequestId, sourceDigest = a.sourceDigest,
            )
        }

        // Paginate across full transcript including astral emoji without breaking surrogate pairs
        var offset = 0
        val reconstructed = StringBuilder()
        var digest = ""
        while (true) {
            val page = readPendingTabletopSource(
                assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", savedConversationId = convId,
                offset = offset, limit = 15,
                loadInboxState = { inbox },
                loadConversation = { if (it == convId) conv else null },
                findExistingArchive = ::findIdx,
            )
            assertTrue(page["historical_data"]!!.jsonPrimitive.content.toBoolean())
            digest = page["source_digest"]!!.jsonPrimitive.content
            reconstructed.append(page["content"]!!.jsonPrimitive.content)
            val next = page["next_offset"]!!.jsonPrimitive.int
            assertTrue(next > offset)
            if (!page["has_more"]!!.jsonPrimitive.content.toBoolean()) break
            offset = next
        }
        val fullTranscript = reconstructed.toString()
        assertTrue(fullTranscript.contains("甜脆苹果🙂🙂！"))
        assertTrue(fullTranscript.contains("平民阵营获胜"))
        assertFalse(fullTranscript.contains("局前普通聊天"))
        assertFalse(fullTranscript.contains("局后普通聊天"))

        // Mid-surrogate offset must fail cleanly
        val emojiIdx = fullTranscript.indexOf("🙂")
        assertTrue(emojiIdx >= 0)
        assertTrue(runCatching {
            readPendingTabletopSource(
                assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", savedConversationId = convId,
                offset = emojiIdx + 1, limit = 10,
                loadInboxState = { inbox }, loadConversation = { conv }, findExistingArchive = ::findIdx,
            )
        }.isFailure)

        suspend fun doSubmit(reqDigest: String = digest, reqId: String = "req-1", summary: String = "本局平民获胜，我描述了甜脆苹果。"): TabletopAssistantArchiveSubmitOutcome =
            submitAssistantTabletopArchive(
                assistant = aiId, room = room, game = "undercover",
                sourceDigest = reqDigest, requestId = reqId, summaryText = summary,
                pendingRecordId = "rec-end-0", savedConversationId = convId,
                loadInboxState = { inbox },
                loadConversation = { if (it == convId) conv else null },
                findExistingArchive = ::findIdx,
                saveExistingEndingSummary = { _, _, _ -> false },
                saveAssistantSummary = { c, msgs, digests, anchorId, text, rId, sDig ->
                    val id = gameDigest("$aiId:$c:$room")
                    writes++
                    stored[id] = TabletopArchive(
                        id, aiId, c, room, "undercover", 5000L,
                        UIMessage.assistant(text).copy(id = Uuid.parse(tabletopRecoverySummaryId(id))),
                        msgs.filter { it.id.toString() in digests },
                        anchorId = anchorId,
                        archiveKind = TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT,
                        submitRequestId = rId,
                        sourceDigest = sDig,
                    )
                    id
                },
            )

        // Wrong digest rejected with 0 writes
        val badDigest = doSubmit(reqDigest = "0".repeat(64))
        assertEquals("source_changed", (badDigest as TabletopAssistantArchiveSubmitOutcome.Failed).code)
        assertEquals(0, writes)

        // Valid submit succeeds
        val ok = doSubmit()
        assertTrue(ok is TabletopAssistantArchiveSubmitOutcome.Submitted)
        assertFalse((ok as TabletopAssistantArchiveSubmitOutcome.Submitted).idempotentReplay)
        assertEquals(1, writes)

        // Idempotent replay with exact same request_id + digest + summary returns success with 0 extra writes
        val replay = doSubmit()
        assertTrue(replay is TabletopAssistantArchiveSubmitOutcome.Submitted)
        assertTrue((replay as TabletopAssistantArchiveSubmitOutcome.Submitted).idempotentReplay)
        assertEquals(1, writes)

        // Different request_id or altered summary cannot overwrite completed assistant archive
        val overwriteAttempt = doSubmit(reqId = "req-2", summary = "想篡改已有归档")
        assertEquals("already_archived", (overwriteAttempt as TabletopAssistantArchiveSubmitOutcome.Failed).code)
        assertEquals(1, writes)

        // Projection keeps ordinary chat and shows assistant-submit notice
        val projected = projectGameIndexes(messages, listOf(checkNotNull(findIdx(convId))))
        assertEquals(3, projected.size)
        assertEquals(beforeChat.id, projected[0].id)
        assertTrue(projected[1].toText().contains("本局记录已由助手补写归档"))
        assertTrue(projected[1].toText().contains("orbis_game_record"))
        assertEquals(afterChat.id, projected[2].id)
    }

    @Test
    fun expiredFallbackAutoArchivesAfterNDaysAndAllowsLaterAssistantSupplement() = runTest {
        val beforeChat = UIMessage.user("局前闲聊")
        val turn1 = gameEvent("【Orbis 谁是卧底回合提醒】第1轮", "rec-1", "$room:cycle:1:0")
        val play1 = aiReply("我的描述：金色月亮。")
        val endTime = 1_700_000_000_000L
        val endNotice = UIMessage.user("【Orbis 谁是卧底结束通知】卧底获胜。").copy(
            orbisEvent = OrbisEventMetadata("rec-end-0", sourceTag, "$room:ended:12:0", endTime)
        )
        val afterChat = UIMessage.user("局后闲聊")
        val messages = listOf(beforeChat, turn1, play1, endNotice, afterChat)
        val conv = conversationOf(messages)
        val inbox = OrbisInboxState(events = listOf(inboxEnding(recordId = "rec-end-0", state = "unknown", receivedAt = endTime)))

        val stored = linkedMapOf<String, TabletopArchive>()
        fun findIdx(c: String): TabletopArchiveIndex? = stored[gameDigest("$aiId:$c:$room")]?.let { a ->
            TabletopArchiveIndex(
                a.id, a.assistant, a.conversation, a.game, a.room, a.created,
                a.summary.id.toString(), tabletopMessageDigest(a.summary), a.summary.toText(),
                a.source.associate { it.id.toString() to tabletopMessageDigest(it) }, a.anchorId,
                archiveKind = a.archiveKind, submitRequestId = a.submitRequestId, sourceDigest = a.sourceDigest,
            )
        }

        // Disabled (0 days) -> skipped
        val disabled = archiveExpiredPendingTabletop(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", pendingCreatedAtMs = endTime,
            savedConversationId = convId, fallbackDays = 0, nowMs = endTime + 10 * TABLETOP_DAY_MS,
            loadInboxState = { inbox }, loadConversation = { conv }, hasExistingArchive = { findIdx(it) != null },
            saveExistingEndingSummary = { _, _, _ -> false }, saveExpiredNoSummary = { _, _, _, _, _, _ -> fail("must not save"); null },
        )
        assertEquals("disabled", (disabled as TabletopExpiredFallbackOutcome.Skipped).reason)

        // Not expired yet (6 days < 7 days) -> skipped
        val tooEarly = archiveExpiredPendingTabletop(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", pendingCreatedAtMs = endTime,
            savedConversationId = convId, fallbackDays = 7, nowMs = endTime + 6 * TABLETOP_DAY_MS,
            loadInboxState = { inbox }, loadConversation = { conv }, hasExistingArchive = { findIdx(it) != null },
            saveExistingEndingSummary = { _, _, _ -> false }, saveExpiredNoSummary = { _, _, _, _, _, _ -> fail("must not save"); null },
        )
        assertEquals("not_expired", (tooEarly as TabletopExpiredFallbackOutcome.Skipped).reason)

        // Active playing room -> skipped even after 10 days
        val playing = archiveExpiredPendingTabletop(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", pendingCreatedAtMs = endTime,
            savedConversationId = convId, fallbackDays = 7, nowMs = endTime + 10 * TABLETOP_DAY_MS,
            loadInboxState = { inbox }, loadConversation = { conv }, hasExistingArchive = { findIdx(it) != null },
            saveExistingEndingSummary = { _, _, _ -> false }, saveExpiredNoSummary = { _, _, _, _, _, _ -> fail("must not save"); null },
            isActivePlayingRoom = { true },
        )
        assertEquals("game_in_progress", (playing as TabletopExpiredFallbackOutcome.Skipped).reason)

        // Active generating ending -> skipped
        val activeGen = archiveExpiredPendingTabletop(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", pendingCreatedAtMs = endTime,
            savedConversationId = convId, fallbackDays = 7, nowMs = endTime + 10 * TABLETOP_DAY_MS,
            loadInboxState = { OrbisInboxState(events = listOf(inboxEnding(recordId = "rec-end-0", state = "generating", receivedAt = endTime))) },
            loadConversation = { conv }, hasExistingArchive = { findIdx(it) != null },
            saveExistingEndingSummary = { _, _, _ -> false }, saveExpiredNoSummary = { _, _, _, _, _, _ -> fail("must not save"); null },
        )
        assertEquals("summary_in_progress", (activeGen as TabletopExpiredFallbackOutcome.Skipped).reason)

        // >= 7 days -> auto-archives as expired_no_summary without network/model call!
        val expired = archiveExpiredPendingTabletop(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = "rec-end-0", pendingCreatedAtMs = endTime,
            savedConversationId = convId, fallbackDays = 7, nowMs = endTime + 7 * TABLETOP_DAY_MS,
            loadInboxState = { inbox }, loadConversation = { conv }, hasExistingArchive = { findIdx(it) != null },
            saveExistingEndingSummary = { _, _, _ -> false },
            saveExpiredNoSummary = { c, msgs, digests, anchorId, placeholder, digest ->
                val id = gameDigest("$aiId:$c:$room")
                stored[id] = TabletopArchive(
                    id, aiId, c, room, "undercover", endTime + 7 * TABLETOP_DAY_MS,
                    UIMessage.assistant(placeholder).copy(id = Uuid.parse(tabletopRecoverySummaryId(id))),
                    msgs.filter { it.id.toString() in digests },
                    anchorId = anchorId,
                    archiveKind = TABLETOP_ARCHIVE_KIND_EXPIRED_NO_SUMMARY,
                    sourceDigest = digest,
                )
                id
            },
        )
        assertTrue(expired is TabletopExpiredFallbackOutcome.ArchivedExpiredNoSummary)
        val expiredIdx = checkNotNull(findIdx(convId))
        assertEquals(TABLETOP_ARCHIVE_KIND_EXPIRED_NO_SUMMARY, expiredIdx.effectiveArchiveKind)
        val projectedExpired = projectGameIndexes(messages, listOf(expiredIdx))
        assertEquals(3, projectedExpired.size)
        assertTrue(projectedExpired[1].toText().contains("本局已到期无总结归档"))
        assertTrue(projectedExpired[1].toText().contains("orbis_game_archive_submit"))

        // Later, assistant can still read source_digest and supplement a real summary cleanly!
        val sourcePage = readPendingTabletopSource(
            assistant = aiId, room = room, game = "undercover", pendingRecordId = null, savedConversationId = convId,
            offset = 0, limit = 12_000,
            loadInboxState = { OrbisInboxState() }, loadConversation = { conv }, findExistingArchive = ::findIdx,
        )
        assertEquals(TABLETOP_ARCHIVE_KIND_EXPIRED_NO_SUMMARY, sourcePage["status"]!!.jsonPrimitive.content)
        val liveDigest = sourcePage["source_digest"]!!.jsonPrimitive.content
        val supplemented = submitAssistantTabletopArchive(
            assistant = aiId, room = room, game = "undercover",
            sourceDigest = liveDigest, requestId = "supplement-1", summaryText = "事后补写：本局卧底获胜，我形容了金色月亮。",
            pendingRecordId = null, savedConversationId = convId,
            loadInboxState = { OrbisInboxState() }, loadConversation = { conv }, findExistingArchive = ::findIdx,
            saveExistingEndingSummary = { _, _, _ -> false },
            saveAssistantSummary = { c, msgs, digests, anchorId, text, reqId, sDig ->
                val id = gameDigest("$aiId:$c:$room")
                stored[id] = TabletopArchive(
                    id, aiId, c, room, "undercover", endTime + 8 * TABLETOP_DAY_MS,
                    UIMessage.assistant(text).copy(id = Uuid.parse(tabletopRecoverySummaryId(id))),
                    msgs.filter { it.id.toString() in digests },
                    anchorId = anchorId,
                    archiveKind = TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT,
                    submitRequestId = reqId,
                    sourceDigest = sDig,
                )
                id
            },
        )
        assertTrue(supplemented is TabletopAssistantArchiveSubmitOutcome.Submitted)
        val upgradedIdx = checkNotNull(findIdx(convId))
        assertEquals(TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT, upgradedIdx.effectiveArchiveKind)
        assertTrue(upgradedIdx.summaryText.contains("事后补写"))
    }

    private fun pendingReceipt(owner: String = aiId) = buildJsonObject {
        put("assistant", owner)
        put("room", room)
        put("record", "rec-end-0")
        put("game", "undercover")
        put("event_state", "unknown")
        put("status", "summary_pending")
        put("created_at", 2000L)
    }

    @Test
    fun missingSourceIsSeparateReversibleAndNeverAnArchive() = runTest {
        val receipt = pendingReceipt()
        val key = "archive-pending:$aiId:$room"
        val prefs = mapOf(key to receipt.toString(), "$aiId:$room" to convId)
        val inbox = OrbisInboxState(events = listOf(inboxEnding()))
        for (snapshot in listOf(inbox, OrbisInboxState())) {
            val view = tabletopPendingView(aiId, prefs, emptySet(), snapshot) {
                assertEquals(convId, it.toString())
                false
            }
            assertTrue(view.pending.isEmpty())
            val item = view.unavailable.single().jsonObject
            assertEquals("source_unavailable", item["status"]!!.jsonPrimitive.content)
            assertEquals("false", item["recoverable"]!!.jsonPrimitive.content)
            assertEquals("conversation_missing", item["error"]!!.jsonPrimitive.content)
            assertEquals("2000", item["pending_since_ms"]!!.jsonPrimitive.content)
            assertFalse(item.containsKey("source_digest"))
            assertFalse(item.containsKey("id"))
            assertEquals(receipt.toString(), prefs[key])
            val restored = tabletopPendingView(aiId, prefs, emptySet(), snapshot) { true }
            assertTrue(restored.unavailable.isEmpty())
            assertEquals("summary_pending", restored.pending.single().jsonObject["status"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun errorsAmbiguousIdsActiveAndForeignSourcesNeverConfirmLoss() = runTest {
        val p = pendingReceipt()
        val inbox = OrbisInboxState(events = listOf(inboxEnding()))
        val active = OrbisInboxState(events = listOf(inboxEnding(state = "generating")))
        val mismatch = OrbisInboxState(events = listOf(inboxEnding(source = "tabletop.$otherAiId.$convId")))
        assertFalse(tabletopWindowMissing(aiId, room, p, inbox, convId) { error("db busy") })
        assertFalse(tabletopWindowMissing(aiId, room, p, active, convId) { false })
        assertFalse(tabletopWindowMissing(aiId, room, p, mismatch, convId) { false })
        assertFalse(tabletopWindowMissing(aiId, room, p, inbox, otherConvId) { false })
        assertFalse(tabletopWindowMissing(aiId, room, p, null, "broken") { false })
        assertFalse(tabletopWindowMissing(aiId, room, p, null, null) { false })
        assertFalse(tabletopWindowMissing(aiId, otherRoom, p, inbox, convId) { false })
        assertFalse(tabletopWindowMissing(aiId, room, pendingReceipt(otherAiId), inbox, convId) { false })
        assertTrue(tabletopWindowMissing(aiId, room, p, inbox, null) { false })
        try {
            tabletopWindowMissing(aiId, room, p, inbox, convId) { throw kotlinx.coroutines.CancellationException() }
            fail("cancellation swallowed")
        } catch (_: kotlinx.coroutines.CancellationException) {}
    }

    @Test
    fun completedAndArchivedRoomsStayOutOfBothQueues() = runTest {
        val prefs = mapOf("archive-pending:$aiId:$room" to pendingReceipt().toString(), "$aiId:$room" to convId)
        val completed = prefs + ("archive-complete:$aiId:$room" to true)
        for (view in listOf(
            tabletopPendingView(aiId, completed, emptySet(), null) { error("unexpected lookup") },
            tabletopPendingView(aiId, prefs, setOf(room), null) { error("unexpected lookup") },
            tabletopPendingView(otherAiId, prefs, emptySet(), null) { error("unexpected lookup") },
        )) {
            assertTrue(view.pending.isEmpty())
            assertTrue(view.unavailable.isEmpty())
        }
    }

    @Test
    fun unavailableSourceHasActionableFailureAndExpiryDoesNotFabricateArchive() = runTest {
        val inbox = OrbisInboxState(events = listOf(inboxEnding()))
        val read = readPendingTabletopSource(aiId, room, "undercover", "rec-end-0", convId,
            0, 500, { inbox }, { null }, { null })
        assertEquals("false", read["ok"]!!.jsonPrimitive.content)
        assertEquals("conversation_missing", read["error"]!!.jsonPrimitive.content)
        assertFalse(read.containsKey("source_digest"))
        assertFalse(read.containsKey("recoverable"))
        val failed = tabletopArchiveFailure("invalid_source_digest", "请核对指纹")
        assertEquals("invalid_source_digest", failed["error"]!!.jsonPrimitive.content)
        assertEquals("请核对指纹", failed["message"]!!.jsonPrimitive.content)
        val outcome = archiveExpiredPendingTabletop(aiId, room, "undercover", "rec-end-0",
            2000L, convId, 3, 2000L + 4 * TABLETOP_DAY_MS, { inbox }, { null }, { false },
            { _, _, _ -> error("saved summary") }, { _, _, _, _, _, _ -> error("saved placeholder") })
        assertEquals(TabletopExpiredFallbackOutcome.Skipped("conversation_missing"), outcome)
    }

    @Test
    fun laterLiveReceiptRemainsVisibleAfterManyMissingWindows() = runTest {
        val receipts = buildMap {
            repeat(26) { index ->
                val key = "room-$index"
                put("archive-pending:$aiId:$key", buildJsonObject {
                    put("assistant", aiId)
                    put("room", key)
                    put("status", "summary_pending")
                    put("event_state", "unknown")
                }.toString())
                put("$aiId:$key", if (index == 25) convId else otherConvId)
            }
        }
        val view = tabletopPendingView(aiId, receipts, emptySet(), null) { it.toString() == convId }
        assertEquals(25, view.unavailable.size)
        assertEquals("room-25", view.pending.single().jsonObject["room"]!!.jsonPrimitive.content)
    }

    @Test
    fun readPendingSourceReturnsStructuredHintWhenSummaryInProgressOrAlreadyArchived() = runTest {
        val activeInbox = OrbisInboxState(events = listOf(inboxEnding(state = "generating")))
        val inProgress = readPendingTabletopSource(
            assistant = aiId, room = room, game = "werewolf", pendingRecordId = "rec-end-0", savedConversationId = convId,
            offset = 0, limit = 500, loadInboxState = { activeInbox }, loadConversation = { error("should not load conv") },
            findExistingArchive = { null },
        )
        assertEquals("false", inProgress["ok"]!!.jsonPrimitive.content)
        assertEquals("summary_in_progress", inProgress["error"]!!.jsonPrimitive.content)
        assertTrue(inProgress["message"]!!.jsonPrimitive.content.contains("结束总结"))
        assertFalse(inProgress.containsKey("source_digest"))

        val archivedIdx = TabletopArchiveIndex(
            id = "arch-formal-1", assistant = aiId, conversation = convId, game = "werewolf", room = room,
            created = 3000L, summaryId = "sum-1", summaryDigest = "d-sum-1", summaryText = "已完成总结",
            sourceDigests = mapOf("m1" to "d1"), anchorId = "m1",
            archiveKind = TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT,
        )
        val already = readPendingTabletopSource(
            assistant = aiId, room = room, game = "werewolf", pendingRecordId = null, savedConversationId = convId,
            offset = 0, limit = 500, loadInboxState = { OrbisInboxState() }, loadConversation = { error("should not load conv") },
            findExistingArchive = { archivedIdx },
        )
        assertEquals("false", already["ok"]!!.jsonPrimitive.content)
        assertEquals("already_archived", already["error"]!!.jsonPrimitive.content)
        assertTrue(already["message"]!!.jsonPrimitive.content.contains("arch-formal-1"))
    }
}
