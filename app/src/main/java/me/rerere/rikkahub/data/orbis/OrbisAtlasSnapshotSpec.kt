package me.rerere.rikkahub.data.orbis

import java.security.MessageDigest
import java.time.Instant
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isOrbisInternalInput
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas
import me.rerere.rikkahub.data.orbis.integration.ATLAS_HEX64_REGEX

internal const val ORBIS_ATLAS_SNAPSHOT_TOOL = "orbis_atlas_snapshot"

internal enum class AtlasSnapshotAction(val wire: String) {
    CAPTURE("capture"),
    STATUS("status"),
}

internal enum class AtlasSnapshotSource(val wire: String) {
    AUTO("auto"),
    ST("st"),
    LOCAL("local"),
}

internal enum class AtlasSpectrumViewPreset(
    val wire: String,
    val label: String,
    val dataViewId: Int?,
    val aliases: Set<String>,
) {
    SPIRAL("spiral", "旋臂总览", 0, setOf("spiral", "overview", "default", "旋臂", "旋臂总览", "总览")),
    VISTA("vista", "远眺全景", 13, setOf("vista", "far", "panorama", "远眺", "远眺全景", "远景", "全景")),
    EDGE("edge", "星盘侧影", 1, setOf("edge", "side", "silhouette", "侧影", "星盘侧影")),
    NEBULA("nebula", "星云深处", 2, setOf("nebula", "cloud", "星云", "星云深处")),
    CORE("core", "银心", 12, setOf("core", "center", "black_hole", "blackhole", "银心", "黑洞")),
    COMPANION("companion", "工具伴星系", -2, setOf("companion", "tools", "satellite", "伴星", "伴星系", "工具伴星系")),
    STAR("star", "单星特写", null, setOf("star", "single", "close_up", "closeup", "单星", "单星特写", "特写")),
    ;

    companion object {
        fun parse(raw: String): AtlasSpectrumViewPreset? {
            val key = raw.trim().lowercase()
            return entries.firstOrNull { key in it.aliases }
        }
    }
}

internal enum class AtlasSnapshotAspect(
    val wire: String,
    val widthPx: Int,
    val heightPx: Int,
) {
    LANDSCAPE("landscape", 1024, 576),
    PORTRAIT("portrait", 576, 1024),
    SQUARE("square", 768, 768),
    ;

    companion object {
        fun parse(raw: String): AtlasSnapshotAspect? = when (raw.trim().lowercase()) {
            "landscape", "wide", "16:9", "横屏" -> LANDSCAPE
            "portrait", "vertical", "9:16", "竖屏" -> PORTRAIT
            "square", "1:1", "方形", "正方形" -> SQUARE
            else -> null
        }
    }
}

internal data class AtlasSnapshotRequest(
    val action: AtlasSnapshotAction = AtlasSnapshotAction.CAPTURE,
    val source: AtlasSnapshotSource = AtlasSnapshotSource.AUTO,
    val view: AtlasSpectrumViewPreset = AtlasSpectrumViewPreset.SPIRAL,
    val localStyle: OrbisAtlasDisplayMode = OrbisAtlasDisplayMode.GALAXY,
    val aspect: AtlasSnapshotAspect = AtlasSnapshotAspect.LANDSCAPE,
    val starIndex1Based: Int? = null,
    val starType: String? = null,
    val yaw: Double? = null,
    val pitch: Double? = null,
    val zoom: Double? = null,
    val memoryRef: String? = null,
)

internal data class ResolvedSpectrumStar(
    val sortedIndex: Int,
    val displayOrder: Int,
    val originalIndex: Int,
    val type: String,
    val familyName: String,
    val storedAt: String,
    val visitId: Int,
)

internal class AtlasCapturedJpeg(
    val bytes: ByteArray,
    val widthPx: Int,
    val heightPx: Int,
)

internal class AtlasSnapshotException(val code: String, message: String = atlasSnapshotErrorHint(code)) : Exception(message)

