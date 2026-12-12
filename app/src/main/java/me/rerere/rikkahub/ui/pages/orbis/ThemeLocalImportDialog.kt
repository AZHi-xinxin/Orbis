package me.rerere.rikkahub.ui.pages.orbis

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.market.CreationLocalLibrary
import me.rerere.rikkahub.data.orbis.market.creationSha
import me.rerere.rikkahub.data.orbis.theme.*
import org.koin.compose.koinInject
import java.io.File

/** Both entry points share this local-only flow. The owner is captured when the dialog opens. */
@Composable internal fun ThemeLocalImportDialog(owner: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val settings: SettingsStore = koinInject()
    val fixedOwner = remember { owner }
    val themes = remember(fixedOwner) { fixedOwner?.let { openThemes(context, it) } }
    val ownerLabel = remember(fixedOwner) {
        settings.settingsFlow.value.assistants.firstOrNull { it.id.toString() == fixedOwner }?.name?.ifBlank { "当前 AI" }
    }
    var text by remember { mutableStateOf("") }
    var file by remember { mutableStateOf<LocalThemeFile?>(null) }
    var assets by remember { mutableStateOf(emptyMap<String, String>()) }
    var session by remember { mutableStateOf<LocalThemeDesignImport?>(null) }
    var busy by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var applied by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var exportNotice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun requireOwner() {
        check(fixedOwner != null && !settings.settingsFlow.value.init &&
            settings.settingsFlow.value.assistants.any { it.id.toString() == fixedOwner }) { "theme_import_owner_missing" }
    }
    fun inspect(read: () -> ByteArray) {
        if (busy) return
        busy = true; error = null; file = null; session = null; assets = emptyMap(); saved = false; applied = false
        scope.launch {
            try {
                val inspected = withContext(Dispatchers.IO) {
                    val parsed = parseLocalThemeFile(read())
                    val previews = if (parsed is LocalThemeFile.Design) {
                        requireOwner()
                        val images = localThemePreviewAssets(parsed, checkNotNull(themes))
                        val root = File(context.cacheDir.canonicalFile, "theme-local-preview")
                        check(root.canonicalFile == root.absoluteFile && (root.isDirectory || root.mkdirs()))
                        images.mapValues { (name, bytes) ->
                            val path = File(root, name)
                            check(path.canonicalFile == path.absoluteFile)
                            // Names are validated content hashes. Never trust a stale preview file.
                            if (!path.isFile || creationSha(path.readBytes()) != creationSha(bytes)) path.writeBytes(bytes)
                            path.toURI().toString()
                        }
                    } else emptyMap()
                    parsed to previews
                }
                file = inspected.first; assets = inspected.second
                session = (inspected.first as? LocalThemeFile.Design)?.let { design ->
                    LocalThemeDesignImport(design, checkNotNull(themes)) { CreationLocalLibrary(context, checkNotNull(fixedOwner)) }
                }
                saved = false; applied = false
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { error = localThemeImportError(failure) }
            finally { busy = false }
        }
    }
    fun save(apply: Boolean) {
        val reviewed = file ?: return
        if (busy) return
        busy = true; error = null
        scope.launch {
            try {
                // Complete this short explicit local commit even if the page is closed meanwhile.
                withContext(NonCancellable + Dispatchers.IO) {
                    when (reviewed) {
                        is LocalThemeFile.Palette -> check(settings.update { latest -> latest.withImportedPalette(reviewed.theme, apply) }) { "theme_import_save_failed" }
                        is LocalThemeFile.Design -> { requireOwner(); checkNotNull(session).save() }
                    }
                }
                saved = true
                if (apply && reviewed is LocalThemeFile.Design) {
                    withContext(NonCancellable + Dispatchers.IO) { requireOwner(); checkNotNull(session).apply() }
                }
                applied = apply
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { error = localThemeImportError(failure) }
            finally { busy = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) inspect { context.contentResolver.openInputStream(uri)?.use(::readLocalThemeFile) ?: error("theme_import_read_failed") }
    }
    val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            busy = true; exportNotice = null
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        context.assets.open(THEME_AUTHORING_KIT_ASSET).use { input ->
                            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { output ->
                                exportThemeAuthoringKit(input, output)
                            }
                        }
                    }
                    exportNotice = "已导出指南与示例 ZIP，可发给外部 AI 参考；没有更换主题。"
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { exportNotice = "未能完整导出，请重新选择保存位置；主题与设置未改变。" }
                finally { busy = false }
            }
        }
    }
    ThemeLocalImportContent(
        text = text, onText = { text = it; file = null; session = null; assets = emptyMap(); saved = false; applied = false; error = null },
        reviewed = file, assets = assets, ownerLabel = ownerLabel, busy = busy, saved = saved, applied = applied, error = error,
        onFile = { picker.launch(arrayOf("application/json", "application/zip", "application/x-zip-compressed", "text/plain", "application/octet-stream")) },
        onInspect = { inspect { text.toByteArray(Charsets.UTF_8) } }, onSave = ::save,
        onDismiss = { if (!busy) onDismiss() },
        onExport = {
            if (!busy) try { exportPicker.launch(THEME_AUTHORING_KIT_FILENAME) }
            catch (_: Exception) { exportNotice = "未能打开保存窗口，请稍后重试；主题与设置未改变。" }
        }, exportNotice = exportNotice,
    )
}

