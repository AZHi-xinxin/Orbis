package me.rerere.rikkahub.data.orbis.theme

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.orbisToolDocumentation
import me.rerere.rikkahub.data.orbis.market.creationSha
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipInputStream

class ThemeAuthoringHelpTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun store() = ThemeRepository(File(temporary.root, "orbis-themes/owner")) { Long.MAX_VALUE }
    private fun query(topic: String? = null) = buildJsonObject {
        put("action", "guide"); topic?.let { put("topic", it) }
    }

    @Test fun oldGuideRetainsItsContractAndAddsOnlyDiscoverableTopics() {
        val result = executeThemeTool(store(), query())
        listOf("expression_capabilities", "expression_example", "package_spec", "native_library", "emotion",
            "body_follow", "interface", "voice_bubbles", "image_frame", "typography", "example_body", "interface_voice_example")
            .forEach { assertTrue(it, it in result) }
        assertEquals(2, result.getValue("expression_capabilities").jsonObject.getValue("version").jsonPrimitive.int)
        listOf("expression_example", "example_body", "interface_voice_example").forEach {
            parseTheme(result.getValue(it).toString())
        }
        assertEquals(themeAuthoringTopics.keys, result.getValue("authoring_topics").jsonObject.keys)
        assertTrue(result.getValue("format_handoff").jsonPrimitive.content.contains("topic=overview"))
        assertFalse(File(temporary.root, "orbis-themes").exists())
    }

    @Test fun requestedTopicsAreCompleteBoundedAndTheirMinimalExamplesReallyDecode() {
        assertEquals(setOf("overview", "formats", "palette", "design", "drawing", "materials", "expression", "zip", "handoff", "fonts", "limits"), themeAuthoringTopics.keys)
        themeAuthoringTopics.keys.forEach { topic ->
            val result = executeThemeTool(store(), query(topic))
            assertEquals(topic, result.getValue("topic").jsonPrimitive.content)
            assertTrue(result.getValue("ok").jsonPrimitive.boolean)
            assertTrue(result.getValue("content").jsonPrimitive.content.isNotBlank())
            assertTrue(topic, result.toString().toByteArray().size < 16 * 1024)
            assertFalse("legacy full guide must not be appended to each topic", "package_spec" in result)
        }
        val palette = executeThemeTool(store(), query("palette")).getValue("minimal_example")
        assertTrue(parseLocalThemeFile(palette.toString().toByteArray()) is LocalThemeFile.Palette)
        val design = executeThemeTool(store(), query("design")).getValue("minimal_example")
        assertTrue(parseLocalThemeFile(design.toString().toByteArray()) is LocalThemeFile.Design)
        val formats = executeThemeTool(store(), query("formats")).getValue("content").jsonPrimitive.content
        assertTrue(formats.contains("CustomTheme") && formats.contains("ThemePackage") && formats.contains("orbis-creation"))
        val zip = executeThemeTool(store(), query("zip")).getValue("content").jsonPrimitive.content
        assertTrue(zip.contains("不能null"))
        assertTrue(zip.contains("manifest.json"))
        assertTrue(zip.contains("\"sha256\":\"真实hash\""))
    }

    @Test fun toolSchemaAdvertisesOptionalTopicAndActualToolReadsWithoutApprovalOrWrites() = runBlocking {
        val tool = themeTool({ store() }, { true })
        val schema = tool.parameters() as InputSchema.Obj
        assertEquals(listOf("action"), schema.required)
        assertEquals(themeAuthoringTopics.keys,
            schema.properties.getValue("topic").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content }.toSet())
        assertFalse(tool.needsApproval(query("handoff")))
        val result = tool.execute(query("handoff")).filterIsInstance<UIMessagePart.Text>().single().text
            .let(Json::parseToJsonElement).jsonObject
        assertTrue(result.getValue("ok").jsonPrimitive.boolean)
        assertTrue(result.getValue("content").jsonPrimitive.content.contains("外界AI无需连接Orbis"))
        assertFalse(File(temporary.root, "orbis-themes").exists())
        assertTrue(orbisToolDocumentation.getValue("orbis_theme").summary.contains("topic=overview"))
        assertFalse(orbisToolDocumentation.getValue("orbis_theme").summary.contains("provenance"))
    }

    @Test fun badTopicsAndCrossActionParametersFailWithoutReadingOrChangingThemeState() {
        for (raw in listOf(query("missing"), buildJsonObject { put("action", "guide"); put("topic", 3) },
            buildJsonObject { put("action", "list"); put("topic", "palette") })) {
            val failure = runCatching { executeThemeTool(store(), raw) }.exceptionOrNull()
            assertTrue(failure is ThemeParameterException)
        }
        assertFalse(File(temporary.root, "orbis-themes").exists())
    }

    @Test fun actualBundledKitContainsOnlyPublicThemeFilesAndTheAlreadyTestedExamplesExactly() {
        val bytes = File("src/main/assets/orbis/theme-authoring-kit.zip").readBytes()
        assertEquals("cdda1f129db410debf862e22eaf8263e0d333026e8b31e0c5d88a14e5aa0df4f", creationSha(bytes))
        assertTrue(bytes.size < 8 * 1024 * 1024)
        val files = linkedMapOf<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                assertFalse(entry.isDirectory)
                assertFalse(entry.name.startsWith("/") || entry.name.split('/').any { it == ".." || it == "." })
                assertNull(files.put(entry.name, zip.readBytes()))
            }
        }
        assertEquals(17, files.size)
        assertFalse("manifest.json" in files) // This outer kit is for reading, not a theme import.
        val publicRoot = setOf("00-资料包怎么用.txt", "给AI的Orbis主题制作与导入指南.txt", "给AI的主题制作请求模板.txt",
            "01-月下星笺-系统色盘.json", "02-月下星笺-晨光-无资源主题.json", "03-月下星笺-深夜-完整主题.zip")
        assertEquals(publicRoot, files.keys.filter { '/' !in it }.toSet())
        assertTrue(files.keys.all { it in publicRoot || it.startsWith("源文件/") })
        assertTrue(files.keys.none { it.contains("409") || it.contains("receipt", true) || it.contains("settings", true) })
        for ((publicName, fixture) in listOf("01-月下星笺-系统色盘.json" to "palette.json",
            "02-月下星笺-晨光-无资源主题.json" to "light-theme.json", "03-月下星笺-深夜-完整主题.zip" to "moon-letter.zip")) {
            val expected = checkNotNull(javaClass.classLoader!!.getResourceAsStream("theme-guide-examples/$fixture")).use { it.readBytes() }
            assertArrayEquals(expected, files.getValue(publicName))
        }
        assertTrue(files.getValue("给AI的Orbis主题制作与导入指南.txt").toString(Charsets.UTF_8).contains("不能null"))
        assertTrue(files.getValue("00-资料包怎么用.txt").toString(Charsets.UTF_8).contains("不是直接导入"))
    }
}
