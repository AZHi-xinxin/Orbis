package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginPackageFormatTest {
    @get:Rule val temp = TemporaryFolder()
    private val manifest = """{"name":"demo","title":"示例","summary":"摘要","introduction":"说明","code":"PRIVATE_VALUE"}"""

    private fun importError(json: String): String {
        val error = assertThrows(IllegalArgumentException::class.java) {
            decodePluginPackage(json.byteInputStream())
        }
        assertEquals("plugin_package_invalid", pluginError(error))
        return pluginErrorText(error).also { assertFalse(it.contains("PRIVATE_VALUE")) }
    }

    @Test
    fun unknownManifestFieldGivesSameGuidanceInFileAndToolWithoutSaving() {
        val json = manifest.replace("\"summary\"", "\"description\"")
        val message = importError("""{"manifest":$json}""")
        assertTrue(message, message.contains("manifest.description"))
        assertTrue(message, message.contains("summary") && message.contains("introduction"))
        val repo = PluginRepository(File(temp.root, "orbis-plugins/owner"))
        val error = assertThrows(IllegalArgumentException::class.java) {
            proposePluginFromToolArgs(repo, buildJsonObject {
                put("manifest", pluginJson.parseToJsonElement(json))
                put("expected_revision", 0)
            })
        }
        val receipt = pluginToolFailureReceipt(error)
        assertEquals("plugin_package_invalid", receipt.getValue("error").jsonPrimitive.content)
        assertEquals(message, receipt.getValue("message").jsonPrimitive.content)
        assertTrue(repo.snapshot().entries.isEmpty())
    }

    @Test
    fun wrapperAndSyntaxErrorsExplainWhatToFix() {
        for (version in listOf("\"1.0.0\"", "2", "null", "true")) {
            val message = importError("""{"version":$version,"manifest":$manifest}""")
            assertTrue(message, message.contains("version") && message.contains("整数 1"))
        }
        val top = importError("""{"extra":"PRIVATE_VALUE","manifest":$manifest}""")
        assertTrue(top, listOf("extra", "format", "version", "manifest").all { it in top })
        assertTrue(importError("""{"format":"other","manifest":$manifest}""").contains("orbis-plugin"))
        assertTrue(importError("{}").contains("manifest"))
        assertTrue(importError("""{"manifest":$manifest""").contains("JSON"))
    }

    @Test
    fun nestedIssuesIdentifyListIndexAndExpectedType() {
        fun check(field: String, path: String, expected: String) {
            val message = importError("""{"manifest":${manifest.dropLast(1)},$field}}""")
            assertTrue(message, path in message && expected in message)
        }
        check(""""permissions":["notify",42]""", "manifest.permissions[1]", "字符串")
        check(""""modules":{"helper":{}}""", "manifest.modules.helper", "字符串")
        check(""""tools":[{"name":"go","description":"说明"}]""", "manifest.tools[0].code", "必填")
        check(""""events":[{"event":"timer","code":"return","intervalSeconds":"often"}]""",
            "manifest.events[0].intervalSeconds", "整数")
        check(""""page":{"actions":[{"title":"PRIVATE_VALUE"}]}""", "manifest.page.actions[0].title", "label")
        check(""""parameters":[]""", "manifest.parameters", "对象")
    }

    @Test
    fun acceptedDefaultsAndOpenSchemaPropertiesRemainIntact() {
        val json = """${manifest.dropLast(1)},"parameters":{"type":"object","custom":{"description":"可用"}}}"""
        val decoded = decodePluginPackage("""{"manifest":$json}""".byteInputStream())
        assertEquals("可用", decoded.parameters.getValue("custom").jsonObject.getValue("description").jsonPrimitive.content)
        assertEquals(decoded, decodePluginPackage("""{"version":"1","manifest":$json}""".toByteArray()))
        assertEquals(decoded, decodePluginPackage(encodePluginPackage(decoded).toByteArray()))
    }

    @Test
    fun guideListsTheExactRequiredAndOptionalManifestFields() {
        val schema = PluginManifest.serializer().descriptor
        val fields = (0 until schema.elementsCount).partition { !schema.isElementOptional(it) }
        fun names(indexes: List<Int>) = indexes.joinToString("、") { schema.getElementName(it) }
        assertTrue("version（整数 1）" in PLUGIN_API_GUIDE)
        assertTrue("manifest 必填字段为 ${names(fields.first)}。可选字段为 ${names(fields.second)}。" in PLUGIN_API_GUIDE)
    }
}
