package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.st.StRuntimeState
import org.junit.Assert.*
import org.junit.Test

class OrbisStRuntimeToolTest {
    @Test fun failedStatusIncludesOnlyKnownStageAndDoesNotRestart() = runBlocking {
        var starts = 0
        var state = StRuntimeState("failed", "st_start_failed", failureStage = "check_ports")
        val tool = createOrbisStRuntimeTool({ true }, { starts++; StRuntimeState("starting") }, { state }, {})
        val request = buildJsonObject { put("action", "status") }
        val output = tool.execute(request).toString()
        assertTrue(output.contains("failure_stage"))
        assertTrue(output.contains("check_ports"))
        assertTrue(output.contains("启动前检查端口"))
        assertEquals(0, starts)
        state = state.copy(failureStage = "synthetic-secret")
        val unknown = tool.execute(request).toString()
        assertFalse(unknown.contains("failure_stage"))
        assertFalse(unknown.contains("synthetic-secret"))
        state = state.copy(phase = "ready", failureStage = "load_config")
        assertFalse(tool.execute(request).toString().contains("failure_stage"))
        assertEquals(0, starts)
    }

    @Test fun missingTargetWrongOwnerRevocationAndExtraSecretAreRejected() = runBlocking {
        var enabled = true; var starts = 0
        val tool = createOrbisStRuntimeTool({ enabled }, { starts++; StRuntimeState("starting") }, { StRuntimeState() }, {})
        val input = buildJsonObject { put("action", "start"); put("target", "this_phone_orbis"); put("source", "/workspace/ST"); put("python", "/root/st/venv/bin/python"); put("config", "/root/st/config.env") }
        tool.execute(JsonObject(input - "target")); assertEquals(0, starts)
        tool.execute(JsonObject(input + ("api_key" to JsonPrimitive("synthetic-secret")))); assertEquals(0, starts)
        enabled = false; tool.execute(input); assertEquals(0, starts)
        enabled = true; assertTrue(tool.needsApproval(input)); val receipt = tool.execute(input).toString()
        assertEquals(1, starts); assertTrue(receipt.contains("starting")); assertFalse(receipt.contains("synthetic-secret"))
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "stop") }))
    }
}