internal fun atlasSnapshotErrorHint(code: String): String = when (code) {
    "atlas_invalid_arguments" -> "请核对参数。单星可按 memory_ref、star_index 或 star_type 选择。"
    "atlas_model_no_vision" -> "当前模型不支持直接看图，已返回星图结构统计；如需查看实际星图画面请切换到支持图片的视觉模型。"
    "atlas_st_not_configured" -> "尚未配置或启用 ST 星图连接（或授权已暂停），可改用 source=\"local\" 查看本机记忆星盘，或引导人类在「记忆星盘 → 连接设置」配置 ST 星图。"
    "atlas_st_unauthorized" -> "ST 星图授权无效或已撤销，请人类在「记忆星盘 → 连接设置」检查授权。"
    "atlas_st_unavailable" -> "暂时无法连接 ST 星图服务，请稍后重试或改用 source=\"local\" 查看本机星盘。"
    "atlas_star_not_found" -> "请在当前授权星图中核对记忆引用、星点序号或类别。"
    "atlas_capture_blank" -> "星海 WebGL 画面未能正常渲染出有效帧，请稍后重试。"
    "atlas_capture_timeout" -> "星海 WebGL 渲染超时，请稍后重试。"
    "atlas_capture_failed" -> "截取星图画面失败，请稍后重试。"
    else -> "星图截屏暂时不可用，请稍后重试。"
}

private val ALLOWED_ATLAS_SNAPSHOT_KEYS = setOf(
    "action", "source", "view", "style", "aspect", "star_index", "star_type", "memory_ref", "yaw", "pitch", "zoom",
)

private val ATLAS_MEMORY_REF = Regex("atlas-[0-9a-f]{24}")
private val ATLAS_MEMORY_REF_FINDER = Regex("(?i)(?<![0-9a-zA-Z_-])atlas-[0-9a-f]{24}(?![0-9a-zA-Z_-])")

/**
 * Locked current-turn human `atlas-<24hex>` reference scope, bound to the exact input message IDs
 * captured when tool definitions are created for a generation or approval-resume run.
 */
internal data class HumanAtlasRefScope(
    val messageRefs: Map<kotlin.uuid.Uuid, Set<String>>,
) {
    val refs: Set<String> get() = messageRefs.values.flatten().toSet()
    fun isEmpty(): Boolean = messageRefs.isEmpty()
}

/**
 * Extracts explicit `atlas-<24hex>` references from a single live human message.
 * Rejects non-user, automatic/sentinel event, recalled, synthetic, and internal-input messages.
 */
internal fun extractHumanMessageAtlasRefs(msg: UIMessage): Set<String> {
    if (msg.role != MessageRole.USER ||
        msg.orbisEvent != null ||
        msg.orbisRecalled ||
        msg.isSynthetic ||
        msg.isOrbisInternalInput()
    ) return emptySet()
    val found = LinkedHashSet<String>()
    msg.parts.forEach { part ->
        if (part is UIMessagePart.Text &&
            !part.isOrbisMiniGameChatTurnMessagePart() &&
            !part.isOrbisMiniGameBanterContext()
        ) {
            ATLAS_MEMORY_REF_FINDER.findAll(part.text).forEach { match ->
                found.add(match.value.lowercase())
            }
        }
    }
    return found
}

/**
 * Captures explicit `atlas-<24hex>` references from the CURRENT turn's human input messages,
 * keyed by each source message's UUID.
 *
 * Stops immediately upon encountering any assistant message, sentinel/automatic event, recalled
 * message, synthetic message, or internal host input so recalling or triggering an automatic wake
 * can never reach backward to inherit an older human turn's reference.
 */
internal fun captureCurrentTurnHumanAtlasRefScope(
    messages: List<UIMessage>,
    isAutomaticWake: Boolean = false,
): HumanAtlasRefScope {
    if (isAutomaticWake || messages.isEmpty()) return HumanAtlasRefScope(emptyMap())
    var cursor = messages.lastIndex
    // Allow skipping at most one trailing in-flight ASSISTANT reply for the active turn.
    if (messages[cursor].role == MessageRole.ASSISTANT) {
        cursor--
    }
    if (cursor < 0) return HumanAtlasRefScope(emptyMap())
    val byId = LinkedHashMap<kotlin.uuid.Uuid, Set<String>>()
    while (cursor >= 0) {
        val msg = messages[cursor]
        if (msg.role != MessageRole.USER ||
            msg.orbisEvent != null ||
            msg.orbisRecalled ||
            msg.isSynthetic ||
            msg.isOrbisInternalInput()
        ) break
        val refs = extractHumanMessageAtlasRefs(msg)
        if (refs.isNotEmpty()) {
            byId[msg.id] = refs
        }
        cursor--
    }
    return HumanAtlasRefScope(byId)
}

