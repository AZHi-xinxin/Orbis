package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class OrbisOrderCardModelTest {
    @Test
    fun extractsMcdonaldsProseAndWrappedScanToPayUrl() {
        val zone = ZoneId.of("Asia/Shanghai")
        val refMs = Instant.parse("2026-12-06T07:00:00Z").toEpochMilli() // 15:00 CST
        val parts = listOf(
            UIMessagePart.Text(
                text = """
                    下好了。

                    订单：
                    1030257370000663048151462558
                    麦当劳长治万达广场餐厅
                    双层脆鸡堡 ×1 12.9
                    配送费 6，打包费 1.1
                    合计 20 元。送到朗润时代 3 号楼 706
                    23:55 前要付，过期自动关。

                    支付链接：
                    https://m.mcd.cn/mcp/scanToPay?orderId
                    =1030257370000663048151462558
                """.trimIndent()
            )
        )
        val cards = extractOrbisOrderCards(parts, referenceTimeMs = refMs, zone = zone)
        assertEquals(1, cards.size)
        val card = cards.single()
        assertEquals(OrderPlatform.MCD, card.platform)
        assertEquals("1030257370000663048151462558", card.orderId)
        assertEquals("麦当劳长治万达广场餐厅", card.storeName)
        assertEquals("https://m.mcd.cn/mcp/scanToPay?orderId=1030257370000663048151462558", card.payUrl)
        assertEquals("com.mcdonalds.gma.cn", card.appPackage)
        assertEquals(1, card.items.size)
        assertEquals("双层脆鸡堡", card.items[0].name)
        assertEquals(1, card.items[0].qty)
        assertEquals(12.9, card.items[0].price!!, 0.001)
        assertEquals(6.0, card.deliveryFee!!, 0.001)
        assertEquals(1.1, card.packingFee!!, 0.001)
        assertEquals(20.0, card.total!!, 0.001)
        assertTrue(card.address.contains("朗润时代"))
        assertEquals("23:55", card.expirePayTimeText)
        assertEquals(Instant.parse("2026-12-06T15:55:00Z").toEpochMilli(), card.expirePayTimeMs)
    }

    @Test
    fun extractsMeituanAndLuckinStructuredJsonAndMergesToolWithProse() {
        val nowMs = 1_765_000_000_000L
        val parts = listOf(
            UIMessagePart.Tool(
                toolCallId = "call_mt_1",
                toolName = "create_pending_order",
                input = "{}",
                output = listOf(
                    UIMessagePart.Text(
                        """
                        {
                          "order_card": {
                            "platform": "meituan",
                            "orderId": "MT20261206001",
                            "status": "待支付",
                            "storeName": "肯德基宅急送（科创城店）",
                            "items": [
                              {
                                "name": "咖喱烤椰肉酥脆皮鸡(2/6块)",
                                "image": "https://p0.meituan.net/product/chicken.jpg",
                                "qty": 1,
                                "price_cents": 2800
                              }
                            ],
                            "total_cents": 2990,
                            "delivery_fee_cents": 0,
                            "packing_fee_cents": 190,
                            "address": "科创城一期",
                            "expirePayTime": ${nowMs + 720_000L}
                          }
                        }
                        """.trimIndent()
                    )
                ),
            ),
            UIMessagePart.Text(
                """
                ```json
                {"platform":"luckin","orderId":"LK9988","storeName":"瑞幸咖啡（体育中心店）","items":[{"name":"生椰拿铁","qty":2,"price":19.8}],"total":19.8}
                ```
                """.trimIndent()
            ),
        )

        val cards = extractOrbisOrderCards(parts, referenceTimeMs = nowMs)
        assertEquals(2, cards.size)
        val mt = cards[0]
        assertEquals(OrderPlatform.MEITUAN, mt.platform)
        assertEquals("MT20261206001", mt.orderId)
        assertEquals("肯德基宅急送（科创城店）", mt.storeName)
        assertEquals("https://p0.meituan.net/product/chicken.jpg", mt.items[0].imageUrl)
        assertEquals(28.0, mt.items[0].price!!, 0.001)
        assertEquals(29.9, mt.total!!, 0.001)
        assertEquals("com.sankuai.meituan", mt.appPackage)

        val lk = cards[1]
        assertEquals(OrderPlatform.LUCKIN, lk.platform)
        assertEquals("com.lucky.luckyclient", lk.appPackage)
        assertEquals(2, lk.items[0].qty)
    }

    @Test
    fun separatesMultipleProseOrdersWithoutCrossContamination() {
        val zone = ZoneId.of("Asia/Shanghai")
        val refMs = Instant.parse("2026-12-06T07:00:00Z").toEpochMilli() // 15:00 CST
        val parts = listOf(
            UIMessagePart.Text(
                text = """
                    甲店订单 111111111111，甲汉堡 ×1，合计20，送到甲地址，15:03前支付
                    https://m.mcd.cn/mcp/scanToPay?orderId=111111111111
                    随后乙店订单 222222222222，乙薯条 ×2，合计30，送到乙地址，16:05前支付
                    https://m.mcd.cn/mcp/scanToPay?orderId=222222222222
                """.trimIndent()
            )
        )
        val cards = extractOrbisOrderCards(parts, referenceTimeMs = refMs, zone = zone)
        assertEquals(2, cards.size)

        val first = cards[0]
        assertEquals("111111111111", first.orderId)
        assertEquals("甲店", first.storeName)
        assertEquals(listOf("甲汉堡"), first.items.map { it.name })
        assertEquals(listOf(1), first.items.map { it.qty })
        assertEquals(20.0, first.total!!, 0.001)
        assertEquals("甲地址", first.address)
        assertEquals("15:03", first.expirePayTimeText)

        val second = cards[1]
        assertEquals("222222222222", second.orderId)
        assertEquals("乙店", second.storeName)
        assertEquals(listOf("乙薯条"), second.items.map { it.name })
        assertEquals(listOf(2), second.items.map { it.qty })
        assertEquals(30.0, second.total!!, 0.001)
        assertEquals("乙地址", second.address)
        assertEquals("16:05", second.expirePayTimeText)
    }

    @Test
    fun linkBeforeSummaryAndMixedMultiOrderProseNeverCrossContaminate() {
        val zone = ZoneId.of("Asia/Shanghai")
        val refMs = Instant.parse("2026-12-06T07:00:00Z").toEpochMilli()

        // 1. Links before summaries without repeated explicit IDs in summary lines (Axu repro)
        val linkBeforeSummaryParts = listOf(
            UIMessagePart.Text(
                text = """
                    第一单：[去支付](https://m.mcd.cn/mcp/scanToPay?orderId=111111111111)
                    麦当劳甲店
                    甲汉堡 ×1 20
                    合计20
                    送到甲地址
                    15:03前支付

                    第二单：[去支付](https://m.mcd.cn/mcp/scanToPay?orderId=222222222222)
                    麦当劳乙店
                    乙薯条 ×2 10
                    合计30
                    送到乙地址
                    16:05前支付
                """.trimIndent()
            )
        )
        val linkFirstCards = extractOrbisOrderCards(linkBeforeSummaryParts, referenceTimeMs = refMs, zone = zone)
        assertEquals(2, linkFirstCards.size)
        linkFirstCards.forEachIndexed { idx, card ->
            val expectedId = if (idx == 0) "111111111111" else "222222222222"
            assertEquals(OrderPlatform.MCD, card.platform)
            assertEquals(expectedId, card.orderId)
            assertEquals("https://m.mcd.cn/mcp/scanToPay?orderId=$expectedId", card.payUrl)
            assertEquals("麦当劳门店", card.storeName)
            assertTrue(card.items.isEmpty())
            assertNull(card.total)
            assertEquals("", card.address)
            assertEquals("", card.expirePayTimeText)
        }

        // 2. Summary before link WITHOUT repeated explicit IDs also avoids guessing across links
        val summaryFirstAmbiguous = listOf(
            UIMessagePart.Text(
                text = """
                    麦当劳甲店，甲汉堡 ×1 20，合计20，送到甲地址，15:03前支付
                    [去支付](https://m.mcd.cn/mcp/scanToPay?orderId=111111111111)
                    麦当劳乙店，乙薯条 ×2 10，合计30，送到乙地址，16:05前支付
                    [去支付](https://m.mcd.cn/mcp/scanToPay?orderId=222222222222)
                """.trimIndent()
            )
        )
        val summaryFirstCards = extractOrbisOrderCards(summaryFirstAmbiguous, referenceTimeMs = refMs, zone = zone)
        assertEquals(2, summaryFirstCards.size)
        summaryFirstCards.forEach { card ->
            assertFalse(card.storeName.contains("甲店") && card.orderId == "222222222222")
            assertFalse(card.storeName.contains("乙店") && card.orderId == "111111111111")
            assertTrue(card.items.isEmpty())
            assertNull(card.total)
            assertEquals("", card.address)
        }

        // 3. Mixed arrangement (first summary-before-link, second link-before-summary)
        val mixedAmbiguous = listOf(
            UIMessagePart.Text(
                text = """
                    麦当劳甲店，甲汉堡 ×1 20，合计20，送到甲地址，15:03前支付
                    [去支付](https://m.mcd.cn/mcp/scanToPay?orderId=111111111111)
                    第二单：[去支付](https://m.mcd.cn/mcp/scanToPay?orderId=222222222222)
                    麦当劳乙店，乙薯条 ×2 10，合计30，送到乙地址，16:05前支付
                """.trimIndent()
            )
        )
        val mixedCards = extractOrbisOrderCards(mixedAmbiguous, referenceTimeMs = refMs, zone = zone)
        assertEquals(2, mixedCards.size)
        val mixedFirst = mixedCards[0]
        val mixedSecond = mixedCards[1]
        assertEquals("111111111111", mixedFirst.orderId)
        assertEquals("222222222222", mixedSecond.orderId)
        assertFalse(mixedFirst.storeName.contains("乙") || mixedFirst.address.contains("乙") || mixedFirst.items.any { it.name.contains("乙") })
        assertFalse(mixedSecond.storeName.contains("甲") || mixedSecond.address.contains("甲") || mixedSecond.items.any { it.name.contains("甲") })

        // 4. Mixed arrangement WITH explicit order IDs per line binds accurately in both orders
        val mixedAnchored = listOf(
            UIMessagePart.Text(
                text = """
                    [去支付](https://m.mcd.cn/mcp/scanToPay?orderId=111111111111)
                    麦当劳甲店 订单 111111111111，甲汉堡 ×1，合计20，送到甲地址，15:03前支付
                    麦当劳乙店 订单 222222222222，乙薯条 ×2，合计30，送到乙地址，16:05前支付
                    [去支付](https://m.mcd.cn/mcp/scanToPay?orderId=222222222222)
                """.trimIndent()
            )
        )
        val anchoredCards = extractOrbisOrderCards(mixedAnchored, referenceTimeMs = refMs, zone = zone)
        assertEquals(2, anchoredCards.size)
        assertEquals("麦当劳甲店", anchoredCards[0].storeName)
        assertEquals(listOf("甲汉堡"), anchoredCards[0].items.map { it.name })
        assertEquals(20.0, anchoredCards[0].total!!, 0.001)
        assertEquals("甲地址", anchoredCards[0].address)
        assertEquals("麦当劳乙店", anchoredCards[1].storeName)
        assertEquals(listOf("乙薯条"), anchoredCards[1].items.map { it.name })
        assertEquals(30.0, anchoredCards[1].total!!, 0.001)
        assertEquals("乙地址", anchoredCards[1].address)

        // 5. Single order in one part with link before summary + duplicate URL still extracts full rich card
        val singleLinkFirst = listOf(
            UIMessagePart.Text(
                text = """
                    [去支付](https://m.mcd.cn/mcp/scanToPay?orderId=333333333333)
                    麦当劳丙店
                    丙鸡翅 ×1 15
                    合计15
                    送到丙地址
                    17:00前支付
                    备用链接：https://m.mcd.cn/mcp/scanToPay?orderId=333333333333
                """.trimIndent()
            )
        )
        val singleCard = extractOrbisOrderCards(singleLinkFirst, referenceTimeMs = refMs, zone = zone).single()
        assertEquals("333333333333", singleCard.orderId)
        assertEquals("麦当劳丙店", singleCard.storeName)
        assertEquals(listOf("丙鸡翅"), singleCard.items.map { it.name })
        assertEquals(15.0, singleCard.total!!, 0.001)
        assertEquals("丙地址", singleCard.address)
        assertEquals("17:00", singleCard.expirePayTimeText)
    }

    @Test
    fun keepsToolStructuredOrderIsolatedFromDifferentProseOrder() {
        val zone = ZoneId.of("Asia/Shanghai")
        val refMs = Instant.parse("2026-12-06T07:00:00Z").toEpochMilli()
        val parts = listOf(
            UIMessagePart.Tool(
                toolCallId = "tool_mt",
                toolName = "meituan_order",
                input = "{}",
                output = listOf(
                    UIMessagePart.Text(
                        """{"platform":"meituan","orderId":"MT77777777","storeName":"美团旗舰店","items":[{"name":"拿铁","qty":1,"price":15}],"total":15,"address":"工具地址"}"""
                    )
                ),
            ),
            UIMessagePart.Text(
                text = "另外麦当劳东门店订单 888888888888，麦辣鸡腿堡 ×1 18，合计 18 元，送到正文地址，15:20 前支付 https://m.mcd.cn/mcp/scanToPay?orderId=888888888888"
            ),
        )
        val cards = extractOrbisOrderCards(parts, referenceTimeMs = refMs, zone = zone)
        assertEquals(2, cards.size)

        val mt = cards[0]
        assertEquals("MT77777777", mt.orderId)
        assertEquals("美团旗舰店", mt.storeName)
        assertEquals(listOf("拿铁"), mt.items.map { it.name })
        assertEquals("工具地址", mt.address)

        val mcd = cards[1]
        assertEquals("888888888888", mcd.orderId)
        assertTrue(mcd.storeName.contains("麦当劳东门店"))
        assertEquals(listOf("麦辣鸡腿堡"), mcd.items.map { it.name })
        assertEquals(18.0, mcd.total!!, 0.001)
        assertEquals("正文地址", mcd.address)
    }

    @Test
    fun anchorsHhMmDeadlineToMessageTimeAndExpiresNextDay() {
        val zone = ZoneId.of("Asia/Shanghai")
        val day1Created = Instant.parse("2026-12-05T07:00:00Z").toEpochMilli() // 2026-12-05 15:00 CST
        val day2Reopened = Instant.parse("2026-12-06T07:00:00Z").toEpochMilli() // 2026-12-06 15:00 CST
        val parts = listOf(
            UIMessagePart.Text(
                "麦当劳餐厅，双层脆鸡堡 ×1 12.9，合计20，15:03前支付 https://m.mcd.cn/mcp/scanToPay?orderId=1030257370000663048151462558"
            )
        )

        val day1Card = extractOrbisOrderCards(parts, referenceTimeMs = day1Created, zone = zone).single()
        val reopenedSameMessage = extractOrbisOrderCards(parts, referenceTimeMs = day1Created, zone = zone).single()
        assertEquals(day1Card.expirePayTimeMs, reopenedSameMessage.expirePayTimeMs)
        assertEquals(Instant.parse("2026-12-05T07:03:00Z").toEpochMilli(), day1Card.expirePayTimeMs)

        val (day1Countdown, day1Expired) = formatOrderCountdown(day1Card.expirePayTimeMs, day1Card.expirePayTimeText, day1Created)
        assertEquals("等待支付，还有 03:00", day1Countdown)
        assertFalse(day1Expired)

        val (day2Countdown, day2Expired) = formatOrderCountdown(reopenedSameMessage.expirePayTimeMs, reopenedSameMessage.expirePayTimeText, day2Reopened)
        assertTrue(day2Expired)
        assertTrue(day2Countdown.contains("超时"))

        // Midnight wrap: message at 23:52 -> 00:07 rolls to 2026-12-06 00:07 CST
        val lateNightCreated = Instant.parse("2026-12-05T15:52:00Z").toEpochMilli() // 23:52 CST
        val lateParts = listOf(
            UIMessagePart.Text("夜宵麦当劳，00:07前支付 https://m.mcd.cn/mcp/scanToPay?orderId=999988887777")
        )
        val lateCard = extractOrbisOrderCards(lateParts, referenceTimeMs = lateNightCreated, zone = zone).single()
        assertEquals(Instant.parse("2026-12-05T16:07:00Z").toEpochMilli(), lateCard.expirePayTimeMs)

        // Unknown message timestamp preserves time text without inventing fake countdown epoch
        val unknownRefCard = extractOrbisOrderCards(parts, referenceTimeMs = null, zone = zone).single()
        assertNull(unknownRefCard.expirePayTimeMs)
        assertEquals("15:03", unknownRefCard.expirePayTimeText)
        val (noEpochText, noEpochExpired) = formatOrderCountdown(unknownRefCard.expirePayTimeMs, unknownRefCard.expirePayTimeText, day2Reopened)
        assertFalse(noEpochExpired)
        assertEquals("等待支付（15:03 前）", noEpochText)
    }

    @Test
    fun countdownFormatsActiveAndExpiredAndIgnoresOrdinaryProse() {
        val base = 1_765_000_000_000L
        val (activeText, activeExpired) = formatOrderCountdown(base + 125_000L, "15:03", base)
        assertEquals("等待支付，还有 02:05", activeText)
        assertFalse(activeExpired)

        val (pastText, pastExpired) = formatOrderCountdown(base - 1_000L, "15:03", base)
        assertTrue(pastExpired)
        assertTrue(pastText.contains("超时"))

        val ordinary = extractOrbisOrderCards(listOf(UIMessagePart.Text("今天天气不错，我们点一杯咖啡吧。")), base)
        assertTrue(ordinary.isEmpty())
    }

    @Test
    fun parsesConversationalMcdProseStoreAndStandaloneYuanPriceWithoutMisreadingVerbPhraseOrItemCount() {
        val zone = ZoneId.of("Asia/Shanghai")
        val refMs = Instant.parse("2026-12-16T11:41:00Z").toEpochMilli() // 19:41 CST
        val parts = listOf(
            UIMessagePart.Text(
                text = """
                    给你点了麦当劳，共 3 件：鸡腿堡、玉米杯、红茶，星光广场店送。订单已经下好，60.9 元，20:00 前支付：

                    [点这里付款](https://m.mcd.cn/mcp/scanToPay?orderId=1030000000000000000000000123)
                """.trimIndent()
            )
        )
        val card = extractOrbisOrderCards(parts, referenceTimeMs = refMs, zone = zone).single()
        assertEquals(OrderPlatform.MCD, card.platform)
        assertEquals("1030000000000000000000000123", card.orderId)
        assertEquals("星光广场店", card.storeName)
        assertEquals(60.9, card.total!!, 0.001)
        assertEquals("20:00", card.expirePayTimeText)
        assertEquals(Instant.parse("2026-12-16T12:00:00Z").toEpochMilli(), card.expirePayTimeMs)

        // Markdown bullet tool receipt with bold labels and "由...送过来"
        val markdownReceipt = listOf(
            UIMessagePart.Tool(
                toolCallId = "call_mcd_md",
                toolName = "mcd_create_order",
                input = "{}",
                output = listOf(
                    UIMessagePart.Text(
                        """
                        下单成功
                        - **门店**：由中心大道店送过来
                        - **应付金额**：**¥48.50**
                        - 支付链接：https://m.mcd.cn/mcp/scanToPay?orderId=1030000000000000000000000456
                        """.trimIndent()
                    )
                ),
            )
        )
        val mdCard = extractOrbisOrderCards(markdownReceipt, referenceTimeMs = refMs, zone = zone).single()
        assertEquals("中心大道店", mdCard.storeName)
        assertEquals(48.5, mdCard.total!!, 0.001)
    }

    @Test
    fun appendsOrderCardHostHintOnlyForOrderToolOutputsAndStaysIdempotentWithoutDuplicatingCards() {
        val mcdToolOutput = listOf(
            UIMessagePart.Text(
                """
                {
                  "code": 0,
                  "data": {
                    "orderId": "1030000000000000000000000789",
                    "shopName": "麦当劳星光广场餐厅",
                    "payAmount": "¥60.90",
                    "payDeadline": "20:00",
                    "message": "下单成功，请在20:00前付款：https://m.mcd.cn/mcp/scanToPay?orderId=1030000000000000000000000789"
                  }
                }
                """.trimIndent()
            )
        )
        val hinted = appendOrbisOrderCardHostHint(mcdToolOutput)
        assertEquals(2, hinted.size)
        val hintText = (hinted.last() as UIMessagePart.Text).text
        assertTrue(hintText.startsWith(ORBIS_ORDER_CARD_HOST_HINT_PREFIX))
        assertTrue(hintText.contains("麦当劳"))
        assertTrue(hintText.contains("1030000000000000000000000789"))
        assertTrue(hintText.contains("打开麦当劳"))
        assertTrue(hintText.contains("网页支付"))
        assertFalse("Host hint must not echo raw URL", hintText.contains("http"))

        // Idempotent when called twice
        assertEquals(hinted, appendOrbisOrderCardHostHint(hinted))

        // When AI follows the hint and does NOT paste any URL in prose, ChatMessage still extracts the full card!
        val assistantParts = listOf(
            UIMessagePart.Tool(
                toolCallId = "call_mcd_1",
                toolName = "mcd_create_order",
                input = "{}",
                output = hinted,
            ),
            UIMessagePart.Text("给你点了麦当劳，点下面那个卡片跳转去麦当劳付款就好。"),
        )
        val cards = extractOrbisOrderCards(assistantParts)
        assertEquals(1, cards.size)
        val card = cards.single()
        assertEquals(OrderPlatform.MCD, card.platform)
        assertEquals("1030000000000000000000000789", card.orderId)
        assertEquals("麦当劳星光广场餐厅", card.storeName)
        assertEquals(60.9, card.total!!, 0.001)
        assertEquals("https://m.mcd.cn/mcp/scanToPay?orderId=1030000000000000000000000789", card.payUrl)

        // Ordinary non-order tool output stays completely untouched (zero overhead)
        val normalOutput = listOf(UIMessagePart.Text("""{"weather":"晴","temp":22}"""))
        assertEquals(normalOutput, appendOrbisOrderCardHostHint(normalOutput))
    }

    @Test
    fun fastPrefilterSkipsHeavyNonOrderToolJsonWhilePreservingAllPlatforms() {
        val encounterPayload = """
            {"眼前":"潮汐海岸 · 归帆岬，搭档左约15米，对话。","地点":"潮汐海岸 · 归帆岬",
             "按钮":["我的模样与体力","信箱","打开八地环游图","世界地图 M","背包 B","原野街坊"],
             "地标":["灯塔","沙滩吧","歇脚亭","萤火虫","萤火虫 2","萤火虫 3"],
             "自己":{"席位":"蓝方","外观":"鱼","坐标":[3442,2364],"行走中":false},
             "街坊":["昕昕的Azhi-xinxin照相馆（照相馆）54米"],"ok":true}
        """.trimIndent()
        assertFalse(mayContainOrbisOrderCardCandidate(encounterPayload))
        assertTrue(mayContainOrbisOrderCardCandidate("""{"platform":"mt","orderId":"MT12345678"}"""))
        assertTrue(mayContainOrbisOrderCardCandidate("点击付款 https://m.mcd.cn/mcp/scanToPay?orderId=103000000001"))
        assertTrue(mayContainOrbisOrderCardCandidate("https://i.waimai.meituan.com/pay?orderId=99887766"))
        assertTrue(mayContainOrbisOrderCardCandidate("https://m.luckincoffee.com/pay?orderId=LK887766"))

        val manyEncounterParts = (1..60).map { i ->
            UIMessagePart.Tool(
                toolCallId = "enc_$i",
                toolName = "encounter_act",
                input = """{"steps":["看"]}""",
                output = listOf(UIMessagePart.Text(encounterPayload)),
            )
        }
        assertTrue(extractOrbisOrderCards(manyEncounterParts).isEmpty())
    }
}
