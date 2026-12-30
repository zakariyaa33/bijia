package cn.bijia.app.ai

import cn.bijia.app.LoopbackResponses
import cn.bijia.app.Offer
import cn.bijia.app.Plan
import cn.bijia.app.device.Listing
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.util.concurrent.CopyOnWriteArrayList

// Match the UI tests' HTTPS fixture even when a previous Robolectric test installed Conscrypt.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@ConscryptMode(ConscryptMode.Mode.OFF)
class ListingReviewTest {
    private val offer = Offer("京东", "手机 A", "甲店", 2500.0, "黑色，128 GB")
    private val item = Listing("jd", "京东", offer.title, offer.shop,
        listOf("黑色", "128 GB", "256 GB", "256 GB", " ", "立即购买", "加入购物车"), listOf(offer))

    @Test fun guidanceUsesOnlyApprovedActionReferencesAndFilteredProductFieldsOverHttps() = runBlocking {
        val sent = CopyOnWriteArrayList<JSONObject>()
        val product = item.copy(shop = "配送至测试小区", offers = listOf(offer.copy(
            discount = "联系 138****2345", evidence = "private-frame-id", note = "售价 ¥2500",
            shop = "配送至测试小区", url = "https://example.org/private", risk = "private-risk"
        )))
        val turn = Guidance(listOf("淘宝"), listOf("京东"), listOf(product), emptySet())
        val plan = Plan("手机 A", "国行")
        val ref = turn.payload(JSONObject()).getJSONArray("可选操作").objects()
            .single { it.optString("规格") == "256 GB" }.getString("ref")
        val replies = listOf(json("action" to ref), json("action" to ref, "tap" to "支付"),
            json("groups" to JSONArray().put(json("refs" to JSONArray().put("q0")))))
        LoopbackResponses { body ->
            sent.add(body)
            replies.getOrNull(sent.lastIndex)?.toString() ?: "{}"
        }.use { fixture ->
            val ai = OpenAi(fixture.token, "test-model", fixture.endpoint)
            assertEquals(NextStep.Inspect(Recheck("jd", "256 GB")), turn.resolve(ai.direct(plan, turn)))
            assertTrue(runCatching { ai.direct(plan, turn) }.isFailure)
            assertTrue(ai.finalReview(plan, listOf(product)).contains("店铺未显示 ¥2500"))
        }
        assertEquals(3, sent.size)
        for (body in sent) {
            assertFalse(body.getBoolean("store"))
            assertFalse(body.has("tools"))
            val content = body.getJSONArray("input").getJSONObject(0).getJSONArray("content")
            assertEquals(1, content.length())
            val text = content.getJSONObject(0).getString("text")
            assertTrue(text.contains("售价 ¥2500"))
            for (secret in listOf("测试小区", "138****2345", "private", "加入购物车", "立即购买")) {
                assertFalse(text.contains(secret))
            }
        }
        val schema = sent.first().getJSONObject("text").getJSONObject("format").getJSONObject("schema")
        assertEquals("string", schema.getJSONObject("properties").getJSONObject("action").getString("type"))
        assertFalse(schema.getBoolean("additionalProperties"))
    }

    @Test fun guidanceOmitsAttemptedChecksAndLimitsEachItemAndTotal() {
        val options = listOf("A", "B", "C", "D", "E")
        val products = listOf("one", "two", "three").map { item.copy(id = it, options = options) }
        val checks = options.take(3).map { Recheck("one", it) }.toSet() + Recheck("two", "A")
        val next = Guidance(emptyList(), listOf("京东"), products, checks)
            .payload(JSONObject()).getJSONArray("可选操作").objects()
        assertFalse(next.any { it.optString("商品编号") == "one" })
        assertFalse(next.any { it.optString("商品编号") == "two" && it.optString("规格") == "A" })
        assertTrue(next.any { it.optString("商品编号") == "two" && it.optString("规格") == "B" })
        val limit = checks + setOf(Recheck("two", "B"), Recheck("three", "B"))
        assertTrue(Guidance(emptyList(), listOf("京东"), products, limit).readyToCompare)
    }