/**
 * Re-verifies that a requested `atlas-<24hex>` reference belongs to one of the locked source
 * message IDs for this run AND that at least one such source message still exists live, unrecalled,
 * non-synthetic, and still contains the exact reference.
 */
internal fun verifyLiveHumanAtlasRefScope(
    lockedScope: HumanAtlasRefScope,
    liveMessages: List<UIMessage>,
    memoryRef: String,
): Boolean {
    val normalized = memoryRef.trim().lowercase()
    if (normalized.isEmpty() || lockedScope.isEmpty()) return false
    val allowedIds = lockedScope.messageRefs.filterValues { normalized in it }.keys
    if (allowedIds.isEmpty()) return false
    val liveById = liveMessages.associateBy { it.id }
    return allowedIds.any { id ->
        val liveMsg = liveById[id] ?: return@any false
        normalized in extractHumanMessageAtlasRefs(liveMsg)
    }
}

/**
 * Extracts explicit `atlas-<24hex>` memory references sent by the human in the CURRENT turn only.
 * Never scans assistant messages, tool outputs, recalled/synthetic/sentinel events, or earlier turns.
 */
internal fun extractCurrentTurnHumanAtlasRefs(
    messages: List<UIMessage>,
    isAutomaticWake: Boolean = false,
): Set<String> = captureCurrentTurnHumanAtlasRefScope(messages, isAutomaticWake).refs

/** Derive a display handle from the scoped ST node, never the database id or its current order. */
internal fun Atlas.Snapshot.memoryRefAt(index: Int): String? {
    val id = stars.getOrNull(index)?.id?.takeIf(ATLAS_HEX64_REGEX::matches) ?: return null
    val digest = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.US_ASCII))
    return "atlas-" + digest.toHexString(0, 12)
}

internal fun Atlas.Snapshot.copyRefForPrompt(value: String?, generation: Int): String? {
    val (index, epoch) = parseSpectrumLinePrompt(value, stars.size) ?: return null
    return if (epoch == generation) memoryRefAt(index) else null
}

internal fun normalizeSpectrumStarType(raw: String): String? = when (raw.trim().lowercase()) {
    "情感", "emotion", "星焰" -> "情感"
    "学习", "learning", "潮海" -> "学习"
    "规划", "planning", "星环" -> "规划"
    "工具", "tool", "tool-card", "tool_card", "岩月" -> "工具"
    else -> null
}

internal fun spectrumFamilyNameForType(type: String): String = when (type) {
    "情感" -> "星焰"
    "学习" -> "潮海"
    "规划" -> "星环"
    "工具" -> "岩月"
    else -> "记忆星"
}

