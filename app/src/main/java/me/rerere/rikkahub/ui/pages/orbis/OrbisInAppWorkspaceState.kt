package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

internal fun orbisGameKindTitle(gameKind: String): String = when (gameKind) {
    "tabletop" -> "剧本杀 · 星夜圆桌"
    "undercover" -> "谁是卧底"
    "werewolf" -> "狼人杀"
    "drawguess" -> "你画我猜"
    "heartprison" -> "七席心牢"
    "uno" -> "UNO"
    "mahjong" -> "月下麻将"
    "doudizhu" -> "AI 斗地主"
    else -> "星夜桌游"
}

internal fun orbisGameKindSubtitle(gameKind: String): String = when (gameKind) {
    "tabletop" -> "人机搭档 · 圆桌剧情"
    "undercover" -> "相似的词 · 不同的秘密"
    "werewolf" -> "星夜推理 · 隐藏身份"
    "drawguess" -> "接龙画猜 · 实时互动"
    "heartprison" -> "七席博弈 · 全知观战"
    "uno" -> "缤纷手牌 · 牌桌对战"
    "mahjong" -> "月下麻将 · 四席牌桌"
    "doudizhu" -> "三席博弈 · 原助手对战"
    else -> "正在进行的桌游"
}

internal val ORBIS_FLOATABLE_TABLETOP_KINDS = setOf(
    "tabletop",
    "undercover",
    "werewolf",
    "drawguess",
    "heartprison",
    "uno",
    "mahjong",
    "doudizhu",
)

sealed interface OrbisActiveGameSession {
    val sessionId: String
    val title: String
    val subtitle: String
    val assistantId: String?

    data class Tabletop(
        override val sessionId: String,
        override val assistantId: String,
        val originConversationId: String?,
        val gameKind: String,
        val roomId: String? = null,
        val autoJoinInvite: Boolean = false,
        val launchToken: Long = 0L,
        override val title: String = orbisGameKindTitle(gameKind),
        override val subtitle: String = orbisGameKindSubtitle(gameKind),
    ) : OrbisActiveGameSession

    data class GameSheet(
        override val sessionId: String = SESSION_ID,
        override val assistantId: String? = null,
        val originConversationId: String? = null,
        val initialGameId: String? = null,
        val autoEnableCoPlay: Boolean = false,
        val launchToken: Long = 0L,
        override val title: String = "游戏机",
        override val subtitle: String = "五子棋与 AI 小游戏",
    ) : OrbisActiveGameSession {
        companion object {
            const val SESSION_ID = "arcade:gamesheet"
        }
    }

    data class LocalSoup(
        override val sessionId: String = SESSION_ID,
        override val assistantId: String? = null,
        override val title: String = "海龟汤",
        override val subtitle: String = "本机海龟汤对局",
    ) : OrbisActiveGameSession {
        companion object {
            const val SESSION_ID = "garden:soup"
        }
    }

    data class Encounter(
        override val sessionId: String,
        override val assistantId: String,
        val originConversationId: String?,
        val entryUrl: String = me.rerere.rikkahub.data.orbis.encounter.ENCOUNTER_DEFAULT_ENTRY_URL,
        override val title: String = "相遇",
        override val subtitle: String = "双人原野 · 与当前助手同游",
    ) : OrbisActiveGameSession

    companion object {
        fun tabletopSessionId(assistantId: String, gameKind: String): String =
            "tabletop:$assistantId:$gameKind"

        fun encounterSessionId(assistantId: String): String =
            "encounter:$assistantId"
    }
}

enum class OrbisFloatingPresentation {
    EXPANDED,
    MINIMIZED,
}

enum class OrbisFloatingPickerMode {
    CHAT,
    GAME,
}

sealed interface OrbisFloatingTarget {
    data class Chat(
        val conversationId: String,
        val assistantId: String,
        val title: String,
    ) : OrbisFloatingTarget

    data class Game(
        val sessionId: String,
    ) : OrbisFloatingTarget
}

