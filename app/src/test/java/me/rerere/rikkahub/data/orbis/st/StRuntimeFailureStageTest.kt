package me.rerere.rikkahub.data.orbis.st

import org.junit.Assert.*
import org.junit.Test

class StRuntimeFailureStageTest {
    @Test fun eachFixedStageHasHumanGuidance() {
        for (stage in listOf("resolve_source", "load_entry", "load_config", "check_ports",
                "build_environment", "spawn_stack", "monitor_stack", "publish_ready")) {
            assertEquals(stage, StRuntimeFailureStage.accept("failed", "st_start_failed", stage))
            assertFalse(StRuntimeFailureStage.hint(stage).isNullOrBlank())
        }
    }

    @Test fun unknownTextAndNonmatchingStatesAreNeverExposed() {
        assertNull(StRuntimeFailureStage.accept("failed", "st_start_failed", "/private/synthetic-secret"))
        assertNull(StRuntimeFailureStage.hint("/private/synthetic-secret"))
        assertNull(StRuntimeFailureStage.accept("ready", "st_start_failed", "load_config"))
        assertNull(StRuntimeFailureStage.accept("failed", "st_startup_timeout", "load_config"))
        assertNull(StRuntimeFailureStage.accept("failed", "st_start_failed", null))
    }
}
