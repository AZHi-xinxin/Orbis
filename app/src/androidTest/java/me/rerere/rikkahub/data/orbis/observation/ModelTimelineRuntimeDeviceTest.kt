package me.rerere.rikkahub.data.orbis.observation

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.ConfiguredModelReceipt
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/** Real Room ownership and consent epoch gates, isolated from the app's accounts and files. */
@RunWith(AndroidJUnit4::class)
class ModelTimelineRuntimeDeviceTest {
    private class Fixture : AutoCloseable {
        val instrumentation = InstrumentationRegistry.getInstrumentation().also {
            check(it is IsolatedGenerationLoopRunner)
            check(it.targetContext.applicationContext.javaClass == Application::class.java)
        }
        val root = Files.createTempDirectory(instrumentation.targetContext.cacheDir.toPath(), "timeline-runtime-test-").toFile()
        val prefix = root.name
        val context = object : Application() {
            init { attachBaseContext(instrumentation.targetContext) }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(root, "no_backup").apply { mkdirs() }
            override fun getDatabasePath(name: String): File = error("Persistent database forbidden")
            override fun getSharedPreferences(name: String, mode: Int) =
                instrumentation.targetContext.getSharedPreferences("$prefix-$name", mode)
        }
        val dormant = AppScope().also { it.cancel() }
        val assistant = Assistant(name = "时间线合成助手")
        val otherAssistant = Assistant(name = "另一合成助手")
        val settings = SettingsStore(context, dormant).also {
            it.settingsFlow.value = Settings(assistants = listOf(assistant, otherAssistant),
                providers = emptyList(), ttsProviders = emptyList(), aiGlobalObservation = true,
                aiModelTimelineAwareness = false)
        }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val runtime = AiObservationRuntime(context, db, settings)
        suspend fun window(owner: String = assistant.id.toString(), consultation: String = ""): Uuid {
            val id = Uuid.random()
            db.conversationDao().insert(ConversationEntity(id.toString(), owner, "合成窗口", "[]", 1,
                1000, "[]", false, consultationBinding = consultation))
            return id
        }
        fun receipt(window: Uuid) = ConfiguredModelReceipt(assistant.id.toString(), window.toString(),
            "synthetic-provider", "synthetic-configured-model", "OpenAI compatible")
        suspend fun turn(window: Uuid): ModelTimelineTurn = checkNotNull(runtime.modelTimelineTurn(
            settings.settingsFlow.value, assistant, window, receipt(window), true))
        fun input(window: Uuid) = listOf(UIMessage.system("synthetic instructions"),
            UIMessage.assistant("synthetic private reply body").copy(configuredModelReceipt = receipt(window)),
            UIMessage.user("synthetic private human body"))
        override fun close() {
            db.close()
            instrumentation.targetContext.deleteSharedPreferences("$prefix-orbis-observation-v1")
            check(root.canonicalFile.parentFile == instrumentation.targetContext.cacheDir.canonicalFile)
            check(root.walkTopDown().none { Files.isSymbolicLink(it.toPath()) })
            root.deleteRecursively()
        }
    }

    private suspend fun query(turn: ModelTimelineTurn): JsonObject = Json.parseToJsonElement(
        (turn.tool().execute(buildJsonObject {}).single() as UIMessagePart.Text).text).jsonObject
    private fun status(value: JsonObject) = value["status"]!!.jsonPrimitive.content
    private fun hasHint(messages: List<UIMessage>) = messages.any { it.toText().contains("[Orbis模型时间线]") }

    @Test fun disabledParentWrongOwnerConsultationAndMissingWindowNeverCreateTurn() = runBlocking {
        Fixture().use { f ->
            val current = f.window()
            val foreign = f.window(f.otherAssistant.id.toString())
            val consultation = f.window(consultation = "{}")
            val on = f.settings.settingsFlow.value
            assertNull(f.runtime.modelTimelineTurn(on.copy(aiGlobalObservation = false), f.assistant,
                current, f.receipt(current), true))
            f.settings.settingsFlow.value = on.copy(aiGlobalObservation = false)
            assertNull(f.runtime.modelTimelineTurn(on, f.assistant, current, f.receipt(current), true))
            f.settings.settingsFlow.value = on
            assertNull(f.runtime.modelTimelineTurn(on, f.assistant, foreign, f.receipt(foreign), true))
            assertNull(f.runtime.modelTimelineTurn(on, f.assistant, consultation, f.receipt(consultation), true))
            assertNull(f.runtime.modelTimelineTurn(on, f.assistant, null, null, true))
            assertNull(f.runtime.modelTimelineTurn(on, Assistant(), current, f.receipt(current), true))
        }
    }

