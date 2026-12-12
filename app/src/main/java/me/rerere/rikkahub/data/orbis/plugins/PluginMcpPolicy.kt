package me.rerere.rikkahub.data.orbis.plugins

import android.content.Context
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import me.rerere.oauth.OAuthHttpClient
import me.rerere.rikkahub.data.ai.mcp.*
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.boundary.BoundaryHost
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.koin.core.context.GlobalContext
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

/** A host-owned ID remains reserved after rename/disable/uninstall. Never expose its OAuth
 * credentials as an ordinary MCP tool, even if a generic settings screen selects it. */
internal fun isPluginMcpConfig(config: McpServerConfig, context: Context? =
    GlobalContext.getOrNull()?.getOrNull<Context>()): Boolean =
    config.commonOptions.name.startsWith(PLUGIN_MCP_PREFIX) || (context != null &&
        runCatching { allPluginMcpBindings(context).any { it.serverId == config.id.toString() } }.getOrDefault(true))

internal data class PluginMcpScope(val binding: PluginMcpBinding, val hosts: Set<String>, val permissions: Set<String>)

/** All HTTP paths (discovery, DCR, exchange, refresh and MCP RPC) share this policy.
 * DNS is pinned by OkHttp's actual socket lookup, not a separate preflight lookup. */
internal class PluginMcpNetworkPolicy(
    private val hosts: Set<String>,
    private val checkLive: () -> Unit,
    private val resolver: Dns = Dns.SYSTEM,
) {
    fun checkUrl(text: String) {
        checkLive()
        val url = text.toHttpUrlOrNull() ?: throw IOException("plugin_network_host_denied")
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.host !in hosts || url.fragment != null) throw IOException("plugin_network_host_denied")
    }
    fun client(): OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY).cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(10, TimeUnit.MINUTES).writeTimeout(120, TimeUnit.SECONDS)
        .dns { host ->
            checkLive()
            if (host !in hosts) throw java.net.UnknownHostException("plugin_network_host_denied")
            resolver.lookup(host).also { addresses ->
                if (addresses.isEmpty() || addresses.any { !publicPluginAddress(it) })
                    throw java.net.UnknownHostException("plugin_network_address_denied")
                checkLive()
            }
        }
        .addInterceptor { chain ->
            checkUrl(chain.request().url.toString())
            chain.proceed(chain.request()).also { response ->
                try { checkLive() } catch (e: Throwable) { response.close(); throw e }
            }
        }
        // Cached sockets still pass a fresh live check immediately before the wire operation.
        .addNetworkInterceptor { chain -> checkUrl(chain.request().url.toString()); chain.proceed(chain.request()) }
        .build()
}

