package me.rerere.rikkahub.ui.pages.orbis

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.ai.tools.withStoppedToolGroup
import kotlin.uuid.Uuid

class LauncherHideOperationTest {
    @Test fun hidingOnlyNeverChangesToolSupply() = runBlocking {
        var hidden = false
        val result = persistLauncherHide(false, { error("must not change tools") }, { hidden = true })
        assertEquals(LauncherHideResult.HIDDEN, result)
        assertTrue(hidden)
    }

    @Test fun durableStopMustPrecedeLayoutSave() = runBlocking {
        val operations = mutableListOf<String>()
        val result = persistLauncherHide(true, { operations += "stop"; true }, { operations += "hide" })
        assertEquals(listOf("stop", "hide"), operations)
        assertEquals(LauncherHideResult.HIDDEN, result)
    }

    @Test fun falsePersistenceResultDoesNotHideEntry() = runBlocking {
        var hidden = false
        assertEquals(LauncherHideResult.STOP_NOT_SAVED,
            persistLauncherHide(true, { false }, { hidden = true }))
        assertFalse(hidden)
    }

    @Test fun missingOwnerOrUnavailableSettingsDoesNotHideEntry() = runBlocking {
        var hidden = false
        assertEquals(LauncherHideResult.STOP_NOT_SAVED,
            persistLauncherHide(true, { throw IllegalArgumentException("owner_missing") }, { hidden = true }))
        assertFalse(hidden)
    }

    @Test fun layoutConflictRetainsSuccessfulStopAndReportsBothStates() = runBlocking {
        var stopped = false
        val result = persistLauncherHide(true, { stopped = true; true }, { error("layout conflict") })
        assertTrue(stopped)
        assertEquals(LauncherHideResult.STOP_SAVED_HIDE_NOT_SAVED, result)
        assertTrue(result.message!!.contains("已停止供给"))
        assertTrue(result.message!!.contains("入口隐藏未保存"))
    }

    @Test fun hideOnlyFailureDoesNotClaimToolsWereStopped() = runBlocking {
        val result = persistLauncherHide(false, { error("not called") }, { error("layout conflict") })
        assertEquals(LauncherHideResult.HIDE_NOT_SAVED, result)
        assertFalse(result.message!!.contains("已停止供给"))
    }

    @Test fun cancellationIsNotReportedAsSuccessOrReversed() = runBlocking {
        var stopped = false
        try {
            persistLauncherHide(true, { stopped = true; true }, { throw CancellationException("cancelled") })
            fail("must propagate cancellation")
        } catch (_: CancellationException) { assertTrue(stopped) }
    }
    @Test fun loadingSettingsCannotStopOrHide() = runBlocking {
        val owner = Assistant(id = Uuid.parse("00000000-0000-4000-8000-000000000001"))
        var latest = Settings(init = true, assistants = listOf(owner))
        var hidden = false
        val result = persistLauncherHide(true, {
            latest = latest.withStoppedToolGroup(owner.id.toString(), "community", true); true
        }, { hidden = true })
        assertEquals(LauncherHideResult.STOP_NOT_SAVED, result)
        assertFalse(hidden)
        assertTrue(latest.assistants.single().stoppedToolGroups.isEmpty())
    }

    @Test fun deletedCapturedOwnerDoesNotFallBackToNewGlobalOwner() = runBlocking {
        val captured = Uuid.parse("00000000-0000-4000-8000-000000000001")
        val other = Assistant(id = Uuid.parse("00000000-0000-4000-8000-000000000002"))
        var latest = Settings(assistantId = other.id, assistants = listOf(other))
        var hidden = false
        val result = persistLauncherHide(true, {
            latest = latest.withStoppedToolGroup(captured.toString(), "community", true); true
        }, { hidden = true })
        assertEquals(LauncherHideResult.STOP_NOT_SAVED, result)
        assertFalse(hidden)
        assertEquals(other, latest.assistants.single())
    }

    @Test fun globalSelectionChangedStillStopsOnlyCapturedOwnerUsingLatestPermissions() = runBlocking {
        val owner = Assistant(id = Uuid.parse("00000000-0000-4000-8000-000000000001"), name = "latest edit")
        val other = Assistant(id = Uuid.parse("00000000-0000-4000-8000-000000000002"))
        var latest = Settings(assistantId = other.id, assistants = listOf(owner, other))
        val result = persistLauncherHide(true, {
            latest = latest.withStoppedToolGroup(owner.id.toString(), "community", true); true
        }, {})
        assertEquals(LauncherHideResult.HIDDEN, result)
        assertEquals(owner.copy(stoppedToolGroups = setOf("community")), latest.assistants[0])
        assertEquals(other, latest.assistants[1])
        assertEquals(other.id, latest.assistantId)
    }

}
