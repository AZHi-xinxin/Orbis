package me.rerere.rikkahub.data.orbis

import android.content.pm.ActivityInfo

internal const val SPECTRUM_ORIENTATION_MESSAGE = "spectrum.orientation"
internal const val SPECTRUM_EXIT_MESSAGE = "spectrum.exit"

internal enum class OrbisSpectrumOrientation { LANDSCAPE, PORTRAIT, AUTO }

/** Strict parser for `window.prompt("spectrum.orientation", "landscape"|"portrait"|"auto")`. */
internal fun parseSpectrumOrientationPrompt(defaultValue: String?): OrbisSpectrumOrientation? =
    when (defaultValue) {
        "landscape" -> OrbisSpectrumOrientation.LANDSCAPE
        "portrait" -> OrbisSpectrumOrientation.PORTRAIT
        "auto" -> OrbisSpectrumOrientation.AUTO
        else -> null
    }

/** Strict parser for `window.prompt("spectrum.exit", "1")`. */
internal fun parseSpectrumExitPrompt(defaultValue: String?): Boolean = defaultValue == "1"

/**
 * Generates an idempotent host-side JS snippet for Star Sea embedded inside Orbis:
 * - Keeps `<canvas>` and `#guides` 100% edge-to-edge aligned while nudging HUD bars clear of any display cutout;
 * - Turns the top-left `ORBIS` wordmark into an accessible click-to-exit trigger (`spectrum.exit`);
 * - Shows a subtle fading hint ("↑ 点击这里退出漫游") once on entry directly beneath the `ORBIS` logo.
 */
internal fun formatSpectrumHostChromeScript(
    cutoutTopCssPx: Int,
    cutoutRightCssPx: Int,
    cutoutBottomCssPx: Int,
    cutoutLeftCssPx: Int,
    showExitHint: Boolean,
): String {
    val top = cutoutTopCssPx.coerceIn(0, 200)
    val right = cutoutRightCssPx.coerceIn(0, 200)
    val bottom = cutoutBottomCssPx.coerceIn(0, 200)
    val left = cutoutLeftCssPx.coerceIn(0, 200)
    val css = buildString {
        append("header .wordmark{pointer-events:auto!important;cursor:pointer;position:relative;")
        append("padding:4px 8px 4px 2px;margin:-4px 0 -4px -2px;border-radius:12px;")
        append("-webkit-tap-highlight-color:transparent;transition:opacity .18s,transform .18s}")
        append("header .wordmark:active{opacity:.72;transform:scale(.98)}")
        append("#orbisExitHint{position:absolute;left:4px;top:calc(100% + 4px);white-space:nowrap;")
        append("pointer-events:none;font-size:11px;line-height:1.25;letter-spacing:.12em;")
        append("color:rgba(245,220,176,.92);text-shadow:0 1px 6px rgba(3,5,16,.96),0 0 14px rgba(3,5,16,.85);")
        append("opacity:0;transition:opacity .75s ease}")
        append("#orbisExitHint.visible{opacity:1}")
        append(".plain #orbisExitHint{opacity:0!important}")
        if (top > 0) {
            val headerTop = top + 6
            append("header,.mobile header{top:${headerTop}px!important}")
            append("#signals,.mobile #signals{top:${headerTop + 48}px!important}")
        }
        if (left > 0) {
            val safeLeft = left + 8
            append("header,.mobile header,footer,.mobile footer{left:max(var(--edge),${safeLeft}px)!important}")
            append("#info,.mobile #info,#orbitalNote,.mobile #orbitalNote{left:max(calc(var(--edge) + 14px),${safeLeft + 6}px)!important}")
            append("#movePad,.mobile #movePad{left:max(12px,${safeLeft}px)!important}")
        }
        if (right > 0) {
            val safeRight = right + 8
            append("header,.mobile header,footer,.mobile footer,#signals,.mobile #signals{right:max(var(--edge),${safeRight}px)!important}")
        }
        if (bottom > 0) {
            val safeBottom = bottom + 10
            append("footer,.mobile footer{bottom:max(18px,${safeBottom}px)!important}")
            append("#caption,.mobile #caption{bottom:max(6px,${bottom + 2}px)!important}")
        }
    }
    val escapedCss = kotlinx.serialization.json.JsonPrimitive(css).toString()
    val showFlag = if (showExitHint) "true" else "false"
    return """(function(){
var s=document.getElementById('orbis-host-chrome');
if(!s){s=document.createElement('style');s.id='orbis-host-chrome';(document.head||document.documentElement).appendChild(s);}
s.textContent=$escapedCss;
var wm=document.querySelector('header .wordmark');
if(!wm)return false;
if(wm.dataset.orbisExitBound!=='1'){
wm.dataset.orbisExitBound='1';
wm.setAttribute('role','button');
wm.setAttribute('tabindex','0');
wm.setAttribute('aria-label','退出星海漫游');
wm.title='点击退出星海漫游';
var fireExit=function(e){if(e){e.stopPropagation();}window.prompt('$SPECTRUM_EXIT_MESSAGE','1');};
wm.addEventListener('click',fireExit);
wm.addEventListener('keydown',function(e){if(e.key==='Enter'||e.key===' '){e.preventDefault();fireExit(e);}});
}
if($showFlag&&wm.dataset.orbisExitHintShown!=='1'){
wm.dataset.orbisExitHintShown='1';
var hint=document.getElementById('orbisExitHint');
if(!hint){
hint=document.createElement('span');
hint.id='orbisExitHint';
hint.setAttribute('aria-hidden','true');
hint.textContent='↑ 点击这里退出漫游';
wm.appendChild(hint);
}
setTimeout(function(){if(hint.isConnected)hint.classList.add('visible');},350);
setTimeout(function(){
if(!hint.isConnected)return;
hint.classList.remove('visible');
setTimeout(function(){if(hint.isConnected&&!hint.classList.contains('visible'))hint.hidden=true;},850);
},4400);
}
return true;
})();"""
}

