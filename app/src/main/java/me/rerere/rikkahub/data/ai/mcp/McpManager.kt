package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import androidx.core.net.toUri
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import me.rerere.rikkahub.data.orbis.plugins.PluginMcpPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.oauth.CustomTabsOAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.network.LoopbackBypassProxySelector
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

/**
 * MCP 子系统的公共入口。
 *
 * 这里仅协调配置、OAuth、连接注册表与 UI 内容转换；单个服务器的连接状态机由
 * [McpSessionRegistry] 管理，OAuth 协议细节由 [McpOAuthCoordinator] 管理。
 */
class McpManager(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val filesManager: FilesManager,
) {
    val elicitationBroker = McpElicitationBroker()
    val stSelfModelAuth = StSelfModelAuthCoordinator()
    private val okHttpClient = OkHttpClient.Builder()
        .proxySelector(LoopbackBypassProxySelector())
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(120, TimeUnit.SECONDS)
        .followSslRedirects(true)
        .followRedirects(true)
        .build()

    private val httpClient = HttpClient(OkHttp) {
        engine {
            preconfigured = okHttpClient
        }
        install(ContentNegotiation) {
            json(Json {
                prettyPrint = true
                isLenient = true
            })
        }
        install(SSE)
    }

    private val pluginPolicy = PluginMcpPolicy(settingsStore)
    private val statusStore = McpStatusStore()
    private val strictHttpClient = HttpClient(OkHttp) {
        followRedirects = false
        engine { preconfigured = buildStrictMcpOkHttpClient(okHttpClient) }
        install(ContentNegotiation) { json(Json { isLenient = true }) }
        install(SSE)
    }
    private val oauthCallbackServer = OAuthLoopbackCallbackServer(
        port = MCP_OAUTH_CALLBACK_PORT,
        callbackPath = MCP_OAUTH_CALLBACK_PATH,
    )
    private val oauthCoordinator = McpOAuthCoordinator(
        settingsStore = settingsStore,
        appScope = appScope,
        oauthClient = OAuthHttpClient(okHttpClient),
        discoveryClient = McpOAuthDiscoveryClient(okHttpClient),
        callbackServer = oauthCallbackServer,
        authorizationLauncher = CustomTabsOAuthAuthorizationLauncher,
        updateStatus = statusStore::update,
        checkAccess = pluginPolicy::checkAccess,
        scopedOAuthClient = pluginPolicy::oauthClient,
        scopedDiscoveryClient = pluginPolicy::discoveryClient,
        checkAuthorizationUrl = pluginPolicy::checkAuthorizationUrl,
    )
    private val sessionRegistry = McpSessionRegistry(
        settingsStore = settingsStore,
        appScope = appScope,
        httpClient = httpClient,
        oauthCoordinator = oauthCoordinator,
        statusStore = statusStore,
        strictHttpClient = strictHttpClient,
        checkAccess = pluginPolicy::checkAccess,
        scopedHttpClient = pluginPolicy::httpClient,
        elicitationBroker = elicitationBroker,
    )

    init {
        appScope.launch(Dispatchers.IO) {
            settingsStore.settingsFlow
                .map { settings -> settings.mcpServers }
                .distinctUntilChanged()
                .collect { configs ->
                    configs.filter { pluginPolicy.owns(it) && (!it.commonOptions.enable || !pluginPolicy.allowed(it)) }
                        .forEach { oauthCoordinator.forget(it.id); pluginPolicy.cancel(it.id) }
                    stSelfModelAuth.pruneUnavailableServers(
                        configs.filter { it.commonOptions.enable && !pluginPolicy.owns(it) }.mapTo(hashSetOf()) { it.id },
                    )
                    sessionRegistry.reconcile(configs)
                }
        }
        appScope.launch(Dispatchers.IO) {
            settingsStore.settingsFlow.map { state ->
                state.mcpServers.any { it.commonOptions.enable && pluginPolicy.owns(it) }
            }.distinctUntilChanged().collectLatest { hasPluginConnection ->
                if (!hasPluginConnection) return@collectLatest
                while (isActive) {
                    oauthCoordinator.recheckAuthorizationAccess()
                    pluginPolicy.revoked().forEach { config ->
                        oauthCoordinator.forget(config.id)
                        pluginPolicy.cancel(config.id)
                        sessionRegistry.removeClient(config)
                        if (config.commonOptions.enable) settingsStore.update { current ->
                            current.copy(mcpServers = current.mcpServers.map {
                                if (it.id == config.id && !pluginPolicy.allowed(it))
                                    it.clone(commonOptions = it.commonOptions.copy(enable = false)) else it
                            })
                        }
                    }
                    delay(250)
                }
            }
        }
    }

    internal suspend fun cancelPluginConnection(id: Uuid) {
        oauthCoordinator.forget(id)
        pluginPolicy.cancel(id)
        sessionRegistry.removeClientId(id)
    }

    val syncingStatus: StateFlow<Map<Uuid, McpStatus>>
        get() = statusStore.status

    fun getClient(config: McpServerConfig): Client? = sessionRegistry.getClient(config.id)

    fun getStatus(config: McpServerConfig): Flow<McpStatus> = sessionRegistry.getStatus(config.id)

    fun getAllAvailableTools(): List<Triple<Uuid, String, McpTool>> {
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getCurrentAssistant()
        return settings.mcpServers
            .filter { it.commonOptions.enable && it.id in assistant.mcpServers && !pluginPolicy.owns(it) }
            .flatMap { server ->
                server.commonOptions.tools
                    .filter { tool -> tool.enable }
                    .map { tool -> Triple(server.id, server.commonOptions.name, tool) }
            }
    }

    suspend fun callTool(
        serverId: Uuid,
        toolName: String,
        args: JsonObject,
        owner: McpElicitationOwner? = null,
    ): List<UIMessagePart> {
        val settings = settingsStore.settingsFlow.value
        val mcpServer = settings.mcpServers.firstOrNull { it.id == serverId }
        check(mcpServer?.let { pluginPolicy.owns(it) } != true) { "plugin_human_action_required" }
        val result = try {
            sessionRegistry.callTool(serverId, toolName, args, owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpClientUnavailableException) {
            return listOf(UIMessagePart.Text("Failed to execute MCP tool: ${e.message ?: e.javaClass.name}"))
        }
        val imageRequest = StMemoryImageProtocol.readArguments(toolName, args)
        val ownerAssistantId = owner?.assistantId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?: settings.getCurrentAssistant().id
        val isStGatewaySession = resolveIsStGatewaySession(settings, ownerAssistantId, mcpServer)
        var stHintEmitted = false
        val parts = result.content.flatMap { content ->
            when (content) {
                is TextContent -> {
                    val decoded = try {
                        imageRequest?.let { StMemoryImageProtocol.decodeRead(content.text, it) }
                    } catch (e: IllegalArgumentException) {
                        return@flatMap listOf(UIMessagePart.Text(e.message ?: "ST 图片校验失败。"))
                    }
                    if (decoded == null) {
                        val hintAction = if (!stHintEmitted) {
                            detectStSelfModelHint(
                                toolName = toolName,
                                args = args,
                                resultText = content.text,
                                structuredContent = result.structuredContent,
                                isStGatewaySession = isStGatewaySession,
                            )
                        } else null
                        if (hintAction != null) {
                            stHintEmitted = true
                            if (hintAction.second) {
                                stSelfModelAuth.clearLease(ownerAssistantId, serverId)
                            }
                            listOf(UIMessagePart.Text(content.text), UIMessagePart.Text(hintAction.first))
                        } else {
                            listOf(UIMessagePart.Text(content.text))
                        }
                    } else {
                        val image = saveImageBytes(decoded.bytes, decoded.mimeType)
                        listOf(UIMessagePart.Text(decoded.metadata.toString()), image)
                    }
                }
                is ImageContent -> listOf(convertImageContentToFilePart(content))
                else -> listOf(UIMessagePart.Text(JsonInstant.encodeToString(content)))
            }
        }
        if (!stHintEmitted && result.structuredContent != null) {
            val hintAction = detectStSelfModelHint(
                toolName = toolName,
                args = args,
                resultText = "",
                structuredContent = result.structuredContent,
                isStGatewaySession = isStGatewaySession,
            )
            if (hintAction != null) {
                if (hintAction.second) {
                    stSelfModelAuth.clearLease(ownerAssistantId, serverId)
                }
                return parts + UIMessagePart.Text(hintAction.first)
            }
        }
        return parts
    }

    private fun resolveIsStGatewaySession(
        settings: me.rerere.rikkahub.data.datastore.Settings,
        ownerAssistantId: Uuid,
        mcpServer: McpServerConfig?,
    ): Boolean {
        if (mcpServer == null) return false
        val assistant = settings.assistants.firstOrNull { it.id == ownerAssistantId }
            ?: settings.getCurrentAssistant()
        val chatModel = settings.findModelById(assistant.chatModelId ?: settings.chatModelId) ?: return false
        val provider = settings.providers.firstOrNull { p -> p.models.any { it.id == chatModel.id } } ?: return false
        val baseUrl = when (provider) {
            is ProviderSetting.OpenAI -> provider.baseUrl
            is ProviderSetting.Claude -> provider.baseUrl
            is ProviderSetting.Google -> if (provider.vertexAI) null else provider.baseUrl
        }
        return StSelfModelDirectProtocol.isSameOriginStGateway(baseUrl, mcpServer)
    }

    private fun detectStSelfModelHint(
        toolName: String,
        args: JsonObject,
        resultText: String,
        structuredContent: JsonObject?,
        isStGatewaySession: Boolean,
    ): Pair<String, Boolean>? {
        StSelfModelDirectProtocol.detectSelfPasswordRequiredHint(
            toolName = toolName,
            args = args,
            resultText = resultText,
            structuredContent = structuredContent,
            isStGatewaySession = isStGatewaySession,
        )?.let { return it to true }
        StSelfModelDirectProtocol.detectGatewayExecutionBindingConflictHint(
            toolName = toolName,
            args = args,
            resultText = resultText,
            structuredContent = structuredContent,
            isStGatewaySession = isStGatewaySession,
        )?.let { return it to false }
        return null
    }

    /** Native consumers need structuredContent and isError before rendering loses that envelope. */
    internal suspend fun callToolResult(
        serverId: Uuid,
        toolName: String,
        args: JsonObject,
        extraSensitiveValues: Set<String> = emptySet(),
    ) = sessionRegistry.callTool(
        serverId = serverId,
        toolName = toolName,
        args = args,
        extraSensitiveValues = extraSensitiveValues,
    )

    internal fun isPluginOwned(config: McpServerConfig): Boolean = pluginPolicy.owns(config)

    /**
     * Runs ST Module 1 human password authorization (`authorize_self_model` -> immediate `stbrain_open_direct`)
     * directly over the bound MCP connection on [serverId].
     * Password and one-time `grant_ref` never enter logs, conversation history, tool records, or disk.
     */
    suspend fun authorizeStSelfModelDirect(
        assistantId: Uuid,
        serverId: Uuid,
        password: String,
    ): StSelfModelDirectLease {
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.assistants.firstOrNull { it.id == assistantId }
            ?: throw StSelfModelAuthException("assistant_missing", "目标助手已不存在，未发送授权请求。")
        val server = settings.mcpServers.firstOrNull { it.id == serverId }
            ?: throw StSelfModelAuthException("server_missing", "目标 ST MCP 连接已不存在，未发送授权请求。")
        if (!server.commonOptions.enable) {
            throw StSelfModelAuthException("server_disabled", "目标 ST MCP 连接尚未启用，请先启用该连接。")
        }
        if (pluginPolicy.owns(server)) {
            throw StSelfModelAuthException("plugin_server_forbidden", "插件托管的 MCP 连接不支持模块一本人授权。")
        }
        if (server.id !in assistant.mcpServers) {
            throw StSelfModelAuthException("server_not_bound", "当前目标助手未绑定该 ST MCP 连接，请先在助手工具中启用。")
        }
        val mode = StSelfModelDirectProtocol.detectMode(server)
            ?: throw StSelfModelAuthException("st_tools_unavailable", "该 MCP 连接未发现 ST 模块一直连工具，请先同步刷新工具目录并确认已启用 simple-memory-v1。")

        if (getClient(server) == null) {
            try {
                addClient(server)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw StSelfModelAuthException("mcp_connect_failed", "未能连接到该 ST MCP 服务，请检查网络、地址及 Token 配置。")
            }
        }
        val lease = try {
            StSelfModelDirectProtocol.executeAuthorizeAndOpenDirect(
                assistantId = assistantId,
                serverId = serverId,
                serverName = server.commonOptions.name,
                serverDisplayTitle = server.commonOptions.displayTitle,
                mode = mode,
                password = password,
            ) { toolName, args, sensitiveValues ->
                callToolResult(
                    serverId = serverId,
                    toolName = toolName,
                    args = args,
                    extraSensitiveValues = sensitiveValues,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (authError: StSelfModelAuthException) {
            throw authError
        } catch (_: McpClientUnavailableException) {
            throw StSelfModelAuthException("mcp_unavailable", "目标 ST MCP 连接当前不可用或已变动，请检查连接状态后重试。")
        } catch (_: Exception) {
            throw StSelfModelAuthException("mcp_call_failed", "与 ST 通信未确认，请检查网络、服务状态及 MCP Token 后重试。")
        }
        stSelfModelAuth.recordLease(lease)
        return lease
    }

    fun supportsMemoryImageUploads(serverId: Uuid): Boolean {
        val server = settingsStore.settingsFlow.value.mcpServers.find { it.id == serverId }
            ?: return false
        return server.commonOptions.enable && !pluginPolicy.owns(server) && StMemoryImageProtocol.supports(server.commonOptions.tools)
    }

    /** Host-side transport only; the model's signed store arguments are sent separately, unchanged. */
    suspend fun stageMemoryImageUpload(
        serverId: Uuid, uploadRef: String, mimeType: String, bytes: ByteArray, sha256: String,
    ) {
        check(supportsMemoryImageUploads(serverId)) { "此 ST 尚未支持聊天图片直存，请先更新 ST 并刷新工具。" }
        val args = StMemoryImageProtocol.stageArguments(uploadRef, mimeType, bytes, sha256)
        val receipt = sessionRegistry.callTool(serverId, StMemoryImageProtocol.STAGE_TOOL, args)
        check(receipt.isError != true && receipt.content.size == 1 && receipt.content.single() is TextContent) {
            "ST 图片传输未确认，尚未提交存入；请稍后重试。"
        }
        StMemoryImageProtocol.validateStageReceipt(
            (receipt.content.single() as TextContent).text, uploadRef, mimeType, bytes.size, sha256,
        )
    }

    suspend fun addClient(config: McpServerConfig) = sessionRegistry.addClient(config)

    suspend fun removeClient(config: McpServerConfig) = sessionRegistry.removeClient(config)

    suspend fun syncAll() = sessionRegistry.syncAll()

    fun startAuthorization(config: McpServerConfig, context: Context) {
        oauthCoordinator.startAuthorization(config, context)
    }

    fun cancelAuthorization(config: McpServerConfig) {
        oauthCoordinator.cancelAuthorization(config.id)
    }

    suspend fun clearAuthorization(config: McpServerConfig) {
        val freshConfig = oauthCoordinator.clearAuthorization(config)
        sessionRegistry.addClient(freshConfig)
    }

    private suspend fun convertImageContentToFilePart(image: ImageContent): UIMessagePart.Image {
        val bytes = Base64.decode(image.data)
        return saveImageBytes(bytes, image.mimeType)
    }

    private suspend fun saveImageBytes(bytes: ByteArray, mimeType: String): UIMessagePart.Image {
        val extension = android.webkit.MimeTypeMap.getSingleton()
            .getExtensionFromMimeType(mimeType) ?: "bin"
        val entity = filesManager.saveUploadFromBytes(
            bytes = bytes,
            displayName = "mcp_image.$extension",
            mimeType = mimeType,
        )
        return UIMessagePart.Image(url = filesManager.getFile(entity).toUri().toString())
    }
}

/**
 * Builds the strict no-redirect / no-replay OkHttpClient used for strict-endpoint and POST-only
 * MCP connections. Uses a dedicated zero-idle connection pool and closes HTTP/1.1 POST sockets
 * immediately after each response so servers with short keep-alive timeouts (such as uvicorn's
 * 5-second default on local ST) never leave stale half-closed sockets in the pool to fail with
 * `unexpected end of stream` when `retryOnConnectionFailure(false)` is active.
 */
internal fun buildStrictMcpOkHttpClient(base: OkHttpClient): OkHttpClient =
    base.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
        .addInterceptor { chain ->
            val request = chain.request()
            if (request.method.equals("POST", ignoreCase = true) && request.header("Connection") == null) {
                chain.proceed(request.newBuilder().header("Connection", "close").build())
            } else {
                chain.proceed(request)
            }
        }
        .build()
