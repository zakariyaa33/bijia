package cn.bijia.app.shop

import org.junit.Assert.*
import org.junit.Test

class ShopRulesTest {
    private val query = "PS5 国行 光驱版"
    private val results = "综合 筛选 销量\n索尼 PS5 国行 光驱版\n¥3099"
    private val detail = "商品详情\nPS5 国行 光驱版\n已选：国行 光驱版\n￥3099\n加入购物车\n立即购买"
    private val sku = "请选择规格\n颜色分类\n购买数量\n国行 光驱版"
    private val cart = "购物车\n索尼 PS5 国行 光驱版\n全选\n合计 ¥2999\n去结算(1)"
    private val checkout = "确认订单\n商品详情\nPS5 国行 光驱版\n合计：¥2999\n提交订单"

    @Test fun stagesAreExplicitAndCheckoutNeedsAVisibleTotal() {
        assertEquals("搜索结果", ShopRules.stage(results))
        assertEquals("商品详情", ShopRules.stage(detail))
        assertEquals("规格选择", ShopRules.stage(sku))
        assertEquals("购物车", ShopRules.stage(cart))
        assertEquals("确认订单", ShopRules.stage(checkout))
        assertEquals("确认订单", ShopRules.stage("填写订单\n实付款\n￥ 2799.00"))
        assertNull(ShopRules.stage("提交订单\n运费包邮\n$detail"))
        assertNull(ShopRules.stage("欢迎回来"))
    }

    @Test fun verificationAndPaymentTakePriorityOverShoppingText() {
        for (marker in listOf("验证码", "请先登录", "请滑动验证", "人脸识别", "收银台", "立即付款",
            "请输入密码", "绑定银行卡号", "captcha", "password", "人机验证", "交易密码",
            "验 证 码", "刷脸验证", "登录", "确认收货", "订单详情", "支付确认")) {
            assertNull(marker, ShopRules.stage("$marker\n$checkout"))
            assertFalse(marker, ShopRules.canTap(Tap.ADD, "加购", "", "$marker\n$detail", query, true))
        }
    }

    @Test fun checkoutIsTerminalEvenIfItAlsoContainsShoppingControls() {
        for (title in listOf("确认订单", "提 交 订 单", "订单确认", "确认交易", "填写订单", "提交并支付")) {
            val screen = "$title\n$cart\n$detail\n$results"
            assertTrue(title, ShopRules.terminal(screen))
            for (tap in Tap.values()) {
                for (label in listOf("搜索", "加入购物车", "去结算(1)", "免费领券", "PS5 国行 光驱版")) {
                    assertFalse("$title $tap $label", ShopRules.canTap(tap, label, "search", screen, query, true))
                }
            }
        }
    }

    @Test fun suspiciousLabelsAndViewIdsCannotBecomeTapTargets() {
        val prohibited = listOf("提交订单", "确认并付款", "下 单", "立刻购买", "支付", "立即拼单",
            "开通会员", "订阅", "确认", "去支付", "立即付款", "免密", "扣款", "授权", "立即开通",
            "提交并支付", "立即下单", "place_order", "payNow", "confirm_order", "btn_pay", "submit_button")
        for (word in prohibited) {
            assertTrue(word, ShopRules.unsafeControl(word))
            assertFalse(word, ShopRules.canTap(Tap.ADD, "加购", word, detail, query, true))
            assertFalse(word, ShopRules.canTap(Tap.PRODUCT, "PS5 国行 光驱版 $word", "", results, query, true))
        }
    }

    @Test fun optionalGrantCannotBeBypassedByChangingTheActionType() {
        val cases = listOf(
            Triple(Tap.COUPON, "免费领券", detail),
            Triple(Tap.SPEC, "选择规格", detail),
            Triple(Tap.OPTION, "光驱版", sku),
            Triple(Tap.ADD, "加入购物车", detail),
            Triple(Tap.CART, "去购物车", detail),
            Triple(Tap.CHECKOUT, "去结算(1)", cart)
        )
        for ((tap, label, page) in cases) {
            assertTrue(label, ShopRules.canTap(tap, label, "sku_option", page, query, true))
            for (alt in Tap.values()) {
                assertFalse("$tap $alt", ShopRules.canTap(alt, label, "sku_option", page, query, false))
            }
        }
        assertTrue(ShopRules.canTap(Tap.PRODUCT, "索尼 PS5 国行 光驱版", "", results, query, false))
        assertTrue(ShopRules.canTap(Tap.SUBMIT_SEARCH, "搜索", "", "", query, false))
    }

    @Test fun onlySingleItemCheckoutIsEligible() {
        for (label in listOf("去结算", "结算(2)", "去结算（0）", "去结算(10)", "去结算(1)并支付", "确定")) {
            assertFalse(label, ShopRules.canTap(Tap.CHECKOUT, label, "", cart, query, true))
        }
        assertTrue(ShopRules.canTap(Tap.CHECKOUT, "去结算（ 1 ）", "", cart, query, true))
        assertFalse(ShopRules.canTap(Tap.CHECKOUT, "去结算(1)", "", detail, query, true))
        assertFalse(ShopRules.canTap(Tap.CHECKOUT, "去结算(1)", "", "$cart\n开通会员", query, true))
    }

    @Test fun selectedSkuAndMatchedTitleMustBelongToTheRequest() {
        assertTrue(ShopRules.matches("索尼国行 PS5 光驱版全新", query))
        assertFalse(ShopRules.matches("索尼国行 PS5 数字版全新", query))
        assertFalse(ShopRules.matches("索尼国行 PS5 光驱版全新", ""))
        assertTrue(ShopRules.selectedSpec("已选：国行、光驱版", query))
        assertFalse(ShopRules.selectedSpec("已选：--", query))
        assertFalse(ShopRules.selectedSpec("已选：国行 数字版", query))
        assertFalse(ShopRules.canTap(Tap.OPTION, "数字版", "sku_option", sku, query, true))
    }

    @Test fun giftsAndCouponChargesAreNotTreatedAsFree() {
        for (label in listOf("领取", "领券并加购", "领取礼包", "免费开通会员", "兑换优惠券")) {
            assertFalse(label, ShopRules.canTap(Tap.COUPON, label, "", detail, query, true))
        }
        for (cost in listOf("试用", "兑换", "开通会员", "消耗积分", "入会", "自动续费")) {
            assertFalse(cost, ShopRules.canTap(Tap.COUPON, "免费领券", "", "$cost\n$detail", query, true))
        }
    }

    @Test fun supportedPackagesAreFixedAndPhoneNumbersAreRemovedFromText() {
        assertEquals(setOf("com.taobao.taobao", "com.jingdong.app.mall", "com.xunmeng.pinduoduo"),
            ShopRules.packages.values.toSet())
        assertEquals("收件人 …", ShopRules.clean("收件人 13800000000"))
    }
}
