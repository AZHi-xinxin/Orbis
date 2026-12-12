package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.ui.UIMessagePart
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

enum class OrderPlatform(
    val id: String,
    val label: String,
    val defaultPackage: String,
) {
    MCD("mcd", "麦当劳", "com.mcdonalds.gma.cn"),
    LUCKIN("luckin", "瑞幸咖啡", "com.lucky.luckyclient"),
    MEITUAN("meituan", "美团外卖", "com.sankuai.meituan");

    companion object {
        fun fromIdOrNull(raw: String?): OrderPlatform? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "mcd", "mcdonalds", "mcdonald" -> MCD
            "luckin", "luckin_coffee" -> LUCKIN
            "meituan", "meituan_waimai", "mt" -> MEITUAN
            else -> null
        }
    }
}

data class OrbisOrderCardItem(
    val name: String,
    val imageUrl: String = "",
    val qty: Int = 1,
    val price: Double? = null,
)

data class OrbisOrderCardData(
    val platform: OrderPlatform,
    val orderId: String,
    val status: String = "待支付",
    val storeName: String,
    val items: List<OrbisOrderCardItem> = emptyList(),
    val total: Double? = null,
    val deliveryFee: Double? = null,
    val packingFee: Double? = null,
    val address: String = "",
    val payUrl: String = "",
    val expirePayTimeMs: Long? = null,
    val expirePayTimeText: String = "",
    val appPackage: String = platform.defaultPackage,
)

private data class PaymentUrlMatch(
    val platform: OrderPlatform,
    val orderId: String,
    val payUrl: String,
    val startIndex: Int,
    val endIndex: Int,
)

private val orderJsonParser = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

private val codeBlockRegex = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
private val mcdScanToPayRegex = Regex(
    """https?://m\.mcd\.cn/mcp/scanToPay\?[^\s)"'>]*?orderId\s*=\s*([0-9]{8,40})""",
    setOf(RegexOption.IGNORE_CASE),
)
private val meituanPayUrlRegex = Regex(
    """https?://(?:h5|i)\.waimai\.meituan\.com/[^\s)"'>]+""",
    RegexOption.IGNORE_CASE,
)
private val luckinPayUrlRegex = Regex(
    """https?://(?:[a-z0-9-]+\.)?luckin(?:coffee)?\.[a-z.]+/[^\s)"'>]+""",
    RegexOption.IGNORE_CASE,
)
private val urlOrderIdParamRegex = Regex("""orderId=([A-Za-z0-9_-]{6,})""", RegexOption.IGNORE_CASE)
private val explicitOrderIdTokenRegex = Regex("""(?:订单(?:号)?\s*[：:\s]*|orderId\s*=\s*)([0-9]{8,40}|[A-Z]{2}[A-Za-z0-9_-]{6,})""", RegexOption.IGNORE_CASE)
private val standaloneLongDigitsRegex = Regex("""\b([0-9]{10,40})\b""")
private val allowedThumbUrlRegex = Regex(
    """https://(?:menu-img\.mcd\.cn|p[01]\.meituan\.net|img\.meituan\.net|s3\.luckincoffeecdn\.com)/[^\s)"'<>]+""",
    RegexOption.IGNORE_CASE,
)
private val itemClauseRegex = Regex("""^([^\s×xX*][^×xX*]{0,40}?)\s*[×xX*]\s*(\d{1,3})(?:\s+[¥￥]?\s*(\d+(?:\.\d{1,2})?)\s*元?)?$""")
private val hhMmDeadlineRegex = Regex("""(\d{1,2}:\d{2})\s*前(?:要付|支付|付款|截止)""")

/**
 * Extracts delivery order cards from executed tool receipts and assistant prose parts.
 * Each part is parsed independently, prose orders are segmented strictly per payment URL so
 * multi-order replies never mix store/items/totals/addresses, and HH:mm deadlines are anchored
 * only to [referenceTimeMs] (never to wall-clock viewing time when absent).
 */
