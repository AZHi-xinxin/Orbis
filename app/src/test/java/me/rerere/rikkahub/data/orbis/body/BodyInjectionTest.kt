package me.rerere.rikkahub.data.orbis.body

import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.orbis.activities.ActivityStorage
import org.junit.Assert.*
import org.junit.Test

class BodyInjectionTest {
    private class Memory : ActivityStorage {
        var text: String? = null
        var fail = false
        override fun read() = text
        override fun write(text: String) { check(!fail) { "synthetic_disk_failure" }; this.text = text }
    }
    private class Fixture(val auto: Boolean = false) {
        val storage = Memory()
        var clock = BodyClock("synthetic", 0, 1_000_000)
        val repo = BodyRepository(storage) { clock }.also {
            it.define(BodyDefinition(dimensions = listOf(
                BodyDimension("local", "合成公开值", baseline = 50.0),
                BodyDimension("private", "合成私密值", baseline = 20.0, isPrivate = true),
                BodyDimension("shared", "合成持久值", scope = "persistent", baseline = 30.0)),
                rules = listOf(BodyRule("up", mapOf("local" to 5.0, "shared" to 5.0), listOf("触发甲")),
                    BodyRule("more", mapOf("local" to 7.0), listOf("触发乙")),
                    BodyRule("down", mapOf("local" to -5.0), listOf("触发丙"))),
                triggerMode = if (auto) "auto" else "manual"), 0, "draft")
            it.activate(1, "activate"); it.setRunning(true)
        }
        fun save(config: BodyInjectionConfig, key: String = "save") =
            repo.configureInjection("chat", config, repo.snapshot().revision, key)
        fun human(id: String, conversation: String = "chat", text: String = "ordinary", keywords: Boolean = false) =
            repo.human(conversation, id, text, keywords)
        fun reopen() = BodyRepository(storage) { clock }
    }
    private fun condition(op: String = "gte", value: Double = 50.0, dimension: String = "local") =
        BodyInjectionCondition(dimension, op, value)
    private fun rule(id: String = "r", text: String = "假设正文输出内容占位", condition: BodyInjectionCondition = condition()) =
        BodyInjectionRule(id, listOf(condition), text)

    @Test fun oldDocumentsWithoutFieldsKeepNumericAndPrivateValues() {
        val f = Fixture(); f.human("h1")
        val old = f.repo.snapshot().copy(injectionBaselines = emptyMap())
        val encoded = BodyRules.json.encodeToString(old)
        assertFalse(encoded.contains("injectionVersions")); assertFalse(encoded.contains("injectionBaselines"))
        f.storage.text = encoded
        val reopened = f.reopen()
        assertFalse(reopened.injectionConfig().enabled)
        assertTrue(reopened.statusForHuman("chat", "h1")!!.contains("\"合成公开值\"：50"))
        assertTrue(reopened.statusForHuman("chat", "h1")!!.contains("\"合成私密值\"：20（私密）"))
    }

    @Test fun inclusiveOperatorsAndConjunctionKeepConfiguredOrderAndExactText() {
        val f = Fixture()
        val first = "  原句一\n保留缩进、用户和人类。  "
        val second = "原句二，$ 与 ${'$'}{variable} 原样"
        f.save(BodyInjectionConfig(true, listOf(
            BodyInjectionRule("first", listOf(condition(), condition("lte"),
                BodyInjectionCondition("local", "range", min = 50.0, max = 50.0)), first),
            BodyInjectionRule("false", listOf(condition(), condition(value = 21.0, dimension = "private")), "不匹配"),
            rule("second", second, condition("lte", 20.0, "private")))))
        f.human("h1")
        assertEquals(first + "\n" + second, f.repo.statusForHuman("chat", "h1"))
        assertEquals(listOf("first", "second"), f.repo.snapshot().logs.last().injection!!.matchedRuleIds)
        assertEquals(50.0, f.repo.snapshot().logs.last().values.getValue("local"), 0.0)
        assertEquals(20.0, f.repo.snapshot().logs.last().values.getValue("private"), 0.0)
    }

    @Test fun enabledEmptyNoMatchAndEmptyTextNeverFallBackToNumbers() {
        for (rules in listOf(emptyList(), listOf(rule(condition = condition(value = 51.0))), listOf(rule(text = "")))) {
            val f = Fixture(); f.save(BodyInjectionConfig(true, rules)); f.human("h1")
            assertNotNull(f.repo.snapshot().logs.last().injection)
            assertNull(f.repo.statusForHuman("chat", "h1"))
            assertNull(f.reopen().statusForHuman("chat", "h1"))
            assertEquals(50.0, f.repo.snapshot().logs.last().values.getValue("local"), 0.0)
        }
    }

