package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.ai.mcp.mcpModelName
import me.rerere.rikkahub.data.ai.mcp.requireUniqueMcpModelNames
import me.rerere.rikkahub.data.ai.mcp.withMcpModelName

import me.rerere.rikkahub.data.model.recallableAiReplies

import android.util.Log
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import me.rerere.rikkahub.data.orbis.OrbisGames
import me.rerere.rikkahub.data.orbis.OrbisMiniGames
import me.rerere.rikkahub.data.orbis.OrbisStickers
import me.rerere.rikkahub.data.orbis.OrbisPhones
import me.rerere.rikkahub.data.orbis.cloudtools.CloudToolsEngine
import me.rerere.rikkahub.data.orbis.contact.OrbisNotificationSpeechScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import me.rerere.ai.core.HostToolApproval
import me.rerere.rikkahub.data.ai.approval.ToolApprovalStore
import me.rerere.rikkahub.data.ai.approval.approvalFingerprint
import me.rerere.rikkahub.data.ai.approval.bindToolApproval
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpElicitationOwner
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellStatus

private const val TAG = "ChatToolFactory"

private class McpElicitationContext(val owner: McpElicitationOwner) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<McpElicitationContext>
}

internal fun shouldUseExternalWebSearch(assistant: Assistant, model: Model): Boolean {
    return assistant.enableWebSearch && BuiltInTools.Search !in model.tools
}

class InvalidMcpServerNamesException(val names: List<String>) :
    IllegalStateException("Invalid MCP server names: ${names.joinToString(", ")}")

/** Conversation ownership, not the currently selected UI tab, determines the MCP catalogue. */
internal fun mcpToolsForAssistant(settings: Settings, assistant: Assistant) = settings.mcpServers
    .filter { it.commonOptions.enable && it.id in assistant.mcpServers &&
        !me.rerere.rikkahub.data.orbis.plugins.isPluginMcpConfig(it) }
    .flatMap { server -> server.commonOptions.tools.filter { it.enable }
        .map { Triple(server.id, server.commonOptions.name, it) } }

