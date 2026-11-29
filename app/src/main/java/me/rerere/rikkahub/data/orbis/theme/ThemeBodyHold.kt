package me.rerere.rikkahub.data.orbis.theme

internal data class ThemeBodyHoldResult(
    val selection: ThemeBodySelection,
    val nextDeadlineMillis: Long? = null,
)

/** Ephemeral, monotonic-time observation; never serialized into themes, body definitions or backups. */
internal class ThemeBodyHoldTracker {
    private data class Scope(val owner: String, val conversation: String,
        val follow: ThemeBodyFollow, val definitionVersion: Int)
    private var scope: Scope? = null
    private var lastMillis: Long? = null
    private var lastBodyRevision: Long? = null
    private val since = mutableMapOf<String, Long>()

    /** The foreground host must also reset when it stops observing (including leaving the chat). */
    fun reset() {
        scope = null
        lastMillis = null
        lastBodyRevision = null
        since.clear()
    }

    fun update(owner: String, state: ThemeState, sample: ThemeBodySample?, nowMillis: Long): ThemeBodyHoldResult {
        require(nowMillis >= 0) { "theme_body_follow_clock_invalid" }
        if (!state.allowMoodEffects || !state.bodyFollow.enabled || state.bodyFollowPaused ||
            sample?.available != true || !sample.running || state.bodyFollow.bindings.isEmpty()) {
            reset()
            return ThemeBodyHoldResult(state.selectBodyExpression(sample))
        }
        val nextScope = Scope(owner, sample.conversationId, state.bodyFollow, sample.definitionVersion)
        // StateFlow can conflate a brief low/high pair. Never count an unobserved revision gap as continuous.
        val missedChange = lastBodyRevision?.let {
            sample.revision != it && (it == Long.MAX_VALUE || sample.revision != it + 1)
        } == true
        if (scope != nextScope || lastMillis?.let { nowMillis < it } == true || missedChange) {
            reset()
            scope = nextScope
        }
        lastMillis = nowMillis
        lastBodyRevision = sample.revision
        val matching = state.matchingBodyBindings(sample)
        val matchingIds = matching.map { it.id }.toSet()
        since.keys.retainAll(matchingIds)
        val ready = mutableSetOf<String>()
        var deadline: Long? = null
        matching.forEach { binding ->
            val start = since.getOrPut(binding.id) { nowMillis }
            val remaining = binding.holdMs - (nowMillis - start)
            if (remaining <= 0) ready += binding.id
            else {
                val due = if (nowMillis > Long.MAX_VALUE - remaining) Long.MAX_VALUE else nowMillis + remaining
                deadline = deadline?.let { minOf(it, due) } ?: due
            }
        }
        return ThemeBodyHoldResult(state.selectBodyExpression(sample, ready), deadline)
    }
}
