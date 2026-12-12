package me.rerere.rikkahub.ui.pages.orbis.music

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.orbis.music.creation.OfficialSongPlugins
import me.rerere.rikkahub.data.orbis.music.creation.SongPluginBinding
import me.rerere.rikkahub.data.orbis.plugins.openPlugins
import org.koin.core.context.GlobalContext

@Composable internal fun rememberSongPlugins(ownerOverride: String? = null): List<SongPluginBinding> {
    val context = LocalContext.current
    val store = GlobalContext.getOrNull()?.getOrNull<SettingsStore>() ?: return emptyList()
    val settings by store.settingsFlow.collectAsState()
    val owner = ownerOverride ?: settings.getCurrentAssistant().id.toString()
    val repository = remember(owner) { openPlugins(context, owner) }
    val revision by repository.changes.collectAsState()
    val plugins by produceState(emptyList<SongPluginBinding>(), owner, revision, settings) {
        value = withContext(Dispatchers.IO) { OfficialSongPlugins.available(context, owner, store) }
    }
    return plugins
}
