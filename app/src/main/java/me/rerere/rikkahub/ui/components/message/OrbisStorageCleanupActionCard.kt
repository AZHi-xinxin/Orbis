package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Clean
import me.rerere.rikkahub.data.files.TemporaryFileCleanup
import me.rerere.rikkahub.data.files.TemporaryFileKind
import me.rerere.rikkahub.data.files.TemporaryFilePreview
import me.rerere.rikkahub.data.sync.AutoBackupRuntime
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.utils.fileSizeToString

/** Read-only snapshot returned by `orbis_offer_action(kind="quick_fix", fix_kind="safe_storage_cleanup")`. */
internal data class OrbisSafeStorageCleanupSummary(
    val totalCount: Int,
    val totalBytes: Long,
    val byKindCount: Map<TemporaryFileKind, Int>,
    val byKindBytes: Map<TemporaryFileKind, Long>,
)

internal fun summarizeTemporaryFilePreview(preview: TemporaryFilePreview): OrbisSafeStorageCleanupSummary {
    val byCount = linkedMapOf<TemporaryFileKind, Int>()
    val byBytes = linkedMapOf<TemporaryFileKind, Long>()
    for (kind in TemporaryFileKind.entries) {
        val set = setOf(kind)
        byCount[kind] = preview.count(set)
        byBytes[kind] = preview.bytes(set)
    }
    return OrbisSafeStorageCleanupSummary(
        totalCount = preview.candidates.size,
        totalBytes = preview.candidates.sumOf { it.stamp.size },
        byKindCount = byCount,
        byKindBytes = byBytes,
    )
}

internal fun temporaryFileKindWireKey(kind: TemporaryFileKind): String = when (kind) {
    TemporaryFileKind.BACKUP_TRANSFER -> "backup_transfer"
    TemporaryFileKind.STAGING_DIRECTORY -> "staging_directory"
    TemporaryFileKind.ORPHAN_LOCAL_BACKUP -> "orphan_local_backup"
    TemporaryFileKind.DUPLICATE_REPAIR -> "duplicate_repair"
}

internal fun temporaryFileKindLabel(kind: TemporaryFileKind): String = when (kind) {
    TemporaryFileKind.BACKUP_TRANSFER -> "备份与导入临时文件"
    TemporaryFileKind.STAGING_DIRECTORY -> "中断残留的打包临时目录"
    TemporaryFileKind.ORPHAN_LOCAL_BACKUP -> "未完成的孤立本机存档"
    TemporaryFileKind.DUPLICATE_REPAIR -> "重复的旧修复备份"
}

internal fun temporaryFileKindDetail(kind: TemporaryFileKind, count: Int, bytes: Long): String = when (kind) {
    TemporaryFileKind.STAGING_DIRECTORY -> "$count 个目录 · ${bytes.fileSizeToString()}"
    TemporaryFileKind.ORPHAN_LOCAL_BACKUP -> "$count 个残留 · ${bytes.fileSizeToString()}（无完成标记，不删正式存档）"
    TemporaryFileKind.DUPLICATE_REPAIR -> "$count 个 · ${bytes.fileSizeToString()}（每组至少保留一份）"
    TemporaryFileKind.BACKUP_TRANSFER -> "$count 个 · ${bytes.fileSizeToString()}"
}

/**
 * Dedicated foolproof one-tap safe storage cleanup card rendered directly inside chat.
 *
 * Security & UX invariants:
 * - Strictly driven by live host [TemporaryFileCleanup.scan]; never trusts AI prose or paths.
 * - Pre-checks all 4 strictly safe aged (`>= 24h`) categories by default so confused users only
 *   need a single tap on 「一键安全清理」 to free gigabytes of stale backup/staging residue.
 * - Never touches chat history, memories, avatars, wallpapers, completed auto-backups, or workspaces.
 * - Respects [AutoBackupRuntime.status.value.busy] via [TemporaryFileCleanup.canClean] and only
 *   deletes the exact verified preview snapshot.
 */