    @Test fun parentOnChildOffAllowsOnlyPreparedToolQueryWithoutAutomaticHint() = runBlocking {
        Fixture().use { f ->
            val current = f.window()
            val turn = f.turn(current)
            assertEquals("not_ready", status(query(turn)))
            val source = f.input(current)
            val prepared = turn.project(turn.prepare(source))
            assertFalse(hasHint(prepared))
            assertEquals(source, prepared)
            turn.observe(prepared)
            val result = query(turn)
            assertEquals("ok", status(result))
            assertEquals(1, result["scope"]!!.jsonObject["assistant_message_count"]!!.jsonPrimitive.int)
            assertEquals("synthetic-configured-model", result["current_request"]!!.jsonObject["model_id"]!!.jsonPrimitive.content)
            assertFalse(result.toString().contains("synthetic private"))
        }
    }

    @Test fun childOnPreparesEachWakeWhileWithdrawalDoesNotReappearInTheSameTurn() = runBlocking {
        Fixture().use { f ->
            val current = f.window()
            f.settings.settingsFlow.value = f.settings.settingsFlow.value.copy(aiModelTimelineAwareness = true)
            val first = f.turn(current)
            val source = f.input(current)
            val prepared = first.project(first.prepare(source))
            assertTrue(hasHint(prepared))
            first.observe(prepared)
            assertEquals("ok", status(query(first)))
            f.settings.settingsFlow.value = f.settings.settingsFlow.value.copy(aiModelTimelineAwareness = false)
            assertEquals(source, first.project(prepared))
            assertEquals("ok", status(query(first)))
            f.settings.settingsFlow.value = f.settings.settingsFlow.value.copy(aiModelTimelineAwareness = true)
            assertEquals(source, first.project(prepared))
            val next = f.turn(current)
            val nextInput = source + UIMessage.assistant("synthetic next answer") + UIMessage.user("synthetic next human")
            val nextPrepared = next.project(next.prepare(nextInput))
            assertTrue(hasHint(nextPrepared))
            assertEquals(1, nextPrepared.sumOf { message ->
                "[Orbis模型时间线]".toRegex(RegexOption.LITERAL).findAll(message.toText()).count()
            })
            assertFalse(hasHint(source))
        }
    }

    @Test fun parentOffOnRevokesOldEpochEvenWithoutAnInterveningOldTurnQuery() = runBlocking {
        Fixture().use { f ->
            val current = f.window()
            val on = f.settings.settingsFlow.value.copy(aiModelTimelineAwareness = true)
            f.settings.settingsFlow.value = on
            val old = f.turn(current)
            val source = f.input(current)
            val prepared = old.project(old.prepare(source))
            old.observe(prepared)
            assertEquals("ok", status(query(old)))
            synchronizeThemeReturnObservationConsent(f.context, false, 1)
            f.settings.settingsFlow.value = on.copy(aiGlobalObservation = false, readRevision = 1)
            synchronizeThemeReturnObservationConsent(f.context, true, 2)
            f.settings.settingsFlow.value = on.copy(readRevision = 2)
            assertEquals(source, old.project(prepared))
            assertEquals("observation_disabled", status(query(old)))
            old.observe(prepared)
            assertEquals("observation_disabled", status(query(old)))
            val fresh = f.turn(current)
            fresh.observe(fresh.project(fresh.prepare(source)))
            assertEquals("ok", status(query(fresh)))
        }
    }

    @Test fun timelineFactoryAndToolDoNotConsumeTheOneShotThemeReturnNotice() = runBlocking {
        Fixture().use { f ->
            val current = f.window()
            val owner = f.assistant.id.toString()
            val on = f.settings.settingsFlow.value
            assertTrue(recordThemeReturnObservation(f.context, owner, current.toString(), f.settings, f.db))
            repeat(2) {
                val turn = f.turn(current)
                turn.observe(turn.project(turn.prepare(f.input(current))))
                assertEquals("ok", status(query(turn)))
            }
            val human = listOf(UIMessage.user("synthetic fresh human turn"))
            val firstReport = f.runtime.begin(on, f.assistant, current, human, "synthetic-configured-model", false)!!
            assertEquals(THEME_RETURN_OBSERVATION,
                Json.parseToJsonElement(firstReport.report).jsonObject["用户界面操作"]!!.jsonPrimitive.content)
            val nextReport = f.runtime.begin(on, f.assistant, current, human, "synthetic-configured-model", false)!!
            assertFalse(nextReport.report.contains(THEME_RETURN_OBSERVATION))
        }
    }
}
