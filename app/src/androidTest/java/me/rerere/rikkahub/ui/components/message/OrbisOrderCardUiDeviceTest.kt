package me.rerere.rikkahub.ui.components.message

import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class OrbisOrderCardUiDeviceTest {
    @get:Rule
    val composeRule = createShellComposeRule()

    @Test
    fun rendersFullCardsAndReportsAccurateAppBrowserSuccessAndFailure() {
        val futureExpire = System.currentTimeMillis() + 11 * 60_000L + 53_000L
        val mcdCard = OrbisOrderCardData(
            platform = OrderPlatform.MCD,
            orderId = "1030257370000663048151462558",
            status = "待支付",
            storeName = "麦当劳长治万达广场餐厅",
            items = listOf(OrbisOrderCardItem(name = "双层脆鸡堡", qty = 1, price = 12.9)),
            total = 20.0,
            deliveryFee = 6.0,
            packingFee = 1.1,
            address = "朗润时代3号楼706",
            payUrl = "https://m.mcd.cn/mcp/scanToPay?orderId=1030257370000663048151462558",
            expirePayTimeMs = futureExpire,
            expirePayTimeText = "15:03",
            appPackage = "com.nonexistent.mcd.test.pkg",
        )
        val mtCard = OrbisOrderCardData(
            platform = OrderPlatform.MEITUAN,
            orderId = "MT_DEVICE_001",
            status = "待支付",
            storeName = "肯德基宅急送（科创城店）",
            items = listOf(OrbisOrderCardItem(name = "咖喱烤椰肉酥脆皮鸡(2/6块)", qty = 1, price = 28.0)),
            total = 29.9,
            deliveryFee = 0.0,
            packingFee = 1.9,
            address = "科创城一期",
            payUrl = "",
            expirePayTimeMs = futureExpire,
        )

        var webOpenShouldFail = false
        val filesDir = InstrumentationRegistry.getInstrumentation().targetContext.filesDir

        composeRule.setContent {
            MaterialTheme {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .background(Color(0xFFF8F3EA))
                        .padding(12.dp),
                ) {
                    OrbisOrderCardList(
                        cards = listOf(mcdCard, mtCard),
                        appLauncher = { _, pkg ->
                            // Simulated absent app for test packages
                            if (pkg.contains("fake.installed")) Result.success(true) else Result.success(false)
                        },
                        urlOpener = { _, _ ->
                            if (webOpenShouldFail) Result.failure(ActivityNotFoundException("no_browser_handler"))
                            else Result.success(Unit)
                        },
                    )
                }
            }
        }

        // Capture full visual screenshot of Card 1 before clicking CTAs
        composeRule.onNodeWithTag("orbis-order-card-mcd-1030257370000663048151462558").assertIsDisplayed()
        composeRule.onNodeWithText("麦当劳长治万达广场餐厅").assertIsDisplayed()
        composeRule.onNodeWithText("双层脆鸡堡").assertIsDisplayed()
        composeRule.onNodeWithText("¥20").assertIsDisplayed()
        val mcdShot = composeRule.onNodeWithTag("orbis-order-card-mcd-1030257370000663048151462558").captureToImage().asAndroidBitmap()
        File(filesDir, "orbis-order-card-mcd-dev369-v2.png").outputStream().use {
            check(mcdShot.compress(Bitmap.CompressFormat.PNG, 100, it))
        }

        // Web CTA success -> shows opened message; Web CTA failure -> honestly shows failure
        composeRule.onNodeWithTag("orbis-order-card-web-button-1030257370000663048151462558").performClick()
        composeRule.onNodeWithText("已通过快捷网页打开支付链接").performScrollTo().assertIsDisplayed()

        webOpenShouldFail = true
        composeRule.onNodeWithTag("orbis-order-card-web-button-1030257370000663048151462558").performClick()
        composeRule.onNodeWithText("打开网页支付链接失败：no_browser_handler").performScrollTo().assertIsDisplayed()

        // Scroll to Card 2 completely and capture its full screenshot before clicking CTA
        composeRule.onNodeWithTag("orbis-order-card-meituan-MT_DEVICE_001").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("肯德基宅急送（科创城店）").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("¥29.9").performScrollTo().assertIsDisplayed()
        val mtShot = composeRule.onNodeWithTag("orbis-order-card-meituan-MT_DEVICE_001").captureToImage().asAndroidBitmap()
        File(filesDir, "orbis-order-card-meituan-dev369-v2.png").outputStream().use {
            check(mtShot.compress(Bitmap.CompressFormat.PNG, 100, it))
        }

        composeRule.onNodeWithTag("orbis-order-card-pay-button-MT_DEVICE_001").performScrollTo().performClick()
        composeRule.onNodeWithText("未检测到美团外卖 App (com.sankuai.meituan)").performScrollTo().assertIsDisplayed()

        // Direct checks of launchOrderCardAppOrFallback across installed App, fallback browser success, and failure
        val ctx = composeRule.activity
        val appHit = launchOrderCardAppOrFallback(
            ctx,
            mcdCard.copy(appPackage = "com.fake.installed.mcd"),
            appLauncher = { _, _ -> Result.success(true) },
        )
        assertTrue(appHit.launchedApp)
        assertFalse(appHit.openedBrowser)
        assertTrue(appHit.statusMessage.contains("已拉起麦当劳"))

        val webFallbackOk = launchOrderCardAppOrFallback(
            ctx,
            mcdCard,
            appLauncher = { _, _ -> Result.success(false) },
            urlOpener = { _, _ -> Result.success(Unit) },
        )
        assertFalse(webFallbackOk.launchedApp)
        assertTrue(webFallbackOk.openedBrowser)
        assertTrue(webFallbackOk.statusMessage.contains("已自动打开网页支付链接"))

        val webFallbackFail = launchOrderCardAppOrFallback(
            ctx,
            mcdCard,
            appLauncher = { _, _ -> Result.success(false) },
            urlOpener = { _, _ -> Result.failure(ActivityNotFoundException("no_browser_handler")) },
        )
        assertFalse(webFallbackFail.launchedApp)
        assertFalse(webFallbackFail.openedBrowser)
        assertTrue(webFallbackFail.statusMessage.contains("打开网页支付链接失败：no_browser_handler"))
    }
}
