package cn.bijia.app.device

import cn.bijia.app.Offer
import cn.bijia.app.Plan
import cn.bijia.app.ai.containsOption
import cn.bijia.app.ai.normalizedSpec
import cn.bijia.app.shop.ShopRules
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.text.Normalizer

internal const val DEVICE_SOURCE = "副屏采集"
internal const val LOCAL_SOURCE = "本机采集"

internal fun norm(s:String) = ShopRules.norm(Normalizer.normalize(s, Normalizer.Form.NFKC))
internal fun fail(message:String):Nothing = throw IOException(message)

private val privateText = Regex("""1[3-9]\d{9}|\d{15,}|收货地址|收件人|手机号|验证码|身份证|银行卡|https?://|sk-[a-zA-Z0-9_-]+|avs_""")
private val transaction = Regex("领券|购物[车袋]|加入购物|加购|结算|兑换|拼单|红包|抢购|下单|开卡|入会|收藏|分享|客服|增值服务|抽奖|删除|关注|立即买|砍价|抢券|领取|订金|预售|试用")
internal fun safeLabel(s:String) = s.length<=160 && !s.any(Char::isISOControl) &&
    !privateText.containsMatchIn(s) && !ShopRules.sensitive(s)

internal fun allowedTarget(e:VScreenElement):Boolean {
    val s=e.text
    return safeLabel(s) && !ShopRules.unsafeControl(s) &&
        !transaction.containsMatchIn(s) && !ShopRules.externalCost.containsMatchIn(s)
}

internal fun VScreenFrame.guard(pkg:String) {
    if(app!=pkg || width !in 1..10000 || height !in 1..10000) fail("商城窗口已改变")
    if(ShopRules.sensitive(text) || ShopRules.terminal(text) ||
        ShopRules.stage(text)=="购物车" || Regex("去结算|收货地址|收件人|请先验证|支付方式").containsMatchIn(text)) {
        fail("遇到登录、验证或交易页面，已停止操作")
    }
}

internal fun VScreenFrame.node(id:Int) = elements.singleOrNull { it.n == id }
internal fun VScreenFrame.labels() = elements.asSequence()
    .filter { it.text.isNotBlank() && safeLabel(it.text) }
    .map { "#"+it.n+" "+it.text.take(88) }.joinToString("\n").take(2600)

internal data class Product(val card:String, val listing:Listing, val page:Int)
internal data class Observation(
    val title:String, val shop:String, val options:List<String>, val offer:Offer?, val evidence:ByteArray
)

private val currency = Regex("""(?:[¥￥]|到手价?|现价|售价|价格|券后价?|活动价|补贴价|拼单价)\s*[:：]?\s*([0-9]{1,8}(?:\.\d{1,2})?)(?![.\d])|(?<![.\d])([0-9]{1,8}(?:\.\d{1,2})?)\s*元""")
private val invalidPrice = Regex("每期|月供|分期|原价|划线|已省|立减|省[¥￥]|补贴金额|[定订]金|尾款|预售|起售|元起|[0-9]起|[0-9]元?[/／]月|[0-9]\\s*[-~至～]|满[0-9]|已售罄|缺货")
private val specPrefix=Regex("""^(已选择|已选|当前规格)\s*[:：]?\s*""")
internal fun selectedSpec(label:String) =
    if(specPrefix.containsMatchIn(label)) label.replaceFirst(specPrefix,"").trim() else ""

internal fun optionLabel(s:String):Boolean = s.length in 1..48 && safeLabel(s) &&
    !ShopRules.unsafeControl(s) && !transaction.containsMatchIn(s) && !ShopRules.externalCost.containsMatchIn(s) &&
    !ShopRules.price.containsMatchIn(s) && !Regex("搜索|配送|地址|运费|详情|保障|数量|无货|售罄|促销|服务|分期|退换|评论|店铺|返回|已选|关闭|全部|取消|管理|更多|查看|展开|收起|切换|规格参数").containsMatchIn(s) &&
    s.any(Char::isLetterOrDigit)

internal fun detailPrice(raw:String):BigDecimal? {
    val s=Normalizer.normalize(raw,Normalizer.Form.NFKC).replace(Regex("""(?<=\d),(?=\d{3}(?:\D|$))"""),"")
    if(invalidPrice.containsMatchIn(s)) return null
    val match=currency.findAll(s).singleOrNull() ?: return null
    return (match.groups[1] ?: match.groups[2])?.value?.toBigDecimalOrNull()?.takeIf { it.signum()>0 }
}

// Copy product data only from numbered nodes on this screen. Model text never becomes an
// app command, price, title or shop. A spec list is not evidence that a spec was selected.
internal fun observe(
    platform:String, plan:Plan, frame:VScreenFrame, answer:JSONObject, previous:Observation?=null,
    requested:String?=null
):Observation {
    fun field(key:String):String = frame.node(answer.optInt(key,-1))?.text?.trim()
        ?.takeIf { safeLabel(it) }.orEmpty()
    val title=field("title").ifBlank { previous?.title.orEmpty() }
    if(title.isBlank() || !ShopRules.matches(title,plan.query) ||
        (previous!=null && normalizedSpec(title)!=normalizedSpec(previous.title))) fail("商品标题无法与查询目标对应")
    val shop=field("shop").ifBlank { previous?.shop.orEmpty() }
    if(previous!=null && previous.shop.isNotEmpty() && normalizedSpec(shop)!=normalizedSpec(previous.shop)) fail("店铺已改变")
    val options=answer.optJSONArray("options")?.let { a ->
        (0 until minOf(a.length(),18)).mapNotNull { i ->
            val e=frame.node(a.optInt(i,-1)) ?: return@mapNotNull null
            e.text.takeIf { !e.editable && optionLabel(it) && frame.elements.count { other -> other.text==it }==1 }
        }.distinct()
    }.orEmpty()
    val chosen=field("selected")
    val selected=selectedSpec(chosen)
    val fromTitle=(answer.opt("spec") as? String)?.trim()?.takeIf {
        it.length in 2..80 && title.contains(it) && safeLabel(it)
    }.orEmpty()
    val spec=selected.ifBlank { if(requested==null) fromTitle else "" }
    val amountLabel=field("price")
    val price=detailPrice(amountLabel)
    val optionConfirmed=requested==null || containsOption(selected,requested)
    val offer=if(answer.opt("match")==true && price!=null && spec.isNotBlank() && optionConfirmed &&
        !Regex("无货|已售罄|已下架|暂不销售").containsMatchIn(chosen+amountLabel)) {
        Offer(platform,title,shop.ifBlank { "店铺未显示" },price.toDouble(),spec,
            discount=field("discount").take(120), source=DEVICE_SOURCE,
            risk="页面参考价，未核实个人结算金额",note="价格依据「$amountLabel」")
    } else null
    return Observation(title,shop,options,offer,frame.jpeg)
}
