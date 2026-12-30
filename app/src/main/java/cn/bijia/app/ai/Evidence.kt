package cn.bijia.app.ai

import cn.bijia.app.Offer
import cn.bijia.app.Plan
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URI
import java.text.Normalizer

internal val markets = mapOf(
    "淘宝" to listOf("taobao.com", "tmall.com", "tb.cn"),
    "京东" to listOf("jd.com", "3.cn"),
    "拼多多" to listOf("yangkeduo.com", "pinduoduo.com", "pdd.cn")
)

internal object ProductLinks {
    private val url = Regex("""https?://[^\s<>"'，。；、！？（）【】《》\u3400-\u9FFF]+""", RegexOption.IGNORE_CASE)
    private val jd = Regex("""/(?:product/|item/)?(\d{4,22})\.html""")
    private fun parse(value: String): URI? = runCatching {
        URI(value.trim()).takeIf {
            it.scheme?.lowercase() in listOf("https", "http") && !it.host.isNullOrEmpty() &&
                it.userInfo == null && it.port == -1 && it.rawAuthority.equals(it.host, true)
        }
    }.getOrNull()

    fun find(text: String): Sequence<String> = url.findAll(text).map { it.value.trimEnd('.', ',', ')', ']') }

    fun platform(link: String): String? {
        val host = parse(link)?.host?.lowercase() ?: return null
        return markets.entries.firstOrNull { (_, domains) ->
            domains.any { host == it || host.endsWith("." + it) }
        }?.key
    }

    // Match product identity only. Never forward query strings supplied by a model.
    fun product(link: String, platform: String): String? {
        val uri = parse(link) ?: return null
        if (this.platform(link) != platform) return null
        val host = uri.host.lowercase()
        val path = uri.rawPath ?: return null
        fun id(key: String): String? = uri.rawQuery.orEmpty().split('&')
            .filter { it.substringBefore('=') == key }.singleOrNull()
            ?.substringAfter('=')?.takeIf { it.matches(Regex("""\d{4,22}""")) }
        return when {
            host in setOf("item.m.jd.com", "item.jd.com") -> {
                val item = if (path == "/ware/view.action") id("wareId") else jd.matchEntire(path)?.groupValues?.get(1)
                item?.let { "https://item.jd.com/" + it + ".html" }
            }
            host in setOf("item.taobao.com", "detail.tmall.com", "detail.m.tmall.com", "h5.m.taobao.com",
                "item.m.taobao.com", "main.m.taobao.com") &&
                path in setOf("/item.htm", "/awp/core/detail.htm", "/detail/index.html") -> {
                val site = if (host.endsWith(".tmall.com")) "detail.tmall.com" else "item.taobao.com"
                id("id")?.let { "https://" + site + "/item.htm?id=" + it }
            }
            host in setOf("mobile.yangkeduo.com", "mobile.pinduoduo.com", "m.pinduoduo.com") &&
                path in setOf("/goods.html", "/goods2.html", "/goods1.html") ->
                id("goods_id")?.let { "https://mobile.yangkeduo.com/goods.html?goods_id=" + it }
            else -> null
        }
    }
}

internal fun JSONObject.field(key: String, limit: Int = 200): String =
    (opt(key) as? String)?.trim()?.replace(Regex("""[\p{Cc}\p{Cf}]+"""), " ")?.take(limit).orEmpty()

internal fun JSONObject.flag(key: String) = opt(key) as? Boolean == true

private val amount = Regex("""(?<![0-9.])\d{1,9}(?:\.\d{1,2})?(?![0-9.])""")
private val grouping = Regex("""(?<=\d),(?=\d{3}(?:[,\.]|[^\d]|$))""")
private val checkoutAmount = Regex(
    """(?:应付金额|应付款|实付金额|实际支付|需付款|实付款|实付|应付|待支付|需支付|合计支付|应支付|还需付|总计|合计)""" +
        """(?:\(含运费\))?[\s:¥元|]*([0-9]{1,9}(?:\.[0-9]{1,2})?)(?![0-9.]|[\s]*[件个笔])"""
)
private fun normalize(text: String) =
    Normalizer.normalize(text, Normalizer.Form.NFKC).replace(grouping, "")

