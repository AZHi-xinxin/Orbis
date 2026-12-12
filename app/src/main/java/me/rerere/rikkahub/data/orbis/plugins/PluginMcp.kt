package me.rerere.rikkahub.data.orbis.plugins

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.data.ai.mcp.*
import me.rerere.rikkahub.data.datastore.SettingsStore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.koin.core.context.GlobalContext
import java.io.File
import kotlin.uuid.Uuid

/** Connection ownership is host metadata, never a plugin-editable file or an assistant MCP selection. */
internal const val PLUGIN_MCP_PREFIX = "plugin_mcp_"
@Serializable internal data class PluginMcpBinding(val owner: String, val pluginId: String,
    val serverId: String, val url: String, val hash: String = "", val retired: Boolean = false,
    val connectionEnabled: Boolean = false)
private val pluginMcpFilesLock = Any()
private val pluginMcpMutationLocks = ConcurrentHashMap<String, Mutex>()
private fun mutationLock(context: Context, owner: String, id: String) =
    pluginMcpMutationLocks.getOrPut(pluginMcpFile(context, owner, id).absolutePath) { Mutex() }
private fun pluginMcpFile(context: Context, owner: String, id: String): File {
    require(owner.matches(Regex("[A-Za-z0-9_-]{1,80}")) && id.matches(Regex("[A-Za-z0-9_-]{1,80}")))
    return File(context.noBackupFilesDir.canonicalFile, "personal-plugin-mcp/$owner/$id.json").also {
        check(it.canonicalFile == it.absoluteFile) { "plugin_store_invalid" }
    }
}
internal fun readPluginMcpBinding(context: Context, owner: String, id: String): PluginMcpBinding? = synchronized(pluginMcpFilesLock) {
    val file = pluginMcpFile(context, owner, id)
    if(!file.isFile) return@synchronized null
    check(file.length() <= 16000) { "plugin_store_invalid" }
    pluginJson.decodeFromString<PluginMcpBinding>(AtomicFile(file).openRead().use { it.readBytes().toString(Charsets.UTF_8) })
        .also { check(it.owner == owner && it.pluginId == id) { "plugin_host_scope_denied" } }
}
internal fun allPluginMcpBindings(context: Context): List<PluginMcpBinding> = synchronized(pluginMcpFilesLock) {
    val root = File(context.noBackupFilesDir.canonicalFile, "personal-plugin-mcp")
    val active = root.listFiles().orEmpty().filter { it.isDirectory }.flatMap { owner ->
        owner.listFiles().orEmpty().filter { it.isFile && it.extension == "json" }.mapNotNull {
            readPluginMcpBinding(context, owner.name, it.nameWithoutExtension)
        }
    }
    val retired = File(context.noBackupFilesDir.canonicalFile, "personal-plugin-mcp-retired").listFiles().orEmpty()
        .filter { it.isFile && it.extension == "json" }.map { file ->
            check(file.canonicalFile == file.absoluteFile && file.length() <= 16000) { "plugin_store_invalid" }
            pluginJson.decodeFromString<PluginMcpBinding>(AtomicFile(file).openRead().use { it.readBytes().toString(Charsets.UTF_8) })
                .also { check(it.retired && it.serverId == file.nameWithoutExtension) { "plugin_store_invalid" } }
        }
    active + retired
}
private fun retirePluginMcpBinding(context: Context, binding: PluginMcpBinding) = synchronized(pluginMcpFilesLock) {
    Uuid.parse(binding.serverId)
    val file = File(context.noBackupFilesDir.canonicalFile, "personal-plugin-mcp-retired/${binding.serverId}.json")
    check(file.canonicalFile == file.absoluteFile) { "plugin_store_invalid" }
    file.parentFile!!.mkdirs()
    val atomic = AtomicFile(file); val out = atomic.startWrite()
    try { out.write(pluginJson.encodeToString(binding.copy(retired = true)).toByteArray()); atomic.finishWrite(out) }
    catch(e: Throwable) { atomic.failWrite(out); throw e }
}
private fun savePluginMcpBinding(context: Context, binding: PluginMcpBinding) = synchronized(pluginMcpFilesLock) {
    val file = pluginMcpFile(context, binding.owner, binding.pluginId); file.parentFile!!.mkdirs()
    val atomic = AtomicFile(file); val out = atomic.startWrite()
    try { out.write(pluginJson.encodeToString(binding).toByteArray()); atomic.finishWrite(out) }
    catch(e: Throwable) { atomic.failWrite(out); throw e }
    check(readPluginMcpBinding(context, binding.owner, binding.pluginId) == binding) { "plugin_connection_update_failed" }
}
internal fun pluginMcpName(id: String) = PLUGIN_MCP_PREFIX + id.replace("-", "").take(24)
internal fun pluginMcpMatches(binding: PluginMcpBinding, config: McpServerConfig) = config.id.toString() == binding.serverId &&
    config.serverUrl == binding.url && config.commonOptions.name == pluginMcpName(binding.pluginId)

