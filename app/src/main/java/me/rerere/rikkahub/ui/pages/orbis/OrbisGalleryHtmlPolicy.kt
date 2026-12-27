package me.rerere.rikkahub.ui.pages.orbis

import java.util.UUID

/** Gallery-only presentation defaults. The stored artwork and mini-game renderer are unchanged. */
internal class OrbisGalleryHtmlPolicy(
    nonce: String = UUID.randomUUID().toString(),
    val allowSameOriginStaticSubresources: Boolean = false,
    documentPath: String = "/artwork.html",
) {
    init { require(nonce.matches(Regex("[a-zA-Z0-9-]{1,80}"))) }
    val origin = "https://gallery-$nonce.orbis-gallery.invalid"
    private val normalizedDocumentPath = normalizeDocumentUrlPath(documentPath)
    val pageUrl = "$origin$normalizedDocumentPath"
    val csp: String get() = if (allowSameOriginStaticSubresources) WORKSPACE_PREVIEW_CSP else CSP

    fun isDocument(url: String?, mainFrame: Boolean, method: String): Boolean =
        mainFrame && method == "GET" && url == pageUrl

    fun sameOriginSubresourcePath(url: String?, mainFrame: Boolean, method: String): String? {
        if (!allowSameOriginStaticSubresources || mainFrame || method != "GET" || url == null) return null
        val prefix = "$origin/"
        if (!url.startsWith(prefix)) return null
        val path = url.removePrefix(origin)
        return path.takeIf { it.startsWith("/") && it != normalizedDocumentPath }
    }

    companion object {
        private fun normalizeDocumentUrlPath(raw: String): String {
            require(raw.startsWith("/") && raw.length <= 512 && raw.none { it.isISOControl() || it == '\\' }) {
                "gallery_document_path_invalid"
            }
            val segments = raw.removePrefix("/").split('/')
            require(segments.isNotEmpty() && segments.all { it.isNotEmpty() && it != "." && it != ".." }) {
                "gallery_document_path_invalid"
            }
            return "/" + segments.joinToString("/") { encodeUrlPathSegment(it) }
        }

        private fun encodeUrlPathSegment(segment: String): String {
            val out = StringBuilder(segment.length)
            for (b in segment.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt() and 0xff
                val unreserved = (c in 'A'.code..'Z'.code) || (c in 'a'.code..'z'.code) ||
                    (c in '0'.code..'9'.code) || c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
                if (unreserved) out.append(c.toChar())
                else out.append("%%%02X".format(c))
            }
            return out.toString()
        }
        // Reuse the restrictive policy, not the mini-game page wrapper or its native bridge.
        const val CSP = OrbisMiniGamePolicy.CSP
        const val WORKSPACE_PREVIEW_CSP =
            "default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; " +
                "img-src 'self' data: blob:; font-src 'self' data:; connect-src 'none'; " +
                "frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none';"
        val BOOTSTRAP get() = OrbisMiniGamePolicy.BOOTSTRAP

        /** Prefix only: author CSS/viewport later in the document can override these defaults. */
        fun hostedHtml(source: String, extraHeadScript: String? = null): String =
            "<!doctype html><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
                "<meta http-equiv=\"x-dns-prefetch-control\" content=\"off\">" +
                "<style>html{height:100%;}body{margin:0;height:100%;min-height:100%;}</style>" +
                "<script>$BOOTSTRAP</script>" +
                (extraHeadScript?.let { "<script>$it</script>" }.orEmpty()) +
                source
    }
}

internal fun gallerySandboxNotice(scriptsEnabled: Boolean): String =
    "离线沙箱 · 无网络 / 持久存储 / 文件访问 / 宿主工具权限。" +
        if (scriptsEnabled) "当前已启用 JavaScript；Canvas 等能力由设备内核决定，请保留兼容兜底。弹层请使用页内元素。"
        else "当前 WebView 缺少安全脚本隔离能力，已关闭 JavaScript，仅显示静态 HTML/CSS；可更新系统 WebView 后再试。"

/** Do not load a page into a zero-sized native viewport and freeze its startup measurements. */
internal fun galleryViewportReady(width: Int, height: Int): Boolean = width > 0 && height > 0
