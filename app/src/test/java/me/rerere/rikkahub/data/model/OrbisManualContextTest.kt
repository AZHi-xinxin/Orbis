package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER
import me.rerere.rikkahub.data.ai.compaction.ManualSummaryDraft
import me.rerere.rikkahub.data.ai.compaction.isCompactionSummary
import me.rerere.rikkahub.data.ai.compaction.requireSource
import me.rerere.rikkahub.data.db.MessageNodeBudget
import me.rerere.rikkahub.data.db.encodeMessageNodeMessages
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

@Suppress("DEPRECATION")
class OrbisManualContextTest {
    private fun source() = Conversation(assistantId = Uuid.random(), title = "synthetic",
        messageNodes = (1..6).map { UIMessage.user("synthetic $it").toMessageNode() })

    @Test fun `preview is pure and defaults to explicit omission notice`() {
        val original = source()
        val fingerprint = manualContextFingerprint(original)
        val preview = prepareOrbisManualContext(original, 3)
        assertEquals(3, preview.archivedCount)
        assertEquals(3, preview.keptCount)
        assertEquals(original.id, preview.conversationId)
        assertEquals(original.compactionEpoch, preview.compactionEpoch)
        assertEquals(fingerprint, manualContextFingerprint(original))
        assertEquals(fingerprint, preview.expectedFingerprint)
        assertTrue(preview.summaryText.contains("没有生成或补写历史摘要"))
        val summary = preview.replacementNodes.first().currentMessage
        assertTrue(summary.isCompactionSummary())
        assertEquals(JsonPrimitive(true), summary.parts.single().metadata?.get("human_authored"))
        assertEquals(JsonPrimitive(false), summary.parts.single().metadata?.get("generated_summary"))
        validateManualContextReplacement(original, preview.replacementNodes, preview.metadata)
    }

    @Test fun `fresh previews with live reasoning timestamps remain exactly valid on repeat checks`() {
        repeat(64) {
            val original = source().let { c -> c.copy(messageNodes = c.messageNodes +
                UIMessage.assistant("synthetic reply").copy(parts = listOf(
                    UIMessagePart.Reasoning("synthetic reasoning with live default timestamps"),
                    UIMessagePart.Text("synthetic reply"),
                )).toMessageNode()) }
            val fingerprint = manualContextFingerprint(original)
            val preview = prepareOrbisManualContext(original, 3)
            repeat(8) {
                validateManualContextReplacement(original, preview.replacementNodes, preview.metadata)
                assertEquals(fingerprint, manualContextFingerprint(original))
                assertEquals(fingerprint, preview.expectedFingerprint)
            }
            assertTrue(runCatching { validateManualContextReplacement(original, preview.replacementNodes,
                preview.metadata.copy(afterTokens = preview.afterTokens + 1)) }.isFailure)
        }
    }

    @Test fun `manual summary remains exact after clear human provenance prefix`() {
        val text = "  synthetic statement\nline two  "
        val preview = prepareOrbisManualContext(source(), 2, text)
        assertTrue(preview.summaryText.endsWith(text))
        assertTrue(preview.summaryText.contains("由人类提供"))
        assertEquals(preview.summaryText, preview.metadata.summaryText)
    }

    @Test fun `all selected old history can be archived without making an empty page`() {
        val original = source()
        val result = prepareOrbisManualContext(original, original.messageNodes.size)
        assertEquals(0, result.keptCount)
        assertEquals(1, result.replacementNodes.size)
        validateManualContextReplacement(original, result.replacementNodes, result.metadata)
    }

    @Test fun `invalid range and oversized summary never silently truncate`() {
        listOf(-1, 0, 7).forEach { assertTrue(runCatching { prepareOrbisManualContext(source(), it) }.isFailure) }
        assertTrue(runCatching { prepareOrbisManualContext(source(), 1, "x".repeat(20_001)) }.isFailure)
        assertTrue(prepareOrbisManualContext(source(), 1, "x".repeat(20_000)).summaryText.endsWith("x".repeat(20_000)))
    }

