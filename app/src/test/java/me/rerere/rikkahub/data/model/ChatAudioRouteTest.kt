package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.ChatAudioRoute.ANALYSIS
import me.rerere.rikkahub.data.model.ChatAudioRoute.NATIVE
import me.rerere.rikkahub.data.model.ChatAudioRoute.TEXT
import me.rerere.rikkahub.data.orbis.audioanalysis.OrbisAudioAnalysis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatAudioRouteTest {
    private val audio = Model(modelId = "custom-alias", supportsAudioInput = true)
    private val text = Model(modelId = "gemini-audio", supportsAudioInput = false)
    private val chat = ProviderSetting.OpenAI(models = listOf(audio, text))
    private val google = ProviderSetting.Google(models = listOf(audio))
    private val both = Assistant(
        chatModelId = audio.id,
        orbisNativeAudioInputEnabled = true,
        orbisAudioAnalysisEnabled = true,
    )

    @Test fun switchingResolvedModelsReevaluatesEachTurnWithoutChangingTheAssistant() {
        assertEquals(NATIVE, both.chatAudioRoute(audio, chat))
        assertEquals(ANALYSIS, both.chatAudioRoute(text, chat))
        assertEquals(NATIVE, both.chatAudioRoute(audio, google))
    }

    @Test fun disablingEitherOptionLeavesTheOtherAvailable() {
        val nativeOnly = both.copy(orbisAudioAnalysisEnabled = false)
        assertEquals(NATIVE, nativeOnly.chatAudioRoute(audio, chat))
        assertEquals(TEXT, nativeOnly.chatAudioRoute(text, chat))
        assertEquals(ANALYSIS, both.copy(orbisNativeAudioInputEnabled = false).chatAudioRoute(audio, chat))
        assertEquals(TEXT, Assistant().chatAudioRoute(audio, chat))
    }

    @Test fun disabledMissingAndUnsupportedRoutesRespectTheAnalysisSwitch() {
        val nativeOnly = both.copy(orbisAudioAnalysisEnabled = false)
        val unsupported = listOf(
            chat.copy(enabled = false), google.copy(enabled = false),
            chat.copy(useResponseApi = true), chat.copy(chatGptAccountId = "test-plan"),
            ProviderSetting.Claude(models = listOf(audio)), null,
        )
        for (provider in unsupported) {
            assertEquals(ANALYSIS, both.chatAudioRoute(audio, provider))
            assertEquals(TEXT, nativeOnly.chatAudioRoute(audio, provider))
        }
        assertEquals(ANALYSIS, both.chatAudioRoute(null, chat))
        assertEquals(ANALYSIS, both.chatAudioRoute(audio.copy(type = ModelType.EMBEDDING), google))
    }

    @Test fun customBodiesCanReplaceTheEffectiveModelOrTheAudioPayload() {
        val messages = CustomBody("messages", JsonArray(emptyList()))
        val contents = CustomBody("contents", JsonArray(emptyList()))
        val otherModel = CustomBody("model", JsonPrimitive(text.modelId))
        for (body in listOf(messages, otherModel)) {
            assertEquals(ANALYSIS, both.copy(customBodies = listOf(body)).chatAudioRoute(audio, chat))
            assertEquals(ANALYSIS, both.chatAudioRoute(audio.copy(customBodies = listOf(body)), chat))
        }
        assertEquals(ANALYSIS, both.copy(customBodies = listOf(contents)).chatAudioRoute(audio, google))
        assertEquals(ANALYSIS, both.chatAudioRoute(audio.copy(customBodies = listOf(contents)), google))
        val sameModel = CustomBody("model", JsonPrimitive(audio.modelId))
        val tuning = CustomBody("temperature", JsonPrimitive(0.5))
        assertEquals(NATIVE, both.chatAudioRoute(audio.copy(customBodies = listOf(sameModel, tuning)), chat))
        assertEquals(NATIVE, both.copy(customBodies = listOf(tuning)).chatAudioRoute(audio, google))
    }

    @Test fun nativeChatKeepsCallAnalysisUnderItsOwnSwitchAndMasterSwitch() {
        val observer = Model(modelId = "qwen3.8-omni-flash")
        val settings = Settings(
            providers = listOf(chat.copy(models = listOf(audio, observer))),
            orbisAudioAnalysisModelId = observer.id,
        )
        assertEquals(NATIVE, both.chatAudioRoute(audio, chat))
        assertEquals(observer.id.toString(), OrbisAudioAnalysis.captureCallConfig(settings, both)?.modelId)
        assertNull(OrbisAudioAnalysis.captureCallConfig(settings, both.copy(orbisCallAudioAnalysisEnabled = false)))
        assertNull(OrbisAudioAnalysis.captureCallConfig(settings, both.copy(orbisAudioAnalysisEnabled = false)))
    }
}