    @Test fun planningRecheckAndReviewUseOnlyStructuredTextOverLoopbackHttps() = runBlocking {
        val sent = CopyOnWriteArrayList<JSONObject>()
        val product = item.copy(offers = listOf(offer.copy(
            note = "价格依据「售价 ¥2500」", discount = "需会员", evidence = "private-screen-id"
        )))
        fun plan(question: String) = json("query" to "手机 A", "spec" to "分容量比较", "question" to question,
            "depth" to "标准", "intent" to "compare", "constraints" to "", "unit" to "台", "completeFromText" to true)
        val replies = listOf(plan("请确认容量"), plan(""),
            json("checks" to JSONArray().put(json("id" to "jd", "option" to "256 GB"))),
            json("groups" to JSONArray().put(json("refs" to JSONArray().put("q0")))))
        LoopbackResponses { body ->
            sent.add(body)
            replies.getOrNull(sent.lastIndex)?.toString() ?: "{}"
        }.use { fixture ->
            val ai = OpenAi(fixture.token, "test-model", fixture.endpoint)
            assertEquals("请确认容量", ai.plan("手机 A", null).question)
            val request = ai.plan("手机 A", null, compareVariants = true)
            assertTrue(request.question.isEmpty())
            assertEquals(listOf(Recheck("jd", "256 GB")), ai.recheck(request, listOf(product)))
            assertTrue(ai.finalReview(request, listOf(product)).contains("甲店 ¥2500"))
        }
        assertEquals(4, sent.size)
        assertTrue(sent[0].getString("instructions").contains("PS5 要先确认机型"))
        assertFalse(sent[1].getString("instructions").contains("PS5 要先确认机型"))
        assertTrue(sent[1].getString("instructions").contains("按实际选中型号和规格分别比价"))
        val inputs = sent.mapIndexed { index, body ->
            assertFalse(body.has("tools"))
            assertFalse(body.getBoolean("store"))
            assertFalse(body.toString().contains("private-screen-id"))
            val format = body.getJSONObject("text").getJSONObject("format")
            assertTrue(format.getBoolean("strict"))
            assertEquals("json_schema", format.getString("type"))
            val fields = format.getJSONObject("schema").getJSONObject("properties")
            assertTrue(fields.has(listOf("query", "query", "checks", "groups")[index]))
            val parts = body.getJSONArray("input").getJSONObject(0).getJSONArray("content")
            assertEquals(1, parts.length())
            assertEquals("input_text", parts.getJSONObject(0).getString("type"))
            JSONObject(parts.getJSONObject(0).getString("text"))
        }
        val row = inputs[2].getJSONArray("商品列表").getJSONObject(0)
        assertEquals(1, row.getJSONArray("options").length())
        assertEquals("256 GB", row.getJSONArray("options").getString(0))
        val seen = row.getJSONArray("已查报价").getJSONObject(0)
        assertEquals(2500.0, seen.getDouble("页面价格"), 0.0)
        assertEquals("需会员", seen.getString("优惠条件"))
        assertEquals("价格依据「售价 ¥2500」", seen.getString("价格原文"))
        assertEquals("q0", inputs[3].getJSONArray("报价").getJSONObject(0).getString("ref"))
    }

    @Test fun rechecksRequireExactUnseenOptionsOnTheSameListing() {
        val other = item.copy(id = "other", options = listOf("512 GB"))
        val choices = remainingOptions(listOf(item, other))
        assertEquals(listOf("256 GB"), choices.first().options)
        fun choice(id: String, value: String) = json("id" to id, "option" to value)
        val result = json("checks" to JSONArray(listOf(
            choice("jd", "黑色"), choice("jd", "128 GB"), choice("jd", "512 GB"),
            choice("jd ", "256 GB"), choice("jd", "256 GB "), choice("missing", "256 GB"),
            choice("jd", "256 GB"), choice("jd", "256 GB"), choice("other", "512 GB")
        )))
        assertEquals(listOf(Recheck("jd", "256 GB"), Recheck("other", "512 GB")), parseRechecks(choices, result))
        assertTrue(parseRechecks(choices, json("checks" to JSONArray())).isEmpty())
        assertTrue(remainingOptions(listOf(item, item)).isEmpty())
    }

    @Test fun theModelCannotExceedTheLocalRecheckLimits() {
        val choices = (1..3).map { item.copy(id = "item$it", options = listOf("A", "B", "C", "D")) }
        val checks = JSONArray()
        choices.forEach { row -> row.options.forEach { checks.put(json("id" to row.id, "option" to it)) } }
        val result = parseRechecks(choices, json("checks" to checks))
        assertEquals(6, result.size)
        assertEquals(3, result.count { it.id == "item1" })
        assertTrue(result.none { it.option == "D" })
    }

    @Test fun comparisonUsesLocalPricesAndSeparatesConflictingSpecsEvenInOneGroup() {
        val offers = listOf(offer, offer.copy(platform = "淘宝", shop = "乙店", price = 2200.0),
            offer.copy(spec = "黑色，256 GB", price = 3000.0))
        val groups = JSONArray()
            .put(json("refs" to JSONArray(listOf("q0", "q1", "q2", "q9")), "price" to 9999))
            .put(json("refs" to JSONArray(listOf("q0", "q1"))))
        val text = renderReview(offers, json("groups" to groups))
        assertTrue(text.contains("淘宝 乙店 ¥2200，京东 甲店 ¥2500"))
        assertTrue(text.contains("相差¥300"))
        assertTrue(text.contains("256 GB\n京东 甲店 ¥3000（仅一条记录）"))
        assertFalse(text.contains("9999"))
        assertEquals(text.indexOf("¥2200"), text.lastIndexOf("¥2200"))
        assertTrue(text.contains("尚未核实"))
        assertFalse(renderReview(offers, json("groups" to JSONArray())).contains("¥"))
    }
}
