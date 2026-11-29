package me.rerere.rikkahub.data.orbis.shizuku

import java.io.*
import org.junit.Assert.*
import org.junit.Test
import me.rerere.rikkahub.data.orbis.plugins.*

class ShizukuWireTest {
    @Test fun interleavedLargeOutputAndSplitUtf8SurvivePipeFrames() {
        val data = ByteArrayOutputStream(); val out = DataOutputStream(data)
        val text = "阿止🙂\n".repeat(150000); val raw = text.toByteArray()
        raw.asList().chunked(8192).forEach { chunk ->
            ShizukuWire.write(out, ShizukuWire.STDOUT, chunk.toByteArray())
            ShizukuWire.write(out, ShizukuWire.STDERR, "err\n".toByteArray())
        }
        ShizukuWire.write(out, ShizukuWire.EXIT, "7".toByteArray())
        val result = ShizukuWire.read(data.toByteArray().inputStream())
        assertEquals(text, result.stdout); assertEquals(7, result.exitCode)
        assertEquals("err\n".repeat((raw.size+8191)/8192), result.stderr)
    }
    @Test fun disconnectedStreamCannotBeReportedAsSuccess() {
        val data = ByteArrayOutputStream()
        ShizukuWire.write(DataOutputStream(data), ShizukuWire.STDOUT, "partial".toByteArray())
        assertThrows(EOFException::class.java) { ShizukuWire.read(data.toByteArray().inputStream()) }
    }
    @Test fun processStartErrorIsNotAnEmptySuccessfulResponse() {
        val data = ByteArrayOutputStream()
        ShizukuWire.write(DataOutputStream(data), ShizukuWire.ERROR, "permission denied".toByteArray())
        assertEquals("permission denied",assertThrows(IllegalStateException::class.java) {
            ShizukuWire.read(data.toByteArray().inputStream()) }.message)
    }
    @Test fun launchDoesNotInterpolateShellOperatorsFromPackageName() {
        for (pkg in listOf("a.b;id", "a.b'", "\$(id)", "a/b", ""))
            assertThrows(IllegalArgumentException::class.java) { shizukuLaunchCommand(pkg, 0) }
        assertTrue(shizukuLaunchCommand("org.orbis.agent.dev", 10).contains("--user 10"))
        assertEquals("'a'\\''b'", shizukuShellQuote("a'b"))
    }
    @Test fun pluginAndroidShellIsSeparateFromWorkspaceTerminalPermission() {
        assertEquals("shizuku", pluginNativePermission("shizuku.exec"))
        assertEquals("shizuku", pluginNativePermission("shizuku.status"))
        assertEquals("shizuku", pluginNativePermission("shizuku.launch"))
        PluginManifest("android_shell","测试","说明","说明","return orbis.shizuku.status();",permissions=listOf("shizuku")).validate()
        assertNotEquals("shell", pluginNativePermission("shizuku.exec"))
    }
}
