package me.rerere.rikkahub.ui.components.message

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.OrbisHelpBuild
import me.rerere.rikkahub.data.ai.tools.createOrbisHelpTool
import me.rerere.rikkahub.data.ai.tools.createOrbisOfferActionTool
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.OrbisMiniGameState
import me.rerere.rikkahub.data.orbis.agentwork.discoveryTool
import me.rerere.rikkahub.ui.pages.orbis.OrbisCapabilityAtlasCategory
import me.rerere.rikkahub.ui.pages.orbis.buildOrbisNavigationCatalog
import me.rerere.rikkahub.ui.pages.orbis.filterOrbisCapabilityAtlas
import me.rerere.rikkahub.ui.pages.orbis.orbisCapabilityAtlasEntries
import me.rerere.rikkahub.ui.pages.orbis.searchOrbisNavigationTargets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisCapabilityAndCompanionSetupTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun buildFixture(): Triple<Settings, Assistant, Assistant> {
        val visionModel = Model(
            modelId = "gemini-vision-pro",
            displayName = "gemini-vision-pro",
            type = ModelType.CHAT,
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        )
        val textModel = Model(
            modelId = "deepseek-v3",
            displayName = "deepseek-v3",
            type = ModelType.CHAT,
            inputModalities = listOf(Modality.TEXT),
        )
        val provider = ProviderSetting.OpenAI(
            name = "TestProvider",
            enabled = true,
            baseUrl = "https://api.example.internal/v1",
            apiKey = "secret-key",
            models = listOf(visionModel, textModel),
        )
        val visionAssistant = Assistant(
            id = Uuid.parse("11111111-1111-1111-1111-111111111111"),
            name = "视觉助手",
            chatModelId = visionModel.id,
        )
        val textAssistant = Assistant(
            id = Uuid.parse("22222222-2222-2222-2222-222222222222"),
            name = "纯文助手",
            chatModelId = textModel.id,
        )
        val settings = Settings(
            init = false,
            assistantId = visionAssistant.id,
            chatModelId = visionModel.id,
            assistants = listOf(visionAssistant, textAssistant),
            providers = listOf(provider),
        )
        return Triple(settings, visionAssistant, textAssistant)
    }

    @Test
    fun discoverySynonymsFindRegisteredCompanionLockToolAndSurfaceUnenabledNativeCapabilities() = runTest {
        val registeredCatalog = listOf(
            Tool("companion_lock_app", "锁定指定手机应用", execute = { emptyList() }),
            Tool("orbis_offer_action", "生成直达行动卡", execute = { emptyList() }),
        )
        val withCompanion = discoveryTool { registeredCatalog }
        val hitRes = json.parseToJsonElement(
            (withCompanion.execute(buildJsonObject { put("query", "家机锁") }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(hitRes["tools"]!!.jsonArray.any { it.jsonObject["name"]!!.jsonPrimitive.content == "companion_lock_app" })

        // Even when companion tools are NOT enabled in this turn, discovery surfaces Orbis's native capability!
        val withoutCompanion = discoveryTool { listOf(Tool("orbis_offer_action", "行动卡", execute = { emptyList() })) }
        val unenabledLock = json.parseToJsonElement(
            (withoutCompanion.execute(buildJsonObject { put("query", "家机锁 锁软件") }).single() as UIMessagePart.Text).text
        ).jsonObject
        val nativeCaps = unenabledLock["available_native_capabilities"]!!.jsonArray.map { it.jsonObject }
        val appLockCap = nativeCaps.firstOrNull { it["id"]!!.jsonPrimitive.content == "companion_app_lock" }
        assertNotNull("Expected native app_lock hint even when disabled this turn", appLockCap)
        assertTrue(appLockCap!!["native_built_in"]!!.jsonPrimitive.boolean)
        assertFalse(appLockCap["enabled_this_turn"]!!.jsonPrimitive.boolean)
        assertTrue(appLockCap["offer_action"]!!.jsonPrimitive.content.contains("companion_setup"))
        assertTrue(unenabledLock["if_missing"]!!.jsonPrimitive.content.contains("切勿说 Orbis 没有"))

        // Querying "有什么功能" surfaces capability_atlas hint
        val atlasRes = json.parseToJsonElement(
            (withoutCompanion.execute(buildJsonObject { put("query", "都有什么功能") }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(
            atlasRes["available_native_capabilities"]!!.jsonArray.any {
                it.jsonObject["id"]!!.jsonPrimitive.content == "capability_atlas"
            }
        )

        // Querying "相遇" or "encounter_join" when Encounter page is closed surfaces direct portal card (no manual toggle)
        val encounterRes = json.parseToJsonElement(
            (withoutCompanion.execute(buildJsonObject { put("query", "相遇 encounter_join") }).single() as UIMessagePart.Text).text
        ).jsonObject
        val encounterCap = encounterRes["available_native_capabilities"]!!.jsonArray
            .map { it.jsonObject }
            .firstOrNull { it["id"]!!.jsonPrimitive.content == "encounter" }
        assertNotNull("Expected native encounter capability hint", encounterCap)
        assertTrue(encounterCap!!["offer_action"]!!.jsonPrimitive.content.contains("tool_encounter"))
        assertTrue(encounterCap["how_to_enable"]!!.jsonPrimitive.content.contains("无需手动勾选工具目录"))
    }

    @Test
    fun offerActionIsCoreDirectToolAndLeadsWithCardFirstInstinct() = runTest {
        assertTrue(me.rerere.rikkahub.data.orbis.agentwork.isDefaultCoreDirectToolName(ORBIS_OFFER_ACTION_TOOL_NAME))
        val compactRemark = me.rerere.rikkahub.data.orbis.agentwork.orbisLocalToolRemark(ORBIS_OFFER_ACTION_TOOL_NAME)
        assertNotNull(compactRemark)
        assertTrue(compactRemark!!.contains("第一反应先弹卡"))
        assertTrue(compactRemark.contains("勿先让人自己翻菜单"))

        val (settings, visionAssistant, _) = buildFixture()
        val offerTool = createOrbisOfferActionTool(
            assistantId = visionAssistant.id.toString(),
            conversationId = Uuid.random().toString(),
            readSettings = { settings },
            readMiniGameLibrary = { OrbisMiniGameState() },
        )
        assertTrue(offerTool.description.startsWith("【第一反应先弹卡】"))
        assertTrue(offerTool.description.contains("tool_encounter"))
        val encounterPortal = json.parseToJsonElement(
            (offerTool.execute(buildJsonObject {
                put("kind", "portal")
                put("destination_id", "tool_encounter")
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(encounterPortal["ok"]!!.jsonPrimitive.boolean)
        assertTrue(encounterPortal["host_note"]!!.jsonPrimitive.content.contains("自动解锁"))
        assertTrue(encounterPortal["host_note"]!!.jsonPrimitive.content.contains("无需让"))
    }

    @Test
    fun helpToolDescriptionStaysBoundedAndIncludesCapabilityRadar() {
        val help = createOrbisHelpTool(emptyList(), OrbisHelpBuild("org.orbis.agent.dev", "3.0.10", "331", "debug"))
        assertTrue(help.description.length < 180)
        assertTrue(help.description.contains("锁应用"))
        assertTrue(help.description.contains("看屏幕"))
        assertTrue(help.description.contains("图鉴"))
        assertTrue(help.description.contains("ST指StillerBrain"))
    }

    @Test
    fun capabilityAtlasEntriesAreUniqueAndEveryDestinationResolvesInNavigationCatalog() {
        val (settings, visionAssistant, _) = buildFixture()
        val entries = orbisCapabilityAtlasEntries()
        assertEquals(entries.size, entries.map { it.id }.distinct().size)
        assertTrue(entries.all { it.title.isNotBlank() && it.plainSummary.isNotBlank() && it.askAiExample.isNotBlank() })

        val navCatalog = buildOrbisNavigationCatalog(
            settings = settings,
            ownerAssistantId = visionAssistant.id.toString(),
            conversationId = Uuid.random().toString(),
        ).associateBy { it.id }

        // capability_atlas itself must be indexed and searchable in Beidou navigation
        val atlasNav = navCatalog["capability_atlas"]
        assertNotNull("capability_atlas missing from navigation catalog", atlasNav)
        assertNotNull(atlasNav!!.destination)
        assertEquals("capability_atlas", searchOrbisNavigationTargets(navCatalog.values.toList(), "能力图鉴").first().id)

        // Every single capability atlas item must point to a real, reachable destination!
        for (item in entries) {
            val target = navCatalog[item.navDestinationId]
            assertNotNull("Atlas item ${item.id} points to missing navDestinationId=${item.navDestinationId}", target)
            assertNotNull("Atlas item ${item.id} has null destination for ${item.navDestinationId}", target!!.destination)
        }

        // Colloquial search inside atlas works
        assertTrue(filterOrbisCapabilityAtlas(entries, OrbisCapabilityAtlasCategory.ALL, "家机锁").any { it.id == "atlas_app_lock" })
        assertTrue(filterOrbisCapabilityAtlas(entries, OrbisCapabilityAtlasCategory.ALL, "打小报告").any { it.id == "atlas_screen_observation" })
        assertTrue(filterOrbisCapabilityAtlas(entries, OrbisCapabilityAtlasCategory.PLAY_CREATE, "五子棋").any { it.id == "atlas_minigames" })
        assertTrue(filterOrbisCapabilityAtlas(entries, OrbisCapabilityAtlasCategory.PLAY_CREATE, "相遇").any { it.id == "atlas_encounter" })
        assertTrue(filterOrbisCapabilityAtlas(entries, OrbisCapabilityAtlasCategory.PRODUCTIVITY, "写app").any { it.id == "atlas_workspace_apk" })
        assertTrue(filterOrbisCapabilityAtlas(entries, OrbisCapabilityAtlasCategory.PRODUCTIVITY, "文件夹").any { it.id == "atlas_workspace_saf" })
        assertTrue(filterOrbisCapabilityAtlas(entries, OrbisCapabilityAtlasCategory.CHAT_MEMORY, "左右滑动").any { it.id == "atlas_conversation_search_and_media" })
        assertTrue(filterOrbisCapabilityAtlas(entries, OrbisCapabilityAtlasCategory.COMPANION, "toy_lab").any { it.id == "atlas_toy_lab" })
    }

    @Test
    fun companionSetupActionCardAdaptsToVisionCapabilityEnforcesOwnerBindingAndPreservesQuickFixBlocklist() = runTest {
        val (settings, visionAssistant, textAssistant) = buildFixture()
        val convId = Uuid.random().toString()

        val visionOffer = createOrbisOfferActionTool(
            assistantId = visionAssistant.id.toString(),
            conversationId = convId,
            readSettings = { settings },
            readMiniGameLibrary = { OrbisMiniGameState() },
        )
        val textOffer = createOrbisOfferActionTool(
            assistantId = textAssistant.id.toString(),
            conversationId = convId,
            readSettings = { settings },
            readMiniGameLibrary = { OrbisMiniGameState() },
        )

        suspend fun call(tool: Tool, args: JsonObject): JsonObject =
            json.parseToJsonElement((tool.execute(args).single() as UIMessagePart.Text).text).jsonObject

        // 1. Portal to capability_atlas works cleanly
        val atlasPortal = call(visionOffer, buildJsonObject {
            put("kind", "portal")
            put("destination_id", "capability_atlas")
        })
        assertTrue(atlasPortal["ok"]!!.jsonPrimitive.boolean)
        assertEquals("capability_atlas", atlasPortal["destination_id"]!!.jsonPrimitive.content)

        // 2. Catalog mode returns all 4 setup targets + native vision capability
        val catalog = call(visionOffer, buildJsonObject { put("kind", "companion_setup") })
        assertTrue(catalog["catalog_only"]!!.jsonPrimitive.boolean)
        assertTrue(catalog["assistant_has_native_vision"]!!.jsonPrimitive.boolean)
        assertEquals(4, catalog["targets"]!!.jsonArray.size)

        // 3. Screen observation card differs cleanly for vision vs non-vision assistant
        val visionObs = call(visionOffer, buildJsonObject {
            put("kind", "companion_setup")
            put("setup_target", "screen_observation")
            put("title", "伪造标题")
        })
        assertTrue(visionObs["ok"]!!.jsonPrimitive.boolean)
        assertTrue(visionObs["assistant_has_native_vision"]!!.jsonPrimitive.boolean)
        assertTrue(visionObs["host_note"]!!.jsonPrimitive.content.contains("无需填写任何第三方视觉密钥"))

        val textObs = call(textOffer, buildJsonObject {
            put("kind", "companion_setup")
            put("setup_target", "screen_observation")
        })
        assertTrue(textObs["ok"]!!.jsonPrimitive.boolean)
        assertFalse(textObs["assistant_has_native_vision"]!!.jsonPrimitive.boolean)
        assertTrue(textObs["host_note"]!!.jsonPrimitive.content.contains("备用模型"))

        // 4. Extracted card ALWAYS uses host-authored title, never AI-supplied spoofed title
        val parsed = extractOrbisActionCards(
            listOf(
                UIMessagePart.Tool(
                    toolCallId = "cs-1",
                    toolName = ORBIS_OFFER_ACTION_TOOL_NAME,
                    input = "{}",
                    output = listOf(UIMessagePart.Text(visionObs.toString())),
                )
            )
        ).single()
        assertEquals(OrbisActionCardKind.COMPANION_SETUP, parsed.kind)
        assertEquals("screen_observation", parsed.setupTarget)
        assertEquals(visionAssistant.id.toString(), parsed.ownerAssistantId)
        assertFalse("Host title must ignore AI spoofed title", parsed.title.contains("伪造"))

        // 5. applyOrbisEnableCompanionDevice enforces owner binding and enables CompanionDevice idempotently
        val (unchanged, rejectMsg) = applyOrbisEnableCompanionDevice(
            settings = settings,
            assistantId = visionAssistant.id,
            expectedOwnerAssistantId = textAssistant.id.toString(),
        )
        assertEquals(settings, unchanged)
        assertTrue(rejectMsg.contains("不属于当前助手"))

        val (updated, okMsg) = applyOrbisEnableCompanionDevice(
            settings = settings,
            assistantId = visionAssistant.id,
            expectedOwnerAssistantId = visionAssistant.id.toString(),
        )
        assertTrue(LocalToolOption.CompanionDevice in updated.assistants.first { it.id == visionAssistant.id }.localTools)
        assertFalse(LocalToolOption.CompanionDevice in updated.assistants.first { it.id == textAssistant.id }.localTools)
        assertTrue(okMsg.contains("已为"))

        // 6. Security invariant preserved: quick_fix toggle_local_tool still blocks orbis_companion_native
        val blockedQuickFix = call(visionOffer, buildJsonObject {
            put("kind", "quick_fix")
            put("fix_kind", "toggle_local_tool")
            put("target_key", "orbis_companion_native")
        })
        assertFalse(blockedQuickFix["ok"]!!.jsonPrimitive.boolean)
        assertEquals("high_privilege_tool_requires_settings_page", blockedQuickFix["error"]!!.jsonPrimitive.content)
    }
}