data class OrbisFloatingWindowGeometry(
    val xDp: Float,
    val yDp: Float,
    val widthDp: Float,
    val heightDp: Float,
)

internal const val ORBIS_FLOATING_MIN_WIDTH_DP = 252f
internal const val ORBIS_FLOATING_MIN_HEIGHT_DP = 290f
internal const val ORBIS_FLOATING_MARGIN_DP = 8f

internal fun defaultFloatingWindowGeometry(
    screenWidthDp: Float,
    screenHeightDp: Float,
    safeTopDp: Float,
    safeBottomDp: Float,
): OrbisFloatingWindowGeometry {
    val usableW = (screenWidthDp - ORBIS_FLOATING_MARGIN_DP * 2).coerceAtLeast(180f)
    val usableH = (screenHeightDp - safeTopDp - safeBottomDp - ORBIS_FLOATING_MARGIN_DP * 2).coerceAtLeast(220f)
    val width = (screenWidthDp * 0.84f).coerceIn(minOf(ORBIS_FLOATING_MIN_WIDTH_DP, usableW), minOf(460f, usableW))
    val height = (usableH * 0.66f).coerceIn(minOf(ORBIS_FLOATING_MIN_HEIGHT_DP, usableH), minOf(640f, usableH))
    val x = ((screenWidthDp - width) * 0.5f).coerceAtLeast(ORBIS_FLOATING_MARGIN_DP)
    val y = (safeTopDp + 24f).coerceAtMost((screenHeightDp - safeBottomDp - height - ORBIS_FLOATING_MARGIN_DP).coerceAtLeast(safeTopDp + ORBIS_FLOATING_MARGIN_DP))
    return OrbisFloatingWindowGeometry(x, y, width, height)
}

internal fun clampFloatingWindowGeometry(
    geometry: OrbisFloatingWindowGeometry,
    screenWidthDp: Float,
    screenHeightDp: Float,
    safeTopDp: Float,
    safeBottomDp: Float,
    imeBottomDp: Float = 0f,
): OrbisFloatingWindowGeometry {
    val maxW = (screenWidthDp - ORBIS_FLOATING_MARGIN_DP * 2).coerceAtLeast(180f)
    val minW = minOf(ORBIS_FLOATING_MIN_WIDTH_DP, maxW)
    val bottomInset = maxOf(safeBottomDp, imeBottomDp)
    val maxH = (screenHeightDp - safeTopDp - bottomInset - ORBIS_FLOATING_MARGIN_DP * 2).coerceAtLeast(210f)
    val minH = minOf(ORBIS_FLOATING_MIN_HEIGHT_DP, maxH)

    val width = geometry.widthDp.coerceIn(minW, maxW)
    val height = geometry.heightDp.coerceIn(minH, maxH)
    val maxX = (screenWidthDp - width - ORBIS_FLOATING_MARGIN_DP).coerceAtLeast(ORBIS_FLOATING_MARGIN_DP)
    val minY = safeTopDp + ORBIS_FLOATING_MARGIN_DP
    val maxY = (screenHeightDp - bottomInset - height - ORBIS_FLOATING_MARGIN_DP).coerceAtLeast(minY)
    return OrbisFloatingWindowGeometry(
        xDp = geometry.xDp.coerceIn(ORBIS_FLOATING_MARGIN_DP, maxX),
        yDp = geometry.yDp.coerceIn(minY, maxY),
        widthDp = width,
        heightDp = height,
    )
}

