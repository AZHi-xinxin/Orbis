package me.rerere.rikkahub.ui.components.message

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.SecurityCheck
import me.rerere.rikkahub.data.ai.tools.describeApkBlockers
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.workspace.WorkspaceApkInspectionReport
import me.rerere.rikkahub.data.orbis.workspace.WorkspaceApkInspector
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.compose.koinInject
import java.io.File
import java.util.Locale

internal enum class ApkPermissionBadgeTone {
    HIGH_RISK,
    CUSTOM_ONLY,
    SAFE_OR_NORMAL,
}

internal data class ApkPermissionBadgeSummary(
    val text: String,
    val tone: ApkPermissionBadgeTone,
)

internal fun summarizeApkPermissionBadge(
    permissions: List<OrbisApkPermissionBadge>,
): ApkPermissionBadgeSummary {
    val highRiskCount = permissions.count { it.risk == "high" }
    val normalRiskCount = permissions.count { it.risk == "normal" }
    val customRiskCount = permissions.size - highRiskCount - normalRiskCount
    return when {
        highRiskCount > 0 -> ApkPermissionBadgeSummary(
            text = "含 $highRiskCount 项高敏权限",
            tone = ApkPermissionBadgeTone.HIGH_RISK,
        )
        customRiskCount > 0 && normalRiskCount > 0 -> ApkPermissionBadgeSummary(
            text = "含 $customRiskCount 项自定义 · $normalRiskCount 项常规权限",
            tone = ApkPermissionBadgeTone.CUSTOM_ONLY,
        )
        customRiskCount > 0 -> ApkPermissionBadgeSummary(
            text = "含 $customRiskCount 项自定义权限",
            tone = ApkPermissionBadgeTone.CUSTOM_ONLY,
        )
        permissions.isEmpty() -> ApkPermissionBadgeSummary(
            text = "零系统权限",
            tone = ApkPermissionBadgeTone.SAFE_OR_NORMAL,
        )
        else -> ApkPermissionBadgeSummary(
            text = "$normalRiskCount 项常规权限",
            tone = ApkPermissionBadgeTone.SAFE_OR_NORMAL,
        )
    }
}

