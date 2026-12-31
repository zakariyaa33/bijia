package cn.bijia.app.device

import cn.bijia.app.*
import cn.bijia.app.ai.Recheck
import cn.bijia.app.ai.OpenAi
import cn.bijia.app.ai.objects
import java.io.IOException
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeviceRunTest {
    private val plan=Plan("手机 A","国行，各容量分别比较")
    private val nodes="""{"title":1,"shop":2,"selected":3,"price":4,"options":[5,6,7,8],"match":true}"""
    private fun mockInfer(read:(ByteArray)->String={ nodes }):suspend (String,ByteArray)->String = { prompt,image ->
        if(prompt.startsWith("选择搜索入口")) {
            assertTrue(image.isEmpty())
            """{"n":1}"""
        } else read(image)
    }
    private fun frame(vararg labels:String, input:Boolean=false, pkg:String="com.jingdong.app.mall") =
        VScreenFrame(pkg,1080,2000,labels.mapIndexed { i,s ->
            VScreenElement(i+1,s,240,100+i*130,true,input && i==0,input && i==0)
        },byteArrayOf(1,2,3))
    private fun detail(spec:String="256GB",amount:String="到手价 ¥3299",shop:String="品牌旗舰店")=
        frame("手机 A 国行","$shop","已选：$spec",amount,"256GB","512GB","立即购买","加入购物车","商品详情")
    private open inner class Shop : Screen {
        val calls=mutableListOf<String>()
        var now=frame("搜索","首页")
        private fun update(next:VScreenFrame):VScreenFrame {
            now=next.copy(app=now.app)
            return now
        }
        override suspend fun launch(pkg:String):VScreenFrame {
            calls+="launch"
            now=now.copy(app=pkg)
            return now
        }
        override suspend fun look()=now
        override suspend fun tap(n:Int):VScreenFrame {
            calls+="tap $n"
            return update(when(n) {
                1 -> frame("搜索商品",input=true)
                3 -> detail()
                6 -> detail("512GB","券后价 ¥3,999.50")
                else -> error("unexpected tap $n")
            })
        }
        override suspend fun type(text:String):VScreenFrame {
            calls+="type $text"
            return update(frame(text,input=true))
        }
        override suspend fun enter():VScreenFrame {
            calls+="enter"
            return update(frame("综合","筛选","手机 A 国行","¥3299"))
        }
        override suspend fun swipe(up:Boolean):VScreenFrame=error("unexpected swipe")
        override suspend fun back():VScreenFrame=error("unexpected back")
        override suspend fun release() { calls+="release" }
    }

    @Test fun threeHomePagesSearchThenPlannerTargetsOnlyOneVariant() = runBlocking {
        val sessions=mutableListOf<Shop>()
        val records=mutableListOf<Offer>()
        val logs=mutableListOf<String>()
        var decisions=0
        val run=DeviceRun({ Shop().also { sessions.add(it) } },mockInfer(),{ _,listings ->
            decisions++
            if(decisions==1) {
                assertEquals(platforms.keys.toList(),listings.map { it.platform })
                assertTrue(listings.all { it.options==listOf("512GB") && it.offers.single().price==3299.0 })
                listOf(Recheck("京东-1","512GB"),Recheck("京东-1","512GB"),
                    Recheck("不存在","512GB"),Recheck("淘宝-1","立即购买"))
            } else emptyList()
        },{}, { logs.add(it) },{ o,_ -> records.add(o);o },{})
        val result=run.collect(plan,platforms.keys.toList(),"标准")
        assertEquals(logs.toString(),3,result.size)
        assertEquals(4,sessions.size)
        assertEquals(4,records.size)
        assertTrue(records.all { !it.verified && it.source==DEVICE_SOURCE })
        assertEquals(listOf("256GB","512GB"),result.single { it.platform=="京东" }.offers.map { it.spec })
        assertEquals(3999.5,records.last().price,0.0)
        assertTrue(sessions.all { it.calls.last()=="release" && "type 手机 A" in it.calls })
        assertEquals(1,sessions.sumOf { it.calls.count { call -> call=="tap 6" } })
        assertEquals(2,decisions)
    }

    @Test fun guidedSearchWaitsForFreshInstructionsAndReturnsTheReviewedResults()=runBlocking {
        val sessions=mutableListOf<Shop>()
        val records=mutableListOf<Offer>()
        val progress=mutableListOf<String>()
        val run=DeviceRun({ Shop().also { sessions+=it } },mockInfer(),
            { _,_ -> error("unexpected local planning") },{},{},{ o,_ ->
                records+=o
                o.copy(evidence="private-frame-id")
            },{})
        var calls=0
        val summary=run.guided(plan,platforms.keys.toList(),"标准",{ request,turn ->
            assertEquals(plan,request)
            assertTrue(sessions.all { it.calls.last()=="release" })
            val input=turn.payload(JSONObject())
            val choices=input.getJSONArray("可选操作").objects()
            val seen=input.getJSONArray("商品列表").objects()
            assertFalse(input.toString().contains("private-frame-id"))
            assertFalse(input.toString().contains("立即购买"))
            assertEquals(calls,seen.sumOf { it.getJSONArray("已查报价").length() })
            val action=when(calls++) {
                0 -> choices.single { it.optString("平台")=="京东" }
                1 -> {
                    assertEquals("京东",seen.single().getString("平台"))
                    assertEquals(3299.0,seen.single().getJSONArray("已查报价").getJSONObject(0).getDouble("页面价格"),0.0)
                    choices.single { it.optString("规格")=="512GB" }
                }
                2 -> {
                    assertFalse(choices.any { it.getString("操作")=="比较" || it.getString("操作")=="补查" })
                    choices.single { it.optString("平台")=="拼多多" }
                }
                3 -> choices.single { it.optString("平台")=="淘宝" }
                else -> choices.single { it.getString("操作")=="比较" }
            }
            action.getString("ref")
        },{ _,products ->
            assertEquals(listOf("京东","拼多多","淘宝"),products.map { it.platform })
            assertEquals(listOf(3299.0,3999.5),products.first().offers.map { it.price })
            assertEquals(4,records.size)
            "已按实际记录分组"
        },{ progress+=it })
        assertEquals(5,calls)
        assertEquals(listOf("京东","京东","拼多多","淘宝",""),progress)
        assertEquals("已按实际记录分组",summary)
    }

    @Test fun guidedListCanStopOrOpenOneDetailThenInspectItsRealOption()=runBlocking {
        for(openDetails in listOf(false,true)) {
            val sessions=mutableListOf<Shop>()
            val stages=if(openDetails) listOf("搜索","详情","补查","比较") else listOf("搜索","比较")
            val records=mutableListOf<Offer>()
            val logs=mutableListOf<String>()
            val run=DeviceRun({
                object:Shop() {
                    override suspend fun enter():VScreenFrame {
                        val page=super.enter()
                        now=page.copy(elements=page.elements.map {
                            if(it.n>=3) it.copy(card=1,source="accessibility") else it
                        })
                        return now
                    }
                    override suspend fun swipe(up:Boolean)=now
                }.also { sessions+=it }
            },mockInfer { image ->
                if(image.isEmpty()) """{"1":{"price":"3299","spec":"国行"}}""" else nodes
            },{ _,_ -> error("no fallback") },{},{ logs+=it },{ o,jpeg ->
                assertArrayEquals(byteArrayOf(1,2,3),jpeg)
                o.copy(evidence="frame-${records.size}").also { records+=it }
            },{})
            var round=0
            val result=run.guided(plan,listOf("京东"),"快速",{ _,turn ->
                val choices=turn.payload(JSONObject()).getJSONArray("可选操作").objects()
                val requested=stages[round++]
                val action=choices.singleOrNull { it.getString("操作")==requested }
                    ?: error("options=$choices, logs=$logs")
                when(action.getString("操作")) {
                    "详情" -> assertEquals("京东-1",action.getString("商品编号"))
                    "补查" -> {
                        assertEquals("京东-1-detail",action.getString("商品编号"))
                        assertEquals("512GB",action.getString("规格"))
                    }
                }
                action.getString("ref")
            },{ _,listings -> listings.flatMap { it.offers } })
            assertEquals(stages.size,round)
            assertEquals(stages.size-1,sessions.size)
            assertEquals(records,result)
            assertEquals(LISTING_SOURCE,result.first().source)
            assertTrue(sessions.all { it.calls.last()=="release" })
            if(openDetails) {
                assertEquals(listOf("国行","256GB","512GB"),result.map { it.spec })
                assertEquals(listOf("frame-0","frame-1","frame-2"),result.map { it.evidence })
            } else assertEquals(1,result.size)
        }
    }

    @Test fun evenTheLastCompareRequiresAnExplicitCloudDecision()=runBlocking {
        val session=object:Shop() {
            override suspend fun launch(pkg:String):VScreenFrame=throw IOException("测试未采集到报价")
        }
        val run=DeviceRun({ session },{ _,_ -> error("no screen") },{ _,_ -> error("no fallback") },
            {},{},{ offer,_ -> offer },{})
        val decisions=mutableListOf<String>()
        val answer=run.guided(plan,listOf("京东"),"快速",{ _,turn ->
            val only=turn.payload(JSONObject()).getJSONArray("可选操作").objects().single()
            decisions+=only.getString("操作")
            only.getString("ref")
        },{ _,items ->
            assertTrue(items.isEmpty())
            assertEquals(listOf("搜索","比较"),decisions)
            "没有有效报价"
        })
        assertEquals("没有有效报价",answer)
        assertEquals(listOf("release"),session.calls)
    }

    @Test fun realResponsesClientDrivesTheWholeLoopWithoutUploadingShopScreens()=runBlocking {
        val sent=java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        LoopbackResponses { request ->
            sent+=request
            when(sent.size) {
                1 -> """{"query":"手机 A","spec":"国行","intent":"compare","depth":"快速","question":"","openDetails":true}"""
                2 -> """{"action":"t0a1"}"""
                3 -> """{"action":"t1a0"}"""
                4 -> """{"action":"t2a0"}"""
                5 -> """{"action":"t3a3"}"""
                else -> """{"groups":[{"refs":["q1","q0","q2"]}]}"""
            }
        }.use { server ->
            val receipts=mutableListOf<String>()
            val caller=Thread.currentThread()
            val ai=OpenAi(server.token,defaultModel,server.endpoint) {
                assertSame(caller,Thread.currentThread())
                receipts+=it
            }
            val task=ai.plan("用户 手机 A 国行",null,true)
            assertTrue(task.openDetails)
            val actions=mutableListOf<String>()
            val run=DeviceRun({ Shop() },mockInfer { image ->
                assertArrayEquals(byteArrayOf(1,2,3),image)
                nodes
            },ai::recheck,{},{},{ offer,_ ->
                actions+=offer.platform
                offer.copy(evidence="never-upload-this")
            },{})
            val result=run.guided(task,platforms.keys.toList(),task.depth,ai::direct,ai::finalReview)
            assertEquals(listOf("京东","淘宝","拼多多"),actions)
            assertTrue(result.contains("页面同价") && result.contains("¥3299"))
            assertEquals(6,sent.size)
            assertEquals(6,receipts.size)
            assertTrue(receipts.first().contains("需求规划"))
            assertEquals(4,receipts.count { it.contains("有效指令") })
            assertTrue(receipts.last().contains("终审"))
            sent.forEach { body ->
                assertFalse(body.has("tools"))
                assertFalse(body.getBoolean("store"))
                assertFalse(body.toString().contains("never-upload-this"))
                val parts=body.getJSONArray("input").getJSONObject(0).getJSONArray("content")
                assertEquals(1,parts.length())
                assertEquals("input_text",parts.getJSONObject(0).getString("type"))
            }
            val afterFirst=sent[2].getJSONArray("input").getJSONObject(0)
                .getJSONArray("content").getJSONObject(0).getString("text")
            assertTrue(afterFirst.contains("京东") && afterFirst.contains("3299"))
        }
    }

    @Test fun guidedRejectsReplayAndStopsAfterCloudFailureKeepingLocalRecords()=runBlocking {
        for(bad in listOf("stale","tap #7","购买",null)) {
            val sessions=mutableListOf<Shop>()
            val records=mutableListOf<Offer>()
            val run=DeviceRun({ Shop().also { sessions+=it } },mockInfer(),
                { _,_ -> error("no fallback") },{},{},{ o,_ -> records+=o;o },{})
            var last:String?=null
            val failure=runCatching {
                run.guided(plan,listOf("京东"),"快速",{ _,turn ->
                    val choices=turn.payload(JSONObject()).getJSONArray("可选操作").objects()
                    if(last==null) {
                        assertEquals("京东",choices.single().getString("平台"))
                        choices.single().getString("ref").also { last=it }
                    } else when(bad) {
                        null -> throw IOException("GPT 连接中断")
                        "stale" -> last!!
                        else -> bad
                    }
                },{ _,_ -> error("unexpected final review") })
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals("release",sessions.single().calls.last())
            assertEquals("京东",records.single().platform)
        }
    }

    @Test fun cancelledCloudDecisionCannotLaunchAShop()=runBlocking {
        var sessions=0
        val started=CompletableDeferred<Unit>()
        val run=DeviceRun({ sessions++;Shop() },mockInfer(),
            { _,_ -> error("no local planning") },{},{},{ o,_ -> o },{})
        val task=launch {
            run.guided(plan,listOf("淘宝"),"快速",{ _,_ -> started.complete(Unit); awaitCancellation() },
                { _,_ -> error("no review") })
        }
        withTimeout(2500) { started.await() }
        task.cancelAndJoin()
        assertEquals(0,sessions)
    }

    @Test fun ambiguousHomeUsesLocalVisionAndChecksThatTheNodeIsStillLive() = runBlocking {
        val shop=Shop().apply { now=frame("推荐关键词","消息") }
        var reads=0
        val v=ShopVisit("京东",plan,shop,{ _,_ ->
            reads++
            if(reads==1) """{"text":"推荐关键词","n":1}""" else nodes
        },{},{},{})
        var count=0
        v.collect("快速") { _,_ -> count++ }
        assertEquals(1,count)
        assertEquals(2,reads)
        val changed=Shop().apply { now=frame("推荐关键词","消息") }
        val stale=ShopVisit("京东",plan,changed,{ _,_ ->
            changed.now=frame("立即下单","消息"); """{"text":"推荐关键词","n":1}"""
        },{},{},{})
        assertTrue(runCatching { stale.collect("快速"){_,_ -> } }.isFailure)
        assertEquals(listOf("launch"),changed.calls)
    }

    @Test fun visitReportsEachStageAndDoesNotLogRawPageLabels()=runBlocking {
        val messages=mutableListOf<String>()
        val shop=Shop().apply { now=frame("推荐关键词","消息") }
        val visit=ShopVisit("京东",plan,shop,{ _,_ ->
            if(messages.last()=="本机识别首页搜索入口") """{"text":"推荐关键词","n":1}""" else nodes
        },{},{ messages+=it },{})
        visit.collect("快速") { _,_ -> }
        assertEquals(listOf("打开商城并读取首页","等待首页搜索入口","定位首页搜索入口",
            "获取首页搜索入口截图","本机识别首页搜索入口","MiniCPM 已选择搜索入口 #1","复核首页搜索入口","点击首页搜索入口",
            "等待商品搜索框","输入搜索词","等待搜索词写入并核对","提交搜索词","等待商品列表加载",
            "筛选商品列表第 1 页","复核商品标题","点击商品标题","等待商品详情和价格加载",
            "获取商品详情及报价截图","本机识别商品详情及报价"),messages)
    }

    @Test fun stalledLaunchRefreshTapWaitAndCaptureReportTheStageWithoutRetrying()=runBlocking {
        for(stage in listOf("打开商城并读取首页","复核首页搜索入口","点击首页搜索入口",
            "等待首页搜索入口","获取商品详情及报价截图")) {
            var blockers=0
            suspend fun stall():Nothing {
                blockers++
                awaitCancellation()
            }
            val shop=object:Shop() {
                override suspend fun launch(pkg:String)=when(stage) {
                    "打开商城并读取首页" -> stall()
                    "等待首页搜索入口" -> frame("加载中")
                    else -> super.launch(pkg)
                }
                override suspend fun look()=if(stage=="复核首页搜索入口") stall() else super.look()
                override suspend fun tap(n:Int)=if(stage=="点击首页搜索入口") stall() else super.tap(n)
                override suspend fun capture(frame:VScreenFrame):VScreenFrame=stall()
            }
            val log=mutableListOf<String>()
            val visit=ShopVisit("京东",plan,shop,mockInfer { error("unexpected inference") },{},
                { log+=it },{ stall() },VisitTimeouts(100,100,100,100,100))
            val failure=withTimeout(2_000) {
                runCatching { visit.collect("快速") { _,_ -> error("unexpected offer") } }.exceptionOrNull()
            }
            assertTrue(failure is IOException)
            assertTrue(failure?.message.orEmpty().contains("${stage}超时"))
            assertEquals(stage,log.last())
            assertEquals(1,blockers)
        }
    }

    @Test fun callerCancellationIsNeverReportedAsAVisitTimeout()=runBlocking {
        val started=CompletableDeferred<Unit>()
        val shop=object:Shop() {
            override suspend fun launch(pkg:String):VScreenFrame {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val visit=ShopVisit("京东",plan,shop,{ _,_ -> error("unexpected inference") },{},{},{})
        val task=launch { visit.collect("快速") { _,_ -> error("unexpected offer") } }
        withTimeout(2_000) {
            started.await()
            task.cancelAndJoin()
        }
        assertTrue(task.isCancelled)
    }

    @Test fun conflictingOrIncompleteVisionChoicesCannotTriggerATap()=runBlocking {
        for(reply in listOf("""{"text":"热门推荐","n":1}""","""{"n":1}""",
            """{"text":"推荐关键词","n":1.5}""","""{"text":"消息","n":3}""")) {
            val shop=Shop().apply { now=frame("推荐关键词","热门推荐","消息") }
            val visit=ShopVisit("京东",plan,shop,{ _,_ -> reply },{},{},{})
            val failure=runCatching { visit.collect("快速"){_,_ -> } }.exceptionOrNull()
            assertEquals("未定位到首页搜索入口",failure?.message)
            assertEquals(listOf("launch"),shop.calls)
        }
    }

    @Test fun cancelDuringInferenceReleasesWithoutStartingAnotherMarket()=runBlocking {
        val shop=Shop()
        val started=CompletableDeferred<Unit>()
        var sessions=0
        val run=DeviceRun({ sessions++;shop },{_,_ -> started.complete(Unit);awaitCancellation() },
            {_,_ -> error("no decisions") },{},{},{_,_ -> error("no records") },{})
        val task=launch { run.collect(plan,platforms.keys.toList(),"标准") }
        withTimeout(2500) { started.await() }
        task.cancelAndJoin()
        assertEquals("release",shop.calls.last())
        assertEquals(1,sessions)
    }

    @Test fun homeFeedWithMatchingRecommendationsDoesNotSkipTheSearch()=runBlocking {
        val shop=Shop().apply { now=frame("搜索","百亿补贴","手机 A 国行","¥3299","已售 100 件") }
        val visit=ShopVisit("京东",plan,shop,mockInfer(),{},{},{})
        visit.collect("快速") { _,_ -> }
        assertTrue("type 手机 A" in shop.calls && "enter" in shop.calls)
    }

    @Test fun takeoverOrModelSwitchNeverOpensAnotherShop()=runBlocking {
        for(problem in listOf(ScreenInterrupted("接管"),LocalModelProblem("切换模型"))) {
            val shop=Shop()
            var sessions=0
            val run=DeviceRun({ sessions++;shop },{_,_ -> throw problem },{_,_ -> error("unexpected decision") },
                {},{},{_,_ -> error("unexpected offer") },{})
            val stopped=runCatching { run.collect(plan,platforms.keys.toList(),"标准") }.exceptionOrNull()
            assertEquals(problem.javaClass,stopped?.javaClass)
            assertEquals(problem.message,stopped?.message)
            assertEquals(1,sessions)
            assertEquals("release",shop.calls.last())
        }
    }

    @Test fun rejectsForeignAppsSensitivePagesAndNonProductControls() {
        for(p in listOf(frame("搜索",pkg="other"),frame("登录","搜索"),frame("确认订单","实付 ¥5"),frame("去结算"))) {
            assertTrue(runCatching { p.guard(platforms.getValue("京东")) }.isFailure)
        }
        for(s in listOf("支付","加入购物车","立即购买","开通会员","免费领取","去结算","提交订单","授权","删除")) {
            assertFalse(optionLabel(s))
            assertFalse(allowedTarget(frame(s).elements.first()))
        }
    }

    @Test fun unobservedOrStalePricesAndSpecChangesAreNotRecorded() {
        val original=observe("京东",plan,detail(),JSONObject(nodes))
        assertEquals(listOf("256GB","512GB"),original.options)
        assertNull(observe("京东",plan,detail(),JSONObject(nodes),original,"512GB").offer)
        assertNull(observe("京东",plan,detail(),JSONObject(nodes).put("price",9999)).offer)
        assertNull(observe("京东",plan,detail(),JSONObject(nodes).put("match",false)).offer)
        assertTrue(runCatching { observe("京东",plan,detail(shop="其他店铺"),JSONObject(nodes),original) }.isFailure)
        listOf("分期每月 ¥99","原价￥7999","满300减20","¥123起","¥125-199","¥1 ¥2","¥0","月供 11元","已省¥456").forEach {
            assertNull(it,detailPrice(it))
        }
    }

    @Test fun decimalSpecsAndPartialCapacitiesCannotSubstituteForOneAnother() {
        fun read(selected:String,requested:String)=
            observe("京东",plan,detail(selected),JSONObject(nodes),requested=requested).offer
        assertNull(read("15L","1.5L"))
        assertNull(read("1.5L","15L"))
        assertNull(read("512GB","12GB"))
        assertNotNull(read("黑色，１．５Ｌ / 套装","1.5L"))
        assertNotNull(read("黑色，256 GB / 国行","256 GB"))
    }

    @Test fun delayedRefreshRecordsOnlyTheLastStablePrice() = runBlocking {
        val shop=object:Shop() {
            var afterTap=0
            override suspend fun tap(n:Int):VScreenFrame {
                val next=super.tap(n)
                if(n==6) now=detail("512GB","到手价 ¥3299")
                return if(n==6) now else next
            }
            override suspend fun look():VScreenFrame {
                if(calls.last()=="tap 6") {
                    afterTap++
                    now=detail("512GB","到手价 ¥3799")
                }
                return now
            }
        }
        val item=Product("手机 A 国行",Listing("京东-1","京东","手机 A 国行","品牌旗舰店",
            listOf("256GB","512GB"),emptyList()),0)
        val visit=ShopVisit("京东",plan,shop,mockInfer(),{},{},{})
        assertEquals(3799.0,visit.recheck(item,"512GB").offer!!.price,0.0)
        assertEquals(2,shop.afterTap)
    }

    @Test fun panelWithOnlyOptionsKeepsTheOriginalPriceEvidence() = runBlocking {
        val original=detail().copy(jpeg=byteArrayOf(9,9))
        val options=frame("选择规格","旗舰店","颜色分类","请选择","256GB","512GB").copy(jpeg=byteArrayOf(7,7))
        val shop=object:Shop() {
            override suspend fun tap(n:Int):VScreenFrame {
                if(n!=3) return super.tap(n)
                now=if(now===original) options else original
                return now
            }
        }
        val visit=ShopVisit("京东",plan,shop,mockInfer { image ->
            if(image===original.jpeg) JSONObject(nodes).put("options",org.json.JSONArray()).toString()
            else """{"options":[5,6],"match":false}"""
        },{},{},{})
        var saved=false
        visit.collect("标准") { item,image ->
            assertEquals(listOf("256GB","512GB"),item.listing.options)
            assertEquals(3299.0,item.listing.offers.single().price,0.0)
            assertArrayEquals(original.jpeg,image)
            saved=true
        }
        assertTrue(saved)
    }
}
