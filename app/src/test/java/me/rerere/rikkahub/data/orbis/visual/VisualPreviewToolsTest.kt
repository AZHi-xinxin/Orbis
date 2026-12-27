package me.rerere.rikkahub.data.orbis.visual

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class VisualPreviewToolsTest {
    @Test fun catalogImageIsNotMisinterpretedAsAThemeRevisionEvenWithPreviewRequested() = runBlocking {
        var renders = 0
        val image = UIMessagePart.Image("file:///public-catalog.jpg")
        val wrapped = withVisualPreview(Tool("orbis_theme", "", execute = {
            listOf(UIMessagePart.Text("""{"ok":true,"status":"public_asset_catalog"}"""), image)
        }), true) { renders++; error("catalog_has_no_theme_revision") }
        val result = wrapped.execute(Json.parseToJsonElement("""{"action":"assets_catalog","page":0,"preview":true}"""))
        assertEquals(image, result.last()); assertEquals(0, renders)
        assertFalse(wantsVisualPreview("orbis_theme", Json.parseToJsonElement(
            """{"action":"assets_download","preview":true}""").jsonObject))
    }
    @Test fun successfulMutationIsNotRepeatedWhenPreviewFails() = runBlocking {
        var writes = 0
        val original = UIMessagePart.Text("""{"ok":true,"item":{"id":"art","revision":2}}""")
        val tool = Tool("orbis_gallery_patch", "", execute = { writes++; listOf(original) })
        val wrapped = withVisualPreview(tool, true) { error("render_failed") }
        val result = wrapped.execute(JsonObject(emptyMap()))
        assertEquals(1,writes); assertEquals(original,result.first())
        assertTrue((result.last() as UIMessagePart.Text).text.contains("不要重复写入"))
    }
    @Test fun ordinaryReadDoesNotRenderAndExplicitReadUsesTheSameRound() = runBlocking {
        var reads = 0; var rendered = 0
        val tool = Tool("orbis_theme", "", execute = { args ->
            assertFalse("preview" in args.jsonObject); assertFalse("preview_page" in args.jsonObject)
            reads++; listOf(UIMessagePart.Text("""{"ok":true,"id":"t"}"""))
        })
        val wrapped = withVisualPreview(tool,true) { request -> rendered++; assertEquals(2, request.page)
            listOf(UIMessagePart.Image("file:///preview.png")) }
        wrapped.execute(Json.parseToJsonElement("""{"action":"read","id":"t"}""")); assertEquals(0,rendered)
        val result = wrapped.execute(Json.parseToJsonElement("""{"action":"read","id":"t","preview":true,"preview_page":2}"""))
        assertEquals(2,reads); assertEquals(1,rendered); assertTrue(result.last() is UIMessagePart.Image)
    }
    @Test fun failedWriteAndNonVisionNeverPretendToSee() = runBlocking {
        var rendered=0
        val failed = Tool("orbis_gallery_publish", "", execute={listOf(UIMessagePart.Text("""{"ok":false}"""))})
        val result = withVisualPreview(failed,true) { rendered++; emptyList() }.execute(JsonObject(emptyMap()))
        assertEquals(1,result.size); assertEquals(0,rendered)
        val success = failed.copy(execute={listOf(UIMessagePart.Text("""{"ok":true}"""))})
        val nonVision = withVisualPreview(success,false) { rendered++; emptyList() }.execute(JsonObject(emptyMap()))
        assertEquals(0,rendered); assertTrue((nonVision.last() as UIMessagePart.Text).text.contains("不能判断颜色"))
    }
    @Test fun wrapperKeepsOriginalApprovalAndSelectionGuards() {
        val tool=Tool("orbis_theme","",needsApproval={it.jsonObject["action"]==JsonPrimitive("apply")},
            isApprovalCurrent={false},isSelected={false},execute={emptyList()})
        val wrapped=withVisualPreview(tool,true){emptyList()}
        assertFalse(wrapped.isSelected()); assertFalse(wrapped.isApprovalCurrent())
        assertTrue(wrapped.needsApproval(Json.parseToJsonElement("""{"action":"apply","preview":true}""")))
    }
    @Test fun explicitFalseSkipsOnlyTheImageAndInvalidOptionsDoNotExecute() = runBlocking {
        var writes=0; var renders=0
        val tool=withVisualPreview(Tool("orbis_gallery_patch","",execute={writes++;listOf(UIMessagePart.Text("""{"ok":true}"""))}),true) {
            renders++;emptyList()
        }
        tool.execute(Json.parseToJsonElement("""{"preview":false}"""))
        assertEquals(1,writes);assertEquals(0,renders)
        for(raw in listOf("""{"preview":"true"}""","""{"preview_page":21}""","""{"preview_page":-1}""")) {
            assertTrue(runCatching {tool.execute(Json.parseToJsonElement(raw))}.isFailure)
        }
        assertEquals(1,writes)
    }
    @Test fun visualRendererTimeoutDoesNotCancelCallerOrRepeatWrite() = runBlocking {
        var writes = 0
        val original = UIMessagePart.Text("""{"ok":true,"item":{"id":"art","revision":3}}""")
        val tool = Tool("orbis_gallery_patch", "", execute = { writes++; listOf(original) })
        val wrapped = withVisualPreview(tool, true) { throw IllegalStateException("visual_renderer_timeout") }
        val result = wrapped.execute(JsonObject(emptyMap()))
        assertEquals(1, writes)
        assertEquals(original, result.first())
        val text = (result.last() as UIMessagePart.Text).text
        assertTrue(text.contains("可视预览超时"))
        assertTrue(text.contains("不要重复写入"))
    }
}
