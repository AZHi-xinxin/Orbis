package me.rerere.rikkahub.ui.components.ai

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.data.ai.mcp.McpElicitationBroker

/** Only the originating chat can display and answer a server's pending form. */
@Composable
fun McpElicitationHost(broker: McpElicitationBroker, assistantId: String, conversationId: String) {
    val prompts by broker.pending.collectAsStateWithLifecycle()
    val currentOwner by rememberUpdatedState(assistantId to conversationId)
    prompts.firstOrNull {
        it.assistantId == assistantId && it.conversationId == conversationId
    }?.let { prompt ->
        key(prompt.id) {
            McpElicitationDialog(prompt) { action, content ->
                val (owner, chat) = currentOwner
                broker.respond(prompt.id, owner, chat, action, content)
            }
        }
    }
}
