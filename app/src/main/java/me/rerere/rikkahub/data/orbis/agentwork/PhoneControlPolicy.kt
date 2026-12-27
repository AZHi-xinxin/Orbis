package me.rerere.rikkahub.data.orbis.agentwork

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

@Serializable internal data class PhoneElement(
    val id: Int, val path: List<Int>, val text: String, val description: String, val viewId: String,
    val bounds: String, val clickable: Boolean, val editable: Boolean, val scrollable: Boolean,
    val enabled: Boolean, val checked: Boolean, val selected: Boolean,
)
@Serializable internal data class PhonePage(val token: String, val packageName: String,
    val at: Long, val elements: List<PhoneElement>, val truncated: Boolean = false,
    val snapshotHash: String = "") {
    /** Public tool payload omits internal snapshotHash so models never confuse it with token. */
    fun toPublicJson(): JsonObject = buildJsonObject {
        put("token", token)
        put("packageName", packageName)
        put("at", at)
        put("elements", Json.encodeToJsonElement(elements))
        if (truncated) put("truncated", true)
    }
}

internal data class PhoneWindowCandidate(
    val index: Int,
    val displayId: Int,
    val type: Int,
    val layer: Int,
    val isActive: Boolean,
    val isFocused: Boolean,
    val hasRoot: Boolean,
)

internal data class PhoneValidationOutcome(
    val element: PhoneElement?,
    val relaxedDynamicMatch: Boolean,
)

internal data class PhoneControlChainStep(
    val action: String,
    val element: Int? = null,
    val matchText: String? = null,
    val matchViewId: String? = null,
    val text: String = "",
    val waitMs: Long = PhoneControlPolicy.DEFAULT_POST_ACTION_SETTLE_MS,
)

internal class PhoneAppNotAllowed(val actualPackage:String,val phase:String,val restricted:Boolean):IllegalStateException("phone_app_not_allowed")

internal object PhoneControlPolicy {
    private const val WINDOW_TYPE_APPLICATION = 1
    private const val WINDOW_TYPE_INPUT_METHOD = 2
    private const val WINDOW_TYPE_ACCESSIBILITY_OVERLAY = 4
    private const val WINDOW_TYPE_SPLIT_SCREEN_DIVIDER = 5
    private const val WINDOW_TYPE_MAGNIFICATION_OVERLAY = 6

    const val MAX_AGE_MS = 30_000L
    const val MAX_CHAIN_STEPS = 3
    const val MIN_CHAIN_WAIT_MS = 0L
    const val MAX_CHAIN_WAIT_MS = 1_500L
    const val DEFAULT_POST_ACTION_SETTLE_MS = 280L
    const val DEFAULT_POST_LAUNCH_SETTLE_MS = 450L
    private const val MAX_INPUT_TEXT_CHARS = 2000
    private val CHAIN_ACTIONS = setOf("click", "input", "scroll_forward", "scroll_backward", "back")

    fun requireAllowedPackage(pkg:String,allowed:Set<String>,host:String,phase:String) {
        val restricted=!allowedPackage(pkg,host)
        if(restricted || pkg !in allowed)throw PhoneAppNotAllowed(pkg.take(180),phase,restricted)
    }

    fun validate(page: PhonePage, token: String, current: PhonePage, allowed: Set<String>, now: Long) {
        check(token == page.token) { "phone_token_mismatch" }
        check(page.packageName in allowed && current.packageName == page.packageName &&
            now >= page.at && now - page.at <= MAX_AGE_MS && current.elements == page.elements &&
            current.truncated == page.truncated && current.snapshotHash == page.snapshotHash) { "phone_page_changed_read_again" }
    }

