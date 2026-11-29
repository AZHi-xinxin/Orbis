package me.rerere.rikkahub.data.orbis.shizuku

import java.io.*

/** Streams output through a pipe, rather than putting potentially large output in a Binder parcel. */
internal object ShizukuWire {
    const val STDOUT = 1
    const val STDERR = 2
    const val EXIT = 3
    const val ERROR = 4
    data class Result(val stdout: String, val stderr: String, val exitCode: Int)

    fun write(output: DataOutputStream, channel: Int, bytes: ByteArray, size: Int = bytes.size) = synchronized(output) {
        output.writeInt(channel)
        output.writeInt(size)
        output.write(bytes, 0, size)
        output.flush()
    }

    fun read(input: InputStream): Result {
        val stream = DataInputStream(input)
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        while (true) {
            val channel = stream.readInt() // EOF without EXIT is interruption, never success.
            val size = stream.readInt()
            require(size >= 0) { "shizuku_invalid_frame" }
            val bytes = ByteArray(size)
            stream.readFully(bytes)
            when (channel) {
                STDOUT -> stdout.write(bytes)
                STDERR -> stderr.write(bytes)
                EXIT -> return Result(stdout.toString("UTF-8"), stderr.toString("UTF-8"), bytes.toString(Charsets.UTF_8).toInt())
                ERROR -> error(bytes.toString(Charsets.UTF_8))
                else -> error("shizuku_invalid_frame")
            }
        }
    }
}

internal fun shizukuShellQuote(value: String) = "'" + value.replace("'", "'\\''") + "'"

internal fun shizukuLaunchCommand(packageName: String, userId: Int): String {
    require(packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) { "shizuku_invalid_package" }
    val pkg = shizukuShellQuote(packageName)
    // Resolve in Android, so disabled/missing launchers return the actual platform error.
    return "component=\$(cmd package resolve-activity --brief --user $userId -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $pkg | tail -n 1); " +
        "case \"\$component\" in */*) am start --user $userId -n \"\$component\" ;; *) printf '%s\\n' \"\$component\" >&2; exit 1 ;; esac"
}
