package cn.bijia.app.shop

internal enum class Tap { SEARCH, SUBMIT_SEARCH, PRODUCT, COUPON, SPEC, OPTION, ADD, CART, CHECKOUT }

/** Static, local rules. No server response, WebView script or model action can dispatch a tap. */
internal object ShopRules {
    val packages = mapOf(
        "淘宝" to "com.taobao.taobao",
        "京东" to "com.jingdong.app.mall",
        "拼多多" to "com.xunmeng.pinduoduo"
    )

    val searchHint = Regex("搜索|搜一搜|搜商品|找商品|search", RegexOption.IGNORE_CASE)
    val submitSearch = setOf("搜索", "搜一搜", "搜商品", "搜 索", "搜索 按钮")
    val addToCart = setOf("加入购物车", "加入购物袋", "加购")
    val freeCoupon = setOf("免费领券", "免费领取优惠券", "免费领优惠券", "免费领店铺券")
    val skuOpen = setOf("选择规格", "选择型号", "选择商品规格", "选择颜色分类")
    val settleOne = Regex("""(?:去结算|结算)\s*[(（]\s*1\s*[)）]""")
    val safetyGate = Regex(
        "验证码|密码登录|输入密码|设置密码|忘记密码|支付密码|一键登录|立即登录|请登录|手机号登录|登录注册|登录/注册|验证码登录|" +
            "人脸识别|实名认证|身份验证|验证身份|安全验证|安全检测|拖动滑块|滑动验证|请完成验证|请先验证|扫码登录|" +
        "输入手机号|输入手机号码|短信登录|授权登录|授权绑定|请先登录|收银台|立即支付|确认支付|付款码|银行卡号|收款码|指纹支付|免密开通|" +
            "验证支付|等待付款|立即付款|确认付款|交易密码|支付验证|人机验证|安全校验|身份校验|滑块验证|登录密码|动态口令|" +
            "请输入证件|输入身份证|验证码校验|银行卡管理|忘记登录|captcha|password|verify_code|paymentcode|face_verify|" +
            "登录|绑定手机号|刷脸验证|指纹验证|请填写手机号|账号验证|请验证本人身份|刷脸支付|支付确认|付款确认|确认收货|" +
            "短信校验|验证手机号|收货地址管理|退款申请|退款详情|收支记录|订单详情|待付款|已下单|订单已提交",
        RegexOption.IGNORE_CASE
    )
    private val noAction = Regex(
        "付款|支付|下单|下订|订购|提交|确认订单|免密|购买|去拼单|拼单买|参团|发起拼单|单独买|抢购|预订|付定金|" +
            "立即买|兑换|开通|续费|扣费|订阅|授权|同意|允许|删除|清空|关注|绑定|注册|登录|验证码|钱包|转账|借款|退款|" +
            "马上买|去买|立即拼|参拼|拼购|开团|秒杀|预付|付钱|预定|扣款|确定|确认|注册|下一步|直接买|购买|签约|提现|领红包|" +
            "buy|payment|paynow|submit|placeorder|purchase|confirm|checkoutnow|subscribe|paybtn|btnpay|(?:^|[^a-z])pay(?:$|[^a-z])",
        RegexOption.IGNORE_CASE
    )
    val externalCost = Regex("兑换|开通|续费|扣费|用积分|消耗积分|消耗金币|消耗京豆|授权|付费|试用|自动续|入会|先用后付|消耗权益|付定金|同意协议")
    val price = Regex("""[¥￥]\s*\d|[0-9]\s*元|券后价|到手价|预估到手|折后价|补贴价""")
    val results = Regex("综合|销量|筛选|排序|百亿补贴|价格升序|价格降序|已售|已拼|付款人数")
    val detail = Regex("加入购物车|商品详情|立即购买|选择规格|选择型号|立即拼单|单独购买|已选[:：]|发起拼单")
    val sku = Regex("已选择|已选[:： ]|请选择规格|颜色分类|选择型号|选择规格|购买数量|请选择颜色|版本类型|规格参数")
    val cart = Regex("购物车(?:\\s*[(（]\\d+[)）])?|购物袋")
    val settlement = Regex("去结算|结算\\s*[(（]|全选")
    private val confirmation = Regex("确认订单|填写订单|订单确认|提交订单|提交并支付|提交并付款|订单结算|确认购买|确认交易|确认下单|立即下单|核对订单|订单预览")
    private val payable = Regex("""(?:实付|应付|合计|订单金额|还需支付|需支付|支付金额|总计|总额)(?:金额|款)?\s*[:：]?\s*[¥￥]?\s*\d""")
    private val filter = Regex("[^\\p{L}\\p{N}]")
    private val details = Regex("\\b(?:http|https)://\\S+|1[3-9]\\d{9}|\\d{15,19}[Xx]?")