internal fun extractOrbisOrderCards(
    parts: List<UIMessagePart>,
    referenceTimeMs: Long? = null,
    zone: ZoneId = ZoneId.systemDefault(),
): List<OrbisOrderCardData> {
    val candidates = mutableListOf<OrbisOrderCardData>()

    parts.forEach { part ->
        when (part) {
            is UIMessagePart.Tool -> {
                if (!part.isExecuted) return@forEach
                part.output.filterIsInstance<UIMessagePart.Text>().forEach { textPart ->
                    val text = textPart.text.trim()
                    if (text.isEmpty()) return@forEach
                    val structured = extractStructuredCards(text, referenceTimeMs, zone)
                    candidates += structured
                    if (structured.isEmpty()) {
                        candidates += extractProsePaymentCardsFromPart(text, referenceTimeMs, zone)
                    } else {
                        // Only enrich same-orderId links from prose inside this same tool output part
                        val proseCards = extractProsePaymentCardsFromPart(text, referenceTimeMs, zone)
                        val structuredKeys = structured.map { "${it.platform.id}:${it.orderId}" }.toSet()
                        candidates += proseCards.filter { "${it.platform.id}:${it.orderId}" in structuredKeys }
                        // Also retain distinct URL-backed orders not emitted in structured JSON
                        candidates += proseCards.filter { "${it.platform.id}:${it.orderId}" !in structuredKeys }
                    }
                }
            }
            is UIMessagePart.Text -> {
                val text = part.text.trim()
                if (text.isEmpty()) return@forEach
                candidates += extractStructuredCards(text, referenceTimeMs, zone)
                candidates += extractProsePaymentCardsFromPart(text, referenceTimeMs, zone)
            }
            else -> Unit
        }
    }

    if (candidates.isEmpty()) return emptyList()

    val merged = linkedMapOf<String, OrbisOrderCardData>()
    for (card in candidates) {
        val key = "${card.platform.id}:${card.orderId}"
        val prev = merged[key]
        merged[key] = if (prev == null) card else mergeCards(prev, card)
    }
    return merged.values.toList()
}

private fun extractStructuredCards(
    rawText: String,
    referenceTimeMs: Long?,
    zone: ZoneId,
): List<OrbisOrderCardData> {
    val snippets = mutableListOf<String>()
    codeBlockRegex.findAll(rawText).forEach { match ->
        val inner = match.groupValues[1].trim()
        if (inner.startsWith("{") || inner.startsWith("[")) snippets += inner
    }
    val trimmed = rawText.trim()
    if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
        snippets += trimmed
    } else if (trimmed.contains("\"order_card\"") || (trimmed.contains("\"platform\"") && trimmed.contains("\"orderId\""))) {
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start in 0 until end) snippets += trimmed.substring(start, end + 1)
    }

    val results = mutableListOf<OrbisOrderCardData>()
    for (snippet in snippets.distinct()) {
        val elem = runCatching { orderJsonParser.parseToJsonElement(snippet) }.getOrNull() ?: continue
        collectCardsFromJson(elem, referenceTimeMs, zone, results)
    }
    return results
}

private fun collectCardsFromJson(
    element: JsonElement,
    referenceTimeMs: Long?,
    zone: ZoneId,
    out: MutableList<OrbisOrderCardData>,
) {
    when (element) {
        is JsonArray -> element.forEach { collectCardsFromJson(it, referenceTimeMs, zone, out) }
        is JsonObject -> {
            val wrapped = element["order_card"] ?: element["orderCard"] ?: element["order"]
            if (wrapped is JsonObject) {
                parseOrderObject(wrapped, referenceTimeMs, zone)?.let { out += it; return }
            }
            parseOrderObject(element, referenceTimeMs, zone)?.let { out += it; return }
            element.values.forEach { child ->
                if (child is JsonObject || child is JsonArray) collectCardsFromJson(child, referenceTimeMs, zone, out)
            }
        }
        else -> Unit
    }
}