    @Test fun `retained suffix keeps branches and attachments but clears every old usage anchor`() {
        val original = source().let { c -> c.copy(messageNodes = c.messageNodes.dropLast(1) + MessageNode(
            messages = listOf(UIMessage.assistant("one").copy(usage = TokenUsage(promptTokens = 99)),
                UIMessage.assistant("two").copy(parts = listOf(UIMessagePart.Image("file:///synthetic/image.png")),
                    usage = TokenUsage(promptTokens = 199))), selectIndex = 1)) }
        val result = prepareOrbisManualContext(original, 3)
        val old = original.messageNodes.last()
        val retained = result.replacementNodes.last()
        assertEquals(old.id, retained.id)
        assertEquals(old.selectIndex, retained.selectIndex)
        assertEquals(old.messages.map { it.id }, retained.messages.map { it.id })
        assertEquals(old.messages.map { it.parts }, retained.messages.map { it.parts })
        assertTrue(retained.messages.all { it.usage == null })
        assertEquals(199, old.currentMessage.usage!!.promptTokens)
    }

    @Test fun `legacy tool result expands suffix to its matching call`() {
        val call = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.ToolCall("synthetic-call", "f", "{}")))
        val result = UIMessage(role = MessageRole.TOOL, parts = listOf(UIMessagePart.ToolResult("synthetic-call", "f", JsonPrimitive("ok"), JsonObject(emptyMap()))))
        val c = source().copy(messageNodes = listOf(UIMessage.user("old").toMessageNode(), call.toMessageNode(),
            UIMessage.user("between").toMessageNode(), result.toMessageNode(), UIMessage.user("new").toMessageNode()))
        val preview = prepareOrbisManualContext(c, 3)
        assertEquals(1, preview.archivedCount)
        assertEquals(2, preview.additionalProtocolMessages)
        assertEquals(call.id, preview.replacementNodes[1].currentMessage.id)
        validateManualContextReplacement(c, preview.replacementNodes, preview.metadata)
    }

    @Test fun `protocol expansion that would remove nothing is rejected`() {
        val call = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.ToolCall("c", "f", "{}")))
        val result = UIMessage(role = MessageRole.TOOL, parts = listOf(UIMessagePart.ToolResult("c", "f", JsonPrimitive("ok"), JsonObject(emptyMap()))))
        val c = source().copy(messageNodes = listOf(call.toMessageNode(), result.toMessageNode()))
        assertTrue(runCatching { prepareOrbisManualContext(c, 1) }.isFailure)
    }

    @Test fun `pending tools and orphan legacy results are refused`() {
        val pending = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.Tool("c", "f", "{}", emptyList())))
        val orphan = UIMessage(role = MessageRole.TOOL, parts = listOf(UIMessagePart.ToolResult("orphan", "f", JsonPrimitive("ok"), JsonObject(emptyMap()))))
        listOf(pending, orphan).forEach { message ->
            val c = source().let { it.copy(messageNodes = it.messageNodes + message.toMessageNode()) }
            assertTrue(runCatching { prepareOrbisManualContext(c, 2) }.isFailure)
        }
    }

    @Test fun `altered tail or summary provenance is refused at commit validation`() {
        val c = source(); val p = prepareOrbisManualContext(c, 2)
        assertTrue(runCatching { validateManualContextReplacement(c, p.replacementNodes.dropLast(1), p.metadata) }.isFailure)
        val fake = UIMessage.assistant(p.summaryText).copy(id = p.metadata.summaryMessageId).toMessageNode()
        assertTrue(runCatching { validateManualContextReplacement(c, listOf(fake) + p.replacementNodes.drop(1), p.metadata) }.isFailure)
        assertTrue(runCatching { validateManualContextReplacement(c, p.replacementNodes, p.metadata.copy(afterTokens = 0)) }.isFailure)
    }

    @Test fun `fingerprint observes metadata branches and selected branch changes`() {
        val c = source(); val fp = manualContextFingerprint(c)
        assertNotEquals(fp, manualContextFingerprint(c.copy(title = "different")))
        assertNotEquals(fp, manualContextFingerprint(c.copy(compactionEpoch = 1)))
        assertNotEquals(fp, manualContextFingerprint(c.copy(messageNodes = c.messageNodes.dropLast(1))))
        assertEquals(fp, manualContextFingerprint(c.copy(createAt = Instant.ofEpochMilli(c.createAt.toEpochMilli()),
            updateAt = Instant.ofEpochMilli(c.updateAt.toEpochMilli()))))
    }

    @Test fun `archive gives all nodes and branches fresh ids without changing content or attachments`() {
        val c = source().let { it.copy(messageNodes = it.messageNodes + MessageNode(messages = listOf(
            UIMessage.assistant("branch1"), UIMessage.assistant("branch2").copy(parts = listOf(UIMessagePart.Image("file:///synthetic/a.png"))))),
            compactionEpoch = 4, isPinned = true) }
        val archive = createManualContextArchive(c, Instant.now())
        assertNotEquals(c.id, archive.id)
        assertEquals(c.assistantId, archive.assistantId)
        assertEquals(c.title + " · 原文存档", archive.title)
        assertEquals(0L, archive.compactionEpoch)
        assertFalse(archive.isPinned)
        c.messageNodes.zip(archive.messageNodes).forEach { (old, fresh) ->
            assertNotEquals(old.id, fresh.id)
            assertEquals(old.selectIndex, fresh.selectIndex)
            old.messages.zip(fresh.messages).forEach { (a, b) ->
                assertNotEquals(a.id, b.id)
                assertEquals(a, b.copy(id = a.id))
            }
        }
    }

    @Test fun `independent archive strips only live event and voice bindings from every branch`() {
        val bound = UIMessage.user("synthetic original event text").copy(
            orbisEvent = OrbisEventMetadata("record", "test", "event", 123L),
            orbisVoiceCallId = "synthetic-call", orbisVoiceCallKind = "turn", usage = TokenUsage(promptTokens = 17),
            parts = listOf(UIMessagePart.Text("synthetic text"), UIMessagePart.Tool("tool-id", "noop", "{}", listOf(UIMessagePart.Text("done")))))
        val c = source().copy(messageNodes = listOf(MessageNode(messages = listOf(bound, bound.copy(id = Uuid.random())), selectIndex = 1)))
        val archive = createManualContextArchive(c, Instant.now())
        c.messageNodes.single().messages.zip(archive.messageNodes.single().messages).forEach { (a, b) ->
            assertNull(b.orbisEvent); assertNull(b.orbisVoiceCallId); assertNull(b.orbisVoiceCallKind)
            assertEquals(a.copy(id = b.id, orbisEvent = null, orbisVoiceCallId = null, orbisVoiceCallKind = null), b)
            assertEquals("tool-id", b.getTools().single().toolCallId)
            assertEquals("record", a.orbisEvent!!.recordId)
            assertEquals("synthetic-call", a.orbisVoiceCallId)
        }
    }

    private fun nodeOfExactBytes(
        targetBytes: Int,
        orbisVoiceCallId: String? = null,
        extraBranches: List<UIMessage> = emptyList(),
    ): MessageNode {
        val base = UIMessage.assistant("").copy(orbisVoiceCallId = orbisVoiceCallId)
        val overhead = MessageNodeBudget.measureNode(listOf(base) + extraBranches, Int.MAX_VALUE)
        require(targetBytes >= overhead)
        val sized = base.copy(parts = listOf(UIMessagePart.Text("a".repeat(targetBytes - overhead))))
        return MessageNode(messages = listOf(sized) + extraBranches, selectIndex = 0)
    }

    @Test fun `generated segmented summary preview and persistence share exact 768 KiB codec boundary`() {
        // Mirror SummaryProof.java: 3267 messages, archiveThrough=2690, 160 segments of 1500 / 1700 / 2200 CJK chars.
        val longChat = Conversation(
            assistantId = Uuid.random(),
            title = "synthetic-long",
            messageNodes = (0 until 3267).map { i ->
                (if (i % 2 == 0) UIMessage.user("甲") else UIMessage.assistant("乙")).toMessageNode()
            },
        )

        // 1500 CJK chars x 160 segments fits under 768 KiB -> both preview and SQLite encode succeed.
        val okSummaries = List(160) { "字".repeat(1500) }
        val previewOk = prepareOrbisGeneratedContext(longChat, 2690, okSummaries)
        assertEquals(578, previewOk.replacementNodes.size)
        val combinedOk = previewOk.replacementNodes.first().messages
        assertEquals(MessageNodeBudget.measureNode(combinedOk), previewOk.summaryNodeBytes)
        assertTrue(previewOk.summaryNodeBytes <= MessageNodeBudget.MAX_NODE_BYTES)
        validateManualContextReplacement(longChat, previewOk.replacementNodes, previewOk.metadata)
        assertEquals(previewOk.summaryNodeBytes, encodeMessageNodeMessages(combinedOk).toByteArray(Charsets.UTF_8).size)

        // 1700 CJK chars x 160 segments (~822,292 bytes: > 768 KiB, < 1 MiB) MUST fail at preview (not only on save).
        val midSummaries = MutableList(160) { "字".repeat(1700) }.also {
            it[11] = "字".repeat(1900) // segment 12 is longest
            it[44] = "字".repeat(1850) // segment 45 is 2nd longest
        }
        val midErr = assertThrows(OrbisManualContextCapacityException::class.java) {
            prepareOrbisGeneratedContext(longChat, 2690, midSummaries)
        }
        assertEquals(OrbisManualContextCapacityKind.SUMMARY_EXCEEDS_NODE_LIMIT, midErr.kind)
        assertEquals(MessageNodeBudget.MAX_NODE_BYTES, midErr.limitBytes)
        assertNotNull(midErr.summaryEncodedBytes)
        assertTrue(midErr.summaryEncodedBytes!! > MessageNodeBudget.MAX_NODE_BYTES)
        assertTrue(midErr.summaryEncodedBytes!! < 1024 * 1024)
        assertTrue(midErr.oversizedOriginals.isEmpty())
        assertEquals(listOf(12, 45), midErr.longestSummarySegments.take(2))
        assertTrue(midErr.message.contains("768 KiB"))
        assertTrue(midErr.message.contains("分段草稿均已保留"))
        assertTrue(midErr.message.contains("第 12 段"))
        assertFalse(midErr.message.contains("格子草稿"))

        // 2200 CJK chars x 160 segments (> 1 MiB) also fails with the same structured summary-limit error.
        val largeErr = assertThrows(OrbisManualContextCapacityException::class.java) {
            prepareOrbisGeneratedContext(longChat, 2690, List(160) { "字".repeat(2200) })
        }
        assertEquals(OrbisManualContextCapacityKind.SUMMARY_EXCEEDS_NODE_LIMIT, largeErr.kind)
    }

    @Test fun `generated summary exact byte limit accepts MAX_NODE_BYTES and rejects MAX_NODE_BYTES plus 1`() {
        val original = source()
        // Use 2 balanced segments (~393 KiB each, well under the 512 KiB per-segment memory limit)
        // so the combined node hits the exact 768 KiB single-node storage boundary cleanly.
        val probe = prepareOrbisGeneratedContext(original, 4, listOf("x", "y"))
        val baseBytes = probe.summaryNodeBytes
        val deltaToMax = MessageNodeBudget.MAX_NODE_BYTES - baseBytes
        assertTrue(deltaToMax > 0)
        fun balancedSummaries(extraBytes: Int): List<String> {
            val firstHalf = extraBytes / 2
            val secondHalf = extraBytes - firstHalf
            return listOf("x" + "a".repeat(firstHalf), "y" + "b".repeat(secondHalf))
        }

        // Probe exact fit at MAX_NODE_BYTES (handling Instant.now() nanos string length 20..30).
        var exactPreview: OrbisManualContextPreview? = null
        for (adjust in -12..12) {
            val len = deltaToMax + adjust
            if (len <= 0) continue
            val candidateSummaries = balancedSummaries(len)
            val attempt = runCatching { prepareOrbisGeneratedContext(original, 4, candidateSummaries) }.getOrNull()
            if (attempt != null && attempt.summaryNodeBytes == MessageNodeBudget.MAX_NODE_BYTES) {
                exactPreview = attempt
                break
            }
        }
        assertNotNull("Expected to calibrate an exact MAX_NODE_BYTES summary preview", exactPreview)
        validateManualContextReplacement(original, exactPreview!!.replacementNodes, exactPreview.metadata)
        assertEquals(
            MessageNodeBudget.MAX_NODE_BYTES,
            encodeMessageNodeMessages(exactPreview.replacementNodes.first().messages).toByteArray(Charsets.UTF_8).size,
        )

        // Regardless of timestamp formatting (20..30 bytes), +20 bytes over base max is guaranteed > MAX_NODE_BYTES.
        val overSummaries = balancedSummaries(deltaToMax + 20)
        val previewErr = assertThrows(OrbisManualContextCapacityException::class.java) {
            prepareOrbisGeneratedContext(original, 4, overSummaries)
        }
        assertEquals(OrbisManualContextCapacityKind.SUMMARY_EXCEEDS_NODE_LIMIT, previewErr.kind)

        // Even if someone bypasses preview and constructs replacementNodes directly, validateManualContextReplacement rejects it too.
        val overText = generatedManualSummaryText(overSummaries)
        val forgedMessage = UIMessage.assistant(overText).copy(parts = listOf(UIMessagePart.Text(overText, buildJsonObject {
            put(COMPACTION_SUMMARY_MARKER, true); put(ORBIS_MANUAL_CONTEXT_MARKER, true)
            put("human_authored", false); put("generated_summary", true); put("human_reviewed", true)
        })))
        val kept = original.messageNodes.drop(4).map { n -> n.copy(messages = n.messages.map { it.copy(usage = null) }) }
        val forgedReplacement = listOf(forgedMessage.toMessageNode()) + kept
        val forgedMeta = OrbisCompactionMetadata(
            summaryMessageId = forgedMessage.id,
            summaryText = overText,
            keepRecent = kept.size,
            beforeTokens = probe.beforeTokens,
            afterTokens = me.rerere.rikkahub.data.ai.compaction.estimateCompactionTokens(forgedReplacement.map { it.currentMessage }),
            beforeBasis = "test",
            afterBasis = "test",
            captureLocalMemory = false,
            preserveBranch = false,
            retainOriginals = false,
            manualSummaryParts = overSummaries,
        )
        val commitErr = assertThrows(OrbisManualContextCapacityException::class.java) {
            validateManualContextReplacement(original, forgedReplacement, forgedMeta)
        }
        assertEquals(OrbisManualContextCapacityKind.SUMMARY_EXCEEDS_NODE_LIMIT, commitErr.kind)
    }

    @Test fun `distinguishes oversized legacy original nodes in archived prefix kept suffix and archive null expansion`() {
        // 1. Oversized multi-branch legacy node inside archived prefix (message #2).
        val oversizedBranchNode = nodeOfExactBytes(
            targetBytes = MessageNodeBudget.MAX_NODE_BYTES + 100,
            extraBranches = listOf(UIMessage.assistant("branch 2")),
        )
        val chatArchivedOversize = source().let { c ->
            c.copy(messageNodes = listOf(c.messageNodes[0], oversizedBranchNode) + c.messageNodes.drop(2))
        }
        val manualErr = assertThrows(OrbisManualContextCapacityException::class.java) {
            prepareOrbisManualContext(chatArchivedOversize, 3)
        }
        assertEquals(OrbisManualContextCapacityKind.ORIGINAL_NODE_EXCEEDS_NODE_LIMIT, manualErr.kind)
        assertEquals(1, manualErr.oversizedOriginals.size)
        assertEquals(2, manualErr.oversizedOriginals.single().messageNumber)
        assertTrue(manualErr.oversizedOriginals.single().inArchivedPrefix)
        assertEquals(2, manualErr.oversizedOriginals.single().branchCount)
        assertTrue(manualErr.message.contains("第 2 条"))
        assertTrue(manualErr.message.contains("2 个分支"))
        assertTrue(manualErr.message.contains("未消耗模型额度"))
        assertTrue(manualErr.message.contains("尚未创建付费草稿"))
        assertFalse(manualErr.message.contains("旧草稿将无法直接套用"))

        // With a valid segmented summary on the same chat, error explicitly notes summary itself is NOT oversized,
        // guides user to keep original + draft & save generated summary text, and warns fingerprint prevents direct reuse after editing original.
        val genOrigErr = assertThrows(OrbisManualContextCapacityException::class.java) {
            prepareOrbisGeneratedContext(chatArchivedOversize, 3, listOf("短摘要 1", "短摘要 2"))
        }
        assertEquals(OrbisManualContextCapacityKind.ORIGINAL_NODE_EXCEEDS_NODE_LIMIT, genOrigErr.kind)
        assertTrue(genOrigErr.message.contains("分段摘要本身未超限"))
        assertTrue(genOrigErr.message.contains("保留原窗口和草稿并另存已生成的摘要文本"))
        assertTrue(genOrigErr.message.contains("修改或拆分旧原文后，当前这份旧草稿将无法直接套用"))
        assertFalse(genOrigErr.message.contains("再应用"))

        // Verify fingerprint protection stays intact: splitting an original node changes fingerprint and rejects the old draft.
        val boundDraft = ManualSummaryDraft(
            conversationId = chatArchivedOversize.id.toString(),
            assistantId = chatArchivedOversize.assistantId.toString(),
            sourceFingerprint = manualContextFingerprint(chatArchivedOversize),
            archiveThrough = 3,
            prompt = "",
            chunks = listOf("c1", "c2"),
            summaries = listOf("短摘要 1", "短摘要 2"),
            modelId = "m1",
            modelName = "synthetic",
        )
        boundDraft.requireSource(chatArchivedOversize)
        val splitChat = chatArchivedOversize.copy(
            messageNodes = listOf(
                chatArchivedOversize.messageNodes[0],
                UIMessage.assistant("split part 1").toMessageNode(),
                UIMessage.assistant("split part 2").toMessageNode(),
            ) + chatArchivedOversize.messageNodes.drop(2),
        )
        assertNotEquals(boundDraft.sourceFingerprint, manualContextFingerprint(splitChat))
        assertThrows(IllegalArgumentException::class.java) {
            boundDraft.requireSource(splitChat)
        }

        // 2. Oversized legacy node inside kept suffix (message #6, archiveThrough=3).
        val keptOversizeNode = nodeOfExactBytes(MessageNodeBudget.MAX_NODE_BYTES + 1)
        val chatKeptOversize = source().let { c -> c.copy(messageNodes = c.messageNodes.dropLast(1) + keptOversizeNode) }
        val keptErr = assertThrows(OrbisManualContextCapacityException::class.java) {
            prepareOrbisManualContext(chatKeptOversize, 3)
        }
        assertEquals(OrbisManualContextCapacityKind.ORIGINAL_NODE_EXCEEDS_NODE_LIMIT, keptErr.kind)
        assertEquals(6, keptErr.oversizedOriginals.single().messageNumber)
        assertFalse(keptErr.oversizedOriginals.single().inArchivedPrefix)
        assertTrue(keptErr.message.contains("保留原文内"))

        // 3. Archive projection edge case: node at MAX_NODE_BYTES - 1 with orbisVoiceCallId = "" becomes
        //    MAX_NODE_BYTES + 1 when createManualContextArchive turns "" (2 bytes) into null (4 bytes).
        val boundaryCallNode = nodeOfExactBytes(MessageNodeBudget.MAX_NODE_BYTES - 1, orbisVoiceCallId = "")
        assertEquals(MessageNodeBudget.MAX_NODE_BYTES - 1, MessageNodeBudget.measureNode(boundaryCallNode.messages))
        val chatArchiveDelta = source().let { c -> c.copy(messageNodes = listOf(boundaryCallNode) + c.messageNodes.drop(1)) }
        val archiveDeltaErr = assertThrows(OrbisManualContextCapacityException::class.java) {
            prepareOrbisManualContext(chatArchiveDelta, 3)
        }
        assertEquals(OrbisManualContextCapacityKind.ORIGINAL_NODE_EXCEEDS_NODE_LIMIT, archiveDeltaErr.kind)
        assertEquals(1, archiveDeltaErr.oversizedOriginals.single().messageNumber)

        // 4. Both combined summary AND legacy original node exceed 768 KiB simultaneously -> reports BOTH,
        //    warns against editing the draft in vain and explains fingerprint lock after modifying originals.
        val bothErr = assertThrows(OrbisManualContextCapacityException::class.java) {
            prepareOrbisGeneratedContext(chatArchivedOversize, 3, List(160) { "字".repeat(1700) })
        }
        assertEquals(OrbisManualContextCapacityKind.BOTH_EXCEED_NODE_LIMIT, bothErr.kind)
        assertNotNull(bothErr.summaryEncodedBytes)
        assertEquals(1, bothErr.oversizedOriginals.size)
        assertTrue(bothErr.message.contains("同时超出"))
        assertTrue(bothErr.message.contains("第 2 条"))
        assertTrue(bothErr.message.contains("另存已生成的摘要文本"))
        assertTrue(bothErr.message.contains("暂不要在原草稿里白改摘要"))
        assertTrue(bothErr.message.contains("修改或拆分旧原文后，当前这份旧草稿将无法直接套用"))
    }
}