internal fun parseAtlasSnapshotRequest(args: JsonElement): AtlasSnapshotRequest {
    val obj = args as? JsonObject ?: throw AtlasSnapshotException("atlas_invalid_arguments")
    if (obj.keys.any { it !in ALLOWED_ATLAS_SNAPSHOT_KEYS }) {
        throw AtlasSnapshotException("atlas_invalid_arguments")
    }
    fun optStr(key: String): String? {
        val el = obj[key] ?: return null
        val p = el as? JsonPrimitive ?: throw AtlasSnapshotException("atlas_invalid_arguments")
        if (!p.isString) throw AtlasSnapshotException("atlas_invalid_arguments")
        return p.content.trim().takeIf { it.isNotEmpty() }
    }
    fun optInt(key: String): Int? {
        val el = obj[key] ?: return null
        val p = el as? JsonPrimitive ?: throw AtlasSnapshotException("atlas_invalid_arguments")
        if (p.isString) throw AtlasSnapshotException("atlas_invalid_arguments")
        return p.intOrNull ?: throw AtlasSnapshotException("atlas_invalid_arguments")
    }
    fun optDouble(key: String): Double? {
        val el = obj[key] ?: return null
        val p = el as? JsonPrimitive ?: throw AtlasSnapshotException("atlas_invalid_arguments")
        if (p.isString) throw AtlasSnapshotException("atlas_invalid_arguments")
        return p.doubleOrNull?.takeIf { it.isFinite() } ?: throw AtlasSnapshotException("atlas_invalid_arguments")
    }

    val action = when (val raw = optStr("action")?.lowercase()) {
        null, "capture", "snapshot", "shot" -> AtlasSnapshotAction.CAPTURE
        "status", "info" -> AtlasSnapshotAction.STATUS
        else -> throw AtlasSnapshotException("atlas_invalid_arguments")
    }
    val source = when (val raw = optStr("source")?.lowercase()) {
        null, "auto" -> AtlasSnapshotSource.AUTO
        "st", "spectrum", "st_atlas" -> AtlasSnapshotSource.ST
        "local", "native" -> AtlasSnapshotSource.LOCAL
        else -> throw AtlasSnapshotException("atlas_invalid_arguments")
    }
    val view = optStr("view")?.let {
        AtlasSpectrumViewPreset.parse(it) ?: throw AtlasSnapshotException("atlas_invalid_arguments")
    } ?: AtlasSpectrumViewPreset.SPIRAL

    val localStyle = when (val raw = optStr("style")?.lowercase()) {
        null, "galaxy", "milky_way", "银河" -> OrbisAtlasDisplayMode.GALAXY
        "lightweight", "light", "轻量" -> OrbisAtlasDisplayMode.LIGHTWEIGHT
        else -> throw AtlasSnapshotException("atlas_invalid_arguments")
    }
    val aspect = optStr("aspect")?.let {
        AtlasSnapshotAspect.parse(it) ?: throw AtlasSnapshotException("atlas_invalid_arguments")
    } ?: AtlasSnapshotAspect.LANDSCAPE

    val starIndex = optInt("star_index")?.also {
        if (it !in 1..2000) throw AtlasSnapshotException("atlas_invalid_arguments")
    }
    val starType = optStr("star_type")?.let {
        normalizeSpectrumStarType(it) ?: throw AtlasSnapshotException("atlas_invalid_arguments")
    }
    val memoryRef = if ("memory_ref" in obj) {
        val ref = optStr("memory_ref")?.lowercase()
        if (ref == null || !ATLAS_MEMORY_REF.matches(ref) || source == AtlasSnapshotSource.LOCAL ||
            starIndex != null || starType != null || (view != AtlasSpectrumViewPreset.STAR && "view" in obj)
        ) throw AtlasSnapshotException("atlas_invalid_arguments")
        ref
    } else null
    val effectiveView = if (view == AtlasSpectrumViewPreset.SPIRAL && (starIndex != null || starType != null || memoryRef != null)) {
        AtlasSpectrumViewPreset.STAR
    } else {
        view
    }

    val yaw = optDouble("yaw")
    val pitch = optDouble("pitch")
    val zoom = optDouble("zoom")?.also {
        if (it !in Atlas.MIN_ZOOM..Atlas.MAX_ZOOM) throw AtlasSnapshotException("atlas_invalid_arguments")
    }

    return AtlasSnapshotRequest(
        action = action,
        source = source,
        view = effectiveView,
        localStyle = localStyle,
        aspect = aspect,
        starIndex1Based = starIndex,
        starType = starType,
        memoryRef = memoryRef,
        yaw = yaw,
        pitch = pitch,
        zoom = zoom,
    )
}

/**
 * Matches `spectrum.html` `readMap()` exact chronological ordering:
 * `order.sort((a,b) => (nodes[a].t ?? -1) - (nodes[b].t ?? -1) || a - b)`
 * and `visitId = i => i + (i < 9 ? 3 : 5)`.
 */
