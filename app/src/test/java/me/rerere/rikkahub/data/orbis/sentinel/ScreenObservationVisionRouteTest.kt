package me.rerere.rikkahub.data.orbis.sentinel

import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.components.message.assistantHasDirectScreenVision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ScreenObservationVisionRouteTest {

    @Test
    fun resolveVisionRoutePrefersAiDirectVisionWhenModelSupportsImages() {
        assertEquals(
            ScreenObservationVisionRoute.AI_DIRECT_VISION,
            resolveScreenObservationVisionRoute(assistantSupportsImages = true),
        )
        assertEquals(
            ScreenObservationVisionRoute.FALLBACK_EXTERNAL_VISION,
            resolveScreenObservationVisionRoute(assistantSupportsImages = false),
        )
    }

    @Test
    fun assistantHasDirectScreenVisionDetectsVisionVsTextOnlyModels() {
        val visionModel = Model(
            modelId = "gpt-5-vision",
            displayName = "gpt-5-vision",
            type = ModelType.CHAT,
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        )
        val textOnlyModel = Model(
            modelId = "deepseek-chat",
            displayName = "deepseek-chat",
            type = ModelType.CHAT,
            inputModalities = listOf(Modality.TEXT),
        )
        val provider = ProviderSetting.OpenAI(
            name = "Test Provider",
            enabled = true,
            baseUrl = "https://api.example.internal/v1",
            apiKey = "test-key",
            models = listOf(visionModel, textOnlyModel),
        )
        val visionAssistant = Assistant(
            id = Uuid.random(),
            name = "视觉助手",
            chatModelId = visionModel.id,
        )
        val textAssistant = Assistant(
            id = Uuid.random(),
            name = "纯文助手",
            chatModelId = textOnlyModel.id,
        )
        val settings = Settings(
            init = false,
            assistantId = visionAssistant.id,
            chatModelId = visionModel.id,
            assistants = listOf(visionAssistant, textAssistant),
            providers = listOf(provider),
        )

        assertTrue(assistantHasDirectScreenVision(settings, visionAssistant))
        assertFalse(assistantHasDirectScreenVision(settings, textAssistant))
    }
}
