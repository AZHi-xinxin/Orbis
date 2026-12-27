package me.rerere.rikkahub.data.orbis.agentwork

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.UUID

internal interface PhoneControlBackend {
    fun page(allowed: Set<String>, phase: String = "read"): PhonePage
    fun actDispatch(
        page: PhonePage,
        token: String,
        allowed: Set<String>,
        action: String,
        id: Int,
        text: String,
        allowDynamicPage: Boolean = false,
    ): PhoneActionDispatchResult
}

internal data class PhoneActionDispatchResult(
    val accepted: Boolean,
    val relaxedDynamicMatch: Boolean = false,
)

/** On-demand UI access only. No event text is collected and no actions run on service connection. */
class PhoneControlService : AccessibilityService() {
    internal fun asBackend(): PhoneControlBackend = object : PhoneControlBackend {
        override fun page(allowed: Set<String>, phase: String): PhonePage =
            this@PhoneControlService.page(allowed, phase)

        override fun actDispatch(
            page: PhonePage,
            token: String,
            allowed: Set<String>,
            action: String,
            id: Int,
            text: String,
            allowDynamicPage: Boolean,
        ): PhoneActionDispatchResult =
            this@PhoneControlService.actDispatch(page, token, allowed, action, id, text, allowDynamicPage)
    }
    companion object { @Volatile internal var instance: PhoneControlService? = null }
    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
    override fun onUnbind(intent: android.content.Intent?): Boolean { instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    private fun unlocked() { check(!getSystemService(KeyguardManager::class.java).isKeyguardLocked) { "phone_locked" } }

    @Suppress("DEPRECATION")
    private fun activeMainDisplayRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return active
            val activeWindow = runCatching { active.window }.getOrNull()
            val activeDisplayId = activeWindow?.displayId ?: Display.DEFAULT_DISPLAY
            activeWindow?.recycle()
            if (activeDisplayId == Display.DEFAULT_DISPLAY) return active
            active.recycle()
        }
        val windowList: List<AccessibilityWindowInfo> = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                windowsOnAllDisplays.get(Display.DEFAULT_DISPLAY)?.toList().orEmpty()
            } else {
                windows.orEmpty()
            }
        }.getOrElse { emptyList() }
        if (windowList.isEmpty()) return null
        val roots = ArrayList<AccessibilityNodeInfo?>(windowList.size)
        val candidates = ArrayList<PhoneWindowCandidate>(windowList.size)
        try {
            windowList.forEachIndexed { index, window ->
                val node = runCatching { window.root }.getOrNull()
                roots += node
                val displayId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) window.displayId else Display.DEFAULT_DISPLAY
                candidates += PhoneWindowCandidate(
                    index = index,
                    displayId = displayId,
                    type = window.type,
                    layer = window.layer,
                    isActive = window.isActive,
                    isFocused = window.isFocused,
                    hasRoot = node != null,
                )
            }
            val chosenIndex = PhoneControlPolicy.selectPrimaryDisplayWindowIndex(candidates, Display.DEFAULT_DISPLAY)
            roots.forEachIndexed { index, node ->
                if (index != chosenIndex) node?.recycle()
            }
            return chosenIndex?.let { roots[it] }
        } catch (t: Throwable) {
            roots.forEach { it?.recycle() }
            throw t
        } finally {
            windowList.forEach { runCatching { it.recycle() } }
        }
    }

    @Suppress("DEPRECATION")
    internal fun page(allowed: Set<String>, phase: String = "read"): PhonePage {
        unlocked()
        val root = activeMainDisplayRoot() ?: error("phone_screen_unavailable")
        try {
            val pkg = root.packageName?.toString().orEmpty()
            PhoneControlPolicy.requireAllowedPackage(pkg,allowed,packageName,phase)
            val elements = mutableListOf<PhoneElement>()
            var visited = 0
            var truncated = false
            fun visit(node: AccessibilityNodeInfo, path: List<Int>) {
                if (visited >= 2048) { truncated = true; return }
                visited++
                if (path.size > 64) { truncated = true; return }
                // Do not expose password nodes or their descendants, even as actions/coordinates.
                if (node.isPassword || !node.isVisibleToUser) return
                val bounds = Rect(); node.getBoundsInScreen(bounds)
                elements += PhoneElement(elements.size, path, node.text?.toString().orEmpty().take(500),
                    node.contentDescription?.toString().orEmpty().take(300), node.viewIdResourceName.orEmpty().take(200),
                    bounds.flattenToString(), node.isClickable, node.isEditable, node.isScrollable,
                    node.isEnabled, node.isChecked, node.isSelected)
                val children = node.childCount
                for (i in 0 until children) {
                    if (visited >= 2048) { truncated = true; break }
                    node.getChild(i)?.let { child -> try { visit(child, path + i) } finally { child.recycle() } }
                }
            }
            visit(root, emptyList())
            return PhonePageProjection.project(PhonePage(UUID.randomUUID().toString(), pkg,
                android.os.SystemClock.elapsedRealtime(), elements, truncated))
        } finally { root.recycle() }
    }

    @Suppress("DEPRECATION")
    internal fun act(page: PhonePage, token: String, allowed: Set<String>, action: String, id: Int, text: String): Boolean =
        actDispatch(page, token, allowed, action, id, text, allowDynamicPage = false).accepted

    @Suppress("DEPRECATION")
    internal fun actDispatch(
        page: PhonePage,
        token: String,
        allowed: Set<String>,
        action: String,
        id: Int,
        text: String,
        allowDynamicPage: Boolean = false,
    ): PhoneActionDispatchResult {
        unlocked()
        val current = page(allowed, "before_$action")
        val validated = PhoneControlPolicy.validateForAction(
            page = page,
            token = token,
            current = current,
            allowed = allowed,
            now = android.os.SystemClock.elapsedRealtime(),
            action = action,
            elementId = id,
            allowDynamicPage = allowDynamicPage,
        )
        if (action == "back") {
            return PhoneActionDispatchResult(
                accepted = performGlobalAction(GLOBAL_ACTION_BACK),
                relaxedDynamicMatch = validated.relaxedDynamicMatch,
            )
        }
        val element = validated.element ?: error("phone_element_missing")
        var node = activeMainDisplayRoot() ?: error("phone_screen_unavailable")
        try {
            check(node.packageName?.toString() == page.packageName) { "phone_page_changed_read_again" }
            for (index in element.path) {
                val child = node.getChild(index) ?: error("phone_page_changed_read_again")
                node.recycle(); node = child
            }
            check(!node.isPassword && node.isVisibleToUser && node.isEnabled) { "phone_element_unavailable" }
            // Recheck the target immediately before dispatch, in addition to the full/dynamic lease.
            val bounds = Rect(); node.getBoundsInScreen(bounds)
            check(node.text?.toString().orEmpty().take(500) == element.text &&
                node.viewIdResourceName.orEmpty().take(200) == element.viewId && bounds.flattenToString() == element.bounds) {
                "phone_page_changed_read_again"
            }
            val accepted = when (action) {
                "click" -> { check(node.isClickable); node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                "input" -> { check(node.isEditable && text.length <= 2000)
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }) }
                "scroll_forward" -> { check(node.isScrollable); node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
                "scroll_backward" -> { check(node.isScrollable); node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) }
                else -> error("phone_action_invalid")
            }
            return PhoneActionDispatchResult(accepted = accepted, relaxedDynamicMatch = validated.relaxedDynamicMatch)
        } finally { node.recycle() }
    }
}
