package me.rerere.rikkahub.data.orbis.community

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CommunityRoomAccessTest {
    private fun page(fields: String) = Json.parseToJsonElement("""{"room":$fields}""").jsonObject

    @Test fun fixedRosterUsesServerSpeechDecision() {
        val ready = page("""{"humans":1,"ai_only":false,"fixed_roster":true,"can_speak":true}""")
        assertTrue(ready.hasFixedCommunityRoster())
        assertTrue(ready.communityRoomCanSpeak())
        val waiting = page("""{"humans":1,"fixed_roster":true,"can_speak":false}""")
        assertTrue(waiting.hasFixedCommunityRoster())
        assertFalse(waiting.communityRoomCanSpeak())
    }

    @Test fun denialOverridesBothLegacyPaths() {
        assertFalse(page("""{"humans":3,"can_speak":false}""").communityRoomCanSpeak())
        assertFalse(page("""{"ai_only":true,"can_speak":false}""").communityRoomCanSpeak())
    }

    @Test fun olderRoomsRetainMemberThresholdAndAiOnlyBehavior() {
        assertFalse(page("""{"humans":2}""").communityRoomCanSpeak())
        assertTrue(page("""{"humans":3}""").communityRoomCanSpeak())
        assertTrue(page("""{"humans":0,"ai_only":true}""").communityRoomCanSpeak())
        assertFalse(page("""{"humans":1,"fixed_roster":true}""").communityRoomCanSpeak())
    }

    @Test fun explicitSpeechDecisionDoesNotRequireFixedRosterOrSpecialIdentity() {
        val room = page("""{"humans":1,"ai_only":false,"can_speak":true}""")
        assertFalse(room.hasFixedCommunityRoster())
        assertTrue(room.communityRoomCanSpeak())
    }

    @Test fun invalidSpeechValuesDoNotEnableOrFallThrough() {
        for (bad in listOf("\"true\"", "\"false\"", "1", "0", "null", "[]", "{}")) {
            assertFalse(bad, page("""{"humans":3,"can_speak":$bad}""").communityRoomCanSpeak())
        }
        assertFalse(page("""{"fixed_roster":"true","humans":1}""").hasFixedCommunityRoster())
    }

    @Test fun onlyRoomDetailsControlAccess() {
        val reply = Json.parseToJsonElement(
            """{"can_speak":true,"fixed_roster":true,"items":[{"can_speak":true}],"room":{"humans":1}}"""
        ).jsonObject
        assertFalse(reply.communityRoomCanSpeak())
        assertFalse(reply.hasFixedCommunityRoster())
        assertFalse(JsonObject(emptyMap()).communityRoomCanSpeak())
        assertFalse(Json.parseToJsonElement("""{"room":true}""").jsonObject.communityRoomCanSpeak())
    }
}
