package me.rerere.rikkahub.data.orbis.plugins

import android.content.Context
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.OrbisInboxEvent
import me.rerere.rikkahub.data.orbis.external.*
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.ChatService
import okhttp3.OkHttpClient
import org.koin.core.context.GlobalContext
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

internal fun pluginChatCaller(context: Context, owner: String, id: String, hash: String): ExternalChatCaller {
    val koin = GlobalContext.get()
    val host = PluginHost(context, owner, koin.get<SettingsStore>(), koin.get<WorkspaceRepository>())
    fun permit(permission: String) {
        check(host.runnable(id, hash) && host.hasPermission(id, hash, permission)) { "plugin_permission_denied" }
    }
    val client by lazy { OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        .proxy(java.net.Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .dns { name ->
            permit("network")
            InetAddress.getAllByName(name).toList().also { addresses ->
                check(host.hasPermission(id, hash, "all") || addresses.all(::publicPluginAddress)) { "plugin_network_private_address" }
            }
        }.build() }
    return ExternalChatCaller(actor = "plugin:$id", pluginId = id, pluginHash = hash,
        ownerCheck = { target -> check(target == owner) { "plugin_host_scope_denied" }; permit("chat.send") },
        urlCheck = { url ->
            permit("network")
            val manifest = host.repository.snapshot().entries.first { it.id == id }.active()!!.body
            check(host.hasPermission(id, hash, "all") || (url.isHttps && url.port == 443 &&
                url.username.isEmpty() && url.password.isEmpty() && url.host in manifest.networkHosts)) { "plugin_network_host_denied" }
        },
        managedFileCheck = { error("plugin_chat_use_own_file") },
        file = { name -> permit("filesystem.read"); PluginFiles(File(host.repository.root, "data/$id")).binary(name) },
        httpClient = { client })
}

internal suspend fun pluginChatRequest(context: Context, owner: String, conversation: String?, id: String, hash: String,
    method: String, args: JsonObject, onDispatch: () -> Unit = {}): JsonElement {
    val koin = GlobalContext.get()
    val caller = pluginChatCaller(context, owner, id, hash)
    caller.checkOwner(owner)
    if (method == "chat.list") {
        return JsonArray(koin.get<ConversationRepository>().getConversationsOfAssistant(Uuid.parse(owner)).first()
            .filterNot { it.isConsultation }.map { buildJsonObject {
                put("conversation_id", it.id.toString()); put("title", it.title); put("assistant_id", owner)
            } })
    }
    val host = koin.get<ChatService>().externalChat
    val result = when (method) {
        "chat.send" -> {
            val input = JsonObject(args + mapOf("conversation_id" to (args["conversation_id"]
                ?: JsonPrimitive(conversation ?: error("plugin_conversation_required")))))
            val request = pluginJson.decodeFromJsonElement<ExternalChatRequest>(input)
            onDispatch()
            host.send(request, caller)
        }
        "chat.result" -> host.result(args["receipt_id"]?.jsonPrimitive?.content ?: error("plugin_host_arguments_invalid"), caller)
        else -> error("plugin_capability_unknown")
    }
    return pluginJson.encodeToJsonElement(ExternalChatResult.serializer(), result)
}

internal fun externalChatPluginAllowed(context: Context, event: OrbisInboxEvent): Boolean {
    val delivery = event.externalChat ?: return false
    val id = delivery.pluginId ?: return true
    return runCatching {
        pluginChatCaller(context, event.assistantId, id, requireNotNull(delivery.pluginHash)).checkOwner(event.assistantId)
        true
    }.getOrDefault(false)
}
