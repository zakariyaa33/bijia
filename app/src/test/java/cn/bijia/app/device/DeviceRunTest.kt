package cn.bijia.app.device

import cn.bijia.app.*
import cn.bijia.app.ai.Recheck
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeviceRunTest {
    private val plan=Plan("手机 A","国行，各容量分别比较")
    private val nodes="""{"title":1,"shop":2,"selected":3,"price":4,"options":[5,6,7,8],"match":true}"""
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
        val run=DeviceRun({ Shop().also { sessions.add(it) } },{ _,_ -> nodes },{ _,listings ->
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
        val visit=ShopVisit("京东",plan,shop,{ _,_ -> nodes },{},{},{})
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
        val visit=ShopVisit("京东",plan,shop,{ _,_ -> nodes },{},{},{})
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
        val visit=ShopVisit("京东",plan,shop,{ _,image ->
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
