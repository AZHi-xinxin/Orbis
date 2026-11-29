package me.rerere.rikkahub.ui.pages.orbis

import kotlinx.coroutines.CancellationException

internal enum class LauncherHideResult {
    HIDDEN, STOP_NOT_SAVED, HIDE_NOT_SAVED, STOP_SAVED_HIDE_NOT_SAVED;

    val message: String? get() = when (this) {
        HIDDEN -> null
        STOP_NOT_SAVED -> "工具供给设置未保存，入口仍保留，请稍后重试。"
        HIDE_NOT_SAVED -> "入口隐藏未保存，可能已在另一处更新；请重开整理后再试。"
        STOP_SAVED_HIDE_NOT_SAVED -> "相关 AI 工具已停止供给，但入口隐藏未保存。可重新隐藏入口，或在「AI工具目录」恢复供给。"
    }
}

/** Stop first. A later layout failure must never silently restore AI tool supply. */
internal suspend fun persistLauncherHide(
    stopRelatedTools: Boolean,
    stopTools: suspend () -> Boolean,
    hideEntry: suspend () -> Unit,
): LauncherHideResult {
    if (stopRelatedTools) {
        val saved = try { stopTools() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }
        if (!saved) return LauncherHideResult.STOP_NOT_SAVED
    }
    return try {
        hideEntry()
        LauncherHideResult.HIDDEN
    } catch (cancelled: CancellationException) { throw cancelled
    } catch (_: Exception) {
        if (stopRelatedTools) LauncherHideResult.STOP_SAVED_HIDE_NOT_SAVED else LauncherHideResult.HIDE_NOT_SAVED
    }
}
