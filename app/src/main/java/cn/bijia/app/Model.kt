package cn.bijia.app

import java.net.URI
import java.util.Locale

val platforms = linkedMapOf(
    "淘宝" to "com.taobao.taobao",
    "京东" to "com.jingdong.app.mall",
    "拼多多" to "com.xunmeng.pinduoduo"
)
const val defaultEndpoint = "https://api.openai.com/v1/responses"
const val defaultModel = "gpt-5.4-mini"

data class Plan(
    val query:String, val spec:String, val question:String="", val depth:String="标准",
    val unit:String="", val constraints:String="", val intent:String="compare", val openDetails:Boolean=false,
    val requireVariantSwitch:Boolean=false
)

data class Offer(
    val platform:String, val title:String, val shop:String, val price:Double, val spec:String="",
    val original:Double?=null, val discount:String="", val risk:String="", val trusted:Boolean=false,
    val trustReason:String="", val url:String="", val source:String="", val verified:Boolean=false,
    val unitPrice:Double?=null, val unit:String="", val note:String="", val evidence:String="",
    val timestamp:Long=System.currentTimeMillis()
)

fun money(price:Double) = "¥" + String.format(Locale.US, "%.2f", price).removeSuffix(".00")

fun secureUrl(raw:String): Boolean = runCatching {
    val u = URI(raw)
    u.scheme == "https" && !u.host.isNullOrBlank() && u.rawUserInfo == null &&
        u.rawFragment == null && u.rawQuery == null && !raw.contains('\\')
}.getOrDefault(false)

fun shopLink(platform:String, raw:String):Boolean = runCatching {
    val uri = URI(raw)
    val h = uri.host?.lowercase() ?: return false
    val hosts = when(platform) {
        "淘宝" -> listOf("taobao.com", "tmall.com", "tb.cn", "tmall.hk", "taobao.cn")
        "京东" -> listOf("jd.com", "jd.hk", "3.cn", "jingxi.com")
        "拼多多" -> listOf("pinduoduo.com", "yangkeduo.com")
        else -> emptyList()
    }
    uri.scheme == "https" && uri.rawUserInfo == null && uri.port in listOf(-1,443) &&
        !raw.contains('\\') && hosts.any { h == it || h.endsWith("."+it) }
}.getOrDefault(false)

data class Picks(val cheapest:Offer?, val trusted:Offer?, val value:Offer?, val unit:String, val verifiedOnly:Boolean)

// Only compare a common unit when every offer has one. A checkout price outranks
// page estimates in the confirmed-only section, never silently in the full list.
fun recommend(offers:List<Offer>, verifiedOnly:Boolean = false):Picks {
    val valid = offers.filter { it.price.isFinite() && it.price > 0 && (!verifiedOnly || it.verified) }
    val unit = valid.map { it.unit.trim() }.distinct().singleOrNull()?.takeIf { u ->
        u.isNotBlank() && valid.all { it.unitPrice != null && it.unitPrice.isFinite() && it.unitPrice > 0 }
    }.orEmpty()
    fun cost(o:Offer):Double = if(unit.isNotBlank()) o.unitPrice!! else o.price
    val minimum = valid.minWithOrNull(compareBy<Offer> { cost(it) }.thenByDescending { it.verified })
    val trusted = valid.filter { it.trusted && it.trustReason.isNotBlank() }.minByOrNull { cost(it) }
    // Price contributes at most 70 points. Only documented trust and checkout
    // evidence get a bonus. Risks such as unclear warranty lower the score.
    val value = minimum?.let { base ->
        valid.maxByOrNull {
            70 * cost(base) / cost(it) +
                (if (it.trusted && it.trustReason.isNotBlank()) 18 else 0) +
                (if (it.verified) 12 else 0) - (if (it.risk.isNotBlank()) 10 else 0)
        }
    }
    return Picks(minimum, trusted, value, unit, verifiedOnly)
}

fun mergeOffers(existing:List<Offer>, incoming:List<Offer>):List<Offer> {
    fun key(o:Offer) = listOf(o.platform, o.shop, o.spec, o.title, o.price, o.source, o.url)
    return (existing + incoming).filter {
        it.platform in platforms && it.title.isNotBlank() && it.price.isFinite() && it.price > 0
    }.asReversed().distinctBy(::key).asReversed().takeLast(150)
}