private fun parseOrderObject(
    obj: JsonObject,
    referenceTimeMs: Long?,
    zone: ZoneId,
): OrbisOrderCardData? {
    val payUrl = obj.stringOrNull("payUrl", "pay_url", "paymentUrl", "payment_url").orEmpty()
    val explicitPlatform = OrderPlatform.fromIdOrNull(obj.stringOrNull("platform"))
    val inferredPlatform = when {
        explicitPlatform != null -> explicitPlatform
        payUrl.contains("m.mcd.cn", ignoreCase = true) -> OrderPlatform.MCD
        payUrl.contains("meituan", ignoreCase = true) -> OrderPlatform.MEITUAN
        payUrl.contains("luckin", ignoreCase = true) -> OrderPlatform.LUCKIN
        else -> null
    } ?: return null

    val orderId = obj.stringOrNull("orderId", "order_id", "orderNo", "order_no")
        ?.takeIf { it.isNotBlank() }
        ?: return null

    val storeName = obj.stringOrNull("storeName", "store_name", "poiName", "poi_name", "restaurantName")
        ?.takeIf { it.isNotBlank() }
        ?: "${inferredPlatform.label}门店"
    val status = obj.stringOrNull("status")?.takeIf { it.isNotBlank() } ?: "待支付"
    val itemsArr = (obj["items"] as? JsonArray) ?: (obj["dishes"] as? JsonArray)
    val items = itemsArr?.mapNotNull { rawItem ->
        val itemObj = rawItem as? JsonObject ?: return@mapNotNull null
        val name = itemObj.stringOrNull("name", "title", "spuName") ?: return@mapNotNull null
        val image = itemObj.stringOrNull("image", "imageUrl", "image_url", "picture").orEmpty()
        val qty = (itemObj["qty"] as? JsonPrimitive)?.intOrNull
            ?: (itemObj["count"] as? JsonPrimitive)?.intOrNull
            ?: (itemObj["quantity"] as? JsonPrimitive)?.intOrNull
            ?: 1
        val price = itemObj.yuanOrNull(centsKeys = arrayOf("price_cents", "priceCents"), yuanKeys = arrayOf("price", "unitPrice"))
        OrbisOrderCardItem(name = name, imageUrl = image, qty = qty.coerceAtLeast(1), price = price)
    } ?: emptyList()

    val total = obj.yuanOrNull(centsKeys = arrayOf("total_cents", "totalCents", "pay_cents"), yuanKeys = arrayOf("total", "totalAmount", "payAmount"))
    val deliveryFee = obj.yuanOrNull(centsKeys = arrayOf("delivery_fee_cents", "deliveryFeeCents"), yuanKeys = arrayOf("deliveryFee", "delivery_fee"))
    val packingFee = obj.yuanOrNull(centsKeys = arrayOf("packing_fee_cents", "packingFeeCents", "box_fee_cents"), yuanKeys = arrayOf("packingFee", "packing_fee", "boxFee"))
    val address = obj.stringOrNull("address", "deliveryAddress", "delivery_address").orEmpty()
    val rawExpire = obj["expirePayTime"] ?: obj["expire_pay_time"] ?: obj["expirePayTimeMs"]
    val (expireMs, expireText) = parseExpireTime(rawExpire, referenceTimeMs, zone)
    val appPackage = obj.stringOrNull("appPackage", "app_package")
        ?.takeIf { it.isNotBlank() }
        ?: inferredPlatform.defaultPackage

    return OrbisOrderCardData(
        platform = inferredPlatform,
        orderId = orderId,
        status = status,
        storeName = storeName,
        items = items,
        total = total,
        deliveryFee = deliveryFee,
        packingFee = packingFee,
        address = address,
        payUrl = payUrl,
        expirePayTimeMs = expireMs,
        expirePayTimeText = expireText,
        appPackage = appPackage,
    )
}

