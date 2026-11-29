package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.orbis.body.BodyRules
import me.rerere.rikkahub.data.orbis.body.BodyState

/** The assistant defines thresholds and designs; no built-in emotional labels or body rules. */
@Serializable internal data class ThemeBodyBinding(
    val id: String,
    val dimensionId: String,
    val threshold: Double,
    val target: ThemeRef,
    val priority: Int = 0,
    val holdMs: Long = 20_000,
)

@Serializable internal data class ThemeBodyFollow(
    val revision: Int = 0,
    val enabled: Boolean = false,
    val bindings: List<ThemeBodyBinding> = emptyList(),
)

/** Tool input deliberately has no human pause or internal revision/anchor fields. */
@Serializable internal data class ThemeBodyFollowInput(
    val enabled: Boolean = false,
    val bindings: List<ThemeBodyBinding> = emptyList(),
)

/** Only host timing identifiers are persisted. Actual/private body values stay in the body store. */
@Serializable internal data class ThemeBodyManualAnchor(
    val conversationId: String? = null,
    val bodyRevision: Long = -1,
    val bindingId: String? = null,
    val followRevision: Int = 0,
)

internal data class ThemeBodySample(
    val conversationId: String,
    val revision: Long,
    val dimensions: Set<String>,
    val values: Map<String, Double>,
    val available: Boolean = true,
    val running: Boolean = true,
    val definitionVersion: Int = 0,
)

/** Read-only wall-clock projection. Never records a human event or changes a body definition. */
internal fun bodyThemeSample(conversationId: String, state: BodyState?, enabled: Boolean): ThemeBodySample {
    require(BodyRules.id(conversationId)) { "theme_body_follow_conversation_invalid" }
    val definition = state?.versions?.lastOrNull()?.definition?.takeIf { enabled }
    return if (state == null || definition == null || definition.dimensions.isEmpty())
        ThemeBodySample(conversationId, -1, emptySet(), emptyMap(), available = false)
    else ThemeBodySample(conversationId, state.revision, definition.dimensions.map { it.id }.toSet(),
        BodyRules.values(state.snapshot, conversationId, definition), running = state.running,
        definitionVersion = state.versions.last().version)
}

internal data class ThemeBodySelection(
    val ref: ThemeRef? = null,
    val source: String = "base",
    val paused: Boolean = false,
    val hasBindings: Boolean = false,
    val bodyFollowing: Boolean = false,
    val bindingId: String? = null,
)

internal fun ThemeBodyFollow.validate() {
    require(revision >= 0 && bindings.size <= 32 && bindings.map { it.id }.distinct().size == bindings.size &&
        (!enabled || bindings.isNotEmpty())) { "theme_body_follow_invalid" }
    bindings.forEach {
        require(BodyRules.id(it.id) && BodyRules.id(it.dimensionId) && it.threshold.isFinite() &&
            it.threshold in -10000.0..10000.0 && it.priority in -1000..1000 && it.holdMs in 0L..600_000L &&
            BodyRules.id(it.target.id) && it.target.revision > 0) { "theme_body_follow_invalid" }
    }
}

internal fun ThemeState.validateBodyFollow() {
    bodyFollow.validate()
    bodyFollow.bindings.forEach { require(resolve(it.target)?.expression != null) { "theme_expression_missing" } }
    bodyManualAnchor?.let {
        require((it.conversationId == null || BodyRules.id(it.conversationId)) && it.bodyRevision >= -1 &&
            it.followRevision >= 0 && (it.bindingId == null || BodyRules.id(it.bindingId))) { "theme_body_follow_invalid" }
    }
}

internal fun ThemeState.matchingBodyBindings(sample: ThemeBodySample?): List<ThemeBodyBinding> {
    if (sample?.available != true || !sample.running) return emptyList()
    return bodyFollow.bindings.filter { binding ->
        binding.dimensionId in sample.dimensions && sample.values[binding.dimensionId]?.let {
            it.isFinite() && it >= binding.threshold
        } == true && resolve(binding.target)?.expression != null
    // Stable sort preserves the assistant's declaration order for equal priority.
    // Threshold numbers from differently scaled dimensions must never be compared.
    }.sortedByDescending { it.priority }
}

/** Raw match is also the manual anchor's condition identity, before any display delay. */
internal fun ThemeState.bodyBinding(sample: ThemeBodySample?): ThemeBodyBinding? = matchingBodyBindings(sample).firstOrNull()

/** Auto choice is conversation-local display data, never a global expression write. */
internal fun ThemeState.selectBodyExpression(sample: ThemeBodySample?, readyBindingIds: Set<String> = emptySet()): ThemeBodySelection {
    val base = ThemeBodySelection(paused = bodyFollowPaused, hasBindings = bodyFollow.bindings.isNotEmpty())
    if (!allowMoodEffects) return base.copy(source = "disabled")
    fun manual() = base.copy(ref = expression, source = if (expression == null) "base" else "manual")
    if (!bodyFollow.enabled || bodyFollowPaused || sample?.available != true || !sample.running) return manual()
    val matching = matchingBodyBindings(sample)
    val binding = matching.firstOrNull { it.holdMs == 0L || it.id in readyBindingIds }
    val heldManual = bodyManualAnchor?.let { anchor ->
        anchor.followRevision == bodyFollow.revision &&
            (anchor.conversationId == null || anchor.conversationId == sample.conversationId &&
                anchor.bodyRevision == sample.revision && anchor.bindingId == matching.firstOrNull()?.id)
    } == true
    if (heldManual) return manual()
    // An explicit design remains immediate while a newly eligible automatic design is still waiting.
    if (binding == null && matching.isNotEmpty() && expression != null) return manual().copy(bodyFollowing = true)
    return base.copy(ref = binding?.target, source = if (binding == null) "base" else "body",
        bodyFollowing = true, bindingId = binding?.id)
}

internal fun ThemeBodyFollow.withoutTargets(predicate: (ThemeRef) -> Boolean): ThemeBodyFollow {
    val kept = bindings.filterNot { predicate(it.target) }
    if (kept == bindings) return this
    check(revision < Int.MAX_VALUE) { "theme_body_follow_revision_limit" }
    return copy(revision = revision + 1, enabled = enabled && kept.isNotEmpty(), bindings = kept)
}
