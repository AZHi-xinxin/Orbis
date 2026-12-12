package me.rerere.ai.ui

/** A literal address for the local user in host-authored prose, frozen for one request. */
data class HostUserAddress(private val raw: String = "") {
    val value: String = normalize(raw)
    val human: String get() = value.ifEmpty { "人类" }
    val user: String get() = value.ifEmpty { "用户" }

    /**
     * Only accepts a fixed host template whose “人类” refers to this local user.
     * Never pass assembled messages, user text, external documents, tool data, or group rules.
     * Interpolate those values after rendering the fixed template.
     */
    fun template(text: String): String = if (value.isEmpty()) text else text.replace("人类", value)

    companion object {
        fun isValid(raw: String): Boolean = raw.codePointCount(0, raw.length) <= 80 &&
            raw.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }

        fun normalize(raw: String): String = if (isValid(raw)) raw.trim() else ""
    }
}
