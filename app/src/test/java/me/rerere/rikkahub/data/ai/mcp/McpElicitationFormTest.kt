package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class McpElicitationFormTest {
    @Test
    fun booleanRequiresActualAnswerEvenWhenSuggestedDefaultIsTrue() {
        val form = form("""{"approved":{"type":"boolean","default":true}}""", """["approved"]""")
        assertEquals(setOf("approved"), errors(form, "{}").keys)
        assertTrue(errors(form, """{"approved":true}""").isEmpty())
        assertTrue(errors(form, """{"approved":false}""").isEmpty())
        assertFalse(errors(form, """{"approved":"true"}""").isEmpty())
        assertFalse(errors(form, """{"approved":null}""").isEmpty())
    }

    @Test
    fun requiredChecksPresenceAndAnswersRejectExtraFieldsAndWrongTypes() {
        val form = form("""{"text":{"type":"string"},"n":{"type":"number"}}""", """["text"]""")
        assertEquals(setOf("text"), errors(form, "{}").keys)
        assertTrue(errors(form, """{"text":""}""").isEmpty())
        assertEquals(setOf("extra"), errors(form, """{"text":"","extra":true}""").keys)
        assertEquals(setOf("n"), errors(form, """{"text":"ok","n":"12"}""").keys)
        assertFalse(errors(form, """{"text":12}""").isEmpty())
    }

    @Test
    fun stringLengthsCountUnicodeCodePoints() {
        val form = form("""{"text":{"type":"string","minLength":2,"maxLength":3}}""")
        assertTrue(errors(form, """{"text":"😀舟"}""").isEmpty())
        assertFalse(errors(form, """{"text":"😀"}""").isEmpty())
        assertFalse(errors(form, """{"text":"😀😀😀😀"}""").isEmpty())
    }

    @Test
    fun numericBoundsKeepDecimalPrecisionAndIntegerMeaning() {
        val form = form("""{"n":{"type":"number","minimum":9007199254740993,"maximum":9007199254740993.1},"i":{"type":"integer"}}""")
        assertTrue(errors(form, """{"n":9007199254740993.01,"i":1.0}""").isEmpty())
        assertFalse(errors(form, """{"n":9007199254740992.999}""").isEmpty())
        assertFalse(errors(form, """{"n":9007199254740993.10001}""").isEmpty())
        assertFalse(errors(form, """{"i":1.01}""").isEmpty())
        assertFalse(errors(form, """{"i":true}""").isEmpty())
    }

    @Test
    fun legacyAndTitledEnumsReturnValuesRatherThanLabels() {
        val form = form("""{"a":{"type":"string","enum":["x","y"],"enumNames":["First","Second"]},"b":{"type":"string","oneOf":[{"const":"yes","title":"允许"},{"const":"no","title":"拒绝"}]}}""")
        assertEquals("First", form.fields[0].options[0].title)
        assertEquals("允许", form.fields[1].options[0].title)
        assertTrue(errors(form, """{"a":"x","b":"no"}""").isEmpty())
        assertEquals(setOf("a", "b"), errors(form, """{"a":"First","b":"拒绝"}""").keys)
    }

    @Test
    fun multiSelectChecksUniqueAllowedStringsAndCardinality() {
        val form = form("""{"p":{"type":"array","items":{"type":"string","enum":["a","b","c"]},"minItems":1,"maxItems":2}}""")
        assertTrue(errors(form, """{"p":["a","b"]}""").isEmpty())
        listOf("[]", "[\"a\",\"a\"]", "[\"other\"]", "[1]", "[\"a\",\"b\",\"c\"]", "\"a\"").forEach {
            assertFalse(it, errors(form, """{"p":$it}""").isEmpty())
        }
    }

    @Test
    fun titledMultiSelectDefaultIsValidatedButNeverFillsMissingAnswer() {
        val form = form("""{"p":{"type":"array","items":{"anyOf":[{"const":"a","title":"甲"},{"const":"b","title":"乙"}]},"default":["a"]}}""", """["p"]""")
        assertEquals("甲", form.fields.single().options.first().title)
        assertEquals(Json.parseToJsonElement("[\"a\"]"), form.fields.single().defaultValue)
        assertFalse(errors(form, "{}").isEmpty())
        assertTrue(errors(form, """{"p":[]}""").isEmpty())
    }

    @Test
    fun standardFormatsCheckCalendarDatesTimezoneAndAbsoluteUri() {
        val form = form("""{"e":{"type":"string","format":"email"},"u":{"type":"string","format":"uri"},"d":{"type":"string","format":"date"},"t":{"type":"string","format":"date-time"}}""")
        assertTrue(errors(form, """{"e":"user+tag@example.org","u":"https://example.org/path?q=1","d":"2024-02-29","t":"2024-02-29T12:34:56+08:00"}""").isEmpty())
        assertTrue(errors(form, """{"u":"mailto:user@example.org","t":"2024-02-29t12:34:56z"}""").isEmpty())
        assertEquals(setOf("e", "u", "d", "t"), errors(form, """{"e":"a..b@example.org","u":"/relative","d":"2023-02-29","t":"2024-02-29T12:34:56"}""").keys)
        assertFalse(errors(form, """{"t":"2024-02-29T12:34Z"}""").isEmpty())
        assertFalse(errors(form, """{"e":"a<b@example.org"}""").isEmpty())
    }

    @Test
    fun unsupportedSchemaConstraintsAreRejectedInsteadOfIgnored() {
        listOf(
            """{"type":"object","properties":{}}""",
            """{"type":"string","pattern":".*"}""",
            """{"type":"number","multipleOf":2}""",
            """{"type":["string","null"]}""",
            """{"type":"string","format":"password"}""",
            """{"type":"array","items":{"type":"object"}}""",
            """{"type":"string","readOnly":true}""",
        ).forEach(::invalidField)
        invalidSchema("""{"type":"object","properties":{},"additionalProperties":true}""")
        invalidSchema("""{"type":"object","properties":{},"allOf":[]}""")
    }

    @Test
    fun malformedRequiredListsAndPropertyMapsAreRejected() {
        invalidSchema("""{"type":"object","properties":{},"required":["missing"]}""")
        invalidSchema("""{"type":"object","properties":{"p":{"type":"string"}},"required":["p","p"]}""")
        invalidSchema("""{"type":"object","properties":{},"required":[1]}""")
        invalidSchema("""{"type":"object","properties":[]}""")
        invalidSchema("""{"type":"object","properties":{"p":true}}""")
    }

    @Test
    fun contradictoryBoundsAndInvalidDefaultsAreRejected() {
        listOf(
            """{"type":"string","minLength":2,"maxLength":1}""",
            """{"type":"number","minimum":2,"maximum":1}""",
            """{"type":"integer","default":1.5}""",
            """{"type":"boolean","default":"true"}""",
            """{"type":"number","minimum":2,"default":1}""",
            """{"type":"string","default":null}""",
            """{"type":"array","items":{"enum":["a"]},"minItems":2}""",
            """{"type":"array","items":{"enum":["a","b"]},"minItems":2,"maxItems":1}""",
            """{"type":"array","items":{"enum":["a"]},"default":["b"]}""",
        ).forEach(::invalidField)
    }

    @Test
    fun emptyDuplicateAmbiguousOrMalformedEnumsAreRejected() {
        listOf(
            """{"type":"string","enum":[]}""",
            """{"type":"string","enum":["a","a"]}""",
            """{"type":"string","enum":["a"],"enumNames":[]}""",
            """{"type":"string","enumNames":["A"]}""",
            """{"type":"string","enum":["a"],"oneOf":[{"const":"b"}]}""",
            """{"type":"string","oneOf":[{"const":1,"title":"one"}]}""",
            """{"type":"array","items":{"enum":["a"],"anyOf":[{"const":"b"}]}}""",
        ).forEach(::invalidField)
    }

    @Test
    fun emptyConfirmationsAndOptionalOmissionsAreValidButNullIsNotOmission() {
        assertTrue(errors(parseMcpElicitationForm(obj("""{"type":"object"}""")), "{}").isEmpty())
        val form = form("""{"s":{"type":"string"},"b":{"type":"boolean"},"n":{"type":"number"}}""")
        assertTrue(errors(form, "{}").isEmpty())
        assertEquals(setOf("s", "b", "n"), errors(form, """{"s":null,"b":null,"n":null}""").keys)
    }

    @Test
    fun fieldOptionAndStringLimitsRejectExcessiveInput() {
        invalidSchema(buildJsonObject {
            put("type", "object")
            put("properties", JsonObject((1..33).associate { "f$it" to obj("""{"type":"string"}""") }))
        })
        val choices = JsonArray((1..129).map { JsonPrimitive("v$it") })
        invalidField("""{"type":"string","enum":$choices}""")
        invalidField("""{"type":"string","maxLength":4097}""")
        val form = form("""{"s":{"type":"string"}}""")
        val content = buildJsonObject { put("s", "x".repeat(4097)) }
        assertEquals(setOf("s"), validateMcpElicitationForm(form, content).keys)
    }

    @Test
    fun optionBudgetIsForWholeFormRatherThanEachField() {
        val choices = JsonArray((1..65).map { JsonPrimitive("v$it") })
        invalidSchema("""{"type":"object","properties":{"a":{"type":"string","enum":$choices},"b":{"type":"string","enum":$choices}}}""")
    }

    @Test
    fun defaultsAndEnumsMustSatisfyAllDeclaredStringConstraints() {
        invalidField("""{"type":"string","minLength":2,"default":"a"}""")
        invalidField("""{"type":"string","format":"email","default":"invalid"}""")
        invalidField("""{"type":"string","minLength":2,"enum":["a","long"]}""")
        val form = form("""{"s":{"type":"string","maxLength":2,"default":"ok"}}""")
        assertEquals(JsonPrimitive("ok"), form.fields.single().defaultValue)
    }

    private fun form(properties: String, required: String = "[]") =
        parseMcpElicitationForm(obj("""{"type":"object","properties":$properties,"required":$required}"""))

    private fun errors(form: McpElicitationForm, content: String) = validateMcpElicitationForm(form, obj(content))

    private fun invalidField(field: String) = invalidSchema("""{"type":"object","properties":{"p":$field}}""")

    private fun invalidSchema(schema: String) = invalidSchema(obj(schema))

    private fun invalidSchema(schema: JsonObject) {
        try {
            parseMcpElicitationForm(schema)
            fail("Expected unsupported/invalid schema to be rejected: $schema")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }

    private fun obj(value: String) = Json.parseToJsonElement(value).jsonObject
}