internal suspend fun disablePluginMcpConnection(context: Context, owner: String, id: String, settings: SettingsStore, remove: Boolean = false) {
    val binding = mutationLock(context, owner, id).withLock {
        val b = readPluginMcpBinding(context, owner, id) ?: return@withLock null
        // Match the immutable host ID even if a generic settings page renamed the connection.
        check(settings.update { current -> current.copy(mcpServers = current.mcpServers.mapNotNull { config ->
            if(config.id.toString() != b.serverId) config else if(remove) null
            else config.clone(commonOptions = config.commonOptions.copy(enable = false))
        }) }) { "plugin_connection_update_failed" }
        // A credential-free tombstone prevents re-importing an old ID as an ordinary connection.
        savePluginMcpBinding(context, b.copy(retired = remove || b.retired, connectionEnabled = false))
        b
    } ?: return
    GlobalContext.getOrNull()?.getOrNull<McpManager>()?.cancelPluginConnection(Uuid.parse(binding.serverId))
}

internal suspend fun pluginMcpRequest(context: Context, owner: String, id: String, hash: String, method: String,
                                      args: JsonObject, checkPermission: (String) -> Unit, onDispatch: () -> Unit = {}): JsonObject = withContext(Dispatchers.IO) {
    val settings = GlobalContext.get().get<SettingsStore>()
    val manager = GlobalContext.get().get<McpManager>()
    val version = openPlugins(context, owner).snapshot().entries.first { it.id == id }.active()
        ?.takeIf { it.hash == hash } ?: error("plugin_not_approved")
    fun allowedUrl(text: String): String {
        checkPermission("network")
        val url = text.toHttpUrlOrNull() ?: error("plugin_network_host_denied")
        check(url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() && url.host in version.body.networkHosts) { "plugin_network_host_denied" }
        return url.toString()
    }
    var binding = readPluginMcpBinding(context, owner, id)
    if(method == "mcp.connection") {
        val action = args["action"]?.jsonPrimitive?.contentOrNull ?: "status"
        check(action in setOf("status", "connect", "tools", "disconnect")) { "plugin_host_arguments_invalid" }
        val url = allowedUrl(args["url"]?.jsonPrimitive?.contentOrNull ?: binding?.url ?: error("plugin_host_arguments_invalid"))
        check(binding == null || binding.url == url) { "plugin_connection_changed" }
        if(action == "disconnect") {
            onDispatch()
            disablePluginMcpConnection(context, owner, id, settings)
            return@withContext buildJsonObject { put("connected", false); put("enabled", false)
                put("status", "disconnected"); put("status_message", "连接已关闭") }
        }
        if(action == "connect") {
            try {
                val config = mutationLock(context, owner, id).withLock {
                    checkPermission("mcp.connection")
                    binding = readPluginMcpBinding(context, owner, id)
                    check(binding == null || binding?.url == url) { "plugin_connection_changed" }
                    onDispatch()
                    if(binding == null || binding?.hash != hash || binding?.retired == true ||
                        settings.settingsFlow.value.mcpServers.none { it.id.toString() == binding?.serverId }) {
                        // Each approved version has its own server identity. A delayed OAuth job
                        // from an older version can never borrow the newer version's grant.
                        binding?.let { previous ->
                            check(settings.update { current -> current.copy(mcpServers = current.mcpServers.filterNot {
                                it.id.toString() == previous.serverId
                            }) }) { "plugin_connection_update_failed" }
                            retirePluginMcpBinding(context, previous)
                            manager.cancelPluginConnection(Uuid.parse(previous.serverId))
                        }
                        val created = McpServerConfig.StreamableHTTPServer(commonOptions = McpCommonOptions(name = pluginMcpName(id),
                            displayName = version.body.title, enable = false, postOnly = true, strictEndpoint = true,
                            oauth = McpOAuthState(enabled = true)), url = url)
                        val createdBinding = PluginMcpBinding(owner, id, created.id.toString(), url, hash)
                        // Reserve before publication: a manager collector can never see an unowned enabled server.
                        savePluginMcpBinding(context, createdBinding)
                        binding = createdBinding
                        check(settings.update { it.copy(mcpServers = it.mcpServers + created) }) { "plugin_connection_update_failed" }
                    }
                    val scoped = checkNotNull(binding).copy(connectionEnabled = true)
                    checkPermission("mcp.connection")
                    savePluginMcpBinding(context, scoped)
                    binding = scoped
                    check(settings.update { current -> current.copy(mcpServers = current.mcpServers.map { config ->
                        if(pluginMcpMatches(scoped, config)) config.clone(commonOptions = config.commonOptions.copy(enable = true)) else config
                    }) }) { "plugin_connection_update_failed" }
                    checkPermission("mcp.connection")
                    settings.settingsFlow.value.mcpServers.first { pluginMcpMatches(scoped, it) && it.commonOptions.enable }
                }
                // Manager and HTTP clients recheck the live host binding, not this older approval snapshot.
                if(config.commonOptions.oauth?.isAuthorized == true) manager.addClient(config)
                else manager.startAuthorization(config, context)
                checkPermission("mcp.connection")
            } catch(e: Throwable) {
                withContext(NonCancellable) { disablePluginMcpConnection(context, owner, id, settings) }
                throw e
            }
        }
        val current = binding?.let { b -> settings.settingsFlow.value.mcpServers.firstOrNull { pluginMcpMatches(b, it) } }
        val publicStatus = current?.let { manager.syncingStatus.value[it.id] }.publicConnectionStatus(current?.commonOptions?.enable)
        return@withContext buildJsonObject {
            put("connected", current != null && manager.syncingStatus.value[current.id] == McpStatus.Connected)
            put("enabled", current?.commonOptions?.enable == true)
            put("status", publicStatus.status)
            put("status_message", publicStatus.message)
            publicStatus.errorCode?.let { put("error_code", it) }
            publicStatus.httpStatus?.let { put("http_status", it) }
            current?.let { config ->
                put("server_id", config.id.toString())
                put("tools", JsonArray(config.commonOptions.tools.filter { it.enable }.mapNotNull { tool ->
                    val schema = tool.inputSchema as? InputSchema.Obj ?: return@mapNotNull null
                    buildJsonObject { put("name", tool.name); put("description", tool.description.orEmpty())
                        put("input_schema", buildJsonObject { put("type", "object"); put("properties", schema.properties)
                            put("required", JsonArray(schema.required.orEmpty().map(::JsonPrimitive))) }) }
                }))
            }
        }
    }
    checkPermission("mcp.call")
    val scoped = binding?.takeIf { it.hash == hash && !it.retired } ?: error("plugin_connection_missing")
    allowedUrl(scoped.url)
    val current = settings.settingsFlow.value.mcpServers.firstOrNull { pluginMcpMatches(scoped, it) && it.commonOptions.enable }
        ?: error("plugin_connection_disabled")
    val name = args["name"]?.jsonPrimitive?.contentOrNull ?: error("plugin_host_arguments_invalid")
    val tool = current.commonOptions.tools.firstOrNull { it.name == name && it.enable } ?: error("plugin_tool_missing")
    val input = args["arguments"] as? JsonObject ?: JsonObject(emptyMap())
    val schema = tool.inputSchema as? InputSchema.Obj ?: error("plugin_arguments_invalid")
    PluginSchema.validateArguments(buildJsonObject { put("type", "object"); put("properties", schema.properties)
        put("required", JsonArray(schema.required.orEmpty().map(::JsonPrimitive))) }, input)
    check(manager.getClient(current) != null) { "plugin_connection_missing" }
    checkPermission("mcp.call")
    onDispatch()
    val result = manager.callToolResult(Uuid.parse(scoped.serverId), name, input)
    checkPermission("mcp.call")
    buildJsonObject {
        put("is_error", result.isError == true)
        result.structuredContent?.let { put("structured", it) }
        put("text", result.content.filterIsInstance<io.modelcontextprotocol.kotlin.sdk.types.TextContent>().joinToString("\n") { it.text }.take(100_000))
    }
}