private fun extractProsePaymentCardsFromPart(
    text: String,
    referenceTimeMs: Long?,
    zone: ZoneId,
): List<OrbisOrderCardData> {
    // Strip JSON code blocks first so inline structured snippets aren't re-scraped as prose
    val proseOnly = codeBlockRegex.replace(text, "\n")
    // Collapse soft line breaks directly around query '=' inside wrapped Markdown URLs.
    val normalizedForUrl = proseOnly.replace(Regex("""\?\s*orderId\s*\r?\n\s*="""), "?orderId=")
    val trimmedProse = normalizedForUrl.trim()
    val looksLikeJsonArray = trimmedProse.startsWith("[") &&
        !Regex("""^\[[^\]]+\]\(""").containsMatchIn(trimmedProse) &&
        Regex("""^\[\s*(?:\{|"|-?\d|true|false|null|\])""").containsMatchIn(trimmedProse)
    if (trimmedProse.startsWith("{") || looksLikeJsonArray) {
        return emptyList()
    }

    val urlMatches = mutableListOf<PaymentUrlMatch>()
    mcdScanToPayRegex.findAll(normalizedForUrl).forEach { m ->
        urlMatches += PaymentUrlMatch(
            platform = OrderPlatform.MCD,
            orderId = m.groupValues[1],
            payUrl = m.value.replace(Regex("""\s+"""), ""),
            startIndex = m.range.first,
            endIndex = m.range.last + 1,
        )
    }
    meituanPayUrlRegex.findAll(normalizedForUrl).forEach { m ->
        val oid = urlOrderIdParamRegex.find(m.value)?.groupValues?.get(1) ?: return@forEach
        urlMatches += PaymentUrlMatch(
            platform = OrderPlatform.MEITUAN,
            orderId = oid,
            payUrl = m.value,
            startIndex = m.range.first,
            endIndex = m.range.last + 1,
        )
    }
    luckinPayUrlRegex.findAll(normalizedForUrl).forEach { m ->
        val oid = urlOrderIdParamRegex.find(m.value)?.groupValues?.get(1) ?: return@forEach
        urlMatches += PaymentUrlMatch(
            platform = OrderPlatform.LUCKIN,
            orderId = oid,
            payUrl = m.value,
            startIndex = m.range.first,
            endIndex = m.range.last + 1,
        )
    }
    if (urlMatches.isEmpty()) return emptyList()

    val sortedMatches = urlMatches.sortedBy { it.startIndex }
    val distinctOrderKeys = sortedMatches.map { it.platform to it.orderId }.distinct()
    val firstMatchByKey = linkedMapOf<Pair<OrderPlatform, String>, PaymentUrlMatch>()
    sortedMatches.forEach { match ->
        firstMatchByKey.putIfAbsent(match.platform to match.orderId, match)
    }

    val textWithoutUrls = buildString(normalizedForUrl.length) {
        var cursor = 0
        for (m in sortedMatches) {
            if (m.startIndex > cursor) {
                append(normalizedForUrl, cursor, m.startIndex)
            }
            if (m.endIndex > cursor) {
                append(' ')
                cursor = m.endIndex
            }
        }
        if (cursor < normalizedForUrl.length) {
            append(normalizedForUrl, cursor, normalizedForUrl.length)
        }
    }

    if (distinctOrderKeys.size == 1) {
        val (platform, orderId) = distinctOrderKeys.single()
        val primary = firstMatchByKey.getValue(platform to orderId)
        val foreignOrderIds = findExplicitOrderIds(textWithoutUrls).filterTo(linkedSetOf()) { it != orderId }
        if (foreignOrderIds.isNotEmpty()) {
            return listOf(minimalOrderCard(platform, orderId, primary.payUrl))
        }
        val thumbs = allowedThumbUrlRegex.findAll(textWithoutUrls).map { it.value }.distinct().toList()
        return listOf(
            buildCardFromSegment(
                platform = platform,
                orderId = orderId,
                payUrl = primary.payUrl,
                segment = textWithoutUrls,
                thumbs = thumbs,
                referenceTimeMs = referenceTimeMs,
                zone = zone,
            )
        )
    }

    val knownOrderIds = distinctOrderKeys.map { it.second }.toSet()
    val linesByOrderId = linkedMapOf<String, MutableList<String>>()
    knownOrderIds.forEach { linesByOrderId[it] = mutableListOf() }

    textWithoutUrls.lines().forEach { line ->
        val idsOnLine = findExplicitOrderIds(line).toMutableSet()
        knownOrderIds.forEach { oid ->
            if (containsStandaloneToken(line, oid)) {
                idsOnLine += oid
            }
        }
        if (idsOnLine.size == 1) {
            val soleId = idsOnLine.single()
            if (soleId in knownOrderIds) {
                linesByOrderId.getValue(soleId).add(line)
            }
        }
    }

    return distinctOrderKeys.map { key ->
        val (platform, orderId) = key
        val primary = firstMatchByKey.getValue(key)
        val boundText = linesByOrderId[orderId].orEmpty().joinToString("\n").trim()
        if (boundText.isEmpty()) {
            minimalOrderCard(platform, orderId, primary.payUrl)
        } else {
            val thumbs = allowedThumbUrlRegex.findAll(boundText).map { it.value }.distinct().toList()
            buildCardFromSegment(
                platform = platform,
                orderId = orderId,
                payUrl = primary.payUrl,
                segment = boundText,
                thumbs = thumbs,
                referenceTimeMs = referenceTimeMs,
                zone = zone,
            )
        }
    }
}