    @Test fun deltaUsesPreviousHumanNotInterveningToolAndDoesNotBorrowOtherConversation() {
        val f = Fixture()
        f.save(BodyInjectionConfig(true, listOf(rule(condition = condition("delta_gte", 5.0, "shared")))))
        f.human("h1"); assertNull(f.repo.statusForHuman("chat", "h1"))
        val firstSeq = f.repo.receiptSeq("human:h1")
        f.repo.event("chat", "up", 0, true, "tool-up")
        f.human("other-h", "other")
        assertNull(f.repo.statusForHuman("other", "other-h"))
        f.human("h2")
        assertEquals("假设正文输出内容占位", f.repo.statusForHuman("chat", "h2"))
        assertEquals(firstSeq, f.repo.snapshot().logs.last().injection!!.previousHumanSeq)
        f.human("h3"); assertNull(f.repo.statusForHuman("chat", "h3"))
    }

    @Test fun deltaDecreaseAndAutoMultiEventUseTheFinalHumanReceiptValues() {
        val manual = Fixture()
        manual.save(BodyInjectionConfig(true, listOf(rule(condition = condition("delta_lte", -5.0)))))
        manual.human("h1"); manual.repo.event("chat", "down", 0, true, "down"); manual.human("h2")
        assertNotNull(manual.repo.statusForHuman("chat", "h2"))
        val auto = Fixture(true)
        auto.save(BodyInjectionConfig(true, listOf(rule(condition = condition("delta_gte", 12.0)))))
        auto.human("h1"); auto.human("h2", text = "触发甲 触发乙")
        assertEquals(62.0, auto.repo.snapshot().logs.last().values.getValue("local"), 0.0)
        assertNotNull(auto.repo.statusForHuman("chat", "h2"))
        assertEquals(auto.repo.receiptSeq("human:h1"), auto.repo.snapshot().logs.last().injection!!.previousHumanSeq)
    }

    @Test fun baselineSurvivesLogCheckpointAndReopen() {
        val f = Fixture()
        f.save(BodyInjectionConfig(true, listOf(rule(condition = condition("delta_gte", 5.0)))))
        f.human("h1"); f.repo.event("chat", "up", 0, true, "up")
        val old = f.repo.snapshot()
        val checkpoint = old.copy(logs = old.logs.takeLast(1), checkpointSeq = old.logs.last().seq - 1)
        BodyRules.validate(checkpoint)
        f.storage.text = BodyRules.json.encodeToString(checkpoint)
        val reopened = f.reopen(); reopened.human("chat", "h2", "ordinary", false)
        assertNotNull(reopened.statusForHuman("chat", "h2"))
        assertEquals(f.repo.receiptSeq("human:h1"), reopened.snapshot().logs.last().injection!!.previousHumanSeq)
    }

    @Test fun changingAndDisablingConfigurationCannotReinterpretPriorReceipts() {
        val f = Fixture(); f.save(BodyInjectionConfig(true, listOf(rule(text = "第一版原句"))))
        f.human("h1")
        val old = f.repo.snapshot().logs.last().injection!!
        f.save(BodyInjectionConfig(true, listOf(rule(text = "第二版原句", condition = condition(value = 99.0)))), "v2")
        f.human("h2"); assertNull(f.repo.statusForHuman("chat", "h2"))
        f.save(BodyInjectionConfig(false), "off")
        assertEquals("第一版原句", f.reopen().statusForHuman("chat", "h1"))
        assertNull(f.reopen().statusForHuman("chat", "h2"))
        assertEquals(old, f.repo.snapshot().logs.first { it.injection?.version == old.version }.injection)
        f.human("h3"); assertTrue(f.repo.statusForHuman("chat", "h3")!!.startsWith("【当前AI身体数据】"))
    }