/** Only plugin connections receive these clients. Ordinary MCP settings retain their own policy. */
internal class PluginMcpPolicy(
    private val settings: SettingsStore,
    private val context: () -> Context? = { GlobalContext.getOrNull()?.getOrNull<Context>() },
) {
    private data class Clients(val scope: PluginMcpScope, val policy: PluginMcpNetworkPolicy,
        val okHttp: OkHttpClient, val http: HttpClient) {
        fun close() { okHttp.dispatcher.cancelAll(); http.close(); okHttp.connectionPool.evictAll() }
    }
    private val clients = ConcurrentHashMap<Uuid, Clients>()

    fun owns(config: McpServerConfig) = isPluginMcpConfig(config, context())

    private fun scope(config: McpServerConfig): PluginMcpScope? {
        val ctx = context()
        if (!isPluginMcpConfig(config, ctx)) return null
        checkNotNull(ctx) { "plugin_connection_scope_missing" }
        val binding = allPluginMcpBindings(ctx).singleOrNull { it.serverId == config.id.toString() }
            ?: error("plugin_connection_scope_missing")
        check(!binding.retired && binding.connectionEnabled && binding.hash.isNotEmpty()) { "plugin_connection_disabled" }
        val current = settings.settingsFlow.value.mcpServers.singleOrNull { it.id == config.id }
            ?: error("plugin_connection_disabled")
        check(pluginMcpMatches(binding, config) && pluginMcpMatches(binding, current) &&
            current.commonOptions.enable && config.commonOptions.enable &&
            current is McpServerConfig.StreamableHTTPServer && config is McpServerConfig.StreamableHTTPServer &&
            current.commonOptions.strictEndpoint && current.commonOptions.postOnly &&
            current.commonOptions.headers.isEmpty() && config.commonOptions.headers.isEmpty()) { "plugin_connection_changed" }
        val assistant = settings.settingsFlow.value.assistants.firstOrNull { it.id.toString() == binding.owner }
        check(assistant?.localTools?.contains(LocalToolOption.PersonalPlugins) == true) { "plugin_disabled" }
        val repo = openPlugins(ctx, binding.owner)
        return repo.locked {
            val entry = repo.snapshot().entries.firstOrNull { it.id == binding.pluginId } ?: error("plugin_disabled")
            val version = entry.active() ?: error("plugin_not_approved")
            val grant = pluginGrants(ctx, binding.owner).read(entry.id, version.number) ?: error("plugin_not_approved")
            check(entry.enabled && version.hash == binding.hash && grant.hash == binding.hash) { "plugin_not_approved" }
            check(listOf("network", "mcp.connection").all {
                pluginPermissionGranted(it, version.body.permissions, grant.permissions)
            }) { "plugin_permission_denied" }
            val boundary = BoundaryHost.get(ctx)
            check(boundary.permits(binding.owner, "tool", "orbis_personal_plugins") &&
                boundary.permits(binding.owner, "tool", "orbis_plugin_${version.body.name}")) { "plugin_disabled" }
            PluginMcpScope(binding, version.body.networkHosts.toSet(), grant.permissions.toSet())
        }
    }

    fun checkAccess(config: McpServerConfig) { scope(config) }
    fun allowed(config: McpServerConfig): Boolean = runCatching { checkAccess(config) }.isSuccess

    private fun scopedClients(config: McpServerConfig): Clients? {
        val expected = scope(config) ?: return null
        return clients.compute(config.id) { _, old ->
            if (old?.scope == expected) old else {
                old?.close()
                val policy = PluginMcpNetworkPolicy(expected.hosts, {
                    try { check(scope(config) == expected) { "plugin_connection_changed" } }
                    catch (e: Exception) { throw IOException("plugin_connection_revoked", e) }
                })
                policy.checkUrl(config.serverUrl)
                val okHttp = policy.client()
                Clients(expected, policy, okHttp, HttpClient(OkHttp) {
                    followRedirects = false
                    engine { preconfigured = okHttp }
                    install(ContentNegotiation) { json(Json { isLenient = true }) }
                    install(SSE)
                })
            }
        }
    }

    fun httpClient(config: McpServerConfig): HttpClient? = scopedClients(config)?.http
    fun oauthClient(config: McpServerConfig): OAuthHttpClient? = scopedClients(config)?.let { OAuthHttpClient(it.okHttp) }
    fun discoveryClient(config: McpServerConfig): McpOAuthDiscoveryClient? = scopedClients(config)?.let { McpOAuthDiscoveryClient(it.okHttp) }
    fun checkAuthorizationUrl(config: McpServerConfig, url: String) { scopedClients(config)?.policy?.checkUrl(url) }
    fun cancel(id: Uuid) { clients.remove(id)?.close() }

    /** File-backed grant/boundary changes do not emit SettingsStore events. A short watchdog
     * cancels pending network I/O; every actual new request independently checks live policy. */
    fun revoked(): List<McpServerConfig> {
        val configs = settings.settingsFlow.value.mcpServers
        clients.entries.toList().forEach { (id, entry) ->
            val config = configs.firstOrNull { it.id == id }
            if (config == null || runCatching { scope(config) == entry.scope }.getOrDefault(false).not()) {
                if (clients.remove(id, entry)) entry.close()
            }
        }
        return configs.filter { owns(it) && !allowed(it) }
    }
}