    /**
     * Validates a phone action against the leased [page] and live [current] snapshot.
     *
     * When [allowDynamicPage] is true and [action] targets a specific element on a non-truncated page,
     * harmless dynamic ticks on *non-interactive* siblings (e.g., clock/timer/counter text updates) are
     * tolerated ONLY IF:
     * 1. Token, allowed package, foreground package, and 30s lease age all pass strictly.
     * 2. The target element itself is 100% identical at the same path (text/description/viewId/bounds/flags).
     * 3. Every interactive control (clickable/editable/scrollable) on the screen is 100% unchanged
     *    (no new dialogs, no shifted buttons, no relabeled actions).
     * 4. Element count delta <= 2 and >= 85% of all elements remain structurally unchanged.
     */
    fun validateForAction(
        page: PhonePage,
        token: String,
        current: PhonePage,
        allowed: Set<String>,
        now: Long,
        action: String,
        elementId: Int,
        allowDynamicPage: Boolean = false,
    ): PhoneValidationOutcome {
        check(token == page.token) { "phone_token_mismatch" }
        check(
            page.packageName in allowed &&
                current.packageName == page.packageName &&
                now >= page.at &&
                now - page.at <= MAX_AGE_MS
        ) { "phone_page_changed_read_again" }

        val exactMatch = current.elements == page.elements &&
            current.truncated == page.truncated &&
            current.snapshotHash == page.snapshotHash
        if (exactMatch) {
            val target = if (action == "back") null else {
                page.elements.firstOrNull { it.id == elementId } ?: error("phone_element_missing")
            }
            return PhoneValidationOutcome(element = target, relaxedDynamicMatch = false)
        }

        if (!allowDynamicPage || action == "back" || page.truncated || current.truncated) {
            error("phone_page_changed_read_again")
        }

        val expected = page.elements.firstOrNull { it.id == elementId } ?: error("phone_element_missing")
        val live = current.elements.firstOrNull { it.path == expected.path }
            ?: error("phone_page_changed_read_again")
        check(sameElementSemantics(expected, live)) { "phone_page_changed_read_again" }

        // Reject any interactive UI surface change (new modal button, shifted control, relabeled button).
        val expectedInteractive = page.elements.filter(::isInteractive).map(::interactiveSignature)
        val liveInteractive = current.elements.filter(::isInteractive).map(::interactiveSignature)
        check(expectedInteractive == liveInteractive) { "phone_page_changed_read_again" }

        // Reject large structural swings even among non-interactive nodes.
        check(current.elements.size == page.elements.size) { "phone_page_changed_read_again" }
        val liveByPath = current.elements.associateBy { it.path }
        val unchangedCount = page.elements.count { prev ->
            val next = liveByPath[prev.path]
            next != null && sameElementSemantics(prev, next)
        }
        val minStable = kotlin.math.ceil(page.elements.size * 0.85).toInt()
        check(unchangedCount >= minStable) { "phone_page_changed_read_again" }

        // Ensure every changed non-interactive node is strictly a benign dynamic ticker (clock/timer/percent/counter),
        // NEVER an arbitrary label, recipient name, currency amount, or dialog body change!
        val prevByPath = page.elements.associateBy { it.path }
        for (node in current.elements) {
            val prev = prevByPath[node.path] ?: error("phone_page_changed_read_again")
            if (!sameElementSemantics(prev, node)) {
                check(isSafeDynamicTickerChange(prev, node)) { "phone_page_changed_read_again" }
            }
        }
        return PhoneValidationOutcome(element = live, relaxedDynamicMatch = true)
    }

    internal enum class DynamicTickerKind {
        CLOCK_OR_TIMER,
        PERCENT,
        DURATION_UNIT,
    }

    private val CLOCK_OR_TIMER_REGEX = Regex(
        """^\d{1,2}:\d{2}(?::\d{2})?(?:\s*/\s*\d{1,2}:\d{2}(?::\d{2})?)?$""",
    )
    private val PERCENT_REGEX = Regex(
        """^(\d{1,3}(?:\.\d{1,2})?)\s*%$""",
    )
    private val DURATION_UNIT_REGEX = Regex(
        """^\d{1,4}(?:\.\d{1,2})?\s*(?:s|ms|min|hz|fps|秒|分|时)$""",
        RegexOption.IGNORE_CASE,
    )