    @Test fun configurationCasAndPartialOperationReplayAreAtomicAndDoNotChangePhysics() {
        val f = Fixture(); f.repo.event("chat", "up", 0, true, "up")
        val before = f.repo.snapshot(); val config = BodyInjectionConfig(true, listOf(rule("a"), rule("b")))
        f.repo.configureInjection("chat", config, before.revision, "save")
        val saved = f.storage.text
        f.repo.configureInjection("chat", config, before.revision, "save")
        assertEquals(saved, f.storage.text)
        assertEquals(before.versions, f.repo.snapshot().versions); assertEquals(before.snapshot, f.repo.snapshot().snapshot)
        assertEquals(before.clock, f.repo.snapshot().clock); assertEquals(before.timeline, f.repo.snapshot().timeline)
        assertEquals(before.running, f.repo.snapshot().running)
        assertThrows(IllegalArgumentException::class.java) {
            f.repo.configureInjection("chat", config.copy(enabled = false), before.revision, "save")
        }
        assertThrows(IllegalArgumentException::class.java) {
            f.repo.configureInjection("chat", config, before.revision, "stale")
        }
        val updateRev = f.repo.snapshot().revision
        f.repo.setInjectionRule("chat", rule("a", "updated"), updateRev, "set")
        val deleteRev = f.repo.snapshot().revision
        f.repo.deleteInjectionRule("chat", "b", deleteRev, "delete")
        val after = f.storage.text
        f.reopen().setInjectionRule("chat", rule("a", "updated"), updateRev, "set")
        f.reopen().deleteInjectionRule("chat", "b", deleteRev, "delete")
        assertEquals(after, f.storage.text)
        assertEquals(listOf("a"), f.repo.injectionConfig().rules.map { it.id })
        assertThrows(IllegalArgumentException::class.java) {
            f.repo.deleteInjectionRule("chat", "missing", f.repo.snapshot().revision, "missing")
        }
    }

    @Test fun failedDurableSaveDoesNotPublishConfigurationOrConsumeKey() {
        val f = Fixture(); val before = f.repo.snapshot(); val config = BodyInjectionConfig(true, listOf(rule()))
        f.storage.fail = true
        assertThrows(IllegalStateException::class.java) {
            f.repo.configureInjection("chat", config, before.revision, "save")
        }
        assertEquals(before, f.repo.snapshot()); assertNull(f.repo.receiptSeq("save"))
        f.storage.fail = false
        f.repo.configureInjection("chat", config, before.revision, "save")
        assertEquals(config, f.repo.injectionConfig())
    }

    @Test fun invalidStructureFailsBeforeWritingButAuthoredLongTextIsUnmodified() {
        val f = Fixture(); val before = f.storage.text
        val invalid = listOf(rule(condition = condition(dimension = "unknown")), rule(condition = condition(op = "unknown")),
            rule(condition = condition().copy(value = null)), rule(condition = condition().copy(min = 1.0)),
            rule(condition = BodyInjectionCondition("local", "range", min = 2.0, max = 1.0)),
            rule(condition = condition(value = Double.NaN)),
            rule().copy(conditions = emptyList()))
        invalid.forEachIndexed { index, value ->
            assertTrue(runCatching { f.save(BodyInjectionConfig(true, listOf(value)), "bad-$index") }.isFailure)
            assertEquals(before, f.storage.text)
        }
        assertTrue(runCatching { f.save(BodyInjectionConfig(true, listOf(rule(), rule()))) }.isFailure)
        val text = "\n原句 $ [] {} 😀\n".repeat(3000)
        f.save(BodyInjectionConfig(true, listOf(rule(text = text)))); f.human("h1")
        assertEquals(text, f.repo.statusForHuman("chat", "h1"))
    }

    @Test fun removedDimensionStopsMatchingWithoutReclassifyingItsPrivateHistory() {
        val f = Fixture()
        f.save(BodyInjectionConfig(true, listOf(rule(condition = condition("gte", 20.0, "private")))))
        f.human("h1"); f.repo.setRunning(false)
        val old = f.repo.snapshot().versions.last().definition
        f.repo.define(old.copy(dimensions = old.dimensions.filterNot { it.id == "private" }), f.repo.snapshot().revision, "new-def")
        f.repo.activate(f.repo.snapshot().revision, "new-active"); f.repo.setRunning(true)
        f.human("h2")
        assertNull(f.repo.statusForHuman("chat", "h2"))
        assertNotNull(f.repo.statusForHuman("chat", "h1"))
        assertTrue("private" in BodyRules.privateIds(f.repo.snapshot()))
    }

    @Test fun pausedConditionalHumanFreezesValuesWhileDefaultPausedModeIsUnchanged() {
        val f = Fixture(); f.save(BodyInjectionConfig(true, listOf(rule())))
        f.repo.setRunning(false); val paused = f.repo.snapshot()
        f.clock = f.clock.copy(wallMs = 999_000_000)
        f.human("h1", text = "触发甲", keywords = true)
        assertEquals(paused.snapshot, f.repo.snapshot().snapshot)
        assertEquals(paused.clock, f.repo.snapshot().clock)
        assertNotNull(f.reopen().statusForHuman("chat", "h1"))
        val normal = Fixture(); normal.repo.setRunning(false); val raw = normal.storage.text
        normal.human("h1")
        assertEquals(raw, normal.storage.text); assertNull(normal.repo.receiptSeq("human:h1"))
    }
}