internal fun resolveSpectrumStarTarget(
    snapshot: Atlas.Snapshot,
    starIndex1Based: Int? = null,
    starType: String? = null,
    memoryRef: String? = null,
): ResolvedSpectrumStar? {
    if (snapshot.stars.isEmpty()) return null
    val ordered = snapshot.stars.indices.sortedWith(
        compareBy<Int> { idx ->
            runCatching { Instant.parse(snapshot.stars[idx].storedAt).toEpochMilli() }.getOrDefault(-1L)
        }.thenBy { it }
    )
    val sortedIndex = when {
        memoryRef != null -> ordered.indices.singleOrNull { snapshot.memoryRefAt(ordered[it]) == memoryRef } ?: return null
        starIndex1Based != null -> {
            val target = starIndex1Based - 1
            if (target !in ordered.indices) return null
            target
        }
        starType != null -> {
            ordered.indices.lastOrNull { pos -> snapshot.stars[ordered[pos]].type == starType } ?: return null
        }
        else -> ordered.lastIndex
    }
    val origIdx = ordered[sortedIndex]
    val star = snapshot.stars[origIdx]
    val visitId = sortedIndex + if (sortedIndex < 9) 3 else 5
    return ResolvedSpectrumStar(
        sortedIndex = sortedIndex,
        displayOrder = sortedIndex + 1,
        originalIndex = origIdx,
        type = star.type,
        familyName = spectrumFamilyNameForType(star.type),
        storedAt = star.storedAt,
        visitId = visitId,
    )
}

internal const val SPECTRUM_CAPTURE_READY_PROMPT = "spectrum.capture.ready"
internal const val SPECTRUM_CAPTURE_FAULT_PROMPT = "spectrum.capture.fault"
internal const val SPECTRUM_CAPTURE_DONE_PROMPT = "spectrum.capture.done"

private val SPECTRUM_CAPTURE_BOOTSTRAP_SCRIPT = """
<script>
(function(){
  const origMM = window.matchMedia ? window.matchMedia.bind(window) : null;
  window.matchMedia = function(query){
    if (typeof query === 'string' && query.indexOf('prefers-reduced-motion') !== -1) {
      return {
        matches: true, media: query, onchange: null,
        addListener: function(){}, removeListener: function(){},
        addEventListener: function(){}, removeEventListener: function(){},
        dispatchEvent: function(){ return false; }
      };
    }
    return origMM ? origMM(query) : {
      matches: false, media: String(query || ''), onchange: null,
      addListener: function(){}, removeListener: function(){},
      addEventListener: function(){}, removeEventListener: function(){},
      dispatchEvent: function(){ return false; }
    };
  };
  window.__orbisCap = { ready: false, lastPhase: 'bootstrap', fault: null, dataUrl: null, width: 0, height: 0, armed: false, targetW: 1024, targetH: 576 };
  let _phaseFn = null;
  Object.defineProperty(window, 'starPhase', {
    configurable: true,
    get: function(){ return _phaseFn; },
    set: function(fn){
      _phaseFn = function(step){
        window.__orbisCap.lastPhase = String(step);
        const r = typeof fn === 'function' ? fn.apply(this, arguments) : undefined;
        if (step === 'ready') {
          window.__orbisCap.ready = true;
          try { window.prompt('$SPECTRUM_CAPTURE_READY_PROMPT', 'ready'); } catch (_) {}
        }
        return r;
      };
    }
  });
  let _faultFn = null;
  Object.defineProperty(window, 'starFault', {
    configurable: true,
    get: function(){ return _faultFn; },
    set: function(fn){
      _faultFn = function(ex, at){
        window.__orbisCap.fault = String((ex && ex.message) || ex || at || 'webgl_fault');
        try { window.prompt('$SPECTRUM_CAPTURE_FAULT_PROMPT', window.__orbisCap.fault); } catch (_) {}
        return typeof fn === 'function' ? fn.apply(this, arguments) : undefined;
      };
    }
  });
  const origToBlob = HTMLCanvasElement.prototype.toBlob;
  HTMLCanvasElement.prototype.toBlob = function(cb, type, quality){
    if (window.__orbisCap && window.__orbisCap.armed) {
      window.__orbisCap.armed = false;
      try {
        const tw = window.__orbisCap.targetW || this.width || 1024;
        const th = window.__orbisCap.targetH || this.height || 576;
        const out = document.createElement('canvas');
        out.width = tw;
        out.height = th;
        const ctx = out.getContext('2d');
        if (!ctx) throw new Error('2d_context_unavailable');
        ctx.fillStyle = '#040609';
        ctx.fillRect(0, 0, tw, th);
        ctx.drawImage(this, 0, 0, this.width, this.height, 0, 0, tw, th);
        window.__orbisCap.dataUrl = out.toDataURL('image/jpeg', 0.88);
        window.__orbisCap.width = tw;
        window.__orbisCap.height = th;
        try { window.prompt('$SPECTRUM_CAPTURE_DONE_PROMPT', tw + 'x' + th); } catch (_) {}
        return;
      } catch (e) {
        window.__orbisCap.fault = String((e && e.message) || e || 'capture_encode_failed');
        try { window.prompt('$SPECTRUM_CAPTURE_FAULT_PROMPT', window.__orbisCap.fault); } catch (_) {}
        return;
      }
    }
    return origToBlob.apply(this, arguments);
  };
})();
</script>
""".trimIndent()