private fun minimalOrderCard(
    platform: OrderPlatform,
    orderId: String,
    payUrl: String,
): OrbisOrderCardData = OrbisOrderCardData(
    platform = platform,
    orderId = orderId,
    status = "待支付",
    storeName = "${platform.label}门店",
    payUrl = payUrl,
)

private fun containsStandaloneToken(text: String, token: String): Boolean {
    if (token.isBlank()) return false
    var fromIndex = 0
    while (fromIndex < text.length) {
        val idx = text.indexOf(token, startIndex = fromIndex)
        if (idx < 0) return false
        val beforeOk = idx == 0 || !isTokenChar(text[idx - 1])
        val afterIdx = idx + token.length
        val afterOk = afterIdx >= text.length || !isTokenChar(text[afterIdx])
        if (beforeOk && afterOk) return true
        fromIndex = idx + 1
    }
    return false
}

private fun isTokenChar(ch: Char): Boolean =
    ch.isLetterOrDigit() || ch == '_' || ch == '-'

private fun findExplicitOrderIds(segment: String): Set<String> {
    val found = linkedSetOf<String>()
    explicitOrderIdTokenRegex.findAll(segment).forEach { m ->
        val tok = m.groupValues[1].trim()
        if (tok.isNotEmpty()) found += tok
    }
    standaloneLongDigitsRegex.findAll(segment).forEach { m ->
        val tok = m.groupValues[1].trim()
        if (tok.isNotEmpty()) found += tok
    }
    return found
}