    fun clean(input: String) = details.replace(input, "…").trim()
    fun norm(input: String) = filter.replace(input.lowercase(), "")
    fun unsafeControl(label: String) = noAction.containsMatchIn(label) || noAction.containsMatchIn(norm(label))
    fun sensitive(text: String) = safetyGate.containsMatchIn(text) || safetyGate.containsMatchIn(norm(text))
    fun terminal(text: String) = confirmation.containsMatchIn(norm(text))

    fun selectedSpec(label: String, query: String): Boolean {
        if (!label.startsWith("已选")) return false
        val spec = norm(label.removePrefix("已选").removePrefix("择"))
        return spec.length >= 2 && spec in norm(query)
    }

    // Last gate, independent from the UI selector. A checkout-shaped label is valid only
    // in the single-item cart branch. A search result can never double as a transaction.
    fun canTap(tap: Tap, label: String, id: String, screen: String, query: String, allowCart: Boolean): Boolean {
        if (unsafeControl("$label $id") || terminal(screen) || sensitive(screen)) return false
        val stage = stage(screen)
        val cartOnly = tap !in setOf(Tap.SEARCH, Tap.SUBMIT_SEARCH, Tap.PRODUCT)
        if (cartOnly && !allowCart) return false
        val orderControl = Regex("结算|领券|加购|加入购物|购物车|购物袋|领取|抢券|抽奖|开抢|拼单")
        return when (tap) {
            Tap.SEARCH -> stage !in setOf("购物车", "规格选择") &&
                !orderControl.containsMatchIn(label) && searchHint.containsMatchIn("$label $id")
            Tap.SUBMIT_SEARCH -> stage !in setOf("购物车", "规格选择") && label in submitSearch
            Tap.PRODUCT -> stage == "搜索结果" && matches(label, query) && !orderControl.containsMatchIn(label)
            Tap.COUPON -> stage == "商品详情" && label in freeCoupon && !externalCost.containsMatchIn(screen)
            Tap.SPEC -> stage == "商品详情" && label in skuOpen
            Tap.OPTION -> stage == "规格选择" && !orderControl.containsMatchIn(label) &&
                !externalCost.containsMatchIn(label) && Regex("sku|spec|option|attr|variant", RegexOption.IGNORE_CASE).containsMatchIn(id) &&
                norm(label).length >= 2 && query.split(Regex("""[\s,，、;/；]+""")).any { norm(it) == norm(label) }
            Tap.ADD -> stage in setOf("商品详情", "规格选择") && label in addToCart &&
                !externalCost.containsMatchIn(screen)
            Tap.CART -> stage == "商品详情" && label in setOf("购物车", "去购物车")
            Tap.CHECKOUT -> stage == "购物车" && settleOne.matches(label) && !externalCost.containsMatchIn(screen)
        }
    }

    // Every term must be present in one title. Side effects also have separate SKU/page gates.
    fun matches(title: String, query: String): Boolean {
        val text = norm(title)
        val terms = query.lowercase().split(Regex("""[\s,，、;；/]+""")).map(::norm).filter { it.isNotBlank() }
        return terms.isNotEmpty() && terms.all { it in text }
    }

    // Some full product titles separate two overlapping terms, e.g.
    // "手撕肉脯 ... 猪肉". Both must occur in the same title. Search,
    // result card identity, selected option and price checks remain exact.
    fun matchesDetail(title:String,query:String):Boolean {
        if(matches(title,query)) return true
        val key=query.trim()
        if(key.length!=3 || !key.all { it in '\u4e00'..'\u9fff' }) return false
        val text=norm(title)
        return key.take(2) in text && key.takeLast(2) in text
    }

    fun stage(text: String): String? = when {
        sensitive(text) -> null
        terminal(text) -> if (payable.containsMatchIn(text)) "确认订单" else null
        cart.containsMatchIn(text) && settlement.containsMatchIn(text) -> "购物车"
        sku.containsMatchIn(text) && text.contains("数量") -> "规格选择"
        results.containsMatchIn(text) && price.containsMatchIn(text) &&
            (text.contains("筛选") || !detail.containsMatchIn(text)) -> "搜索结果"
        detail.containsMatchIn(text) && price.containsMatchIn(text) -> "商品详情"
        price.containsMatchIn(text) && (sku.containsMatchIn(text) || text.contains("优惠券")) -> "当前页面"
        else -> null
    }
}
