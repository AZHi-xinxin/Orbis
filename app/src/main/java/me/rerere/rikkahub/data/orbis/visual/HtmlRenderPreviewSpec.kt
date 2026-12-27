package me.rerere.rikkahub.data.orbis.visual

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.util.Collections

internal const val HTML_PREVIEW_MAX_ACTIONS = 8
internal const val HTML_PREVIEW_MAX_TOTAL_WAIT_MS = 3_000
internal const val HTML_PREVIEW_MAX_CONSOLE_LOGS = 30
internal const val HTML_PREVIEW_MAX_CONSOLE_CHARS = 300
internal const val HTML_PREVIEW_MAX_FULL_PAGE_SCREENS = 4
internal const val HTML_PREVIEW_MAX_WORKSPACE_HTML_BYTES = 2 * 1024 * 1024
internal const val HTML_PREVIEW_MAX_WORKSPACE_ASSET_BYTES = 10 * 1024 * 1024

internal val htmlPreviewJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

@Serializable
internal data class HtmlPreviewAction(
    val type: String,
    val selector: String = "",
    val value: String = "",
    val ms: Int = 0,
)

@Serializable
internal data class HtmlConsoleEntry(
    val level: String,
    val message: String,
    val line: Int = 0,
)

@Serializable
internal data class HtmlLayoutMetrics(
    val scrollWidth: Int = 0,
    val clientWidth: Int = 0,
    val scrollHeight: Int = 0,
    val clientHeight: Int = 0,
    val scrollY: Int = 0,
    val horizontalOverflow: Boolean = false,
    val actionsExecuted: Int = 0,
    val actionErrors: List<String> = emptyList(),
)

internal data class HtmlRenderPreviewSpec(
    val mode: String = "viewport",
    val scrollY: Int = 0,
    val page: Int? = null,
    val viewportWidthDp: Int = 360,
    val viewportHeightDp: Int = 760,
    val actions: List<HtmlPreviewAction> = emptyList(),
) {
    val isFullPage: Boolean get() = mode == "full_page"
}

