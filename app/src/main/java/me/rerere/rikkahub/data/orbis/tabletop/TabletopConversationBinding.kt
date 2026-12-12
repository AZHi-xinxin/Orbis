package me.rerere.rikkahub.data.orbis.tabletop

/** The game stays pinned to the conversation window brought into the table until the room ends or leaves. */
internal data class TabletopConversationBinding(
    val assistantId:String, val conversationId:String, val room:String, val title:String,
    val automatic:Boolean=false, val awaySince:Long?=null,
) {
    val source get()="tabletop.$assistantId.$conversationId"
    fun connected(now:Long)=automatic || (awaySince?.let { now-it<60*60*1000L } ?: true)
}

/** Existing room bindings stay pinned to their original window; new rooms use the window brought in. */
internal fun orderedTabletopConversationCandidates(savedConversationId: String?, preferredConversationId: String?): List<String> =
    listOfNotNull(
        savedConversationId?.takeIf { it.isNotBlank() },
        preferredConversationId?.takeIf { it.isNotBlank() },
    ).distinct()

/** Only the conversation window pinned to the active game receives live game action tools. */
internal fun matchesPinnedTabletopConversation(boundConversationId: String?, candidateConversationId: String?): Boolean =
    !boundConversationId.isNullOrBlank() && boundConversationId == candidateConversationId
