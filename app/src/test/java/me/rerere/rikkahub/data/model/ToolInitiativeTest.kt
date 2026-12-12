package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ToolInitiativeTest {
    @Test fun stableValuesRoundTripWithoutDependingOnEnumNamesOrOrdinals() {
        val expected = listOf("low", "normal", "high")
        ToolInitiative.entries.zip(expected).forEach { (level, value) ->
            assertEquals(value, level.storageValue)
            assertEquals("\"$value\"", Json.encodeToString(ToolInitiative.serializer(), level))
            assertEquals(level, Json.decodeFromString(ToolInitiative.serializer(), "\"$value\""))
        }
    }

    @Test fun absentAndFutureValuesFallBackToNormalWithoutEncouragement() {
        listOf(null, "", "future", "HIGH", " high ", "3").forEach {
            val decoded = ToolInitiative.fromStorage(it)
            assertEquals(ToolInitiative.NORMAL, decoded)
            assertNull(decoded.prompt)
        }
        assertEquals(ToolInitiative.NORMAL, Json.decodeFromString(ToolInitiative.serializer(), "\"future-level\""))
    }

    @Test fun onlyExplicitLowAndHighHaveAHumanPreferencePrompt() {
        assertNull(ToolInitiative.NORMAL.prompt)
        assertTrue(ToolInitiative.LOW.prompt!!.contains("确实需要工具时仍然可以使用"))
        assertTrue(ToolInitiative.HIGH.prompt!!.contains("想到与当前事情有关、值得试一试的工具时，可以主动使用"))
        assertTrue(ToolInitiative.HIGH.prompt!!.contains("需要我另行决定的事情，再来问我"))
        assertTrue(ToolInitiative.HIGH.prompt!!.contains("我看重实际探索与如实反馈"))
        assertTrue(ToolInitiative.HIGH.prompt!!.contains("本轮能查证、能完成的事，现在就实际去做"))
    }
}
