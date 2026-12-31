package cn.bijia.app.device

import cn.bijia.app.Offer
import cn.bijia.app.ai.containsOption
import cn.bijia.app.shop.ShopRules
import org.json.JSONObject

private val picker = Regex("""^(?:共?\s*\d+\s*款|已选(?!中款式)|选择规格|选择型号|请选择|选择口味|规格$|选择$|口味$)""")
private val unit = Regex("""(?i)\d\s*(?:克|[k千公]?g|斤|公斤|千克|毫升|ml|升|袋|包|件|盒|瓶|TB|GB|寸|码)""")
private val incomplete = Regex("""(?:省略|\.{2}|…|[*×xX/]\s*$|请选择|无货|售罄|暂不销售|已下架)""")
private val selectionPrefix = Regex("""^(已选择|已选中|已选|当前规格)\s*[:：]?\s*(?:款式\s*)?""")
internal val galleryStyle=Regex("""款式[0-9]{1,2}[,，]可选""")

internal fun VScreenFrame.pickers() = elements.filter {
    it.clickable && !it.editable && allowedTarget(it) && picker.containsMatchIn(it.text)
}

internal fun VScreenFrame.productTitle(query:String) = elements.asSequence()
    .map { it.text.replace(Regex("""[\u200B-\u200D\uFEFF]"""),"").trim() }
    .filter { it.length in 5..128 && ShopRules.matchesDetail(it,query) && safeLabel(it) && !it.startsWith("已选") &&
        !it.startsWith("款式") && !ShopRules.price.containsMatchIn(it) && !it.contains("榜第") }
    .maxByOrNull { it.length }

internal data class SkuPanel(
    val selected:String?, val amounts:List<String>, val options:List<String>
) {
    fun current(wanted:String?) = selected!=null && amounts.isNotEmpty() &&
        (wanted==null || containsOption(selected,wanted))

    fun prompt() = "提取当前选中商品的到手价，优先到手价或券后价，忽略原价、月供和其他规格。仅返回JSON {\"price\":\"数字\"}\n"+
        "已选：$selected\n"+amounts.joinToString("\n")

    fun quote(item:Listing,raw:String):Offer? {
        val spec=selected ?: return null
        val price=runCatching { JSONObject(raw).optString("price").trim().trim('¥','￥','元')
            .takeIf { it.matches(Regex("""\d{1,8}(?:\.\d{1,2})?""")) }?.toBigDecimal() }.getOrNull() ?: return null
        val label=amounts.firstOrNull { detailPrice(it)?.compareTo(price)==0 } ?: return null
        return Offer(item.platform,item.title,item.shop,price.toDouble(),spec,source=DEVICE_SOURCE,
            risk="选中规格页面价，未核实结算金额",note="已选「$spec」，价格依据「$label」")
    }
}

internal fun VScreenFrame.skuPanel():SkuPanel {
    val inline=elements.any { it.text.startsWith("已选中款式") }
    val choices=elements.filter { it.clickable && !it.editable && optionLabel(it.text) &&
        !Regex("单件净含量|包装规格|品名|商品参数|参数对比|已购买|已购|好评|榜第").containsMatchIn(it.text) &&
        (!inline || it.text.startsWith("款式 ")) &&
        !incomplete.containsMatchIn(it.text) && (unit.containsMatchIn(it.text) || it.text.startsWith("款式 ") ||
            (app==ShopRules.packages["淘宝"] && galleryStyle.matches(it.text))) &&
        elements.count { other -> it.text==other.text }==1 }
    val chosen=elements.mapNotNull { e ->
        if(!selectionPrefix.containsMatchIn(e.text)) null else e.text.replaceFirst(selectionPrefix,"").trim()
            .takeIf { optionLabel(it) && !incomplete.containsMatchIn(it) }
    }.distinct()
    val selected=chosen.singleOrNull() ?: choices.singleOrNull { it.selected }?.text?.removePrefix("款式 ")
    val labels=elements.map { it.text }.filter {
        it.length<=54 && safeLabel(it) && detailPrice(it)!=null &&
            !Regex("会员|膨胀|免息|已省|运费|每期|返现|满减|配送|红包|地址|购买|待付|可省|立省|领券减|优惠前|省[¥￥]|划线|参考价|起价").containsMatchIn(it) &&
            !unit.containsMatchIn(it)
    }.distinct()
    val prices=labels.filter { it.contains("到手价") || it.contains("券后价") }.ifEmpty { labels }
    return SkuPanel(selected,prices,choices.map { it.text.removePrefix("款式 ").trim() }.take(18))
}
