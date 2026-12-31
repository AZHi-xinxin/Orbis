package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.encounter.EncounterConversationHost
import me.rerere.rikkahub.data.orbis.encounter.createEncounterCompanionTools
import me.rerere.rikkahub.data.orbis.gallery.createGalleryTools
import me.rerere.rikkahub.data.orbis.privateroom.buildPrivateRoomAssistantTools
import me.rerere.rikkahub.data.orbis.schedule.createOrbisScheduleTools
import me.rerere.rikkahub.data.orbis.tabletop.TabletopGameApi
import me.rerere.rikkahub.data.orbis.tabletop.tabletopTools
import me.rerere.rikkahub.data.orbis.tabletop.drawGuessLobbyTool
import me.rerere.rikkahub.data.orbis.tabletop.undercoverLobbyTool
import me.rerere.rikkahub.data.orbis.tabletop.werewolfLobbyTool
import org.junit.Assert.*
import org.junit.Test

/** Instantiate real factories: a newly added read/action must not silently escape its human group. */
class OrbisToolGroupCatalogTest {
    private val owner = Assistant()
    private fun verify(group: String, tools: List<Tool>, exact: Boolean = true) {
        val actual = tools.map { it.name }.toSet()
        assertTrue(actual.isNotEmpty())
        if (exact) assertEquals(orbisToolGroupNames.getValue(group), actual)
        tools.forEach { assertEquals(it.name, group, orbisToolGroupForTool(it.name)) }
        val stopped = applyOrbisToolGroupPolicy(tools, owner.id.toString(), { owner.copy(stoppedToolGroups = setOf(group)) })
        assertEquals(tools.map { it.name }, stopped.map { it.name })
        assertTrue(stopped.none { it.isSelected() || it.isApprovalCurrent() })
    }

    @Test fun galleryReadsAndAllWriteVariantsBelongToSameGroup() {
        val readOnly = createGalleryTools({ error("must not open files") }, false)
        assertEquals(setOf("orbis_gallery_list", "orbis_gallery_read", "orbis_gallery_answers", "orbis_gallery_answer_list"), readOnly.map { it.name }.toSet())
        verify("gallery", readOnly, exact = false)
        verify(
            "gallery",
            createGalleryTools(
                open = { error("must not open files") },
                allowWrites = true,
                previewRenderer = { _, _, _, _ -> error("must not render preview") },
            ),
        )
    }

    @Test fun privateRoomStatusAndEveryDirectRecordOperationAreCovered() {
        verify("private_room", buildPrivateRoomAssistantTools(owner.id.toString(), { true }, { error("must not open vault") }))
    }

    @Test fun scheduleSharedReadsAndWritesAreCoveredWithoutSystemCalendar() {
        verify("schedule", createOrbisScheduleTools { error("must not execute") })
        assertNull(orbisToolGroupForTool("calendar_list"))
        assertNull(orbisToolGroupForTool("calendar_create_event"))
    }

    private class UnusedApi(override val gameKind: String) : TabletopGameApi {
        override val assistantId = "synthetic-owner"
        override val room = "synthetic-room"
        override suspend fun game(path: String, body: JsonObject?, params: Map<String, String>, asAi: Boolean): JsonObject = error("must not contact a room")
        override suspend fun roleImage(name: String): String = error("must not read role images")
        override fun pending(asAi: Boolean) = false
    }

    @Test fun everyActualTabletopGameFactoryIsCoveredIncludingReadsAndReconnect() {
        val actual = listOf("tabletop", "uno", "mahjong", "doudizhu", "heartprison", "drawguess", "undercover", "werewolf")
            .flatMap { tabletopTools(UnusedApi(it), supportsImages = true, active = {}) }
        verify("tabletop", actual, exact = false)
        val outsideGameFactories = orbisToolGroupNames.getValue("tabletop") - actual.map { it.name }.toSet()
        assertEquals(setOf("orbis_game_record", "orbis_game_archive_submit", "orbis_tabletop_submit", "cardtable_lobby", "heartprison_lobby", "drawguess_lobby", "undercover_lobby", "werewolf_lobby"), outsideGameFactories)
        verify("tabletop", listOf(
            drawGuessLobbyTool({ true }, { error("network") }, { error("network") }),
            undercoverLobbyTool({ true }, { error("network") }, { error("network") }, { error("network") }),
            werewolfLobbyTool({ true }, { error("network") }, { error("network") }),
        ), exact = false)
    }

    @Test fun stickersAndKaomojiFactoriesShareTheDocumentedGroup() {
        verify("stickers", listOf(
            createOrbisStickersTool { error("library") },
            createOrbisStickerCompressTool({ null }, { null }, saveToLibrary = { _, _ -> error("library") }),
        ) + createOrbisKaomojiTools { error("library") })
    }

    @Test fun gamesFactoriesIncludeReadOnlyRecordsAndLibraryAsWellAsInstall() {
        verify("games", listOf(
            createOrbisGamesRecordsTool { error("records") },
            createOrbisMiniGameCoPlayTool(
                assistantId = owner.id.toString(),
                readLibrary = { error("library") },
            ),
        ) +
            createOrbisGameLibraryTools(
                address = me.rerere.ai.ui.HostUserAddress(),
                readLibrary = { error("library") },
                install = { error("install") },
                delete = { error("delete") },
            ))
    }

    @Test fun companionFactoriesAreOneExplicitSharedFamilyAndGroupHistoryIsIncluded() {
        verify("companion_spaces", createOrbisCompanionSpaceTools { error("spaces") })
        verify("community", createOrbisGroupReadTools({ _, _ -> error("groups") }, { _, _, _, _ -> error("history") }), exact = false)
    }

    @Test fun encounterCompanionFactoryIsCoveredByEncounterGroup() {
        val host = EncounterConversationHost.createForTest(dispatchWake = { _, _, _, _, _ -> })
        val convId = "33333333-3333-3333-3333-333333333333"
        host.openOrBind("encounter:${owner.id}", owner.id.toString(), "Owner", convId, "原聊天")
        verify("encounter", createEncounterCompanionTools(host, owner.id.toString(), convId))
    }

    @Test fun catalogueHasUnambiguousGroupsAndMixedEntrancesAreNotGuessed() {
        assertEquals(21, orbisToolGroups.size)
        assertEquals(orbisToolGroups.size, orbisToolGroups.map { it.id }.distinct().size)
        assertEquals(orbisToolGroups.map { it.id }.toSet(), orbisToolGroupNames.keys)
        val names = orbisToolGroupNames.values.flatten()
        assertEquals(names.size, names.distinct().size)
        for (launcher in listOf("SECRET_BASE", "SHARED_SPACE", "PHOTO_WALL"))
            assertEquals(listOf("companion_spaces"), orbisToolGroupsForLauncher(launcher).map { it.id })
        for (launcher in listOf("WORKSPACE", "ATTACHMENTS", "LOCAL_CAPABILITIES", "AGENT_WORK", "SETTINGS"))
            assertTrue(orbisToolGroupsForLauncher(launcher).isEmpty())
        orbisToolGroupEmergencyNames.forEach { assertNull(orbisToolGroupForTool(it)) }
    }
}
