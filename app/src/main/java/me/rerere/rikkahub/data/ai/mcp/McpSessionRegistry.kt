package me.rerere.rikkahub.data.ai.mcp

import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.util.StringValues
import io.ktor.http.HttpMethod
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private const val TAG = "McpSessionRegistry"
private const val MAX_RECONNECT_ATTEMPTS = 5
private const val BASE_RECONNECT_DELAY_MS = 1000L
private const val MAX_RECONNECT_DELAY_MS = 30000L

/** 单个 MCP Server 的全部运行时状态。 */
private class McpSession(initialConfig: McpServerConfig) {
    @Volatile
    var config: McpServerConfig = initialConfig

    @Volatile
    var client: Client? = null

    @Volatile
    var connectedConfig: McpServerConfig? = null

    val lifecycleMutex = Mutex()
    // Legacy server requests carry no parent tools/call ID. Keep one owner per connection.
    val callMutex = Mutex()
    var reconnectJob: Job? = null
    var reconnectAttempt: Int = 0
}

private sealed interface ConnectResult {
    data object Success : ConnectResult
    data object Stale : ConnectResult
    data object NeedsAuthorization : ConnectResult
    data object Failed : ConnectResult
}

internal class McpClientUnavailableException(message: String) : IllegalStateException(message)

internal class McpStatusStore {
    private val _status = MutableStateFlow<Map<Uuid, McpStatus>>(emptyMap())
    val status: StateFlow<Map<Uuid, McpStatus>> = _status.asStateFlow()

    fun get(configId: Uuid): Flow<McpStatus> =
        status.map { it[configId] ?: McpStatus.Idle }.distinctUntilChanged()

    fun update(configId: Uuid, status: McpStatus) {
        _status.update { current -> current + (configId to status) }
    }

    fun remove(configId: Uuid) {
        _status.update { current -> current - configId }
    }
}

/**
 * MCP 连接运行时注册表。
 *
 * 每个 serverId 对应一个 [McpSession]。工具调用与目录同步先取 callMutex，
 * 连接、关闭和重连由 lifecycleMutex 保护；外部断连无需等待正在询问人类的调用。
 * Client 只有在 connect 与首次工具同步都成功后才对外可见。
 */
