package me.rerere.rikkahub.data.ai.tools

import java.util.UUID
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.snapshotGenerationTools
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.agentwork.DEFERRED_CALL_TOOL
import me.rerere.rikkahub.data.orbis.agentwork.DISCOVERY_TOOL
import me.rerere.rikkahub.data.orbis.agentwork.ResolvedToolInvocation
import me.rerere.rikkahub.data.orbis.agentwork.discoveryTool
import me.rerere.rikkahub.data.orbis.agentwork.partitionDeferredTools
import me.rerere.rikkahub.data.orbis.agentwork.refreshDiscovery
import me.rerere.rikkahub.data.orbis.agentwork.resolveEffectiveToolInvocation
import me.rerere.rikkahub.data.orbis.boundary.AssistantBoundary
import me.rerere.rikkahub.data.orbis.boundary.BoundaryChoice
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelRule
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelRuleStore
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the exact native sentinel tool catalog seen by the model in a new ordinary chat window
 * of the same assistant (with a synthetic rule bound to an older window), across all 6 combinations
 * of assistant tool permissions, deferred tool folding, and tool discovery.
 */
class OrbisSentinelCatalogDiscoveryTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val helpBuild = OrbisHelpBuild("org.orbis.agent", "3.0.5", "320", "release")
    private val allSentinelToolNames = setOf(
        "orbis_sentinel_guide",
        "orbis_sentinel_list",
        "orbis_sentinel_read",
        "orbis_sentinel_create",
        "orbis_sentinel_update",
        "orbis_sentinel_rebind",
        "orbis_sentinel_pause",
        "orbis_sentinel_resume",
        "orbis_sentinel_delete",
    )

    private inner class SyntheticNewWindowFixture(
        val assistantUuid: Uuid = Uuid.random(),
        val oldConversationId: String = UUID.randomUUID().toString(),
        val newConversationId: String = UUID.randomUUID().toString(),
    ) {
        val assistantId: String = assistantUuid.toString()
        private var persisted: String? = null
        val store = OrbisSentinelRuleStore(
            read = { persisted },
            write = { persisted = it },
        )
        val existingRule: OrbisSentinelRule = store.create(
            OrbisSentinelRule(
                assistantId = assistantId,
                conversationId = oldConversationId,
                type = OrbisSentinelType.RITUAL,
                name = "早安合成哨兵",
                prompt = "早安，记得喝水",
                dailyAtLocal = "09:00",
                enabled = true,
                createdAtMs = 1_700_000_000_000L,
                updatedAtMs = 1_700_000_000_000L,
            )
        )

        fun buildNewWindowCatalog(
            agentWorkEnabled: Boolean,
            deferredToolsEnabled: Boolean,
            stoppedToolGroups: Set<String> = emptySet(),
            boundary: AssistantBoundary = AssistantBoundary(),
            nowMs: Long = 1_700_000_100_000L,
        ): CatalogRun {
            val assistant = Assistant(
                id = assistantUuid,
                name = "测试助手",
                stoppedToolGroups = stoppedToolGroups,
                orbisDeferredToolsEnabled = deferredToolsEnabled,
            )
            val hostAddress = HostUserAddress()
            val rawTools = buildList {
                if (agentWorkEnabled) {
                    add(discoveryTool { emptyList() })
                }
                addAll(
                    createOrbisSentinelTools(
                        store = store,
                        assistantId = assistantId,
                        conversationId = newConversationId,
                        now = { nowMs },
                        targetAvailable = { it.conversationId == newConversationId },
                        address = hostAddress,
                    )
                )
                // Representative non-core tool so deferred partitioning activates just like real runs.
                add(Tool(name = "orbis_gallery_list", description = "列出格子作品", execute = { emptyList() }))
                add(Tool(name = "orbis_memory", description = "本机便签", execute = { emptyList() }))
            }
            val groupGuarded = applyOrbisToolGroupPolicy(
                tools = rawTools,
                ownerId = assistantId,
                readAssistant = { assistant },
                address = hostAddress,
            )
            val boundaryGuarded = appendOrbisHelpTool(groupGuarded, helpBuild, enabled = true, address = hostAddress)
                .map { tool ->
                    tool.copy(
                        isSelected = { boundary.permits("tool", tool.name) && tool.isSelected() },
                        isApprovalCurrent = { boundary.permits("tool", tool.name) && tool.isApprovalCurrent() },
                    )
                }
                .map { markBuiltinToolText(it, hostAddress) }
                .let { refreshOrbisHelpForTools(it, hostAddress) }
                .let { refreshDiscovery(it) }

            val generationPrepared = refreshOrbisHelpForTools(
                snapshotGenerationTools(boundaryGuarded).map { projectBuiltinToolAddress(it, hostAddress) },
                hostAddress,
            )
            val partition = partitionDeferredTools(
                allTools = generationPrepared,
                enabled = deferredToolsEnabled,
            )
            return CatalogRun(partition.advertised, partition.deferred, partition.fullCatalog)
        }
    }

    private data class CatalogRun(
        val advertised: List<Tool>,
        val deferred: List<Tool>,
        val fullCatalog: List<Tool>,
    )

    private suspend fun discover(run: CatalogRun, args: JsonObject): JsonObject {
        val tool = run.advertised.first { it.name == DISCOVERY_TOOL }
        val text = (tool.execute(args).single() as UIMessagePart.Text).text
        return json.parseToJsonElement(text).jsonObject
    }

    @Test
    fun baselineNoDeferredAndNoAgentWorkExposesAllNineSentinelsDirectly() = runTest {
        val fx = SyntheticNewWindowFixture()
        val run = fx.buildNewWindowCatalog(agentWorkEnabled = false, deferredToolsEnabled = false)
        val advertisedNames = run.advertised.map { it.name }.toSet()
        assertTrue(advertisedNames.containsAll(allSentinelToolNames))
        assertFalse(DISCOVERY_TOOL in advertisedNames)
        assertTrue(run.deferred.isEmpty())
    }

    @Test
    fun combination1_normalPermissions_deferredOff_agentWorkOn_exposesAndDiscoversCreateAndRebind() = runTest {
        val fx = SyntheticNewWindowFixture()
        val run = fx.buildNewWindowCatalog(agentWorkEnabled = true, deferredToolsEnabled = false)

        assertTrue(run.advertised.map { it.name }.containsAll(allSentinelToolNames))
        for (name in listOf("orbis_sentinel_create", "orbis_sentinel_rebind", "  orbis_sentinel_rebind  ")) {
            val res = discover(run, buildJsonObject { put("name", name) })
            assertEquals("Expected $name to be found", JsonPrimitive(true), res["ok"])
            assertEquals(JsonPrimitive(1), res["matches"])
            assertNotNull(res["tools"]!!.jsonArray.single().jsonObject["parameters"])
        }

        // Rebind synthetic old-window rule into the new window and verify persistence.
        val rebindTool = run.advertised.first { it.name == "orbis_sentinel_rebind" }
        val rebindOut = json.parseToJsonElement(
            (rebindTool.execute(buildJsonObject { put("rule_id", fx.existingRule.id) }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals(JsonPrimitive(true), rebindOut["saved"])
        assertEquals(fx.newConversationId, fx.store.get(fx.existingRule.id)?.conversationId)
    }

    @Test
    fun combination2_normalPermissions_deferredOn_agentWorkOff_keepsCreateAndRebindDirectAndSurfacesFoldedSentinels() = runTest {
        val fx = SyntheticNewWindowFixture()
        val run = fx.buildNewWindowCatalog(agentWorkEnabled = false, deferredToolsEnabled = true)

        val advertisedNames = run.advertised.map { it.name }.toSet()
        val deferredNames = run.deferred.map { it.name }.toSet()
        assertTrue(DISCOVERY_TOOL in advertisedNames)
        assertTrue(DEFERRED_CALL_TOOL in advertisedNames)
        assertTrue("orbis_sentinel_list" in advertisedNames)
        assertTrue("orbis_sentinel_read" in advertisedNames)
        assertTrue("orbis_sentinel_create" in advertisedNames)
        assertTrue("orbis_sentinel_update" in advertisedNames)
        assertTrue("orbis_sentinel_rebind" in advertisedNames)
        assertTrue("orbis_sentinel_delete" in advertisedNames)
        assertTrue(deferredNames.containsAll(setOf("orbis_sentinel_guide", "orbis_sentinel_pause", "orbis_sentinel_resume")))

        val proxyDesc = run.advertised.first { it.name == DEFERRED_CALL_TOOL }.description
        assertTrue("Deferred proxy description should surface native sentinels group", proxyDesc.contains("本机哨兵(3)"))

        for (directName in listOf("orbis_sentinel_create", "orbis_sentinel_rebind")) {
            val res = discover(run, buildJsonObject { put("name", directName) })
            assertEquals(JsonPrimitive(true), res["ok"])
            val hit = res["tools"]!!.jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("direct"), hit["invoke_via"])
            assertNotNull(hit["parameters"])
        }
        for (foldedName in listOf("orbis_sentinel_pause", "orbis_sentinel_resume")) {
            val res = discover(run, buildJsonObject { put("name", foldedName) })
            assertEquals(JsonPrimitive(true), res["ok"])
            val hit = res["tools"]!!.jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(DEFERRED_CALL_TOOL), hit["invoke_via"])
        }

        // Folded pause tool executes cleanly via orbis_tool_call proxy.
        val pauseCall = UIMessagePart.Tool("c1", DEFERRED_CALL_TOOL, """{"name":"orbis_sentinel_pause","arguments":{"rule_id":"${fx.existingRule.id}"}}""")
        val resolved = resolveEffectiveToolInvocation(pauseCall, run.advertised, run.fullCatalog, json)
        assertTrue(resolved is ResolvedToolInvocation.Target)
        val target = resolved as ResolvedToolInvocation.Target
        target.definition.execute(target.arguments)
        assertEquals(false, fx.store.get(fx.existingRule.id)?.enabled)
    }

    @Test
    fun combination3_normalPermissions_deferredOn_agentWorkOn_discoversAllNineSentinels() = runTest {
        val fx = SyntheticNewWindowFixture()
        val run = fx.buildNewWindowCatalog(agentWorkEnabled = true, deferredToolsEnabled = true)

        for (name in allSentinelToolNames) {
            val res = discover(run, buildJsonObject { put("name", name) })
            assertEquals("Expected $name discoverable", JsonPrimitive(true), res["ok"])
            assertEquals(JsonPrimitive(1), res["matches"])
        }
    }

    @Test
    fun combination4_allStoppableToolGroupsDisabled_deferredOn_agentWorkOn_neverHidesNativeSentinels() = runTest {
        val fx = SyntheticNewWindowFixture()
        val allGroups = orbisToolGroups.mapTo(mutableSetOf()) { it.id }
        val run = fx.buildNewWindowCatalog(
            agentWorkEnabled = true,
            deferredToolsEnabled = true,
            stoppedToolGroups = allGroups,
        )

        // Gallery is stopped, but native sentinels do not belong to any stoppable tool group.
        val galleryRes = discover(run, buildJsonObject { put("name", "orbis_gallery_list") })
        assertEquals(JsonPrimitive(false), galleryRes["ok"])
        assertEquals(JsonPrimitive("tool_not_in_current_catalog"), galleryRes["code"])

        for (name in listOf("orbis_sentinel_create", "orbis_sentinel_rebind", "orbis_sentinel_list", "orbis_sentinel_update")) {
            val res = discover(run, buildJsonObject { put("name", name) })
            assertEquals("Native sentinel $name must survive stoppedToolGroups", JsonPrimitive(true), res["ok"])
        }
    }

    @Test
    fun combination5_assistantToolBoundaryDisablesCreateAndRebind_deferredOff_reproducesExactSymptom() = runTest {
        val fx = SyntheticNewWindowFixture()
        val boundary = AssistantBoundary(
            grants = setOf("tool"),
            tools = mapOf(
                "orbis_sentinel_create" to BoundaryChoice(enabled = false),
                "orbis_sentinel_rebind" to BoundaryChoice(enabled = false),
            ),
        )
        val run = fx.buildNewWindowCatalog(
            agentWorkEnabled = true,
            deferredToolsEnabled = false,
            boundary = boundary,
        )

        // list / update / pause / resume remain available in the new window...
        for (working in listOf("orbis_sentinel_list", "orbis_sentinel_update", "orbis_sentinel_pause", "orbis_sentinel_resume")) {
            val res = discover(run, buildJsonObject { put("name", working) })
            assertEquals(JsonPrimitive(true), res["ok"])
        }
        // ...while create and rebind both return tool_not_in_current_catalog!
        for (missing in listOf("orbis_sentinel_create", "orbis_sentinel_rebind")) {
            val res = discover(run, buildJsonObject { put("name", missing) })
            assertEquals(JsonPrimitive(false), res["ok"])
            assertEquals(JsonPrimitive("tool_not_in_current_catalog"), res["code"])
        }
    }

    @Test
    fun combination6_assistantToolBoundaryDisablesCreateAndRebind_deferredOn_reproducesExactSymptom() = runTest {
        val fx = SyntheticNewWindowFixture()
        val boundary = AssistantBoundary(
            grants = setOf("tool"),
            tools = mapOf(
                "orbis_sentinel_create" to BoundaryChoice(enabled = false),
                "orbis_sentinel_rebind" to BoundaryChoice(enabled = false),
            ),
        )
        val run = fx.buildNewWindowCatalog(
            agentWorkEnabled = true,
            deferredToolsEnabled = true,
            boundary = boundary,
        )

        for (working in listOf("orbis_sentinel_list", "orbis_sentinel_update", "orbis_sentinel_pause", "orbis_sentinel_resume")) {
            val res = discover(run, buildJsonObject { put("name", working) })
            assertEquals(JsonPrimitive(true), res["ok"])
        }
        for (missing in listOf("orbis_sentinel_create", "orbis_sentinel_rebind")) {
            val res = discover(run, buildJsonObject { put("name", missing) })
            assertEquals(JsonPrimitive(false), res["ok"])
            assertEquals(JsonPrimitive("tool_not_in_current_catalog"), res["code"])

            val proxyCall = UIMessagePart.Tool("c_$missing", DEFERRED_CALL_TOOL, """{"name":"$missing","arguments":{}}""")
            val resolved = resolveEffectiveToolInvocation(proxyCall, run.advertised, run.fullCatalog, json)
            assertTrue(resolved is ResolvedToolInvocation.ProxyError)
            assertTrue((resolved as ResolvedToolInvocation.ProxyError).errorJson.contains("deferred_tool_not_found"))
        }
    }

    @Test
    fun builtInHelpAndAutomationGuideIncludeSentinelRebindInCatalogAndInstructions() = runTest {
        val fx = SyntheticNewWindowFixture()
        val run = fx.buildNewWindowCatalog(agentWorkEnabled = true, deferredToolsEnabled = true)
        val helpTool = run.advertised.first { it.name == ORBIS_HELP_TOOL_NAME }

        val toolsTopic = json.parseToJsonElement(
            (helpTool.execute(buildJsonObject { put("topic", "tools") }).single() as UIMessagePart.Text).text
        ).jsonObject["content"]!!.jsonObject
        val sentinelCategory = toolsTopic["categories"]!!.jsonArray
            .map { it.jsonObject }
            .single { it["category"]?.jsonPrimitive?.content == "native_sentinels" }
        val sentinelTools = sentinelCategory["tools"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertEquals(allSentinelToolNames, sentinelTools)
        assertTrue(sentinelCategory["use"]!!.jsonPrimitive.content.contains("orbis_sentinel_rebind"))
        val otherNative = toolsTopic["other_native_tool_names"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertFalse("orbis_sentinel_rebind must be categorized under native_sentinels, not other_native_tool_names", "orbis_sentinel_rebind" in otherNative)

        val staticCategories = orbisPublicStaticManual()["category_catalog"]!!.jsonArray.map { it.jsonObject }
        val staticSentinels = staticCategories.single { it["category"]?.jsonPrimitive?.content == "native_sentinels" }
        assertTrue(
            staticSentinels["known_tool_names"]!!.jsonArray.map { it.jsonPrimitive.content }.contains("orbis_sentinel_rebind")
        )

        val chapter = orbisManualChapters.single { it.id == "automation" }
        assertTrue("orbis_sentinel_rebind" in chapter.tools)
        val sentinelSection = chapter.sections.single { it.title == "哨兵" }
        assertTrue(sentinelSection.text.contains("orbis_sentinel_rebind"))
        assertTrue(sentinelSection.text.contains("rebind"))
    }
}
