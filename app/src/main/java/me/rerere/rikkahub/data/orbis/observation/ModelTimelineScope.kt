package me.rerere.rikkahub.data.orbis.observation

import me.rerere.ai.provider.CustomBody

/** An explicit wire override defeats the prepared-message/configuration evidence. Never guess. */
internal fun modelTimelineScopeSupported(bodies: List<CustomBody>): Boolean = bodies.none {
    it.key in setOf("model", "messages", "input", "contents", "history", "chat_history")
}
