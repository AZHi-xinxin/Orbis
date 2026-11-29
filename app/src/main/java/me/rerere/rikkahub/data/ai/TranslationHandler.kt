package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.utils.applyPlaceholders
import java.util.Locale
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.transformers.transformThinkTags
import kotlin.time.Clock

class TranslationHandler(
    private val providerManager: ProviderManager,
) {
    fun translateText(
        settings: Settings,
        sourceText: String,
        targetLanguage: Locale,
        isolated: Boolean = false,
        onStreamUpdate: ((String) -> Unit)? = null,
    ): Flow<String> {
        // A translation is its own conversation. Recollections/retries of this task keep
        // the same opaque ID; unrelated translations never share the active chat's ID.
        val translationSession = UUID.randomUUID().toString()
        return flow {
        val selected = settings.providers.findModelById(settings.translateModeId)
            ?: error("Translation model not found")
        val model = if (isolated) {
            me.rerere.rikkahub.data.orbis.selectGomokuModel(selected, settings.providers).copy(tools = emptySet())
        } else selected
        val provider = model.findProvider(settings.providers)
            ?: error("Translation provider not found")

        val providerHandler = providerManager.getProviderByType(provider)
        val openCode = (provider as? me.rerere.ai.provider.ProviderSetting.OpenAI)
            ?.baseUrl?.toHttpUrlOrNull()?.host == "opencode.ai"
        val headers = if (openCode) listOf(CustomHeader("User-Agent", "Orbis/${BuildConfig.VERSION_NAME}")) else emptyList()

        if (!ModelRegistry.QWEN_MT.match(model.modelId)) {
            // Use regular translation with prompt
            val prompt = settings.translatePrompt.applyPlaceholders(
                "source_text" to sourceText,
                "target_lang" to targetLanguage.toString(),
            )

            var messages = listOf(UIMessage.user(prompt))
            val streamChunkHandler = StreamChunkHandler(model)

            providerHandler.streamText(
                providerSetting = provider,
                messages = messages,
                params = TextGenerationParams(
                    model = model,
                    reasoningLevel = ReasoningLevel.fromBudgetTokens(settings.translateThinkingBudget),
                    sessionId = translationSession.takeIf { openCode },
                    customHeaders = headers,
                ),
            ).collect { chunk ->
                messages = streamChunkHandler.handle(messages, chunk)
                val visible = if (isolated) messages.transformThinkTags(Clock.System.now(), false) else messages
                val translatedText = visible.lastOrNull()?.toText() ?: ""

                if (translatedText.isNotBlank()) {
                    onStreamUpdate?.invoke(translatedText)
                    emit(translatedText)
                }
            }
        } else {
            // Use Qwen MT model with special translation options
            val messages = listOf(UIMessage.user(sourceText))
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = messages,
                params = TextGenerationParams(
                    model = model,
                    temperature = 0.3f,
                    topP = 0.95f,
                    sessionId = translationSession.takeIf { openCode },
                    customHeaders = headers,
                    customBody = listOf(
                        CustomBody(
                            key = "translation_options",
                            value = buildJsonObject {
                                put("source_lang", JsonPrimitive("auto"))
                                put(
                                    "target_lang",
                                    JsonPrimitive(targetLanguage.getDisplayLanguage(Locale.ENGLISH)),
                                )
                            },
                        )
                    ),
                ),
            )
            val translatedText = result.message.toText()

            if (translatedText.isNotBlank()) {
                onStreamUpdate?.invoke(translatedText)
                emit(translatedText)
            }
        }
        }.flowOn(Dispatchers.IO)
    }
}
