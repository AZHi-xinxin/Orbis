package me.rerere.rikkahub.data.ai.mcp

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.AndroidComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.oauth.CustomTabsOAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.testutil.ShellComposeActivityRule
import me.rerere.rikkahub.ui.components.ai.McpElicitationHost
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.loadKoinModules
import org.koin.core.context.startKoin
import org.koin.dsl.module
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

/**
 * Actual production Host/Dialog -> Broker -> Registry -> SDK/HTTP -> synthetic MCP.
 * Run only with IsolatedGenerationLoopRunner and -e mcpTestPort <adb-reversed port>.
 * This deliberately does not boot ChatPage, a model, or a real command service.
 */
@RunWith(AndroidJUnit4::class)
class McpElicitationWireDeviceTest {
    // v2 supplies the matching queued dispatcher and UI context, including scroll actions.
    // The legacy Unconfined rule can create Dialogs on the network publisher's thread.
    @get:Rule val compose = AndroidComposeTestRule(
        activityRule = ShellComposeActivityRule(),
        activityProvider = { it.activity },
    )
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val displayed = mutableStateOf<HostBinding?>(null)
    private lateinit var restoration: StateRestorationTester
    private var originalAccessibilityFlags: Int? = null
    private val port: Int by lazy {
        requireNotNull(InstrumentationRegistry.getArguments().getString("mcpTestPort")) {
            "Start native/synthetic_mcp.py and pass its adb-reversed port as mcpTestPort"
        }.toInt().also { require(it in 1..65535) }
    }

    private data class HostBinding(val broker: McpElicitationBroker, val owner: McpElicitationOwner)

    companion object {
        @Volatile private var sharedStore: SettingsStore? = null
        private val storeScope = AppScope()

        @Synchronized private fun ensureStore(context: Context): SettingsStore {
            sharedStore?.let { return it }
            GlobalContext.getOrNull()?.getOrNull<SettingsStore>()?.let {
                sharedStore = it
                return it
            }
            val store = lazy { SettingsStore(context, storeScope) }
            val definitions = module {
                if (GlobalContext.getOrNull()?.getOrNull<PebbleEngine>() == null) {
                    single<PebbleEngine> { PebbleEngine.Builder().build() }
                }
                single<SettingsStore> { store.value }
            }
            if (GlobalContext.getOrNull() == null) startKoin { modules(definitions) }
            else loadKoinModules(definitions)
            return store.value.also { sharedStore = it }
        }
    }