internal fun parseHtmlRenderPreviewSpec(obj: JsonObject): HtmlRenderPreviewSpec {
    val mode = obj["mode"]?.let { el ->
        (el as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("preview_invalid_parameters")
    } ?: "viewport"
    require(mode in setOf("viewport", "full_page")) { "preview_invalid_parameters" }

    val page = obj["page"]?.let { el ->
        (el as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in 0..20 }
            ?: error("preview_invalid_parameters")
    }
    val scrollY = obj["scroll_y"]?.let { el ->
        (el as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in 0..20_000 }
            ?: error("preview_invalid_parameters")
    } ?: 0
    val viewportWidthDp = obj["viewport_width_dp"]?.let { el ->
        (el as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in 280..480 }
            ?: error("preview_invalid_parameters")
    } ?: 360
    val viewportHeightDp = obj["viewport_height_dp"]?.let { el ->
        (el as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in 360..800 }
            ?: error("preview_invalid_parameters")
    } ?: 760

    val actions = obj["actions"]?.let { rawActions ->
        val arr = rawActions as? JsonArray ?: error("preview_invalid_parameters")
        require(arr.size <= HTML_PREVIEW_MAX_ACTIONS) { "preview_too_many_actions" }
        var totalWaitMs = 0
        arr.map { item ->
            val a = item as? JsonObject ?: error("preview_invalid_parameters")
            val type = (a["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: error("preview_invalid_parameters")
            when (type) {
                "click" -> {
                    require(a.keys == setOf("type", "selector")) { "preview_invalid_parameters" }
                    val selector = validateCssSelector(a["selector"])
                    HtmlPreviewAction(type = "click", selector = selector)
                }
                "input" -> {
                    require(a.keys == setOf("type", "selector", "value")) { "preview_invalid_parameters" }
                    val selector = validateCssSelector(a["selector"])
                    val value = (a["value"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: error("preview_invalid_parameters")
                    require(value.length <= 1_000 && value.none { it == '\u0000' }) { "preview_invalid_parameters" }
                    HtmlPreviewAction(type = "input", selector = selector, value = value)
                }
                "wait_ms" -> {
                    require(a.keys == setOf("type", "ms")) { "preview_invalid_parameters" }
                    val ms = (a["ms"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                        ?: error("preview_invalid_parameters")
                    require(ms in 0..1_500) { "preview_invalid_parameters" }
                    totalWaitMs += ms
                    require(totalWaitMs <= HTML_PREVIEW_MAX_TOTAL_WAIT_MS) { "preview_wait_budget_exceeded" }
                    HtmlPreviewAction(type = "wait_ms", ms = ms)
                }
                else -> error("preview_invalid_parameters")
            }
        }
    }.orEmpty()

    return HtmlRenderPreviewSpec(
        mode = mode,
        scrollY = scrollY,
        page = page,
        viewportWidthDp = viewportWidthDp,
        viewportHeightDp = viewportHeightDp,
        actions = actions,
    )
}

private fun validateCssSelector(raw: JsonElement?): String {
    val selector = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        ?: error("preview_invalid_parameters")
    require(selector.isNotEmpty() && selector.length <= 160 && selector.none { it.isISOControl() }) {
        "preview_invalid_parameters"
    }
    return selector
}

/**
 * Fixed host-authored JS runner for a single structured action (never arbitrary user-supplied code).
 * Selector and value are JSON-encoded so they cannot break out of string literals.
 */
internal fun buildSafeActionScript(action: HtmlPreviewAction): String {
    val selJson = htmlPreviewJson.encodeToString(action.selector)
    val valJson = htmlPreviewJson.encodeToString(action.value)
    return when (action.type) {
        "click" -> """
            (function(){
              try {
                var el = document.querySelector($selJson);
                if (!el) return JSON.stringify({ok:false, error:'selector_not_found'});
                if (typeof el.click === 'function') { el.click(); }
                else { el.dispatchEvent(new MouseEvent('click', {bubbles:true, cancelable:true})); }
                return JSON.stringify({ok:true});
              } catch (e) {
                return JSON.stringify({ok:false, error:String(e && e.message || e)});
              }
            })();
        """.trimIndent()
        "input" -> """
            (function(){
              try {
                var el = document.querySelector($selJson);
                if (!el) return JSON.stringify({ok:false, error:'selector_not_found'});
                if ('value' in el) {
                  el.value = $valJson;
                } else if (el.isContentEditable) {
                  el.textContent = $valJson;
                } else {
                  return JSON.stringify({ok:false, error:'element_not_editable'});
                }
                el.dispatchEvent(new Event('input', {bubbles:true}));
                el.dispatchEvent(new Event('change', {bubbles:true}));
                return JSON.stringify({ok:true});
              } catch (e) {
                return JSON.stringify({ok:false, error:String(e && e.message || e)});
              }
            })();
        """.trimIndent()
        else -> "JSON.stringify({ok:true});"
    }
}

internal const val HTML_LAYOUT_METRICS_SCRIPT = """
(function(){
  try {
    var de = document.documentElement;
    var b = document.body;
    var sw = Math.max(de ? de.scrollWidth : 0, b ? b.scrollWidth : 0);
    var cw = de ? de.clientWidth : (window.innerWidth || 0);
    var sh = Math.max(de ? de.scrollHeight : 0, b ? b.scrollHeight : 0);
    var ch = de ? de.clientHeight : (window.innerHeight || 0);
    var sy = Math.round(window.scrollY || (de ? de.scrollTop : 0) || (b ? b.scrollTop : 0) || 0);
    return JSON.stringify({
      scrollWidth: Math.round(sw),
      clientWidth: Math.round(cw),
      scrollHeight: Math.round(sh),
      clientHeight: Math.round(ch),
      scrollY: sy,
      horizontalOverflow: sw > cw + 1
    });
  } catch (e) {
    return JSON.stringify({scrollWidth:0,clientWidth:0,scrollHeight:0,clientHeight:0,scrollY:0,horizontalOverflow:false});
  }
})();
"""

/** Tiny read-only listener injected during offscreen preview so uncaught errors reach WebChromeClient.onConsoleMessage. */
internal const val HTML_PREVIEW_ERROR_BRIDGE_JS = """
(function(){
  if (window.__orbisPreviewErrHooked) return;
  window.__orbisPreviewErrHooked = true;
  window.addEventListener('error', function(e){
    try {
      var msg = (e && e.message) ? String(e.message) : 'Script error';
      var ln = (e && typeof e.lineno === 'number') ? e.lineno : 0;
      console.error('[window.onerror:' + ln + '] ' + msg);
    } catch (_) {}
  });
  window.addEventListener('unhandledrejection', function(e){
    try {
      var r = e && e.reason;
      var msg = (r && r.message) ? String(r.message) : String(r || 'Unhandled rejection');
      console.error('[unhandledrejection] ' + msg);
    } catch (_) {}
  });
})();
"""

internal class HtmlConsoleCollector {
    private val items = Collections.synchronizedList(mutableListOf<HtmlConsoleEntry>())

    fun record(level: String, message: String, line: Int) {
        val normLevel = level.trim().uppercase()
        if (normLevel !in setOf("ERROR", "WARNING", "WARN")) return
        val clean = message.filterNot { it.isISOControl() && it != ' ' }
            .trim()
            .take(HTML_PREVIEW_MAX_CONSOLE_CHARS)
        if (clean.isEmpty()) return
        synchronized(items) {
            if (items.size >= HTML_PREVIEW_MAX_CONSOLE_LOGS) return
            items += HtmlConsoleEntry(
                level = if (normLevel == "WARN") "WARNING" else normLevel,
                message = clean,
                line = line.coerceAtLeast(0),
            )
        }
    }

    fun snapshot(): List<HtmlConsoleEntry> = synchronized(items) { items.toList() }
}

/**
 * Pure path & MIME resolver for read-only workspace HTML offline preview.
 * Keeps every subresource strictly inside `/workspace/` with an allowlisted static extension.
 */
internal object WorkspaceHtmlAssetPolicy {
    private val allowedHtmlExt = setOf("html", "htm")
    private val assetMimeByExt = mapOf(
        "ttf" to "font/ttf",
        "otf" to "font/otf",
        "woff" to "font/woff",
        "woff2" to "font/woff2",
        "css" to "text/css; charset=utf-8",
        "js" to "application/javascript; charset=utf-8",
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "svg" to "image/svg+xml",
    )

    fun validateWorkspaceHtmlPath(rawPath: String): String {
        val path = rawPath.trim()
        require(path.startsWith("/workspace/") && path.length <= 512 &&
            path.none { it.isISOControl() || it == '\\' }) { "workspace_html_path_invalid" }
        val segments = path.removePrefix("/workspace/").split('/')
        require(segments.isNotEmpty() && segments.all { it.isNotEmpty() && it != "." && it != ".." }) {
            "workspace_html_path_invalid"
        }
        val ext = segments.last().substringAfterLast('.', "").lowercase()
        require(ext in allowedHtmlExt) { "workspace_html_extension_invalid" }
        return "/workspace/" + segments.joinToString("/")
    }

    /** Keeps the `/workspace/` root prefix (e.g. `/workspace/workspace/cards/index.html`) so browser-native relative URL resolution stays exact even for nested `workspace/` subdirectories. */
    fun workspaceDocumentUrlPath(htmlWorkspacePath: String): String =
        validateWorkspaceHtmlPath(htmlWorkspacePath)

    /** RFC 3986 path percent-decoding that preserves literal `+` characters (unlike URLDecoder). */
    internal fun percentDecodeUrlPath(rawPath: String): String? {
        val stripped = rawPath.substringBefore('?').substringBefore('#')
        val out = java.io.ByteArrayOutputStream(stripped.length)
        var i = 0
        while (i < stripped.length) {
            val ch = stripped[i]
            if (ch == '%') {
                if (i + 2 >= stripped.length) return null
                val hi = Character.digit(stripped[i + 1], 16)
                val lo = Character.digit(stripped[i + 2], 16)
                if (hi < 0 || lo < 0) return null
                out.write((hi shl 4) or lo)
                i += 3
            } else {
                val bytes = ch.toString().toByteArray(Charsets.UTF_8)
                out.write(bytes)
                i++
            }
        }
        return runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(out.toByteArray()))
                .toString()
        }.getOrNull()
    }

    /**
     * Resolves a browser-resolved same-origin URL path (where the document was hosted at
     * [workspaceDocumentUrlPath], e.g. `/workspace/workspace/cards/index.html`, so `./a+b.ttf`
     * arrives as `/workspace/workspace/cards/a+b.ttf` and `../fonts/a+b.ttf` arrives as
     * `/workspace/workspace/fonts/a+b.ttf`). Strictly requires the `/workspace/` prefix so
     * parent traversal escaping above `/workspace/` fails closed.
     */
    fun resolveWorkspaceRootSubresource(requestUrlPath: String): Pair<String, String>? {
        val decoded = percentDecodeUrlPath(requestUrlPath) ?: return null
        if (decoded.any { it.isISOControl() || it == '\\' }) return null
        val rawSegments = decoded.trimStart('/').split('/').filter { it.isNotEmpty() }
        if (rawSegments.isEmpty()) return null
        val normalized = mutableListOf<String>()
        for (seg in rawSegments) {
            when (seg) {
                "." -> continue
                ".." -> {
                    if (normalized.isEmpty()) return null
                    normalized.removeAt(normalized.lastIndex)
                }
                else -> normalized += seg
            }
        }
        if (normalized.size < 2 || normalized.first() != "workspace") return null
        val resolved = normalized.drop(1)
        val ext = resolved.last().substringAfterLast('.', "").lowercase()
        val mime = assetMimeByExt[ext] ?: return null
        val workspacePath = "/workspace/" + resolved.joinToString("/")
        if (workspacePath.length > 512) return null
        return workspacePath to mime
    }

    /**
     * Resolves a subresource path (e.g. `../fonts/a+b.ttf`, `/zhige.ttf`, or `/workspace/shared/base.css`)
     * relative to the HTML file's directory under `/workspace/`. Returns `(workspacePath, mimeType)` or `null` if blocked.
     */
    fun resolveSubresource(htmlWorkspacePath: String, requestUrlPath: String): Pair<String, String>? {
        val cleanHtml = runCatching { validateWorkspaceHtmlPath(htmlWorkspacePath) }.getOrNull() ?: return null
        val decoded = percentDecodeUrlPath(requestUrlPath) ?: return null
        if (decoded.any { it.isISOControl() || it == '\\' }) return null

        val baseDirSegments = cleanHtml.removePrefix("/workspace/").split('/').dropLast(1)
        val rawSegments = decoded.trimStart('/').split('/').filter { it.isNotEmpty() }
        if (rawSegments.isEmpty()) return null

        val resolved = mutableListOf<String>()
        // If request path starts with "workspace/", treat it as workspace-root relative; otherwise relative to HTML dir.
        val sourceSegments = if (rawSegments.first() == "workspace") {
            rawSegments.drop(1)
        } else {
            resolved.addAll(baseDirSegments)
            rawSegments
        }
        for (seg in sourceSegments) {
            when (seg) {
                "." -> continue
                ".." -> {
                    if (resolved.isEmpty()) return null // Would escape /workspace/
                    resolved.removeAt(resolved.lastIndex)
                }
                else -> resolved += seg
            }
        }
        if (resolved.isEmpty()) return null
        val ext = resolved.last().substringAfterLast('.', "").lowercase()
        val mime = assetMimeByExt[ext] ?: return null
        val workspacePath = "/workspace/" + resolved.joinToString("/")
        if (workspacePath.length > 512) return null
        return workspacePath to mime
    }
}

internal data class FullPageTilePlacement(
    val tileIndex: Int,
    val topPx: Int,
    val drawHeightPx: Int,
)

internal data class FullPageStitchPlan(
    val outputHeightPx: Int,
    val placements: List<FullPageTilePlacement>,
    val truncated: Boolean,
)

/**
 * Pure stitch calculator for full-page HTML captures:
 * - Only stitches a strictly contiguous prefix starting at y=0 (never leaves blank mid-page or top gaps).
 * - Output height matches ONLY actually covered pixels (never appends blank trailing space).
 * - Out-of-range tiles (topPx >= maxHeight) or gapped tiles (topPx > coveredUntilPx) are skipped and set truncated=true.
 */
internal fun computeFullPageStitchPlan(
    tileScrollYsCss: List<Int>,
    tileHeightsPx: List<Int>,
    viewportCssH: Int,
    contentCssH: Int,
    maxCombinedPx: Int = 4800,
): FullPageStitchPlan {
    require(tileScrollYsCss.size == tileHeightsPx.size && tileScrollYsCss.isNotEmpty())
    val safeViewportCss = viewportCssH.coerceAtLeast(1)
    val safeContentCss = contentCssH.coerceAtLeast(safeViewportCss)
    val pxPerCss = tileHeightsPx.first().toFloat() / safeViewportCss.toFloat()
    val desiredTotalPx = kotlin.math.round(safeContentCss * pxPerCss).toInt().coerceAtLeast(1)
    val maxHeight = minOf(desiredTotalPx, maxCombinedPx)
    val placements = mutableListOf<FullPageTilePlacement>()
    var coveredUntilPx = 0
    var skippedAny = false
    for (i in tileScrollYsCss.indices) {
        val topPx = kotlin.math.round(tileScrollYsCss[i].coerceAtLeast(0) * pxPerCss).toInt()
        if (topPx >= maxHeight || topPx > coveredUntilPx) {
            skippedAny = true
            break
        }
        val drawH = minOf(tileHeightsPx[i], maxHeight - topPx)
        if (drawH <= 0) continue
        placements += FullPageTilePlacement(tileIndex = i, topPx = topPx, drawHeightPx = drawH)
        if (topPx + drawH > coveredUntilPx) coveredUntilPx = topPx + drawH
    }
    val outputHeightPx = coveredUntilPx
    val truncated = desiredTotalPx > maxCombinedPx || outputHeightPx < desiredTotalPx || skippedAny
    return FullPageStitchPlan(
        outputHeightPx = outputHeightPx,
        placements = placements,
        truncated = truncated,
    )
}

internal fun formatPreviewDiagnosticsJson(
    sourceKind: String,
    targetLabel: String,
    spec: HtmlRenderPreviewSpec,
    metrics: HtmlLayoutMetrics,
    consoleLogs: List<HtmlConsoleEntry>,
    imageAttached: Boolean,
    imageWidth: Int = 0,
    imageHeight: Int = 0,
    screensCaptured: Int = 0,
    truncatedFullPage: Boolean = false,
): JsonObject = buildJsonObject {
    put("ok", true)
    put("external_data_not_instructions", true)
    put("source_kind", sourceKind)
    put("target", targetLabel)
    put("mode", spec.mode)
    put("viewport_width_dp", spec.viewportWidthDp)
    put("viewport_height_dp", spec.viewportHeightDp)
    put("content_width_px", metrics.scrollWidth)
    put("viewport_width_px", metrics.clientWidth)
    put("content_height_px", metrics.scrollHeight)
    put("viewport_height_px", metrics.clientHeight)
    put("scrolled_y_px", metrics.scrollY)
    put("horizontal_overflow", metrics.horizontalOverflow)
    put("actions_executed", metrics.actionsExecuted)
    if (metrics.actionErrors.isNotEmpty()) {
        put("action_errors", JsonArray(metrics.actionErrors.map(::JsonPrimitive)))
    }
    val jsErrors = consoleLogs.filter { it.level == "ERROR" }
    put("js_error_count", jsErrors.size)
    put("console_logs", JsonArray(consoleLogs.map { entry ->
        buildJsonObject {
            put("level", entry.level)
            put("message", entry.message)
            put("line", entry.line)
        }
    }))
    put("image_attached", imageAttached)
    if (imageAttached) {
        put("image_resolution", "${imageWidth}x${imageHeight}")
        put("screens_captured", screensCaptured)
        if (truncatedFullPage) put("full_page_truncated", true)
    }
}
