package me.rerere.rikkahub.ui.pages.orbis.market

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.data.orbis.theme.themeJson

/** Kept outside the signed-in community section: the frozen public collection needs no market account. */
@Composable internal fun OfficialThemeAssetsEntry(owner: String, apiOverride: OfficialThemeAssets? = null) {
    var open by rememberSaveable(owner) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().testTag("official-assets-entry")) {
        Text("官方开源素材 · 79 项")
    }
    if (open) OfficialThemeAssetsPage(owner, close = { open = false }, apiOverride = apiOverride)
}

@Composable internal fun OfficialThemeAssetsPage(owner: String, close: () -> Unit, apiOverride: OfficialThemeAssets? = null) {
    val context = LocalContext.current; val clipboard = LocalClipboardManager.current
    val currentOwner by rememberUpdatedState(owner)
    val api = remember(context, owner, apiOverride) { apiOverride ?: OfficialThemeAssets(context, owner, { currentOwner == owner }) }
    val scope = rememberCoroutineScope()
    var page by rememberSaveable(owner) { mutableIntStateOf(0) }
    var requested by rememberSaveable(owner) { mutableStateOf("") }
    var selected by rememberSaveable(owner) { mutableStateOf("") }
    var data by remember(api) { mutableStateOf<OfficialThemeAssetPage?>(null) }
    var receipt by remember(api) { mutableStateOf<OfficialThemeAssetDownload?>(null) }
    var error by remember(api) { mutableStateOf("") }
    var loading by remember(api) { mutableStateOf(false) }
    var busy by remember(api) { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    fun run(operation: suspend () -> Unit) {
        if (busy) return
        busy = true; error = ""
        scope.launch {
            try { operation() } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { error = officialAssetError(failure) }
            finally { busy = false }
        }
    }
    LaunchedEffect(api, page, reload) {
        loading = true; error = ""; data = null
        try { data = api.page(page) }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { error = officialAssetError(failure) }
        finally { loading = false }
    }
    CreationDialog("官方开源素材", close) {
        Text("SB001–SB079 · 第一辑", fontWeight = FontWeight.Bold)
        Text("先看编号概览，再选择需要的一项。下载会保留原件与许可，保存到当前助手的素材库。")
        OutlinedTextField(requested, { requested = it.take(16) }, Modifier.fillMaxWidth().testTag("official-assets-number"),
            label = { Text("按编号查找，例如 SB075") }, singleLine = true,
            trailingIcon = { TextButton(enabled = !busy && requested.isNotBlank(), onClick = {
                run { val item = api.find(requested); selected = item.displayNumber; page = item.page }
            }) { Text("定位") } })
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(enabled = !loading && !busy && page > 0, onClick = { page-- }) { Text("上一页") }
            Text("第 ${page + 1} / ${data?.pageCount ?: 4} 页", Modifier.padding(vertical = 12.dp))
            TextButton(enabled = !loading && !busy && page + 1 < (data?.pageCount ?: 4), onClick = { page++ }) { Text("下一页") }
            TextButton(enabled = !loading && !busy, onClick = { reload++ }) { Text("重读概览") }
        }
        if (loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        receipt?.let { downloaded ->
            LetterSheet {
                Text("${downloaded.item.displayNumber} 已保存", fontWeight = FontWeight.Bold)
                Text(if (downloaded.item.kind == "vector") "矢量定义已保存到当前助手，可继续编辑或让 AI 用于主题。" else "原图已保存到当前助手图片库。")
                Text("当前主题保持原样。", style = MaterialTheme.typography.bodySmall)
                me.rerere.rikkahub.ui.pages.orbis.OrbisCopyButton(
                    label = if (downloaded.item.kind == "vector") "复制矢量定义" else "复制素材文件名",
                    copiedLabel = "已复制",
                    textProvider = {
                        downloaded.result.assetNames.firstOrNull()
                            ?: downloaded.result.stickers.firstOrNull()?.let { themeJson.encodeToString(it) }.orEmpty()
                    },
                )
            }
        }
        data?.let { current ->
            Text("目录版本：${current.version}", style = MaterialTheme.typography.bodySmall)
            current.previewUri?.let { uri -> AsyncImage(uri, "官方素材第 ${page + 1} 页编号概览",
                Modifier.fillMaxWidth().aspectRatio(current.width.toFloat() / current.height).testTag("official-assets-overview"), contentScale = ContentScale.Fit) }
            if (current.previewUri == null) Text("本页概览暂未读取，可重读概览；下方编号清单仍可使用。")
            current.items.sortedBy { if (it.displayNumber == selected) 0 else 1 }.forEach { item ->
                LetterSheet {
                    Text("${item.displayNumber} · ${item.name}", fontWeight = if (selected == item.displayNumber) FontWeight.Bold else FontWeight.Medium)
                    Text("${if (item.kind == "vector") "原生矢量贴纸" else "图片素材"} · ${item.license}", style = MaterialTheme.typography.bodySmall)
                    Text(item.assetId, style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = !busy, onClick = { run { receipt = api.download(item.displayNumber, current.version) } },
                        modifier = Modifier.testTag("official-assets-download-${item.displayNumber}")) { Text("下载 ${item.displayNumber}") }
                }
            }
        }
    }
}

private fun officialAssetError(failure: Exception): String = when (failure.message) {
    "theme_catalog_asset_missing" -> "没有这个编号，请使用 SB001–SB079。"
    "theme_catalog_hash_mismatch", "theme_catalog_size_mismatch", "theme_catalog_image_invalid" -> "原件校验未通过，未导入。请重新读取所选素材。"
    "theme_catalog_http_failed" -> "素材暂时未能下载，请稍后重试。"
    "creation_memory_budget" -> "当前可用内存不足，请稍后重新下载这一项。"
    else -> "素材未能读取，请重试。已有素材和主题已保留。"
}
