package cn.bijia.app.device

import cn.bijia.app.Offer
import cn.bijia.app.Plan
import cn.bijia.app.ai.Guidance
import cn.bijia.app.ai.objects
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveSkuTest {
    private fun options(vararg rows:String) = VScreenFrame("com.jingdong.app.mall",900,1800,
        rows.mapIndexed { i,text -> VScreenElement(i+1,text,400,600+i*75,true) }).skuPanel()

    @Test fun onlySelectedPackAndReproduciblePriceCanBeReported() {
        val item=Listing("id","京东","手撕猪肉脯500g","店铺",emptyList(),emptyList())
        val panel=options("已选中款式 【炭烤猪肉脯】蜜汁味100g*1","款式 原味500g*1","款式 蜜汁味150g*",
            "12.9元，到手价，同款低价","¥19.8，补贴价","学生会员，本单省¥2.3","到手价¥12.9")
        assertEquals(listOf("原味500g*1"),panel.options)
        assertFalse(panel.current("原味500g*1"))
        assertNull(panel.quote(item,"""{"price":"19.8"}"""))
        assertEquals("【炭烤猪肉脯】蜜汁味100g*1",panel.quote(item,"""{"price":12.9}""")!!.spec)
        assertNull(options("已选中款式 【炭烤猪肉脯】蜜汁味150g*","到手价¥15.8").selected)
    }

    @Test fun productPropertiesGalleryAndStartingPriceAreNotVariants() {
        val panel=options("500g:单件净含量","1袋:包装规格","款式2,已选中","图集,已选中","店铺优惠后￥19.9起优惠前￥22.9起")
        assertTrue(panel.options.isEmpty())
        assertNull(panel.selected)
        assertTrue(panel.amounts.isEmpty())
    }

    private enum class Expired { NONE, CARD, PRICE, INSTRUCTION }

    private class Shop(private val expired:Expired=Expired.NONE):Screen {
        override val supportsLiveDetails=true
        private val plan=Plan("猪肉脯","按实际规格核价",unit="100g")
        private val pkg="com.jingdong.app.mall"
        private fun frame(vararg labels:String, buttons:Set<Int> = emptySet(), input:Boolean=false,
                          cards:Map<Int,Int> = emptyMap()) =
            VScreenFrame(pkg,1080,2000,labels.mapIndexed { i,label ->
                VScreenElement(i+1,label,240,100+i*95,i+1 in buttons,input && i==0,input && i==0,
                    card=cards[i+1] ?: 0)
            })
        private val results=frame("综合","筛选","原味猪肉脯","¥7.5","蜜汁猪肉脯","¥9.9",
            cards=mapOf(3 to 11,4 to 11,5 to 28,6 to 28))
        private val detail=frame("蜜汁猪肉脯","商品详情","已选：100g","到手价¥12.9","品牌","产地",
            "口味","净含量","储存条件","包装","食品类别","配料表","产品参数","服务","商品介绍","评价",
            buttons=setOf(3))
        private fun panel(spec:String,price:String)=frame("蜜汁猪肉脯","已选："+spec,"到手价¥"+price,
            "100g","500g",buttons=setOf(4,5))
        private var current=frame("搜索",input=true)
        private var switchedReads=0
        private var detailRef=""
        val steps=mutableListOf<String>()
        val offers=mutableListOf<Offer>()

        override suspend fun launch(pkg:String):VScreenFrame {
            assertEquals(this.pkg,pkg)
            return current
        }
        override suspend fun type(text:String):VScreenFrame {
            assertEquals(plan.query,text)
            current=frame(text,input=true)
            return current
        }
        override suspend fun enter():VScreenFrame {
            current=results
            return current
        }
        override suspend fun openCard(frame:VScreenFrame,card:Int):VScreenFrame {
            assertEquals(28,card)
            if(frame!==current) throw IOException("商品卡片已过期")
            steps+="打开详情"
            current=detail
            return current
        }
        override suspend fun tap(n:Int):VScreenFrame {
            current=when(current.node(n)?.text) {
                "已选：100g" -> panel("100g","12.9")
                "500g" -> {
                    steps+="点击500g"
                    // The selection updates before the displayed amount.
                    panel("500g","12.9")
                }
                else -> error("意外点击 "+current.node(n))
            }
            return current
        }
        override suspend fun look():VScreenFrame {
            if(current.node(2)?.text=="已选：500g" && ++switchedReads>=2)
                current=panel("500g","39.9")
            return current
        }
        override suspend fun swipe(up:Boolean):VScreenFrame=error("不应跳过已选商品")
        override suspend fun back():VScreenFrame=error("不应退回列表")
        override suspend fun release()=Unit

        private suspend fun decide(request:Plan,turn:Guidance):String {
            assertEquals(plan,request)
            val page=turn.payload(JSONObject())
            val rows=page.getJSONArray("商品列表").objects()
            val actions=page.getJSONArray("可选操作").objects()
            if(!turn.variantPage) {
                steps+="GPT选商品"
                assertEquals(2,rows.size)
                assertTrue(rows.all { it.getJSONArray("已查报价").length()==0 })
                val item=rows.single { it.getString("商品")=="蜜汁猪肉脯" }
                assertEquals(9.9,item.getJSONArray("列表线索").getJSONObject(0).getDouble("列表标价"),0.0)
                detailRef=actions.single { it.getString("操作")=="详情" &&
                    it.getString("商品编号")==item.getString("商品编号") }.getString("ref")
                if(expired==Expired.CARD) current=frame("筛选","其他猪肉脯","¥8")
                return detailRef
            }
            steps+="GPT选规格"
            val checked=rows.single().getJSONArray("已查报价").objects().single()
            assertEquals("100g",checked.getString("已选规格"))
            assertEquals(12.9,checked.getDouble("页面价格"),0.0)
            if(expired==Expired.INSTRUCTION) return detailRef
            val check=actions.single { it.getString("操作")=="补查" }
            assertEquals("500g",check.getString("规格"))
            return check.getString("ref")
        }

        private suspend fun infer(prompt:String,image:ByteArray):String = when {
            prompt.startsWith("选择搜索入口") -> """{"n":1}"""
            prompt.startsWith("逐行摘录") -> {
                steps+="CPM读列表"
                assertTrue("原味猪肉脯" in prompt && "蜜汁猪肉脯" in prompt)
                """{"1":{"price":"7.5"},"2":{"price":"9.9"}}"""
            }
            "规格选择入口" in prompt -> """{"n":1}"""
            "完全相同的规格" in prompt -> {
                steps+="CPM选规格"
                assertTrue("2 500g" in prompt)
                """{"n":2}"""
            }
            "已选：100g" in prompt -> {
                steps+="CPM读100g"
                assertTrue("到手价¥12.9" in prompt)
                if(expired==Expired.PRICE) current=panel("100g","17.9")
                """{"price":"12.9"}"""
            }
            "已选：500g" in prompt -> {
                steps+="CPM读500g"
                assertTrue("应等待连续两帧新价格",switchedReads>=3)
                assertTrue("到手价¥39.9" in prompt)
                assertFalse("12.9" in prompt)
                """{"price":"39.9"}"""
            }
            else -> error("未预期的模型请求 "+prompt)
        }

        suspend fun run() {
            ShopVisit("京东",plan,this,::infer,{},{},settle={}).collect("快速",::decide) { product,_ ->
                offers+=product.listing.offers
            }
        }
    }

    @Test fun checkOnlyLiveDetailPricesAfterTheRequestedOptionSettles()=runBlocking {
        val shop=Shop()
        shop.run()
        assertEquals(listOf("CPM读列表","GPT选商品","打开详情","CPM读100g","GPT选规格",
            "CPM选规格","点击500g","CPM读500g"),shop.steps)
        assertEquals(listOf("100g" to 12.9,"500g" to 39.9),shop.offers.map { it.spec to it.price })
        assertTrue(shop.offers.all { it.source==DEVICE_SOURCE && it.title=="蜜汁猪肉脯" })
    }

    @Test fun invalidatedCardOrRepricedPanelNeverFallsBackToAListing()=runBlocking {
        for(expired in listOf(Expired.CARD,Expired.PRICE)) {
            val shop=Shop(expired)
            val failure=runCatching { shop.run() }.exceptionOrNull()
            assertTrue(failure.toString(),failure is IOException)
            assertEquals(if(expired==Expired.CARD) "GPT选商品" else "CPM读100g",shop.steps.last())
            assertTrue(shop.offers.isEmpty())
        }
    }

    @Test fun aListInstructionCannotAuthorizeASkuTap()=runBlocking {
        val shop=Shop(Expired.INSTRUCTION)
        val failure=runCatching { shop.run() }.exceptionOrNull()
        assertTrue(failure.toString(),failure is IOException)
        assertEquals("GPT选规格",shop.steps.last())
        assertEquals("100g",shop.offers.single().spec)
        assertEquals(DEVICE_SOURCE,shop.offers.single().source)
    }
}
