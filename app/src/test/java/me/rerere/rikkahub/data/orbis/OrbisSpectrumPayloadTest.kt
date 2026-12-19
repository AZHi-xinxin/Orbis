package me.rerere.rikkahub.data.orbis

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas

class OrbisSpectrumPayloadTest {
    private fun sample(types: List<String>, edges: List<Atlas.Edge> = emptyList()) = Atlas.Snapshot(
        types.mapIndexed { i, type -> Atlas.Star("private-$i", type, "1970-01-01T08:00:0$i.123456+08:00") },
        edges, "1970-01-02T00:00:00Z", false
    )

    @Test fun empty() {
        assertEquals("""{"nodes":[],"links":[]}""", spectrumPayload(sample(emptyList())))
    }

    @Test fun metadataOnly() {
        val atlas = sample(listOf("情感", "学习", "规划", "工具"), listOf(Atlas.Edge(3, 0), Atlas.Edge(1, 2)))
        val expected = """{"nodes":[{"t":123,"k":"emotion"},{"t":1123,"k":"learning"},
            {"t":2123,"k":"planning"},{"t":3123,"k":"tool-card"}],"links":[[0,3],[1,2]]}"""
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(spectrumPayload(atlas)))
    }

    @Test fun legacyTypesAndInvalidEndpointsStayInNativePage() {
        for (type in listOf("其他", "工作")) {
            assertTrue(runCatching { spectrumPayload(sample(listOf(type))) }.isFailure)
        }
        for (edge in listOf(Atlas.Edge(0, 1), Atlas.Edge(0, 0))) {
            assertTrue(runCatching { spectrumPayload(sample(listOf("情感"), listOf(edge))) }.isFailure)
        }
    }
}
