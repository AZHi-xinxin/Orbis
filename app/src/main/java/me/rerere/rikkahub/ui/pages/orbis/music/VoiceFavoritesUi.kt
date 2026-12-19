package me.rerere.rikkahub.ui.pages.orbis.music

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.orbis.music.*

internal const val VOICE_FAVORITES_TAB = "语音条收藏"
private const val UNGROUPED_VOICES = "ungrouped"

/** Human-owned voice copies use the same native player, but a separate library section. */
@Composable internal fun VoiceFavoritesPanel(
    runtime: MusicRuntime,
    query: String,
    createRequested: Boolean,
    onCreateHandled: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val library by runtime.store.state.collectAsState()
    val playback by runtime.playback.collectAsState()
    val scope = rememberCoroutineScope()
    val playlists = library.playlists.filter { it.kind == MusicKind.VOICE }
    val voices = library.tracks.filter { it.kind == MusicKind.VOICE }
    var selectedGroup by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }
    var renamePlaylist by remember { mutableStateOf<MusicPlaylist?>(null) }
    var deletePlaylist by remember { mutableStateOf<MusicPlaylist?>(null) }
    var playlistMenu by remember { mutableStateOf<MusicPlaylist?>(null) }
    var voiceMenu by remember { mutableStateOf<MusicTrack?>(null) }
    var renameVoice by remember { mutableStateOf<MusicTrack?>(null) }
    var moveVoice by remember { mutableStateOf<MusicTrack?>(null) }
    var deleteVoice by remember { mutableStateOf<MusicTrack?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val playlist = playlists.firstOrNull { it.id == selectedGroup }
    val grouped = playlists.flatMap { it.tracks }.toSet()
    val shown = voices.filter {
        (when (selectedGroup) {
            null -> true
            UNGROUPED_VOICES -> it.id !in grouped
            else -> it.id in playlist?.tracks.orEmpty()
        }) && (query.isBlank() || "${it.title} ${it.artist}".contains(query, ignoreCase = true))
    }
    LaunchedEffect(createRequested) { if (createRequested) { creating = true; onCreateHandled() } }
    LaunchedEffect(selectedGroup, playlists.map { it.id }) {
        if (selectedGroup != null && selectedGroup != UNGROUPED_VOICES && playlist == null) selectedGroup = null
    }
    fun save(action: suspend () -> Unit, done: () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { action(); done() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = friendlyMusicError(failure) }
            finally { busy = false }
        }
    }
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text("我收藏的语音条", fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${shown.size} 条 · 长按语音或歌单可管理", color = MusicMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (shown.isNotEmpty()) {
                Surface(
                    onClick = { runtime.human { runtime.command("play", shown.map { it.id }) } },
                    shape = CircleShape,
                    color = MusicMint,
                    contentColor = MusicNight,
                ) {
                    Text(
                        "▶ 播放全部",
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
            if (playlist != null) MusicButton("⋮", "${playlist.name}的歌单操作") { playlistMenu = playlist }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 2.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            VoiceGroupChip("全部", "voice-group-all", selectedGroup == null, { selectedGroup = null })
            VoiceGroupChip("未分类", "voice-group-ungrouped", selectedGroup == UNGROUPED_VOICES, { selectedGroup = UNGROUPED_VOICES })
            playlists.forEach { group ->
                VoiceGroupChip(group.name, "voice-playlist-${group.id}", selectedGroup == group.id, { selectedGroup = group.id }, { playlistMenu = group })
            }
        }
        if (runtime.store.loadError != null) Text("收藏记录暂时无法读取，原文件已保留，请反馈后再继续。", color = MusicGold)
        if (shown.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).testTag("voice-favorites-empty")) {
                GalaxySurface(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 16.dp)) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(if (query.isNotBlank()) "没有找到这条语音" else if (voices.isEmpty()) "把喜欢的声音留在这里" else "这里还没有语音条", fontSize = 17.sp)
                        Text(if (query.isNotBlank()) "试试语音名称。" else "在聊天语音条的菜单中选择「收藏」。收藏后可播放，也可以移入自己创建的语音歌单。", color = MusicMuted, fontSize = 13.sp)
                        OutlinedButton(onClick = { creating = true }, enabled = !busy, modifier = Modifier.testTag("voice-favorites-empty-create")) { Text("新建语音歌单") }
                    }
                }
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("voice-favorites-list"), contentPadding = PaddingValues(top = 2.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(shown, key = { it.id }) { voice ->
                    val current = playback.trackId == voice.id
                    val group = playlists.firstOrNull { voice.id in it.tracks }
                    Row(Modifier.fillMaxWidth().testTag("voice-favorite-${voice.id}")
                        .combinedClickable(role = Role.Button, onClickLabel = "播放${voice.title}", onLongClickLabel = "管理${voice.title}",
                            onClick = { runtime.human { runtime.command("play", shown.map { it.id }, shown.indexOf(voice)) } },
                            onLongClick = { voiceMenu = voice })
                        .padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(Modifier.size(36.dp), shape = CircleShape, color = MusicMint.copy(alpha = .12f)) {
                            Box(contentAlignment = Alignment.Center) { Text(if (current && playback.playing) "♫" else "▶", color = MusicMint, fontSize = 15.sp) }
                        }
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(voice.title, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (current) MusicMint else MusicInk)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("${voice.artist} · ${musicTime(voice.durationMs)}", color = MusicMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(group?.name ?: "未分类", modifier = Modifier.weight(1f, fill = false), color = MusicGold, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        MusicButton("⋮", "${voice.title}的语音操作", Modifier.testTag("voice-menu-${voice.id}")) { voiceMenu = voice }
                    }
                }
            }
        }
    }
    if (creating || renamePlaylist != null) {
        val old = renamePlaylist
        VoiceNameDialog(if (old == null) "新建语音歌单" else "重命名语音歌单", "歌单名称", old?.name.orEmpty(), busy,
            close = { creating = false; renamePlaylist = null }, save = { name ->
                save({
                    val saved = withContext(Dispatchers.IO) { runtime.store.voicePlaylist(name, old?.id, old?.revision) }
                    if (old == null) selectedGroup = saved.id
                }) { creating = false; renamePlaylist = null }
            })
    }
    renameVoice?.let { voice ->
        VoiceNameDialog("重命名语音条", "语音名称", voice.title, busy, close = { renameVoice = null }, save = { name ->
            save({ withContext(Dispatchers.IO) { runtime.store.renameVoice(voice.id, name, voice.revision) } }) { renameVoice = null }
        })
    }
    voiceMenu?.let { voice ->
        VoiceActionsDialog(voice.title, { voiceMenu = null }) {
            TextButton(onClick = { voiceMenu = null; renameVoice = voice }) { Text("重命名语音条") }
            TextButton(onClick = { voiceMenu = null; moveVoice = voice }) { Text("移动到语音歌单") }
            TextButton(onClick = { voiceMenu = null; deleteVoice = voice }) { Text("删除收藏", color = MaterialTheme.colorScheme.error) }
        }
    }
    playlistMenu?.let { group ->
        VoiceActionsDialog(group.name, { playlistMenu = null }) {
            TextButton(onClick = { playlistMenu = null; renamePlaylist = group }) { Text("重命名语音歌单") }
            TextButton(onClick = { playlistMenu = null; deletePlaylist = group }) { Text("删除语音歌单", color = MaterialTheme.colorScheme.error) }
        }
    }
    moveVoice?.let { voice ->
        VoiceMoveDialog(voice, playlists, busy, close = { moveVoice = null }) { group ->
            save({ withContext(Dispatchers.IO) { runtime.store.moveVoice(voice.id, group, voice.revision) } }) { moveVoice = null }
        }
    }
    deleteVoice?.let { voice ->
        AlertDialog(modifier = Modifier.testTag("voice-delete-dialog"), onDismissRequest = { if (!busy) deleteVoice = null }, title = { Text("删除语音收藏？") },
            text = { Text("从收藏、语音歌单和播放队列中删除“${voice.title}”，只清理 Orbis 的收藏副本。聊天里的语音和已下载的文件保留。") },
            confirmButton = { TextButton(enabled = !busy, onClick = {
                save({ if (!runtime.deleteTrack(voice.id, voice.revision)) error = "收藏记录已删除，部分收藏副本暂未清理完成；下载文件不受影响。" }) { deleteVoice = null }
            }) { Text(if (busy) "正在删除…" else "删除收藏") } },
            dismissButton = { TextButton(enabled = !busy, onClick = { deleteVoice = null }) { Text("取消") } })
    }
    deletePlaylist?.let { group ->
        AlertDialog(modifier = Modifier.testTag("voice-playlist-delete-dialog"), onDismissRequest = { if (!busy) deletePlaylist = null }, title = { Text("删除语音歌单？") },
            text = { Text("删除“${group.name}”，里面的语音仍保留在收藏中，并回到未分类。") },
            confirmButton = { TextButton(enabled = !busy, onClick = {
                save({ withContext(Dispatchers.IO) { runtime.store.deleteVoicePlaylist(group.id, group.revision) } }) { deletePlaylist = null }
            }) { Text(if (busy) "正在删除…" else "删除语音歌单") } },
            dismissButton = { TextButton(enabled = !busy, onClick = { deletePlaylist = null }) { Text("取消") } })
    }
    error?.let { message -> AlertDialog(onDismissRequest = { error = null }, title = { Text("语音条收藏") },
        text = { Text(message) }, confirmButton = { TextButton(onClick = { error = null }) { Text("知道了") } }) }
}