internal fun OrbisSpectrumOrientation.targetScreenOrientation(originalOrientation: Int): Int =
    when (this) {
        OrbisSpectrumOrientation.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        OrbisSpectrumOrientation.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        OrbisSpectrumOrientation.AUTO -> originalOrientation
    }

/**
 * Manages host Activity screen orientation strictly within one Star Spectrum roaming session.
 * Captures the pre-roaming orientation once and restores it on `auto` or on leaving roaming,
 * leaving other host pages untouched when orientation was never changed.
 */
internal class OrbisSpectrumOrientationController(
    private val canApply: () -> Boolean,
    private val readOrientation: () -> Int,
    private val writeOrientation: (Int) -> Boolean,
) {
    private var savedOrientation: Int? = null
    private var overridden: Boolean = false
    private var closed: Boolean = false

    fun apply(request: OrbisSpectrumOrientation): Boolean {
        if (closed || !canApply()) return false
        val original = savedOrientation ?: runCatching { readOrientation() }.getOrNull()?.also {
            savedOrientation = it
        } ?: return false
        return when (request) {
            OrbisSpectrumOrientation.LANDSCAPE, OrbisSpectrumOrientation.PORTRAIT -> {
                val target = request.targetScreenOrientation(original)
                val ok = runCatching { writeOrientation(target) }.getOrDefault(false)
                if (ok) overridden = true
                ok
            }
            OrbisSpectrumOrientation.AUTO -> {
                if (!overridden) {
                    true
                } else {
                    val ok = runCatching { writeOrientation(original) }.getOrDefault(false)
                    if (ok) overridden = false
                    ok
                }
            }
        }
    }

    fun restore() {
        closed = true
        val original = savedOrientation ?: return
        if (!overridden) return
        overridden = false
        runCatching { writeOrientation(original) }
    }
}
