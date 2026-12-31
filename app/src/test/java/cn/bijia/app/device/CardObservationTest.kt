package cn.bijia.app.device

import cn.bijia.app.Plan
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CardObservationTest {
    private val plan=Plan("坚果","按标示规格比较",unit="100克")
    private fun read(text:String,price:String="21.60",spec:String="120g")=
        listingLead("京东",plan,text,JSONObject().put("price",price).put("spec",spec))
    private fun label(card:Int,text:String)=VScreenElement(1,text,200,600,false,source="ocr",card=card)

    @Test fun onlyTheSameCardCanConfirmTheModelPriceAndNeverAUnitPrice() {
        val card="每日坚果120g 到手价 ¥21.60"
        assertNull(listingLead("京东",plan,card,JSONObject()))
        assertNull(read(card,"12.60"))
        assertNull(read(card,"2.16e1"))
        assertNull(read("核桃120g ¥21.60"))
        assertNull(read("核桃120g ¥21.60 坚果店"))
        assertNull(read("坚果120g 收货地址 ¥21.60"))
        assertNull(read("坚果120g ¥21.60 ¥38.00"))
        assertNull(read("坚果120g ¥21.60 原价¥38.00"))
        assertNull(read("坚果120g ¥21.60起"))
        assertNull(read("坚果120g 运费21.60元"))
        assertNull(read("坚果120g ¥21.60/100g"))
        val offer=requireNotNull(read(card,price="21.6元"))
        assertEquals("每日坚果120g",offer.title)
        assertEquals(21.6,offer.price,0.0001)
        assertEquals("120g",offer.spec)
        assertNull(offer.unitPrice)
        assertEquals("",offer.unit)
        assertEquals(LISTING_SOURCE,offer.source)
        assertFalse(offer.verified)
        assertFalse(offer.trusted)
    }

    @Test fun incompleteOrUnsupportedPackLeavesTheLeadWithoutASpec() {
        val leads=listOf(
            read("坚果礼盒 ¥21.60"),
            read("坚果120g ¥21.60",spec="20g"),
            read("坚果120g ¥21.60",spec="120g×3"),
            read("坚果120g×3 ¥21.60"),
            read("坚果100g/120g ¥21.60"),
            read("坚果多规格任选120g ¥21.60"),
            listingLead("京东",plan,"坚果120g ¥21.60",JSONObject().put("price",21.6))
        )
        for(lead in leads) {
            assertEquals("",requireNotNull(lead).spec)
            assertNull(lead.unitPrice)
        }
    }

    @Test fun clippedOcrTitleRemainsARealCardForTheDetailVisit() {
        val search=Plan("猪肉脯","按详情比较",unit="100g")
        val rows=cardLabels(
            listOf(label(7,"物源故事肉脯300g/2"),label(7,"¥12.9")),
            listOf(label(7,"手撕肉脯"),label(7,"¥1.9"),label(2,"500g")),search.query
        )
        val lead=VScreenFrame("com.xunmeng.pinduoduo",900,1800,rows).cardLeads(search.query).single()
        assertEquals(CardLead(7,"手撕肉脯 物源故事肉脯300g/2 ¥12.9"),lead)
        val row=JSONObject().put("price","¥12.90").put("spec","300g").put("title","猪肉脯")
        val observed=requireNotNull(listingLead("拼多多",search,lead.text,row))
        assertEquals("手撕肉脯 物源故事肉脯300g/2",observed.title)
        assertEquals(12.9,observed.price,0.0001)
        assertEquals("",observed.spec)
        assertNull(observed.unitPrice)
        assertNull(listingLead("拼多多",search,lead.text,row.put("price",1.9)))
        assertNull(listingLead("拼多多",search,"牛肉干500g ¥12.9",row.put("price",12.9)))
    }

    @Test fun standaloneRowsKeepTheirOwnNodeIdsAndBatchNumbersAreLocal() {
        val search=Plan("洗衣液","按详情比较")
        val labels=listOf("衣液补充装 ¥9.9","洗衣液 蓝色 20元","沐浴露 500g ¥10")
        val leads=VScreenFrame("com.taobao.taobao",900,1800,
            labels.mapIndexed { i,text -> VScreenElement(11+i,text,200,600,false) }).cardLeads(search.query)
        assertEquals(listOf(CardLead(-11,labels[0]),CardLead(-12,labels[1])),leads)
        val prompt=cardPrompt(search,leads.map { it.text })
        assertTrue(prompt.endsWith("\n1 "+labels[0]+"\n2 "+labels[1]))
        assertNull(listingLead("淘宝",search,leads[0].text,JSONObject().put("price",20)))
    }

    @Test fun pictureCanCompleteTitleButCannotSupplyAnAmountOrBorrowAPack() {
        val rows=cardLabels(listOf(label(1,"每日坚果"),label(1,"¥21.60")),
            listOf(label(2,"500克"),label(1,"每日坚果¥1.60"),label(1,"120g")),plan.query)
        val cards=VScreenFrame("com.xunmeng.pinduoduo",900,1800,rows).cardLeads(plan.query)
        assertEquals(listOf(CardLead(1,"120g 每日坚果 ¥21.60")),cards)
        assertNotNull(read(cards.single().text))
        assertNull(read(cards.single().text,"1.60"))
    }

    @Test fun priceEvidenceCannotCrossAProductBoundary() {
        val frame=VScreenFrame("com.jingdong.app.mall",900,1800,
            listOf("每日坚果120g","¥21.60","¥0.01","每日坚果500g","¥1").mapIndexed { i,text ->
                VScreenElement(i+1,text,200,600+i*20,false,card=listOf(1,1,2,0,0)[i])
            })
        val cards=frame.cardLeads(plan.query)
        assertEquals(listOf(CardLead(1,"每日坚果120g ¥21.60")),cards)
        assertNull(read(cards.single().text,"0.01"))
    }
}