private fun buildCardFromSegment(
    platform: OrderPlatform,
    orderId: String,
    payUrl: String,
    segment: String,
    thumbs: List<String>,
    referenceTimeMs: Long?,
    zone: ZoneId,
): OrbisOrderCardData {
    val clauses = segment.split(Regex("""[\r\n，,；;。]+"""))
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    val storeClause = clauses.firstOrNull { clause ->
        if (clause.contains("http", ignoreCase = true) ||
            clause.startsWith("送到") || clause.startsWith("配送至") || clause.startsWith("送至") ||
            clause.startsWith("收货地址") || clause.startsWith("合计") || clause.startsWith("实付") ||
            clause.startsWith("总计") || clause.startsWith("配送费") || clause.startsWith("打包费") ||
            itemClauseRegex.matches(clause) || hhMmDeadlineRegex.containsMatchIn(clause)
        ) {
            return@firstOrNull false
        }
        when (platform) {
            OrderPlatform.MCD -> clause.contains("麦当劳") || clause.contains("店") || clause.contains("餐厅")
            OrderPlatform.MEITUAN -> clause.contains("店") || clause.contains("餐厅") || clause.contains("馆")
            OrderPlatform.LUCKIN -> clause.contains("瑞幸") || clause.contains("店")
        }
    }

    val cleanedStore = storeClause
        ?.replace(Regex("""^(?:随后|另外|再下|第二单|第一单)\s*"""), "")
        ?.replace(Regex("""(?:的)?订单(?:号)?\s*[：:\s]*[0-9A-Za-z_-]*$"""), "")
        ?.removePrefix("门店：")?.removePrefix("门店:")
        ?.trim()
        ?.takeIf { it.isNotBlank() && it != "订单" }
        ?: "${platform.label}门店"

    val parsedItems = mutableListOf<OrbisOrderCardItem>()
    clauses.forEach { clause ->
        itemClauseRegex.find(clause)?.let { m ->
            val name = m.groupValues[1].trim()
            val qty = m.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
            val price = m.groupValues.getOrNull(3)?.takeIf { it.isNotBlank() }?.toDoubleOrNull()
            val thumb = thumbs.getOrElse(parsedItems.size) { "" }
            parsedItems += OrbisOrderCardItem(name = name, imageUrl = thumb, qty = qty, price = price)
        }
    }

    val deliveryFee = Regex("""配送费[：:\s¥￥]*(\d+(?:\.\d{1,2})?)""").find(segment)?.groupValues?.get(1)?.toDoubleOrNull()
    val packingFee = Regex("""(?:打包费|餐盒费)[：:\s¥￥]*(\d+(?:\.\d{1,2})?)""").find(segment)?.groupValues?.get(1)?.toDoubleOrNull()
    val total = Regex("""(?:合计|实付|总计)[：:\s¥￥]*(\d+(?:\.\d{1,2})?)""").find(segment)?.groupValues?.get(1)?.toDoubleOrNull()
    val address = Regex("""(?:送到|配送至|送至|收货地址)[：:\s]*([^，,\r\n。；;]+)""").find(segment)?.groupValues?.get(1)?.trim().orEmpty()

    var expireMs: Long? = null
    var expireText = ""
    hhMmDeadlineRegex.find(segment)?.let { m ->
        expireText = m.groupValues[1]
        expireMs = resolveHhMmToEpochMs(expireText, referenceTimeMs, zone)
    }

    return OrbisOrderCardData(
        platform = platform,
        orderId = orderId,
        status = "待支付",
        storeName = cleanedStore,
        items = parsedItems,
        total = total,
        deliveryFee = deliveryFee,
        packingFee = packingFee,
        address = address,
        payUrl = payUrl,
        expirePayTimeMs = expireMs,
        expirePayTimeText = expireText,
    )
}

private fun mergeCards(primary: OrbisOrderCardData, secondary: OrbisOrderCardData): OrbisOrderCardData {
    val bestItems = when {
        primary.items.isEmpty() -> secondary.items
        secondary.items.isEmpty() -> primary.items
        primary.items.any { it.imageUrl.isNotBlank() } -> primary.items
        secondary.items.any { it.imageUrl.isNotBlank() } -> secondary.items
        secondary.items.size > primary.items.size -> secondary.items
        else -> primary.items
    }
    return OrbisOrderCardData(
        platform = primary.platform,
        orderId = primary.orderId,
        status = primary.status.ifBlank { secondary.status },
        storeName = if (primary.storeName != "${primary.platform.label}门店") primary.storeName else secondary.storeName,
        items = bestItems,
        total = primary.total ?: secondary.total,
        deliveryFee = primary.deliveryFee ?: secondary.deliveryFee,
        packingFee = primary.packingFee ?: secondary.packingFee,
        address = primary.address.ifBlank { secondary.address },
        payUrl = primary.payUrl.ifBlank { secondary.payUrl },
        expirePayTimeMs = primary.expirePayTimeMs ?: secondary.expirePayTimeMs,
        expirePayTimeText = primary.expirePayTimeText.ifBlank { secondary.expirePayTimeText },
        appPackage = primary.appPackage.ifBlank { secondary.appPackage },
    )
}

