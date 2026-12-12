package me.rerere.rikkahub.service

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import kotlin.uuid.Uuid

/** 后台悬浮窗要显示的会话，[expanded] 为 true 时展开为顶部快速回复面板，否则收起为侧边 AI 头像球。 */
data class OrbisFloatingChatWindow(val conversationId: Uuid, val expanded: Boolean)

/**
 * 决定 Orbis 后台悬浮窗显示哪个会话、是否展开，不直接操作 Android 窗口。
 *
 * 仅在开关打开且应用切到后台时工作：
 * - 切到后台时正在生成的会话，以及在后台新开始生成的会话成为目标；
 * - 生成结束后继续保留显示，方便直接查看结果、审批工具或快速回复；
 * - 用户手动关闭后，等待下一轮新开始生成的会话；
 * - 回到 Orbis 前台时全部重置，避免在应用内已读完的回复切出后再次弹出。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OrbisFloatingChatTracker(
    appScope: AppScope,
    lazyChatService: Lazy<ChatService>,
    settingsStore: SettingsStore,
) {
    private val chatService by lazyChatService

    // 进程刚拉起时默认视为前台，避免冷启动或后台静默组件拉起空浮窗
    private val isForeground = MutableStateFlow(true)
    private val actions = MutableSharedFlow<Action>(extraBufferCapacity = 8)

    val window: StateFlow<OrbisFloatingChatWindow?> = combine(
        settingsStore.settingsFlow.map { it.displaySetting.enableFloatingChatWindow },
        isForeground,
    ) { enabled, foreground -> enabled && !foreground }
        .distinctUntilChanged()
        .flatMapLatest { active -> if (active) trackInBackground() else flowOf(null) }
        .stateIn(appScope, SharingStarted.Eagerly, null)

    init {
        appScope.launch(Dispatchers.Main.immediate) {
            val lifecycle = ProcessLifecycleOwner.get().lifecycle
            isForeground.value = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_START -> isForeground.value = true
                        Lifecycle.Event.ON_STOP -> isForeground.value = false
                        else -> Unit
                    }
                }
            )
        }
        // 悬浮窗显示期间持有目标会话引用，避免页面离开后会话在后台被提前回收
        appScope.launch {
            window.map { it?.conversationId }.distinctUntilChanged().collectLatest { id ->
                if (id == null) return@collectLatest
                chatService.addConversationReference(id)
                try {
                    awaitCancellation()
                } finally {
                    chatService.removeConversationReference(id)
                }
            }
        }
    }

    fun expand() {
        actions.tryEmit(Action.Expand)
    }

    fun collapse() {
        actions.tryEmit(Action.Collapse)
    }

    fun dismiss() {
        actions.tryEmit(Action.Dismiss)
    }

    private fun trackInBackground(): Flow<OrbisFloatingChatWindow?> =
        merge(chatService.getConversationJobs().map { Action.JobsChanged(it.keys) }, actions)
            .scan(TrackingState()) { state, action -> state.reduce(action) }
            .map { it.window }

    internal sealed interface Action {
        data class JobsChanged(val running: Set<Uuid>) : Action
        data object Expand : Action
        data object Collapse : Action
        data object Dismiss : Action
    }

    internal data class TrackingState(
        val running: Set<Uuid> = emptySet(),
        val target: Uuid? = null,
        val expanded: Boolean = false,
    ) {
        val window: OrbisFloatingChatWindow?
            get() = target?.let { OrbisFloatingChatWindow(it, expanded) }

        fun reduce(action: Action): TrackingState = when (action) {
            is Action.JobsChanged -> {
                val started = (action.running - running).lastOrNull()
                copy(
                    running = action.running,
                    target = started ?: target,
                )
            }

            Action.Expand -> copy(expanded = target != null)
            Action.Collapse -> copy(expanded = false)
            Action.Dismiss -> copy(target = null, expanded = false)
        }
    }
}
