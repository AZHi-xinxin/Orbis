package me.rerere.rikkahub.data.orbis.visual

import android.content.Context
import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.data.orbis.gallery.*
import me.rerere.rikkahub.data.orbis.character.*
import me.rerere.rikkahub.data.ai.tools.createCharacterTool

/** Owned synthetic storage and actual product mutations/renderers; no real settings or chats. */
internal class PreviewLoopbackScenario(private val context: Context, private val assistant: Assistant, private val family: String) {
    private val owner=assistant.id.toString()
    private val themes=openThemes(context,owner)
    private val gallery=openGallery(context,owner)
    private var id=""
    private var settings=Settings(themeId="synthetic-unchanged")
    private fun wrapped(tool: Tool)=withVisualPreview(tool,true) {renderVisualPreview(context,assistant,settings,it)}
    private val theme=wrapped(themeTool({themes},{true},nativeLibrary={args ->
        val candidate=themeJson.decodeFromString<ThemeNativeDefinition>(args.getValue("body").jsonPrimitive.content).theme(owner)
        settings=appendNativeTheme(settings,owner,candidate)
        check(settings.themeId=="synthetic-unchanged")
        buildJsonObject {put("ok",true);put("native_theme",themeJson.encodeToJsonElement(candidate))}
    }))
    suspend fun step(step: Int): List<UIMessagePart> {
        val parts=when(family) {
            "theme","meter" -> theme.execute(buildJsonObject {
                if(step==1) {
                    put("action","write")
                    val body=ThemePackage(name="回环合成主题",chrome=ThemeChrome(contextMeter=ThemeContextMeter(color="#995522")))
                    put("body",themeJson.encodeToJsonElement(body).toString())
                } else {
                    put("id",id);put("expected_revision",step-1)
                    put("action",if(step==2) "patch" else "publish")
                    if(step==2) put("body",if(family=="meter") """{"chrome":{"contextMeter":{"color":"#1199AA","width":6,"segments":4}}}"""
                        else """{"bubbles":{"assistant":{"bg":"#1199AA","text":"#101010"}}}""")
                }
            })
            "gallery" -> {
                val action=if(step==1) "publish" else if(step==2) "patch" else "read"
                val tool=wrapped(Tool("orbis_gallery_$action","",execute={listOf(UIMessagePart.Text(executeGalleryTool(gallery,action,it).toString()))}))
                tool.execute(buildJsonObject {
                    if(step==1) {
                        val draft=gallery.begin("回环HTML","html","ai")
                        gallery.append(draft.id,0,"<style>html,body{background:#336699;color:white}</style><h1>合成作品</h1>","ai")
                        put("draft_id",draft.id)
                    } else {
                        put("id",id)
                        if(step==2) {put("expected_revision",1);put("old_text","#336699");put("new_text","#993366")}
                        else {put("preview",true);put("revision",2)}
                    }
                })
            }
            "widget" -> wrapped(createCharacterTool({openCharacterStore(context,owner)})).execute(buildJsonObject {
                put("action","set_greeting");put("expected_revision",step-1);put("text","回环桌面台词第${step}版")
            })
            "native" -> theme.execute(buildJsonObject {
                put("action","native_write")
                put("body",themeJson.encodeToJsonElement(ThemeNativeDefinition("回环原生配色",if(step==1) "#336699" else "#993366",
                    contextMeter=ThemeContextMeter(color=if(step==1) "#FF4400" else "#0099FF"))).toString())
            })
            else -> error("unknown family")
        }
        val result=Json.parseToJsonElement((parts.first() as UIMessagePart.Text).text).jsonObject
        check(result["ok"]!=JsonPrimitive(false)) {"$family step$step: $result"}
        if(step==1) id=(if(family=="gallery") result["item"]?.jsonObject?.get("id") else result["id"])?.jsonPrimitive?.content.orEmpty()
        check(parts.any {it is UIMessagePart.Image}) {"$family step$step returned no image: $parts"}
        return parts
    }
}