internal class McpSessionRegistry(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val httpClient: HttpClient,
    private val oauthCoordinator: McpOAuthCoordinator,
    private val statusStore: McpStatusStore,
    private val strictHttpClient: HttpClient = httpClient,
    private val checkAccess: (McpServerConfig) -> Unit = {},
    private val scopedHttpClient: (McpServerConfig) -> HttpClient? = { null },
    private val elicitationBroker: McpElicitationBroker = McpElicitationBroker(),
) {
    private val sessions = ConcurrentHashMap<Uuid, McpSession>()

    fun getClient(configId: Uuid): Client? = sessions[configId]?.client

    fun getStatus(configId: Uuid): Flow<McpStatus> = statusStore.get(configId)

    fun reconcile(configs: List<McpServerConfig>) {
        val activeConfigs = configs
            .filter { it.commonOptions.enable && it.commonOptions.name.isNotBlank() && runCatching { checkAccess(it) }.isSuccess }
            .associateBy { it.id }

        (sessions.keys - activeConfigs.keys).forEach { configId ->
            val detached = sessions.remove(configId) ?: return@forEach
            oauthCoordinator.forget(configId)
            statusStore.remove(configId)
            appScope.launch { closeSession(detached) }
        }

        activeConfigs.values.forEach { newConfig ->
            val existing = sessions[newConfig.id]
            if (existing == null) {
                val session = McpSession(newConfig)
                if (sessions.putIfAbsent(newConfig.id, session) == null) {
                    appScope.launch { addClient(newConfig) }
                }
                return@forEach
            }

            val mustReconnect = !hasSameConnectionParameters(existing.config, newConfig)
            existing.config = newConfig
            if (mustReconnect) {
                appScope.launch { addClient(newConfig) }
            }
        }
    }

    suspend fun callTool(
        serverId: Uuid,
        toolName: String,
        args: JsonObject,
        owner: McpElicitationOwner? = null,
        extraSensitiveValues: Set<String> = emptySet(),
    ): CallToolResult {
        val session = sessions[serverId]
            ?: throw McpClientUnavailableException("No MCP session for server $serverId")
        return session.callMutex.withLock {
            if (sessions[serverId] !== session) {
                throw McpClientUnavailableException("MCP session changed while waiting")
            }
            val desired = settingsStore.settingsFlow.value.mcpServers.firstOrNull {
                it.id == serverId && it.commonOptions.enable
            } ?: throw McpClientUnavailableException("MCP server is no longer enabled")
            checkAccess(desired)
            if (owner != null && !owner.stillValid()) {
                throw McpClientUnavailableException("The originating conversation or tool selection changed")
            }
            val freshConfig = oauthCoordinator.ensureFreshToken(desired)
            if (!hasSameConnectionParameters(session.connectedConfig, freshConfig)) {
                session.config = freshConfig
                addClient(freshConfig)
            }

            val sdkClient = session.client
                ?: throw McpClientUnavailableException("MCP client $serverId is not connected")
            val config = session.connectedConfig
                ?: throw McpClientUnavailableException("MCP client $serverId is not connected")
            // Token refresh, connection setup and the owner check may suspend. Validate the
            // live destination after those waits before sending the original tool arguments.
            if (owner != null && !owner.stillValid()) {
                throw McpClientUnavailableException("The originating conversation or tool selection changed")
            }
            val current = settingsStore.settingsFlow.value.mcpServers.firstOrNull {
                it.id == serverId && it.commonOptions.enable && it.commonOptions.name.isNotBlank()
            } ?: throw McpClientUnavailableException("MCP server is no longer enabled")
            checkAccess(current)
            checkAccess(config)
            if (sessions[serverId] !== session || session.client !== sdkClient ||
                !hasSameConnectionParameters(session.connectedConfig, config) ||
                !hasSameConnectionParameters(config, current)
            ) {
                throw McpClientUnavailableException("MCP connection changed while waiting")
            }
            Log.i(TAG, "Calling tool $toolName on $serverId (${config.commonOptions.name})")
            try {
                elicitationBroker.withCall(sdkClient, serverId, config.commonOptions.displayTitle, toolName, owner) {
                    val sensitive = if (extraSensitiveValues.isEmpty()) mcpRpcRedactionValues(config)
                    else mcpRpcRedactionValues(config) + extraSensitiveValues
                    callMcpToolOnce(sensitiveValues = sensitive) {
                        sdkClient.callTool(
                            request = CallToolRequest(
                                params = CallToolRequestParams(name = toolName, arguments = args),
                            ),
                            options = RequestOptions(timeout = 120.seconds),
                        )
                    }
                }
            } catch (e: CancellationException) {
                if (owner != null) retireInterruptedCall(session, sdkClient)
                throw e
            } catch (e: Exception) {
                if (owner != null) retireInterruptedCall(session, sdkClient)
                if (oauthCoordinator.needsAuthorization(config, e)) {
                    statusStore.update(config.id, McpStatus.NeedsAuthorization)
                }
                throw e
            }
        }
    }

    // A cancelled server request can arrive late on GET/legacy SSE. Do not reuse that channel
    // for another chat's tool call; the next queued call establishes a fresh connection.
    private suspend fun retireInterruptedCall(session: McpSession, client: Client) = withContext(NonCancellable) {
        session.lifecycleMutex.withLock {
            if (session.client !== client) return@withLock
            session.client = null
            session.connectedConfig = null
            statusStore.update(session.config.id, McpStatus.Idle)
            closeClient(client, session.config.commonOptions.name)
        }
    }

    suspend fun addClient(configInput: McpServerConfig) {
        // SettingsStore 是配置真源。旧任务排队后可能晚于新配置执行，不能再写回旧快照。
        val desiredConfig = settingsStore.settingsFlow.value.mcpServers.find { it.id == configInput.id }
        if (desiredConfig == null) {
            removeClient(configInput)
            return
        }
        if (!desiredConfig.commonOptions.enable || desiredConfig.commonOptions.name.isBlank() ||
            runCatching { checkAccess(desiredConfig) }.isFailure) {
            removeClient(desiredConfig)
            return
        }

        val session = sessions.computeIfAbsent(desiredConfig.id) { McpSession(desiredConfig) }
        session.config = desiredConfig
        connectSession(
            session = session,
            requestedConfig = desiredConfig,
            cancelPendingReconnect = true,
            forceReconnect = false,
        )
    }

    suspend fun removeClient(config: McpServerConfig) = removeClientId(config.id)

    suspend fun removeClientId(configId: Uuid) {
        val session = sessions.remove(configId)
        oauthCoordinator.forget(configId)
        if (session != null) closeSession(session)
        statusStore.remove(configId)
    }

    suspend fun syncAll() {
        sessions.values.toList().forEach { session -> syncSession(session) }
    }

    private suspend fun connectSession(
        session: McpSession,
        requestedConfig: McpServerConfig,
        cancelPendingReconnect: Boolean,
        forceReconnect: Boolean,
    ): ConnectResult = withContext(Dispatchers.IO) {
        session.lifecycleMutex.withLock {
            if (sessions[requestedConfig.id] !== session || runCatching { checkAccess(requestedConfig) }.isFailure)
                return@withLock ConnectResult.Stale
            if (!hasSameConnectionParameters(session.config, requestedConfig)) {
                return@withLock ConnectResult.Stale
            }

            if (cancelPendingReconnect) {
                session.reconnectJob?.cancel()
                session.reconnectJob = null
                session.reconnectAttempt = 0
            }

            val config = oauthCoordinator.ensureFreshToken(session.config)
            session.config = config
            if (!forceReconnect &&
                session.client != null &&
                hasSameConnectionParameters(session.connectedConfig, config)
            ) {
                return@withLock ConnectResult.Success
            }

            statusStore.update(config.id, McpStatus.Connecting)
            val oldClient = session.client
            session.client = null
            session.connectedConfig = null
            oldClient?.let { closeClient(it, config.commonOptions.name) }

            val sdkClient = createSdkClient(config)
            // POST-only is an explicit compatibility choice, never a reason to replay a
            // business POST or follow a credential-bearing endpoint to another location.
            val transport = createMcpTransport(config,
                scopedHttpClient(config) ?: if (config.commonOptions.strictEndpoint || config.usesPostOnly()) strictHttpClient else httpClient)
            installTransportCallbacks(config, sdkClient, transport)

            try {
                sdkClient.connect(transport)
                checkAccess(config)
                val syncedConfig = syncTools(session, sdkClient, config)
                if (sessions[config.id] !== session ||
                    !hasSameConnectionParameters(config, syncedConfig)
                ) {
                    closeClient(sdkClient, config.commonOptions.name)
                    return@withLock ConnectResult.Stale
                }

                session.config = syncedConfig
                session.connectedConfig = syncedConfig
                session.client = sdkClient
                session.reconnectAttempt = 0
                statusStore.update(config.id, McpStatus.Connected)
                Log.i(TAG, "Connected MCP server ${config.id} (${config.commonOptions.name})")
                ConnectResult.Success
            } catch (e: CancellationException) {
                closeClient(sdkClient, config.commonOptions.name)
                throw e
            } catch (e: Exception) {
                closeClient(sdkClient, config.commonOptions.name)
                Log.e(TAG, "Failed to connect MCP server ${config.id}", e)
                if (oauthCoordinator.needsAuthorization(config, e)) {
                    statusStore.update(config.id, McpStatus.NeedsAuthorization)
                    ConnectResult.NeedsAuthorization
                } else {
                    statusStore.update(config.id, mcpConnectionError(config, e))
                    ConnectResult.Failed
                }
            }
        }
    }

    private suspend fun syncSession(session: McpSession): Unit = session.callMutex.withLock sync@ {
        val config = session.config
        if (sessions[config.id] !== session) return@sync
        if (session.client == null) {
            addClient(config)
            return@sync
        }

        var reconnectConfig: McpServerConfig? = null
        withContext(Dispatchers.IO) {
            session.lifecycleMutex.withLock lifecycle@ {
                if (sessions[config.id] !== session) return@lifecycle
                val sdkClient = session.client ?: return@lifecycle
                val connectedConfig = session.connectedConfig ?: return@lifecycle
                statusStore.update(config.id, McpStatus.Connecting)
                try {
                    val syncedConfig = syncTools(session, sdkClient, session.config)
                    if (sessions[config.id] !== session) return@lifecycle
                    session.config = syncedConfig
                    if (hasSameConnectionParameters(connectedConfig, syncedConfig)) {
                        session.connectedConfig = syncedConfig
                        statusStore.update(config.id, McpStatus.Connected)
                    } else {
                        reconnectConfig = syncedConfig
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (oauthCoordinator.needsAuthorization(config, e)) {
                        statusStore.update(config.id, McpStatus.NeedsAuthorization)
                    } else {
                        statusStore.update(config.id, mcpConnectionError(config, e))
                    }
                }
            }
        }
        if (sessions[config.id] === session) reconnectConfig?.let { addClient(it) }
    }

    private suspend fun syncTools(
        session: McpSession,
        sdkClient: Client,
        connectionConfig: McpServerConfig,
    ): McpServerConfig {
        checkAccess(connectionConfig)
        val serverTools = sdkClient.listTools().tools
        checkAccess(connectionConfig)
        Log.i(TAG, "Synced ${serverTools.size} tools from ${connectionConfig.id}")
        var updatedConfig = connectionConfig
        settingsStore.update { old ->
            old.copy(
                mcpServers = old.mcpServers.map { storedConfig ->
                    if (storedConfig.id != connectionConfig.id) return@map storedConfig
                    val tools = mergeTools(storedConfig.commonOptions.tools, serverTools)
                    storedConfig.clone(commonOptions = storedConfig.commonOptions.copy(tools = tools))
                        .also { updatedConfig = it }
                }
            )
        }
        session.config = updatedConfig
        return updatedConfig
    }

    private fun installTransportCallbacks(
        config: McpServerConfig,
        sdkClient: Client,
        transport: AbstractTransport,
    ) {
        transport.onClose {
            elicitationBroker.disconnect(sdkClient)
            Log.i(TAG, "Transport closed for ${config.id} (${config.commonOptions.name})")
            requestReconnect(config.id, sdkClient)
        }
        transport.onError { error ->
            elicitationBroker.disconnect(sdkClient)
            Log.e(TAG, "Transport error for ${config.id}: ${error.message}")
            if (isSseStreamGiveUpError(error)) {
                // A dead SSE reader is not a connected session. Do not start a new automatic
                // session and repeat the same reconnect storm (or replay tools with unknown outcomes).
                appScope.launch {
                    val session = sessions[config.id] ?: return@launch
                    session.lifecycleMutex.withLock {
                        if (sessions[config.id] !== session || session.client !== sdkClient) return@withLock
                        session.reconnectJob?.cancel()
                        session.reconnectJob = null
                        session.client = null
                        session.connectedConfig = null
                        statusStore.update(config.id, McpStatus.Error("事件流反复断开，已停止自动重连；请检查MCP服务后手动重新连接。已发起工具的结果需核对，不会自动重放。"))
                        closeClient(sdkClient, config.commonOptions.name)
                    }
                }
            } else requestReconnect(config.id, sdkClient)
        }
    }

    /** 合并重复的 onError/onClose 通知，并保证每个 Session 最多只有一个重连任务。 */
    private fun requestReconnect(
        configId: Uuid,
        sourceClient: Client?,
        retryAfterFailure: Boolean = false,
    ) {
        appScope.launch {
            val session = sessions[configId] ?: return@launch
            session.lifecycleMutex.withLock {
                if (sessions[configId] !== session) return@withLock
                if (sourceClient != null && session.client !== sourceClient) return@withLock
                if (!retryAfterFailure && statusStore.status.value[configId] != McpStatus.Connected) {
                    return@withLock
                }
                if (session.reconnectJob?.isActive == true) return@withLock

                val attempt = session.reconnectAttempt + 1
                if (attempt > MAX_RECONNECT_ATTEMPTS) {
                    val failedClient = session.client
                    session.client = null
                    session.connectedConfig = null
                    failedClient?.let { closeClient(it, session.config.commonOptions.name) }
                    statusStore.update(configId, McpStatus.Error("连接断开，已达最大重连次数"))
                    return@withLock
                }

                session.reconnectAttempt = attempt
                statusStore.update(configId, McpStatus.Reconnecting(attempt, MAX_RECONNECT_ATTEMPTS))
                session.reconnectJob = appScope.launch {
                    reconnectAfterDelay(session, calculateBackoffDelay(attempt))
                }
            }
        }
    }

    private suspend fun reconnectAfterDelay(session: McpSession, delayMs: Long) {
        val runningJob = currentCoroutineContext().job
        var retry = false
        try {
            delay(delayMs)
            val latestConfig = settingsStore.settingsFlow.value.mcpServers.find {
                it.id == session.config.id &&
                    it.commonOptions.enable &&
                    it.commonOptions.name.isNotBlank() && runCatching { checkAccess(it) }.isSuccess
            } ?: return
            session.config = latestConfig
            retry = connectSession(
                session = session,
                requestedConfig = latestConfig,
                cancelPendingReconnect = false,
                forceReconnect = true,
            ) == ConnectResult.Failed
        } catch (e: CancellationException) {
            throw e
        } finally {
            withContext(NonCancellable) {
                session.lifecycleMutex.withLock {
                    if (session.reconnectJob === runningJob) session.reconnectJob = null
                }
            }
        }

        if (retry) requestReconnect(session.config.id, sourceClient = null, retryAfterFailure = true)
    }

    private suspend fun closeSession(session: McpSession) = withContext(Dispatchers.IO) {
        session.lifecycleMutex.withLock {
            session.reconnectJob?.cancel()
            session.reconnectJob = null
            session.reconnectAttempt = 0
            val sdkClient = session.client
            session.client = null
            session.connectedConfig = null
            sdkClient?.let { closeClient(it, session.config.commonOptions.name) }
        }
    }

    private suspend fun closeClient(client: Client, serverName: String) {
        elicitationBroker.disconnect(client)
        runCatching { client.close() }
            .onFailure { Log.w(TAG, "Failed to close MCP client $serverName", it) }
    }

    private fun createSdkClient(config: McpServerConfig): Client {
        val client = Client(
            clientInfo = Implementation(name = config.commonOptions.name, version = "1.0"),
            options = ClientOptions(capabilities = ClientCapabilities(
                elicitation = ClientCapabilities.Elicitation(form = JsonObject(emptyMap())),
            )),
        )
        // Keep the raw schema: typed SDK decoding can discard unsupported constraints.
        client.fallbackRequestHandler = { request, extra ->
            if (request.method != "elicitation/create") {
                throw McpException(RPCError.ErrorCode.METHOD_NOT_FOUND, "Unsupported server request")
            }
            val params = request.params as? JsonObject
                ?: throw McpException(RPCError.ErrorCode.INVALID_PARAMS, "Expected elicitation parameters")
            elicitationBroker.elicit(client, extra.requestId.toString(), params)
        }
        return client
    }

    private fun calculateBackoffDelay(attempt: Int): Long {
        val exponentialDelay = BASE_RECONNECT_DELAY_MS * (1L shl (attempt - 1).coerceAtMost(10))
        return exponentialDelay.coerceAtMost(MAX_RECONNECT_DELAY_MS)
    }

    private fun isSseStreamGiveUpError(error: Throwable): Boolean {
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
        return message.contains("Maximum reconnection attempts exceeded", ignoreCase = true)
    }
}

/** 只包含会影响实际连接的字段；工具开关和 Schema 变化不会触发重连。 */
internal data class McpConnectionKey(
    val transportType: String,
    val serverUrl: String,
    val clientName: String,
    val headers: List<Pair<String, String>>,
    val strictEndpoint: Boolean = false,
    val postOnly: Boolean = false,
)

internal fun McpServerConfig.connectionKey(): McpConnectionKey = McpConnectionKey(
    transportType = when (this) {
        is McpServerConfig.SseTransportServer -> "sse"
        is McpServerConfig.StreamableHTTPServer -> "streamable_http"
    },
    serverUrl = serverUrl,
    clientName = commonOptions.name,
    headers = resolvedHeaders(),
    strictEndpoint = commonOptions.strictEndpoint,
    postOnly = usesPostOnly(),
)

internal fun McpServerConfig.usesPostOnly(): Boolean =
    this is McpServerConfig.StreamableHTTPServer && commonOptions.postOnly

private fun hasSameConnectionParameters(
    left: McpServerConfig?,
    right: McpServerConfig?,
): Boolean = left != null && right != null && left.connectionKey() == right.connectionKey()

/** Production and isolated wire tests share the actual SDK transport and header builder. */
internal fun createMcpTransport(config: McpServerConfig, httpClient: HttpClient): AbstractTransport = when (config) {
    is McpServerConfig.SseTransportServer -> SseClientTransport(
        urlString = config.url,
        client = httpClient,
        requestBuilder = { appendMcpHeaders(config) },
    )
    is McpServerConfig.StreamableHTTPServer -> {
        if (config.usesPostOnly()) PostOnlyMcpTransport(
            url = config.url,
            client = httpClient,
            requestBuilder = {
                appendMcpHeaders(config)
                applyMcpLegacyHeaderCompatibility(config.url)
            },
        ) else {
            val reconnectGuard = McpStreamReconnectGuard()
            OrbisStreamableHttpClientTransport(
                url = config.url,
                client = httpClient,
                requestBuilder = {
                    if (method == HttpMethod.Get) reconnectGuard.beforeGet()
                    appendMcpHeaders(config)
                    applyMcpLegacyHeaderCompatibility(config.url)
                },
            )
        }
    }
}

private fun HttpRequestBuilder.appendMcpHeaders(config: McpServerConfig) {
    headers.appendAll(StringValues.build {
        config.resolvedHeaders().forEach { (name, value) -> append(name, value) }
    })
}

internal fun mergeTools(storedTools: List<McpTool>, serverTools: List<Tool>): List<McpTool> {
    val toolsByName = storedTools.associateBy { it.name }
    return serverTools.map { serverTool ->
        toolsByName[serverTool.name]?.copy(
            description = serverTool.description,
            inputSchema = serverTool.inputSchema.toSchema(),
        ) ?: McpTool(
            name = serverTool.name,
            description = serverTool.description,
            enable = true,
            inputSchema = serverTool.inputSchema.toSchema(),
        )
    }
}

internal fun ToolSchema.toSchema(): InputSchema =
    InputSchema.Obj(
        properties = properties ?: JsonObject(emptyMap()),
        required = required,
        defs = defs,
        schema = schema,
    )
