package cn.bijia.app.shop

import android.view.View
import android.view.accessibility.AccessibilityNodeInfo as Node
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class PassiveNoticeTest {
    private val owner by lazy { Robolectric.setupService(ShopService::class.java) }
    private val notice="先用后付，确认收货后再付款"
    private val detail=listOf("商品详情","蜜汁猪肉脯 100g","到手价¥12.90","已选：100g","发起拼单")

    @After fun detach()=ShopBridge.detach(owner)

    private fun textNode(value:String)=Node().apply {
        setSource(View(owner))
        className="android.widget.TextView"
        text=value
        isEnabled=true
        isVisibleToUser=true
    }

    private fun inspect(
        labels:List<String> = detail, noticeNode:Node=textNode(notice), extra:Node?=null,
        shop:String="拼多多", product:String?="猪肉脯"
    ):ShopWindow.Page? {
        val pkg=ShopRules.packages.getValue(shop)
        val root=textNode("").apply {
            packageName=pkg
            className="android.widget.FrameLayout"
        }
        for(child in labels.map(::textNode)+noticeNode+listOfNotNull(extra)) {
            child.packageName=pkg
            shadowOf(root).addChild(child)
        }
        return ShopWindow(owner,pkg,"",false,{ root }) { true }.inspect(product)
    }

    @Test fun staticExplanationIsOmittedOnlyOnTheMatchingOpenedProduct() {
        assertTrue(ShopRules.sensitive(notice))
        val page=requireNotNull(inspect())
        assertEquals("商品详情",page.stage)
        assertFalse(page.text.contains("确认收货"))
        assertTrue(page.text.contains("已选：100g"))
        val hidden=page.items.single { it.node.text?.toString()==notice }
        assertTrue(hidden.blocked)
        assertNull(hidden.target())
        assertNull(hidden.target(product=true))
        assertThrows(NeedsManual::class.java) { inspect(product=null) }
        // Until the requested title appears, the caller must receive no page.
        assertNull(inspect(product="牛肉干"))
        assertThrows(NeedsManual::class.java) { inspect(product="牛肉干",extra=textNode("订单编号")) }
        assertThrows(NeedsManual::class.java) { inspect(shop="京东") }
    }

    @Test fun interactiveOrAmbiguousNodesAreNeverPassivePaymentNotices() {
        fun accepted(node:Node,parent:Node=textNode(""))=
            passivePaymentNotice(node,Widget(parent,"",null),node.text.toString())
        assertTrue(accepted(textNode(notice)))
        assertFalse(passivePaymentNotice(textNode(notice),null,notice))
        assertFalse(passivePaymentNotice(textNode(notice+" 支付方式"),Widget(textNode(""),"",null),notice))
        assertFalse(accepted(textNode("确认收货")))
        assertFalse(accepted(textNode(notice),textNode("").apply { isClickable=true }))
        assertFalse(accepted(textNode(notice),textNode("").apply { isEditable=true }))
        for(node in listOf(
            textNode(notice).apply { className="android.widget.Button" },
            textNode(notice).apply { isClickable=true },
            textNode(notice).apply { isLongClickable=true },
            textNode(notice).apply { addAction(Node.AccessibilityAction.ACTION_CLICK) },
            textNode(notice).apply { addAction(Node.AccessibilityAction.ACTION_LONG_CLICK) },
            textNode(notice).apply { contentDescription="确认收货" },
            textNode(notice).apply { isEditable=true },
            textNode(notice).apply { isPassword=true },
            textNode(notice).apply { isVisibleToUser=false },
            textNode(notice).also { shadowOf(it).addChild(textNode("确认收货")) }
        )) assertFalse(accepted(node))
    }

    @Test fun receiptButtonPasswordAndVerificationAlwaysStopTheVisit() {
        assertThrows(NeedsManual::class.java) { inspect(extra=textNode("确认收货").apply { isClickable=true }) }
        assertThrows(NeedsManual::class.java) { inspect(noticeNode=textNode(notice).apply { isClickable=true }) }
        assertThrows(NeedsManual::class.java) { inspect(noticeNode=textNode(notice).apply { hintText="验证码" }) }
        assertThrows(NeedsManual::class.java) {
            inspect(extra=textNode("").apply { isEditable=true; isPassword=true })
        }
    }

    @Test fun anOrderMarkerCannotBeMaskedByTheNoticeInTheSameOrAnotherNode() {
        for(marker in listOf("确认收货","支付密码","订单详情","提交订单","订单编号","收货地址","支付方式","实付款","查看物流")) {
            assertThrows(marker,NeedsManual::class.java) { inspect(extra=textNode(marker)) }
            assertThrows(marker,NeedsManual::class.java) { inspect(noticeNode=textNode(notice+" "+marker)) }
        }
    }

    @Test fun aMatchingNameAndPriceAloneDoNotProveThisIsAProductDetail() {
        val row=listOf("蜜汁猪肉脯 100g","¥12.90")
        for(labels in listOf(row,row+"综合 筛选",detail+"综合 筛选",detail+"购物车 去结算")) {
            assertThrows(NeedsManual::class.java) { inspect(labels=labels) }
        }
    }
}
