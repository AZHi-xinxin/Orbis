package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createStSelfModelAuthorizeTool
import me.rerere.rikkahub.data.ai.tools.toStSelfModelTargetOrNull
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class StSelfModelDirectAuthTest {
    private val validGrant = "stgrant_" + "A".repeat(43)
    private val validGrant2 = "stgrant_" + "B".repeat(43)
    private val secretPassword = "synthetic-mod1-pass-9f8e7d"
    private val secretToken = "synthetic-mcp-bearer-token-123456"

    private fun serverConfig(
        id: Uuid = Uuid.random(),
        name: String = "st_main",
        displayName: String = "ST 主脑",
        url: String = "https://st.example.invalid:18905/mcp",
        tools: List<String>,
        enable: Boolean = true,
    ): McpServerConfig = McpServerConfig.StreamableHTTPServer(
        id = id,
        url = url,
        commonOptions = McpCommonOptions(
            enable = enable,
            name = name,
            displayName = displayName,
            tools = tools.map { McpTool(enable = true, name = it) },
        ),
    )

    private fun structuredResult(obj: JsonObject, isError: Boolean = false): CallToolResult =
        CallToolResult(content = emptyList(), isError = isError, structuredContent = obj)

    private fun textResult(obj: JsonObject, isError: Boolean = false): CallToolResult =
        CallToolResult(content = listOf(TextContent(text = obj.toString())), isError = isError)

    @Test
    fun `detectMode distinguishes full daily disabled and non-ST servers and sanitizes endpoint URLs`() {
        val full = serverConfig(
            url = "https://user:secret@st.example.invalid:18905/mcp?token=$secretToken&tool_profile=full",
            tools = listOf("authorize_self_model", "stbrain_open_direct", "submit_self_model_candidate"),
        )
        val daily = serverConfig(
            url = "http://127.0.0.1:18905/mcp?tool_profile=daily&secret=$secretToken",
            tools = listOf("stbrain_open", "stbrain_manage"),
        )
        val disabled = full.clone(commonOptions = full.commonOptions.copy(enable = false))
        val nonSt = serverConfig(tools = listOf("search_docs", "get_weather"))

        assertEquals(StSelfModelDirectMode.FULL, StSelfModelDirectProtocol.detectMode(full))
        assertEquals(StSelfModelDirectMode.DAILY, StSelfModelDirectProtocol.detectMode(daily))
        assertNull(StSelfModelDirectProtocol.detectMode(disabled))
        assertNull(StSelfModelDirectProtocol.detectMode(nonSt))

        val fullLabel = StSelfModelDirectProtocol.sanitizeEndpointLabel(full)
        assertEquals("st.example.invalid:18905/mcp?tool_profile=full", fullLabel)
        assertFalse(fullLabel.contains(secretToken))
        assertFalse(fullLabel.contains("secret"))

        val dailyLabel = StSelfModelDirectProtocol.sanitizeEndpointLabel(daily)
        assertEquals("127.0.0.1:18905/mcp?tool_profile=daily", dailyLabel)
        assertFalse(dailyLabel.contains(secretToken))
    }

    @Test
    fun `full profile executes authorize_self_model then stbrain_open_direct with secret redaction and zero secret leakage`() = runBlocking {
        val assistantId = Uuid.random()
        val serverId = Uuid.random()
        val calls = mutableListOf<Triple<String, JsonObject, Set<String>>>()
        var clock = 1_750_000_000_000L

        val lease = StSelfModelDirectProtocol.executeAuthorizeAndOpenDirect(
            assistantId = assistantId,
            serverId = serverId,
            serverName = "st_full",
            serverDisplayTitle = "ST 完整档",
            mode = StSelfModelDirectMode.FULL,
            password = secretPassword,
            nowMs = { clock },
        ) { toolName, args, sensitive ->
            calls += Triple(toolName, args, sensitive)
            when (toolName) {
                "authorize_self_model" -> {
                    // Simulate 3s round-trip before Step 2 to prove TTL anchors to request start.
                    clock += 3_000L
                    structuredResult(
                        buildJsonObject {
                            put("decision", "authorized")
                            put("scope", "self_revision")
                            put("grant_ref", validGrant)
                            put("expires_in_seconds", 900)
                            // Simulate hostile/unexpected extra echo that MUST NEVER leak.
                            put("must_not_echo", secretToken + secretPassword)
                        },
                    )
                }
                "stbrain_open_direct" -> {
                    clock += 2_000L
                    structuredResult(
                        buildJsonObject {
                            put("write_context_available", true)
                            put("write_context_ref", "art_direct_open_01")
                            put("context_mode", "human_attested_direct")
                            put("row_version", 7)
                            put("authorized_scopes", buildJsonArray { add(JsonPrimitive("self_revision")) })
                            put("current_status", buildJsonObject {
                                put("state", buildJsonObject { put("stage", "live") })
                            })
                            put("must_not_echo", secretToken + secretPassword + validGrant)
                        },
                    )
                }
                else -> error("unexpected tool $toolName")
            }
        }

        val requestStartedAt = 1_750_000_000_000L
        assertEquals(2, calls.size)
        assertEquals("authorize_self_model", calls[0].first)
        assertEquals(secretPassword, calls[0].second["password"]!!.jsonPrimitive.content)
        assertTrue(secretPassword in calls[0].third)

        assertEquals("stbrain_open_direct", calls[1].first)
        assertEquals(validGrant, calls[1].second["grant_ref"]!!.jsonPrimitive.content)
        assertTrue(secretPassword in calls[1].third && validGrant in calls[1].third)

        assertEquals("art_direct_open_01", lease.writeContextRef)
        assertEquals(7L, lease.rowVersion)
        assertEquals("live", lease.stage)
        assertEquals(900, lease.passwordExpiresInSeconds)
        // Step 2 omits explicit expiry on ST 1.0.10 / l136 where direct wake expires after 300s:
        // fallback must cap at requestStartedAt + (300 - 15)s = 285s, NOT 900s!
        assertEquals(requestStartedAt + 285_000L, lease.expiresAtMs)
        assertEquals(requestStartedAt + 5_000L, lease.issuedAtMs)
        assertFalse(lease.isExpired(requestStartedAt + 284_999L))
        assertTrue(lease.isExpired(requestStartedAt + 285_000L))
        assertTrue(lease.isExpired(requestStartedAt + 301_000L))

        val serializedLease = lease.toString()
        assertFalse(serializedLease.contains(secretPassword))
        assertFalse(serializedLease.contains(secretToken))
        assertFalse(serializedLease.contains(validGrant))
    }

    @Test
    fun `daily profile wraps both authorize_self_model and stbrain_open_direct in stbrain_manage and reads text JSON`() = runBlocking {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val lease = StSelfModelDirectProtocol.executeAuthorizeAndOpenDirect(
            assistantId = Uuid.random(),
            serverId = Uuid.random(),
            serverName = "st_daily",
            serverDisplayTitle = "ST 日常档",
            mode = StSelfModelDirectMode.DAILY,
            password = secretPassword,
        ) { toolName, args, _ ->
            calls += toolName to args
            assertEquals("stbrain_manage", toolName)
            when (args["action"]!!.jsonPrimitive.content) {
                "authorize_self_model" -> textResult(
                    buildJsonObject {
                        put("decision", "authorized")
                        put("scope", "self_revision")
                        put("grant_ref", validGrant)
                        put("expires_in_seconds", 900)
                    },
                )
                "stbrain_open_direct" -> textResult(
                    buildJsonObject {
                        put("write_context_available", true)
                        put("write_context_ref", "art_daily_02")
                        put("context_mode", "human_attested_direct")
                        put("row_version", 3)
                        put("authorized_scopes", buildJsonArray { add(JsonPrimitive("self_revision")) })
                    },
                )
                else -> error("unexpected manage action")
            }
        }

        assertEquals(2, calls.size)
        assertEquals("authorize_self_model", calls[0].second["action"]!!.jsonPrimitive.content)
        assertEquals(secretPassword, calls[0].second["arguments"]!!.jsonObject["password"]!!.jsonPrimitive.content)
        assertEquals("stbrain_open_direct", calls[1].second["action"]!!.jsonPrimitive.content)
        assertEquals(validGrant, calls[1].second["arguments"]!!.jsonObject["grant_ref"]!!.jsonPrimitive.content)
        assertEquals("art_daily_02", lease.writeContextRef)
        assertEquals(3L, lease.rowVersion)
    }

    @Test
    fun `wrong password rate limit replay expired grant and echoed secrets are rejected with safe fixed messages`() {
        val wrong = assertThrows(StSelfModelAuthException::class.java) {
            StSelfModelDirectProtocol.parseAuthorizeReceipt(
                structuredResult(buildJsonObject {
                    put("decision", "reject")
                    put("reason_code", "self_password_invalid")
                    put("debug", secretPassword)
                }),
                forbiddenSecrets = setOf(secretPassword),
            )
        }
        assertEquals("self_password_invalid", wrong.code)
        assertTrue(wrong.userMessage.contains("密码不正确"))
        assertFalse(wrong.userMessage.contains(secretPassword))

        val retryLater = assertThrows(StSelfModelAuthException::class.java) {
            StSelfModelDirectProtocol.parseAuthorizeReceipt(
                structuredResult(buildJsonObject {
                    put("decision", "reject")
                    put("reason_code", "self_password_retry_later")
                }),
            )
        }
        assertEquals("self_password_retry_later", retryLater.code)
        assertTrue(retryLater.userMessage.contains("限流"))

        val replay = assertThrows(StSelfModelAuthException::class.java) {
            StSelfModelDirectProtocol.parseOpenDirectReceipt(
                structuredResult(buildJsonObject {
                    put("write_context_available", false)
                    put("reason_code", "direct_grant_already_used")
                }),
                forbiddenSecrets = setOf(secretPassword, validGrant),
            )
        }
        assertEquals("direct_grant_already_used", replay.code)
        assertTrue(replay.userMessage.contains("已被使用"))
        assertFalse(replay.userMessage.contains(validGrant))

        val malformedGrant = assertThrows(StSelfModelAuthException::class.java) {
            StSelfModelDirectProtocol.parseAuthorizeReceipt(
                structuredResult(buildJsonObject {
                    put("decision", "authorized")
                    put("scope", "self_revision")
                    put("grant_ref", secretPassword)
                }),
                forbiddenSecrets = setOf(secretPassword),
            )
        }
        assertEquals("invalid_grant_ref", malformedGrant.code)
        assertFalse(malformedGrant.userMessage.contains(secretPassword))
    }

    @Test
    fun `tool reuses active lease isolates assistants handles cancel expiry owner change and multi-ST selection`() = runBlocking {
        var clock = 1_750_000_000_000L
        val coordinator = StSelfModelAuthCoordinator(
            epochMillis = { clock },
            promptTimeoutMillis = 250L,
        )
        val assistantA = Uuid.random()
        val assistantB = Uuid.random()
        val server1 = serverConfig(name = "st_primary", displayName = "主星海", tools = listOf("stbrain_manage"))
        val server2 = serverConfig(name = "st_backup", displayName = "备用星海", tools = listOf("authorize_self_model", "stbrain_open_direct"))
        val target1 = server1.toStSelfModelTargetOrNull()!!
        val target2 = server2.toStSelfModelTargetOrNull()!!

        // 1. Multi-ST without server_name asks model to disambiguate without exposing URLs or secrets
        val multiTool = createStSelfModelAuthorizeTool(
            assistantId = assistantA,
            assistantName = { "助手甲" },
            conversationId = "conv-1",
            coordinator = coordinator,
            resolveTargets = { listOf(target1, target2) },
            nowMs = { clock },
        )
        val disambigText = (multiTool.execute(buildJsonObject {}).single() as UIMessagePart.Text).text
        val disambigJson = Json.parseToJsonElement(disambigText).jsonObject
        assertEquals("server_selection_required", disambigJson["status"]!!.jsonPrimitive.content)
        assertEquals(2, disambigJson["available_servers"]!!.jsonArray.size)
        assertFalse(disambigText.contains("http"))

        // 2. Chat-initiated prompt -> wrong assistant/chat cannot complete; right owner authorizes cleanly
        val pendingCall = async {
            multiTool.execute(buildJsonObject {
                put("server_name", "st_primary")
                put("reason", "更新模块一长期约定")
            })
        }
        while (coordinator.pending.value.isEmpty()) delay(10)
        val prompt = coordinator.pending.value.single()
        assertEquals(assistantA, prompt.assistantId)
        assertEquals(server1.id, prompt.serverId)
        assertEquals("助手甲", prompt.assistantName)

        val leaseA1 = StSelfModelDirectLease(
            assistantId = assistantA,
            serverId = server1.id,
            serverName = server1.commonOptions.name,
            serverDisplayTitle = server1.commonOptions.displayTitle,
            modeLabel = StSelfModelDirectMode.DAILY.label,
            writeContextRef = "art_a1_ref",
            rowVersion = 4,
            stage = "live",
            authorizedScopes = listOf("self_revision"),
            passwordExpiresInSeconds = 900,
            directContextExpiresAtIso = null,
            issuedAtMs = clock,
            expiresAtMs = clock + 285_000L,
        )
        // Cross-assistant / cross-chat completion MUST be rejected
        assertFalse(coordinator.completeAuthorized(prompt.id, assistantB, "conv-1", leaseA1.copy(assistantId = assistantB)))
        assertFalse(coordinator.completeAuthorized(prompt.id, assistantA, "conv-other", leaseA1))
        assertTrue(coordinator.completeAuthorized(prompt.id, assistantA, "conv-1", leaseA1))

        val authReceiptText = (pendingCall.await().single() as UIMessagePart.Text).text
        val authReceipt = Json.parseToJsonElement(authReceiptText).jsonObject
        assertEquals("authorized", authReceipt["status"]!!.jsonPrimitive.content)
        assertEquals("false", authReceipt["reused_active_lease"]!!.jsonPrimitive.content)
        assertEquals("art_a1_ref", authReceipt["write_context_ref"]!!.jsonPrimitive.content)
        assertEquals("900", authReceipt["password_expires_in_seconds"]!!.jsonPrimitive.content)
        assertEquals("285", authReceipt["write_context_remaining_seconds"]!!.jsonPrimitive.content)
        assertEquals("true", authReceipt["direct_context_expiry_estimated"]!!.jsonPrimitive.content)
        assertFalse(authReceiptText.contains("grant_ref"))

        // 3. Reuses active lease for Assistant A + server1, while Assistant B and server2 remain isolated!
        val reusedText = (multiTool.execute(buildJsonObject { put("server_name", "st_primary") }).single() as UIMessagePart.Text).text
        val reusedJson = Json.parseToJsonElement(reusedText).jsonObject
        assertEquals("authorized", reusedJson["status"]!!.jsonPrimitive.content)
        assertEquals("true", reusedJson["reused_active_lease"]!!.jsonPrimitive.content)
        assertNull(coordinator.activeLease(assistantB, server1.id))
        assertNull(coordinator.activeLease(assistantA, server2.id))

        // 4. Cancellation cleanly cancels without leaking state
        val cancelCall = async {
            multiTool.execute(buildJsonObject { put("server_name", "st_backup") })
        }
        while (coordinator.pending.value.isEmpty()) delay(10)
        val cancelPrompt = coordinator.pending.value.single()
        assertFalse(coordinator.cancelPrompt(cancelPrompt.id, assistantB, "conv-1"))
        assertTrue(coordinator.cancelPrompt(cancelPrompt.id, assistantA, "conv-1"))
        val cancelJson = Json.parseToJsonElement((cancelCall.await().single() as UIMessagePart.Text).text).jsonObject
        assertEquals("cancelled", cancelJson["status"]!!.jsonPrimitive.content)
        assertEquals("false", cancelJson["write_context_available"]!!.jsonPrimitive.content)

        // 5. After 301s (past the 285s direct wake cap even though password TTL was 900s), lease expires and forces re-prompt!
        clock += 301_000L
        assertNull(coordinator.activeLease(assistantA, server1.id))
        val expiredCall = async {
            multiTool.execute(buildJsonObject { put("server_name", "st_primary") })
        }
        val expiredJson = Json.parseToJsonElement((expiredCall.await().single() as UIMessagePart.Text).text).jsonObject
        assertEquals("expired", expiredJson["status"]!!.jsonPrimitive.content)
        assertTrue(coordinator.pending.value.isEmpty())

        // 6. Owner change rejects stale authorization attempt
        var stillOwned = true
        val ownerChangeTool = createStSelfModelAuthorizeTool(
            assistantId = assistantA,
            assistantName = { "助手甲" },
            conversationId = "conv-owner",
            coordinator = coordinator,
            resolveTargets = { listOf(target1) },
            isConversationStillOwned = { stillOwned },
            nowMs = { clock },
        )
        val ownerCall = async { ownerChangeTool.execute(buildJsonObject {}) }
        while (coordinator.pending.value.isEmpty()) delay(10)
        val ownerPrompt = coordinator.pending.value.single()
        stillOwned = false
        assertFalse(coordinator.completeAuthorized(ownerPrompt.id, assistantA, "conv-owner", leaseA1.copy(issuedAtMs = clock, expiresAtMs = clock + 285_000L)))
        val ownerJson = Json.parseToJsonElement((ownerCall.await().single() as UIMessagePart.Text).text).jsonObject
        assertEquals("owner_changed", ownerJson["status"]!!.jsonPrimitive.content)
        assertNull(coordinator.activeLease(assistantA, server1.id))

        // 7. Pruning unavailable server clears only that server's lease
        coordinator.recordLease(leaseA1.copy(serverId = server1.id, issuedAtMs = clock, expiresAtMs = clock + 285_000L))
        coordinator.recordLease(leaseA1.copy(serverId = server2.id, writeContextRef = "art_a2_ref", issuedAtMs = clock, expiresAtMs = clock + 285_000L))
        coordinator.pruneUnavailableServers(setOf(server2.id))
        assertNull(coordinator.activeLease(assistantA, server1.id))
        assertEquals("art_a2_ref", coordinator.activeLease(assistantA, server2.id)?.writeContextRef)
    }

    @Test
    fun `computeEffectiveExpiryMs honors explicit step 2 expiry with margin and caps at shorter password TTL`() {
        val start = 1_750_000_000_000L
        // No explicit Step 2 expiry -> 300s - 15s = 285s from request start
        assertEquals(
            start + 285_000L,
            StSelfModelDirectProtocol.computeEffectiveExpiryMs(start, 900, null, null),
        )
        // Shorter Step 1 password TTL (120s < 285s) -> capped by 120s
        assertEquals(
            start + 120_000L,
            StSelfModelDirectProtocol.computeEffectiveExpiryMs(start, 120, null, null),
        )
        // Explicit Step 2 expires_in_seconds (600s) -> 600s - 15s = 585s (still <= 900s)
        assertEquals(
            start + 585_000L,
            StSelfModelDirectProtocol.computeEffectiveExpiryMs(start, 900, 600, null),
        )
        // Explicit Step 2 ISO timestamp 240s ahead -> 240s - 15s = 225s
        val iso240 = java.time.Instant.ofEpochMilli(start + 240_000L).toString()
        assertEquals(
            start + 225_000L,
            StSelfModelDirectProtocol.computeEffectiveExpiryMs(start, 900, null, iso240),
        )
        // Very short explicit Step 2 TTL (20s <= 2*margin) -> preserved without going negative
        assertEquals(
            start + 20_000L,
            StSelfModelDirectProtocol.computeEffectiveExpiryMs(start, 900, 20, null),
        )
    }

    @Test
    fun `host hint matches self_password_required direct_grant_required and directed execution_binding_required only`() {
        val directedBindingJson = buildJsonObject {
            put("decision", "reject")
            put("reason_code", "execution_binding_required")
            put("state_changed", false)
            put("next_action", "Direct model calls must first call authorize_self_model and then stbrain_open_direct.")
        }
        val gatewayOnlyBindingJson = buildJsonObject {
            put("decision", "reject")
            put("reason_code", "execution_binding_required")
            put("state_changed", false)
            put("next_action", "Run through the gateway execution session with a valid execution_ref.")
        }
        val rejectText = """{"decision":"reject","reason_code":"self_password_required","state_changed":false}"""

        // Full profile: both submit & activate with directed execution_binding_required (text and structured)
        for (tool in listOf("submit_self_model_candidate", "activate_self_model_candidate")) {
            val fromText = StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                toolName = tool,
                args = buildJsonObject { put("intent", "submit") },
                resultText = directedBindingJson.toString(),
            )
            assertNotNull("Expected hint for $tool text", fromText)
            assertTrue(fromText!!.contains("orbis_st_self_model_authorize"))

            val fromStructured = StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                toolName = tool,
                args = buildJsonObject {},
                resultText = "",
                structuredContent = directedBindingJson,
            )
            assertNotNull("Expected hint for $tool structuredContent", fromStructured)

            // Gateway-only execution_binding_required WITHOUT both tool names MUST NOT trigger!
            assertNull(
                StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                    toolName = tool,
                    args = buildJsonObject {},
                    resultText = gatewayOnlyBindingJson.toString(),
                    structuredContent = gatewayOnlyBindingJson,
                ),
            )
            // Missing stbrain_open_direct MUST NOT trigger
            assertNull(
                StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                    toolName = tool,
                    args = buildJsonObject {},
                    resultText = """{"decision":"reject","reason_code":"execution_binding_required","next_action":"Call authorize_self_model"}""",
                ),
            )
        }

        // Daily profile via stbrain_manage: both submit & activate match
        for (action in listOf("submit_self_model_candidate", "activate_self_model_candidate")) {
            assertNotNull(
                StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                    toolName = "stbrain_manage",
                    args = buildJsonObject { put("action", action) },
                    resultText = directedBindingJson.toString(),
                ),
            )
        }
        assertNotNull(
            StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                toolName = "stbrain_manage",
                args = buildJsonObject { put("action", "activate_self_model_candidate") },
                resultText = """{"decision":"reject","reason_code":"direct_grant_required"}""",
            ),
        )

        // Legacy self_password_required still matches
        assertNotNull(
            StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                toolName = "submit_self_model_candidate",
                args = buildJsonObject {},
                resultText = rejectText,
            ),
        )

        // Unrelated tools / actions / accepted decisions MUST NOT match
        assertNull(
            StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                toolName = "remember_memory",
                args = buildJsonObject {},
                resultText = directedBindingJson.toString(),
            ),
        )
        assertNull(
            StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                toolName = "stbrain_manage",
                args = buildJsonObject { put("action", "remember_memory") },
                resultText = directedBindingJson.toString(),
            ),
        )
        assertNull(
            StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                toolName = "stbrain_manage",
                args = buildJsonObject {},
                resultText = directedBindingJson.toString(),
            ),
        )
        assertNull(
            StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                toolName = "submit_self_model_candidate",
                args = buildJsonObject {},
                resultText = """{"decision":"submitted","candidate_id":"c1"}""",
            ),
        )
    }

    @Test
    fun `evicting stale lease on directed rejection prevents reusing superseded write_context_ref`() = runBlocking {
        val clock = 1_750_000_000_000L
        val coordinator = StSelfModelAuthCoordinator(
            epochMillis = { clock },
            promptTimeoutMillis = 250L,
        )
        val assistantA = Uuid.random()
        val assistantB = Uuid.random()
        val server1 = serverConfig(name = "st_primary", displayName = "主星海", tools = listOf("authorize_self_model", "stbrain_open_direct"))
        val server2 = serverConfig(name = "st_other", displayName = "另星海", tools = listOf("stbrain_manage"))
        val target1 = server1.toStSelfModelTargetOrNull()!!

        val leaseA1 = StSelfModelDirectLease(
            assistantId = assistantA,
            serverId = server1.id,
            serverName = server1.commonOptions.name,
            serverDisplayTitle = server1.commonOptions.displayTitle,
            modeLabel = StSelfModelDirectMode.FULL.label,
            writeContextRef = "art_superseded_ref",
            rowVersion = 2,
            stage = "live",
            authorizedScopes = listOf("self_revision"),
            passwordExpiresInSeconds = 900,
            directContextExpiresAtIso = null,
            issuedAtMs = clock,
            expiresAtMs = clock + 285_000L,
        )
        val leaseA2 = leaseA1.copy(serverId = server2.id, serverName = server2.commonOptions.name, writeContextRef = "art_other_server_ref")
        val leaseB1 = leaseA1.copy(assistantId = assistantB, writeContextRef = "art_other_assistant_ref")
        coordinator.recordLease(leaseA1)
        coordinator.recordLease(leaseA2)
        coordinator.recordLease(leaseB1)

        // Simulate McpManager.callTool seeing directed execution_binding_required rejection on (assistantA, server1)
        val rejectionPayload = buildJsonObject {
            put("decision", "reject")
            put("reason_code", "execution_binding_required")
            put("next_action", "Call authorize_self_model then stbrain_open_direct to open a direct wake.")
        }
        assertTrue(
            StSelfModelDirectProtocol.isSelfModelDirectAuthRejection(
                toolName = "submit_self_model_candidate",
                args = buildJsonObject { put("write_context_ref", "art_superseded_ref") },
                resultText = rejectionPayload.toString(),
                structuredContent = rejectionPayload,
            ),
        )
        coordinator.clearLease(assistantA, server1.id)

        // Only (assistantA, server1) is evicted; other server and other assistant stay untouched!
        assertNull(coordinator.activeLease(assistantA, server1.id))
        assertEquals("art_other_server_ref", coordinator.activeLease(assistantA, server2.id)?.writeContextRef)
        assertEquals("art_other_assistant_ref", coordinator.activeLease(assistantB, server1.id)?.writeContextRef)

        // Calling orbis_st_self_model_authorize now MUST prompt human instead of reusing art_superseded_ref!
        val tool = createStSelfModelAuthorizeTool(
            assistantId = assistantA,
            assistantName = { "助手甲" },
            conversationId = "conv-superseded",
            coordinator = coordinator,
            resolveTargets = { listOf(target1) },
            nowMs = { clock },
        )
        val freshCall = async { tool.execute(buildJsonObject { put("server_name", "st_primary") }) }
        while (coordinator.pending.value.isEmpty()) delay(10)
        val prompt = coordinator.pending.value.single()
        val freshLease = leaseA1.copy(writeContextRef = "art_fresh_ref")
        assertTrue(coordinator.completeAuthorized(prompt.id, assistantA, "conv-superseded", freshLease))
        val receipt = Json.parseToJsonElement((freshCall.await().single() as UIMessagePart.Text).text).jsonObject
        assertEquals("authorized", receipt["status"]!!.jsonPrimitive.content)
        assertEquals("false", receipt["reused_active_lease"]!!.jsonPrimitive.content)
        assertEquals("art_fresh_ref", receipt["write_context_ref"]!!.jsonPrimitive.content)
    }

    @Test
    fun `st gateway session and mixed execution_binding_required never trigger direct password hint`() {
        val mixedGatewayAndDirectJson = buildJsonObject {
            put("decision", "reject")
            put("reason_code", "execution_binding_required")
            put("state_changed", false)
            put(
                "next_action",
                "Through ST gateway provide execution_ref; direct model calls must first call authorize_self_model and then stbrain_open_direct.",
            )
        }
        val pureDirectJson = buildJsonObject {
            put("decision", "reject")
            put("reason_code", "execution_binding_required")
            put("state_changed", false)
            put("next_action", "Direct model calls must first call authorize_self_model and then stbrain_open_direct.")
        }

        // Same-origin ST gateway detection
        val stServer = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(enable = true, name = "st"),
            url = "https://st.example.com:8443/mcp?tool_profile=daily",
        )
        assertTrue(StSelfModelDirectProtocol.isSameOriginStGateway("https://st.example.com:8443/v1", stServer))
        assertFalse(StSelfModelDirectProtocol.isSameOriginStGateway("https://api.openai.com/v1", stServer))
        assertFalse(StSelfModelDirectProtocol.isSameOriginStGateway("https://st.example.com:9443/v1", stServer))

        // 1. Mixed gateway/direct next_action (text or structuredContent) MUST NOT emit direct auth hint,
        //    and MUST emit protective gateway warning referencing 409 st_wake_replaced_by_direct.
        for (tool in listOf("submit_self_model_candidate", "activate_self_model_candidate")) {
            assertNull(
                StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                    toolName = tool,
                    args = buildJsonObject {},
                    resultText = mixedGatewayAndDirectJson.toString(),
                    structuredContent = null,
                    isStGatewaySession = false,
                ),
            )
            assertNull(
                StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                    toolName = tool,
                    args = buildJsonObject {},
                    resultText = "",
                    structuredContent = mixedGatewayAndDirectJson,
                    isStGatewaySession = false,
                ),
            )
            val conflictFromText = StSelfModelDirectProtocol.detectGatewayExecutionBindingConflictHint(
                toolName = tool,
                args = buildJsonObject {},
                resultText = mixedGatewayAndDirectJson.toString(),
                structuredContent = null,
                isStGatewaySession = false,
            )
            assertNotNull(conflictFromText)
            assertTrue(conflictFromText!!.contains("409 st_wake_replaced_by_direct"))

            val conflictFromStructured = StSelfModelDirectProtocol.detectGatewayExecutionBindingConflictHint(
                toolName = tool,
                args = buildJsonObject {},
                resultText = "",
                structuredContent = mixedGatewayAndDirectJson,
                isStGatewaySession = false,
            )
            assertNotNull(conflictFromStructured)
        }

        // 2. Even if ST omits gateway wording in next_action, when isStGatewaySession=true
        //    direct auth hint is suppressed and gateway conflict hint is returned instead.
        assertNull(
            StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                toolName = "submit_self_model_candidate",
                args = buildJsonObject {},
                resultText = pureDirectJson.toString(),
                structuredContent = pureDirectJson,
                isStGatewaySession = true,
            ),
        )
        assertNotNull(
            StSelfModelDirectProtocol.detectGatewayExecutionBindingConflictHint(
                toolName = "submit_self_model_candidate",
                args = buildJsonObject {},
                resultText = pureDirectJson.toString(),
                structuredContent = pureDirectJson,
                isStGatewaySession = true,
            ),
        )

        // 3. When caller passes execution_ref (direct or wrapped in stbrain_manage), never guide to direct auth.
        assertNull(
            StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                toolName = "stbrain_manage",
                args = buildJsonObject {
                    put("action", "submit_self_model_candidate")
                    put("arguments", buildJsonObject { put("execution_ref", "exec_123") })
                },
                resultText = pureDirectJson.toString(),
                isStGatewaySession = false,
            ),
        )
        assertNotNull(
            StSelfModelDirectProtocol.detectGatewayExecutionBindingConflictHint(
                toolName = "stbrain_manage",
                args = buildJsonObject {
                    put("action", "submit_self_model_candidate")
                    put("arguments", buildJsonObject { put("execution_ref", "exec_123") })
                },
                resultText = pureDirectJson.toString(),
                isStGatewaySession = false,
            ),
        )

        // 4. If structuredContent has mixed gateway wording while text only has direct wording,
        //    mixed structuredContent wins fail-closed and blocks direct auth hint.
        assertNull(
            StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
                toolName = "submit_self_model_candidate",
                args = buildJsonObject {},
                resultText = pureDirectJson.toString(),
                structuredContent = mixedGatewayAndDirectJson,
                isStGatewaySession = false,
            ),
        )
    }
}
