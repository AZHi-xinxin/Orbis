package me.rerere.rikkahub.data.orbis.music.creation

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.plugins.*
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import org.koin.core.context.GlobalContext
import java.io.File


/** These are separately imported, reviewed and enabled plugin packages. No package is bundled in the app. */
internal object OfficialSongPlugins {
    private val operations = ConcurrentHashMap<String, Mutex>()
    val names = mapOf("suno" to "orbis_suno_music", "kits" to "orbis_kits_voice")
    // Hashes are of the decoded official PluginManifest, including code/schema/page. A renamed fork remains
    // usable through the ordinary plugin page but cannot silently take over the official music integration.
    val manifestHashes = mapOf("suno" to "60fea7752cf1745b9564d9120177c98d74819e7afca20b1f6355325591062e85", "kits" to "3446e1751e190a4d680515944e1654c7492b81ab71567164a6daf4c3c68bcaec")
    fun available(context: Context, owner: String, settings: SettingsStore? = GlobalContext.getOrNull()?.getOrNull()): List<SongPluginBinding> = runCatching {
        val selected = settings?.settingsFlow?.value?.assistants?.firstOrNull { it.id.toString() == owner } ?: return emptyList()
        if(LocalToolOption.PersonalPlugins !in selected.localTools) return emptyList()
        val boundary = me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(context)
        if(!boundary.permits(owner, "tool", "orbis_personal_plugins")) return emptyList()
        val grants = pluginGrants(context, owner)
        openPlugins(context, owner).snapshot().entries.mapNotNull { entry ->
            val version = entry.active() ?: return@mapNotNull null
            val provider = names.entries.firstOrNull { it.value == version.body.name }?.key ?: return@mapNotNull null
            if(!entry.enabled || version.hash != manifestHashes[provider] || grants.read(entry.id, version.number)?.hash != version.hash ||
                !boundary.permits(owner, "tool", "orbis_plugin_${version.body.name}")) null
            else SongPluginBinding(provider, owner, entry.id, version.hash)
        }
    }.getOrDefault(emptyList())
    fun live(context: Context, binding: SongPluginBinding) = available(context, binding.owner).any { it == binding }
    fun require(context: Context, owner: String, provider: String) = available(context, owner).singleOrNull { it.provider == provider }
        ?: error("请先导入并启用${if(provider == "kits") "Kits" else "Suno"}官方插件")
    fun host(context: Context, binding: SongPluginBinding): PluginHost {
        check(live(context, binding)) { "歌曲服务插件未安装、未授权或已关闭" }
        val koin = GlobalContext.get()
        return PluginHost(context, binding.owner, koin.get<SettingsStore>(), koin.get<WorkspaceRepository>())
    }
    suspend fun call(context: Context, binding: SongPluginBinding, entry: String, args: JsonObject = JsonObject(emptyMap())): JsonObject = withContext(Dispatchers.IO) {
        operations.getOrPut("${binding.owner}/${binding.id}") { Mutex() }.withLock {
        val host = host(context, binding)
        val outer = host.execute(binding.id, binding.hash, args, entryPoint = entry, humanInitiated = true)
        check(outer["ok"]?.jsonPrimitive?.booleanOrNull == true) { "插件操作未完成，请查看插件运行记录" }
        val result = outer["result"] as? JsonObject ?: error("官方歌曲插件返回格式异常")
        if(result["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            val http = result["http_status"]?.jsonPrimitive?.intOrNull
            if(http != null) throw SongProviderHttpError(http)
            error(result["error"]?.jsonPrimitive?.contentOrNull?.take(140) ?: "歌曲服务未完成，请查看项目记录")
        }
        result["data"] as? JsonObject ?: JsonObject(emptyMap())
        }
    }
    fun scopedFiles(context: Context, binding: SongPluginBinding): PluginFiles {
        check(live(context, binding)) { "歌曲服务插件已关闭" }
        return PluginFiles(File(openPlugins(context, binding.owner).root, "data/${binding.id}"))
    }
    fun serverId(context: Context, binding: SongPluginBinding): String? = readPluginMcpBinding(context, binding.owner, binding.id)?.serverId
}