@Composable private fun VoiceGroupChip(label: String, tag: String, selected: Boolean, choose: () -> Unit, manage: (() -> Unit)? = null) {
    Surface(shape = CircleShape, color = if (selected) MusicMint.copy(alpha = .16f) else MusicMuted.copy(alpha = .06f),
        border = BorderStroke(1.dp, if (selected) MusicMint.copy(alpha = .65f) else MusicMuted.copy(alpha = .25f)),
        modifier = Modifier.testTag(tag).semantics { this.selected = selected }.combinedClickable(role = Role.Tab,
            onClick = choose, onLongClickLabel = if (manage != null) "管理语音歌单$label" else null, onLongClick = manage)) {
        Text(label, Modifier.padding(horizontal = 12.dp, vertical = 5.dp), fontSize = 12.sp, color = if (selected) MusicMint else MusicMuted, maxLines = 1)
    }
}

@Composable private fun VoiceNameDialog(title: String, label: String, initial: String, busy: Boolean, close: () -> Unit, save: (String) -> Unit) {
    var name by remember(initial) { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text(title) },
        text = { OutlinedTextField(name, { if (it.length <= 120) name = it }, modifier = Modifier.testTag("voice-name-input"), label = { Text(label) }, singleLine = true, enabled = !busy) },
        confirmButton = { TextButton(enabled = !busy && name.isNotBlank(), onClick = { save(name.trim()) }) { Text(if (busy) "正在保存…" else "保存") } },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("取消") } })
}

