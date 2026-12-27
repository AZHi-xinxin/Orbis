package me.rerere.rikkahub.data.orbis.integration

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createOrbisSelfConfigurationTool
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.body.BodyDriveRule
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelRule
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelType
import me.rerere.rikkahub.data.orbis.tabletop.TabletopPendingView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class AssistantWindowOverviewTest {

    @Test
    fun windowOverviewIsReadOnlyOwnerScopedOmitsPrivatePromptsAndSummarizesStaleWindows() = runBlocking {
        val owner = Assistant(name = "本助手")
        val other = Assistant(name = "其他助手")
        val ownerId = owner.id.toString()
        val otherId = other.id.toString()
        val mainWin = UUID.randomUUID().toString()
        val oldWin = UUID.randomUUID().toString()
        val settings = Settings(assistants = listOf(owner, other))

        val ownedMainSentinel = OrbisSentinelRule(
            assistantId = ownerId, conversationId = mainWin, type = OrbisSentinelType.RITUAL,
            name = "主窗早安", prompt = "SENTINEL_PRIVATE_PROMPT_DO_NOT_DUMP", dailyAtLocal = "08:00",
            enabled = true, profileGroup = "早睡套组",
        )
        val ownedOldSentinel = OrbisSentinelRule(
            assistantId = ownerId, conversationId = oldWin, type = OrbisSentinelType.AGREEMENT,
            name = "旧窗约定", prompt = "OLD_SENTINEL_PROMPT", thresholdMs = 1_800_000L,
            enabled = true,
        )
        val foreignSentinel = OrbisSentinelRule(
            assistantId = otherId, conversationId = oldWin, type = OrbisSentinelType.RITUAL,
            name = "别家哨兵_FOREIGN", prompt = "FOREIGN_SECRET", dailyAtLocal = "09:00",
            enabled = true,
        )

        val ownedDrive = BodyDriveRule(
            id = UUID.randomUUID().toString(), assistantId = ownerId, conversationId = oldWin,
            dimension = "miss_you", threshold = 75.0, prompt = "PRIVATE_BODY_DRIVE_PROMPT_SECRET",
            enabled = true,
        )
        val foreignDrive = BodyDriveRule(
            id = UUID.randomUUID().toString(), assistantId = otherId, conversationId = oldWin,
            dimension = "foreign_dim", threshold = 50.0, prompt = "FOREIGN_DRIVE_SECRET",
            enabled = true,
        )

        val pendingView = TabletopPendingView(
            pending = JsonArray(listOf(buildJsonObject { put("room", "room-1"); put("game", "gomoku") })),
            unavailable = JsonArray(listOf(buildJsonObject { put("room", "room-2"); put("game", "uno") })),
        )

        val overview = buildAssistantWindowOverviewJson(
            owner = ownerId,
            currentConversationId = mainWin,
            sentinelMasterEnabled = true,
            sentinelRules = listOf(ownedMainSentinel, ownedOldSentinel, foreignSentinel),
            bodyDrives = listOf(ownedDrive, foreignDrive),
            tabletopPending = pendingView,
            windowsById = mapOf(
                mainWin to WindowOverviewMeta(mainWin, "日常主窗", exists = true),
                oldWin to WindowOverviewMeta(oldWin, "上周旧窗", exists = false),
            ),
        )

        val tool = createOrbisSelfConfigurationTool(
            owner = ownerId,
            snapshot = { settings },
            update = { error("window_overview must never write settings") },
            network = { _, _, _ -> error("window_overview must never touch network") },
            windowOverview = { overview },
        )

        val args = buildJsonObject {
            put("action", "inspect")
            put("section", "window_overview")
        }
        assertFalse("window_overview must be read-only without approval", tool.needsApproval(args))
        val raw = tool.execute(args).filterIsInstance<UIMessagePart.Text>().single().text
        val parsed = Json.parseToJsonElement(raw).jsonObject

        assertTrue(parsed["ok"]!!.jsonPrimitive.boolean)
        assertEquals("window_overview", parsed["section"]!!.jsonPrimitive.content)
        assertEquals(ownerId, parsed["assistant_id"]!!.jsonPrimitive.content)
        assertTrue(parsed["sentinel_master_enabled"]!!.jsonPrimitive.boolean)

        val sentinels = parsed["sentinels"]!!.jsonObject
        assertEquals(2, sentinels["total"]!!.jsonPrimitive.int)
        assertEquals(1, sentinels["other_or_unavailable_window_enabled"]!!.jsonPrimitive.int)
        assertEquals(1, sentinels["profile_groups"]!!.jsonObject["早睡套组"]!!.jsonObject["enabled"]!!.jsonPrimitive.int)
        assertEquals(2, sentinels["by_window"]!!.jsonArray.size)

        val drives = parsed["body_drives"]!!.jsonObject
        assertEquals(1, drives["total"]!!.jsonPrimitive.int)
        assertEquals(1, drives["other_or_unavailable_window_enabled"]!!.jsonPrimitive.int)

        val archives = parsed["tabletop_pending_archives"]!!.jsonObject
        assertEquals(1, archives["pending_count"]!!.jsonPrimitive.int)
        assertEquals(1, archives["unavailable_count"]!!.jsonPrimitive.int)

        // Never leak other assistants or long rule/drive prompt bodies.
        assertFalse(raw.contains("别家哨兵_FOREIGN"))
        assertFalse(raw.contains("foreign_dim"))
        assertFalse(raw.contains("SENTINEL_PRIVATE_PROMPT_DO_NOT_DUMP"))
        assertFalse(raw.contains("PRIVATE_BODY_DRIVE_PROMPT_SECRET"))

        // Catalog filters must be rejected on window_overview just like current.
        val badFilter = tool.execute(buildJsonObject {
            put("action", "inspect")
            put("section", "window_overview")
            put("query", "abc")
        }).filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(badFilter.contains("invalid_catalog_filter"))
    }

    @Test
    fun windowOverviewMarksTruncatedTrueWhenDistinctWindowsExceedMaxWindows() {
        val ownerId = UUID.randomUUID().toString()
        val windowIds = List(25) { UUID.randomUUID().toString() }
        val sentinels = windowIds.mapIndexed { idx, winId ->
            OrbisSentinelRule(
                assistantId = ownerId, conversationId = winId, type = OrbisSentinelType.RITUAL,
                name = "窗口哨兵$idx", prompt = "p", dailyAtLocal = "09:00", enabled = true,
            )
        }
        val drives = windowIds.mapIndexed { idx, winId ->
            BodyDriveRule(
                id = UUID.randomUUID().toString(), assistantId = ownerId, conversationId = winId,
                dimension = "energy", threshold = 60.0 + (idx % 10), prompt = "p", enabled = true,
            )
        }
        val overview = buildAssistantWindowOverviewJson(
            owner = ownerId,
            currentConversationId = windowIds.first(),
            sentinelMasterEnabled = true,
            sentinelRules = sentinels,
            bodyDrives = drives,
            tabletopPending = TabletopPendingView(JsonArray(emptyList()), JsonArray(emptyList())),
            windowsById = windowIds.associateWith { WindowOverviewMeta(it, "窗口", exists = true) },
        )
        val sentObj = overview["sentinels"]!!.jsonObject
        assertEquals(25, sentObj["total"]!!.jsonPrimitive.int)
        assertEquals(24, sentObj["by_window"]!!.jsonArray.size)
        assertTrue("25 sentinel windows capped at 24 must report truncated=true", sentObj["truncated"]!!.jsonPrimitive.boolean)

        val driveObj = overview["body_drives"]!!.jsonObject
        assertEquals(25, driveObj["total"]!!.jsonPrimitive.int)
        assertEquals(24, driveObj["by_window"]!!.jsonArray.size)
        assertTrue("25 drive windows capped at 24 must report truncated=true", driveObj["truncated"]!!.jsonPrimitive.boolean)
    }
}
