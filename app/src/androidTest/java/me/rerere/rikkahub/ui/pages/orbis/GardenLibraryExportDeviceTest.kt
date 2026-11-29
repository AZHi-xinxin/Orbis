package me.rerere.rikkahub.ui.pages.orbis

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.model.OrbisCloudHomeConfig
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Production WebView/bridge and native confirmation; no remote websites or personal books. */
class GardenLibraryExportDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private val ins = InstrumentationRegistry.getInstrumentation()
    private fun views(v:View):Sequence<View> = sequence {
        yield(v);if(v is ViewGroup) for(i in 0 until v.childCount)yieldAll(views(v.getChildAt(i)))
    }
    private fun js(v:WebView,script:String):String {
        val latch=CountDownLatch(1);var result=""
        ins.runOnMainSync { v.evaluateJavascript(script){result=it;latch.countDown()} }
        assertTrue(latch.await(5,TimeUnit.SECONDS));return result
    }
    @Test fun coReadingGuideIsVisibleFromLongContentsAndReaderWithoutSendingBook() {
        check(ins.targetContext.packageName=="org.orbis.agent.bodylab")
        var chatOpens=0
        compose.setContent { MaterialTheme { OrbisGardenWeb(OrbisCloudHomeConfig(), { chatOpens++ }, {}) } }
        lateinit var web:WebView
        compose.waitUntil(10_000) {
            var found:WebView?=null
            ins.runOnMainSync {found=views(compose.activity.window.decorView).filterIsInstance<WebView>().firstOrNull()}
            if(found!=null)web=found!!;found!=null
        }
        compose.waitUntil(10_000) {js(web,"typeof window.GardenLibrary==='object'")=="true"}
        // Match the real tap entry: wait for the native page-finished boot to
        // expose navigation before opening the library programmatically.
        compose.waitUntil(10_000) {js(web,"!!document.querySelector('nav[aria-label=\"后花园导航\"]')")=="true"}
        js(web,"""
            window.__coReadingCalls=[];
            const nativeRequest=window.gardenRequest;
            const chapters=[];let text='';
            for(let i=0;i<78;i++){const start=text.length;text+='合成测试书页 '+i+'。\n\n';chapters.push({title:'第'+(i+1)+'章',start,end:text.length});}
            const data={version:1,books:[{id:'synthetic_coreading',title:'共读测试书',text,chapters,
                progress:{chapter:0,offset:0,updatedAt:0},font:{size:18,lineHeight:1.9},bookmarks:[],notes:[],importedAt:1}]};
            window.gardenRequest=async(action,payload)=>{
                window.__coReadingCalls.push(action);
                if(action==='extrasLoad')return {revision:1,data};
                if(action==='extrasSave')return {revision:payload.expectedRevision+1,data:payload.data};
                return nativeRequest(action,payload);
            };
            window.GardenLibrary.open();void 0
        """.trimIndent())
        compose.waitUntil(10_000) {js(web,"!!document.querySelector('[aria-label=\"打开《共读测试书》\"]')")=="true"}
        js(web,"document.querySelector('[aria-label=\"打开《共读测试书》\"]').click();void 0")
        fun clickText(text:String) {js(web,"[...document.querySelectorAll('button')].find(x=>x.textContent==='"+text+"').click();void 0")}
        fun visibleGuide() = js(web,"""
            (()=>{const cards=document.querySelectorAll('[data-library-coreading]');if(cards.length!==1)return false;
            const s=cards[0],r=s.getBoundingClientRect(),c=getComputedStyle(s);
            return r.height>200&&r.width>200&&r.top<innerHeight&&r.bottom>0&&c.backdropFilter==='none'
              &&!document.querySelector('[data-library-overlay]')&&s.textContent.includes('带着这一页去聊天');})()
        """.trimIndent())
        clickText("共读")
        compose.waitUntil(5_000) {visibleGuide()=="true"}
        // DOM layout can finish before Android's compositor presents it.
        // Wait for WebView's visual commit and subsequent frames before capture.
        val painted=CountDownLatch(1)
        ins.runOnMainSync {
            web.postVisualStateCallback(1L,object:WebView.VisualStateCallback() {
                override fun onComplete(requestId:Long) {
                    web.postDelayed({painted.countDown()},250)
                }
            })
        }
        assertTrue(painted.await(5,TimeUnit.SECONDS))
        compose.waitForIdle()
        android.os.SystemClock.sleep(300)
        compose.waitForIdle()
        val bitmap=compose.onNodeWithTag("orbis-local-garden-web").captureToImage().asAndroidBitmap()
        java.io.File(ins.targetContext.cacheDir,"library-coreading-device.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
        }
        clickText("共读") // Reopening must not stack cards.
        assertEquals("true",visibleGuide())
        clickText("留在书里")
        assertEquals("true",js(web,"!document.querySelector('[data-library-coreading]')"))
        clickText("共读")
        js(web,"document.querySelector('[aria-label=\"关闭共读说明\"]').click();void 0")
        assertEquals("true",js(web,"!document.querySelector('[data-library-coreading]')"))
        assertEquals("true",js(web,"window.__coReadingCalls.every(x=>x==='extrasLoad')"))
        js(web,"document.querySelector('[aria-label=\"阅读第1章\"]').click();void 0")
        compose.waitUntil(5_000) {js(web,"window.__coReadingCalls.includes('extrasSave')&&!document.querySelector('.reading-error')")=="true"}
        js(web,"window.__coReadingCalls=[];void 0")
        clickText("AI 共读")
        compose.waitUntil(5_000) {visibleGuide()=="true"}
        assertEquals("true",js(web,"window.__coReadingCalls.length===0"))
        assertEquals(0,chatOpens)
        clickText("返回聊天")
        compose.waitUntil(5_000) {chatOpens==1}
        assertEquals("true",js(web,"window.__coReadingCalls.filter(x=>x==='chat').length===1"))
    }
    @Test fun backupButtonsStayVisibleAndNativeCancelAllowsAnotherExport() {
        check(ins.targetContext.packageName=="org.orbis.agent.bodylab")
        compose.setContent { MaterialTheme { OrbisGardenWeb(OrbisCloudHomeConfig(), {}, {}) } }
        lateinit var web:WebView
        compose.waitUntil(10_000) {
            var found:WebView?=null
            ins.runOnMainSync {found=views(compose.activity.window.decorView).filterIsInstance<WebView>().firstOrNull()}
            if(found!=null)web=found!!;found!=null
        }
        compose.waitUntil(10_000) {js(web,"typeof window.GardenLibrary==='object'")=="true"}
        compose.waitUntil(10_000) {js(web,"!!document.querySelector('nav[aria-label=\"后花园导航\"]')")=="true"}
        js(web,"window.GardenLibrary.open();void 0")
        compose.waitUntil(10_000) {js(web,"!!document.querySelector('[aria-label=\"导出或合并导入藏书阁备份\"]')")=="true"}
        repeat(2) {
            js(web,"document.querySelector('[aria-label=\"导出或合并导入藏书阁备份\"]').click();void 0")
            assertEquals("true",js(web,"(()=>{const s=document.querySelector('[data-library-backup]');const r=s.getBoundingClientRect();return r.height>100&&r.width>200&&!document.querySelector('[data-library-overlay]')})()"))
            js(web,"[...document.querySelectorAll('[data-library-backup] button')].find(x=>x.textContent==='导出备份').click();void 0")
            compose.waitUntil(10_000) {compose.onAllNodesWithText("导出藏书阁备份？").fetchSemanticsNodes().isNotEmpty()}
            compose.onNodeWithText("选择保存位置").assertIsDisplayed()
            compose.onNodeWithText("取消").performClick()
            compose.onNodeWithText("导出藏书阁备份？").assertDoesNotExist()
        }
        assertEquals("true",js(web,"!document.querySelector('[data-library-overlay]')&&!document.querySelector('[data-library-backup]')"))
    }
}
