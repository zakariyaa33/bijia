package cn.bijia.app.ai

import cn.bijia.app.LoopbackResponses
import cn.bijia.app.Offer
import cn.bijia.app.Plan
import cn.bijia.app.device.DEVICE_SOURCE
import cn.bijia.app.device.LISTING_SOURCE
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
    private val offer = Offer("京东", "手机 A", "甲店", 2500.0, "黑色，128 GB", source = DEVICE_SOURCE)
    private val item = Listing("jd", "京东", offer.title, offer.shop,
        listOf("黑色", "128 GB", "256 GB", "256 GB", " ", "立即购买", "加入购物车"), listOf(offer))

    @Test fun separateSamplesAreShownButCannotDisplaceTheChosenProduct() {
        val rows=listOf(offer,offer.copy(price=2900.0),offer.copy(price=15.0,evidence="proof"))
        val review=JSONObject("""{"groups":[{"refs":["q0","q1"],"different":false},
            {"refs":["q2"],"different":true}],"lowestRef":"q0"}""")
        val result=approvedReview(rows,review)
        assertEquals(offer,result.lowest)
        assertEquals("proof",result.offers.last().evidence)
        assertTrue(result.summary.contains("另列参考"))
        assertNull(approvedReview(rows,review.put("lowestRef","q2")).lowest)
    }

    @Test fun onlyACompleteCurrentActionCanProduceAReceipt() = runBlocking {
        val turn = Guidance(listOf("淘宝"), listOf("京东"), emptyList(), emptySet())
        val replies = listOf(
            """不要执行 {"action":"t1a0"}""", """{"action":"t1a0"} ok""",
            """{"action":"t1a0","action":"t1a0"}""", """{"action":"t0a0"}""",
            """{'action':'t1a0'}""", """{"action":0}""", """{"action":"t1a1"}""",
            """{ "action" : "t1a0" }"""
        )
        val receipts = mutableListOf<String>()
        val plan = Plan("猪肉脯", "不限品牌")
        val requests = CopyOnWriteArrayList<JSONObject>()
        LoopbackResponses { body ->
            requests.add(body)
            replies[requests.lastIndex]
        }.use { fixture ->
            val ai = OpenAi(fixture.token, "gpt-5.4-mini", fixture.endpoint) { receipts.add(it) }
            repeat(replies.size - 1) {
                assertTrue(runCatching { ai.direct(plan, turn) }.isFailure)
            }
            assertTrue(receipts.isEmpty())
            assertEquals("t1a0", ai.direct(plan, turn))
            assertFalse(receipts.single().contains("gpt-5.4-mini"))
            assertFalse(receipts.single().contains(fixture.token))
        }
        val schema = requests.last().getJSONObject("text").getJSONObject("format").getJSONObject("schema")
        val refs = schema.getJSONObject("properties").getJSONObject("action").getJSONArray("enum")
        assertEquals(1, refs.length())
        assertEquals("t1a0", refs.getString(0))
    }

    @Test fun replyReceiptUsesOnlyRecognizedServerMetadata() {
        val body = json("status" to "completed", "model" to "gpt-5.4-mini-2026-03-17",
            "id" to "resp_0011223344556677", "output" to JSONArray().put(json("type" to "message",
                "content" to JSONArray().put(json("type" to "output_text", "text" to "private")))))
        val label = readReply(body).receipt
        assertEquals("gpt-5.4-mini-2026-03-17 · 回执 …44556677", label)
        val invalid = readReply(body.put("model", "gpt-5-sk-private").put("id", "resp_sk-private")).receipt
        assertFalse(invalid.contains("private"))
    }

    @Test fun reviewRetainsOnlyApprovedLocalEvidenceAndNeverFallsBackOnFailure() = runBlocking {
        val accepted = offer.copy(evidence = "local-frame-1")
        val rejected = offer.copy(price = 5.0, evidence = "local-frame-2")
        val lead = offer.copy(source = LISTING_SOURCE, price = 12.9, note = "搜索页 ¥12.9")
        val items = listOf(item.copy(offers = listOf(lead, rejected, accepted)))
        val plan = Plan("手机 A", "国行")
        val receipts = mutableListOf<String>()
        val sent = CopyOnWriteArrayList<JSONObject>()
        LoopbackResponses { request ->
            sent.add(request)
            if (sent.size == 1) """{"groups":[{"refs":["q1"]}]}""" else """{"offers":[]}"""
        }.use { fixture ->
            val ai = OpenAi(fixture.token, "test", fixture.endpoint) { receipts.add(it) }
            val review = ai.review(plan, items)
            assertEquals(listOf(listOf(accepted)), review.groups)
            assertEquals(listOf(accepted), review.offers)
            assertFalse(review.summary.contains("¥5"))
            assertTrue(runCatching { ai.review(plan, items) }.isFailure)
            assertTrue(ai.review(plan, emptyList()).offers.isEmpty())
            val unconfirmed = ai.review(plan, listOf(item.copy(offers = listOf(lead, accepted.copy(spec = "")))))
            assertTrue(unconfirmed.offers.isEmpty())
            assertTrue(unconfirmed.summary.contains("未核实"))
            assertFalse(unconfirmed.summary.contains("12.9"))
            assertEquals(1, receipts.size)
        }
        assertEquals(2, sent.size)
        assertFalse(sent.toString().contains("local-frame"))
        assertFalse(sent.toString().contains("12.9"))
    }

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

    @Test fun liveListingCanOpenUnpricedOrIncompleteCardsWithoutTreatingLeadsAsQuotes() {
        val lead = Offer("京东", "猪肉脯500克", "甲店", 12.9, "500克", source = LISTING_SOURCE,
            note = "private-note", evidence = "private-screen", unitPrice = 2.58, unit = "100g")
        val cards = listOf(
            Listing("a", "京东", lead.title, lead.shop, emptyList(), listOf(lead)),
            Listing("b", "京东", "猪肉脯", "配送至测试地址", emptyList(), listOf(lead.copy(spec = ""))),
            Listing("c", "京东", "补充装猪肉脯", "", emptyList(), emptyList()),
            Listing("d", "京东", "大袋装猪肉脯", "", emptyList(), listOf(lead.copy(spec = "联系方式 138****2345")))
        )
        val turn = Guidance(emptyList(), emptyList(), cards, emptySet(), cards.map { it.id }.toSet(), live = true)
        val data = turn.payload(JSONObject())
        assertEquals("当前页面", data.getString("决策范围"))
        val rows = data.getJSONArray("商品列表").objects()
        assertTrue(rows.all { it.getJSONArray("已查报价").length() == 0 })
        val clues = rows.map { it.getJSONArray("列表线索").getJSONObject(0) }
        assertEquals(12.9, clues[0].getDouble("列表标价"), 0.0)
        assertEquals("500克", clues[0].getString("标题标注规格"))
        assertEquals("未知", clues[1].getString("标题标注规格"))
        assertEquals("未知", clues[2].getString("列表标价"))
        assertEquals("未知", clues[3].getString("标题标注规格"))
        for (secret in listOf("private", "测试地址", "138****", "已选规格", "参考元每100克", "2.58")) {
            assertFalse(data.toString().contains(secret))
        }
        val actions = data.getJSONArray("可选操作").objects()
        assertEquals(4, actions.count { it.getString("操作") == "详情" })
        val next = Guidance(emptyList(), emptyList(), listOf(item), emptySet(), live = true)
        assertTrue(runCatching { next.resolve(actions.first().getString("ref")) }.isFailure)
        assertEquals(NextStep.Compare, turn.resolve(actions.single {
            it.getString("操作") == "结束本页核对"
        }.getString("ref")))
        assertTrue(runCatching { Guidance(listOf("淘宝"), emptyList(), cards, emptySet(), live = true) }.isFailure)
        assertTrue(runCatching {
            Guidance(emptyList(), emptyList(), cards + item.copy(platform = "淘宝"), emptySet(), live = true)
        }.isFailure)
    }

    @Test fun switchingIsRequestedSeparatelyOnEachPlatformAndSelectionAloneIsNotAQuote() = runBlocking {
        val requests = CopyOnWriteArrayList<JSONObject>()
        val replies = CopyOnWriteArrayList<String>()
        replies.add("""{"query":"猪肉脯","spec":"重量不限","openDetails":true,"requireVariantSwitch":true}""")
        LoopbackResponses { body ->
            requests.add(body)
            replies[requests.lastIndex]
        }.use { fixture ->
            val ai = OpenAi(fixture.token, "test", fixture.endpoint)
            val plan = ai.plan("用户 查猪肉脯，三个平台都要切换规格并核价", null, true)
            assertTrue(plan.requireVariantSwitch)
            for (platform in listOf("淘宝", "京东", "拼多多")) {
                val options = listOf("100g", "0.1kg", "200g", "500g", "立即购买")
                val product = Listing("sku", platform, "猪肉脯", "", options, emptyList())
                val turn = Guidance(emptyList(), listOf(platform), listOf(product), emptySet(),
                    live = true, requireVariantSwitch = plan.requireVariantSwitch, selectedSpec = "100克")
                val actions = turn.payload(JSONObject()).getJSONArray("可选操作").objects()
                assertEquals(listOf("200g", "500g"), actions.mapNotNull { it.opt("规格") as? String })
                val target = actions.single { it.optString("规格") == "500g" }
                replies.add(json("action" to target.getString("ref")).toString())
                assertEquals(NextStep.Inspect(Recheck("sku", "500g")), turn.resolve(ai.direct(plan, turn)))
                val body = requests.last()
                val data = JSONObject(body.getJSONArray("input").getJSONObject(0)
                    .getJSONArray("content").getJSONObject(0).getString("text"))
                assertTrue(data.getBoolean("每个平台需切换规格核价"))
                assertTrue(data.getBoolean("本平台仍需切换核价"))
                val row = data.getJSONArray("商品列表").getJSONObject(0)
                assertEquals(platform, row.getString("平台"))
                assertEquals("100克", row.getString("当前选中项"))
                assertEquals(0, row.getJSONArray("已查报价").length())

                val checked = offer.copy(platform = platform, title = "猪肉脯", spec = "500g", price = 29.0)
                val finished = Guidance(emptyList(), listOf(platform), listOf(product.copy(offers = listOf(checked))),
                    setOf(Recheck("sku", "500g")), live = true, requireVariantSwitch = false, selectedSpec = "500g")
                val page = finished.payload(JSONObject())
                assertFalse(page.getBoolean("本平台仍需切换核价"))
                val stop = page.getJSONArray("可选操作").objects().single { it.getString("操作") == "结束本页核对" }
                assertEquals(NextStep.Compare, finished.resolve(stop.getString("ref")))
                assertTrue(runCatching { finished.resolve(target.getString("ref")) }.isFailure)
            }
        }
        assertEquals(4, requests.size)
    }

    @Test fun liveVariantInstructionsSeparateTheTargetFromDefaultWeightAndPriorAttempts() = runBlocking {
        val target = "原味 500g"
        val selected = offer.copy(title = "猪肉脯", spec = "原味 100 克", price = 12.9)
        val options = listOf("原味100g", "原味 250克", target, "原味0.5kg", "蜜汁500g", "原味250g×2")
        val product = item.copy(title = selected.title, options = options, offers = listOf(selected))
        val tried = setOf(Recheck(item.id, "原味0.25kg"))
        val turn = Guidance(emptyList(), listOf("京东"), listOf(product), tried, live = true)
        val input = turn.payload(JSONObject())
        assertEquals("规格选择", input.getString("页面类型"))
        val row = input.getJSONArray("商品列表").getJSONObject(0)
        assertEquals("原味0.25kg", row.getJSONArray("已尝试规格").getString(0))
        assertEquals(100, row.getJSONArray("已查报价").getJSONObject(0).getInt("已选净重克"))
        val actions = input.getJSONArray("可选操作").objects().filter { it.getString("操作") == "补查" }
        assertEquals(listOf(target, "蜜汁500g", "原味250g×2"), actions.map { it.getString("规格") })
        assertTrue(actions.all { it.getInt("选项净重克") == 500 })
        val requests = CopyOnWriteArrayList<JSONObject>()
        LoopbackResponses { body ->
            requests.add(body)
            json("action" to actions.single { it.getString("规格") == target }.getString("ref")).toString()
        }.use { fixture ->
            val ai = OpenAi(fixture.token, "test", fixture.endpoint)
            val plan = Plan("猪肉脯", target, unit = "100g")
            assertEquals(NextStep.Inspect(Recheck(item.id, target)), turn.resolve(ai.direct(plan, turn)))
        }
        val sent = requests.single()
        val instructions = sent.getString("instructions")
        assertTrue(instructions.contains("必须先“补查”该规格"))
        assertTrue(instructions.contains("必须先补查另一种重量"))
        assertFalse(instructions.contains("翻页"))
        val data = JSONObject(sent.getJSONArray("input").getJSONObject(0)
            .getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals(target, data.getString("规格"))
        assertEquals("100g", data.getString("比较单位"))
    }

    @Test fun aTitleClaimCannotSuppressAnUnverifiedVariantOrBecomeTheLowestOffer() {
        val lead = Offer("京东", "猪肉脯500g", "甲店", 12.9, "500g", source = LISTING_SOURCE)
        val selected = lead.copy(source = DEVICE_SOURCE, spec = "100g", price = 18.0)
        val detail = Listing("d", "京东", lead.title, lead.shop, listOf("500g", "100g", "加入购物车"),
            listOf(lead, selected))
        val turn = Guidance(emptyList(), emptyList(), listOf(detail), emptySet(), live = true)
        val actions = turn.payload(JSONObject()).getJSONArray("可选操作").objects()
        assertEquals(2, actions.size)
        assertEquals(NextStep.Inspect(Recheck("d", "500g")), turn.resolve(actions.single {
            it.getString("操作") == "补查"
        }.getString("ref")))
        val result = approvedReview(detail.offers, JSONObject(
            """{"groups":[{"refs":["q0","q1"]}],"lowestRef":"q0","lowestPer100gRef":"q0"}"""
        ))
        assertEquals(listOf(selected.copy(unit = "100g", unitPrice = 18.0)), result.offers)
        assertNull(result.lowest)
        assertNull(result.lowestPer100g)
        assertFalse(result.summary.contains("12.9"))
        assertTrue(result.summary.contains("100g"))
    }

    @Test fun detailsRequireUniqueObservedCardsAndExpireAfterThreeAttempts() {
        val card = item.copy(offers = listOf(offer.copy(source = LISTING_SOURCE)), options = emptyList())
        val items = (1..5).map { card.copy(id = "c$it") } + listOf(
            card.copy(id = "c5"), card.copy(id = "unavailable"),
            item.copy(id = "detail", options = emptyList()),
            card.copy(id = "private", title = "配送至测试地址")
        )
        val allowed = items.map { it.id }.toSet() - "unavailable"
        fun turn(tried: Set<String>) = Guidance(emptyList(), listOf("京东"), items, emptySet(), allowed, tried)
        fun actions(turn: Guidance) = turn.payload(JSONObject()).getJSONArray("可选操作").objects()
        val initial = turn(emptySet())
        val choices = actions(initial).filter { it.getString("操作") == "详情" }
        assertEquals(listOf("c1", "c2", "c3", "c4"), choices.map { it.getString("商品编号") })
        val first = choices.first().getString("ref")
        assertEquals(NextStep.Details("c1"), initial.resolve(first))
        val afterOne = turn(setOf("c1"))
        assertTrue(runCatching { afterOne.resolve(first) }.isFailure)
        assertFalse(actions(afterOne).any { it.optString("商品编号") == "c1" })
        val afterThree = turn(setOf("c1", "c2", "c3"))
        assertEquals("比较", actions(afterThree).single().getString("操作"))
        assertTrue(Guidance(emptyList(), listOf("京东"), items, emptySet()).readyToCompare)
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

    @Test fun weightUsesOnlyTheUnambiguousSelectedLabelAndAnExplicitMultiplier() {
        val product = Offer("京东", "猪肉脯500克", "甲店", 24.0, source = DEVICE_SOURCE)
        for ((spec, price) in listOf("原味 500g" to 4.8, "香辣 100克" to 24.0,
            "净含量：0.4kg" to 6.0, "蜜汁 120g×2袋" to 10.0, "2盒*150克" to 8.0, "1斤装" to 4.8)) {
            val result = product.copy(spec = spec).withSelectedWeight()
            assertEquals(spec, "100g", result.unit)
            assertEquals(spec, price, result.unitPrice!!, 1e-6)
        }
        for (spec in listOf("原味", "500g / 100g", "100~500g", "250-500克", "约500g", "500g起",
            "500g赠小包", "原味 500g 2袋", "100g双包装", "500g×袋", "每袋100g", "150g×2×2",
            "100克×2送1", "200g任选", "0克", "500ml", "500g+50克", "500mg")) {
            assertNull(spec, product.copy(spec = spec).withSelectedWeight().unitPrice)
        }
        assertNull(product.copy(spec = "500g", source = LISTING_SOURCE).withSelectedWeight().unitPrice)
    }

    @Test fun selectedSkuAndPerWeightChoicesMustBeIndependentlyApprovedAndSupported() {
        val small = Offer("京东", "猪肉脯500 g", "甲店", 5.0, "50g", source = DEVICE_SOURCE,
            unitPrice = 10.0, unit = "100g", note = "详情页 ¥5")
        val large = Offer("淘宝", "猪肉脯200克", "乙店", 12.0, "200克", source = DEVICE_SOURCE,
            unitPrice = 6.0, unit = "100克", note = "详情页 ¥12")
        val rejected = large.copy(platform = "拼多多", price = 1.0, unitPrice = 0.5)
        val rows = listOf(small, large, rejected)
        val detail = small.observation()
        assertEquals("50g", detail.getString("已选规格"))
        assertEquals(10.0, detail.getDouble("参考元每100克"), 0.0)
        val answer = json("groups" to JSONArray().put(json("refs" to JSONArray(listOf("q0", "q1")))),
            "lowestRef" to "q0", "lowestPer100gRef" to "q1")
        val result = approvedReview(rows, answer)
        assertEquals(2, result.groups.size)
        assertEquals(small, result.lowest)
        assertEquals(large, result.lowestPer100g)
        assertTrue(result.summary.contains("已选规格最低价 ¥5"))
        assertTrue(result.summary.contains("每100克最低 ¥6"))
        assertTrue(result.summary.contains("仅比较本轮已核实选中规格"))
        assertNull(approvedReview(listOf(small, large.copy(unitPrice = 1.0)), answer).lowestPer100g)
        assertNull(approvedReview(listOf(small, large.copy(unit = "kg")), answer).lowestPer100g)
        assertNull(approvedReview(listOf(small), answer).lowest)
        for (bad in listOf("q2", "q9", "", "q1 ")) {
            val invalid = approvedReview(rows, answer.put("lowestRef", bad).put("lowestPer100gRef", bad))
            assertNull(invalid.lowest)
            assertNull(invalid.lowestPer100g)
        }
        val reversed = approvedReview(rows, answer.put("lowestRef", "q1").put("lowestPer100gRef", "q0"))
        assertNull(reversed.lowest)
        assertNull(reversed.lowestPer100g)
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

    @Test fun legacyOptionNumbersStayStableAndNonWeightActionsRemainJsonObjects() {
        val legacy = item.copy(offers = listOf(offer.copy(source = "")))
        assertEquals(listOf("256 GB"), remainingOptions(listOf(legacy)).single().options)
        val unconfirmed = item.copy(offers = listOf(offer.copy(source = LISTING_SOURCE)))
        assertEquals(listOf("黑色", "128 GB", "256 GB"), remainingOptions(listOf(unconfirmed)).single().options)
        for (live in listOf(false, true)) {
            val turn = Guidance(emptyList(), listOf("京东"), listOf(item), emptySet(), live = live)
            val rows = turn.payload(JSONObject()).getJSONArray("可选操作")
            assertEquals(2, rows.length())
            val check = rows.getJSONObject(0)
            assertEquals("补查", check.getString("操作"))
            assertEquals("256 GB", check.getString("规格"))
            assertFalse(check.has("选项净重克"))
            assertEquals(NextStep.Inspect(Recheck("jd", "256 GB")), turn.resolve(check.getString("ref")))
        }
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
