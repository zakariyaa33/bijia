package cn.bijia.app.device

import cn.bijia.app.Offer
import cn.bijia.app.Plan
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SearchTest {
    @Test fun explicitBarWinsOverButtonAndMustLeadToEditableField()=runBlocking {
        val shop=Shop(page(field(1,"搜索栏"),field(2,"搜索",x=940)))
        val failure=shop.search()
        assertTrue(failure?.message.orEmpty().contains("未找到可输入的搜索框"))
        assertEquals(listOf("tap 1"),shop.calls)
    }

    @Test fun deniedSearchCannotTapOrTypeEvenWithAnObviousTarget()=runBlocking {
        for(home in listOf(page(field(7,"搜索栏")),page(input.copy(focused=true)))) {
            val shop=Shop(home)
            assertTrue(shop.search("""{"n":0}""") is IOException)
            assertTrue(shop.calls.isEmpty())
        }
    }

    private suspend fun restoredOffers(price:String,allowRejection:Boolean=false):List<Offer> {
        val shop=Shop(page(field(1,query),field(2,"综合"),field(3,"筛选"),
            field(4,"手机 A 128GB").copy(card=1,y=930),field(5,"¥1299").copy(card=1,y=1010),
            field(6,"¥0.99").copy(card=2,y=1010)))
        val offers=mutableListOf<Offer>()
        var reads=0
        val visit=ShopVisit("京东",Plan(query,""),shop,{ prompt,_ ->
            assertFalse(prompt.startsWith("选择搜索入口"))
            reads++
            """{"1":{"price":"$price","spec":"128GB"}}"""
        },{},{},{})
        try {
            visit.collect("快速") { item,_ -> offers.addAll(item.listing.offers) }
        } catch(e:IOException) {
            if(!allowRejection) throw e
        }
        assertTrue(reads>0)
        assertTrue(shop.calls.isEmpty())
        return offers
    }

    @Test fun sameQueryOnAResultPageCanSupplyOnlyItsOwnCards()=runBlocking {
        assertEquals(1299.0,restoredOffers("1299").single().price,0.0)
    }

    @Test fun priceReadFromAnotherCardIsRejected()=runBlocking {
        assertTrue(restoredOffers("0.99",allowRejection=true).isEmpty())
    }

    private val query="手机 A"
    private val pkg="com.jingdong.app.mall"
    private fun field(n:Int,text:String,editable:Boolean=false,focus:Boolean=false,x:Int=260,ocr:Boolean=false)=
        VScreenElement(n,text,x,180,!ocr,editable,focus,if(ocr) "ocr" else "accessibility")
    private fun page(vararg controls:VScreenElement)=VScreenFrame(pkg,1080,2000,controls.toList(),byteArrayOf(1))
    private val input=field(3,"搜索商品",editable=true)
    private val submitted=RuntimeException("End of search fixture")

    // Coroutine stack-trace recovery can copy the exception at a timeout boundary.
    private fun assertSubmitted(result:Throwable?) {
        assertSame(submitted,generateSequence(result) { it.cause }.lastOrNull())
    }

    // Drive the public visit entry up to submission. DeviceRunTest covers the subsequent product visit.
    private inner class Shop(initial:VScreenFrame,vararg frames:VScreenFrame):Screen {
        private var current=initial
        private val pages=ArrayDeque(frames.toList())
        val calls=mutableListOf<String>()
        private fun advance():VScreenFrame {
            if(pages.isNotEmpty()) current=pages.removeFirst()
            return current
        }
        override suspend fun launch(pkg:String)=current
        override suspend fun look()=advance()
        override suspend fun tap(n:Int):VScreenFrame {
            calls+="tap $n"
            if(current.elements.single { it.n==n }.let { !it.editable && it.text=="搜索" }) throw submitted
            return advance()
        }
        override suspend fun type(text:String):VScreenFrame {
            calls+="type $text"
            current=current.copy(elements=current.elements.map { if(it.focused) it.copy(text=text) else it })
            return current
        }
        override suspend fun enter():VScreenFrame {
            calls+="enter"
            throw submitted
        }
        override suspend fun back():VScreenFrame=error("Must not leave home")
        override suspend fun swipe(up:Boolean):VScreenFrame=current
        override suspend fun release()=Unit

        suspend fun search(answer:String="""{"n":1}"""):Throwable? {
            var choices=0
            val visit=ShopVisit("京东",Plan(query,"国行"),this,{ prompt,image ->
                assertTrue(prompt.startsWith("选择搜索入口"))
                assertTrue(image.isEmpty())
                assertTrue(calls.isEmpty())
                choices++
                answer
            },{},{},{})
            val failure=runCatching { visit.collect("快速") { _,_ -> fail("Unexpected listing") } }.exceptionOrNull()
            assertEquals(1,choices)
            return failure
        }
    }

    @Test fun waitsOutSplashAndUsesFreshNumberForRotatingHintAndLateFocus()=runBlocking {
        val shop=Shop(
            page(field(1,"跳过广告"),field(2,"立即购买"),field(4,"¥399")),
            page(field(5,"搜索耳机"),field(2,"立即购买"),field(4,"¥399")),
            page(field(9,"搜索键盘",x=265),field(2,"立即购买"),field(4,"¥399")),
            page(input),page(input),page(input),page(input.copy(focused=true))
        )
        assertSubmitted(shop.search())
        assertEquals(listOf("tap 9","tap 3","type $query","enter"),shop.calls)
    }

    @Test fun anAlreadyFocusedFieldWinsOverTheSubmitButton()=runBlocking {
        val shop=Shop(page(input.copy(text="推荐关键词",focused=true),field(5,"搜索",x=920)))
        assertSubmitted(shop.search())
        assertEquals(listOf("type $query","tap 5"),shop.calls)
    }

    @Test fun ambiguousMovedOrUnsafeReplacementsAreNeverTapped()=runBlocking {
        for(next in listOf(page(field(2,"搜索A"),field(3,"搜索B",x=263)),
            page(field(2,"搜索耳机",x=520)),page(field(2,"点击购买")),page(field(2,"搜索广告")))) {
            val shop=Shop(page(field(1,"搜索手机")),next)
            assertTrue(shop.search() is IOException)
            assertTrue(shop.calls.isEmpty())
        }
    }

    @Test fun missingInputNodeExplainsHowToRetryAndNeverTypesBlindly()=runBlocking {
        val bar=page(field(5,"搜索商品",ocr=true))
        val shop=Shop(bar,bar,page(field(6,"热门关键词",ocr=true)))
        val message=shop.search()?.message.orEmpty()
        assertTrue(message.contains("未找到可输入的搜索框"))
        assertFalse(message.contains("Agent-VScreen"))
        assertEquals(listOf("tap 5"),shop.calls)
    }

    @Test fun missingFocusNeverTriggersASecondTapOrBlindTyping()=runBlocking {
        val shop=Shop(page(input))
        assertTrue(shop.search()?.message.orEmpty().contains("焦点"))
        assertEquals(listOf("tap 3"),shop.calls)
    }
}