internal fun formatApkSizeBrief(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

/**
 * Pure TOCTOU re-verification executed right when the human taps Install:
 * re-inspects the live APK on disk and requires exact SHA-256 + package-name match and full eligibility.
 */
internal fun verifyApkBeforeSystemInstall(
    file: File,
    expectedSha256: String,
    expectedPackageName: String,
): Result<WorkspaceApkInspectionReport> = runCatching {
    val fresh = WorkspaceApkInspector.inspect(file)
    check(fresh.installEligible) { describeApkBlockers(fresh.blockers) }
    check(fresh.sha256.equals(expectedSha256, ignoreCase = true)) {
        "安装包文件已变更（SHA-256 校验不一致），为防篡改已中止，请让 AI 重新核验并生成新安装卡。"
    }
    check(fresh.packageName == expectedPackageName) {
        "安装包包名与审查卡不一致，已中止安装。"
    }
    fresh
}

private fun stageVerifiedApkForInstaller(context: Context, verifiedFile: File, sha256: String): File {
    val stageDir = File(context.cacheDir, "orbis-apk-install").apply { mkdirs() }
    stageDir.listFiles()?.forEach { old ->
        if (old.isFile && System.currentTimeMillis() - old.lastModified() > 15 * 60 * 1000L) {
            runCatching { old.delete() }
        }
    }
    val safeStem = verifiedFile.nameWithoutExtension
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
        .take(32)
        .ifBlank { "orbis_app" }
    val target = File(stageDir, "${safeStem}-${sha256.take(8)}.apk")
    val tmp = File(stageDir, "${safeStem}-${sha256.take(8)}.apk.tmp")
    try {
        verifiedFile.inputStream().use { input ->
            tmp.outputStream().use { output -> input.copyTo(output) }
        }
        if (target.exists()) target.delete()
        check(tmp.renameTo(target)) { "暂存安装包失败，请重试。" }
    } catch (e: Exception) {
        runCatching { tmp.delete() }
        throw e
    }
    return target
}

@Composable
internal fun OrbisApkInstallActionCard(
    card: OrbisActionCardData,
    activeAssistant: Assistant,
    ownerId: String,
    onOpenWorkspace: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OrbisTheme.colors
    val context = LocalContext.current
    val workspaceRepository = koinInject<WorkspaceRepository>()
    val scope = rememberCoroutineScope()

    var busy by remember(card.id) { mutableStateOf(false) }
    var feedback by remember(card.id) { mutableStateOf<String?>(null) }

    val permissionBadge = remember(card.apkPermissions) {
        summarizeApkPermissionBadge(card.apkPermissions)
    }
    val badgeColor = when (permissionBadge.tone) {
        ApkPermissionBadgeTone.HIGH_RISK -> Color(0xFFB45309)
        ApkPermissionBadgeTone.CUSTOM_ONLY -> Color(0xFF9A3412)
        ApkPermissionBadgeTone.SAFE_OR_NORMAL -> colors.indigo
    }
    val statusChipBg = when (permissionBadge.tone) {
        ApkPermissionBadgeTone.HIGH_RISK -> Color(0xFFFEF3C7)
        ApkPermissionBadgeTone.CUSTOM_ONLY -> Color(0xFFFFEDD5)
        ApkPermissionBadgeTone.SAFE_OR_NORMAL -> colors.indigo.copy(alpha = 0.12f)
    }
    val statusChipTextColor = when (permissionBadge.tone) {
        ApkPermissionBadgeTone.HIGH_RISK -> Color(0xFF92400E)
        ApkPermissionBadgeTone.CUSTOM_ONLY -> Color(0xFF9A3412)
        ApkPermissionBadgeTone.SAFE_OR_NORMAL -> colors.indigo
    }
    val statusText = permissionBadge.text

    fun launchSystemInstall() {
        if (busy) return
        val expectedOwner = card.ownerAssistantId
        val wsId = card.apkWorkspaceId
        val relPath = card.apkPath
        val expectedSha = card.apkSha256
        val expectedPkg = card.apkPackageName
        if (expectedOwner != ownerId || wsId.isNullOrBlank() || activeAssistant.workspaceId?.toString() != wsId) {
            feedback = "该安装卡不属于当前助手或其绑定的工作区，未执行安装。"
            return
        }
        if (relPath.isNullOrBlank() || expectedSha.isNullOrBlank() || expectedPkg.isNullOrBlank()) {
            feedback = "安装卡元数据不完整，请让 AI 重新审查生成。"
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val launched = runCatching { context.startActivity(permIntent) }.isSuccess
            feedback = if (launched) {
                "请先在系统设置中开启「允许 Orbis 安装未知应用」，返回后再点一次安装。"
            } else {
                "无法自动打开系统「安装未知应用」设置页，请手动前往系统设置开启对 Orbis 的安装授权后再点一次安装。"
            }
            return
        }

        busy = true
        feedback = "正在重新核验 SHA-256 与二进制清单…"
        scope.launch {
            try {
                val staged = withContext(Dispatchers.IO) {
                    val normalized = WorkspaceApkInspector.normalizeApkRelativePath(relPath)
                    val apkFile = workspaceRepository.resolveFile(wsId, WorkspaceStorageArea.FILES, normalized)
                    verifyApkBeforeSystemInstall(apkFile, expectedSha, expectedPkg).getOrThrow()
                    stageVerifiedApkForInstaller(context, apkFile, expectedSha)
                }
                val contentUri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    staged,
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(contentUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(installIntent)
                feedback = "已通过 SHA-256 核验并交由 Android 系统安装器，请在系统弹窗确认安装。"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                feedback = e.message?.takeIf { it.isNotBlank() } ?: "核验或拉起系统安装器失败，请确认 APK 文件仍在工作区中。"
            } finally {
                busy = false
            }
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("orbis-apk-install-card"),
        shape = RoundedCornerShape(16.dp),
        color = colors.panel.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.SecurityCheck,
                        contentDescription = null,
                        tint = badgeColor,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = card.badge.ifBlank { "独立 APK · 人工审查安装" },
                        color = badgeColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = statusChipBg,
                ) {
                    Text(
                        text = statusText,
                        color = statusChipTextColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            Text(
                text = card.title,
                color = colors.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = colors.tintedPanel.copy(alpha = 0.72f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = "包名：${card.apkPackageName.orEmpty()}",
                        color = colors.ink,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    val verLabel = buildString {
                        append("版本：v${card.apkVersionName ?: "1.0"}")
                        card.apkVersionCode?.let { append(" ($it)") }
                        card.apkSizeBytes?.let { append(" · ${formatApkSizeBrief(it)}") }
                        if (card.apkSignatureSchemes.isNotEmpty()) {
                            append(" · 签名 ${card.apkSignatureSchemes.joinToString("+")}")
                        }
                    }
                    Text(text = verLabel, color = colors.mutedInk, fontSize = 11.sp)
                    card.apkSha256?.let { sha ->
                        Text(
                            text = "SHA-256：${sha.take(16)}…${sha.takeLast(8)}",
                            color = colors.mutedInk,
                            fontSize = 11.sp,
                        )
                    }
                    if (!card.apkNote.isNullOrBlank()) {
                        Text(
                            text = "说明：${card.apkNote}",
                            color = colors.ink,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "声明的系统权限清单（宿主直接解析自二进制 AndroidManifest）",
                    color = colors.mutedInk,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
                if (card.apkPermissions.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xFFDCFCE7).copy(alpha = 0.85f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "未申请任何系统权限（纯离线本地小应用）",
                            color = Color(0xFF166534),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                } else {
                    card.apkPermissions.forEach { perm ->
                        val isHigh = perm.risk == "high"
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = perm.labelZh,
                                    color = colors.ink,
                                    fontSize = 12.sp,
                                    fontWeight = if (isHigh) FontWeight.SemiBold else FontWeight.Normal,
                                )
                                Text(
                                    text = perm.name,
                                    color = colors.mutedInk,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            val isCustom = perm.risk != "high" && perm.risk != "normal"
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = when {
                                    isHigh -> Color(0xFFFEE2E2)
                                    isCustom -> Color(0xFFFFEDD5)
                                    else -> colors.tintedPanel
                                },
                            ) {
                                Text(
                                    text = when (perm.risk) {
                                        "high" -> "高风险"
                                        "normal" -> "常规"
                                        else -> "自定义"
                                    },
                                    color = when {
                                        isHigh -> Color(0xFF991B1B)
                                        isCustom -> Color(0xFF9A3412)
                                        else -> colors.mutedInk
                                    },
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }

            Text(
                text = card.hint.ifBlank {
                    "仅由你亲手点击才会交由 Android 系统安装器安装；点击时会重新校验 SHA-256 防止篡改，AI 无法静默安装。"
                },
                color = colors.mutedInk,
                fontSize = 11.sp,
                lineHeight = 16.sp,
            )

            feedback?.let { msg ->
                Text(
                    text = msg,
                    color = colors.indigo,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = { launchSystemInstall() },
                    enabled = !busy,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = badgeColor,
                        contentColor = Color.White,
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 38.dp)
                        .testTag("orbis-apk-install-button"),
                ) {
                    Text(
                        text = if (busy) "正在核验…" else card.primaryLabel,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(HugeIcons.ArrowRight01, contentDescription = null, modifier = Modifier.size(15.dp))
                }
                OutlinedButton(
                    onClick = onOpenWorkspace,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier.heightIn(min = 38.dp),
                ) {
                    Text("去工作区", fontSize = 12.sp)
                }
            }
        }
    }
}