/**
 * Injects capture-only hooks into a copy of `spectrum.html` streamed to an ephemeral capture WebView,
 * leaving the bundled asset on disk 100% unmodified and byte-identical.
 */
internal fun injectSpectrumCaptureBootstrap(rawHtml: String): String {
    val headIdx = rawHtml.indexOf("<head>", ignoreCase = true)
    if (headIdx >= 0) {
        val insertAt = headIdx + "<head>".length
        return rawHtml.substring(0, insertAt) + "\n" + SPECTRUM_CAPTURE_BOOTSTRAP_SCRIPT + "\n" + rawHtml.substring(insertAt)
    }
    val scriptIdx = rawHtml.indexOf("<script", ignoreCase = true)
    if (scriptIdx >= 0) {
        return rawHtml.substring(0, scriptIdx) + SPECTRUM_CAPTURE_BOOTSTRAP_SCRIPT + "\n" + rawHtml.substring(scriptIdx)
    }
    return SPECTRUM_CAPTURE_BOOTSTRAP_SCRIPT + "\n" + rawHtml
}

internal fun buildSpectrumCaptureViewScript(
    preset: AtlasSpectrumViewPreset,
    resolvedStar: ResolvedSpectrumStar?,
): String {
    val attrName: String
    val attrValue: Int
    if (preset == AtlasSpectrumViewPreset.STAR && resolvedStar != null) {
        attrName = "data-visit"
        attrValue = resolvedStar.visitId
    } else {
        attrName = "data-view"
        attrValue = preset.dataViewId ?: 0
    }
    return """
        (function(){
          const b = document.createElement('button');
          b.type = 'button';
          b.setAttribute('$attrName', '$attrValue');
          b.style.display = 'none';
          document.body.appendChild(b);
          b.click();
          b.remove();
          return true;
        })()
    """.trimIndent()
}

internal fun buildSpectrumTriggerCaptureScript(widthPx: Int, heightPx: Int): String = """
    (function(){
      if (!window.__orbisCap) return false;
      window.__orbisCap.dataUrl = null;
      window.__orbisCap.fault = null;
      window.__orbisCap.targetW = $widthPx;
      window.__orbisCap.targetH = $heightPx;
      setTimeout(function(){
        const shot = document.querySelector('#shot');
        if (!shot) {
          window.__orbisCap.fault = 'shot_button_missing';
          try { window.prompt('$SPECTRUM_CAPTURE_FAULT_PROMPT', 'shot_button_missing'); } catch (_) {}
          return;
        }
        window.__orbisCap.armed = true;
        if (typeof shot.onclick === 'function') shot.onclick();
        else shot.click();
        if (window.__orbisCap.armed) {
          window.__orbisCap.armed = false;
          window.__orbisCap.fault = 'shot_did_not_trigger_toBlob';
          try { window.prompt('$SPECTRUM_CAPTURE_FAULT_PROMPT', 'shot_did_not_trigger_toBlob'); } catch (_) {}
        }
      }, 60);
      return true;
    })()
""".trimIndent()
