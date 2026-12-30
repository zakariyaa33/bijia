package cn.bijia.app.ai

import cn.bijia.app.Plan
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class EvidenceTest {
    private val plan = Plan("橄榄油", "250ml×6", unit = "L")
    private val jd = "https://item.jd.com/1000234567.html"
    private fun row() = json(
        "market" to "京东", "matched" to true, "title" to "橄榄油", "spec" to "250ml×6",
        "shop" to "橄榄油商店", "price" to 150, "priceQuote" to "实付 ￥150.00",
        "singleTargetDue" to true, "url" to jd, "unit" to "L", "units" to 1.5,
        "quantityQuote" to "250ml × 6", "badge" to "京东自营"
    )
    private fun reply(vararg offers: JSONObject, sources: Set<String> = emptySet()) =
        Reply(json("offers" to JSONArray(offers.toList())).toString(), sources)

    @Test fun onlyCanonicalItemPagesAreAccepted() {
        assertEquals(jd, ProductLinks.product("https://item.m.jd.com/product/1000234567.html?track=x", "京东"))
        assertEquals("https://item.taobao.com/item.htm?id=123456",
            ProductLinks.product("https://h5.m.taobao.com/awp/core/detail.htm?abc=5&id=123456", "淘宝"))
        assertEquals("https://detail.tmall.com/item.htm?id=34567",
            ProductLinks.product("https://detail.tmall.com/item.htm?id=34567&skuId=45", "淘宝"))
        assertEquals("https://mobile.yangkeduo.com/goods.html?goods_id=123456",
            ProductLinks.product("https://mobile.yangkeduo.com/goods.html?goods_id=123456&share_uid=x", "拼多多"))
        assertNull(ProductLinks.product(jd, "淘宝"))
        assertNull(ProductLinks.product("https://search.jd.com/?id=123456", "京东"))
        assertNull(ProductLinks.product("https://item.taobao.com/item.htm?id=45678&id=123456", "淘宝"))
        assertNull(ProductLinks.product("https://item.jd.com/logout?jump=1000234567.html", "京东"))
    }

    @Test fun rejectsOffPlatformAndConfusedOrigins() {
        listOf(
            "https://item.jd.com.evil.test/1000234567.html",
            "https://fakejd.com/1000234567.html", "https://jd.com@evil.test/",
            "https://evil.test@item.jd.com/1000234567.html",
            "https://item.jd.com:444/1000234567.html", "file://jd.com/tmp", "javascript:alert(1)"
        ).forEach { assertNull(it, ProductLinks.platform(it)) }
        val shared = ProductLinks.find("淘宝【网页】 https://m.tb.cn/h.Test?tk=TEST1234 点击复制。").single()
        assertEquals("淘宝", ProductLinks.platform(shared))
    }

    @Test fun redirectTargetsRetainOnlySafeProductIdentifiers() {
        assertEquals("https://m.tb.cn/h.TEST1", PublicLink.target("https://m.tb.cn/h.TEST1?tk=XYZ", "淘宝"))
        assertEquals("https://mobile.yangkeduo.com/goods.html?ps=Ab012",
            PublicLink.target("https://mobile.yangkeduo.com/goods.html?ps=Ab012&track=XYZ", "拼多多"))
        assertEquals(jd, PublicLink.target(jd + "?redirect=https://example.org", "京东"))
        assertNull(PublicLink.target("https://m.tb.cn/h.TEST1", "京东"))
        assertNull(PublicLink.target("https://arbitrary.jd.com/path", "京东"))
        assertNull(PublicLink.target("https://m.tb.cn/h.../test", "淘宝"))
        assertTrue(PublicLink.title("<title>登录后打开APP查看商品</title>").isEmpty())
        assertEquals("橄榄油250ml×6", PublicLink.title("<TITLE>橄榄油250ml×6</TITLE>"))
    }

    @Test fun requiresCompletedWebCallAndMatchingItemIdentity() {
        val result = reply(row()).content
        val msg = json("type" to "message", "content" to JSONArray().put(json(
            "type" to "output_text", "text" to result,
            "annotations" to JSONArray().put(json("type" to "url_citation", "url" to jd))
        )))
        val parts = JSONArray().put(json("type" to "reasoning")).put(msg)
        val response = json("status" to "completed", "output" to parts)
        assertTrue(readReply(response).sources.isEmpty())
        val tool = json("type" to "web_search_call", "status" to "completed", "action" to json(
            "type" to "search", "sources" to JSONArray().put(json("type" to "url", "url" to "https://jd.com/"))
        ))
        parts.put(tool)
        val fetched = readReply(response)
        assertEquals(setOf(jd, "https://jd.com/"), fetched.sources)
        assertTrue(parseOffers(fetched.copy(sources = setOf("https://item.jd.com/99999.html")), plan, "京东", "网页检索").isEmpty())
        val offer = parseOffers(fetched, plan, "京东", "网页检索").single()
        assertEquals(jd, offer.url)
        assertFalse(offer.verified)
        assertEquals(100.0, offer.unitPrice!!, 0.001)
        assertEquals("L", offer.unit)
    }

    @Test fun checkoutRequiresUnambiguousNativeTotalAndSingleTarget() {
        val confirmed = "确认订单\n橄榄油\n250ml×6\n应付金额：￥ 150.00\n提交订单"
        fun from(r: Reply, stage: String = "确认订单", text: String = confirmed) =
            parseOffers(r, plan, "京东", stage, text, true)
        val single = reply(row())
        assertTrue(from(single).single().verified)
        assertTrue(from(single).single().url.isEmpty())
        assertFalse(from(single, stage = "购物车").single().verified)
        assertFalse(from(single, text = confirmed.replace("橄榄油","调和油")).single().verified)
        assertFalse(from(single, text = confirmed.replace("250ml","150ml")).single().verified)
        assertFalse(from(single, text = "橄榄油 250ml×6 原价150元，应付¥149").single().verified)
        assertFalse(from(single, text = "橄榄油 250ml×6 合计 150 件").single().verified)
        assertFalse(from(single, text = "橄榄油 250ml×6 预估实付 150").single().verified)
        assertFalse(from(single, text = "橄榄油 250ml×6 合计 150，应付 120").single().verified)
        assertFalse(from(reply(row().put("singleTargetDue", false))).single().verified)
        assertFalse(from(reply(row(), row())).any { it.verified })
        assertFalse(parseOffers(single, plan, "", "用户截图", confirmed, true).single().verified)
        assertTrue(confirmsAmount("实付：￥ 2,799.50", "2799.5".toBigDecimal()))
        assertFalse(confirmsAmount("实付 2499.99", "2499".toBigDecimal()))
    }

    @Test fun rejectsUnknownPriceOrSkuAndConstrainsTheTrustLabel() {
        fun extract(r: JSONObject) = parseOffers(reply(r), plan, "京东", "商品详情", "￥150")
        assertTrue(extract(row().put("market", "拼多多")).isEmpty())
        assertTrue(extract(row().put("matched", false)).isEmpty())
        assertTrue(extract(row().put("price", 0)).isEmpty())
        assertTrue(extract(row().put("priceQuote", "已省 1150 元")).isEmpty())
        assertTrue(extract(row().put("price", 149).put("priceQuote", "￥149")).isEmpty())
        assertFalse(extract(row()).single().trusted)
        assertFalse(extract(row().put("badge", "百亿补贴")).single().trusted)
        assertNull(extract(row().put("unit", "ml")).single().unitPrice)
        assertNull(extract(row().put("quantityQuote", "").put("units", -1)).single().unitPrice)
    }

    @Test fun unitCostUsesMeasuredQuantityWhenModelArithmeticIsWrong() {
        assertEquals(1.5, observedUnits("L", "250毫升 × 6瓶", 1500.0)!!, 1e-7)
        assertEquals(30.0, observedUnits("100g", "1.5千克×2袋", 2.0)!!, 1e-7)
        assertEquals(6.0, observedUnits("100抽", "100抽×6包", 600.0)!!, 1e-7)
        assertEquals(2.0, observedUnits("斤", "1000克", 1000.0)!!, 1e-7)
        assertNull(observedUnits("100ml", "6瓶×500g", 30.0))
        assertNull(observedUnits("L", "0ml", 30.0))
    }

    @Test fun rejectsIncompleteRefusedAndUnparseableResults() {
        assertThrows(IOException::class.java) { readReply(json("status" to "incomplete")) }
        val refusals = JSONArray().put(json("type" to "refusal", "refusal" to "拒绝"))
        val parts = JSONArray().put(json("type" to "message", "content" to refusals))
        assertThrows(IOException::class.java) { readReply(json("status" to "completed", "output" to parts)) }
        assertThrows(IOException::class.java) { Reply("{}", emptySet()).let { parseOffers(it, plan, "淘宝", "网页检索") } }
        assertThrows(IOException::class.java) { Reply("no data", emptySet()).data() }
    }
}
