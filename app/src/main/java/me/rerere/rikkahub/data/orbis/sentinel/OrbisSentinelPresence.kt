package me.rerere.rikkahub.data.orbis.sentinel

import java.util.concurrent.CopyOnWriteArrayList

/** Only resumed chat screens count as present. A process restart never invents past absence. */
object OrbisSentinelPresence {
    private val visible = mutableMapOf<String, Int>()
    private val left = mutableMapOf<String, Long>()
    private val listeners = CopyOnWriteArrayList<(Boolean, String?) -> Unit>()

    fun enter(conversationId: String) {
        val becameVisible: Boolean
        synchronized(this) {
            val wasVisible = visible.isNotEmpty()
            visible[conversationId] = (visible[conversationId] ?: 0) + 1
            left.remove(conversationId)
            becameVisible = !wasVisible
        }
        if (becameVisible) notifyListeners(true, conversationId)
    }

    fun leave(conversationId: String, now: Long = System.currentTimeMillis()) {
        val becameHidden: Boolean
        val remainingConversation: String?
        synchronized(this) {
            val count = visible[conversationId] ?: return
            if (count > 1) {
                visible[conversationId] = count - 1
                return
            }
            visible.remove(conversationId)
            left[conversationId] = now
            becameHidden = visible.isEmpty()
            remainingConversation = visible.keys.lastOrNull()
        }
        if (becameHidden) notifyListeners(false, remainingConversation)
    }

    @Synchronized fun leftAt(conversationId: String, observedAt: Long): Long? =
        if (conversationId in visible) null else left.getOrPut(conversationId) { observedAt }

    @Synchronized fun hasVisible(): Boolean = visible.isNotEmpty()

    @Synchronized fun currentVisibleConversationId(): String? = visible.keys.lastOrNull()

    fun addVisibilityListener(listener: (Boolean, String?) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeVisibilityListener(listener: (Boolean, String?) -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners(isVisible: Boolean, conversationId: String?) {
        listeners.forEach { runCatching { it(isVisible, conversationId) } }
    }
}