/** Creates the complete tool set for one generation run, including approval resumption. */
class ChatToolFactory(
    private val json: Json,
    private val memoryRepository: MemoryRepository,
    private val conversationRepository: ConversationRepository,
    private val localTools: LocalTools,
    private val mcpManager: McpManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
    private val context: Context,
    private val cloudTools: CloudToolsEngine? = null,
    private val settingsStore: SettingsStore? = null,
    private val orbisMemoryRepository: me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRepository? = null,
) {
    private val stImageAttachments = StMemoryImageAttachmentRegistry()

    private fun hostWorkspaceId(assistant: Assistant, consultation: Boolean): String? =
        assistant.workspaceId?.toString() ?: if (BuildConfig.ORBIS_ENABLED && !consultation && settingsStore != null)
            me.rerere.rikkahub.data.orbis.integration.AiWorkspacePreparation.defaultId(assistant.id.toString())
        else null

    suspend fun createTools(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        workspaceCwd: String? = null,
        conversationId: String? = null,
        voiceCallId: String? = null,
        allowAmbientCallBinding: Boolean = true,
        boundaryPauseAllowed: () -> Boolean = { false },
        consultationReferenceOnly: Boolean = false,
        imageSourceMessageIds: Set<kotlin.uuid.Uuid>? = null,
        onWorkshopAccepted: ((me.rerere.rikkahub.data.orbis.workshop.WorkshopJob) -> Unit)? = null,
        readActiveConversation: (suspend () -> me.rerere.rikkahub.data.model.Conversation?)? = null,
        recallOwnMessage: (suspend (kotlin.uuid.Uuid) -> Boolean)? = null,
        editHistoricalReasoning: (suspend (kotlin.uuid.Uuid, kotlin.uuid.Uuid, (me.rerere.ai.ui.UIMessage) -> me.rerere.ai.ui.UIMessage) -> me.rerere.ai.ui.UIMessage)? = null,
        optimizeHistoricalReasoning: (suspend (
            scope: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope,
            includeAllHistory: Boolean,
            recentCount: Int,
            messageIds: List<kotlin.uuid.Uuid>,
        ) -> me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningUndoBatch)? = null,
        updateConversationPrompt: (suspend ((me.rerere.rikkahub.data.model.OrbisConversationPrompt) ->
            me.rerere.rikkahub.data.model.OrbisConversationPrompt) -> me.rerere.rikkahub.data.model.OrbisConversationPrompt)? = null,
        expectedTurnEvent: me.rerere.ai.ui.OrbisEventMetadata? = null,
        atlasTurnInputMessages: List<me.rerere.ai.ui.UIMessage>? = null,
        includePersonalPlugins: Boolean = true,
    ): List<Tool> {
        val personalPluginToolNames = mutableSetOf<String>()
        val externalToolNames = mutableSetOf<String>()
        var builtChatToolsRef: List<Tool> = emptyList()
        val hostAddress = HostUserAddress(settings.displaySetting.hostUserAddress)
        val imageConversationId = conversationId?.let(kotlin.uuid.Uuid::parse)
        // Use the generation's owner-bound continuation, never the currently selected UI tab.
        val readBoundConversation: suspend () -> me.rerere.rikkahub.data.model.Conversation? = {
            (if (readActiveConversation != null) readActiveConversation()
            else imageConversationId?.let { conversationRepository.getConversationById(it) })
                ?.takeIf { it.id == imageConversationId && it.assistantId == assistant.id }
        }
        return buildList {
        // Wake records share archive storage, but remain ordinary original-window turns.
        val liveVoiceCallId = voiceCallId.takeUnless {
            expectedTurnEvent?.source?.let { me.rerere.rikkahub.data.orbis.isVoiceWakeEventSource(it) } == true
        }
        if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && settingsStore != null) {
            if(conversationId!=null && liveVoiceCallId==null) {
                val gameRecords=me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveStore(context)
                val tabletopAssistantId=assistant.id.toString()
                if(gameRecords.hasRecordsOrPending(tabletopAssistantId))add(me.rerere.rikkahub.data.orbis.tabletop.gameArchiveTool(context,tabletopAssistantId))
                if(gameRecords.hasSubmittablePendingOrExpired(tabletopAssistantId))add(me.rerere.rikkahub.data.orbis.tabletop.gameArchiveSubmitTool(context,tabletopAssistantId))
                val tabletop=me.rerere.rikkahub.data.orbis.tabletop.TabletopConversationHost.get(context)
                // Pin an active tabletop game to the window chosen when joining: chatting in another
                // window must not hijack the game sentinel or inject live game tools into unrelated context.
                if(tabletop.isBoundToConversation(assistant.id.toString(),conversationId)) {
                    addAll(tabletop.tools(assistant.id.toString(),me.rerere.ai.provider.Modality.IMAGE in model.inputModalities))
                }
                val encounter = me.rerere.rikkahub.data.orbis.encounter.EncounterConversationHost.get(context)
                val assistantIdText = assistant.id.toString()
                if (encounter.isSeatedInAnotherConversation(assistantIdText, conversationId)) {
                    add(
                        me.rerere.rikkahub.data.orbis.encounter.createEncounterEntryJoinTool(
                            host = encounter,
                            assistantId = assistantIdText,
                            conversationId = conversationId,
                        )
                    )
                } else {
                    addAll(
                        me.rerere.rikkahub.data.orbis.encounter.createEncounterCompanionTools(
                            host = encounter,
                            assistantId = assistantIdText,
                            conversationId = conversationId,
                            allowUnboundCatalog = true,
                        )
                    )
                }
                if(LocalToolOption.CardTable in assistant.localTools) {
                    add(me.rerere.rikkahub.data.orbis.tabletop.cardTableLobbyTool(context,assistant.id.toString(),conversationId) {
                        settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.localTools?.contains(LocalToolOption.CardTable)==true
                    })
                }
                if(LocalToolOption.HeartPrison in assistant.localTools) {
                    add(me.rerere.rikkahub.data.orbis.tabletop.heartPrisonLobbyTool(context,assistant.id.toString(),conversationId) {
                        settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.localTools?.contains(LocalToolOption.HeartPrison)==true
                    })
                }
                if(LocalToolOption.DrawGuess in assistant.localTools) {
                    add(me.rerere.rikkahub.data.orbis.tabletop.drawGuessLobbyTool(context,assistant.id.toString(),conversationId) {
                        settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.localTools?.contains(LocalToolOption.DrawGuess)==true
                    })
                }
                if(LocalToolOption.Undercover in assistant.localTools) {
                    add(me.rerere.rikkahub.data.orbis.tabletop.undercoverLobbyTool(context,assistant.id.toString(),conversationId) {
                        settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.localTools?.contains(LocalToolOption.Undercover)==true
                    })
                }
                if(LocalToolOption.Werewolf in assistant.localTools) {
                    add(me.rerere.rikkahub.data.orbis.tabletop.werewolfLobbyTool(context,assistant.id.toString(),conversationId) {
                        settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.localTools?.contains(LocalToolOption.Werewolf)==true
                    })
                }
            }

            if (assistant.allowHumanThought) add(humanThoughtTool(assistant.id,
                { settingsStore.settingsFlow.value }, { transform -> settingsStore.update(transform) }))
            add(externalWakeDisplayTool(
                read = { settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.externalWakeDisplayRules.orEmpty() },
                update = { transform ->
                    check(settingsStore.update { latest ->
                        require(latest.assistants.any { it.id == assistant.id }) { "当前 AI 已不存在。" }
                        latest.copy(assistants = latest.assistants.map {
                            if (it.id == assistant.id) it.copy(externalWakeDisplayRules = transform(it.externalWakeDisplayRules)) else it
                        })
                    }) { "显示规则保存失败，请重试。" }
                },
            ))
            if (settings.aiGlobalObservation) add(observationWindowsTool(
                enabled = { settingsStore.settingsFlow.value.aiGlobalObservation &&
                    settingsStore.settingsFlow.value.getAssistantById(assistant.id) != null },
                read = { limit, offset -> conversationRepository.observationWindows(assistant.id.toString(), limit, offset) }))
            add(connectionProposalTool(settingsStore, assistant.id.toString(), address = hostAddress) { proposal, guide ->
                if (conversationId != null) {
                    val queue = me.rerere.rikkahub.data.orbis.integration.connectionSetupQueue
                    if (proposal == null) queue.offerGuide(assistant.id.toString(), conversationId)
                    else queue.offer(conversationId, proposal, guide)
                }
            })
            if (LocalToolOption.SelfCheck in assistant.localTools || LocalToolOption.AgentWork in assistant.localTools) {
                val selfCheck = me.rerere.rikkahub.data.orbis.diagnostics.SelfCheckHost(context, settingsStore, mcpManager, workspaceRepository)
                add(createOrbisSelfCheckTool(
                    enabled = { settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.localTools?.any {
                        it == LocalToolOption.SelfCheck || it == LocalToolOption.AgentWork } == true },
                    check = { selfCheck.check(assistant.id.toString(), it, conversationId, hostAddress) }, address = hostAddress,
                ))
            }
            if (LocalToolOption.AgentWork in assistant.localTools) {
                add(me.rerere.rikkahub.data.orbis.agentwork.discoveryTool { emptyList() })
                if (conversationId != null) add(me.rerere.rikkahub.data.orbis.agentwork.taskTool(
                    me.rerere.rikkahub.data.orbis.agentwork.agentTasks(context, assistant.id.toString()), conversationId,
                    enabled = { settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.localTools?.contains(LocalToolOption.AgentWork) == true }, address = hostAddress))
            }
            if (LocalToolOption.Root in assistant.localTools) {
                add(me.rerere.rikkahub.data.orbis.root.rootTool(context) {
                    settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.localTools?.contains(LocalToolOption.Root) == true
                })
            }
            if (LocalToolOption.Shizuku in assistant.localTools) {
                add(me.rerere.rikkahub.data.orbis.shizuku.shizukuTool(context) {
                    settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.localTools?.contains(LocalToolOption.Shizuku) == true
                })
            }
            if (LocalToolOption.PhoneControl in assistant.localTools && conversationId != null) {
                add(me.rerere.rikkahub.data.orbis.agentwork.PhoneControlHost(context, assistant.id.toString(), conversationId, settingsStore, address = hostAddress).tool())
            }
            var stRuntimeWorkspaceForRun: String? = null
            add(orbisSelfConfigurationTool(settingsStore, assistant.id.toString(), context, mcpManager, workspaceRepository,
                address = hostAddress, stRuntimeWorkspaceForRun = { stRuntimeWorkspaceForRun }, currentConversationId = conversationId))
            val ownerIdForFolding = assistant.id.toString()
            add(me.rerere.rikkahub.data.orbis.agentwork.createOrbisToolFoldingTool(
                readState = {
                    settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.let { current ->
                        me.rerere.rikkahub.data.orbis.agentwork.OrbisToolFoldingSnapshot(
                            enabled = current.orbisDeferredToolsEnabled,
                            config = current.orbisToolFolding,
                        )
                    }
                },
                saveState = { enabled, config ->
                    var targetPresent = false
                    val persisted = settingsStore.update { current ->
                        val (next, found) = me.rerere.rikkahub.ui.pages.orbis.orbisSettingsWithToolFoldingChecked(
                            current = current,
                            ownerId = ownerIdForFolding,
                            enabled = enabled,
                            config = config,
                        )
                        targetPresent = found
                        next
                    }
                    persisted && targetPresent
                },
                catalogProvider = { builtChatToolsRef },
                discoveryStore = me.rerere.rikkahub.data.orbis.agentwork.OrbisToolDiscoveryStore.open(context, ownerIdForFolding),
            ))
            hostWorkspaceId(assistant, consultationReferenceOnly)?.let { workspaceId ->
                val owner = assistant.id.toString()
                fun currentBinding() = settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.workspaceId?.toString() == workspaceId
                val stHost = me.rerere.rikkahub.data.orbis.st.StRuntimeHost.get(context)
                val stWorkspace = workspaceRepository.getById(workspaceId)
                val sessionHost = me.rerere.rikkahub.data.orbis.workspace.WorkspaceSessionHost.get(context)
                if (stWorkspace != null && currentBinding() && sessionHost.enabled(stWorkspace.root)) {
                    add(workspaceSessionTool(sessionHost,
                        me.rerere.workspace.WorkspaceSessionScope(owner,workspaceId,stWorkspace.root),
                        workspaceRepository,stWorkspace.toolApprovalOverrides()))
                }
                if (stWorkspace != null && currentBinding() && stHost.enabled(stWorkspace.root)) {
                    stRuntimeWorkspaceForRun = workspaceId
                    add(createOrbisStRuntimeTool(
                        allowed = { currentBinding() && stHost.enabled(stWorkspace.root) &&
                            workspaceRepository.getById(workspaceId)?.let {
                                it.root == stWorkspace.root && it.shellStatus == me.rerere.workspace.WorkspaceShellStatus.READY.name
                            } == true },
                        start = { stHost.requestStart(stWorkspace.root, owner, it) },
                        status = { stHost.current(stWorkspace.root) },
                        stop = { stHost.stop(stWorkspace.root) },
                    ))
                }
                val ombreHost = me.rerere.rikkahub.data.orbis.ombre.OmbreRuntimeHost.get(context)
                if (me.rerere.rikkahub.data.orbis.ombre.OMBRE_RUNTIME_ENTRY_ENABLED &&
                    stWorkspace != null && currentBinding() && ombreHost.enabled(stWorkspace.root)) {
                    add(createOrbisOmbreRuntimeTool(
                        allowed = { currentBinding() && ombreHost.enabled(stWorkspace.root) &&
                            workspaceRepository.getById(workspaceId)?.shellStatus == me.rerere.workspace.WorkspaceShellStatus.READY.name },
                        start = { ombreHost.requestStart(stWorkspace.root, owner, it) },
                        status = { ombreHost.current(stWorkspace.root) }, stop = { ombreHost.stop(stWorkspace.root) },
                    ))
                }
                add(createOrbisBackupTool(workspaceId, ::currentBinding,
                    readFile = { path ->
                        check(currentBinding() && workspaceRepository.getById(workspaceId) != null)
                        val chunk = workspaceRepository.readNativeChunk(workspaceId, path, 0,
                            me.rerere.rikkahub.data.sync.BackupRecoveryConnection.MAX_BYTES, null)
                        require(chunk.eof && chunk.totalBytes <= me.rerere.rikkahub.data.sync.BackupRecoveryConnection.MAX_BYTES)
                        chunk.text.toByteArray(Charsets.UTF_8)
                    },
                    bind = { connection, automatic, secrets ->
                        check(currentBinding() && workspaceRepository.getById(workspaceId) != null)
                        check(settingsStore.update { me.rerere.rikkahub.data.sync.AiBackupBinding.bind(
                            it, owner, workspaceId, connection, automatic, secrets) })
                        if (automatic) me.rerere.rikkahub.data.sync.AutoBackupRuntime.now(context)
                    },
                    status = {
                        check(currentBinding() && workspaceRepository.getById(workspaceId) != null)
                        me.rerere.rikkahub.data.sync.AiBackupOperations.status(
                            context, owner, workspaceId, settingsStore.settingsFlow.value)
                    },
                    request = { action ->
                        val live = settingsStore.settingsFlow.value
                        check(currentBinding() && workspaceRepository.getById(workspaceId) != null &&
                            me.rerere.rikkahub.data.sync.AiBackupBinding.owns(live, owner, workspaceId))
                        if (action == "save_now") {
                            check(live.autoBackup.enabled) { "automatic_backup_disabled" }
                            me.rerere.rikkahub.data.sync.AutoBackupRuntime.now(context)
                        } else me.rerere.rikkahub.data.sync.AiBackupOperations.enqueue(context, action, owner, workspaceId, live)
                    }))
            }
        }
        if (BuildConfig.ORBIS_ENABLED && orbisMemoryRepository != null) {
            add(buildOrbisMemoryTool(assistant.id.toString(),
                assistantExists = { (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id) != null },
                readOnly = consultationReferenceOnly,
                libraries = { me.rerere.rikkahub.data.orbis.memory.sharedMemoryOwners(assistant.id,
                    (settingsStore?.settingsFlow?.value ?: settings).assistants) },
                executeMemory = { owner, request, key ->
                    val owners = me.rerere.rikkahub.data.orbis.memory.sharedMemoryOwners(assistant.id,
                        (settingsStore?.settingsFlow?.value ?: settings).assistants).keys
                    val result = orbisMemoryRepository.executeShared(owner, owners, request, key)
                    val liveOwners = me.rerere.rikkahub.data.orbis.memory.sharedMemoryOwners(assistant.id,
                        (settingsStore?.settingsFlow?.value ?: settings).assistants).keys
                    if (!liveOwners.containsAll(owners)) memoryToolError("memory_scope_changed", "记忆连通范围已变更，请按当前设置重新查询。")
                    else result
                }))
        }
        if (me.rerere.rikkahub.data.ai.legacyMemoryEnabled(assistant.enableMemory)) {
            val memoryAssistantId = if (assistant.useGlobalMemory) {
                MemoryRepository.GLOBAL_MEMORY_ID
            } else {
                assistant.id.toString()
            }
            addAll(
                buildMemoryTools(
                    json = json,
                    onCreation = { content -> memoryRepository.addMemory(memoryAssistantId, content) },
                    onUpdate = { id, content -> memoryRepository.updateContent(id, content) },
                    onDelete = { id -> memoryRepository.deleteMemory(id) },
                )
            )
        }
        if (shouldUseExternalWebSearch(assistant, model)) {
            addAll(createSearchTools(settings))
        }
        val wakeId = expectedTurnEvent?.source?.takeIf { me.rerere.rikkahub.data.orbis.isVoiceWakeEventSource(it) }
            ?.removePrefix("voice_wake.")
        addAll(withContext(Dispatchers.IO) { localTools.getTools(assistant.localTools,
            conversationId?.let { OrbisNotificationSpeechScope(assistant.id.toString(), it) }, hostAddress) }
            .filterNot { wakeId != null && it.name == "text_to_speech" })
        if (wakeId != null && conversationId != null) {
            // The explicit human wake switch grants this tool for this bound turn only.
            val runtime = me.rerere.rikkahub.service.VoiceWakeRuntime.get(context)
            if (runtime.accepts(wakeId, assistant.id.toString(), conversationId)) add(localTools.wakeTtsTool {
                runtime.speak(wakeId, assistant.id.toString(), conversationId, it)
            })
        }
        if (assistant.enableRecentChatsReference) {
            addAll(createConversationTools(conversationRepository, assistant.id,
                allAssistants = assistant.orbisHistoryAcrossAssistants,
                enabled = {
                    val live = (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id)
                    live?.enableRecentChatsReference == true &&
                        live.orbisHistoryAcrossAssistants == assistant.orbisHistoryAcrossAssistants
                }))
        }
        if (assistant.workspaceId == null) {
            hostWorkspaceId(assistant, consultationReferenceOnly)?.let { expectedId ->
                addAll(createPreparedWorkspaceTools(expectedId, workspaceRepository,
                    stillBound = { settingsStore?.settingsFlow?.value?.getAssistantById(assistant.id)?.workspaceId?.toString() == expectedId }, address = hostAddress))
            }
        } else {
            addAll(createWorkspaceToolsIfReady(
                workspaceId = assistant.workspaceId.toString(),
                cwd = workspaceCwd,
                consultationReferenceOnly = consultationReferenceOnly,
                address = hostAddress,
                assistantId = assistant.id,
                settings = settings,
                supportsImages = me.rerere.ai.provider.Modality.IMAGE in model.inputModalities,
            ))
        }
        if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && settingsStore != null) {
            assistant.workspaceId?.toString()?.let { wsId ->
                add(createWorkspaceApkTool(
                    owner = assistant.id.toString(),
                    workspaceId = wsId,
                    workspaceRepository = workspaceRepository,
                    stillBound = {
                        settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.workspaceId?.toString() == wsId
                    },
                    address = hostAddress,
                ))
            }
        }
        if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && settingsStore != null) {
            val safOwner = assistant.id.toString()
            val safGrants = me.rerere.rikkahub.data.orbis.workspace.AssistantSafWorkspaceGrants.forContext(context, safOwner)
            if (withContext(Dispatchers.IO) { safGrants.list().isNotEmpty() }) {
                add(createWorkspaceSafTool(
                    owner = safOwner,
                    grants = safGrants,
                    access = me.rerere.rikkahub.data.orbis.workspace.AndroidSafTreeAccess(context),
                    assistantStillValid = { settingsStore.settingsFlow.value.getAssistantById(assistant.id) != null },
                    address = hostAddress,
                ))
            }
        }
        if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && settingsStore != null && LocalToolOption.SkillBinding in assistant.localTools) {
            assistant.workspaceId?.toString()?.let { workspace ->
                add(workspaceSkillTool(context,assistant.id.toString(),workspace,workspaceRepository,hostAddress) {
                    settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.let {live->
                        live.workspaceId?.toString()==workspace && LocalToolOption.SkillBinding in live.localTools
                    }==true
                })
            }
        }
        if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && settingsStore != null &&
            LocalToolOption.TabletopSubmission in assistant.localTools && liveVoiceCallId == null) {
            assistant.workspaceId?.toString()?.let { workspace ->
                add(me.rerere.rikkahub.data.orbis.tabletop.tabletopSubmissionTool(context,assistant.id.toString(),workspace,workspaceRepository) {
                    settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.let { live ->
                        live.workspaceId?.toString()==workspace && LocalToolOption.TabletopSubmission in live.localTools
                    }==true
                })
            }
        }
        if (assistant.enabledSkills.isNotEmpty()) {
            addAll(
                createSkillTools(
                    enabledSkills = assistant.enabledSkills,
                    allSkills = skillManager.listSkills(),
                )
            )
        }

        val mcpTools = mcpToolsForAssistant(settings, assistant)
        val invalidNames = mcpTools
            .map { it.second }
            .distinct()
            .filter { name -> name.isEmpty() || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }
        if (invalidNames.isNotEmpty()) {
            throw InvalidMcpServerNamesException(invalidNames)
        }
        val imageDestinations = if (conversationId == null || imageSourceMessageIds == null) emptyList() else mcpTools
            .filter { it.third.name in setOf("store_memory_image", "stbrain_manage") &&
                mcpManager.supportsMemoryImageUploads(it.first) &&
                me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(context).permits(assistant.id.toString(), "mcp", it.first.toString()) }
            .groupBy { it.first }.map { (serverId, entries) ->
                val server = settings.mcpServers.first { it.id == serverId }
                val store = entries.firstOrNull { it.third.name == "store_memory_image" } ?: entries.first()
                StImageDestination(serverId, approvalFingerprint(json.encodeToString(server)), store.second,
                    mcpModelName("mcp__${store.second}__${store.third.name}"))
            }
        if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && conversationId != null) {
            val currentEvent = readBoundConversation()?.currentMessages?.lastOrNull {
                it.role == me.rerere.ai.core.MessageRole.USER
            }?.orbisEvent
            val preparation = me.rerere.rikkahub.data.orbis.market.prepareMarketSave(
                expectedTurnEvent, currentEvent, assistant.id.toString(), conversationId,
                LocalToolOption.LocalGallery in assistant.localTools,
            ) { id -> me.rerere.rikkahub.data.orbis.market.MarketDeliveries(context).read(id) }
            preparation.diagnostic?.let { code ->
                me.rerere.rikkahub.data.orbis.diagnostics.DiagnosticJournal.record(
                    context, assistant.id.toString(), "tool", code)
            }
            val marketEvent = preparation.event
            val delivery = preparation.delivery
            if (marketEvent != null && delivery != null) {
                add(me.rerere.rikkahub.data.orbis.market.marketSaveTool(context, delivery, hostAddress) {
                    val live = settingsStore?.settingsFlow?.value?.getAssistantById(assistant.id)
                    val event = org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.service.ChatService>()
                        .orbisEvents.inbox.get(marketEvent.recordId)
                    live != null && (delivery.category == "extra" || LocalToolOption.LocalGallery in live.localTools) &&
                        readBoundConversation()?.currentMessages?.lastOrNull { it.role == me.rerere.ai.core.MessageRole.USER }
                            ?.orbisEvent?.recordId == marketEvent.recordId &&
                        event != null && event.state in setOf("generating", "pending_tool") &&
                        me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinels.open(context).mayDeliver(event)
                })
            }
        }
        if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && conversationId != null && liveVoiceCallId == null &&
            LocalToolOption.Topics in assistant.localTools) {
            add(me.rerere.rikkahub.data.orbis.market.topicsTool(context,assistant.id.toString(),conversationId,hostAddress))
        }
        val presentChatImage: suspend (me.rerere.ai.ui.UIMessagePart.Image) -> List<me.rerere.ai.ui.UIMessagePart> = { image ->
            val ctx = me.rerere.rikkahub.data.ai.transformers.TransformerContext(context, model, assistant, settings)
            val message = me.rerere.ai.ui.UIMessage.user("").copy(parts = listOf(image))
            if (me.rerere.ai.provider.Modality.IMAGE in model.inputModalities) listOf(image)
            else if (image.url.startsWith("file:"))
                me.rerere.rikkahub.data.ai.transformers.OcrTransformer.transform(ctx, listOf(message)).single().parts
            else listOf(me.rerere.ai.ui.UIMessagePart.Text("当前模型不支持直接看图，且此图片无法使用本地识别。"))
        }
        if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && settingsStore != null &&
            LocalToolOption.Community in assistant.localTools && conversationId != null && liveVoiceCallId == null) {
            val allowed = { settingsStore.settingsFlow.value.getAssistantById(assistant.id)?.localTools?.contains(LocalToolOption.Community)==true }
            val images = readBoundConversation()?.let { current ->
                me.rerere.rikkahub.data.orbis.community.CommunityChatImages.capture(current,readBoundConversation, hostAddress) {
                    check(allowed()) { "社区参与已关闭" }
                }
            }
            add(me.rerere.rikkahub.data.orbis.community.CommunityRuntime.tool(context,assistant.id.toString(),conversationId,
                supportsImages = me.rerere.ai.provider.Modality.IMAGE in model.inputModalities,
                allowed = allowed, chatImages = images, address = hostAddress))
        }
        if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && imageConversationId != null &&
            !assistant.sendHistoryImages && imageSourceMessageIds != null) {
            val current = readBoundConversation()
            if (current != null) {
                val scope = ChatImageReadScope.capture(current, imageSourceMessageIds)
                add(createChatImageReadTool(scope, readBoundConversation,
                    enabled = { (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id)?.sendHistoryImages == false },
                    present = presentChatImage))
            }
        }
        if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && imageConversationId != null) {
            if (LocalToolOption.ConversationSettings in assistant.localTools && updateConversationPrompt != null) {
                add(createOrbisConversationSettingsTool(
                    enabled = { (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id)
                        ?.localTools?.contains(LocalToolOption.ConversationSettings) == true },
                    read = { checkNotNull(readBoundConversation()) { "当前会话已不存在" }.orbisPrompt },
                    update = updateConversationPrompt,
                ))
            }
            add(createOrbisConversationHistoryTool(assistant.id, imageConversationId, readBoundConversation,
                listRemoved = { current, limit, offset -> conversationRepository.listRemovedHistory(current, limit, offset) },
                readRemoved = { current, message -> conversationRepository.readRemovedHistory(current, message) },
                enabled = { (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id) != null },
                verifyCurrent = { current -> conversationRepository.verifyCurrentHistoryScope(current) }))
        }
        if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && recallOwnMessage != null &&
            LocalToolOption.MessageRecall in assistant.localTools) {
            val targets = readBoundConversation()?.recallableAiReplies()?.map { it.id }.orEmpty()
            add(createMessageRecallTool(targets, recallOwnMessage))
        }
        val imageScope = if (imageDestinations.isEmpty() || imageConversationId == null) null else
            readBoundConversation()
                ?.takeIf { it.id == imageConversationId && it.assistantId == assistant.id }
                ?.takeIf { current -> current.currentMessages.map { it.id }.toSet().containsAll(imageSourceMessageIds!!) }
                ?.let { StImageAttachmentScope.capture(assistant.id, imageConversationId, it, imageSourceMessageIds!!, assistant.contextMessageLimit) }
        val readImageConversation: suspend () -> me.rerere.rikkahub.data.model.Conversation? = {
            readBoundConversation()
        }
        val readImageOriginal: suspend (String) -> StImageOriginal = { url ->
            readStMemoryImageOriginal(url, context.filesDir.resolve("upload"),
                org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.data.files.FilesManager>())
        }
        fun imageTargetsCurrent(): Boolean {
            val live = settingsStore?.settingsFlow?.value ?: settings
            val owner = live.getAssistantById(assistant.id) ?: return false
            return imageDestinations.all { destination ->
                val current = live.mcpServers.firstOrNull { it.id == destination.serverId }
                current != null && approvalFingerprint(json.encodeToString(current)) == destination.revision &&
                    destination.serverId in owner.mcpServers && mcpManager.supportsMemoryImageUploads(destination.serverId) &&
                    me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(context).permits(assistant.id.toString(), "mcp", destination.serverId.toString())
            }
        }
        if (imageScope != null) add(createStImageListTool(imageScope, imageDestinations, stImageAttachments,
            readImageConversation, readImageOriginal, ::imageTargetsCurrent))
        if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && conversationId != null) {
            fun resolveStSelfModelTargets(): List<StSelfModelTarget> {
                val live = settingsStore?.settingsFlow?.value ?: settings
                val owner = live.getAssistantById(assistant.id) ?: return emptyList()
                val boundary = me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(context)
                return live.mcpServers.mapNotNull { server ->
                    if (!server.commonOptions.enable || server.id !in owner.mcpServers || mcpManager.isPluginOwned(server)) {
                        return@mapNotNull null
                    }
                    if (!boundary.permits(assistant.id.toString(), "mcp", server.id.toString())) {
                        return@mapNotNull null
                    }
                    server.toStSelfModelTargetOrNull()
                }
            }
            if (resolveStSelfModelTargets().isNotEmpty()) {
                add(
                    createStSelfModelAuthorizeTool(
                        assistantId = assistant.id,
                        assistantName = {
                            (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id)?.name
                                ?: assistant.name
                        },
                        conversationId = conversationId,
                        coordinator = mcpManager.stSelfModelAuth,
                        resolveTargets = ::resolveStSelfModelTargets,
                        isConversationStillOwned = {
                            val current = readBoundConversation()
                            current != null && current.assistantId == assistant.id
                        },
                    ),
                )
            }
        }
        // This authenticated staging primitive is for the host bridge only, never model tool discovery.
        mcpTools.filterNot { me.rerere.rikkahub.data.ai.mcp.StMemoryImageProtocol.isHostUploadTool(it.third) }.forEach { (serverId, serverName, tool) ->
            val server = settings.mcpServers.firstOrNull { it.id == serverId } ?: return@forEach
            // Bind to the executing server ID; names may be changed or share a prefix.
            fun mcpSelected(): Boolean {
                val live = settingsStore?.settingsFlow?.value ?: settings
                val owner = live.getAssistantById(assistant.id) ?: return false
                return me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(context)
                    .permits(assistant.id.toString(), "mcp", serverId.toString()) &&
                    mcpToolsForAssistant(live, owner).any { it.first == serverId && it.third.name == tool.name }
            }
            val imageDestination = imageDestinations.firstOrNull { it.serverId == serverId }
            val bridgeImageTool = imageScope != null && imageDestination != null &&
                tool.name in setOf("store_memory_image", "stbrain_manage")
            val schema = if (bridgeImageTool && tool.name == "store_memory_image")
                stImageReferenceSchema(tool.inputSchema) else tool.inputSchema
            val revision = me.rerere.rikkahub.data.ai.mcp.mcpApprovalRevision(server, tool,
                if (bridgeImageTool) "\nst-image-reference-v1\n$schema" else "")
            val definition = Tool(
                    name = "mcp__${serverName}__${tool.name}",
                    description = (tool.description ?: "") + if (bridgeImageTool)
                        "\nOrbis 当前聊天图片请先调用 orbis_list_current_images 获取 upload_ref 和 mime_type，再原样提交。宿主验证并暂存原图。" else "",
                    parameters = { schema },
                    needsApproval = { tool.needsApproval },
                    isSelected = { mcpSelected() },
                    hostApproval = HostToolApproval("mcp:$serverId:${tool.name}", revision, "MCP $serverName · ${tool.name}"),
                    isApprovalCurrent = {
                        val live = settingsStore?.settingsFlow?.value ?: settings
                        val current = live.mcpServers.firstOrNull { it.id == serverId }
                        mcpSelected() && me.rerere.rikkahub.data.ai.mcp.mcpApprovalCurrent(server, tool, current)
                    },
                    execute = { arguments ->
                        val owner = currentCoroutineContext()[McpElicitationContext]?.owner
                        mcpManager.callTool(serverId, tool.name, arguments.jsonObject, owner)
                    },
                ).withMcpModelName()
            externalToolNames.add(definition.name)
            add(if (bridgeImageTool) wrapStImageUploadTool(definition, tool.name, imageScope!!, imageDestination!!,
                stImageAttachments, readImageConversation, readImageOriginal, stage = { ref, original ->
                    check(imageTargetsCurrent()) { "st_image_target_changed" }
                    mcpManager.stageMemoryImageUpload(serverId, ref, original.mimeType, original.bytes, original.sha256)
                }) else definition)
        }
        if (BuildConfig.ORBIS_ENABLED) {
            if (!consultationReferenceOnly) {
                fun liveOwner() = (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id)
                if (includePersonalPlugins && LocalToolOption.PersonalPlugins in assistant.localTools && settingsStore != null) {
                    addAll(me.rerere.rikkahub.data.orbis.plugins.personalPluginTools(
                        me.rerere.rikkahub.data.orbis.plugins.PluginHost(context, assistant.id.toString(), settingsStore, workspaceRepository, conversationId), hostAddress)
                        .also { definitions ->
                            personalPluginToolNames.addAll(definitions.map { it.name })
                            // This fixed management definition is host-owned; the installed tools are not.
                            externalToolNames.addAll(definitions.filter { it.name != "orbis_personal_plugins" }.map { it.name })
                        })
                }
                if (LocalToolOption.WebShortcuts in assistant.localTools) {
                    add(me.rerere.rikkahub.data.orbis.webshortcuts.webShortcutTool(assistant.id.toString(), conversationId,
                        { liveOwner()?.localTools?.contains(LocalToolOption.WebShortcuts) == true },
                        { me.rerere.rikkahub.data.orbis.webshortcuts.openWebShortcuts(context, assistant.id.toString()) }, hostAddress))
                }
                if (LocalToolOption.HumanHealth in assistant.localTools) {
                    add(me.rerere.rikkahub.data.orbis.health.healthTool(context, assistant.id.toString(),
                        { liveOwner()?.localTools?.contains(LocalToolOption.HumanHealth) == true }, hostAddress))
                }
                if (LocalToolOption.LocalDesire in assistant.localTools) {
                    add(me.rerere.rikkahub.data.orbis.desire.localDesireTool(context, assistant.id.toString(),
                        org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRepository>(),
                        { liveOwner()?.localTools?.contains(LocalToolOption.LocalDesire) == true }))
                }
                if (LocalToolOption.LocalMusic in assistant.localTools) {
                    add(me.rerere.rikkahub.data.orbis.music.musicTool(context, assistant.id.toString(), assistant.name.ifBlank { "AI" },
                        { liveOwner()?.localTools?.contains(LocalToolOption.LocalMusic) == true }, hostAddress))
                    if (me.rerere.rikkahub.data.orbis.music.creation.OfficialSongPlugins.available(context,assistant.id.toString()).isNotEmpty()) {
                        val songDrafts = withContext(Dispatchers.IO) { me.rerere.rikkahub.data.orbis.music.creation.SongCreationRuntime.get(context).store }
                        if (songDrafts.draftEnabled(assistant.id.toString())) {
                            add(me.rerere.rikkahub.data.orbis.music.creation.songDraftTool(context, assistant.id.toString(), assistant.name.ifBlank { "AI" },
                                { liveOwner()?.localTools?.contains(LocalToolOption.LocalMusic) == true && songDrafts.draftEnabled(assistant.id.toString()) && me.rerere.rikkahub.data.orbis.music.creation.OfficialSongPlugins.available(context,assistant.id.toString()).isNotEmpty() }, hostAddress))
                        }
                    }
                }
                if (LocalToolOption.CreationMarket in assistant.localTools) {
                    add(me.rerere.rikkahub.data.orbis.market.creationMarketTool(context, assistant.id.toString(),
                        { liveOwner()?.localTools?.contains(LocalToolOption.CreationMarket) == true },
                        me.rerere.ai.provider.Modality.IMAGE in model.inputModalities, hostAddress))
                }
                if (LocalToolOption.ThemeDesign in assistant.localTools) {
                    add(me.rerere.rikkahub.data.orbis.theme.themeTool(
                        { me.rerere.rikkahub.data.orbis.theme.openThemes(context, assistant.id.toString()) },
                        { liveOwner()?.localTools?.contains(LocalToolOption.ThemeDesign) == true },
                        publicAssets = me.rerere.rikkahub.data.orbis.theme.createThemePublicAssetAccess(context,
                            { me.rerere.rikkahub.data.orbis.theme.openThemes(context, assistant.id.toString()) },
                            { liveOwner()?.localTools?.contains(LocalToolOption.ThemeDesign) == true },
                            me.rerere.ai.provider.Modality.IMAGE in model.inputModalities, owner = assistant.id.toString()),
                        bodySample = { conversationId?.let { chat ->
                            val allowed = liveOwner()?.orbisBodyEnabled == true
                            // A failed body read must not break existing manual expression tools.
                            val body = if (allowed) try { me.rerere.rikkahub.data.orbis.body.OrbisBody
                                .open(context, assistant.id.toString()).viewSnapshot() } catch (_: Exception) { null } else null
                            me.rerere.rikkahub.data.orbis.theme.bodyThemeSample(chat, body, allowed)
                        } },
                        fontStarter = { me.rerere.rikkahub.data.orbis.theme.loadBundledFontStarter(context) },
                        resolveInstalledFont = { installationId ->
                            val lib = me.rerere.rikkahub.data.orbis.market.CreationLocalLibrary(context, assistant.id.toString())
                            lib.installations().firstOrNull { it.id == installationId && it.kind == "font" }
                                ?.let { it.localId to it.metadata.title }
                        },
                        readWorkspaceImage = { path ->
                            val workspace = liveOwner()?.workspaceId?.toString() ?: error("theme_workspace_unavailable")
                            val bytes = org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.data.repository.WorkspaceRepository>()
                                .readNativeBytes(workspace, path, me.rerere.rikkahub.data.orbis.theme.THEME_FONT_MAX_BYTES)
                            check(liveOwner()?.workspaceId?.toString() == workspace) { "theme_workspace_changed" }
                            bytes
                        }, address = hostAddress, nativeLibrary = { args ->
                            me.rerere.rikkahub.data.orbis.theme.executeNativeThemeTool(
                                checkNotNull(settingsStore) { "theme_native_unavailable" }, assistant.id.toString(), args, hostAddress)
                        }))
                }
                if (assistant.orbisBodyEnabled && conversationId != null) {
                    // Registering tools must never reinterpret historical human text as a new
                    // event after enable/retry. Only ChatService's accepted-input hooks record it.
                    add(bodyTool(conversationId, { liveOwner()?.orbisBodyEnabled == true },
                        drive = { action, args, key -> me.rerere.rikkahub.data.orbis.body.BodyDriveHost.get(context).tool(assistant.id.toString(), conversationId, action, args, key, hostAddress) },
                        changed = { me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinels.open(context).reschedule() }, address = hostAddress) {
                        me.rerere.rikkahub.data.orbis.body.OrbisBody.open(context, assistant.id.toString())
                    })
                }
                if (assistant.orbisPetEnabled) add(petTool({ liveOwner()?.orbisPetEnabled == true }, { action, text ->
                    me.rerere.rikkahub.data.orbis.activities.PetAiRuntime.enqueue(context, assistant.id.toString(), action, text)
                }, artwork = { action, state ->
                    val id=checkNotNull(state.pet).appearance
                    val assets=me.rerere.rikkahub.data.orbis.activities.PetArtDownloads
                    if(action=="install_art") assets.download(context,id)
                    val spec=assets.catalog(context).packages.getValue(id)
                    kotlinx.serialization.json.buildJsonObject {
                        put("appearance",kotlinx.serialization.json.JsonPrimitive(id))
                        put("download_url",kotlinx.serialization.json.JsonPrimitive(assets.url(context,id)))
                        put("bytes",kotlinx.serialization.json.JsonPrimitive(spec.bytes))
                        put("sha256",kotlinx.serialization.json.JsonPrimitive(spec.sha256))
                        put("installed",kotlinx.serialization.json.JsonPrimitive(assets.store(context).ready(id)))
                        put("guide",kotlinx.serialization.json.JsonPrimitive("工具与娱乐→宠物区→布置。原画单独获取；install_art可直接安装当前宠物。三种房间色用decorate切换，保留用户自定义图片。"))
                    }
                }) {
                    me.rerere.rikkahub.data.orbis.activities.OrbisActivities.pet(context, assistant.id.toString())
                })
                if (assistant.orbisStudyEnabled) add(studyTool({ liveOwner()?.orbisStudyEnabled == true }, hostAddress) {
                    me.rerere.rikkahub.data.orbis.activities.OrbisActivities.study(context, assistant.id.toString())
                })
            }
            if (!consultationReferenceOnly && conversationId != null && imageSourceMessageIds != null) {
                val zipConversationId = kotlin.uuid.Uuid.parse(conversationId)
                addAll(createOrbisZipAttachmentTools(
                    assistantId = assistant.id,
                    conversationId = zipConversationId,
                    sourceMessageIds = imageSourceMessageIds,
                    readConversation = readBoundConversation,
                    readArchiveFile = { document -> readManagedZipAttachment(document,
                        context.filesDir.resolve("upload"),
                        org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.data.files.FilesManager>()) },
                ))
                add(createOrbisZipCreateTool(context, assistant.id.toString(), conversationId,
                    scopeCurrent = {
                        val ownerExists = (settingsStore?.settingsFlow?.value ?: settings)
                            .getAssistantById(assistant.id) != null
                        val live = readBoundConversation()
                        ownerExists && isZipCreationScopeCurrent(assistant.id, zipConversationId, live)
                    }))
            }
            if (!consultationReferenceOnly) {
                val pdfConversationId = conversationId?.let(kotlin.uuid.Uuid::parse)
                val pdfWorkspaceId = hostWorkspaceId(assistant, consultationReferenceOnly)
                createOrbisPdfReadTool(
                    assistantId = assistant.id,
                    conversationId = pdfConversationId,
                    sourceMessageIds = imageSourceMessageIds,
                    modelSupportsImages = me.rerere.ai.provider.Modality.IMAGE in model.inputModalities,
                    hasWorkspace = pdfWorkspaceId != null,
                    readConversation = readBoundConversation,
                    readChatPdfBytes = { document ->
                        readManagedPdfAttachmentBytes(
                            document = document,
                            uploadDirectory = context.filesDir.resolve("upload"),
                            files = org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.data.files.FilesManager>(),
                        )
                    },
                    readWorkspacePdfBytes = pdfWorkspaceId?.let { wsId ->
                        { wsPath ->
                            val liveOwner = (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id)
                            check(liveOwner?.workspaceId?.toString() == wsId ||
                                hostWorkspaceId(liveOwner ?: assistant, consultationReferenceOnly) == wsId) { "workspace_pdf_path_denied" }
                            workspaceRepository.readNativePdf(wsId, wsPath)
                        }
                    },
                )?.let(::add)
                val lockedHumanAtlasRefScope = me.rerere.rikkahub.data.orbis.captureCurrentTurnHumanAtlasRefScope(
                    messages = atlasTurnInputMessages.orEmpty(),
                    isAutomaticWake = expectedTurnEvent != null,
                )
                add(
                    createAndroidOrbisAtlasSnapshotTool(
                        context = context,
                        assistantId = assistant.id.toString(),
                        modelSupportsImages = me.rerere.ai.provider.Modality.IMAGE in model.inputModalities,
                        verifyHumanProvidedRef = { requestedRef ->
                            if (lockedHumanAtlasRefScope.isEmpty()) false
                            else {
                                val liveMessages = readBoundConversation()?.currentMessages.orEmpty()
                                me.rerere.rikkahub.data.orbis.verifyLiveHumanAtlasRefScope(
                                    lockedScope = lockedHumanAtlasRefScope,
                                    liveMessages = liveMessages,
                                    memoryRef = requestedRef,
                                )
                            }
                        },
                        isAssistantSummaryShareAllowed = {
                            (settingsStore?.settingsFlow?.value ?: settings)
                                .getAssistantById(assistant.id)?.allowAtlasRefSummary == true
                        },
                    )
                )
            }
            val privateRoomTools = me.rerere.rikkahub.data.orbis.privateroom.buildPrivateRoomAssistantTools(
                assistantId = assistant.id.toString(),
                assistantExists = { (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id) != null },
                openRepository = { ownerId -> me.rerere.rikkahub.data.orbis.privacy.AndroidPrivateVaults.open(context, ownerId) },
                consultationReferenceOnly = consultationReferenceOnly,
                address = hostAddress,
            )
            // Unconfigured/paused rooms expose status only. No implicit creation or enabling;
            // each actual operation also rechecks this owner's live vault state under its lock.
            val privateRoomReady = !consultationReferenceOnly && withContext(Dispatchers.IO) {
                runCatching {
                    val state = me.rerere.rikkahub.data.orbis.privacy.AndroidPrivateVaults
                        .open(context, assistant.id.toString()).status()
                    state.availability == me.rerere.rikkahub.data.orbis.privacy.PrivateVaultAvailability.READY &&
                        state.enabled && state.recoveryConfirmed
                }.getOrDefault(false)
            }
            addAll(privateRoomTools.filter { privateRoomReady || it.name == "orbis_private_room_visit" })
            addAll(me.rerere.rikkahub.data.orbis.gallery.buildGalleryTools(
                context = context,
                assistantId = assistant.id.toString(),
                allowWrites = LocalToolOption.LocalGallery in assistant.localTools,
                address = hostAddress,
                previewRenderer = if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly) { item, rev, body, spec ->
                    val liveSettings = settingsStore?.settingsFlow?.value ?: settings
                    check(liveSettings.getAssistantById(assistant.id) != null) { "visual_owner_unavailable" }
                    me.rerere.rikkahub.data.orbis.visual.renderGalleryPreviewOnDemand(
                        context = context,
                        owner = assistant.id.toString(),
                        settings = liveSettings,
                        item = item,
                        revision = rev,
                        body = body,
                        spec = spec,
                        supportsImages = me.rerere.ai.provider.Modality.IMAGE in model.inputModalities,
                    )
                } else null,
            ))
            if (conversationId != null && !consultationReferenceOnly) {
                val boundId = kotlin.uuid.Uuid.parse(conversationId)
                add(createOrbisSegmentArchiveTool(
                    repository = me.rerere.rikkahub.data.ai.segmentarchive.AndroidSegmentArchive.open(context, assistant.id, boundId),
                    readConversation = readBoundConversation,
                    isEnabled = {
                        (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id) != null
                    },
                ))
                val modelIdLookupMap = (settingsStore?.settingsFlow?.value ?: settings).providers
                    .flatMap { it.models }
                    .associate { it.id to it.modelId }
                add(createOrbisHistoryReasoningTool(
                    assistantId = assistant.id,
                    currentConversationId = boundId,
                    currentModelId = model.modelId,
                    modelIdLookup = modelIdLookupMap::get,
                    host = object : OrbisHistoryReasoningHost {
                        override suspend fun listAssistantConversations(limit: Int): List<me.rerere.rikkahub.data.model.Conversation> {
                            val active = readBoundConversation()
                            val recent = conversationRepository.getRecentConversations(
                                assistantId = assistant.id,
                                limit = limit,
                                includeConsultations = false,
                            )
                            return if (active == null) recent
                            else recent.map { if (it.id == active.id) active else it }
                        }

                        override suspend fun readConversation(conversationId: kotlin.uuid.Uuid): me.rerere.rikkahub.data.model.Conversation? {
                            if (conversationId == boundId) {
                                readBoundConversation()?.let { return it }
                            }
                            return conversationRepository.getConversationById(conversationId)
                        }

                        override suspend fun applyMessageReasoningTransform(
                            conversationId: kotlin.uuid.Uuid,
                            messageId: kotlin.uuid.Uuid,
                            transform: (me.rerere.ai.ui.UIMessage) -> me.rerere.ai.ui.UIMessage,
                        ): me.rerere.ai.ui.UIMessage {
                            return if (editHistoricalReasoning != null) {
                                editHistoricalReasoning(conversationId, messageId, transform)
                            } else {
                                conversationRepository.saveHistoricalReasoningEdit(
                                    conversationId = conversationId,
                                    expectedOwner = assistant.id,
                                    messageId = messageId,
                                    transform = transform,
                                )
                            }
                        }
                    },
                    isEnabled = {
                        (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id) != null
                    },
                ))
                if (optimizeHistoricalReasoning != null) {
                    add(createOrbisReasoningOptimizeTool(
                        executor = OrbisReasoningOptimizeExecutor { scope, includeAll, recentCount, ids ->
                            optimizeHistoricalReasoning(scope, includeAll, recentCount, ids)
                        },
                        isEnabled = {
                            (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id) != null
                        },
                    ))
                }
            }
            if (conversationId != null && LocalToolOption.ContextPruning in assistant.localTools) {
                val boundId = kotlin.uuid.Uuid.parse(conversationId)
                add(createOrbisContextPruningTool(
                    me.rerere.rikkahub.data.ai.contextpruning.AndroidContextPruning.open(context, assistant.id, boundId),
                    readConversation = readBoundConversation,
                    isEnabled = {
                        val live = (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id)
                        live != null && LocalToolOption.ContextPruning in live.localTools
                    },
                    allowedScope = {
                        val live = (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id)
                        live?.contextPruningScope ?: assistant.contextPruningScope
                    },
                ))
            }
            addAll(createOrbisKaomojiTools { me.rerere.rikkahub.data.orbis.OrbisKaomojis.open(context.applicationContext) })
            addAll(me.rerere.rikkahub.data.orbis.schedule.buildOrbisScheduleTools(context))
            add(createOrbisVoiceNoteTool(
                me.rerere.rikkahub.data.orbis.voice.OrbisVoiceNotes(context,
                    org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.data.files.FilesManager>()),
                settings = { settingsStore?.settingsFlow?.value ?: settings }, address = hostAddress,
            ))
            if (!consultationReferenceOnly) assistant.workspaceId?.toString()?.let { workspaceId ->
                add(createOrbisSendAudioTool(
                    me.rerere.rikkahub.data.orbis.voice.OrbisVoiceNotes(context,
                        org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.data.files.FilesManager>()),
                    workspaceId, workspaceRepository,
                    stillBound = { (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id)?.workspaceId == assistant.workspaceId },
                ))
            }
            addAll(me.rerere.rikkahub.data.orbis.consultation.createOrbisConsultationMainTools(
                context, assistant.id, conversationId, conversationRepository,
            ))
            // Resolve only when explicitly invoked: GroupChats -> GenerationLoop -> this factory.
            // Binding is this run's owner, never the active private/group tab.
            addAll(createOrbisGroupReadTools(
                listGroups = { limit, after ->
                    org.koin.core.context.GlobalContext.get()
                        .get<me.rerere.rikkahub.data.orbis.group.OrbisGroupChats>()
                        .listReadableGroups(assistant.id, limit, after)
                },
                readGroup = { room, limit, before, own ->
                    org.koin.core.context.GlobalContext.get()
                        .get<me.rerere.rikkahub.data.orbis.group.OrbisGroupChats>()
                        .readReadableGroup(assistant.id, room, limit, before, own)
                },
            ))
            if (conversationId != null) addAll(createOrbisIncomingCallTools(context, assistant.id.toString(), conversationId,
                liveVoiceCallId, allowAmbientCallBinding))
            if (conversationId != null) runCatching {
                me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinels.open(context)
            }.getOrNull()?.let { controller ->
                addAll(createOrbisSentinelTools(controller, assistant.id.toString(), conversationId, address = hostAddress))
            }
            if (conversationId != null && !consultationReferenceOnly) {
                val chatSvc = runCatching { org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.service.ChatService>() }.getOrNull()
                if (chatSvc != null) {
                    add(createOrbisPatTool(
                        store = me.rerere.rikkahub.data.orbis.pat.OrbisPatStore.open(context),
                        assistantId = assistant.id.toString(),
                        assistantName = assistant.name,
                        conversationId = conversationId,
                        humanSuffix = { (settingsStore?.settingsFlow?.value ?: settings).displaySetting.orbisHumanPatSuffix },
                        humanWakeupMode = { (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id)?.wakeupRefusalMode ?: assistant.wakeupRefusalMode },
                        appendSilentPat = { pat -> chatSvc.appendSilentPatMessage(kotlin.uuid.Uuid.parse(conversationId), assistant.id, pat) },
                        address = hostAddress,
                    ))
                }
            }
            addAll(createOrbisVoiceCallTools(me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRepository(context), assistant.id.toString()))
            if (!consultationReferenceOnly) {
                add(createOrbisCharacterTool(context, assistant.id.toString()) {
                    settingsStore?.settingsFlow?.value?.let { live -> !live.init && live.assistants.any { it.id == assistant.id } } == true
                })
                if (conversationId != null && runCatching {
                    me.rerere.rikkahub.data.orbis.workshop.ImageWorkshop.open(context).state.value.allowAi
                }.getOrDefault(false)) add(createOrbisImageWorkshopTool(context, assistant.id.toString(), conversationId,
                    onNewAccepted = onWorkshopAccepted,
                    chatImages = if (imageSourceMessageIds == null) null else readBoundConversation()?.let { ChatImageReadScope.capture(it, imageSourceMessageIds) },
                    readChat = readBoundConversation, presentImage = presentChatImage))
                val boundForSpaces = if (conversationId == null || liveVoiceCallId != null) null else readBoundConversation()
                addAll(createOrbisCompanionSpaceTools(context, assistant.id.toString(),
                    address = hostAddress,
                    encounterPhotos = boundForSpaces?.let { current ->
                        PhotoWallEncounterPhotos(
                            me.rerere.rikkahub.data.orbis.encounter.EncounterConversationHost.get(context),
                            current.assistantId.toString(), current.id.toString(),
                            stillOwner = { readBoundConversation() != null },
                        )
                    },
                    chatImages = boundForSpaces?.let { current ->
                        PhotoWallChatImages.capture(current, readBoundConversation,
                            load = { image -> loadPhotoWallChatImage(context, image) }, present = presentChatImage)
                    },
                    chatVideos = boundForSpaces?.let { current ->
                        PhotoWallChatVideos.capture(current, readBoundConversation,
                            load = { video -> loadPhotoWallChatVideo(context, video) })
                    }))
                if (settingsStore != null) {
                    add(createAndroidOrbisAvatarTool(
                        context = context,
                        assistantId = assistant.id,
                        settingsStore = settingsStore,
                        modelSupportsImages = model.inputModalities.contains(me.rerere.ai.provider.Modality.IMAGE),
                        address = hostAddress,
                    ))
                }
                if (conversationId != null) addAll(createOrbisScreenShareTools(context, assistant.id.toString(), conversationId, hostAddress))
                if (conversationId != null) addAll(createOrbisVideoCallTools(context, assistant.id.toString(),
                    conversationId, liveVoiceCallId, allowAmbientCallBinding))
                if (conversationId != null) add(createAndroidOrbisVideoInspectTool(
                    context = context,
                    assistantId = assistant.id.toString(),
                    conversationId = conversationId,
                    modelSupportsImages = model.inputModalities.contains(me.rerere.ai.provider.Modality.IMAGE),
                    readBoundConversation = readBoundConversation,
                ))
            }
            // Independent JSON API, explicitly opted in per current assistant; not MCP wrapping.
            addAll(cloudTools?.createTools(assistant.id, hostAddress).orEmpty().also { definitions -> externalToolNames.addAll(definitions.map { it.name }) })
            add(createOrbisDeviceTool(
                readDevice = { withContext(Dispatchers.IO) { OrbisPhones.open(context.applicationContext).readDevice() } },
                readObservation = { withContext(Dispatchers.IO) { OrbisPhones.open(context.applicationContext).readState() } },
            ))
            add(createOrbisGamesRecordsTool(
                readState = { withContext(Dispatchers.IO) { OrbisGames.open(context.applicationContext).readSnapshot() } },
                readLibrary = { withContext(Dispatchers.IO) { OrbisMiniGames.open(context.applicationContext).readSnapshot() } },
            ))
            addAll(createOrbisGameLibraryTools(
                address = hostAddress,
                readLibrary = { withContext(Dispatchers.IO) { OrbisMiniGames.open(context.applicationContext).readSnapshot() } },
                install = { request -> withContext(Dispatchers.IO) {
                    OrbisMiniGames.open(context.applicationContext).install(
                        authorId = assistant.id.toString(), authorName = assistant.name.take(200),
                        title = request.title, description = request.description, html = request.html,
                        gameId = request.gameId, expectedSha256 = request.expectedSha256,
                    )
                } },
                delete = { request -> withContext(Dispatchers.IO) {
                    OrbisMiniGames.open(context.applicationContext).delete(
                        gameId = request.gameId,
                        authorId = assistant.id.toString(),
                        expectedSha256 = request.expectedSha256,
                    )
                } },
            ))
            add(createOrbisMiniGameCoPlayTool(
                assistantId = assistant.id.toString(),
                address = hostAddress,
                readLibrary = { withContext(Dispatchers.IO) { OrbisMiniGames.open(context.applicationContext).readSnapshot() } },
            ))
            add(createOrbisOfferActionTool(
                assistantId = assistant.id.toString(),
                conversationId = conversationId,
                address = hostAddress,
                readSettings = { settingsStore?.settingsFlow?.value ?: settings },
                readMiniGameLibrary = { withContext(Dispatchers.IO) { OrbisMiniGames.open(context.applicationContext).readSnapshot() } },
                readInstalledPopupSkins = {
                    withContext(Dispatchers.IO) {
                        me.rerere.rikkahub.ui.floating.PopupSkinStore(context.applicationContext)
                            .list()
                            .map { loaded ->
                                me.rerere.rikkahub.ui.components.message.OrbisInstalledPopupSkinSummary(
                                    id = loaded.id,
                                    name = loaded.definition.name,
                                    base = loaded.definition.base,
                                    opacity = loaded.definition.opacity,
                                )
                            }
                    }
                },
                readThemeState = {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            me.rerere.rikkahub.data.orbis.theme.openThemes(context.applicationContext, assistant.id.toString())
                                .snapshot()
                        }.getOrNull()
                    }
                },
                readSafeStorageCleanupSummary = {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val appCtx = context.applicationContext
                            val preview = me.rerere.rikkahub.data.files.TemporaryFileCleanup(
                                cacheDirectory = appCtx.cacheDir,
                                noBackupDirectory = appCtx.noBackupFilesDir,
                            ).scan()
                            me.rerere.rikkahub.ui.components.message.summarizeTemporaryFilePreview(preview)
                        }.getOrNull()
                    }
                },
            ))
            add(createOrbisStickersTool(hostAddress) {
                withContext(Dispatchers.IO) { OrbisStickers.open(context.applicationContext).readSnapshot() }
            })
            add(createAndroidOrbisStickerCompressTool(context, readBoundConversation))
        }
    }.let { ungroupedTools ->
        val builtTools = if (BuildConfig.ORBIS_ENABLED) applyOrbisToolGroupPolicy(
            ungroupedTools, assistant.id.toString(),
            readAssistant = { if (settingsStore == null) assistant else settingsStore.settingsFlow.value.getAssistantById(assistant.id) },
            personalPluginToolNames = personalPluginToolNames,
            address = hostAddress,
        ) else ungroupedTools
        requireUniqueMcpModelNames(builtTools.map { it.name })
        val boundary = me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(context)
        val ownerId = assistant.id.toString()
        val originalMcpNames = mcpToolsForAssistant(settings, assistant).associate { (_, name, tool) ->
            val original = "mcp__${name}__${tool.name}"
            mcpModelName(original) to original
        }
        val tools = if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && boundary.state(ownerId).grants.isNotEmpty()) builtTools +
            createBoundaryTool(boundary, ownerId, conversationId, address = hostAddress, catalog = {
                val live = settingsStore?.settingsFlow?.value ?: settings
                mapOf("model" to live.providers.flatMap { it.models }.associate { it.id.toString() to "${it.displayName} · ${it.type}" },
                    "mcp" to live.mcpServers.associate { it.id.toString() to it.commonOptions.name },
                    "tool" to (builtTools.associate { tool -> tool.name to (if (tool.name !in externalToolNames &&
                        tool.name !in collectiveToolDescriptions && tool.name != "workspace_shell")
                        builtinDescriptionForAddress(tool.name, tool.description, hostAddress) else tool.description).take(100) } + ("orbis_help" to "按需查询 Orbis 操作指南") +
                        model.tools.associate { me.rerere.rikkahub.data.orbis.boundary.builtinBoundaryId(it) to "模型内置 $it" }))
            }, toolSources = {
                mcpToolsForAssistant(settings, assistant).associate { (id, name, tool) ->
                    mcpModelName("mcp__${name}__${tool.name}") to id.toString()
                }
            }, bindingCurrent = { (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistant.id) != null },
                verifyConversation = {
                    conversationId == null || (readActiveConversation?.invoke()
                        ?: conversationRepository.getConversationById(kotlin.uuid.Uuid.parse(conversationId)))?.let {
                            it.id.toString() == conversationId && it.assistantId == assistant.id
                        } == true
                }, alternateModelAvailable = { id ->
                    (settingsStore?.settingsFlow?.value ?: settings).providers.any { provider ->
                        provider.enabled && provider.models.any { it.id.toString() == id && it.type == me.rerere.ai.provider.ModelType.CHAT }
                    }
                }) else builtTools
        fun selected(tool: Tool): Boolean {
            if (tool.name == me.rerere.rikkahub.data.orbis.boundary.BOUNDARY_TOOL) return boundary.state(ownerId).grants.isNotEmpty()
            if (tool.name in setOf("toy_bluetooth_stop", "toy_lab_stop", "end_voice_call")) return true
            if (boundary.pause(ownerId, conversationId) != null && !boundaryPauseAllowed()) return false
            if (!boundary.permits(ownerId, "tool", tool.name)) return false
            // A prior denial under the original name must survive the model alias upgrade.
            if (originalMcpNames[tool.name]?.let { !boundary.permits(ownerId, "tool", it) } == true) return false
            return true // MCP-specific selection is bound to the server ID in the tool itself.
        }
        val compactDescriptions = BuildConfig.ORBIS_ENABLED && boundary.permits(ownerId, "tool", ORBIS_HELP_TOOL_NAME)
        appendOrbisHelpTool(
            tools = tools,
            build = OrbisHelpBuild(
                applicationId = BuildConfig.APPLICATION_ID,
                versionName = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE,
                buildType = BuildConfig.BUILD_TYPE,
            ),
            enabled = BuildConfig.ORBIS_ENABLED,
            address = hostAddress,
        ).map { originalTool ->
            val tool = originalTool
            val guarded = tool.copy(isSelected = { selected(tool) && tool.isSelected() }, isApprovalCurrent = {
                val live = settingsStore?.settingsFlow?.value?.getAssistantById(assistant.id)
                val selectionCurrent = settingsStore == null || (live != null && when {
                    tool.name == me.rerere.rikkahub.data.orbis.boundary.BOUNDARY_TOOL -> true
                    tool.name.startsWith("toy_lab") -> true // separate device grant checked by the lab tool
                    tool.name == ORBIS_MEMORY_TOOL -> true // stopping injection must not disable store/query
                    tool.name.startsWith("companion_") || tool.name.startsWith("toy_bluetooth_") ->
                        live.localTools == assistant.localTools
                    tool.name.startsWith("calendar_") -> LocalToolOption.Calendar in live.localTools
                    tool.name.startsWith("workspace_") -> live.workspaceId?.toString() ==
                        hostWorkspaceId(assistant, consultationReferenceOnly)
                    tool.name.startsWith("mcp__") || tool.name == ST_IMAGE_LIST_TOOL -> live.mcpServers.toSet() == assistant.mcpServers.toSet()
                    else -> live.localTools == assistant.localTools &&
                        live.enableMemory == assistant.enableMemory &&
                        live.useGlobalMemory == assistant.useGlobalMemory &&
                        live.enabledSkills == assistant.enabledSkills &&
                        live.enableRecentChatsReference == assistant.enableRecentChatsReference &&
                        live.orbisHistoryAcrossAssistants == assistant.orbisHistoryAcrossAssistants
                })
                // Emergency stop does not become inaccessible when its family is disabled.
                (tool.name in setOf("toy_bluetooth_stop", "toy_lab_stop", "end_voice_call") || selectionCurrent) && selected(tool) && tool.isApprovalCurrent()
            })
            // Human input may outlive a queued call or a permission edit. Reuse the final
            // selection/approval checks, including tool aliases, boundaries and chat pauses.
            val interactive = if (tool.name in originalMcpNames && conversationId != null) {
                guarded.copy(execute = { args ->
                    val owner = McpElicitationOwner(ownerId, conversationId, stillValid = {
                        readBoundConversation() != null && guarded.isSelected() && guarded.isApprovalCurrent()
                    })
                    withContext(McpElicitationContext(owner)) { guarded.execute(args) }
                })
            } else guarded
            // Derive approval identity from the original definition, before shortening its wire description.
            val bound = bindToolApproval(interactive, assistant.id.toString(), ToolApprovalStore.get(context))
            val visual = if (!BuildConfig.ORBIS_ENABLED || consultationReferenceOnly) bound else
                me.rerere.rikkahub.data.orbis.visual.withVisualPreview(bound, me.rerere.ai.provider.Modality.IMAGE in model.inputModalities) { request ->
                    val live = settingsStore?.settingsFlow?.value ?: settings
                    val owner = live.getAssistantById(assistant.id) ?: error("visual_owner_unavailable")
                    me.rerere.rikkahub.data.orbis.visual.renderVisualPreview(context, owner, live, request)
                }
            val canonical = if (compactDescriptions) compactOrbisToolDescription(visual) else visual
            val approved = if (tool.name !in externalToolNames && tool.name !in collectiveToolDescriptions && tool.name != "workspace_shell")
                markBuiltinToolText(canonical, hostAddress) else canonical
            if (!BuildConfig.ORBIS_ENABLED || consultationReferenceOnly || tool.name == "orbis_self_check") approved else approved.copy(execute = { args ->
                val result = approved.execute(args)
                runCatching {
                    result.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>().asSequence().mapNotNull { part ->
                        if (part.text.length > 32 * 1024) null else runCatching { json.parseToJsonElement(part.text) as? kotlinx.serialization.json.JsonObject }.getOrNull()
                    }.firstOrNull { it["ok"] == kotlinx.serialization.json.JsonPrimitive(false) }?.let { failure ->
                        val code = me.rerere.rikkahub.data.orbis.diagnostics.toolDiagnosticCode(failure)
                        if(tool.name in setOf("orbis_skill_register", "use_skill")) {
                            me.rerere.rikkahub.data.orbis.diagnostics.DiagnosticJournal.recordSkillFailure(context, ownerId, code, tool.name,
                                if(tool.name=="use_skill") "read" else ((args as? kotlinx.serialization.json.JsonObject)?.get("operation") as? kotlinx.serialization.json.JsonPrimitive)?.content,
                                (failure["diagnostic_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
                        } else me.rerere.rikkahub.data.orbis.diagnostics.DiagnosticJournal.record(context, ownerId,
                            if (tool.name == "orbis_theme") "theme" else "tool", code)
                    }
                }
                result
            })
        }
    }.let { refreshOrbisHelpForTools(it, hostAddress) }
        .let { me.rerere.rikkahub.data.orbis.agentwork.refreshDiscovery(it) }
        .also { builtChatToolsRef = it }
    }

    private suspend fun createWorkspaceToolsIfReady(
        workspaceId: String?,
        cwd: String?,
        consultationReferenceOnly: Boolean,
        address: HostUserAddress,
        assistantId: kotlin.uuid.Uuid? = null,
        settings: Settings? = null,
        supportsImages: Boolean = false,
    ): List<Tool> {
        if (workspaceId.isNullOrBlank()) return emptyList()
        val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
        if (consultationReferenceOnly && workspace.shellStatus != WorkspaceShellStatus.READY.name) {
            Log.d(
                TAG,
                "createWorkspaceToolsIfReady: skip workspace tools, workspace=$workspaceId, status=${workspace.shellStatus}"
            )
            return emptyList()
        }
        val htmlPreviewRenderer: (suspend (String, String, me.rerere.rikkahub.data.orbis.visual.HtmlRenderPreviewSpec) -> List<me.rerere.ai.ui.UIMessagePart>)? =
            if (BuildConfig.ORBIS_ENABLED && !consultationReferenceOnly && assistantId != null && settings != null) {
                { htmlPath, html, spec ->
                    val liveSettings = settingsStore?.settingsFlow?.value ?: settings
                    val liveAssistant = liveSettings.getAssistantById(assistantId)
                    check(liveAssistant?.workspaceId?.toString() == workspaceId) { "workspace_binding_changed" }
                    me.rerere.rikkahub.data.orbis.visual.renderWorkspaceHtmlPreview(
                        context = context,
                        settings = liveSettings,
                        workspacePath = htmlPath,
                        html = html,
                        spec = spec,
                        supportsImages = supportsImages,
                        readWorkspaceAsset = { assetPath ->
                            runCatching {
                                val current = (settingsStore?.settingsFlow?.value ?: settings).getAssistantById(assistantId)
                                if (current?.workspaceId?.toString() != workspaceId) null
                                else kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                                    workspaceRepository.readNativeBytes(
                                        workspaceId,
                                        assetPath,
                                        maxBytes = me.rerere.rikkahub.data.orbis.visual.HTML_PREVIEW_MAX_WORKSPACE_ASSET_BYTES,
                                    )
                                }
                            }.getOrNull()
                        },
                    )
                }
            } else null
        return createWorkspaceTools(workspaceId, workspaceRepository, cwd, consultationReferenceOnly, address, htmlPreviewRenderer)
    }
}