    internal fun dynamicTickerKind(text: String): DynamicTickerKind? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 32) return null
        if (trimmed.any { it in setOf('¥', '$', '€', '£', '₹', '₩') }) return null
        if (CLOCK_OR_TIMER_REGEX.matches(trimmed)) return DynamicTickerKind.CLOCK_OR_TIMER
        PERCENT_REGEX.matchEntire(trimmed)?.let { m ->
            val value = m.groupValues[1].toDoubleOrNull() ?: return null
            if (value in 0.0..100.0) return DynamicTickerKind.PERCENT
            return null
        }
        if (DURATION_UNIT_REGEX.matches(trimmed)) return DynamicTickerKind.DURATION_UNIT
        return null
    }

    internal fun isSafeDynamicTickerText(text: String): Boolean = dynamicTickerKind(text) != null

    private fun isSafeDynamicTickerChange(before: PhoneElement, after: PhoneElement): Boolean {
        if (isInteractive(before) || isInteractive(after)) return false
        if (before.path != after.path || before.viewId != after.viewId || before.bounds != after.bounds) return false
        if (before.enabled != after.enabled || before.checked != after.checked || before.selected != after.selected) return false
        val textChanged = before.text != after.text
        val descChanged = before.description != after.description
        if (textChanged) {
            val kBefore = dynamicTickerKind(before.text)
            val kAfter = dynamicTickerKind(after.text)
            if (kBefore == null || kBefore != kAfter) return false
        }
        if (descChanged) {
            val kBefore = dynamicTickerKind(before.description)
            val kAfter = dynamicTickerKind(after.description)
            if (kBefore == null || kBefore != kAfter) return false
        }
        return textChanged || descChanged
    }

    private fun isInteractive(node: PhoneElement): Boolean =
        node.clickable || node.editable || node.scrollable

    private fun sameElementSemantics(a: PhoneElement, b: PhoneElement): Boolean =
        a.path == b.path &&
            a.text == b.text &&
            a.description == b.description &&
            a.viewId == b.viewId &&
            a.bounds == b.bounds &&
            a.clickable == b.clickable &&
            a.editable == b.editable &&
            a.scrollable == b.scrollable &&
            a.enabled == b.enabled &&
            a.checked == b.checked &&
            a.selected == b.selected

    private fun interactiveSignature(node: PhoneElement): String =
        "${node.path}|${node.text}|${node.description}|${node.viewId}|${node.bounds}|" +
            "${node.clickable}|${node.editable}|${node.scrollable}|${node.enabled}|${node.checked}|${node.selected}"

    fun parseChainSteps(stepsElement: JsonElement?): List<PhoneControlChainStep> {
        val array = stepsElement as? JsonArray ?: error("phone_chain_invalid")
        require(array.size in 1..MAX_CHAIN_STEPS) { "phone_chain_invalid" }
        return array.mapIndexed { index, raw ->
            val obj = raw as? JsonObject ?: error("phone_chain_invalid")
            val action = (obj["action"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim().orEmpty()
            require(action in CHAIN_ACTIONS) { "phone_action_invalid" }
            val allowedKeys = when (action) {
                "back" -> setOf("action", "wait_ms")
                "input" -> setOf("action", "element", "match_text", "match_view_id", "text", "wait_ms")
                else -> setOf("action", "element", "match_text", "match_view_id", "wait_ms")
            }
            require(obj.keys.all { it in allowedKeys }) { "phone_chain_invalid" }
            val element = obj["element"]?.let { el ->
                val prim = el as? JsonPrimitive ?: error("phone_chain_invalid")
                require(!prim.isString) { "phone_chain_invalid" }
                prim.intOrNull?.takeIf { it >= 0 } ?: error("phone_chain_invalid")
            }
            val matchText = obj["match_text"]?.let { el ->
                val prim = el as? JsonPrimitive ?: error("phone_chain_invalid")
                require(prim.isString) { "phone_chain_invalid" }
                prim.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: error("phone_chain_invalid")
            }
            val matchViewId = obj["match_view_id"]?.let { el ->
                val prim = el as? JsonPrimitive ?: error("phone_chain_invalid")
                require(prim.isString) { "phone_chain_invalid" }
                prim.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: error("phone_chain_invalid")
            }
            val text = if (action == "input") {
                val prim = obj["text"] as? JsonPrimitive ?: error("phone_chain_invalid")
                require(prim.isString) { "phone_chain_invalid" }
                val value = prim.contentOrNull ?: error("phone_chain_invalid")
                require(value.length <= MAX_INPUT_TEXT_CHARS) { "phone_chain_invalid" }
                value
            } else ""
            val waitMs = obj["wait_ms"]?.let { el ->
                val prim = el as? JsonPrimitive ?: error("phone_chain_invalid")
                require(!prim.isString) { "phone_chain_invalid" }
                val value = prim.intOrNull?.toLong() ?: error("phone_chain_invalid")
                require(value in MIN_CHAIN_WAIT_MS..MAX_CHAIN_WAIT_MS) { "phone_chain_invalid" }
                value
            } ?: DEFAULT_POST_ACTION_SETTLE_MS

            if (action != "back") {
                if (index == 0) {
                    require(element != null) { "phone_element_required" }
                } else {
                    // Post-step pages may shift element indices; require explicit text/viewId identity anchoring on steps 2..3.
                    require(matchText != null || matchViewId != null) { "phone_chain_identity_required" }
                }
            }
            PhoneControlChainStep(
                action = action,
                element = element,
                matchText = matchText,
                matchViewId = matchViewId,
                text = text,
                waitMs = waitMs,
            )
        }
    }

    fun matchesActionCapability(element: PhoneElement, action: String): Boolean =
        element.enabled && when (action) {
            "click" -> element.clickable
            "input" -> element.editable
            "scroll_forward", "scroll_backward" -> element.scrollable
            else -> false
        }

    /**
     * Resolves a chain step's target element on [page] with fail-closed uniqueness checks.
     * Returns null for `back`. Throws `phone_element_missing`, `phone_element_unavailable`,
     * or `phone_chain_target_ambiguous` if the target cannot be unambiguously matched.
     */
    fun resolveChainStepTarget(page: PhonePage, step: PhoneControlChainStep, isFirstStep: Boolean): PhoneElement? {
        if (step.action == "back") return null
        fun matchesFilters(el: PhoneElement): Boolean {
            val textOk = step.matchText == null || el.text == step.matchText || el.description == step.matchText
            val viewIdOk = step.matchViewId == null ||
                el.viewId == step.matchViewId ||
                el.viewId.endsWith(":id/${step.matchViewId}")
            return textOk && viewIdOk
        }
        if (isFirstStep) {
            val elId = step.element ?: error("phone_element_required")
            val byId = page.elements.firstOrNull { it.id == elId } ?: error("phone_element_missing")
            check(matchesActionCapability(byId, step.action)) { "phone_element_unavailable" }
            if (step.matchText != null || step.matchViewId != null) {
                check(matchesFilters(byId)) { "phone_page_changed_read_again" }
            }
            return byId
        }
        // Steps 2..3 run on a newly refreshed page: a truncated projection cannot prove global uniqueness
        // (another identical button may have been omitted past the 20 KiB cap), so stop and require a fresh read.
        check(!page.truncated) { "phone_chain_truncated_page_read_again" }
        require(step.matchText != null || step.matchViewId != null) { "phone_chain_identity_required" }
        val candidates = page.elements.filter { matchesActionCapability(it, step.action) && matchesFilters(it) }
        if (candidates.isEmpty()) error("phone_element_missing")
        if (candidates.size > 1) error("phone_chain_target_ambiguous")
        val unique = candidates.single()
        if (step.element != null) {
            check(unique.id == step.element) { "phone_page_changed_read_again" }
        }
        return unique
    }
    /**
     * Picks the foreground window strictly on [defaultDisplayId] (ignoring rear/secondary displays
     * such as subscreens) without ever bypassing allowlist checks on the primary display.
     */
    fun selectPrimaryDisplayWindowIndex(
        candidates: List<PhoneWindowCandidate>,
        defaultDisplayId: Int = 0,
    ): Int? {
        val mainDisplay = candidates.filter {
            it.displayId == defaultDisplayId && it.hasRoot &&
                it.type != WINDOW_TYPE_INPUT_METHOD &&
                it.type != WINDOW_TYPE_ACCESSIBILITY_OVERLAY &&
                it.type != WINDOW_TYPE_SPLIT_SCREEN_DIVIDER &&
                it.type != WINDOW_TYPE_MAGNIFICATION_OVERLAY
        }
        val activeOrFocused = mainDisplay
            .filter { it.isActive || it.isFocused }
            .maxWithOrNull(compareBy<PhoneWindowCandidate> { it.isActive }.thenBy { it.layer })
        if (activeOrFocused != null) return activeOrFocused.index
        return mainDisplay
            .filter { it.type == WINDOW_TYPE_APPLICATION }
            .maxByOrNull { it.layer }
            ?.index
    }
    fun allowedPackage(pkg: String, host: String) = pkg.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) &&
        pkg != host && pkg !in setOf("com.android.settings", "com.android.systemui", "com.android.permissioncontroller",
            "com.google.android.permissioncontroller", "com.miui.securitycenter", "com.google.android.gms") &&
        !pkg.contains("packageinstaller", true) && !pkg.contains("permissioncontroller", true)
}
