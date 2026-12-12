package me.rerere.rikkahub.data.orbis.body

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.activities.ActivityStorage
import org.junit.Assert.*
import org.junit.Test

class BodyInjectionRuntimeTest {
    private class Memory : ActivityStorage {
        var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }
    private class Fixture(val scope: CoroutineScope) {
        val storage = Memory()
        var enabled = true
        val clock = BodyClock("synthetic", 0, 1_000_000)
        val repo = BodyRepository(storage) { clock }.also {
            it.define(BodyDefinition(dimensions = listOf(BodyDimension("x", "合成数值")), triggerMode = "auto"), 0, "draft")
            it.activate(1, "activate"); it.setRunning(true)
        }
        fun config(text: String, threshold: Double = 50.0) = BodyInjectionConfig(true,
            listOf(BodyInjectionRule("r", listOf(BodyInjectionCondition("x", "gte", threshold)), text)))
        fun save(config: BodyInjectionConfig, key: String) = repo.configureInjection("chat", config, repo.snapshot().revision, key)
        fun runtime(reopen: Boolean = false) = BodyStatusRuntime(scope, { BodyStatusOptions(enabled, true) },
            { if (reopen) BodyRepository(storage) { clock } else repo })
    }

    @Test fun currentTurnToolContinuationCompactionAndRestartUseOneFrozenOriginalPhrase() = runBlocking {
        val f = Fixture(this); val original = "  人类和用户为原文，${'$'}{value} 不展开。\n假设正文输出内容占位  "
        f.save(f.config(original), "config1")
        val runtime = f.runtime(); val human = UIMessage.user("synthetic")
        runtime.recordHuman("owner", "chat", human)
        val turn = runtime.begin("owner", "chat", listOf(human), HostUserAddress("昕昕"))!!
        val expected = "【当前AI此刻的身体状态】\n$original"
        assertEquals(expected, turn.report)
        f.save(f.config("下一轮"), "config2")
        val normal = turn.project(listOf(human))
        assertEquals(expected, (normal.single().parts.last() as UIMessagePart.Text).text)
        assertEquals("synthetic", human.toText())
        assertEquals(normal, turn.project(normal))
        val tool = UIMessagePart.Tool("call", "synthetic_tool", "{}", listOf(UIMessagePart.Text("complete")))
        val compacted = turn.project(listOf(UIMessage.assistant("summary").copy(parts = listOf(tool)))).single()
        assertEquals(expected, ((compacted.parts.single() as UIMessagePart.Tool).output.last() as UIMessagePart.Text).text)
        assertEquals(expected, f.runtime(true).begin("owner", "chat", listOf(human))!!.report)
        val next = UIMessage.user("next")
        runtime.recordHuman("owner", "chat", next)
        assertEquals("【当前AI此刻的身体状态】\n下一轮", runtime.begin("owner", "chat", listOf(next))!!.report)
        f.enabled = false
        assertEquals(listOf(human), turn.project(normal))
    }

    @Test fun namedAssistantOwnershipHeaderFramesConditionalInjectionWithoutAlteringReceipt() = runBlocking {
        val f = Fixture(this); val original = "心里空了一块，人类原句保留 ${'$'}{value}"
        f.save(f.config(original), "config1")
        val runtime = f.runtime(); val human = UIMessage.user("synthetic")
        runtime.recordHuman("owner", "chat", human)
        val turn = runtime.begin("owner", "chat", listOf(human), HostUserAddress("昕昕"), assistantName = "巴子")!!
        assertEquals("【巴子此刻的身体状态】\n$original", turn.report)
        // Persisted receipt on disk stays verbatim authored text so BodyInjectionRules.validate passes on reopen.
        assertEquals(original, f.repo.snapshot().logs.last().injection!!.report)
        val reopened = BodyRepository(f.storage) { f.clock }
        assertEquals(original, reopened.statusForHuman("chat", human.id.toString()))
    }

    @Test fun noMatchStaysNullAcrossRestartAndLeavesIndependentDriveReportAvailable() = runBlocking {
        val f = Fixture(this); f.save(f.config("unmatched", 99.0), "config")
        val runtime = f.runtime(); val human = UIMessage.user("synthetic")
        runtime.recordHuman("owner", "chat", human)
        assertNull(runtime.begin("owner", "chat", listOf(human)))
        assertNull(f.runtime(true).begin("owner", "chat", listOf(human)))
        assertEquals(listOf(human), projectBodyStatus(listOf(human), null))
        // GenerationLoop's existing independent-report fallback uses this same carrier.
        val separate = BodyStatusTurn("独立驱动记录") { true }.project(listOf(human))
        assertEquals("独立驱动记录", (separate.single().parts.last() as UIMessagePart.Text).text)
        assertFalse(separate.single().toText().contains("当前AI身体数据"))
    }

    @Test fun disabledConfigurationReturnsNumbersOnlyForTheNextAcceptedHuman() = runBlocking {
        val f = Fixture(this); f.save(f.config("固定原句"), "on")
        val runtime = f.runtime(); val first = UIMessage.user("first")
        runtime.recordHuman("owner", "chat", first)
        assertEquals("【当前AI此刻的身体状态】\n固定原句", runtime.begin("owner", "chat", listOf(first))!!.report)
        f.save(BodyInjectionConfig(false), "off")
        assertEquals("【当前AI此刻的身体状态】\n固定原句", f.runtime(true).begin("owner", "chat", listOf(first))!!.report)
        val second = UIMessage.user("second")
        runtime.recordHuman("owner", "chat", second)
        val numericReport = runtime.begin("owner", "chat", listOf(second), assistantName = "巴子")!!.report
        assertTrue(numericReport.startsWith("【巴子此刻的身体状态】\n【当前身体状态："))
        assertTrue(numericReport.contains("\"合成数值\"：50"))
        assertFalse(numericReport.contains("【当前AI身体数据】"))
    }

    @Test fun forkedHumanIdCannotBorrowAnotherConversationReceiptOrAdvanceTwice() = runBlocking {
        val f = Fixture(this); f.save(f.config("固定原句"), "config")
        val runtime = f.runtime(); val human = UIMessage.user("synthetic")
        runtime.recordHuman("owner", "chat", human)
        assertNotNull(runtime.begin("owner", "chat", listOf(human)))
        val stored = f.storage.text
        runtime.recordHuman("owner", "other", human)
        assertNull(runtime.begin("owner", "other", listOf(human)))
        assertNull(f.runtime(true).begin("owner", "other", listOf(human)))
        assertEquals(stored, f.storage.text)
        assertFalse("other" in f.repo.snapshot().injectionBaselines)
    }

    @Test fun optOutAndSyntheticInputDoNotCreatePresentationReceipts() = runBlocking {
        val f = Fixture(this); f.save(f.config("固定原句"), "config")
        val runtime = f.runtime(); val synthetic = UIMessage.user("synthetic").copy(isSynthetic = true)
        val before = f.storage.text
        runtime.recordHuman("owner", "chat", synthetic)
        assertNull(runtime.begin("owner", "chat", listOf(synthetic)))
        f.enabled = false
        val human = UIMessage.user("human")
        runtime.recordHuman("owner", "chat", human)
        f.enabled = true
        assertNull(runtime.begin("owner", "chat", listOf(human)))
        assertEquals(before, f.storage.text)
    }
}
