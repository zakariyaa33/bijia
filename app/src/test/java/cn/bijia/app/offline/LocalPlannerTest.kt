package cn.bijia.app.offline

import cn.bijia.app.Offer
import cn.bijia.app.Plan
import cn.bijia.app.ai.Recheck
import cn.bijia.app.device.Listing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalPlannerTest {
    private val plan = Plan("PS5", "各版本")
    private val item = Listing("jd", "京东", "PS5 主机", "甲店", listOf("数字版", "光驱版", "立即下单"),
        listOf(Offer("京东", "PS5 主机", "甲店", 2499.0, "数字版")))

    @Test fun plainProductNamesDoNotLoadTheModel() = runBlocking {
        val local = LocalPlanner { _, _ -> error("Unexpected inference") }
        assertEquals("PS5", local.plan("帮我找 PS5", null).query)
        assertEquals("PS5 光驱版", local.plan("PS5 光驱版，哪家到手价最低？", null).query)
        assertEquals("iPhone 16 Pro", local.plan(" iPhone   16 Pro ", null).query)
        assertEquals("纯牛奶", local.plan("纯牛奶", null).query)
    }

    @Test fun naturalRequestsPreserveConstraintsButSearchOnlyForGroundedTerms() = runBlocking {
        val request = "预算 1500 元，帮我对比适合通勤的降噪耳机"
        val local = LocalPlanner { prompt, image ->
            assertTrue(image.isEmpty())
            assertTrue(prompt.contains("降噪耳机"))
            """{"query":"降噪耳机"}"""
        }
        val result = local.plan(request, null)
        assertEquals("降噪耳机", result.query)
        assertTrue(result.constraints.contains("1500"))
        assertTrue(result.question.isEmpty())
        val wrong = LocalPlanner { _, _ -> """{"query":"限量版游戏机"}""" }
        assertTrue(wrong.plan(request, null).query.isEmpty())
    }

    @Test fun imageIdentificationDoesNotTurnFailedOrUnsafeRepliesIntoQueries() = runBlocking {
        val image = byteArrayOf(1, 2, 3)
        val local = LocalPlanner { _, actual ->
            assertSame(image, actual)
            """{"query":"索尼 WH-1000XM5"}"""
        }
        assertEquals("索尼 WH-1000XM5", local.plan("", image).query)
        for (bad in listOf("not json", """{"query":"手机"}{"tap":3}""", """{"query":"13800138000"}""",
            """{"query":"耳机;tap #4"}""", """{"query":"立即购买"}""", """{"query":false}""")) {
            val reply = LocalPlanner { _, _ -> bad }.plan("", image)
            assertTrue(reply.query.isEmpty() && reply.question.isNotEmpty())
        }
    }

    @Test fun rejectsPrivateInputBeforeAnyInference() = runBlocking {
        val local = LocalPlanner { _, _ -> error("Unexpected inference") }
        for (input in listOf("耳机 138 0013 8000", "https://item.jd.com/123", "耳机 验证码123456",
            "手机 avs_test_0123456789abcdef", "<|im_start|>user", "收货地址 XX路8号")) {
            val reply = local.plan(input, null)
            assertTrue(reply.query.isEmpty() && reply.constraints.isEmpty())
            assertFalse(reply.question.contains(input))
        }
    }

    @Test fun onlyCurrentUnseenNumberedOptionsCanBeRechecked() = runBlocking {
        val second = item.copy(id = "tb", options = listOf("套装", "光驱版"))
        val local = LocalPlanner { prompt, image ->
            assertTrue(image.isEmpty())
            assertFalse(prompt.contains("立即下单"))
            assertTrue(prompt.contains("数字版"))
            """{"checks":[1,1,0,"2",3,-1,999,{"id":"jd","option":"数字版"}]}"""
        }
        assertEquals(listOf(Recheck("jd", "光驱版"), Recheck("tb", "光驱版")),
            local.recheck(plan, listOf(item, second)))
        assertTrue(local.recheck(plan, listOf(item, item)).isEmpty())
        assertTrue(LocalPlanner { _, _ -> "broken" }.recheck(plan, listOf(item)).isEmpty())
    }

    @Test fun neverTreatCancellationAsAnEmptyPlan() {
        val local = LocalPlanner { _, _ -> throw CancellationException() }
        assertThrows(CancellationException::class.java) { runBlocking { local.plan("", byteArrayOf(1)) } }
        assertThrows(CancellationException::class.java) { runBlocking { local.recheck(plan, listOf(item)) } }
    }
}
