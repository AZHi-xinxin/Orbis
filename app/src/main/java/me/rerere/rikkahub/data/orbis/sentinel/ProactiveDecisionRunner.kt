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
import me.rerere.rikkahub.data.model.withoutHistoricalReasoningEdits
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRuntime
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import okhttp3.OkHttpClient
import org.koin.core.context.GlobalContext
import java.security.MessageDigest
import kotlin.uuid.Uuid

/** Internal early-exit sentinel thrown once the first lightweight PAT durably commits. */
internal class LightweightPatCommittedStop : kotlinx.coroutines.CancellationException("lightweight_pat_committed")

internal sealed interface LightweightPatOutcome {
    data class Committed(val receipt: me.rerere.rikkahub.data.ai.tools.ExecutedPatReceipt) : LightweightPatOutcome
    data class Refused(val reasonCode: String) : LightweightPatOutcome
    data object Empty : LightweightPatOutcome
}

/**
 * Step guard for lightweight PAT execution:
 * - Before any PAT commits, enforces [stillCurrent] strictly so genuine external changes abort.
 * - Once the first PAT durably commits, converges immediately without treating our own PAT node
 *   as an external change or executing a second tool/model step.
 */
internal fun guardLightweightPatTurn(
    hasCommittedPat: () -> Boolean,
    stillCurrent: () -> Unit,
) {
    if (hasCommittedPat()) throw LightweightPatCommittedStop()
    stillCurrent()
}

/**
 * Persisted-semantic digest aligned with [me.rerere.rikkahub.data.repository.matchesSentinelPersistedSnapshot]:
 * ignores pure display/transient differences (`isPinned`, `title`, `chatSuggestions`, `folderId`,
 * `newConversation`, `MessageNode.isFavorite`, sub-ms `Instant` nanos) while covering every field
 * that affects ownership, history, branch selection, workspace, system prompt, or injections.
 */
