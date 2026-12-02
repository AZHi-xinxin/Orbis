package me.rerere.rikkahub.data.orbis.theme

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** Public, bundled documentation only. Never collect the user's theme library or Settings. */
internal const val THEME_AUTHORING_KIT_ASSET = "orbis/theme-authoring-kit.zip"
internal const val THEME_AUTHORING_KIT_FILENAME = "Orbis-主题制作指南与示例.zip"
private const val THEME_AUTHORING_KIT_MAX_BYTES = 8 * 1024 * 1024

/** Read the complete bundled asset before writing the user-selected document. Streams belong to caller. */
internal fun exportThemeAuthoringKit(input: InputStream, output: OutputStream) {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        check(bytes.size().toLong() + count <= THEME_AUTHORING_KIT_MAX_BYTES) { "theme_guide_asset_invalid" }
        bytes.write(buffer, 0, count)
    }
    val complete = bytes.toByteArray()
    check(complete.size >= 4 && complete[0] == 0x50.toByte() && complete[1] == 0x4b.toByte() &&
        complete[2] == 3.toByte() && complete[3] == 4.toByte()) { "theme_guide_asset_invalid" }
    output.write(complete)
    output.flush()
}
