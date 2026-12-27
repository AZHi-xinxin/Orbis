package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.OrbisGatewayThreadControl
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.GatewayConflictSnapshot
import me.rerere.rikkahub.service.GatewayReviewCheck.Blocked
import org.junit.Assert.*
import org.junit.Test

class GatewayReviewCheckTest {
    private val id = Uuid.random().toString()
    private val current = Model(modelId = "current")
    private val old = Model(modelId = "old")
    private val assistant = Assistant(chatModelId = current.id)
    private val owner = "owner_" + assistant.id.toString().replace("-", "")
    private val provider = ProviderSetting.OpenAI(
        models = listOf(current, old), baseUrl = "https://unused.invalid/v1", apiKey = "synthetic-key",
    )
    private fun settings(a: Assistant = assistant, p: ProviderSetting.OpenAI = provider) =
        Settings(assistants = listOf(a), assistantId = a.id, chatModelId = current.id, providers = listOf(p))
    private fun fp(model: Model) = checkNotNull(
        OrbisGatewayThreadControl.scopeFingerprint(provider, model, id, assistant.id.toString())
    )
    private val snapshot = GatewayConflictSnapshot(id, null, listOf(fp(old), fp(current)), false, "revision")
    private fun checkReview(
        record: GatewayConflictSnapshot? = snapshot, config: Settings = settings(), assistantId: Uuid? = assistant.id,
    ) = resolveGatewayReview(record, assistantId, config)

    private fun blocked(expected: Blocked, result: GatewayReviewResolution) {
        assertEquals(expected, result.check)
        assertTrue(result.routes.isEmpty())
        assertFalse(expected.message.contains("恢复后续哨兵"))
        assertFalse(expected.message.contains("synthetic"))
        assertFalse(expected.message.contains("unused.invalid"))
    }

    @Test fun onlyAbsentConflictTakesOrdinaryPath() {
        assertSame(GatewayReviewCheck.NoConflict, checkReview(null, assistantId = null).check)
        blocked(Blocked.WINDOW, checkReview(assistantId = null))
        blocked(Blocked.ASSISTANT, checkReview(assistantId = Uuid.random()))
        blocked(Blocked.MODEL, checkReview(config = settings(assistant.copy(chatModelId = Uuid.random()))))
        blocked(Blocked.ROUTE, checkReview(config = settings(p = provider.copy(enabled = false))))
    }

    @Test fun firstOriginalMustStillMatchEvenIfCurrentIsKnown() {
        val withoutOld = settings(p = provider.copy(models = listOf(current)))
        for (origin in listOf(null, "prior_$owner")) {
            val prior = snapshot.copy(owner = origin)
            blocked(Blocked.LEGACY, checkReview(prior, withoutOld))
            val resolved = checkReview(prior)
            val review = resolved.check as GatewayConflictReview
            assertEquals(snapshot.fingerprints.toSet(), resolved.routes.keys)
            assertFalse(review.fullyChecked(setOf(1)))
            assertTrue(review.fullyChecked(setOf(0, 1)))
        }
    }

    @Test fun explicitOwnerMayReviewRemovedRouteButOtherOwnersCannot() {
        val config = settings(p = provider.copy(models = listOf(current)))
        val resolved = checkReview(snapshot.copy(owner = owner), config)
        assertEquals(setOf(fp(current)), resolved.routes.keys)
        assertTrue((resolved.check as GatewayConflictReview).rows.first().contains("自行核实"))
        for (other in listOf("mixed_owners", "owner_other", "prior_owner_other")) {
            blocked(Blocked.OWNER, checkReview(snapshot.copy(owner = other)))
        }
    }

    @Test fun requestOverridesStayBlockedAndSafeTuningStillWorks() {
        val headers = listOf(CustomHeader("Authorization", "synthetic-value"))
        val bodies = listOf(CustomBody("model", JsonPrimitive("synthetic-override")))
        blocked(Blocked.ASSISTANT_OPTIONS, checkReview(config = settings(assistant.copy(customHeaders = headers))))
        blocked(Blocked.ASSISTANT_OPTIONS, checkReview(config = settings(assistant.copy(customBodies = bodies))))
        val changed = provider.copy(models = listOf(current.copy(customBodies = bodies), old))
        blocked(Blocked.MODEL_OPTIONS, checkReview(config = settings(p = changed)))
        val tuning = listOf(CustomBody("temperature", JsonPrimitive(0.5)))
        assertTrue(checkReview(config = settings(assistant.copy(customBodies = tuning))).check is GatewayConflictReview)
    }
}
