package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.setting.OrbisSettingsScaffold
import me.rerere.rikkahub.ui.pages.setting.OrbisSettingsTopBar
import org.koin.compose.koinInject

/** Full-screen entry for Appearance DIY reached from Beidou navigation search. */
@Composable
fun OrbisAppearancePage(
    assistantId: String? = null,
    initialSection: String? = null,
) {
    val navigator = LocalNavController.current
    val toaster = LocalToaster.current
    val settingsStore = koinInject<SettingsStore>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val assistant = orbisSettingsAssistant(settings, assistantId)

    OrbisSettingsScaffold(
        topBar = {
            OrbisSettingsTopBar(
                title = { Text("自定义美化") },
                subtitle = {
                    Text(
                        assistant?.name?.ifBlank { "当前 AI" }
                            ?: if (settings.init) "正在读取配置…" else "全局外观与主题设置"
                    )
                },
                navigationIcon = { BackButton() },
            )
        }
    ) { padding ->
        OrbisAppearancePanel(
            displaySetting = settings.displaySetting,
            assistant = assistant,
            onUpdateDisplay = { transform ->
                if (settings.init) return@OrbisAppearancePanel
                scope.launch {
                    try {
                        settingsStore.update { latest ->
                            if (latest.init) latest else latest.copy(displaySetting = transform(latest.displaySetting))
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        toaster.show("外观设置未保存，请稍后重试。", type = ToastType.Error)
                    }
                }
            },
            onUpdateUserNickname = { nickname ->
                scope.launch {
                    try {
                        settingsStore.updateUserNickname(nickname)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: IllegalArgumentException) {
                        toaster.show("昵称最多 80 个字符，且不能包含换行或控制字符。", type = ToastType.Error)
                    } catch (_: Exception) {
                        toaster.show("昵称未保存，请稍后重试。", type = ToastType.Error)
                    }
                }
            },
            onUpdateHostUserAddress = { address ->
                scope.launch {
                    try {
                        settingsStore.updateHostUserAddress(address)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: IllegalArgumentException) {
                        toaster.show("系统注入称呼最多 80 个字，且不能包含换行或控制字符。", type = ToastType.Error)
                    } catch (_: Exception) {
                        toaster.show("称呼未保存，请稍后重试。", type = ToastType.Error)
                    }
                }
            },
            onUpdateAssistantAvatar = { avatar ->
                val targetId = assistant?.id ?: return@OrbisAppearancePanel
                scope.launch {
                    try {
                        settingsStore.update { latest ->
                            if (latest.init) latest else latest.copy(
                                assistants = latest.assistants.map { item ->
                                    if (item.id == targetId) item.copy(avatar = avatar, useAssistantAvatar = true) else item
                                }
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        toaster.show("头像未保存，请稍后重试。", type = ToastType.Error)
                    }
                }
            },
            onNavigate = { navigator.navigate(it) },
            onBack = { navigator.popBackStack() },
            embedded = false,
            showDoneButton = false,
            initialSection = initialSection,
            modifier = Modifier.fillMaxSize().padding(padding),
        )
    }
}
