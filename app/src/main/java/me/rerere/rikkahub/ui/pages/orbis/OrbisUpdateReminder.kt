package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.update.OrbisPublishedRelease
import me.rerere.rikkahub.data.update.OrbisUpdateService
import me.rerere.rikkahub.data.update.StUpdateCheck
import me.rerere.rikkahub.data.update.StUpdateService

/** Both services throttle across app restarts. Failed checks never interrupt ordinary chat. */
@Composable
internal fun OrbisUpdateReminder(
    enabled: Boolean,
    providers: List<ProviderSetting> = emptyList(),
) {
    val context = LocalContext.current.applicationContext
    val stService = remember(context) { StUpdateService(context) }
    var pendingOrbis by remember { mutableStateOf<OrbisPublishedRelease?>(null) }
    var pendingSt by remember { mutableStateOf<StUpdateCheck?>(null) }
    var openFullDialogForSt by remember { mutableStateOf(false) }

    LaunchedEffect(enabled) {
        if (enabled) {
            try {
                val result = OrbisUpdateService(context).check()
                if (result.updateAvailable) pendingOrbis = result.latest
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                /* Manual retry remains in settings. */
            }
        }
    }

    LaunchedEffect(enabled, providers.isNotEmpty()) {
        if (enabled && providers.isNotEmpty()) {
            try {
                val stResult = stService.check(providers = providers, force = false)
                val tag = stResult.latest?.tag
                if (stResult.updateAvailable && tag != null && !stService.isDismissed(tag)) {
                    pendingSt = stResult
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                /* ST version check is best-effort and never interrupts chat. */
            }
        }
    }

    if (!enabled) return

    when {
        pendingOrbis != null || openFullDialogForSt -> {
            OrbisUpdateDialog(
                onDismiss = {
                    pendingOrbis = null
                    pendingSt = null
                    openFullDialogForSt = false
                },
                initialRelease = pendingOrbis,
                providers = providers,
                initialStCheck = pendingSt,
            )
        }
        pendingSt != null -> {
            val st = pendingSt!!
            val latest = st.latest ?: return
            val summary = st.outdatedInstances.joinToString("、") { "${it.providerName}（${it.displayVersion}）" }
            AlertDialog(
                onDismissRequest = { pendingSt = null },
                title = { Text("StillerBrain（ST）有新版本") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("检测到已连接的 ST（$summary）可更新到 ${latest.tag}。")
                        latest.body?.trim()?.takeIf { it.isNotEmpty() }?.let { notes ->
                            Text(notes.take(280), style = MaterialTheme.typography.bodySmall)
                        }
                        if (st.hasLegacyOutdated) {
                            Text("1.0.2 及更早版本需先手动替换一次源码升级，之后即可直接一键更新。", style = MaterialTheme.typography.bodySmall)
                        } else {
                            Text("电脑可双击「一键更新ST.bat」，手机 Termux 可运行 install_phone.py update --execute。", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        openFullDialogForSt = true
                    }) { Text("查看更新方式") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        stService.dismissReminder(latest.tag)
                        pendingSt = null
                    }) { Text("不再提醒此版本") }
                },
            )
        }
    }
}
