package me.rerere.rikkahub.data.ai.tools

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.snapshotGenerationTools
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.agentwork.discoveryTool
import me.rerere.rikkahub.data.orbis.integration.AiConfigurationRules
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OrbisToolGroupPolicyTest {
    @get:Rule val files = TemporaryFolder()
    private val owner = Assistant(name = "Owner")
    private val other = Assistant(name = "Other")
    private val args = buildJsonObject { put("action", "synthetic") }
    private fun tool(name: String, selected: () -> Boolean = { true }, execute: suspend (JsonElement) -> List<UIMessagePart> = {
        listOf(UIMessagePart.Text("unchanged result"))
    }) = Tool(name, "Original description for $name", parameters = {
        InputSchema.Obj(buildJsonObject {
            put("action", buildJsonObject { put("type", "string"); put("description", "original schema") })
        }, listOf("action"))
    }, systemPrompt = { _, _ -> "original stable prefix" }, needsApproval = { true }, execute = execute,
        hostApproval = HostToolApproval("native:$name", "v1", "original approval"), isSelected = selected)
    private fun wire(tools: List<Tool>) = tools.map { t -> listOf(t.name, t.description,
        t.parameters()?.let { Json.encodeToString(InputSchema.serializer(), it) }, t.systemPrompt(Model(), emptyList())) }
    private fun json(parts: List<UIMessagePart>) = Json.parseToJsonElement((parts.single() as UIMessagePart.Text).text).jsonObject

    @Test fun legacyDecodeAndUnknownGroupRoundTripPreserveOriginalPermissions() {
        assertTrue(JsonInstant.decodeFromString(Assistant.serializer(), "{}").stoppedToolGroups.isEmpty())
        val original = owner.copy(localTools = listOf(LocalToolOption.PersonalPlugins), orbisBodyEnabled = true,
            stoppedToolGroups = setOf("future_group", "body"))
        val decoded = JsonInstant.decodeFromString(Assistant.serializer(), JsonInstant.encodeToString(Assistant.serializer(), original))
        assertEquals(original, decoded)
        val settings = Settings(assistants = listOf(decoded, other))
        val resumed = settings.withStoppedToolGroup(owner.id.toString(), "body", false)
        assertEquals(setOf("future_group"), resumed.assistants.first().stoppedToolGroups)
        assertEquals(original.copy(stoppedToolGroups = setOf("future_group")), resumed.assistants.first())
        assertSame(other, resumed.assistants.last())
        assertEquals(settings.copy(assistants = resumed.assistants), resumed)
        assertTrue(runCatching { settings.withStoppedToolGroup(owner.id.toString(), "future_group", true) }.isFailure)
        assertTrue(runCatching { settings.withStoppedToolGroup(Assistant().id.toString(), "body", true) }.isFailure)
        assertTrue(runCatching { settings.copy(init = true).withStoppedToolGroup(owner.id.toString(), "body", true) }.isFailure)
    }

    @Test fun persistedAssistantRestrictionSurvivesDataStoreCloseAndReopen() = runBlocking {
        val file = files.newFolder().resolve("tool-groups.preferences_pb")
        suspend fun open(block: suspend (androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>) -> Unit) {
            val job = SupervisorJob()
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job), produceFile = { file })
            try { block(store) } finally { job.cancelAndJoin() }
        }
        open { store ->
            SettingsStore.updatePersistedSettings(store, { it.copy(assistants = listOf(owner, other)) })
            SettingsStore.updatePersistedSettings(store, { it.withStoppedToolGroup(owner.id.toString(), "gallery", true) })
        }
        open { store ->
            val saved = SettingsStore.readSettings(store.data.first())
            assertEquals(setOf("gallery"), saved.getAssistantById(owner.id)!!.stoppedToolGroups)
            assertEquals(other, saved.getAssistantById(other.id))
        }
    }

    @Test fun staleOrdinaryAssistantEditCannotClearANewerHumanStop() {
        val edited = owner.copy(name = "Edited name", localTools = listOf(LocalToolOption.PersonalPlugins))
        val latest = owner.copy(stoppedToolGroups = setOf("gallery", "future_group"))
        val merged = mergeAssistantEditPreservingToolGroups(latest, edited)
        assertEquals(edited.copy(stoppedToolGroups = latest.stoppedToolGroups), merged)
    }

    @Test fun staleOrdinaryAssistantEditCannotRestoreAHumanStopThatWasRemoved() {
        val edited = owner.copy(name = "Edited name", stoppedToolGroups = setOf("gallery"))
        assertEquals(edited.copy(stoppedToolGroups = emptySet()), mergeAssistantEditPreservingToolGroups(owner, edited))
    }

    @Test fun ordinaryAssistantEditCannotBorrowAnotherOwnersGroups() {
        assertTrue(runCatching { mergeAssistantEditPreservingToolGroups(owner, other) }.isFailure)
    }

    @Test fun defaultEmptyPolicyKeepsExactDefinitionOrderSchemaApprovalAndPrompt() = runBlocking {
        val originals = listOf(tool("orbis_gallery_read"), tool("orbis_body"), tool("unmapped"))
        val gated = applyOrbisToolGroupPolicy(originals, owner.id.toString(), { owner })
        assertEquals(wire(originals), wire(gated))
        originals.zip(gated).forEach { (before, after) ->
            assertEquals(before.hostApproval, after.hostApproval)
            assertSame(before.parameters, after.parameters)
            assertSame(before.systemPrompt, after.systemPrompt)
            assertSame(before.needsApproval, after.needsApproval)
            assertEquals(before.execute(args), after.execute(args))
        }
        assertSame(originals.last(), gated.last())
    }

    @Test fun stoppingAndRestoringSupplyCannotEnableOriginalPermissions() {
        var current = owner.copy(stoppedToolGroups = setOf("body"))
        val original = tool("orbis_body", selected = { false }).copy(isApprovalCurrent = { false })
        val gated = applyOrbisToolGroupPolicy(listOf(original), owner.id.toString(), { current }).single()
        assertFalse(gated.isSelected())
        current = current.copy(stoppedToolGroups = emptySet())
        assertFalse(gated.isSelected())
        assertFalse(gated.isApprovalCurrent())
    }

    @Test fun liveStopRejectsDirectExecutionAndApprovalWithoutCallingOriginal() = runBlocking {
        var calls = 0
        var current = owner
        val gated = applyOrbisToolGroupPolicy(listOf(tool("orbis_gallery_read", execute = {
            calls++; listOf(UIMessagePart.Text("saved business response"))
        })), owner.id.toString(), { current }).single()
        assertTrue(gated.isSelected()); assertTrue(gated.isApprovalCurrent())
        current = current.copy(stoppedToolGroups = setOf("gallery"))
        assertFalse(gated.isSelected()); assertFalse(gated.isApprovalCurrent())
        val denied = json(gated.execute(args))
        assertEquals("tool_group_stopped", denied.getValue("code").jsonPrimitive.content)
        assertFalse(denied.getValue("executed").jsonPrimitive.boolean)
        assertEquals(0, calls)
    }

    @Test fun continuationSchemaIsFrozenWhileNextTurnAndExecutionSeeLiveStop() = runBlocking {
        var current = owner
        val live = applyOrbisToolGroupPolicy(listOf(tool("orbis_gallery_read"), tool("orbis_body")), owner.id.toString(), { current })
        val frozen = snapshotGenerationTools(live)
        val original = wire(frozen)
        current = current.copy(stoppedToolGroups = setOf("gallery"))
        assertEquals(original, wire(frozen))
        assertEquals(listOf("orbis_body"), snapshotGenerationTools(live).map { it.name })
        assertFalse(frozen.first().isApprovalCurrent())
        assertEquals("tool_group_stopped", json(frozen.first().execute(args)).getValue("code").jsonPrimitive.content)
    }

    @Test fun bindingFailsClosedForMissingOrChangedOwnerButUnknownGroupsAreInert() {
        var current: Assistant? = owner.copy(stoppedToolGroups = setOf("future_group"))
        val gated = applyOrbisToolGroupPolicy(listOf(tool("orbis_gallery_read")), owner.id.toString(), { current }).single()
        assertTrue(gated.isSelected())
        current = other
        assertFalse(gated.isSelected()); assertFalse(gated.isApprovalCurrent())
        current = null
        assertFalse(gated.isSelected())
        val otherGated = applyOrbisToolGroupPolicy(listOf(tool("orbis_gallery_read")), other.id.toString(), { other }).single()
        assertTrue(otherGated.isSelected())
    }

    @Test fun lookupFailuresFailClosedAndCancellationPropagates() {
        val failure = applyOrbisToolGroupPolicy(listOf(tool("orbis_body")), owner.id.toString(), { error("unavailable") }).single()
        assertFalse(failure.isSelected())
        val cancelled = applyOrbisToolGroupPolicy(listOf(tool("orbis_body")), owner.id.toString(), { throw CancellationException("cancel") }).single()
        assertTrue(runCatching { cancelled.isSelected() }.exceptionOrNull() is CancellationException)
    }

    @Test fun dynamicPluginMembershipIsHostBoundAndExternalNamesNeverBecomeNativeGroups() {
        val original = listOf(tool("orbis_plugin_registered"), tool("orbis_plugin_unknown"),
            tool("mcp__remote__orbis_body"), tool("orbis_gallery_read").copy(originalMcpName = "mcp__remote__same"),
            tool("orbis_body").copy(hostApproval = HostToolApproval("cloud:tools:orbis_body", "1", "cloud")),
            tool("orbis_personal_plugins"))
        val current = owner.copy(stoppedToolGroups = orbisToolGroups.map { it.id }.toSet())
        val gated = applyOrbisToolGroupPolicy(original, owner.id.toString(), { current }, setOf("orbis_plugin_registered"))
        assertEquals(listOf(false, true, true, true, true, false), gated.map { it.isSelected() })
        for (index in 1..4) assertSame(original[index], gated[index])
    }

    @Test fun emergencyStopIsAnExactSeparateDefinitionNotMultiActionControl() = runBlocking {
        val original = listOf(tool("toy_lab"), tool("toy_bluetooth_set"), tool("toy_bluetooth_status")) +
            orbisToolGroupEmergencyNames.map { tool(it) }
        val gated = applyOrbisToolGroupPolicy(original, owner.id.toString(), { owner.copy(stoppedToolGroups = setOf("bluetooth_toy", "call_records")) })
        assertTrue(gated.take(3).none { it.isSelected() })
        assertTrue(gated.drop(3).all { it.isSelected() })
        assertEquals("tool_group_stopped", json(gated.first().execute(buildJsonObject { put("action", "run") })).getValue("code").jsonPrimitive.content)
        original.drop(3).zip(gated.drop(3)).forEach { (before, after) -> assertSame(before, after) }
    }

    @Test fun existingHelpAndDiscoveryRecheckSelectionAfterStop() = runBlocking {
        var current = owner
        val base = applyOrbisToolGroupPolicy(listOf(tool("orbis_gallery_read"), tool("orbis_body"), tool("orbis_character")), owner.id.toString(), { current })
        val withHelp = refreshOrbisHelpForTools(appendOrbisHelpTool(base, OrbisHelpBuild("test", "1", "1", "test"), true))
        val help = withHelp.last()
        val discover = discoveryTool { withHelp }
        val query = buildJsonObject { put("name", "orbis_gallery_read") }
        val helpQuery = buildJsonObject { put("topic", "tool"); put("tool_name", "orbis_character") }
        assertTrue(json(discover.execute(query)).getValue("ok").jsonPrimitive.boolean)
        assertTrue(json(help.execute(helpQuery)).getValue("ok").jsonPrimitive.boolean)
        current = current.copy(stoppedToolGroups = setOf("gallery", "character"))
        assertEquals("tool_not_in_current_catalog", json(discover.execute(query)).getValue("code").jsonPrimitive.content)
        val reply = help.execute(helpQuery)
        assertTrue((reply.single() as UIMessagePart.Text).text.contains("orbis_help_unknown_tool"))
        assertTrue(json(discover.execute(buildJsonObject { put("name", "orbis_body") })).getValue("ok").jsonPrimitive.boolean)
    }

    @Test fun aiConfigurationPreservesHumanStopsAndCannotSubmitOrReplaceThem() = runBlocking {
        val model = Model(modelId = "synthetic-model")
        val provider = ProviderSetting.OpenAI(models = listOf(model))
        var current = Settings(assistants = listOf(owner.copy(stoppedToolGroups = setOf("gallery", "future_group")), other), providers = listOf(provider))
        current = AiConfigurationRules.selectModel(current, owner.id.toString(), "chat", model.id.toString())
        current = AiConfigurationRules.setMemory(current, owner.id.toString(), "standard", false, false)
        assertEquals(setOf("gallery", "future_group"), current.assistants.first().stoppedToolGroups)
        assertEquals(other, current.assistants.last())
        var writes = 0
        val config = createOrbisSelfConfigurationTool(owner.id.toString(), { current }, { transform ->
            writes++; current = transform(current); true
        }, network = { _, _, _ -> error("no network") })
        for (field in listOf("stoppedToolGroups", "stopped_tool_groups", "assistant")) {
            val denied = json(config.execute(buildJsonObject {
                put("action", "memory"); put("mode", "standard"); put(field, JsonArray(emptyList()))
            }))
            assertEquals("unknown_field", denied.getValue("reason").jsonPrimitive.content)
        }
        assertEquals(0, writes)
        assertEquals(setOf("gallery", "future_group"), current.assistants.first().stoppedToolGroups)
    }
}
