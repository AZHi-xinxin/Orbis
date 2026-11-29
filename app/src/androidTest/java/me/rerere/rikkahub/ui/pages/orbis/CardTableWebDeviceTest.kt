package me.rerere.rikkahub.ui.pages.orbis

import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import org.junit.*
import org.junit.Assert.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList

/** Installed, packaged WebView/bridge against synthetic public state. No account/model. */
class CardTableWebDeviceTest {
    private val ins=InstrumentationRegistry.getInstrumentation()
    private val scope=MainScope()
    private val calls=CopyOnWriteArrayList<String>()
    private lateinit var web:WebView
    private val room="1234567890abcdef1234567890abcdef"
    private fun open(kind:String) {
        check(ins is IsolatedGenerationLoopRunner && ins.targetContext.packageName=="org.orbis.agent.bodylab")
        val count=if(kind=="doudizhu")3 else 4
        val status=buildJsonObject {
            put("id",room);put("room",room);put("game_kind",kind);put("stage","playing");put("mode","ai_only")
            put("count",count);put("capacity",count);put("observer",true);put("phase_version",1);put("seq",0)
            put("phase",buildJsonObject {put("name","对局中")});put("rules","合成测试规则")
            put("actors",buildJsonArray {repeat(count) {i->add(buildJsonObject {put("id","a$i");put("name","助手$i");put("seat",i);put("kind","ai");put("hand_count",7);put("score",0)})}})
            if(kind=="mahjong") {
                put("omniscient",true)
                put("hands",buildJsonArray {add(buildJsonObject {put("seat",0);put("cards",buildJsonArray {
                    for(code in listOf("W","T","B").flatMap {s->(1..9).map {"$s$it"}}+listOf("F1","F2","F3","F4","J1","J2","J3"))
                        add(buildJsonObject {put("id",code);put("label",code);put("suit",code.take(1))})
                })})})
            }
            put("board",buildJsonObject {put("turn",0);put("dealer",0);put("deck_count",80);put("color","red");put("direction",1);put("phase","bid")
                if(kind=="doudizhu")put("last",buildJsonObject {put("info",buildJsonObject {put("label","王炸")});put("cards",buildJsonArray {for(label in listOf("小王","大王"))add(buildJsonObject {put("id",label);put("label",label)})})})
            })
        }
        ins.runOnMainSync {
            web=createTabletopWebView(ins.targetContext,scope,{action,args->
                calls.add(action+":"+args)
                when(action) {
                    "api"->when(args["path"]?.jsonPrimitive?.content) {
                        "catalog"->buildJsonObject {put("rules","合成测试规则");put("rooms",buildJsonArray {add(buildJsonObject {put("id",room);put("stage","playing");put("mode","ai_only");put("count",count);put("capacity",count);put("phase",buildJsonObject {put("name","对局中")})})})}
                        "my_room"->buildJsonObject {put("room","")}
                        "observe"->if(args["query"]?.jsonObject?.get("kind")?.jsonPrimitive?.content=="status")status
                            else buildJsonObject {put("items",buildJsonArray{});put("next_cursor",0);put("has_more",false)}
                        else->buildJsonObject{}
                    }
                    else->buildJsonObject{}
                }
            },{error("renderer gone")},gameKind=kind)
            val density=web.resources.displayMetrics.density
            web.measure(android.view.View.MeasureSpec.makeMeasureSpec((320*density).toInt(),android.view.View.MeasureSpec.EXACTLY),android.view.View.MeasureSpec.makeMeasureSpec((760*density).toInt(),android.view.View.MeasureSpec.EXACTLY))
            web.layout(0,0,(320*density).toInt(),(760*density).toInt())
        }
        waitFor("[...document.querySelectorAll('button')].some(b=>b.textContent==='观战')")
        js("[...document.querySelectorAll('button')].find(b=>b.textContent==='观战').click();void 0")
        waitFor("document.querySelectorAll('.seat').length===$count")
        assertEquals("false",js("document.documentElement.scrollWidth>innerWidth"))
        assertEquals("0",js("document.querySelectorAll('[data-card]').length"))
        assertFalse(calls.any{it.startsWith("connect:")||it.contains("script_pass")})
        js("document.querySelector('#help').click();void 0")
        waitFor("document.querySelector('dialog[open]')?.textContent.includes('合成测试规则')")
        ins.runOnMainSync {assertTrue(web.settings.blockNetworkLoads)}
    }
    @After fun cleanup(){ins.runOnMainSync{scope.cancel();if(::web.isInitialized){web.stopLoading();web.destroy()}}}
    private fun js(code:String):String {
        val latch=CountDownLatch(1);var result=""
        ins.runOnMainSync {web.evaluateJavascript(code){result=it;latch.countDown()}}
        assertTrue(latch.await(5,TimeUnit.SECONDS));return result
    }
    private fun waitFor(code:String){val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(25);while(System.nanoTime()<end){if(js(code)=="true")return;Thread.sleep(80)};fail(code+" geometry="+js("JSON.stringify([...document.querySelectorAll('.joker-label')].map(e=>({label:e.getBoundingClientRect().toJSON(),card:e.parentElement.getBoundingClientRect().toJSON(),font:getComputedStyle(e).fontSize,line:getComputedStyle(e).lineHeight})))"))}
    @Test fun unoBundledPageAndScopedNativeBridge(){open("uno")}
    @Test fun mahjongBundledPageAndScopedNativeBridge(){open("mahjong")
        assertEquals("34",js("document.querySelectorAll('.spectator-hands .mahjong-face').length"))
        assertEquals("45",js("document.querySelectorAll('.mahjong-pip').length"))
        assertEquals("44",js("document.querySelectorAll('.mahjong-bamboo').length"))
        assertEquals("1",js("document.querySelectorAll('.mahjong-bird').length"))
        ins.runOnMainSync {web.settings.textZoom=150}
        waitFor("[...document.querySelectorAll('.mahjong-face')].every(e=>e.getBoundingClientRect().height<=e.parentElement.clientHeight)")
    }
    @Test fun landlordBundledPageAndScopedNativeBridge(){open("doudizhu")
        assertEquals("2",js("document.querySelectorAll('.joker-label').length"))
        for(scale in listOf(100,150)) {
            ins.runOnMainSync {web.settings.textZoom=scale}
            waitFor("[...document.querySelectorAll('.joker-label')].every(e=>{const a=e.getBoundingClientRect(),b=e.parentElement.getBoundingClientRect();return Math.abs((a.left+a.right)-(b.left+b.right))<2&&a.top>=b.top&&a.bottom<=b.bottom})")
        }
    }
}