internal fun resizeFloatingWindowGeometry(
    geometry: OrbisFloatingWindowGeometry,
    deltaWidthDp: Float,
    deltaHeightDp: Float,
    fromLeftEdge: Boolean,
    screenWidthDp: Float,
    screenHeightDp: Float,
    safeTopDp: Float,
    safeBottomDp: Float,
    imeBottomDp: Float = 0f,
): OrbisFloatingWindowGeometry {
    val maxW = (screenWidthDp - ORBIS_FLOATING_MARGIN_DP * 2).coerceAtLeast(180f)
    val minW = minOf(ORBIS_FLOATING_MIN_WIDTH_DP, maxW)
    val bottomInset = maxOf(safeBottomDp, imeBottomDp)
    val maxH = (screenHeightDp - safeTopDp - bottomInset - ORBIS_FLOATING_MARGIN_DP * 2).coerceAtLeast(210f)
    val minH = minOf(ORBIS_FLOATING_MIN_HEIGHT_DP, maxH)

    val nextWidth = (if (fromLeftEdge) geometry.widthDp - deltaWidthDp else geometry.widthDp + deltaWidthDp)
        .coerceIn(minW, maxW)
    val actualWidthDelta = nextWidth - geometry.widthDp
    val nextX = if (fromLeftEdge) geometry.xDp - actualWidthDelta else geometry.xDp
    val nextHeight = (geometry.heightDp + deltaHeightDp).coerceIn(minH, maxH)
    return clampFloatingWindowGeometry(
        geometry = geometry.copy(xDp = nextX, widthDp = nextWidth, heightDp = nextHeight),
        screenWidthDp = screenWidthDp,
        screenHeightDp = screenHeightDp,
        safeTopDp = safeTopDp,
        safeBottomDp = safeBottomDp,
        imeBottomDp = imeBottomDp,
    )
}

internal fun clampMinimizedPillY(
    yDp: Float,
    screenHeightDp: Float,
    safeTopDp: Float,
    safeBottomDp: Float,
    pillHeightDp: Float = 52f,
): Float {
    val minY = safeTopDp + 18f
    val maxY = (screenHeightDp - safeBottomDp - pillHeightDp - 18f).coerceAtLeast(minY)
    return yDp.coerceIn(minY, maxY)
}

@Stable
class OrbisInAppWorkspaceController {
    val mountedGames = mutableStateListOf<OrbisActiveGameSession>()
    var fullscreenGameId by mutableStateOf<String?>(null)
        private set
    var floatingTarget by mutableStateOf<OrbisFloatingTarget?>(null)
        private set
    var floatingPresentation by mutableStateOf(OrbisFloatingPresentation.EXPANDED)
        private set
    var pickerMode by mutableStateOf<OrbisFloatingPickerMode?>(null)
        private set
    var pickerAssistantId by mutableStateOf<String?>(null)
        private set

    var lastFloatingChatId by mutableStateOf<String?>(null)
        private set
    var lastFloatingChatOwnerId by mutableStateOf<String?>(null)
        private set
    var lastFloatingChatTitle by mutableStateOf("")
        private set

    var floatingGeometry by mutableStateOf<OrbisFloatingWindowGeometry?>(null)
    var minimizedOnRight by mutableStateOf(true)
    var minimizedYDp by mutableFloatStateOf(160f)
    var edgeHandleYFraction by mutableFloatStateOf(0.5f)

    /** Keeps external game-to-conversation binding callbacks alive per tabletop session. */
    private val conversationSelectedHooks = mutableMapOf<String, (String, String) -> Unit>()

    val hasFullscreenGame: Boolean
        get() = fullscreenGameId != null && mountedGames.any { it.sessionId == fullscreenGameId }

    fun fullscreenGame(): OrbisActiveGameSession? =
        fullscreenGameId?.let { id -> mountedGames.firstOrNull { it.sessionId == id } }

    fun registerConversationHook(sessionId: String, hook: (conversationId: String, title: String) -> Unit) {
        conversationSelectedHooks[sessionId] = hook
    }

    fun unregisterConversationHook(sessionId: String) {
        conversationSelectedHooks.remove(sessionId)
    }

    fun notifyConversationSelectedForFullscreenGame(conversationId: String, title: String) {
        fullscreenGameId?.let { id -> conversationSelectedHooks[id]?.invoke(conversationId, title) }
    }