private fun containsAmount(text: String, price: BigDecimal): Boolean =
    amount.findAll(normalize(text)).any { it.value.toBigDecimal().compareTo(price) == 0 }

private fun confirmsProduct(screen: String, query: String, spec: String): Boolean {
    fun compact(s: String) = normalize(s).lowercase().filter { it.isLetterOrDigit() }
    val text = compact(screen)
    val words = query.split(' ').map(::compact).filter(String::isNotBlank)
    val variation = compact(spec)
    return words.isNotEmpty() && words.all(text::contains) && variation.isNotEmpty() && variation in text
}

internal fun confirmsAmount(text: String, price: BigDecimal): Boolean {
    val normalized = normalize(text)
    if (Regex("待支付订单|支付成功|订单已提交|支付密码|预售定金|应付定金|待付尾款|预估实付|预估合计|分期月供").containsMatchIn(normalized)) return false
    val amounts = checkoutAmount.findAll(normalized).map { it.groupValues[1].toBigDecimal().stripTrailingZeros() }.toSet()
    return amounts.singleOrNull()?.compareTo(price) == 0
}

private fun money(o: JSONObject, key: String): BigDecimal? {
    val n = (o.opt(key) as? Number)?.toString()?.toBigDecimalOrNull() ?: return null
    return n.takeIf { it.signum() > 0 && it <= BigDecimal("99999999.99") && it.stripTrailingZeros().scale() <= 2 }
}

private fun hasBadge(platform: String, badge: String): Boolean = when (platform) {
    "京东" -> badge in listOf("自营", "京东自营", "官方旗舰店", "京东官方旗舰店")
    "淘宝" -> badge in listOf("官方旗舰店", "天猫官方旗舰店", "天猫超市", "天猫国际自营")
    "拼多多" -> badge in listOf("官方旗舰店", "品牌官方旗舰店")
    else -> false
}

private val amountsPerPack = Regex("""(\d+(?:\.\d+)?)(kg|ml|g|l|斤|抽|片|瓶|罐|卷|件|个|包|袋|盒|箱|台|双)?(?:装)?""")
private val comparable = Regex("""(\d+(?:\.\d+)?)?(kg|ml|g|l|斤|抽|片|瓶|罐|卷|件|个|包|袋|盒|箱|台|双)""")
private fun base(unit: String) = when (unit) {
    "ml", "l" -> "volume"
    "g", "kg", "斤" -> "weight"
    else -> unit
}
private fun scale(unit: String) = when (unit) {
    "l", "kg" -> 1000.0
    "斤" -> 500.0
    else -> 1.0
}

/** Derive common measurements from the quoted pack, rather than trusting model arithmetic. */
internal fun observedUnits(unit: String, pack: String, estimate: Double): Double? {
    fun canonical(value: String) = normalize(value).lowercase().filterNot(Char::isWhitespace)
        .replace("毫升", "ml").replace("升", "l").replace("千克", "kg").replace("公斤", "kg").replace("克", "g")
    val key = canonical(unit)
    val target = comparable.matchEntire(key)
    val alternative = estimate.takeIf { it.isFinite() && it in 0.000001..10000000.0 }
    if (target == null) return alternative
    val measure = target.groupValues[2]
    val quantity = (target.groupValues[1].toDoubleOrNull() ?: 1.0) * scale(measure)
    val values = canonical(pack).split('×', '*', 'x').map {
        amountsPerPack.matchEntire(it)?.groupValues ?: return alternative
    }
    val primary = values.singleOrNull { base(it[2]) == base(measure) } ?: return null
    val size = primary[1].toDouble() * scale(primary[2])
    var multiplier = 1.0
    for (part in values) {
        if (part === primary) continue
        if (base(part[2]) in listOf("volume", "weight") || '.' in part[1]) return null
        multiplier *= part[1].toDouble()
    }
    return (size * multiplier / quantity).takeIf { it.isFinite() && it in 0.000001..10000000.0 }
}

