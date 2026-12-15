package me.rerere.rikkahub.data.orbis.body

import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.orbis.activities.ActivitiesBackup
import org.junit.Assert.*
import org.junit.Test

class BodyInjectionPresentationTest {
    private val publicRule = BodyInjectionRule("public_rule", listOf(BodyInjectionCondition("energy", "gte", value = 50.0)), "假设正文输出内容占位")
    private val mixedRule = BodyInjectionRule("private_rule", listOf(
        BodyInjectionCondition("energy", "gte", value = 50.0),
        BodyInjectionCondition("private_energy", "range", min = 20.0, max = 80.0)), "private sentence sentinel")
    private fun state(shared: Boolean = false) = BodyState(
        versions = listOf(BodyVersion(1, 1, BodyDefinition(dimensions = listOf(
            BodyDimension("energy", "活力"), BodyDimension("private_energy", "private label sentinel", isPrivate = true))))),
        snapshot = BodySnapshot(sessions = mapOf("chat" to BodySession(visible = true, privateShared = shared),
            "other" to BodySession(visible = true, privateShared = true))),
        injectionVersions = listOf(BodyInjectionVersion(1, 1, BodyInjectionConfig(true, listOf(publicRule, mixedRule)), bodyVersion = 1)),
    )

    @Test fun mixedRuleRequiresBothLocalVisibilityAndSharingInCurrentConversation() {
        for (shared in listOf(false, true)) for (local in listOf(false, true)) {
            val original = state(shared)
            val projected = BodyPresentation.injectionRules(original, "chat", local)
            assertEquals(if (shared && local) listOf(publicRule, mixedRule) else listOf(publicRule), projected)
            assertEquals(listOf(publicRule, mixedRule), original.injectionConfig().rules)
        }
        assertEquals(listOf(publicRule), BodyPresentation.injectionRules(state(), "missing-chat", true))
        assertTrue(BodyPresentation.injectionRules(state(true), null, true).isEmpty())
    }

    @Test fun stickyPrivateClassificationAndMissingDimensionHideTheEntireRule() {
        val original = state(true)
        val publicDefinition = original.versions.single().definition.copy(dimensions = listOf(
            BodyDimension("energy", "活力"), BodyDimension("private_energy", "private label sentinel")))
        val sticky = original.copy(versions = listOf(BodyVersion(1, 1, publicDefinition)), privateDimensionIds = setOf("private_energy"))
        assertEquals(listOf(publicRule), BodyPresentation.injectionRules(sticky, "chat", false))
        val removed = original.copy(versions = listOf(BodyVersion(1, 1, publicDefinition.copy(dimensions = listOf(publicDefinition.dimensions.first())))))
        assertEquals(listOf(publicRule), BodyPresentation.injectionRules(removed, "chat", true))
        assertEquals(listOf(publicRule, mixedRule), original.injectionConfig().rules)
    }

    @Test fun humanVisibleInjectionRulesStayHiddenUntilAiExplicitlyPublishes() {
        val hiddenDefault = state(shared = true)
        assertFalse(hiddenDefault.injectionConfig().visibleToHuman)
        assertTrue(BodyPresentation.humanVisibleInjectionRules(hiddenDefault, "chat", true).isEmpty())

        val published = hiddenDefault.copy(
            injectionVersions = listOf(
                BodyInjectionVersion(1, 1, BodyInjectionConfig(true, listOf(publicRule, mixedRule), visibleToHuman = true), bodyVersion = 1)
            )
        )
        assertEquals(listOf(publicRule), BodyPresentation.humanVisibleInjectionRules(published, "chat", false))
        assertEquals(listOf(publicRule, mixedRule), BodyPresentation.humanVisibleInjectionRules(published, "chat", true))
    }

    @Test fun disabledConfigurationRetainsVisibleAuthoredRulesWithoutEnablingThem() {
        val original = state().copy(injectionVersions = listOf(BodyInjectionVersion(1, 1,
            BodyInjectionConfig(false, listOf(publicRule, mixedRule)), bodyVersion = 1)))
        assertEquals(listOf(publicRule), BodyPresentation.injectionRules(original, "chat", false))
        assertFalse(original.injectionConfig().enabled)
        assertEquals("假设正文输出内容占位", original.injectionConfig().rules.first().text)
        assertEquals(BodyInjectionConfig(), BodyState().injectionConfig())
        assertTrue(BodyPresentation.injectionRules(BodyState(), "chat", false).isEmpty())
    }

    @Test fun humanHistoryAndChartRemoveReceiptCopiesWhilePreservingStoredSentences() {
        val receipt = BodyInjectionReceipt(1, listOf(publicRule.id, mixedRule.id), publicRule.text + "\n" + mixedRule.text)
        val log = BodyLog(1, 10, 1, "chat", "host_human", values = mapOf("energy" to 58.0, "private_energy" to 60.0), injection = receipt)
        val original = state().copy(revision = 1, logs = listOf(log))
        for (shared in listOf(false, true)) for (local in listOf(false, true)) {
            val view = original.copy(snapshot = original.snapshot.copy(sessions = original.snapshot.sessions +
                ("chat" to original.snapshot.sessions.getValue("chat").copy(privateShared = shared))))
            val history = BodyPresentation.history(view, "chat", local).single()
            val chart = BodyPresentation.chart(view, "chat", "energy", local, 0, 20).single()
            assertNull(history.injection)
            assertNull(chart.injection)
            assertEquals(mapOf("energy" to 58.0), chart.values)
            assertEquals(if (shared && local) log.values else mapOf("energy" to 58.0), history.values)
            assertSame(receipt, view.logs.single().injection)
        }
        assertEquals(publicRule.text + "\n" + mixedRule.text, original.logs.single().injection!!.report)
    }

    @Test fun bodyBackupValidationRoundTripsConditionalRulesAndFrozenPrivateReceipt() {
        val receipt = BodyInjectionReceipt(1, listOf(publicRule.id, mixedRule.id), publicRule.text + "\n" + mixedRule.text)
        val original = state().copy(revision = 1,
            logs = listOf(BodyLog(1, 10, 1, "chat", "host_human", values = mapOf("energy" to 58.0, "private_energy" to 60.0), injection = receipt)))
        val bytes = BodyRules.json.encodeToString(original).toByteArray()
        ActivitiesBackup.validate("orbis-activities/owner/body.json", bytes)
        val decoded = BodyRules.json.decodeFromString<BodyState>(bytes.toString(Charsets.UTF_8))
        assertEquals(original, decoded)
        assertEquals(receipt, decoded.logs.single().injection)
        assertFalse(bytes.toString(Charsets.UTF_8).contains("privateVisible"))
        val legacy = BodyRules.json.decodeFromString<BodyState>("{}")
        assertFalse(legacy.injectionConfig().enabled)
        assertTrue(legacy.injectionConfig().rules.isEmpty())
        assertFalse(BodyRules.json.encodeToString(legacy).contains("injectionVersions"))
        assertFalse(BodyRules.json.encodeToString(legacy).contains("injectionBaselines"))
    }
}
