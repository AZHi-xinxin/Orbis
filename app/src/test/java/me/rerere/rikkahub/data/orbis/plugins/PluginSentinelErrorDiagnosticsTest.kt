package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ToolRejectedBeforeExecutionException
import me.rerere.rikkahub.data.ai.tools.createOrbisSentinelTools
import me.rerere.rikkahub.data.orbis.sentinel.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginSentinelErrorDiagnosticsTest {
    @get:Rule val temp = TemporaryFolder()
    private val owner = "00000000-0000-0000-0000-000000000001"
    private val conversation = "00000000-0000-0000-0000-000000000002"
    private val origin = OrbisSentinelPlugin("plugin-sentinel-diag", "approved-hash-v2", "sentinel")

    private fun newStore(): Pair<OrbisSentinelRuleStore, () -> OrbisSentinelRuleStore> {
        var file: String? = null
        fun open() = OrbisSentinelRuleStore(read = { file }, write = { file = it }, lock = Any())
        val store = open()
        store.setHumanEnabled(false, 1_000L)
        return store to ::open
    }

    @Test
    fun dualStepPluginFirstRulePersistedSecondRejectedReportsPartialCompletionNeverFalseExecutionPerformed() = runTest {
        val (store, reopen) = newStore()
        val tools = createOrbisSentinelTools(store, owner, conversation, now = { 10_000L }, plugin = origin)
        val create = tools.first { it.name == "orbis_sentinel_create" }

        // Step 1: succeeds and persists 1 rule
        val first = Json.parseToJsonElement(
            (create.execute(buildJsonObject {
                put("type", "ritual")
                put("name", "合成第一步")
                put("daily_at_local", "09:00")
                put("prompt", "合成早安提醒")
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(first["saved"]!!.jsonPrimitive.boolean)
        assertEquals(1, reopen().list().size)

        // Step 2: expired once rejected before write
        val pastError = assertThrows(ToolRejectedBeforeExecutionException::class.java) {
            kotlinx.coroutines.runBlocking {
                create.execute(buildJsonObject {
                    put("type", "once")
                    put("due_at_ms", 5_000L)
                    put("prompt", "合成过期第二步")
                })
            }
        }
        val pastCode = pluginError(pastError)
        assertEquals("plugin_host_rejected", pastCode)
        assertTrue(pluginHostCallRejectedBeforeExecution(pastError, pastCode, dispatched = false))
        val pastReason = pluginHostErrorMessage(pastError, pastCode, "not_started")

        val calls = listOf(
            PluginRecordedCallOutcome(1, "sentinel.create", "returned"),
            PluginRecordedCallOutcome(2, "sentinel.create", "not_started"),
        )
        val failures = mapOf(2 to PluginHostBridgeFailure(2, "sentinel.create", pastCode, pastReason, "not_started"))
        val receipt = pluginExecutionReceipt(
            result = buildJsonObject {
                put("ok", false)
                put("error", pastCode)
                put("detail", "Error: $pastCode")
                put("logs", "step1 ok\nstep2 fail\n")
                put("logs_truncated", false)
            },
            runId = "run-dual",
            versionNumber = 2,
            success = false,
            code = pastCode,
            uncaughtHostCallIndex = 2,
            hostFailures = failures,
            callOutcomes = calls,
            localDiagnosticSaved = true,
        )
        assertFalse(receipt["ok"]!!.jsonPrimitive.boolean)
        assertEquals("sentinel.create", receipt["failed_step"]!!.jsonPrimitive.content)
        assertEquals(2, receipt["failed_call_index"]!!.jsonPrimitive.int)
        assertEquals("not_started", receipt["failed_call_outcome"]!!.jsonPrimitive.content)
        assertEquals(1, receipt["prior_calls_completed"]!!.jsonPrimitive.int)
        assertEquals(0, receipt["prior_calls_unknown"]!!.jsonPrimitive.int)
        assertEquals("partial_completed", receipt["run_execution_state"]!!.jsonPrimitive.content)
        assertTrue("Must not report execution_performed=false when step 1 already persisted", receipt["execution_performed"]!!.jsonPrimitive.boolean)
        assertTrue(receipt["message"]!!.jsonPrimitive.content.contains("一次性预约的时间必须在未来"))
        assertTrue(receipt["message"]!!.jsonPrimitive.content.contains("已有 1 步宿主调用完成"))
        assertEquals(1, reopen().list().size)

        // Prior-unknown control: Step 1 unknown + Step 2 not_started must NEVER claim execution_performed=false
        val unknownPriorReceipt = pluginExecutionReceipt(
            result = buildJsonObject { put("ok", false); put("error", pastCode) },
            runId = "run-prior-unknown",
            versionNumber = 2,
            success = false,
            code = pastCode,
            uncaughtHostCallIndex = 2,
            hostFailures = failures,
            callOutcomes = listOf(
                PluginRecordedCallOutcome(1, "mcp.call", "unknown"),
                PluginRecordedCallOutcome(2, "sentinel.create", "not_started"),
            ),
        )
        assertEquals("not_started", unknownPriorReceipt["failed_call_outcome"]!!.jsonPrimitive.content)
        assertEquals(0, unknownPriorReceipt["prior_calls_completed"]!!.jsonPrimitive.int)
        assertEquals(1, unknownPriorReceipt["prior_calls_unknown"]!!.jsonPrimitive.int)
        assertEquals("unknown", unknownPriorReceipt["run_execution_state"]!!.jsonPrimitive.content)
        assertNull(unknownPriorReceipt["execution_performed"])
        assertTrue(unknownPriorReceipt["message"]!!.jsonPrimitive.content.contains("1 步宿主调用结果未知"))
    }

    @Test
    fun postDispatchPermissionFailureIsRecordedUnknownNotPrewriteRejected() = runTest {
        val denied = IllegalStateException("plugin_permission_denied")
        // Pre-dispatch permission denial -> not_started
        assertTrue(pluginHostCallRejectedBeforeExecution(denied, "plugin_permission_denied", dispatched = false))
        // Post-dispatch permission revocation (e.g. PluginMcp.kt after callToolResult / addClient) -> MUST be unknown
        assertFalse(pluginHostCallRejectedBeforeExecution(denied, "plugin_permission_denied", dispatched = true))
        val msg = pluginHostErrorMessage(denied, "plugin_permission_denied", callOutcome = "unknown")
        assertTrue(msg, msg.contains("已派发，结果未知"))

        val receipt = pluginExecutionReceipt(
            result = buildJsonObject { put("ok", false); put("error", "plugin_permission_denied") },
            runId = "run-mcp-post-dispatch",
            versionNumber = 1,
            success = false,
            code = "plugin_permission_denied",
            uncaughtHostCallIndex = 1,
            hostFailures = mapOf(1 to PluginHostBridgeFailure(1, "mcp.call", "plugin_permission_denied", msg, "unknown")),
            callOutcomes = listOf(PluginRecordedCallOutcome(1, "mcp.call", "unknown")),
        )
        assertEquals("mcp.call", receipt["failed_step"]!!.jsonPrimitive.content)
        assertEquals("unknown", receipt["failed_call_outcome"]!!.jsonPrimitive.content)
        assertEquals("unknown", receipt["run_execution_state"]!!.jsonPrimitive.content)
        assertNull("Post-dispatch denial must never emit execution_performed=false", receipt["execution_performed"])
        assertTrue(receipt["message"]!!.jsonPrimitive.content.contains("已派发，结果未知"))
    }

    @Test
    fun errorCodeIsResolvedStrictlyBySourceNeverByScriptExceptionText() = runTest {
        val hostCode = "plugin_host_rejected"
        val hostFailure = PluginHostBridgeFailure(1, "sentinel.create", hostCode, "哨兵参数无效", "not_started")
        val failures = mapOf(1 to hostFailure)

        // 1) Script caught host error and threw a brand-new Error('plugin_host_rejected ...') -> source='script'
        //    Public error MUST be plugin_script_error (NOT plugin_host_rejected), message MUST be script error prose,
        //    and custom marker MUST be stripped from chat receipt.
        val scriptResult = buildJsonObject {
            put("ok", false)
            put("error", "plugin_script_error")
            put("error_source", "script")
            put("detail", "Error: $hostCode SYNTHETIC_SCRIPT_THROW_MARKER")
            put("logs", "SYNTHETIC_CONSOLE_MARKER\n")
            put("logs_truncated", false)
        }
        val (scriptCode, scriptHostIndex) = pluginResolveSandboxFailureCode(scriptResult, checked = true, hostFailures = failures)
        assertEquals("plugin_script_error", scriptCode)
        assertNull(scriptHostIndex)
        val scriptReceipt = pluginExecutionReceipt(
            result = scriptResult,
            runId = "run-same-code",
            versionNumber = 1,
            success = false,
            code = scriptCode,
            uncaughtHostCallIndex = scriptHostIndex,
            hostFailures = failures,
            callOutcomes = listOf(PluginRecordedCallOutcome(1, "sentinel.create", "not_started")),
            localDiagnosticSaved = true,
        )
        assertEquals("plugin_script_error", scriptReceipt["error"]!!.jsonPrimitive.content)
        assertNull("Internal error_source must be stripped", scriptReceipt["error_source"])
        assertNull("Must not falsely blame caught host call #1", scriptReceipt["failed_step"])
        assertNull(scriptReceipt["failed_call_index"])
        assertNull(scriptReceipt["failed_call_outcome"])
        assertEquals(pluginErrorText("plugin_script_error"), scriptReceipt["message"]!!.jsonPrimitive.content)
        assertFalse(scriptReceipt["message"]!!.jsonPrimitive.content.contains("宿主前置校验未通过"))
        val scriptChat = sanitizePluginToolOutputForChat(scriptReceipt)
        assertEquals("plugin_script_error", scriptChat["error"]!!.jsonPrimitive.content)
        assertEquals(pluginErrorText("plugin_script_error"), scriptChat["message"]!!.jsonPrimitive.content)
        assertFalse(scriptChat.toString().contains("SYNTHETIC_SCRIPT_THROW_MARKER"))
        assertFalse(scriptChat.toString().contains("SYNTHETIC_CONSOLE_MARKER"))

        // 2) Untrusted forged source='host' pointing to nonexistent host_call_index must downgrade to plugin_script_error
        val forgedHost = buildJsonObject {
            put("ok", false)
            put("error", "plugin_permission_denied")
            put("error_source", "host")
            put("host_call_index", 99)
        }
        val (forgedCode, forgedIndex) = pluginResolveSandboxFailureCode(forgedHost, checked = true, hostFailures = failures)
        assertEquals("plugin_script_error", forgedCode)
        assertNull(forgedIndex)

        // 3) Authentic source='host' matching main-process hostFailures[1] preserves host code & curated reason
        val realHost = buildJsonObject {
            put("ok", false)
            put("error", "plugin_permission_denied") // even if tampered in worker, hostFailures[1].code wins
            put("error_source", "host")
            put("host_call_index", 1)
        }
        val (realCode, realIndex) = pluginResolveSandboxFailureCode(realHost, checked = true, hostFailures = failures)
        assertEquals(hostCode, realCode)
        assertEquals(1, realIndex)

        // 4) Runner's own known errors preserve their codes and messages; unknown code under runner downgrades
        for (runnerCode in PLUGIN_RUNNER_ERROR_CODES) {
            val runnerResult = buildJsonObject {
                put("ok", false)
                put("error", runnerCode)
                put("error_source", "runner")
            }
            val (resolved, idx) = pluginResolveSandboxFailureCode(runnerResult, checked = true, hostFailures = emptyMap())
            assertEquals(runnerCode, resolved)
            assertNull(idx)
            assertFalse(runnerCode, pluginErrorText(runnerCode).contains("操作未完成（$runnerCode）"))
        }
        val bogusRunner = buildJsonObject {
            put("ok", false)
            put("error", "plugin_permission_denied")
            put("error_source", "runner")
        }
        assertEquals("plugin_script_error" to null, pluginResolveSandboxFailureCode(bogusRunner, checked = true, hostFailures = emptyMap()))
    }

    @Test
    fun inFlightHostCallDuringTimeoutOrWorkerStopReportsUnknownWithZeroCallAndCompletedControls() = runTest {
        // 1) In-flight call exposed before host return when sandbox times out or worker dies -> MUST be unknown, NEVER execution_performed=false
        for (outerCode in listOf("plugin_timeout", "plugin_worker_stopped")) {
            val inFlightReceipt = pluginExecutionReceipt(
                result = buildJsonObject { put("ok", false); put("error", outerCode) },
                runId = "run-inflight-$outerCode",
                versionNumber = 1,
                success = false,
                code = outerCode,
                uncaughtHostCallIndex = null,
                hostFailures = emptyMap(),
                callOutcomes = listOf(PluginRecordedCallOutcome(1, "network.request", "unknown")),
            )
            assertEquals(outerCode, inFlightReceipt["error"]!!.jsonPrimitive.content)
            assertEquals(0, inFlightReceipt["prior_calls_completed"]!!.jsonPrimitive.int)
            assertEquals(1, inFlightReceipt["prior_calls_unknown"]!!.jsonPrimitive.int)
            assertEquals("unknown", inFlightReceipt["run_execution_state"]!!.jsonPrimitive.content)
            assertNull("In-flight $outerCode must NEVER claim execution_performed=false", inFlightReceipt["execution_performed"])
            assertTrue(inFlightReceipt["message"]!!.jsonPrimitive.content.contains("1 步宿主调用结果未知"))
        }

        // 2) True zero-call timeout control -> not_started & execution_performed=false
        val zeroCallReceipt = pluginExecutionReceipt(
            result = buildJsonObject { put("ok", false); put("error", "plugin_timeout") },
            runId = "run-zero-timeout",
            versionNumber = 1,
            success = false,
            code = "plugin_timeout",
            uncaughtHostCallIndex = null,
            hostFailures = emptyMap(),
            callOutcomes = emptyList(),
        )
        assertEquals(0, zeroCallReceipt["prior_calls_completed"]!!.jsonPrimitive.int)
        assertEquals(0, zeroCallReceipt["prior_calls_unknown"]!!.jsonPrimitive.int)
        assertEquals("not_started", zeroCallReceipt["run_execution_state"]!!.jsonPrimitive.content)
        assertFalse(zeroCallReceipt["execution_performed"]!!.jsonPrimitive.boolean)

        // 3) One completed step + subsequent in-flight call timeout -> partial_with_unknown & execution_performed=true
        val partialInFlight = pluginExecutionReceipt(
            result = buildJsonObject { put("ok", false); put("error", "plugin_timeout") },
            runId = "run-partial-inflight",
            versionNumber = 1,
            success = false,
            code = "plugin_timeout",
            uncaughtHostCallIndex = null,
            hostFailures = emptyMap(),
            callOutcomes = listOf(
                PluginRecordedCallOutcome(1, "sentinel.create", "returned"),
                PluginRecordedCallOutcome(2, "network.request", "unknown"),
            ),
        )
        assertEquals(1, partialInFlight["prior_calls_completed"]!!.jsonPrimitive.int)
        assertEquals(1, partialInFlight["prior_calls_unknown"]!!.jsonPrimitive.int)
        assertEquals("partial_with_unknown", partialInFlight["run_execution_state"]!!.jsonPrimitive.content)
        assertTrue(partialInFlight["execution_performed"]!!.jsonPrimitive.boolean)
        assertTrue(partialInFlight["message"]!!.jsonPrimitive.content.contains("已有 1 步宿主调用完成、1 步结果未知"))

        // 4) One completed step only timeout control -> partial_completed & execution_performed=true
        val completedOnly = pluginExecutionReceipt(
            result = buildJsonObject { put("ok", false); put("error", "plugin_timeout") },
            runId = "run-completed-timeout",
            versionNumber = 1,
            success = false,
            code = "plugin_timeout",
            uncaughtHostCallIndex = null,
            hostFailures = emptyMap(),
            callOutcomes = listOf(PluginRecordedCallOutcome(1, "sentinel.create", "returned")),
        )
        assertEquals(1, completedOnly["prior_calls_completed"]!!.jsonPrimitive.int)
        assertEquals(0, completedOnly["prior_calls_unknown"]!!.jsonPrimitive.int)
        assertEquals("partial_completed", completedOnly["run_execution_state"]!!.jsonPrimitive.content)
        assertTrue(completedOnly["execution_performed"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun chatReceiptSanitizerStripsScriptLogsAndRawDetailWhileLocalDiagnosticRetainsThem() = runTest {
        val logMarker = "SYNTHETIC_LOG_MARKER_PRIVATE_42"
        val detailMarker = "SYNTHETIC_DETAIL_MARKER_PRIVATE_99"
        val argMarker = "SYNTHETIC_ARG_MARKER_SECRET_77"
        val (store, _) = newStore()
        val tools = createOrbisSentinelTools(store, owner, conversation, now = { 10_000L }, plugin = origin)
        val invalidError = assertThrows(ToolRejectedBeforeExecutionException::class.java) {
            kotlinx.coroutines.runBlocking {
                tools.first { it.name == "orbis_sentinel_create" }.execute(buildJsonObject {
                    put("type", "ritual")
                    put("prompt", "缺少时间")
                    put("unexpected_field", argMarker)
                })
            }
        }
        val code = pluginError(invalidError)
        val safeReason = pluginHostErrorMessage(invalidError, code, "not_started")
        assertFalse(safeReason, safeReason.contains(argMarker))

        val fullLocal = pluginExecutionReceipt(
            result = buildJsonObject {
                put("ok", false)
                put("error", code)
                put("detail", "Error: $code $detailMarker")
                put("logs", "$logMarker\n")
                put("logs_truncated", false)
                put("host_call_index", 1)
            },
            runId = "run-privacy",
            versionNumber = 1,
            success = false,
            code = code,
            uncaughtHostCallIndex = 1,
            hostFailures = mapOf(1 to PluginHostBridgeFailure(1, "sentinel.create", code, safeReason, "not_started")),
            callOutcomes = listOf(PluginRecordedCallOutcome(1, "sentinel.create", "not_started")),
            localDiagnosticSaved = true,
        )
        assertNull("Internal wire field must be stripped", fullLocal["host_call_index"])

        val chatSafe = sanitizePluginToolOutputForChat(fullLocal)
        val chatJson = chatSafe.toString()
        assertFalse(chatSafe["ok"]!!.jsonPrimitive.boolean)
        assertEquals(code, chatSafe["error"]!!.jsonPrimitive.content)
        assertEquals("sentinel.create", chatSafe["failed_step"]!!.jsonPrimitive.content)
        assertEquals("not_started", chatSafe["failed_call_outcome"]!!.jsonPrimitive.content)
        assertEquals("not_started", chatSafe["run_execution_state"]!!.jsonPrimitive.content)
        assertFalse(chatSafe["execution_performed"]!!.jsonPrimitive.boolean)
        assertTrue(chatSafe["logs_captured"]!!.jsonPrimitive.boolean)
        assertTrue(chatSafe["local_diagnostic_saved"]!!.jsonPrimitive.boolean)
        assertNull(chatSafe["logs"])
        assertNull(chatSafe["detail"])
        assertFalse("Chat receipt must not leak console log text", chatJson.contains(logMarker))
        assertFalse("Chat receipt must not leak raw JS detail", chatJson.contains(detailMarker))
        assertFalse("Chat receipt must not leak caller argument", chatJson.contains(argMarker))

        // Local-only troubleshooting store keeps bounded detail & logs on device and removes them on deleteAll
        val diagFile = File(temp.root, "diag.json")
        val localStore = PluginLocalDiagnostics(diagFile)
        localStore.append(PluginLocalFailureDiagnostic(
            runId = "run-privacy",
            version = 1,
            recordedAt = 10_000L,
            error = code,
            message = safeReason,
            failedStep = "sentinel.create",
            failedCallIndex = 1,
            failedCallOutcome = "not_started",
            runExecutionState = "not_started",
            detail = "Error: $code $detailMarker",
            logs = "$logMarker\n",
            logsTruncated = false,
        ))
        val stored = localStore.readAll().single()
        assertTrue(stored.logs.contains(logMarker))
        assertTrue(stored.detail.contains(detailMarker))
        localStore.deleteAll()
        assertTrue(localStore.readAll().isEmpty())

        // Success receipts remain untouched for existing tool contracts
        val okReceipt = buildJsonObject {
            put("ok", true)
            put("result", buildJsonObject { put("saved", true) })
            put("logs", "ready\n")
            put("logs_truncated", false)
        }
        assertEquals(okReceipt, sanitizePluginToolOutputForChat(okReceipt))
    }

    @Test
    fun unexpectedInternalExceptionsTimeoutAndKnownCodesStayAccurate() = runTest {
        val sensitive = IllegalStateException("SQLiteException: /data/user/0/secret.db bearer=sk-live-secret")
        val code = pluginError(sensitive)
        assertEquals("plugin_execution_failed", code)
        assertFalse(pluginHostCallRejectedBeforeExecution(sensitive, code, dispatched = false))
        val message = pluginHostErrorMessage(sensitive, code, "unknown")
        assertFalse(message, message.contains("SQLiteException"))
        assertFalse(message, message.contains("sk-live-secret"))

        val timeout = runCatching { withTimeout(1) { kotlinx.coroutines.delay(50) } }.exceptionOrNull()
        assertTrue(timeout is TimeoutCancellationException)
        assertEquals("plugin_timeout", pluginError(timeout!!))
        assertFalse(pluginHostCallRejectedBeforeExecution(timeout, "plugin_timeout", dispatched = false))

        for (known in listOf(
            "plugin_permission_denied",
            "plugin_conversation_required",
            "plugin_sentinel_type_unsupported",
            "plugin_host_arguments_invalid",
            "plugin_host_rejected",
        )) {
            val ex = IllegalStateException(known)
            assertEquals(known, pluginError(ex))
            assertTrue(known, pluginHostCallRejectedBeforeExecution(ex, known, dispatched = false))
            assertFalse(known, pluginHostCallRejectedBeforeExecution(ex, known, dispatched = true))
            assertFalse(known, pluginErrorText(known).contains("操作未完成（$known）"))
        }
        assertTrue(pluginErrorText("plugin_async_not_supported").contains("同步"))
    }

    @Test
    fun pluginApiGuideClarifiesSentinelTypeBoundaryAndValidSyncOnceExample() = runTest {
        val sentinelLine = PLUGIN_API_GUIDE.lineSequence().single { it.startsWith("orbis.sentinel.create(") }
        for (supportedType in listOf("once", "ritual", "agreement", "low_battery", "screen_on", "night_usage", "geofence")) {
            assertTrue("Guide must list $supportedType", sentinelLine.contains(supportedType))
        }
        assertTrue(sentinelLine.contains("orbis_sentinel_guide 对应章节"))
        assertTrue(sentinelLine.contains("orbis_sentinel_create 创建 interval"))
        assertTrue(sentinelLine.contains("orbis.jobs.add"))
        val example = PLUGIN_API_GUIDE.lineSequence().single { it.startsWith("return orbis.sentinel.create(") }
        assertTrue(example.contains("type:\"once\""))
        assertTrue(example.contains("due_at_ms:Date.now()+600000"))
        assertTrue(example.contains("enabled:true"))

        // Verify the documented synchronous once payload shape actually creates cleanly via createOrbisSentinelTools
        val (store, reopen) = newStore()
        val nowMs = 1_765_000_000_000L
        val tools = createOrbisSentinelTools(store, owner, conversation, now = { nowMs }, plugin = origin)
        val createTool = tools.single { it.name == "orbis_sentinel_create" }
        val payload = buildJsonObject {
            put("type", "once")
            put("name", "到点提醒")
            put("prompt", "到点后核对事项并提醒")
            put("due_at_ms", nowMs + 600_000L)
            put("enabled", true)
        }
        val text = (createTool.execute(payload).single() as UIMessagePart.Text).text
        val created = Json.parseToJsonElement(text).jsonObject
        assertTrue(text, created["saved"]!!.jsonPrimitive.boolean)
        val saved = reopen().list().single()
        assertEquals(OrbisSentinelType.ONCE, saved.type)
        assertTrue(saved.enabled)
        assertEquals(nowMs + 600_000L, saved.dueAtMs)
        assertEquals("到点后核对事项并提醒", saved.prompt)
    }
}