/** The model proposes observations. Platform, source, trust and verification are decided locally. */
internal fun parseOffers(
    reply: Reply, plan: Plan, platform: String, stage: String, screen: String = "", hasImage: Boolean = false
): List<Offer> {
    val web = stage == "网页检索"
    val checkout = stage == "确认订单"
    val upload = stage == "用户截图"
    val rows = reply.data().optJSONArray("offers")?.objects() ?: throw IOException("商品列表格式无法识别。")
    val links = if (web) reply.sources.asSequence() else ProductLinks.find(screen)
    val known = links.mapNotNull { ProductLinks.product(it, platform) }.toSet()
    return rows.mapNotNull { row ->
        val name = row.field("market").let { if (it == "天猫") "淘宝" else it }
        if (name !in markets || (platform.isNotBlank() && platform != name)) return@mapNotNull null
        val title = row.field("title", 120)
        val spec = row.field("spec", 120)
        val shop = row.field("shop", 55)
        if (!row.flag("matched") || title.isEmpty() || spec.isEmpty()) return@mapNotNull null
        val price = money(row, "price") ?: return@mapNotNull null
        val quote = row.field("priceQuote", 100)
        if (!containsAmount(quote, price)) return@mapNotNull null
        val link = ProductLinks.product(row.field("url", 2048), name)?.takeIf { it in known }
        if (web && link == null) return@mapNotNull null
        if (!web && !hasImage && !containsAmount(screen, price)) return@mapNotNull null
        val verified = checkout && platform == name && rows.size == 1 && row.flag("singleTargetDue") &&
            confirmsProduct(screen, plan.query, spec) && confirmsAmount(screen, price) && confirmsAmount(quote, price)
        val original = money(row, "original")?.takeIf { it > price }
        val badge = row.field("badge", 25)
        val trusted = hasBadge(name, badge) && shop.isNotBlank() &&
            (web || upload || screen.contains(badge))
        val unit = row.field("unit", 16)
        val unitQuote = row.field("quantityQuote", 50)
        val quantity = observedUnits(unit, unitQuote, row.optDouble("units", 0.0))
        val unitPrice = if (quantity != null && plan.unit.isNotEmpty() && plan.unit == unit && unitQuote.isNotBlank()) {
            price.divide(BigDecimal.valueOf(quantity), 6, RoundingMode.HALF_UP).toDouble().takeIf { it > 0 }
        } else null
        val risk = listOfNotNull(
            when {
                web -> "公开报价，时效和个人优惠待核实"
                upload -> "用户图片识别，价格时效待核实"
                checkout && !verified -> "无法核实单品应付金额"
                !verified -> "尚未核实结算金额"
                else -> null
            }, row.field("risk", 140).ifBlank { null }
        ).joinToString("。")
        Offer(
            platform = name, title = title, shop = shop.ifBlank { "店铺未显示" },
            price = price.toDouble(), spec = spec, original = original?.toDouble(),
            discount = row.field("discount", 230), risk = risk, trusted = trusted,
            trustReason = if (trusted) "页面标识 · " + badge else "未见可确认的自营或官方标识",
            url = link.orEmpty(), verified = verified,
            source = when {
                web -> "网页检索"
                upload -> "用户截图"
                checkout -> "结算页面"
                else -> "购物页面"
            },
            unitPrice = unitPrice, unit = if (unitPrice != null) unit else "",
            note = listOfNotNull(row.field("note", 120).ifBlank { null },
                if (unitPrice != null) unitQuote else null, "价格依据「" + quote + "」").joinToString(" · ")
        )
    }.distinctBy { listOf(it.platform, it.url, it.shop, it.title, it.spec, it.price) }
}