    fun openFullscreenGame(session: OrbisActiveGameSession) {
        upsertGame(session)
        fullscreenGameId = session.sessionId
        if ((floatingTarget as? OrbisFloatingTarget.Game)?.sessionId == session.sessionId) {
            floatingTarget = null
        }
        pickerMode = null
    }

    /**
     * Silently mounts a game session in BACKGROUND mode without disturbing the user's
     * current chat screen, fullscreen view, or floating window state.
     */
    fun mountGameInBackgroundIfAbsent(session: OrbisActiveGameSession) {
        if (mountedGames.none { it.sessionId == session.sessionId }) {
            mountedGames.add(session)
        }
    }

    fun floatGame(session: OrbisActiveGameSession) {
        upsertGame(session)
        if (fullscreenGameId == session.sessionId) {
            fullscreenGameId = null
        }
        floatingTarget = OrbisFloatingTarget.Game(session.sessionId)
        floatingPresentation = OrbisFloatingPresentation.EXPANDED
        pickerMode = null
    }

    fun expandFloatingGameToFullscreen(sessionId: String): Boolean {
        if (mountedGames.none { it.sessionId == sessionId }) return false
        fullscreenGameId = sessionId
        if ((floatingTarget as? OrbisFloatingTarget.Game)?.sessionId == sessionId) {
            floatingTarget = null
        }
        pickerMode = null
        return true
    }

    fun leaveFullscreenKeepingAlive(sessionId: String) {
        if (fullscreenGameId == sessionId) {
            fullscreenGameId = null
        }
    }

    fun closeGameSession(sessionId: String) {
        if (fullscreenGameId == sessionId) {
            fullscreenGameId = null
        }
        if ((floatingTarget as? OrbisFloatingTarget.Game)?.sessionId == sessionId) {
            floatingTarget = null
        }
        mountedGames.removeAll { it.sessionId == sessionId }
        conversationSelectedHooks.remove(sessionId)
    }

    fun openChatPicker(assistantId: String?) {
        pickerAssistantId = assistantId
        pickerMode = OrbisFloatingPickerMode.CHAT
    }

    fun openGamePicker() {
        pickerMode = OrbisFloatingPickerMode.GAME
    }

    fun dismissPicker() {
        pickerMode = null
    }

    fun openFloatingChat(conversationId: String, assistantId: String, title: String) {
        val cleanTitle = title.ifBlank { "未命名聊天" }
        lastFloatingChatId = conversationId
        lastFloatingChatOwnerId = assistantId
        lastFloatingChatTitle = cleanTitle
        floatingTarget = OrbisFloatingTarget.Chat(conversationId, assistantId, cleanTitle)
        floatingPresentation = OrbisFloatingPresentation.EXPANDED
        pickerMode = null
        notifyConversationSelectedForFullscreenGame(conversationId, cleanTitle)
    }

    fun minimizeFloatingWindow() {
        if (floatingTarget != null) {
            floatingPresentation = OrbisFloatingPresentation.MINIMIZED
            pickerMode = null
        }
    }

    fun restoreFloatingWindow() {
        if (floatingTarget != null) {
            floatingPresentation = OrbisFloatingPresentation.EXPANDED
            pickerMode = null
        }
    }

    fun closeFloatingWindow() {
        floatingTarget = null
        floatingPresentation = OrbisFloatingPresentation.EXPANDED
        pickerMode = null
    }

    fun hideFullscreenForMainChat() {
        fullscreenGameId = null
        if (floatingTarget is OrbisFloatingTarget.Chat) {
            floatingTarget = null
        }
        pickerMode = null
    }

    private fun upsertGame(session: OrbisActiveGameSession) {
        val existingIndex = mountedGames.indexOfFirst { it.sessionId == session.sessionId }
        if (existingIndex >= 0) {
            mountedGames[existingIndex] = session
        } else {
            mountedGames.add(session)
        }
    }
}

val LocalOrbisWorkspace = staticCompositionLocalOf<OrbisInAppWorkspaceController?> { null }