@Composable private fun VoiceActionsDialog(title: String, close: () -> Unit, actions: @Composable ColumnScope.() -> Unit) {
    AlertDialog(modifier = Modifier.testTag("voice-actions-dialog"), onDismissRequest = close, title = { Text(title, maxLines = 3, overflow = TextOverflow.Ellipsis) },
        text = { Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()), content = actions) },
        confirmButton = { TextButton(onClick = close) { Text("完成") } })
}

@Composable private fun VoiceMoveDialog(voice: MusicTrack, playlists: List<MusicPlaylist>, busy: Boolean, close: () -> Unit, move: (String?) -> Unit) {
    var selected by remember(voice.id) { mutableStateOf(playlists.firstOrNull { voice.id in it.tracks }?.id) }
    AlertDialog(modifier = Modifier.testTag("voice-move-dialog"), onDismissRequest = { if (!busy) close() }, title = { Text("移动到语音歌单") }, text = {
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
            Text("每条语音归入一份语音歌单，也可以保留在未分类。", style = MaterialTheme.typography.bodySmall)
            (listOf(null to "未分类") + playlists.map { it.id to it.name }).forEach { (id, name) ->
                Row(Modifier.fillMaxWidth().combinedClickable(enabled = !busy, role = Role.RadioButton, onClick = { selected = id })
                    .padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected == id, onClick = null, enabled = !busy)
                    Text(name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }, confirmButton = { TextButton(enabled = !busy, onClick = { move(selected) }) { Text(if (busy) "正在移动…" else "移动") } },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("取消") } })
}
