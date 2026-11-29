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
        assertTrue(ToolInitiative.HIGH.prompt!!.contains("不是调用次数"))
        assertTrue(ToolInitiative.HIGH.prompt!!.contains("你认为必须需要另行确认的事情，再来问我就好"))
        assertTrue(ToolInitiative.HIGH.prompt!!.contains("不是每次都成功"))
        assertTrue(ToolInitiative.HIGH.prompt!!.contains("本轮能查证、能完成的事，现在就实际去做"))
    }
}
