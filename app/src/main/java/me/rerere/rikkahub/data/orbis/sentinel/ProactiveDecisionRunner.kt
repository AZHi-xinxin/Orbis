package me.rerere.rikkahub.data.orbis.sentinel

import android.content.Context
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.legacyMemoryEnabled
import me.rerere.rikkahub.data.ai.transformers.*
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.resolveAssistantBackgroundWakeModelId
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRuntime
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import okhttp3.OkHttpClient
import org.koin.core.context.GlobalContext
import java.security.MessageDigest
import kotlin.uuid.Uuid

/** No server-side copy, no tools, no UI publication, no OCR/screenshot, and no conversation writes. */
internal class ProactiveDecisionRunner(private val context: Context) {
    private val di get() = GlobalContext.get()
    suspend fun conversation(rule: OrbisSentinelRule): Conversation? =
        di.get<ConversationRepository>().getConversationById(Uuid.parse(rule.conversationId))
            ?.takeIf { it.assistantId.toString() == rule.assistantId && !it.isConsultation }

    suspend fun fingerprint(rule: OrbisSentinelRule, snapshot: Conversation? = null): String? {
        val conversation = snapshot ?: conversation(rule) ?: return null
        val settings = di.get<SettingsStore>().settingsFlow.value
        if (settings.init) return null
        val assistant = settings.assistants.singleOrNull { it.id == conversation.assistantId } ?: return null
        val decisionModelId = resolveAssistantBackgroundWakeModelId(
            settings = settings,
            assistant = assistant,
            primaryModelId = assistant.chatModelId ?: settings.chatModelId,
            isHiddenDecision = true,
            isBackgroundWakeEvent = false,
        )
        val model = settings.findModelById(decisionModelId) ?: return null
        val provider = model.findProvider(settings.providers) ?: return null
        if (!provider.enabled || conversation.currentMessages.any { message -> message.getTools().any { !it.isExecuted || it.isPending } }) return null
        // Identity and configuration comparison only. No raw messages, prompt or key is persisted.
        val hash = MessageDigest.getInstance("SHA-256")
        listOf(conversation.updateAt.toString(), conversation.compactionEpoch.toString(),
            Json.encodeToString(conversation.currentMessages),
            Json.encodeToString(assistant), Json.encodeToString(model), Json.encodeToString(provider),
            Json.encodeToString(conversation.orbisPrompt), conversation.customSystemPrompt.orEmpty(),
            HostUserAddress(settings.displaySetting.hostUserAddress).value).forEach { hash.update(it.toByteArray()); hash.update(0) }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    suspend fun decide(rule: OrbisSentinelRule, conversation: Conversation, bodyDrive: Boolean = false, stillCurrent: () -> Unit): Boolean? {
        if (bodyDrive) {
            val choice = decideChoice(
                rule = rule,
                conversation = conversation,
                facts = HiddenJudgmentFacts(
                    nowMs = System.currentTimeMillis(),
                    sourceKind = "body_drive",
                    allowedChoices = setOf(HiddenWakeupChoice.CONTINUE, HiddenWakeupChoice.PAT, HiddenWakeupChoice.NO_ACTION),
                ),
                stillCurrent = stillCurrent,
            )
            return when (choice) {
                HiddenWakeupChoice.CONTINUE -> true
                HiddenWakeupChoice.NO_ACTION, HiddenWakeupChoice.PAT -> false
                null -> null
            }
        }
        val terminalText = runDecisionModel(
            rule = rule,
            conversation = conversation,
            prompt = proactiveDecisionPrompt(rule.prompt, false, HostUserAddress(di.get<SettingsStore>().settingsFlow.value.displaySetting.hostUserAddress)),
            syntheticSource = null,
            maxTokensOverride = 128,
            stillCurrent = stillCurrent,
        )
        return terminalText?.let(::proactiveDecision)
    }

    /**
     * Unified 2-way / 3-way hidden wakeup judgment (CONTINUE / PAT / NO_ACTION) with full objective facts
     * (14581 §1, 14586 §3, 14588 §2). No tools, no conversation writes, no UI publication.
     */
    suspend fun decideChoice(
        rule: OrbisSentinelRule,
        conversation: Conversation,
        facts: HiddenJudgmentFacts,
        stillCurrent: () -> Unit,
    ): HiddenWakeupChoice? {
        if (conversation.assistantId.toString() != rule.assistantId || conversation.id.toString() != rule.conversationId) return null
        val settings = di.get<SettingsStore>().settingsFlow.value
        val prompt = wakeupHiddenJudgmentPrompt(rule.prompt, facts, HostUserAddress(settings.displaySetting.hostUserAddress))
        val terminalText = runDecisionModel(
            rule = rule,
            conversation = conversation,
            prompt = prompt,
            syntheticSource = if (facts.sourceKind == "body_drive") "body_drive.${rule.id}" else "${facts.sourceKind}.${rule.id}",
            maxTokensOverride = null,
            stillCurrent = stillCurrent,
        )
        return parseHiddenWakeupChoice(terminalText, facts.allowedChoices)
    }

    /**
     * Lightweight PAT-only execution stage (14586 §3): exposes ONLY `orbis_pat(action="pat")`,
     * never persists an assistant chat bubble, and returns the executed pat receipt (if any).
     */
    suspend fun executeLightweightPat(
        rule: OrbisSentinelRule,
        conversation: Conversation,
        facts: HiddenJudgmentFacts,
        appendSilentPat: suspend (me.rerere.ai.ui.OrbisPatMetadata) -> Unit,
        stillCurrent: () -> Unit,
    ): me.rerere.rikkahub.data.ai.tools.ExecutedPatReceipt? {
        if (conversation.assistantId.toString() != rule.assistantId || conversation.id.toString() != rule.conversationId) return null
        val settings = di.get<SettingsStore>().settingsFlow.value
        val original = settings.assistants.singleOrNull { it.id == conversation.assistantId } ?: return null
        val patModelId = resolveAssistantBackgroundWakeModelId(
            settings = settings,
            assistant = original,
            primaryModelId = original.chatModelId ?: settings.chatModelId,
            isHiddenDecision = true,
            isBackgroundWakeEvent = false,
            requireToolAbility = true,
        )
        val originalModel = settings.findModelById(patModelId) ?: return null
        val model = originalModel.copy(customBodies = emptyList())
        val assistant = original.copy(streamOutput = false, customBodies = emptyList(), enableWebSearch = false)
        val memory = di.get<MemoryRepository>()
        val memories = if (!legacyMemoryEnabled(assistant.enableMemory)) emptyList()
            else if (assistant.useGlobalMemory) memory.getGlobalMemories() else memory.getMemoriesOfAssistant(assistant.id.toString())
        val client = di.get<OkHttpClient>().newBuilder().retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build()
        val loop = GenerationLoop(context, ProviderManager(client, context), di.get<Json>(), di.get<OrbisMemoryRuntime>())
        val address = HostUserAddress(settings.displaySetting.hostUserAddress)
        var executed: me.rerere.rikkahub.data.ai.tools.ExecutedPatReceipt? = null
        val patTool = me.rerere.rikkahub.data.ai.tools.createOrbisPatTool(
            store = me.rerere.rikkahub.data.orbis.pat.OrbisPatStore.open(context),
            assistantId = assistant.id.toString(),
            assistantName = assistant.name,
            conversationId = conversation.id.toString(),
            humanSuffix = { di.get<SettingsStore>().settingsFlow.value.displaySetting.orbisHumanPatSuffix },
            humanWakeupMode = { assistant.wakeupRefusalMode },
            appendSilentPat = { pat ->
                if (executed == null) appendSilentPat(pat)
            },
            patOnlyMode = true,
            onPatExecuted = { receipt -> if (executed == null) executed = receipt },
            address = address,
        )
        val prompt = lightweightPatStagePrompt(rule.prompt, facts, address)
        val history = sanitizedHistory(conversation)
        loop.generateText(
            settings = settings.copy(networkSetting = settings.networkSetting.copy(enableAutoRetry = false)),
            model = model,
            messages = history + UIMessage.user(prompt).copy(isSynthetic = true),
            assistant = assistant,
            memories = memories,
            tools = listOf(patTool),
            maxSteps = 2,
            maxAutomaticContinuations = 0,
            conversationId = conversation.id,
            conversationSystemPrompt = conversation.customSystemPrompt,
            orbisPrompt = conversation.orbisPrompt,
            conversationModeInjectionIds = conversation.modeInjectionIds,
            conversationLorebookIds = conversation.lorebookIds,
            workspaceCwd = conversation.workspaceCwd,
            inputTransformers = listOf(
                OrbisContextPruningTransformer(me.rerere.rikkahub.data.ai.contextpruning.AndroidContextPruning.open(context, assistant.id, conversation.id)),
                TimeReminderTransformer, PromptInjectionTransformer, PlaceholderTransformer, OrbisEventTransformer,
                di.get<TemplateTransformer>(), WorkspaceReminderTransformer(di.get<WorkspaceRepository>()),
                OrbisQuotedReplyTransformer, OrbisUserMessageTimeTransformer),
            outputTransformers = listOf(ThinkTagTransformer),
            initialContextEpoch = conversation.compactionEpoch,
            readOnlyLocalMemory = true,
            emitTerminalEvidence = true,
            requireActiveTurn = stillCurrent,
            wakeSource = "hidden_decision",
        ).collect { }
        return executed
    }

    private fun sanitizedHistory(conversation: Conversation): List<UIMessage> =
        conversation.currentMessages.map { message ->
            message.copy(parts = message.parts.mapNotNull { part ->
                when (part) {
                    is UIMessagePart.Text, is UIMessagePart.Reasoning -> part
                    is UIMessagePart.Tool -> part.copy(output = part.output.filterIsInstance<UIMessagePart.Text>())
                    else -> null
                }
            })
        }

    private suspend fun runDecisionModel(
        rule: OrbisSentinelRule,
        conversation: Conversation,
        prompt: String,
        syntheticSource: String?,
        maxTokensOverride: Int?,
        stillCurrent: () -> Unit,
    ): String? {
        if (conversation.assistantId.toString() != rule.assistantId || conversation.id.toString() != rule.conversationId) return null
        val settings = di.get<SettingsStore>().settingsFlow.value
        val original = settings.assistants.singleOrNull { it.id == conversation.assistantId } ?: return null
        val decisionModelId = resolveAssistantBackgroundWakeModelId(
            settings = settings,
            assistant = original,
            primaryModelId = original.chatModelId ?: settings.chatModelId,
            isHiddenDecision = true,
            isBackgroundWakeEvent = false,
        )
        val originalModel = settings.findModelById(decisionModelId) ?: return null
        val model = originalModel.copy(tools = emptySet(), abilities = originalModel.abilities.filterNot { it == ModelAbility.TOOL }, customBodies = emptyList())
        val assistant = original.copy(streamOutput = false, customBodies = emptyList(), maxTokens = maxTokensOverride ?: original.maxTokens, enableWebSearch = false)
        val memory = di.get<MemoryRepository>()
        val memories = if (!legacyMemoryEnabled(assistant.enableMemory)) emptyList()
            else if (assistant.useGlobalMemory) memory.getGlobalMemories() else memory.getMemoriesOfAssistant(assistant.id.toString())
        val client = di.get<OkHttpClient>().newBuilder().retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build()
        val loop = GenerationLoop(context, ProviderManager(client, context), di.get<Json>(), di.get<OrbisMemoryRuntime>())
        val history = sanitizedHistory(conversation)
        var terminalText: String? = null
        loop.generateText(settings = settings.copy(networkSetting = settings.networkSetting.copy(enableAutoRetry = false)),
            model = model, messages = history + UIMessage.user(prompt).copy(isSynthetic = true,
                orbisEvent = syntheticSource?.let {
                    me.rerere.ai.ui.OrbisEventMetadata(
                        recordId = rule.id, source = it, eventId = rule.id,
                        receivedAt = System.currentTimeMillis())
                }), assistant = assistant,
            memories = memories, tools = emptyList(), maxSteps = 1, maxAutomaticContinuations = 0,
            conversationId = conversation.id, conversationSystemPrompt = conversation.customSystemPrompt,
            orbisPrompt = conversation.orbisPrompt, conversationModeInjectionIds = conversation.modeInjectionIds,
            conversationLorebookIds = conversation.lorebookIds, workspaceCwd = conversation.workspaceCwd,
            inputTransformers = listOf(
                OrbisContextPruningTransformer(me.rerere.rikkahub.data.ai.contextpruning.AndroidContextPruning.open(context, assistant.id, conversation.id)),
                TimeReminderTransformer, PromptInjectionTransformer, PlaceholderTransformer, OrbisEventTransformer,
                di.get<TemplateTransformer>(), WorkspaceReminderTransformer(di.get<WorkspaceRepository>()),
                OrbisQuotedReplyTransformer, OrbisUserMessageTimeTransformer),
            outputTransformers = listOf(ThinkTagTransformer), initialContextEpoch = conversation.compactionEpoch,
            readOnlyLocalMemory = true, emitTerminalEvidence = true, requireActiveTurn = stillCurrent,
            wakeSource = "hidden_decision",
        ).collect { chunk -> if (chunk is GenerationChunk.TerminalResponse) terminalText = chunk.evidence.text }
        return terminalText
    }
}