@Composable internal fun ThemeLocalImportContent(
    text: String, onText: (String) -> Unit, reviewed: LocalThemeFile?, assets: Map<String, String> = emptyMap(),
    ownerLabel: String?, busy: Boolean, saved: Boolean, applied: Boolean, error: String?,
    onFile: () -> Unit, onInspect: () -> Unit, onSave: (Boolean) -> Unit, onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onExport: (() -> Unit)? = null, exportNotice: String? = null,
) {
    Dialog(onDismissRequest = { if (!busy) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier.fillMaxWidth().padding(12.dp).heightIn(max = 760.dp), shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("导入本机主题", style = MaterialTheme.typography.titleLarge)
                Text("支持设置色盘 JSON、工作室主题 JSON、带图片的 Orbis 主题 ZIP。只保存到本机，不上传市场。")
                if (onExport != null) {
                    OutlinedButton(
                        onClick = onExport,
                        enabled = !busy,
                        colors = orbisTonalButtonColors(),
                        border = orbisTonalButtonBorder(enabled = !busy),
                        modifier = Modifier.fillMaxWidth().testTag("theme-local-export-guide"),
                    ) {
                        Text("导出主题制作指南与示例")
                    }
                    Text("离线 ZIP 含制作指南、三份示例和可编辑源文件，可给外部 AI 参考，再把做好的主题导入这里。")
                }
                exportNotice?.let { msg ->
                    val failed = msg.contains("失败") || msg.contains("未能") || msg.contains("未保存")
                    OrbisActionDetailCallout(
                        state = if (failed) OrbisActionState.Failure(detail = msg) else OrbisActionState.Success(detail = msg),
                        modifier = Modifier.testTag("theme-local-export-notice"),
                    )
                }
                OutlinedButton(
                    onClick = onFile,
                    enabled = !busy && !saved,
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = !busy && !saved),
                    modifier = Modifier.fillMaxWidth().testTag("theme-local-pick"),
                ) { Text("选择 JSON / ZIP 文件") }
                OutlinedTextField(text, onText, label = { Text("或粘贴主题 JSON") }, minLines = 3, maxLines = 6,
                    enabled = !busy && !saved, modifier = Modifier.fillMaxWidth().testTag("theme-local-json"))
                OutlinedButton(
                    onClick = onInspect,
                    enabled = !busy && !saved && text.isNotBlank(),
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = !busy && !saved && text.isNotBlank()),
                    modifier = Modifier.fillMaxWidth().testTag("theme-local-inspect"),
                ) { Text("检查并预览") }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("theme-local-error")) }
                when (reviewed) {
                    is LocalThemeFile.Palette -> {
                        Text("设置色盘 · ${reviewed.theme.name}", style = MaterialTheme.typography.titleMedium)
                        Text("应用后改变全局界面色盘；不会替换助手的气泡设计、背景图片或模型设置。")
                        val palette = reviewed.theme.generateColorScheme(false)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(palette.primary, palette.secondary, palette.tertiary, palette.surface).forEach {
                                Box(Modifier.weight(1f).height(44.dp).background(it, MaterialTheme.shapes.small))
                            }
                        }
                    }
                    is LocalThemeFile.Design -> {
                        Text("工作室主题 · ${reviewed.body.name}", style = MaterialTheme.typography.titleMedium)
                        Text("保存给：${ownerLabel ?: "原来选择的 AI"} · ${reviewed.body.assets.size} 张图片。其他 AI 和全局色盘保持。")
                        ThemeChatPreview(reviewed.body, image = reviewed.body.background.asset?.let(assets::get), assets = assets, animate = false, compact = true)
                        reviewed.archive?.manifest?.let { Text("来源：${it.provenance.source}\n许可：${it.license}${if (it.attribution.isBlank()) "" else "\n署名：${it.attribution}"}") }
                    }
                    null -> Unit
                }
                if (saved) OrbisActionDetailCallout(
                    state = OrbisActionState.Success(detail = if (applied) "已保存并应用。" else "已保存到本机，尚未应用。"),
                    modifier = Modifier.testTag("theme-local-saved"),
                )
                if (reviewed != null && !applied) {
                    if (!saved) OutlinedButton(
                        onClick = { onSave(false) },
                        enabled = !busy,
                        colors = orbisTonalButtonColors(),
                        border = orbisTonalButtonBorder(enabled = !busy),
                        modifier = Modifier.fillMaxWidth().testTag("theme-local-save"),
                    ) { Text("仅保存，不更换外观") }
                    Button(onClick = { onSave(true) }, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("theme-local-apply")) { Text(if (saved) "应用已保存的主题" else "保存并应用") }
                }
                TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("theme-local-close")) { Text(if (saved) "完成" else "取消") }
            }
        }
    }
}
