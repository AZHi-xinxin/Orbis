package me.rerere.rikkahub.data.orbis.visual

import android.content.Context
import android.content.ContextWrapper
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.data.orbis.gallery.*
import me.rerere.rikkahub.data.orbis.character.*
import me.rerere.rikkahub.data.ai.tools.createCharacterTool
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class VisualPreviewFamiliesDeviceTest {
    private val base get() = InstrumentationRegistry.getInstrumentation().targetContext
    private suspend fun owned(block: suspend (Context, Assistant) -> Unit) {
        val root=File(base.cacheDir,"visual-families-${UUID.randomUUID()}").apply {mkdirs()}
        val context=object: ContextWrapper(base) {
            override fun getFilesDir()=root
            override fun getApplicationContext(): Context=this
        }
        try {block(context,Assistant(name="合成设计者"))} finally {root.deleteRecursively()}
    }
    private fun pixels(parts: List<UIMessagePart>, label: String): String {
        val image=parts.filterIsInstance<UIMessagePart.Image>().firstOrNull()
        assertNotNull(parts.toString(),image)
        val file=File(Uri.parse(image!!.url).path!!)
        val bmp=BitmapFactory.decodeFile(file.path)
        assertNotNull(bmp);assertEquals(1080,bmp.width)
        val copy=File(base.cacheDir,"axu-preview-$label.png");file.copyTo(copy,overwrite=true)
        bmp.recycle()
        return MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString(""){"%02x".format(it)}
    }
    private fun receipt(parts:List<UIMessagePart>)=Json.parseToJsonElement((parts.first() as UIMessagePart.Text).text).jsonObject
    @Test fun themeDraftPublishApplyAndRevisionKeepAuthorshipAndReturnUpdatedActualMeter()=runBlocking {
        owned {context,assistant ->
            val store=openThemes(context,assistant.id.toString())
            val tool=withVisualPreview(themeTool({store},{true}),true) {renderVisualPreview(context,assistant,Settings(),it)}
            val body=ThemePackage(name="完整主题",colors=ThemeColors(background="#152132",surface="#20334A",text="#FFFFFF",textSecondary="#BBCCDD"),
                chrome=ThemeChrome(contextMeter=ThemeContextMeter(color="#AAEEDD",width=2f,segments=8)),
                bubbles=ThemeBubbles(voiceAssistant=ThemeBubble(bg="#20334A",text="#FFFFFF",padding=6)),
                interfaceTheme=ThemeInterface(surface=ThemeSurface(opacity=.3f)))
            val draft=tool.execute(buildJsonObject {put("action","write");put("body",themeJson.encodeToJsonElement(body).toString())})
            assertNotEquals(draft.toString(),JsonPrimitive(false),receipt(draft)["ok"])
            val id=receipt(draft).getValue("id").jsonPrimitive.content
            val first=pixels(draft,"theme-draft");assertNull(store.snapshot().active)
            val pub=tool.execute(buildJsonObject {put("action","publish");put("id",id);put("expected_revision",1)})
            pixels(pub,"theme-published");assertEquals("published_not_applied",receipt(pub)["status"]?.jsonPrimitive?.content)
            val apply=tool.execute(buildJsonObject {put("action","apply");put("id",id);put("revision",2)})
            pixels(apply,"theme-pending");assertNull(store.snapshot().active);assertNotNull(store.snapshot().pending)
            val patch=tool.execute(buildJsonObject {put("action","patch");put("id",id);put("expected_revision",2)
                put("body","""{"chrome":{"contextMeter":{"color":"#FF4422","width":6,"segments":1}}}""")})
            assertNotEquals(first,pixels(patch,"meter-revised"));assertEquals(1,store.snapshot().entries.size)
            assertEquals(ThemeRef(id,2),store.snapshot().pending)
            // A later draft cannot replace the immutable version requested by apply.
            val old=tool.execute(buildJsonObject {put("action","apply");put("id",id);put("revision",2)})
            assertEquals(pixels(apply,"theme-pending"),pixels(old,"theme-old-exact"))
        }
    }
    @Test fun htmlPublishPatchAndWidgetMutationReturnNewPixelsFromOwnedVersion()=runBlocking {
        owned {context,assistant ->
            val store=openGallery(context,assistant.id.toString())
            val draft=store.begin("合成HTML","html","ai")
            store.append(draft.id,0,"""<meta name="viewport" content="width=device-width,initial-scale=1"><style>html,body{margin:0;height:100%;background:#126A99;color:white}</style><h1>真实作品</h1>""","ai")
            fun tool(action:String)=withVisualPreview(Tool("orbis_gallery_$action","",execute={
                listOf(UIMessagePart.Text(executeGalleryTool(store,action,it).toString()))}),true) {
                renderVisualPreview(context,assistant,Settings(),it)
            }
            val published=tool("publish").execute(buildJsonObject {put("draft_id",draft.id)})
            val old=pixels(published,"gallery-published")
            val id=receipt(published)["item"]!!.jsonObject["id"]!!.jsonPrimitive.content
            val updated=tool("patch").execute(buildJsonObject {put("id",id);put("expected_revision",1);put("old_text","#126A99");put("new_text","#663355")})
            assertNotEquals(old,pixels(updated,"gallery-revised"));assertTrue(store.snapshot().answers.isEmpty())
            val character=openCharacterStore(context,assistant.id.toString())
            val widget=withVisualPreview(createCharacterTool({character}),true){renderVisualPreview(context,assistant,Settings(),it)}
            val first=widget.execute(buildJsonObject {put("action","set_greeting");put("expected_revision",0);put("text","第一版桌面台词")})
            val second=widget.execute(buildJsonObject {put("action","set_greeting");put("expected_revision",1);put("text","第二版：现在看得到我的设计了")})
            assertNotEquals(pixels(first,"widget-first"),pixels(second,"widget-revised"))
            assertEquals(2L,character.read().revision)
        }
    }
    @Test fun nativePaletteAndAnimatedFrameHaveExactColorsAndMultipleTimeLabels()=runBlocking {
        owned {context,assistant ->
            val meter=ThemeContextMeter(color="#99CCDD",width=3f)
            val motion=ThemeMotion(durationMs=2000,alternate=true,frames=listOf(ThemeKeyframe(0f),ThemeKeyframe(1f,x=25f)))
            val frame=ThemeDrawing(layers=listOf(ThemeVectorLayer("M10 5 L25 5 L25 15 L10 15 Z",fill="#FF3300",motion=motion)))
            fun native(color:String)=ThemeNativeDefinition("色盘回图",color,contextMeter=meter,contextFrame=frame).theme(assistant.id.toString())
            suspend fun render(color:String)=renderVisualPreview(context,assistant,Settings(themeId="unchanged"),
                VisualPreviewRequest("orbis_theme",buildJsonObject {put("action","native_write")},
                    buildJsonObject {put("native_theme",themeJson.encodeToJsonElement(native(color)))},0))
            val a=render("#355588");val b=render("#883355")
            assertEquals(2,a.filterIsInstance<UIMessagePart.Image>().size)
            assertTrue(a.filterIsInstance<UIMessagePart.Text>().last().text.contains("1000ms"))
            assertNotEquals(pixels(a,"native-frame0"),pixels(b,"native-revised"))
            val images=a.filterIsInstance<UIMessagePart.Image>()
            assertFalse(File(Uri.parse(images[0].url).path!!).readBytes().contentEquals(File(Uri.parse(images[1].url).path!!).readBytes()))
        }
    }
}