    @Before fun installProductionHost() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val info = automation.serviceInfo
        originalAccessibilityFlags = info.flags
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = info
        restoration = StateRestorationTester(compose)
        restoration.setContent {
            MaterialTheme {
                displayed.value?.let { binding ->
                    McpElicitationHost(binding.broker, binding.owner.assistantId, binding.owner.conversationId)
                }
            }
        }
    }

    @After fun restoreAccessibilityFlags() {
        originalAccessibilityFlags?.let { flags ->
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            automation.serviceInfo = automation.serviceInfo.apply { this.flags = flags }
        }
    }

    @Test fun acceptTrueWaitsForExplicitHumanChoiceBeforeOriginalToolCompletes() = withFixture("boolean") {
        val call = call("accept-true")
        awaitForm()
        node("boolean_approved_true").assertIsNotSelected()
        node("boolean_approved_false").assertIsNotSelected()
        node("submit").performClick()
        node("error_approved").assertExists()
        assertFalse(call.isCompleted)
        assertEquals(0, state().array("responses").size)
        screenshot("required-boolean")
        clickField("boolean_approved_true")
        screenshot("accept-true-form")
        node("submit").performClick()
        val result = result(call, "accept-true", "accept")
        assertEquals(true, result.jsonObject("content")["approved"]!!.jsonPrimitive.boolean)
        assertFalse(lastToolError)
        assertWireWaitedForHuman("accept-true")
        assertFormCapabilityOnly()
    }

    @Test fun acceptFalseIsARealBooleanAndSyntheticToolCanRefuseIt() = withFixture("boolean") {
        val call = call("accept-false")
        awaitForm()
        clickField("boolean_approved_false")
        node("submit").performClick()
        val result = result(call, "accept-false", "accept")
        assertEquals(false, result.jsonObject("content")["approved"]!!.jsonPrimitive.boolean)
        assertTrue(lastToolError)
        assertWireWaitedForHuman("accept-false")
    }

    @Test fun declineAndCancelHaveDistinctWireActions() {
        listOf("decline", "cancel").forEach { action ->
            withFixture("boolean") {
                val call = call(action)
                awaitForm()
                node(action).performClick()
                val result = result(call, action, action)
                assertFalse(result.containsKey("content"))
                assertTrue(lastToolError)
                assertWireWaitedForHuman(action)
            }
        }
    }

    @Test fun invalidRequiredEnumNumberAndMultiSelectStayVisibleUntilCorrected() = withFixture("fields") {
        val call = call("correct-fields")
        awaitForm()
        node("submit").performClick()
        listOf("name", "count", "scope", "targets", "approved").forEach {
            node("error_$it").assertExists()
        }
        type("name", "x")
        type("count", "invalid-number")
        clickField("option_scope_1")
        clickField("option_targets_0")
        clickField("option_targets_1")
        clickField("boolean_approved_true")
        node("submit").performClick()
        listOf("name", "count", "targets").forEach { node("error_$it").assertExists() }
        node("input_count").performScrollTo().performTouchInput { click(center) }
        screenshot("invalid-input-narrow", requireImeVisible = true)
        type("count", "99")
        node("submit").performClick()
        node("error_count").assertExists()
        assertFalse(call.isCompleted)
        assertEquals(0, state().array("responses").size)
        type("name", "合成输入")
        type("count", "2")
        clickField("option_targets_1")
        node("input_name").performScrollTo().performTouchInput { click(center) }
        screenshot("corrected-form-narrow", requireImeVisible = true)
        tapScreenActionAboveIme("submit")
        val content = result(call, "correct-fields", "accept").jsonObject("content")
        assertEquals("合成输入", content.string("name"))
        assertEquals(2, content["count"]!!.jsonPrimitive.int)
        assertFalse(content["count"]!!.jsonPrimitive.isString)
        assertEquals("write", content.string("scope"))
        assertEquals(JsonArray(listOf(JsonPrimitive("alpha"))), content["targets"])
        assertWireWaitedForHuman("correct-fields")
    }

    @Test fun twoOwnersAndToolSyncSerializeWithoutRoutingFormsToTheVisibleChat() = withFixture("boolean") {
        val first = call("owner-A", ownerA)
        awaitForm()
        val originalPrompt = broker.pending.value.single()
        show(ownerB)
        awaitNoForm()
        val second = call("owner-B", ownerB)
        val listCount = state()["tool_lists"]!!.jsonPrimitive.int
        val sync = appScope.async(Dispatchers.IO) { registry.syncAll() }.also { jobs += it }
        delay(300)
        assertFalse(second.isCompleted)
        assertFalse(sync.isCompleted)
        assertEquals(1, state().array("calls").size)
        assertEquals(listCount, state()["tool_lists"]!!.jsonPrimitive.int)
        assertEquals(originalPrompt.id, broker.pending.value.single().id)
        assertFalse(broker.respond(originalPrompt.id, ownerB.assistantId, ownerB.conversationId,
            ElicitResult.Action.Accept, buildJsonObject { put("approved", true) }))
        show(ownerA)
        awaitForm()
        clickField("boolean_approved_true")
        node("submit").performClick()
        result(first, "owner-A", "accept")
        awaitPending(ownerB)
        awaitNoForm()
        assertEquals(2, state().array("calls").size)
        show(ownerB)
        awaitForm()
        node("boolean_approved_true").assertIsNotSelected()
        clickField("boolean_approved_false")
        node("submit").performClick()
        result(second, "owner-B", "accept")
        withTimeout(8_000) { sync.await() }
        assertEquals(listCount + 1, state()["tool_lists"]!!.jsonPrimitive.int)
        assertEquals(2, state().array("responses").size)
    }

    @Test fun savedStateKeepsSamePendingInputAndNewPromptStartsWithoutOldApproval() = withFixture("restore") {
        val first = call("restore-A")
        awaitForm()
        val firstId = broker.pending.value.single().id
        type("name", "恢复输入")
        type("count", "3")
        clickField("option_scope_1")
        clickField("option_targets_0")
        clickField("boolean_approved_true")
        restoration.emulateSavedInstanceStateRestore()
        awaitForm()
        node("input_name").assertTextContains("恢复输入")
        node("input_count").assertTextContains("3")
        node("option_scope_1").assertIsSelected()
        node("boolean_approved_true").assertIsSelected()
        assertEquals(firstId, broker.pending.value.single().id)
        assertEquals(0, state().array("responses").size)
        assertFalse(first.isCompleted)
        screenshot("restored-pending-form")
        node("cancel").performClick()
        result(first, "restore-A", "cancel")
        val second = call("restore-B")
        awaitForm()
        assertNotEquals(firstId, broker.pending.value.single().id)
        node("input_name").assertTextEquals("")
        node("boolean_approved_true").assertIsNotSelected()
        node("option_scope_1").assertIsNotSelected()
        restoration.emulateSavedInstanceStateRestore()
        awaitForm()
        node("boolean_approved_true").assertIsNotSelected()
        node("submit").performClick()
        node("error_name").assertExists()
        node("error_approved").assertExists()
        assertFalse(second.isCompleted)
        node("cancel").performClick()
        result(second, "restore-B", "cancel")
    }

    @Test fun backgroundActivityKeepsRequestPendingUntilExplicitChoiceAfterReturn() = withFixture("boolean") {
        val call = call("background-return")
        awaitForm()
        val activity = compose.activity
        val taskId = activity.taskId
        val promptId = broker.pending.value.single().id
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val events = CopyOnWriteArrayList<String>()
        val observer = LifecycleEventObserver { _, event -> events += event.name }
        instrumentation.runOnMainSync { activity.lifecycle.addObserver(observer) }
        try {
            try {
                instrumentation.runOnMainSync { assertTrue(activity.moveTaskToBack(true)) }
                awaitActivityState(activity, Lifecycle.State.CREATED)
                delay(500)
                assertFalse(activity.isDestroyed)
                assertFalse(call.isCompleted)
                assertEquals(promptId, broker.pending.value.single().id)
                assertEquals(0, state().array("responses").size)
            } finally {
                foregroundOwnedActivity(activity)
                awaitActivityState(activity, Lifecycle.State.RESUMED)
            }
            assertSame(activity, compose.activity)
            assertEquals(taskId, compose.activity.taskId)
            awaitForm()
            assertEquals(promptId, broker.pending.value.single().id)
            assertFalse(call.isCompleted)
            assertEquals(0, state().array("responses").size)
            node("boolean_approved_true").assertIsNotSelected()
            screenshot("background-return-form")
            clickField("boolean_approved_true")
            node("submit").performClick()
            result(call, "background-return", "accept")
            assertWireWaitedForHuman("background-return")
            assertTrue(events.contains("ON_STOP"))
            assertEquals("ON_RESUME", events.last())
            val directory = File(context.getExternalFilesDir(null), "elicitation-screens").apply { mkdirs() }
            File(directory, "background-lifecycle.json").writeText(buildJsonObject {
                put("events", JsonArray(events.map(::JsonPrimitive)))
                put("taskId", taskId)
                put("sameActivityAfterReturn", true)
                put("promptId", promptId)
                put("backgroundObservationMillis", 500)
                put("responsesWhileStopped", 0)
                put("toolCompletedWhileStopped", false)
            }.toString())
        } finally {
            instrumentation.runOnMainSync { activity.lifecycle.removeObserver(observer) }
        }
    }

    @Test fun parentCancellationRetiresSessionAndLateOldPromptCannotApproveNewCall() = withFixture("boolean") {
        val first = call("parent-cancel", ownerA)
        awaitForm()
        val old = broker.pending.value.single()
        val firstWire = state().array("calls").single().jsonObject
        first.cancelAndJoin()
        awaitNoPending()
        awaitNoForm()
        assertFalse(broker.respond(old.id, old.assistantId, old.conversationId, ElicitResult.Action.Accept,
            buildJsonObject { put("approved", true) }))
        show(ownerB)
        val second = call("after-parent-cancel", ownerB)
        awaitForm()
        val next = broker.pending.value.single()
        assertNotEquals(old.id, next.id)
        assertEquals(ownerB.assistantId, next.assistantId)
        node("boolean_approved_true").assertIsNotSelected()
        clickField("boolean_approved_true")
        node("submit").performClick()
        val result = result(second, "after-parent-cancel", "accept")
        assertNotEquals(firstWire.string("session"), result.string("session"))
        val wire = state()
        assertEquals(2, wire.array("initializations").size)
        assertEquals(2, wire.array("calls").size)
        assertTrue(wire.array("cancellations").any {
            val cancellation = it.jsonObject
            cancellation.string("session") == firstWire.string("session") &&
                cancellation.jsonObject("params")["requestId"] == firstWire["request_id"]
        })
        assertFalse(wire.array("responses").any {
            it.jsonObject.jsonObject("body")["id"] == firstWire["elicitation_id"] &&
                it.jsonObject.jsonObject("body")["result"]?.jsonObject?.get("action") == JsonPrimitive("accept")
        })
        assertEquals("plain", result(call("plain-after-parent", ownerB, plain = true), "plain-after-parent").string("kind"))
    }

    @Test fun serverCancelAndDisconnectClearCardsAndAllowSubsequentCalls() {
        withFixture("boolean") {
            val call = call("server-cancel")
            awaitForm()
            control("server_cancel")
            awaitNoPending()
            awaitNoForm()
            assertFalse("Peer cancellation must clear the form before tools/call completes", call.isCompleted)
            assertEquals(0, state().array("responses").size)
            control("finish_server_cancel")
            assertEquals("server_cancelled", result(call, "server-cancel").string("kind"))
            assertTrue(lastToolError)
            assertEquals("plain", result(call("plain-after-server", plain = true), "plain-after-server").string("kind"))
        }
        withFixture("boolean") {
            val call = call("disconnect")
            awaitForm()
            val old = broker.pending.value.single()
            withTimeout(8_000) { registry.removeClient(config) }
            awaitNoPending()
            awaitNoForm()
            assertFalse(broker.respond(old.id, old.assistantId, old.conversationId, ElicitResult.Action.Accept,
                buildJsonObject { put("approved", true) }))
            call.cancelAndJoin()
            registry.addClient(config)
            assertEquals("plain", result(call("plain-after-disconnect", plain = true), "plain-after-disconnect").string("kind"))
            assertEquals(2, state().array("initializations").size)
        }
    }

    @Test fun formTimeoutSendsCancelAndDoesNotRetryTheOriginalTool() = withFixture("boolean", formTimeoutMillis = 3_000) {
        val call = call("form-timeout")
        awaitForm()
        result(call, "form-timeout", "cancel")
        awaitNoPending()
        awaitNoForm()
        assertEquals(1, state().array("calls").size)
        assertEquals("plain", result(call("plain-after-timeout", plain = true), "plain-after-timeout").string("kind"))
    }

    @Test fun unsupportedUrlAndNestedSchemaReturnExplicitErrorsWithoutAForm() {
        listOf("unsupported_url", "unsupported_schema").forEach { scenario ->
            withFixture(scenario) {
                val result = result(call(scenario), scenario)
                assertEquals("protocol_error", result.string("kind"))
                assertEquals(-32602, result.jsonObject("error")["code"]!!.jsonPrimitive.int)
                assertTrue(lastToolError)
                awaitNoPending()
                awaitNoForm()
                assertEquals(1, state().array("responses").size)
                assertEquals("plain", result(call("plain-after-$scenario", plain = true), "plain-after-$scenario").string("kind"))
            }
        }
    }

    private fun node(suffix: String) = compose.onNodeWithTag("mcp_elicitation_$suffix", useUnmergedTree = true)
    private fun clickField(suffix: String) { node(suffix).performScrollTo().performClick() }
    private fun type(name: String, text: String) { node("input_$name").performScrollTo().performTextReplacement(text) }
    private fun awaitForm() {
        compose.waitUntil(8_000) { compose.onAllNodesWithTag("mcp_elicitation_dialog", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        node("dialog").assertIsDisplayed()
    }
    private fun awaitNoForm() {
        compose.waitUntil(8_000) { compose.onAllNodesWithTag("mcp_elicitation_dialog", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        node("dialog").assertDoesNotExist()
    }
    private suspend fun awaitActivityState(activity: ComponentActivity, state: Lifecycle.State) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        withTimeout(8_000) {
            while (true) {
                var current = Lifecycle.State.INITIALIZED
                instrumentation.runOnMainSync { current = activity.lifecycle.currentState }
                if (current == state) break
                delay(25)
            }
        }
    }

    private fun foregroundOwnedActivity(activity: ComponentActivity) {
        val packageName = context.packageName
        check(packageName == "org.orbis.agent.dev")
        val nonce = checkNotNull(activity.intent.getStringExtra("orbis_synthetic_compose_nonce"))
        check(nonce.matches(Regex("[0-9a-f-]{36}")))
        // Return the existing owned task; no CLEAR_TASK, new ActivityScenario, or real app Activity.
        val command = "am start --user current -n $packageName/androidx.activity.ComponentActivity " +
            "-f 0x30020000 --es orbis_synthetic_compose_nonce $nonce"
        val pipe = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        val reader = Executors.newSingleThreadExecutor()
        try {
            val output = reader.submit<String> {
                ParcelFileDescriptor.AutoCloseInputStream(pipe).bufferedReader().use { it.readText() }
            }.get(8, TimeUnit.SECONDS)
            check(!output.contains("Error:")) { output }
        } finally {
            runCatching { pipe.close() }
            reader.shutdownNow()
        }
    }

    private fun screenBounds(suffix: String): Rect {
        val node = node(suffix).fetchSemanticsNode()
        val origin = node.positionOnScreen
        return Rect(origin.x.roundToInt(), origin.y.roundToInt(),
            (origin.x + node.size.width).roundToInt(), (origin.y + node.size.height).roundToInt())
    }

    private fun visibleImeBounds(): Rect? = InstrumentationRegistry.getInstrumentation().uiAutomation.windows
        .filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        .map { window -> Rect().also(window::getBoundsInScreen) }
        .filter { it.width() > 0 && it.height() > 0 }
        .minByOrNull { it.top }

    private fun assertActionsAboveIme(): Pair<Rect, Map<String, Rect>> {
        val ime = checkNotNull(visibleImeBounds()) { "The real IME window must remain visible for this check" }
        val actions = listOf("submit", "decline", "cancel").associateWith { suffix ->
            node(suffix).assertIsDisplayed()
            val semantic = node(suffix).fetchSemanticsNode()
            val full = screenBounds(suffix)
            // boundsInWindow is clipped; translate using this Dialog node's own window origin.
            val offset = semantic.positionOnScreen - semantic.positionInWindow
            val clipped = semantic.boundsInWindow
            assertTrue("$suffix must be fully visible, not a clipped semantic target",
                abs(full.left - (clipped.left + offset.x)) <= 1f &&
                    abs(full.top - (clipped.top + offset.y)) <= 1f &&
                    abs(full.right - (clipped.right + offset.x)) <= 1f &&
                    abs(full.bottom - (clipped.bottom + offset.y)) <= 1f)
            assertTrue("$suffix $full must fit above visible IME $ime",
                full.width() > 0 && full.height() > 0 && full.left >= 0 && full.top >= 0 &&
                    full.right <= context.resources.displayMetrics.widthPixels && full.bottom <= ime.top)
            full
        }
        return ime to actions
    }

    private fun tapScreenActionAboveIme(suffix: String) {
        val (_, actions) = assertActionsAboveIme()
        val bounds = actions.getValue(suffix)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val downTime = SystemClock.uptimeMillis()
        listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP).forEach { action ->
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                bounds.exactCenterX(), bounds.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try {
                check(automation.injectInputEvent(event, true)) { "Real screen touch was not injected" }
            } finally {
                event.recycle()
            }
        }
    }

    private fun screenshot(name: String, requireImeVisible: Boolean = false) {
        compose.waitForIdle()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.waitForIdle(200, 5_000)
        var previousGeometry = ""
        var stableSince = SystemClock.elapsedRealtime()
        compose.waitUntil(8_000) {
            val ime = visibleImeBounds()
            val geometry = listOf("dialog", "submit", "decline", "cancel")
                .joinToString { screenBounds(it).toShortString() } + " ime=" + ime?.toShortString()
            val now = SystemClock.elapsedRealtime()
            if (geometry != previousGeometry || (requireImeVisible && ime == null)) {
                previousGeometry = geometry
                stableSince = now
                false
            } else now - stableSince >= 300
        }
        val imeEvidence = if (requireImeVisible) assertActionsAboveIme() else null
        val directory = File(context.getExternalFilesDir(null), "elicitation-screens").apply { mkdirs() }
        val bitmap = checkNotNull(automation.takeScreenshot())
        File(directory, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        val config = context.resources.configuration
        File(directory, "$name.json").writeText(buildJsonObject {
            put("screenWidthDp", config.screenWidthDp)
            put("screenHeightDp", config.screenHeightDp)
            put("fontScale", config.fontScale)
            put("density", context.resources.displayMetrics.density)
            put("host", "production McpElicitationHost/Dialog; synthetic ComponentActivity")
            put("stableWindowGeometryMillis", 300)
            put("imeRequiredVisible", requireImeVisible)
            imeEvidence?.let { (ime, actions) ->
                fun Rect.toJson() = JsonArray(listOf(left, top, right, bottom).map(::JsonPrimitive))
                put("imeBoundsOnScreen", ime.toJson())
                put("actionBoundsOnScreen", JsonObject(actions.mapValues { it.value.toJson() }))
                put("allActionsFullyAboveIme", true)
            }
        }.toString())
    }

    private fun withFixture(scenario: String, formTimeoutMillis: Long = 90_000, block: suspend Fixture.() -> Unit) = runBlocking {
        val store = ensureStore(context.applicationContext)
        val original = withTimeout(5_000) { store.settingsFlow.first { !it.init } }
        val fixture = Fixture(scenario, store, formTimeoutMillis)
        try {
            store.update { old -> old.copy(
                assistants = old.assistants + listOf(fixture.assistantA, fixture.assistantB),
                mcpServers = old.mcpServers + fixture.config,
            ) }
            withTimeout(10_000) { fixture.registry.addClient(fixture.config) }
            assertNotNull("Actual registry must finish initialize/tools/list", fixture.registry.getClient(fixture.config.id))
            fixture.show(fixture.ownerA)
            fixture.block()
        } finally {
            compose.runOnIdle { displayed.value = null }
            fixture.jobs.forEach { it.cancel() }
            runCatching { withTimeout(8_000) { fixture.jobs.forEach { it.join() } } }
            runCatching { withTimeout(8_000) { fixture.registry.removeClient(fixture.config) } }
            runCatching {
                val directory = File(context.getExternalFilesDir(null), "elicitation-screens").apply { mkdirs() }
                File(directory, "wire-${fixture.caseId}.json").writeText(fixture.state().toString())
            }
            fixture.appScope.cancel()
            fixture.http.close()
            fixture.network.connectionPool.evictAll()
            fixture.network.dispatcher.executorService.shutdown()
            store.update { original.copy(readRevision = it.readRevision) }
        }
    }

    private inner class Fixture(scenario: String, store: SettingsStore, formTimeoutMillis: Long) {
        val caseId = Uuid.random().toString()
        val appScope = AppScope()
        val jobs = mutableListOf<Job>()
        val broker = McpElicitationBroker(formTimeoutMillis = formTimeoutMillis)
        val config = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(name = "synthetic", displayName = "原生合成 MCP"),
            url = "http://127.0.0.1:$port/$scenario/$caseId/mcp",
        )
        val assistantA = Assistant(name = "合成助手 A", mcpServers = setOf(config.id))
        val assistantB = Assistant(name = "合成助手 B", mcpServers = setOf(config.id))
        val ownerA = owner(assistantA, store)
        val ownerB = owner(assistantB, store)
        val network = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS).writeTimeout(3, TimeUnit.SECONDS).build()
        val http = HttpClient(OkHttp) {
            engine { preconfigured = network }
            install(ContentNegotiation) { json(Json { isLenient = true }) }
            install(SSE)
        }
        private val status = McpStatusStore()
        private val oauth = McpOAuthCoordinator(
            store, appScope, OAuthHttpClient(network), McpOAuthDiscoveryClient(network),
            OAuthLoopbackCallbackServer(), CustomTabsOAuthAuthorizationLauncher, status::update,
        )
        val registry = McpSessionRegistry(store, appScope, http, oauth, status, elicitationBroker = broker)
        var lastToolError = false

        fun show(owner: McpElicitationOwner) { compose.runOnIdle { displayed.value = HostBinding(broker, owner) } }
        fun call(label: String, owner: McpElicitationOwner = ownerA, plain: Boolean = false): Deferred<CallToolResult> =
            appScope.async(Dispatchers.IO) {
                registry.callTool(config.id, "synthetic_check", buildJsonObject {
                    put("label", label); put("plain", plain)
                }, owner)
            }.also { jobs += it }

        suspend fun result(call: Deferred<CallToolResult>, label: String, action: String? = null): JsonObject {
            val tool = withTimeout(10_000) { call.await() }
            lastToolError = tool.isError == true
            val text = tool.content.filterIsInstance<TextContent>().single().text
            val result = Json.parseToJsonElement(text).jsonObject
            assertEquals(label, result.string("label"))
            assertEquals(1, result["calls_for_label"]!!.jsonPrimitive.int)
            if (action != null) {
                assertEquals("human_response", result.string("kind"))
                assertEquals(action, result.string("action"))
            }
            return result
        }

        suspend fun state(): JsonObject = request("/__state/$caseId")
        suspend fun control(action: String) { request("/__control/$caseId", buildJsonObject { put("action", action) }) }
        private suspend fun request(path: String, body: JsonObject? = null): JsonObject = withContext(Dispatchers.IO) {
            val builder = Request.Builder().url("http://127.0.0.1:$port$path")
            if (body != null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
            network.newCall(builder.build()).execute().use { response ->
                check(response.isSuccessful) { "Synthetic fixture HTTP ${response.code}" }
                Json.parseToJsonElement(checkNotNull(response.body).string()).jsonObject
            }
        }

        suspend fun awaitNoPending() { withTimeout(8_000) { broker.pending.first { it.isEmpty() } } }
        suspend fun awaitPending(owner: McpElicitationOwner) {
            withTimeout(8_000) { broker.pending.first { list -> list.singleOrNull()?.assistantId == owner.assistantId } }
        }

        suspend fun assertWireWaitedForHuman(label: String) {
            val call = state().array("calls").single { it.jsonObject.string("label") == label }.jsonObject
            assertTrue(call.jsonObject("response")["at"]!!.jsonPrimitive.double <= call["result_at"]!!.jsonPrimitive.double)
            assertEquals(call["elicitation_id"], call.jsonObject("response").jsonObject("body")["id"])
            assertEquals(call["session"], call.jsonObject("response")["session"])
        }

        suspend fun assertFormCapabilityOnly() {
            val capabilities = state().array("initializations").single().jsonObject.jsonObject("params").jsonObject("capabilities")
            val elicitation = capabilities.jsonObject("elicitation")
            assertEquals(JsonObject(emptyMap()), elicitation["form"])
            assertFalse(elicitation.containsKey("url"))
        }

        private fun owner(assistant: Assistant, store: SettingsStore) = McpElicitationOwner(
            assistant.id.toString(), Uuid.random().toString(),
            stillValid = { store.settingsFlow.value.assistants.any { it.id == assistant.id && config.id in it.mcpServers } },
        )
    }

    private fun JsonObject.array(name: String) = getValue(name).jsonArray
    private fun JsonObject.jsonObject(name: String) = getValue(name).jsonObject
    private fun JsonObject.string(name: String) = getValue(name).jsonPrimitive.content
}
