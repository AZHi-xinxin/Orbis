package me.rerere.rikkahub.data.orbis.agentwork

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.withMcpModelName
import me.rerere.rikkahub.data.model.OrbisToolFoldingConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OrbisToolDiscoveryEnhancementTest {
    @get:Rule val temp = TemporaryFolder()

    private fun sampleTool(
        name: String,
        description: String = "desc of $name",
        selected: Boolean = true,
    ): Tool = Tool(
        name = name,
        description = description,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("target", buildJsonObject { put("type", "string") })
                },
                required = listOf("target"),
            )
        },
        isSelected = { selected },
        execute = { error("Discovery must not execute target") },
    )

    private suspend fun Tool.call(args: JsonObject): JsonObject {
        val reply = execute(args).single() as UIMessagePart.Text
        return Json.parseToJsonElement(reply.text).jsonObject
    }

    @Test
    fun chineseCategoriesClassifyBuiltInPluginsCloudEncounterAndMcpWithoutInventingRemarks() {
        val theme = sampleTool("orbis_theme")
        val schedule = sampleTool("orbis_schedule_create")
        val workspace = sampleTool("workspace_read_file")
        val encounter = sampleTool("encounter_act")
        val plugin = sampleTool("plugin_weather_card")
        val mcp = sampleTool("mcp__腾讯文档__sheet.read").withMcpModelName()

        assertEquals("外观与互动", orbisToolCategory(theme))
        assertEquals("日程与生活", orbisToolCategory(schedule))
        assertEquals("工作区与文件", orbisToolCategory(workspace))
        assertEquals("相遇同游", orbisToolCategory(encounter))
        assertEquals("个人插件", orbisToolCategory(plugin))
        assertEquals("MCP·腾讯文档", orbisToolCategory(mcp))

        // External MCP and plugin tools still never get fabricated built-in remarks.
        assertNull(orbisLocalToolRemark(mcp.name))
        assertNull(orbisLocalToolRemark(plugin.name))
    }

    @Test
    fun discoverySupportsChineseCategoryOverviewAndFiltering() = runTest {
        val store = OrbisToolDiscoveryStore(File(temp.root, "a1.json"))
        val tools = listOf(
            sampleTool("orbis_theme", "编辑主题装扮"),
            sampleTool("orbis_pet", "照料助手宠物"),
            sampleTool("orbis_schedule_list", "查询本机日程"),
            sampleTool("mcp__腾讯文档__sheet.read", "读取表格").withMcpModelName(),
        )
        val partition = partitionDeferredTools(tools, enabled = true, discoveryStore = store)
        val discover = partition.advertised.single { it.name == DISCOVERY_TOOL }

        // Empty query returns categories overview.
        val allReply = discover.call(buildJsonObject {})
        assertEquals(JsonPrimitive(true), allReply["ok"])
        val categories = allReply.getValue("categories").jsonArray.map {
            it.jsonObject.getValue("category").jsonPrimitive.content
        }.toSet()
        assertTrue("外观与互动" in categories)
        assertTrue("日程与生活" in categories)
        assertTrue("MCP·腾讯文档" in categories)

        // Category filter narrows strictly to that bucket.
        val appearance = discover.call(buildJsonObject { put("category", "外观与互动") })
        assertEquals(JsonPrimitive("category"), appearance["match_mode"])
        val hitNames = appearance.getValue("tools").jsonArray.map {
            it.jsonObject.getValue("name").jsonPrimitive.content
        }.toSet()
        assertEquals(setOf("orbis_theme", "orbis_pet"), hitNames)

        // Unmatched category returns 0 hits plus available categories to guide retry.
        val miss = discover.call(buildJsonObject { put("category", "不存在的分类") })
        assertEquals(JsonPrimitive(0), miss["matches"])
        assertNotNull(miss["categories"])
    }

    @Test
    fun aiMaintainedAliasesPersistBoostSearchAndKeepWireSchemasBitIdentical() = runTest {
        val storeFile = File(temp.root, "assistant_aliases.json")
        val store = OrbisToolDiscoveryStore(storeFile)
        val alarm = sampleTool("companion_set_alarm", "设定一次性手机闹钟")
        val mcp = sampleTool("mcp__MDLmcp__coupon_list", "查看麦当劳优惠券").withMcpModelName()
        val memory = sampleTool("orbis_memory", "读写便签记忆")
        val all = listOf(alarm, mcp, memory)

        val beforePartition = partitionDeferredTools(all, enabled = true, discoveryStore = store)
        val beforeProxyDesc = beforePartition.advertised.single { it.name == DEFERRED_CALL_TOOL }.description
        val beforeDiscoverDesc = beforePartition.advertised.single { it.name == DISCOVERY_TOOL }.description
        val beforeDiscoverParams = beforePartition.advertised.single { it.name == DISCOVERY_TOOL }.parameters().toString()

        val discover = beforePartition.advertised.single { it.name == DISCOVERY_TOOL }

        // Save custom aliases for folded tools (including MCP alias resolution).
        val setAlarm = discover.call(buildJsonObject {
            put("alias_action", "set")
            put("alias_tool", "companion_set_alarm")
            put("aliases", JsonArray(listOf(JsonPrimitive("叫早"), JsonPrimitive("早上叫醒"))))
        })
        assertEquals(JsonPrimitive(true), setAlarm["ok"])
        assertEquals(JsonPrimitive("none"), setAlarm["cache_impact"])

        val setMcp = discover.call(buildJsonObject {
            put("alias_action", "set")
            put("alias_tool", "mcp__MDLmcp__coupon_list")
            put("aliases", JsonArray(listOf(JsonPrimitive("金拱门神券"))))
        })
        assertEquals(JsonPrimitive(true), setMcp["ok"])

        // Reopen from disk to prove durability & assistant isolation.
        val reopened = OrbisToolDiscoveryStore(storeFile)
        val otherAssistant = OrbisToolDiscoveryStore(File(temp.root, "other_assistant.json"))
        assertTrue(otherAssistant.allAliases().isEmpty())

        val afterPartition = partitionDeferredTools(all, enabled = true, discoveryStore = reopened)
        // Zero prefix-cache disruption: advertised wire descriptions & schemas are byte-for-byte identical.
        assertEquals(beforeProxyDesc, afterPartition.advertised.single { it.name == DEFERRED_CALL_TOOL }.description)
        assertEquals(beforeDiscoverDesc, afterPartition.advertised.single { it.name == DISCOVERY_TOOL }.description)
        assertEquals(beforeDiscoverParams, afterPartition.advertised.single { it.name == DISCOVERY_TOOL }.parameters().toString())

        val discoverAfter = afterPartition.advertised.single { it.name == DISCOVERY_TOOL }
        val aliasHit = discoverAfter.call(buildJsonObject { put("query", "金拱门神券") })
        assertEquals(JsonPrimitive(1), aliasHit["matches"])
        val hitObj = aliasHit.getValue("tools").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(mcp.name), hitObj["name"])
        assertEquals(JsonPrimitive(DEFERRED_CALL_TOOL), hitObj["invoke_via"])
        assertNotNull("Exact alias match returns full parameters immediately", hitObj["parameters"])
        assertTrue(hitObj.getValue("aliases").jsonArray.any { it.jsonPrimitive.content == "金拱门神券" })

        // List & remove aliases cleanly.
        val listed = discoverAfter.call(buildJsonObject { put("alias_action", "list") })
        assertEquals(JsonPrimitive(2), listed["count"])
        val removed = discoverAfter.call(buildJsonObject {
            put("alias_action", "remove")
            put("alias_tool", mcp.name)
        })
        assertEquals(JsonPrimitive(true), removed["removed"])
        assertEquals(JsonPrimitive(0), discoverAfter.call(buildJsonObject { put("query", "金拱门神券") })["matches"])
    }

    @Test
    fun recentSuccessPathsStoreOnlyArgKeysSkipSensitiveAndFailedAndFilterToLiveCatalog() = runTest {
        var clock = 1_700_000_000_000L
        val file = File(temp.root, "recent.json")
        val store = OrbisToolDiscoveryStore(file, nowMs = { clock += 1_000L; clock })

        val alarm = sampleTool("companion_set_alarm", "定闹钟")
        val privateTool = sampleTool("orbis_private_room_write", "隐私室写入")
        val disabled = sampleTool("orbis_schedule_create", "建日程", selected = false)
        val discoverMeta = sampleTool(DISCOVERY_TOOL, "查工具")

        // Record a real success containing secret values — only KEYS may be persisted.
        store.recordSuccessIfEligible(
            tool = alarm,
            arguments = buildJsonObject {
                put("time", "07:30")
                put("secret_note", "PRIVATE_TOKEN_XYZ_999")
            },
            output = listOf(UIMessagePart.Text("""{"ok":true,"id":"a1"}""")),
        )
        // Failed output must NOT be recorded.
        store.recordSuccessIfEligible(
            tool = sampleTool("orbis_theme", "主题"),
            arguments = buildJsonObject { put("mode", "dark") },
            output = listOf(UIMessagePart.Text("""{"ok":false,"code":"failed"}""")),
        )
        // Private-room tool and meta discovery tool must NEVER be recorded.
        store.recordSuccessIfEligible(
            tool = privateTool,
            arguments = buildJsonObject { put("title", "secret") },
            output = listOf(UIMessagePart.Text("""{"ok":true}""")),
        )
        store.recordSuccessIfEligible(
            tool = discoverMeta,
            arguments = buildJsonObject { put("query", "闹钟") },
            output = listOf(UIMessagePart.Text("""{"ok":true}""")),
        )
        // Disabled tool recorded earlier should not leak when unselected this turn.
        store.recordSuccessIfEligible(
            tool = disabled,
            arguments = buildJsonObject { put("title", "开会") },
            output = listOf(UIMessagePart.Text("""{"ok":true}""")),
        )

        val rawDisk = file.readText(Charsets.UTF_8)
        assertFalse("Secret argument values must never be persisted", rawDisk.contains("PRIVATE_TOKEN_XYZ_999"))
        assertFalse("Private room tool must never be persisted", rawDisk.contains("orbis_private_room_write"))
        assertFalse("Failed tool must not be persisted", rawDisk.contains("orbis_theme"))

        val partition = partitionDeferredTools(
            allTools = listOf(alarm, privateTool, disabled, sampleTool("orbis_theme", "主题")),
            enabled = true,
            discoveryStore = store,
        )
        val discover = partition.advertised.single { it.name == DISCOVERY_TOOL }
        val recentReply = discover.call(buildJsonObject { put("recent", true) })
        assertEquals(JsonPrimitive(true), recentReply["ok"])
        assertEquals(JsonPrimitive("recent_successes"), recentReply["mode"])
        assertEquals(JsonPrimitive("none"), recentReply["cache_impact"])
        assertFalse(recentReply.toString().contains("PRIVATE_TOKEN_XYZ_999"))

        val recentArr = recentReply.getValue("recent_tools").jsonArray
        assertEquals(1, recentArr.size)
        val entry = recentArr.single().jsonObject
        assertEquals(JsonPrimitive("companion_set_alarm"), entry["name"])
        assertEquals(JsonPrimitive("哨兵与陪伴"), entry["category"])
        assertEquals(JsonPrimitive(DEFERRED_CALL_TOOL), entry["invoke_via"])
        assertEquals(
            listOf("secret_note", "time"),
            entry.getValue("arg_keys").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun foldingStatusSurfacesChineseCategoriesAndCustomAliases() = runTest {
        val store = OrbisToolDiscoveryStore(File(temp.root, "fold_status.json"))
        store.setAliases("orbis_theme", listOf("换皮肤"))
        val catalog = listOf(
            sampleTool("orbis_theme", "主题"),
            sampleTool("orbis_schedule_list", "日程"),
        )
        val folding = createOrbisToolFoldingTool(
            readState = { OrbisToolFoldingSnapshot(enabled = true, config = OrbisToolFoldingConfig()) },
            saveState = { _, _ -> true },
            catalogProvider = { catalog },
            discoveryStore = store,
        )
        val allStatus = folding.call(buildJsonObject { put("action", "status") })
        assertNotNull(allStatus["categories"])
        val byCat = folding.call(buildJsonObject {
            put("action", "status")
            put("category", "外观")
        })
        assertEquals(JsonPrimitive(1), byCat["matched"])
        val item = byCat.getValue("tools").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("orbis_theme"), item["name"])
        assertEquals(JsonPrimitive("外观与互动"), item["category"])
        assertTrue(item.getValue("aliases").jsonArray.any { it.jsonPrimitive.content == "换皮肤" })

        val byAlias = folding.call(buildJsonObject {
            put("action", "status")
            put("query", "换皮肤")
        })
        assertEquals(JsonPrimitive(1), byAlias["matched"])
    }

    @Test
    fun staleDiscoveryToolInAllToolsStillReceivesLiveAliasStoreAndDeferredNamesOnDispatch() = runTest {
        val store = OrbisToolDiscoveryStore(File(temp.root, "dispatch_bug.json"))
        // Mimics ChatToolFactory when LocalToolOption.AgentWork is explicitly enabled:
        // allTools already contains a pre-built `orbis_tool_discover` with discoveryStore = null.
        val staleDiscover = discoveryTool { emptyList() }
        val foldedGallery = sampleTool("orbis_gallery_list", "列出格子作品目录")
        val foldedAlarm = sampleTool("companion_set_alarm", "设定一次性手机闹钟")
        store.recordSuccessIfEligible(
            tool = foldedGallery,
            arguments = buildJsonObject { put("offset", 0) },
            output = listOf(UIMessagePart.Text("""{"ok":true}""")),
        )
        val rawCatalog = refreshDiscovery(listOf(staleDiscover, foldedGallery, foldedAlarm))

        for (foldingEnabled in listOf(true, false)) {
            val partition = partitionDeferredTools(
                allTools = rawCatalog,
                enabled = foldingEnabled,
                discoveryStore = store,
            )
            val setCall = UIMessagePart.Tool(
                toolCallId = "call-alias-set-$foldingEnabled",
                toolName = DISCOVERY_TOOL,
                input = """{"alias_action":"set","alias_tool":"orbis_gallery_list","aliases":["格子目录"]}""",
            )
            val resolvedSet = resolveEffectiveToolInvocation(
                toolCall = setCall,
                advertisedTools = partition.advertised,
                fullCatalog = partition.fullCatalog,
                json = Json,
            ) as ResolvedToolInvocation.Target
            val setReply = resolvedSet.definition.call(resolvedSet.arguments.jsonObject)
            assertEquals("foldingEnabled=$foldingEnabled should not return alias_store_unavailable", JsonPrimitive(true), setReply["ok"])

            val listCall = UIMessagePart.Tool(
                toolCallId = "call-alias-list-$foldingEnabled",
                toolName = DISCOVERY_TOOL,
                input = """{"alias_action":"list"}""",
            )
            val resolvedList = resolveEffectiveToolInvocation(
                toolCall = listCall,
                advertisedTools = partition.advertised,
                fullCatalog = partition.fullCatalog,
                json = Json,
            ) as ResolvedToolInvocation.Target
            val listReply = resolvedList.definition.call(resolvedList.arguments.jsonObject)
            assertEquals(JsonPrimitive(true), listReply["ok"])
            assertEquals(JsonPrimitive(1), listReply["count"])

            val recentCall = UIMessagePart.Tool(
                toolCallId = "call-recent-$foldingEnabled",
                toolName = DISCOVERY_TOOL,
                input = """{"recent":true}""",
            )
            val resolvedRecent = resolveEffectiveToolInvocation(
                toolCall = recentCall,
                advertisedTools = partition.advertised,
                fullCatalog = partition.fullCatalog,
                json = Json,
            ) as ResolvedToolInvocation.Target
            val recentReply = resolvedRecent.definition.call(resolvedRecent.arguments.jsonObject)
            assertEquals(JsonPrimitive(1), recentReply["count"])
            if (foldingEnabled) {
                val recentItem = recentReply.getValue("recent_tools").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive(DEFERRED_CALL_TOOL), recentItem["invoke_via"])
            }
        }
    }

    @Test
    fun batchNamesLookupAndIncludeSchemaAndActionableErrorsWorkCleanly() = runTest {
        val store = OrbisToolDiscoveryStore(File(temp.root, "batch.json"))
        val galleryTools = listOf(
            sampleTool("orbis_gallery_list", "列出格子作品目录"),
            sampleTool("orbis_gallery_begin", "新建格子草稿"),
            sampleTool("orbis_gallery_append", "追加格子正文"),
            sampleTool("orbis_gallery_publish", "发布格子作品"),
            sampleTool("mcp__腾讯文档__sheet.read", "读取表格").withMcpModelName(),
        )
        store.recordSuccessIfEligible(
            tool = galleryTools[0],
            arguments = buildJsonObject { put("secret", "SHOULD_NOT_SAVE") },
            output = listOf(UIMessagePart.Text("""{"ok":true}""")),
        )
        val partition = partitionDeferredTools(galleryTools, enabled = true, discoveryStore = store)
        val discover = partition.advertised.single { it.name == DISCOVERY_TOOL }

        // 1. Batch lookup returns full schemas for all found tools and reports partial missing cleanly.
        val batch = discover.call(buildJsonObject {
            put(
                "names",
                JsonArray(
                    listOf(
                        "orbis_gallery_list",
                        "orbis_gallery_begin",
                        "orbis_gallery_append",
                        "orbis_gallery_publish",
                        "nonexistent_tool",
                    ).map(::JsonPrimitive)
                ),
            )
        })
        assertEquals(JsonPrimitive(true), batch["ok"])
        assertEquals(JsonPrimitive("batch_names"), batch["match_mode"])
        assertEquals(JsonPrimitive(5), batch["requested"])
        assertEquals(JsonPrimitive(4), batch["matches"])
        val returnedTools = batch.getValue("tools").jsonArray
        assertEquals(4, returnedTools.size)
        assertTrue(returnedTools.all { it.jsonObject["parameters"] != null })
        assertTrue(returnedTools.all { it.jsonObject["invoke_via"] == JsonPrimitive(DEFERRED_CALL_TOOL) })
        val missing = batch.getValue("not_found").jsonArray
        assertEquals(1, missing.size)
        assertEquals(JsonPrimitive("nonexistent_tool"), missing.single().jsonObject["name"])

        // 2. include_schema=true on query returns full schemas for 4-tool workflow without 4 extra calls.
        val queryWithSchema = discover.call(buildJsonObject {
            put("query", "格子")
            put("include_schema", true)
        })
        assertEquals(JsonPrimitive(4), queryWithSchema["matches"])
        assertTrue(queryWithSchema.getValue("tools").jsonArray.all { it.jsonObject["parameters"] != null })

        // 3. recent=true with include_schema=true includes live schema without leaking argument values.
        val recentWithSchema = discover.call(buildJsonObject {
            put("recent", true)
            put("include_schema", true)
        })
        assertFalse(recentWithSchema.toString().contains("SHOULD_NOT_SAVE"))
        val recentEntry = recentWithSchema.getValue("recent_tools").jsonArray.single().jsonObject
        assertNotNull(recentEntry["parameters"])

        // 4. Actionable validation hints: multi-name in `name` tells AI to use `names`, unknown key lists allowed keys.
        val multiInName = discover.call(buildJsonObject { put("name", "orbis_gallery_list, orbis_gallery_begin") })
        assertEquals(JsonPrimitive(false), multiInName["ok"])
        assertEquals(JsonPrimitive("use_names_for_batch"), multiInName["code"])
        assertTrue(multiInName.getValue("message").jsonPrimitive.content.contains("names"))

        val unknownKey = discover.call(buildJsonObject { put("action", "list") })
        assertEquals(JsonPrimitive(false), unknownKey["ok"])
        assertTrue(unknownKey.getValue("unknown_keys").jsonArray.any { it.jsonPrimitive.content == "action" })
        assertTrue(unknownKey.getValue("allowed_keys").jsonArray.any { it.jsonPrimitive.content == "names" })

        // 5. Proxy call with unexpected top-level argument gives clear correction hint.
        val badProxy = resolveEffectiveToolInvocation(
            toolCall = UIMessagePart.Tool(
                toolCallId = "bad-proxy",
                toolName = DEFERRED_CALL_TOOL,
                input = """{"name":"orbis_gallery_list","offset":0}""",
            ),
            advertisedTools = partition.advertised,
            fullCatalog = partition.fullCatalog,
            json = Json,
        ) as ResolvedToolInvocation.ProxyError
        assertTrue(badProxy.errorJson.contains("deferred_unexpected_top_level_keys"))
        assertTrue(badProxy.errorJson.contains("offset"))
    }
}