internal fun sentinelPersistedSnapshotDigest(conversation: Conversation): String {
    val hash = MessageDigest.getInstance("SHA-256")
    fun feed(value: String) {
        hash.update(value.toByteArray(Charsets.UTF_8))
        hash.update(0)
    }
    feed(conversation.id.toString())
    feed(conversation.assistantId.toString())
    feed(conversation.consultation?.let { Json.encodeToString(it) }.orEmpty())
    feed(conversation.compactionEpoch.toString())
    feed(conversation.updateAt.toEpochMilli().toString())
    feed(conversation.customSystemPrompt.orEmpty())
    feed(Json.encodeToString(conversation.orbisPrompt))
    feed(Json.encodeToString(conversation.modeInjectionIds.map { it.toString() }.sorted()))
    feed(Json.encodeToString(conversation.lorebookIds.map { it.toString() }.sorted()))
    feed(conversation.workspaceCwd.orEmpty())
    feed(conversation.messageNodes.size.toString())
    conversation.messageNodes.forEach { node ->
        feed(node.id.toString())
        feed(node.selectIndex.toString())
        feed(Json.encodeToString(node.messages))
        // `isSynthetic` is @Transient on UIMessage (omitted from JSON) yet must remain protected.
        feed(node.messages.joinToString(",") { if (it.isSynthetic) "1" else "0" })
    }
    return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

/**
 * Digest identical to [sentinelPersistedSnapshotDigest] except invariant to pure historical
 * reasoning polish edits (projecting messages via [withoutHistoricalReasoningEdits] and omitting
 * `updateAt`). Any new human/AI message, recall, branch switch, prompt/lorebook/workspace/epoch
 * change, or ownership change still changes the digest.
 */
internal fun sentinelReasoningInvariantDigest(conversation: Conversation): String {
    val hash = MessageDigest.getInstance("SHA-256")
    fun feed(value: String) {
        hash.update(value.toByteArray(Charsets.UTF_8))
        hash.update(0)
    }
    feed(conversation.id.toString())
    feed(conversation.assistantId.toString())
    feed(conversation.consultation?.let { Json.encodeToString(it) }.orEmpty())
    feed(conversation.compactionEpoch.toString())
    feed(conversation.customSystemPrompt.orEmpty())
    feed(Json.encodeToString(conversation.orbisPrompt))
    feed(Json.encodeToString(conversation.modeInjectionIds.map { it.toString() }.sorted()))
    feed(Json.encodeToString(conversation.lorebookIds.map { it.toString() }.sorted()))
    feed(conversation.workspaceCwd.orEmpty())
    feed(conversation.messageNodes.size.toString())
    conversation.messageNodes.forEach { node ->
        feed(node.id.toString())
        feed(node.selectIndex.toString())
        feed(Json.encodeToString(node.messages.map { it.withoutHistoricalReasoningEdits() }))
        feed(node.messages.joinToString(",") { if (it.isSynthetic) "1" else "0" })
    }
    return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

/** No server-side copy, no tools, no UI publication, no OCR/screenshot, and no conversation writes. */
internal class ProactiveDecisionRunner(private val context: Context) {
    private val di get() = GlobalContext.get()
    suspend fun conversation(rule: OrbisSentinelRule): Conversation? =
        di.get<ConversationRepository>().getConversationById(Uuid.parse(rule.conversationId))
            ?.takeIf { it.assistantId.toString() == rule.assistantId && !it.isConsultation }

    suspend fun fingerprint(
        rule: OrbisSentinelRule,
        snapshot: Conversation? = null,
        requireImageInput: Boolean = false,
    ): String? {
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
            requireImageInput = requireImageInput,
        )
        val model = settings.findModelById(decisionModelId) ?: return null
        val provider = model.findProvider(settings.providers) ?: return null
        if (!provider.enabled || conversation.currentMessages.any { message -> message.getTools().any { !it.isExecuted || it.isPending } }) return null
        // Identity and configuration comparison only. No raw messages, prompt or key is persisted.
        val hash = MessageDigest.getInstance("SHA-256")
        listOf(
            sentinelPersistedSnapshotDigest(conversation),
            Json.encodeToString(assistant),
            Json.encodeToString(model),
            Json.encodeToString(provider),
            HostUserAddress(settings.displaySetting.hostUserAddress).value,
        ).forEach { hash.update(it.toByteArray()); hash.update(0) }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    suspend fun reasoningInvariantFingerprint(
        rule: OrbisSentinelRule,
        snapshot: Conversation? = null,
        requireImageInput: Boolean = false,
    ): String? {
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
            requireImageInput = requireImageInput,
        )
        val model = settings.findModelById(decisionModelId) ?: return null
        val provider = model.findProvider(settings.providers) ?: return null
        if (!provider.enabled || conversation.currentMessages.any { message -> message.getTools().any { !it.isExecuted || it.isPending } }) return null
        val hash = MessageDigest.getInstance("SHA-256")
        listOf(
            sentinelReasoningInvariantDigest(conversation),
            Json.encodeToString(assistant),
            Json.encodeToString(model),
            Json.encodeToString(provider),
            HostUserAddress(settings.displaySetting.hostUserAddress).value,
        ).forEach { hash.update(it.toByteArray()); hash.update(0) }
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
        reminderOverride: String? = null,
        localImageUri: String? = null,
        stillCurrent: () -> Unit,
    ): HiddenWakeupChoice? {
        if (conversation.assistantId.toString() != rule.assistantId || conversation.id.toString() != rule.conversationId) return null
        val settings = di.get<SettingsStore>().settingsFlow.value
        val prompt = wakeupHiddenJudgmentPrompt(reminderOverride ?: rule.prompt, facts, HostUserAddress(settings.displaySetting.hostUserAddress))
        val terminalText = runDecisionModel(
            rule = rule,
            conversation = conversation,
            prompt = prompt,
            syntheticSource = if (facts.sourceKind == "body_drive") "body_drive.${rule.id}" else "${facts.sourceKind}.${rule.id}",
            maxTokensOverride = null,
            localImageUri = localImageUri,
            stillCurrent = stillCurrent,
        )
        return parseHiddenWakeupChoice(terminalText, facts.allowedChoices)
    }

    /**
     * Lightweight PAT-only execution stage (14586 §3): exposes ONLY `orbis_pat(action="pat")`,
     * never persists an assistant chat bubble, converges immediately on the first committed PAT,
     * and returns the executed pat receipt (if any).
     */
    suspend fun executeLightweightPat(
        rule: OrbisSentinelRule,
        conversation: Conversation,
        facts: HiddenJudgmentFacts,
        appendSilentPat: suspend (me.rerere.ai.ui.OrbisPatMetadata) -> Unit,
        stillCurrent: () -> Unit,
    ): me.rerere.rikkahub.data.ai.tools.ExecutedPatReceipt? = when (
        val outcome = executeLightweightPatInternal(
            rule = rule,
            conversation = conversation,
            facts = facts,
            appendSilentPat = appendSilentPat,
            commitSilentPat = null,
            stillCurrent = stillCurrent,
        )
    ) {
        is LightweightPatOutcome.Committed -> outcome.receipt
        else -> null
    }

    /**
     * Strict transactional PAT-only stage for refusable sentinels: validates persisted conversation
     * ownership & snapshot match on write (never resurrecting deleted chats), converges immediately
     * after the first committed PAT, and distinguishes committed, refused, and empty outcomes.
     */
    suspend fun executeLightweightPatStrict(
        rule: OrbisSentinelRule,
        conversation: Conversation,
        facts: HiddenJudgmentFacts,
        commitSilentPat: suspend (me.rerere.ai.ui.OrbisPatMetadata) -> String?,
        reminderOverride: String? = null,
        localImageUri: String? = null,
        stillCurrent: () -> Unit,
    ): LightweightPatOutcome = executeLightweightPatInternal(
        rule = rule,
        conversation = conversation,
        facts = facts,
        appendSilentPat = {},
        commitSilentPat = commitSilentPat,
        reminderOverride = reminderOverride,
        localImageUri = localImageUri,
        stillCurrent = stillCurrent,
    )

    private suspend fun executeLightweightPatInternal(
        rule: OrbisSentinelRule,
        conversation: Conversation,
        facts: HiddenJudgmentFacts,
        appendSilentPat: suspend (me.rerere.ai.ui.OrbisPatMetadata) -> Unit,
        commitSilentPat: (suspend (me.rerere.ai.ui.OrbisPatMetadata) -> String?)?,
        reminderOverride: String? = null,
        localImageUri: String? = null,
        stillCurrent: () -> Unit,
    ): LightweightPatOutcome {
        if (conversation.assistantId.toString() != rule.assistantId || conversation.id.toString() != rule.conversationId) {
            return LightweightPatOutcome.Refused("pat_target_owner_changed")
        }
        val settings = di.get<SettingsStore>().settingsFlow.value
        val original = settings.assistants.singleOrNull { it.id == conversation.assistantId }
            ?: return LightweightPatOutcome.Refused("pat_target_owner_changed")
        val patModelId = resolveAssistantBackgroundWakeModelId(
            settings = settings,
            assistant = original,
            primaryModelId = original.chatModelId ?: settings.chatModelId,
            isHiddenDecision = true,
            isBackgroundWakeEvent = false,
            requireImageInput = localImageUri != null,
            requireToolAbility = true,
        )
        val originalModel = settings.findModelById(patModelId) ?: return LightweightPatOutcome.Empty
        val model = originalModel.copy(customBodies = emptyList())
        val assistant = original.copy(streamOutput = false, customBodies = emptyList(), enableWebSearch = false)
        val memory = di.get<MemoryRepository>()
        val memories = if (!legacyMemoryEnabled(assistant.enableMemory)) emptyList()
            else if (assistant.useGlobalMemory) memory.getGlobalMemories() else memory.getMemoriesOfAssistant(assistant.id.toString())
        val client = di.get<OkHttpClient>().newBuilder().retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build()
        val loop = GenerationLoop(context, ProviderManager(client, context), di.get<Json>(), di.get<OrbisMemoryRuntime>())
        val address = HostUserAddress(settings.displaySetting.hostUserAddress)
        var executed: me.rerere.rikkahub.data.ai.tools.ExecutedPatReceipt? = null
        var refusedCode: String? = null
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
            commitSilentPat = commitSilentPat,
            onPatRefused = { code -> if (refusedCode == null) refusedCode = code },
        )
        val prompt = lightweightPatStagePrompt(reminderOverride ?: rule.prompt, facts, address)
        val canAttachPatImage = localImageUri != null && me.rerere.ai.provider.Modality.IMAGE in originalModel.inputModalities
        val patParts = buildList<UIMessagePart> {
            add(UIMessagePart.Text(prompt))
            if (canAttachPatImage) add(UIMessagePart.Image(localImageUri!!))
        }
        val history = sanitizedHistory(conversation)
        try {
            loop.generateText(
                settings = settings.copy(networkSetting = settings.networkSetting.copy(enableAutoRetry = false)),
                model = model,
                messages = history + UIMessage.user(prompt).copy(parts = patParts, isSynthetic = true),
                assistant = assistant,
                memories = memories,
                tools = listOf(patTool),
                // Single step: execute at most one PAT tool call and converge without a wasted second LLM step.
                maxSteps = 1,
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
                requireActiveTurn = { guardLightweightPatTurn({ executed != null }, stillCurrent) },
                wakeSource = "hidden_decision",
            ).collect { }
        } catch (_: LightweightPatCommittedStop) {
            // Expected immediate convergence right after the first PAT durably commits.
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            if (executed != null) return LightweightPatOutcome.Committed(checkNotNull(executed))
            throw cancel
        } catch (error: Exception) {
            if (executed != null) return LightweightPatOutcome.Committed(checkNotNull(executed))
            throw error
        }
        return when {
            executed != null -> LightweightPatOutcome.Committed(checkNotNull(executed))
            refusedCode != null -> LightweightPatOutcome.Refused(checkNotNull(refusedCode))
            else -> LightweightPatOutcome.Empty
        }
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
        localImageUri: String? = null,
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
            requireImageInput = localImageUri != null,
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
        val canAttachImage = localImageUri != null && me.rerere.ai.provider.Modality.IMAGE in originalModel.inputModalities
        val decisionParts = buildList<UIMessagePart> {
            add(UIMessagePart.Text(prompt))
            if (canAttachImage) add(UIMessagePart.Image(localImageUri!!))
        }
        var terminalText: String? = null
        loop.generateText(settings = settings.copy(networkSetting = settings.networkSetting.copy(enableAutoRetry = false)),
            model = model, messages = history + UIMessage.user(prompt).copy(parts = decisionParts, isSynthetic = true,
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
