package cn.bijia.app.device

import cn.bijia.app.Offer
import cn.bijia.app.Plan
import cn.bijia.app.shop.ShopRules
import org.json.JSONObject
import java.text.Normalizer

private val inlinePrice=Regex("""[¥￥]|到手价?|现价|售价|价格|券后价?|活动价|补贴价|拼单价|\d+(?:\.\d+)?\s*元""")
private val spacedDot=Regex("""(?<=\d)\s*\.\s*(?=\d)""")
private val weightUnit=Regex("""(?i)^(100)?\s*(g|克|kg|千克|公斤|斤)$""")
private val uncertain=Regex("""售罄|无货|下架|[订定]金|元券|(?:元|\d)\s*起|(?:运费|[省减抵]|每(?:斤|件|包|袋|份|\d+克))\s*[:：]?\s*(?:¥|\d+(?:\.\d+)?\s*元)|(?:元|\d)\s*/\s*\d*(?:斤|千克|克|[kK]?[gG])""")
private val mass=Regex("""(?i)\d+(?:\.\d+)?\s*(?:千克|公斤|克|斤|kg|g)(?![a-z])""")
private val ambiguousPack=Regex("""(?i)多规格|任选|买\d+送|\d[-~至～]\d|\d(?:千克|公斤|克|斤|kg|g)/\d""")

internal data class CardLead(val card:Int,val text:String)

// A clipped Chinese title may omit a leading modifier. This only identifies
// candidates for a detail visit. It is never evidence of a confirmed match.
private fun possibleTitle(text:String,query:String):Boolean {
    if(ShopRules.matches(text,query)) return true
    val key=norm(query)
    return key.length>=3 && key.all { it in '\u4e00'..'\u9fff' } && key.drop(1) in norm(text)
}

internal fun cardLabels(labels:List<VScreenElement>,photos:List<VScreenElement>,query:String):List<VScreenElement> {
    val result=mutableListOf<VScreenElement>()
    for((id,footer) in labels.groupBy { it.card }) {
        if(id<=0) continue
        val original=footer.joinToString(" ") { it.text }
        val extra=photos.filter { line ->
            val text=line.text
            line.card==id && safeLabel(text) && !inlinePrice.containsMatchIn(text) &&
                !text.contains("每") && (possibleTitle(text,query) || mass.containsMatchIn(text)) &&
                !original.contains(text)
        }.distinctBy { it.text }
        result+=extra
        result+=footer
    }
    return result.mapIndexed { i,e -> e.copy(n=i+1) }
}

// Only the application-provided product boundary (or a self-contained label)
// can join text. Neither proximity nor a model answer can join different cards.
internal fun VScreenFrame.cardLeads(query:String):List<CardLead> =
    elements.asSequence().filter { !it.editable && it.text.isNotBlank() }
        .groupBy { if(it.card>0) it.card else -it.n }.mapNotNull { (id,rows) ->
            if(rows.any { !safeLabel(it.text) }) return@mapNotNull null
            val text=rows.joinToString(" ") { it.text }.replace(spacedDot,".").trim()
            if(text.length>320 || Regex("直播|看播|短视频|进直播间").containsMatchIn(text) ||
                leadTitle(text,query)==null) return@mapNotNull null
            CardLead(id,text)
        }.take(8)

internal fun leadTitle(card:String,query:String):String? {
    val start=inlinePrice.find(card)?.range?.first ?: return null
    val title=card.take(start).replace(Regex("""(?<!\d)\d{1,2}[:：]\d{2}[:：]\d{2}(?!\d)"""),"")
    return title.trimEnd(' ',',','|','·').takeIf { safeLabel(it) && possibleTitle(it,query) }
}

internal fun cardPrompt(plan:Plan,cards:List<String>):String {
    val weight=weightUnit.matches(plan.unit)
    val kind=if(weight) "克重" else "规格"
    val example=cards.indices.joinToString(",") { i ->
        """"${i+1}":{"price":"售价","spec":"$kind"}"""
    }
    return "逐行摘录${plan.query}售价(¥或元)和$kind。只输出JSON：{$example}\n"+
        cards.mapIndexed { i,text -> "${i+1} $text" }.joinToString("\n")
}

private fun leadSpec(plan:Plan,title:String,row:JSONObject):String {
    val spec=(row.opt("spec") as? String)?.substringAfterLast(':')?.substringAfterLast('：')?.trim()
        ?.takeIf { it.length in 2..64 && safeLabel(it) } ?: return ""
    val compact=title.filterNot(Char::isWhitespace)
    val exact=spec.filterNot(Char::isWhitespace)
    if(ambiguousPack.containsMatchIn(compact)) return ""
    if(weightUnit.matches(plan.unit) && (!mass.containsMatchIn(exact) ||
            mass.findAll(compact).map { it.value.lowercase() }.distinct().count()!=1)) return ""
    return spec.takeIf { Regex("(?<![0-9.x×*/])"+Regex.escape(exact)+"(?![0-9.x×*/])",RegexOption.IGNORE_CASE)
        .containsMatchIn(compact) }.orEmpty()
}

// A listing is only a lead for opening the product. An uncorroborated CPM price
// cannot identify a lead, and an incomplete pack must never imply a unit price.
internal fun listingLead(platform:String,plan:Plan,card:String,row:JSONObject):Offer? {
    val title=leadTitle(card,plan.query) ?: return null
    val amount=row.optString("price").trim().removeSuffix("元").removePrefix("¥").removePrefix("￥")
        .trim().takeIf { it.matches(Regex("""\d{1,8}(?:\.\d{1,2})?""")) }?.toBigDecimalOrNull() ?: return null
    val normalized=Normalizer.normalize(card,Normalizer.Form.NFKC)
    if(uncertain.containsMatchIn(normalized) || detailPrice(normalized)?.compareTo(amount)!=0) return null
    return Offer(platform,title,"店铺未显示",amount.toDouble(),leadSpec(plan,title,row),source=LISTING_SOURCE,
        risk="仅供选择待查商品，价格和规格以详情核实为准")
}