internal fun formatOrderCountdown(
    expirePayTimeMs: Long?,
    expirePayTimeText: String,
    nowMs: Long,
): Pair<String, Boolean> {
    if (expirePayTimeMs == null || expirePayTimeMs <= 0L) {
        val text = if (expirePayTimeText.isNotBlank()) "等待支付（$expirePayTimeText 前）" else "等待支付"
        return text to false
    }
    val diffMs = expirePayTimeMs - nowMs
    if (diffMs <= 0L) {
        return "支付已超时，请确认订单状态" to true
    }
    val totalSec = diffMs / 1000L
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.CHINA, "等待支付，还有 %02d:%02d", mins, secs) to false
}

internal fun formatYuan(value: Double?): String {
    if (value == null) return "--"
    val cents = (value * 100.0).roundToInt()
    return if (cents % 100 == 0) {
        (cents / 100).toString()
    } else if (cents % 10 == 0) {
        String.format(Locale.US, "%.1f", cents / 100.0)
    } else {
        String.format(Locale.US, "%.2f", cents / 100.0)
    }
}

private fun JsonObject.stringOrNull(vararg keys: String): String? {
    for (k in keys) {
        val content = (this[k] as? JsonPrimitive)?.contentOrNull?.trim()
        if (!content.isNullOrEmpty()) return content
    }
    return null
}

private fun JsonObject.yuanOrNull(centsKeys: Array<String>, yuanKeys: Array<String>): Double? {
    for (k in yuanKeys) {
        val num = (this[k] as? JsonPrimitive)?.doubleOrNull
        if (num != null && num.isFinite()) return num
    }
    for (k in centsKeys) {
        val cents = (this[k] as? JsonPrimitive)?.longOrNull
        if (cents != null) return cents / 100.0
    }
    return null
}

private fun parseExpireTime(
    elem: JsonElement?,
    referenceTimeMs: Long?,
    zone: ZoneId,
): Pair<Long?, String> {
    val prim = elem as? JsonPrimitive ?: return null to ""
    val num = prim.doubleOrNull
    if (num != null && num.isFinite()) {
        val ms = if (num < 1_000_000_000_000.0) (num * 1000.0).toLong() else num.toLong()
        return ms to ""
    }
    val text = prim.contentOrNull?.trim().orEmpty()
    if (text.isEmpty()) return null to ""
    text.toDoubleOrNull()?.let { n ->
        val ms = if (n < 1_000_000_000_000.0) (n * 1000.0).toLong() else n.toLong()
        return ms to text
    }
    runCatching { return Instant.parse(text).toEpochMilli() to text }
    runCatching {
        val dt = LocalDateTime.parse(text.replace(' ', 'T'), DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        return dt.atZone(zone).toInstant().toEpochMilli() to text
    }
    if (Regex("""^\d{1,2}:\d{2}$""").matches(text)) {
        return resolveHhMmToEpochMs(text, referenceTimeMs, zone) to text
    }
    return null to text
}

private fun resolveHhMmToEpochMs(
    hhMm: String,
    referenceTimeMs: Long?,
    zone: ZoneId,
): Long? {
    if (referenceTimeMs == null || referenceTimeMs <= 0L) return null
    return runCatching {
        val refDt = LocalDateTime.ofInstant(Instant.ofEpochMilli(referenceTimeMs), zone)
        val parts = hhMm.split(':')
        val targetTime = LocalTime.of(parts[0].toInt(), parts[1].toInt())
        var candidate = LocalDateTime.of(refDt.toLocalDate(), targetTime)
        val candidateMs = candidate.atZone(zone).toInstant().toEpochMilli()
        // Only roll to the next day when the message was created near midnight and deadline crossed 00:00.
        if (candidateMs < referenceTimeMs - 12 * 3600_000L) {
            candidate = candidate.plusDays(1)
        }
        candidate.atZone(zone).toInstant().toEpochMilli()
    }.getOrNull()
}