@Composable
internal fun OrbisStorageCleanupActionCard(
    card: OrbisActionCardData,
    onOpenStorageDetail: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    val appContext = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val cleanup = remember(appContext) {
        TemporaryFileCleanup(
            cacheDirectory = appContext.cacheDir,
            canClean = { !AutoBackupRuntime.status.value.busy },
            noBackupDirectory = appContext.noBackupFilesDir,
        )
    }

    var preview by remember(cleanup) { mutableStateOf<TemporaryFilePreview?>(null) }
    var scanning by remember(cleanup) { mutableStateOf(true) }
    var cleaning by remember(cleanup) { mutableStateOf(false) }
    var scanRevision by remember(cleanup) { mutableIntStateOf(0) }
    var selected by remember(cleanup) { mutableStateOf(TemporaryFileKind.entries.toSet()) }
    var feedback by remember(card.id) { mutableStateOf<String?>(null) }
    var feedbackIsError by remember(card.id) { mutableStateOf(false) }

    LaunchedEffect(cleanup, scanRevision) {
        scanning = true
        try {
            preview = withContext(Dispatchers.IO) {
                cleanup.scan { coroutineContext.ensureActive() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            preview = null
            feedbackIsError = true
            feedback = "扫描临时目录失败，未删除任何文件；可稍后重新扫描或前往空间明细页查看。"
        } finally {
            scanning = false
        }
    }

    val currentPreview = preview
    val totalCount = currentPreview?.candidates?.size ?: 0
    val selectedCount = currentPreview?.count(selected) ?: 0
    val selectedBytes = currentPreview?.bytes(selected) ?: 0L
    val nonZeroKinds = remember(currentPreview) {
        if (currentPreview == null) emptyList()
        else TemporaryFileKind.entries.filter { currentPreview.count(setOf(it)) > 0 }
    }
    val isClean = !scanning && currentPreview != null && totalCount == 0
    val statusChipText = when {
        cleaning -> "清理中…"
        scanning -> "扫描中…"
        currentPreview == null -> "扫描未完成"
        totalCount == 0 -> "已很干净"
        selectedCount > 0 -> "可释放约 ${selectedBytes.fileSizeToString()}"
        else -> "未勾选清理项"
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("orbis-action-card-storage-cleanup"),
        shape = RoundedCornerShape(16.dp),
        color = colors.panel.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.78f)),
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 13.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = (if (isClean) colors.accent else colors.indigo).copy(alpha = 0.14f),
                ) {
                    Icon(
                        imageVector = HugeIcons.Clean,
                        contentDescription = null,
                        tint = if (isClean) colors.accent else colors.indigo,
                        modifier = Modifier.padding(6.dp).size(16.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "安全自清理 · 空间瘦身",
                            color = colors.indigo,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (isClean) colors.accent.copy(alpha = 0.16f) else colors.star.copy(alpha = 0.20f),
                        ) {
                            Text(
                                text = statusChipText,
                                color = if (isClean) colors.accent else colors.indigo,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                            )
                        }
                    }
                    Text(
                        text = "一键安全清理空间",
                        color = colors.ink,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Text(
                text = "已默认全选所有可安全清理的 24 小时前临时与中断残留；聊天记录、记忆、头像壁纸、正式自动存档和 AI 工作区绝对不会删除。",
                color = colors.mutedInk,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )

            if (scanning) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = colors.indigo,
                        trackColor = colors.border.copy(alpha = 0.4f),
                    )
                    Text(
                        text = "正在扫描超过 24 小时的临时备份与中断残留…",
                        color = colors.mutedInk,
                        fontSize = 11.sp,
                    )
                }
            } else if (currentPreview != null) {
                if (nonZeroKinds.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = colors.tintedPanel.copy(alpha = 0.72f),
                        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.55f)),
                    ) {
                        Text(
                            text = "安全自清理区当前没有可释放的旧临时文件或中断残留。若仍觉得占用偏大，可点「查看空间明细」检查聊天附件、正式自动存档或 AI 工作区。",
                            color = colors.mutedInk,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                } else {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.tintedPanel.copy(alpha = 0.65f),
                        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.55f)),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            nonZeroKinds.forEach { kind ->
                                val kinds = setOf(kind)
                                val kindCount = currentPreview.count(kinds)
                                val kindBytes = currentPreview.bytes(kinds)
                                val checked = kind in selected
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(enabled = !cleaning) {
                                            selected = if (checked) selected - kind else selected + kind
                                        }
                                        .padding(vertical = 3.dp, horizontal = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        enabled = !cleaning,
                                        onCheckedChange = { nextChecked ->
                                            selected = if (nextChecked) selected + kind else selected - kind
                                        },
                                        colors = CheckboxDefaults.colors(
                                            checkedColor = colors.indigo,
                                            uncheckedColor = colors.mutedInk,
                                            checkmarkColor = colors.onIndigo,
                                        ),
                                        modifier = Modifier.size(32.dp).testTag("storage-card-${kind.name}"),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = temporaryFileKindLabel(kind),
                                            color = colors.ink,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = temporaryFileKindDetail(kind, kindCount, kindBytes),
                                            color = colors.mutedInk,
                                            fontSize = 11.sp,
                                            lineHeight = 14.sp,
                                        )
                                    }
                                }
                            }
                            val zeroCategories = TemporaryFileKind.entries.size - nonZeroKinds.size
                            Text(
                                text = buildString {
                                    append("已勾选 $selectedCount 项，预计释放约 ${selectedBytes.fileSizeToString()}")
                                    if (zeroCategories > 0) append("（其余 $zeroCategories 类安全项当前无残留）")
                                },
                                color = colors.indigo,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(start = 6.dp, top = 4.dp, bottom = 2.dp),
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    enabled = !cleaning && !scanning && (isClean || currentPreview == null || selectedCount > 0),
                    onClick = {
                        feedback = null
                        feedbackIsError = false
                        val snap = currentPreview
                        if (snap == null || snap.candidates.isEmpty()) {
                            scanRevision++
                            return@Button
                        }
                        val chosen = selected.toSet()
                        if (snap.count(chosen) <= 0) return@Button
                        cleaning = true
                        scope.launch {
                            try {
                                val receipt = withContext(Dispatchers.IO) {
                                    cleanup.clean(snap, chosen) { coroutineContext.ensureActive() }
                                }
                                feedbackIsError = false
                                feedback = buildString {
                                    append("已安全清理 ${receipt.deleted} 项，释放约 ${receipt.bytes.fileSizeToString()}。")
                                    when {
                                        receipt.backupBusy -> append("当前正在自动备份，为防冲突已跳过剩余文件，请稍后再试。")
                                        receipt.skipped > 0 -> append("另有 ${receipt.skipped} 项已变化或无法删除，已安全跳过。")
                                        else -> append("聊天记录、正式存档与其余文件全部完好。")
                                    }
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                feedbackIsError = true
                                feedback = "清理已暂停，未处理文件保持原样；请点重新扫描后重试。"
                            } finally {
                                cleaning = false
                                scanRevision++
                            }
                        }
                    },
                    shape = RoundedCornerShape(11.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 7.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isClean) colors.accent else colors.indigo,
                        contentColor = if (isClean) colors.onAccent else colors.onIndigo,
                    ),
                    modifier = Modifier.heightIn(min = 36.dp).testTag("orbis-action-card-primary"),
                ) {
                    Text(
                        text = when {
                            cleaning -> "正在安全清理…"
                            scanning -> "正在扫描…"
                            currentPreview == null || totalCount == 0 -> "重新扫描"
                            selectedCount > 0 -> "一键清理（约 ${selectedBytes.fileSizeToString()}）"
                            else -> "请先勾选清理项"
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    if (!cleaning && !scanning && selectedCount > 0) {
                        Spacer(Modifier.width(4.dp))
                        Icon(HugeIcons.ArrowRight01, contentDescription = null, modifier = Modifier.size(14.dp))
                    }
                }

                OutlinedButton(
                    enabled = !cleaning,
                    onClick = onOpenStorageDetail,
                    shape = RoundedCornerShape(11.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                    border = BorderStroke(1.dp, colors.border),
                    modifier = Modifier.heightIn(min = 36.dp).testTag("orbis-action-card-secondary"),
                ) {
                    Text("查看空间明细", fontSize = 12.sp, color = colors.ink)
                }
            }

            feedback?.takeIf { it.isNotBlank() }?.let { msg ->
                Text(
                    text = msg,
                    color = if (feedbackIsError) colors.indigo else colors.accent,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    modifier = Modifier.testTag("orbis-action-card-feedback"),
                )
            }
        }
    }
}
