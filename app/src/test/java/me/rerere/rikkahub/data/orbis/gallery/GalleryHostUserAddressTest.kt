package me.rerere.rikkahub.data.orbis.gallery

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GalleryHostUserAddressTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun roleAndOwnerRejectionsUseAddressWhileImportedFormAndStoredAnswersStayOriginal() = runBlocking {
        val repository = GalleryRepository(File(temporary.root, "orbis-gallery/owner"))
        val raw = """{"version":1,"respondent":"human","description":"人类导入的原说明","questions":[{"id":"q1","text":"人类原题","type":"text","options":[],"required":false}]}"""
        val item = repository.save("人类作品原题名", "questionnaire", raw, "human")
        val originalAnswer = repository.submit(item.id, item.current.revision, "human", mapOf("q1" to listOf("人类填写的原答案")))
        val originalAnswerBytes = repository.answerPage(originalAnswer.id, 0)
        val original = repository.snapshot()
        val address = HostUserAddress("昕昕人类")
        val tools = createGalleryTools({ repository }, true, address)
        val defaults = createGalleryTools({ error("not called") }, true)
        assertEquals(defaults.map { it.description }, tools.map { it.description })
        assertEquals(defaults.map { it.hostApproval }, tools.map { it.hostApproval })
        suspend fun invoke(action: String, args: JsonObject) = Json.parseToJsonElement(
            (tools.single { it.name == "orbis_gallery_$action" }.execute(args).single() as UIMessagePart.Text).text).jsonObject
        val answer = invoke("answer", buildJsonObject {
            put("id", item.id); put("expected_revision", item.current.revision)
            put("answers", buildJsonObject { put("q1", JsonArray(listOf(JsonPrimitive("AI不能代填人类")))) })
        })
        assertFalse(answer.getValue("ok").jsonPrimitive.boolean)
        assertEquals("不能代填另一方的答案。昕昕人类答案只能在原生表单中由本人提交。", answer.getValue("message").jsonPrimitive.content)
        val deletion = invoke("delete", buildJsonObject { put("id", item.id); put("expected_revision", item.current.revision) })
        assertFalse(deletion.getValue("ok").jsonPrimitive.boolean)
        assertEquals("AI 只能删除自己创建的作品；昕昕人类导入的内容请由昕昕人类在格子中删除。", deletion.getValue("message").jsonPrimitive.content)
        assertEquals(original, repository.snapshot())
        assertEquals(raw, repository.body(item.id))
        assertEquals(originalAnswerBytes, repository.answerPage(originalAnswer.id, 0))
        assertEquals("human", repository.snapshot().items.single().author)
        assertEquals("human", repository.snapshot().answers.single().actor)
        assertEquals("不能代填另一方的答案。人类答案只能在原生表单中由本人提交。", galleryErrorText(IllegalStateException("gallery_answer_role")))
    }
}
