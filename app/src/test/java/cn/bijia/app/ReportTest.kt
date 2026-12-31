package cn.bijia.app

import cn.bijia.app.ai.ReviewedOffers
import cn.bijia.app.device.DEVICE_SOURCE
import cn.bijia.app.device.LISTING_SOURCE
import org.junit.Assert.*
import org.junit.Test

class ReportTest {
    private val low=Offer("淘宝","全脂奶","普通店",26.0,unitPrice=6.5,unit="L",risk="时效待核实")
    private val official=Offer("京东","全脂奶","自营",30.0,unitPrice=5.0,unit="L",
        trusted=true,trustReason="页面标识 · 京东自营",verified=true)

    @Test fun sameUnitsAndEvidenceOnly() {
        val picks=recommend(listOf(low,official))
        assertEquals("L",picks.unit)
        assertEquals(official,picks.cheapest)
        assertEquals(official,picks.trusted)
        assertEquals(official,picks.value)
        assertNull(recommend(listOf(low),true).cheapest)
        assertNull(recommend(listOf(low.copy(trusted=true))).trusted)
        assertEquals(official,recommend(listOf(low,official),true).cheapest)
    }
    @Test fun heterogeneousPricesNeverMixUnits() {
        val other=official.copy(unit="瓶")
        assertEquals(low,recommend(listOf(low,other)).cheapest)
        assertEquals("",recommend(listOf(low,other)).unit)
        assertEquals("",recommend(listOf(low,official.copy(unitPrice=null))).unit)
        assertEquals(low,recommend(listOf(low,official.copy(price=Double.NaN))).cheapest)
        assertEquals("¥0.004",unitMoney(.004))
    }
    @Test fun unreviewedDeviceResultsAllowBrowsingWithoutLocalWinners() {
        val first=low.copy(spec="１.５Ｌ",source="副屏采集")
        val same=official.copy(spec=" 1.5l ",source="副屏采集")
        val other=low.copy(spec="15L",price=8.0,unitPrice=.53,source="副屏采集")
        val offers=listOf(first,same,other)
        val initial=ReportGroups(offers,"")
        assertEquals(2,initial.groups.size)
        assertEquals(listOf(first,same),initial.offers)
        assertNull(initial.manualPicks(initial.offers))
        assertNull(initial.lowest)
        assertNull(initial.lowestPer100g)
        assertEquals(listOf(other),ReportGroups(offers,"15l").offers)
        assertEquals(initial.offers,ReportGroups(offers,"old").offers)
    }
    @Test fun reviewedGroupsKeepDistinctProductsAndBothGlobalReferencesWhenSwitchingGroups() {
        val first=Offer("京东","甲牌肉脯 100g","甲店",8.0,"100g",source=LISTING_SOURCE,unit="100克",unitPrice=8.0)
        val other=first.copy(platform="淘宝",title="乙牌肉脯 100g",price=9.0,unitPrice=9.0)
        val large=Offer("拼多多","甲牌肉脯","丙店",12.0,"200g",source=DEVICE_SOURCE,unit="100克",unitPrice=6.0)
        val review=ReviewedOffers("",listOf(listOf(other),listOf(first),listOf(large)),first,large)
        val manual=low.copy(price=1.0)
        val rows=listOf(manual,first,large,other)
        val initial=ReportGroups(rows,"",review)
        assertEquals(review.offers,initial.approved)
        assertEquals(review.groups+listOf(listOf(manual)),initial.groups.values.toList())
        assertEquals(listOf(other),initial.offers)
        val next=ReportGroups(rows,initial.groups.keys.elementAt(1),review)
        assertEquals(listOf(first),next.offers)
        assertEquals(first,next.lowest)
        assertEquals(large,next.lowestPer100g)
        assertNull(next.manualPicks(next.offers))
    }
    @Test fun missingOrRemovedReviewReferencesAreNeverReplacedByLocalPicks() {
        val current=low.copy(source=LISTING_SOURCE)
        val removed=official.copy(source=DEVICE_SOURCE)
        val review=ReviewedOffers("",listOf(listOf(current,removed)))
        for(result in listOf(review,review.copy(lowest=removed,lowestPer100g=removed))) {
            val report=ReportGroups(listOf(current),"",result)
            assertEquals(listOf(current),report.approved)
            assertNull(report.lowest)
            assertNull(report.lowestPer100g)
            assertNull(report.manualPicks(report.offers))
        }
    }
    @Test fun ordinaryReportsRemainUngroupedEvenWithDifferentSpecs() {
        val offers=listOf(low.copy(spec="250ml×4"),official.copy(spec="250ml×6"))
        val groups=ReportGroups(offers,"250ml×4")
        assertEquals(1,groups.groups.size)
        assertEquals(offers,groups.offers)
        assertEquals(recommend(offers),groups.manualPicks(groups.offers))
        assertTrue(ReportGroups(emptyList(),"old").offers.isEmpty())
    }
    @Test fun deduplicationDoesNotLoseIndependentPrices() {
        val latest=low.copy(timestamp=low.timestamp+100)
        assertEquals(listOf(latest),mergeOffers(listOf(low),listOf(latest)))
        assertEquals(2,mergeOffers(listOf(low),listOf(official.copy(price=low.price),low.copy(price=-1.0))).size)
        assertEquals(2,mergeOffers(listOf(low),listOf(low.copy(price=29.99))).size)
    }
    @Test fun realStoreHostsOnly() {
        assertTrue(shopLink("淘宝","https://detail.tmall.com/item.htm?id=10000"))
        assertTrue(shopLink("京东","https://item.jd.com/1234.html"))
        assertTrue(shopLink("拼多多","https://mobile.yangkeduo.com/goods.html?goods_id=12345"))
        assertFalse(shopLink("京东","https://jd.com.bad.example/p"))
        assertFalse(shopLink("淘宝","https://a@taobao.com/"))
        assertFalse(shopLink("京东","javascript:alert(1)"))
        assertFalse(secureUrl("http://myrelay.test"))
        assertFalse(secureUrl("https://user@relay.test/api"))
        assertFalse(secureUrl("https://relay.test/api?secret"))
        assertTrue(secureUrl(defaultEndpoint))
    }
    @Test fun addOnRealCostIsIncluded() {
        val rules=thresholds("满300减40，满 300 元 立减 40，满399-60，满200减250")
        assertEquals(listOf(Threshold(30000,4000),Threshold(39900,6000)),rules)
        assertEquals(Savings(2000,26000,2000),rules.first().evaluate(28000))
        assertEquals(Savings(2000,26350,1650),rules.first().evaluate(28000,2000,350))
        assertTrue(rules.last().evaluate(28000)!!.saved<0)
        assertNull(rules.first().evaluate(28000,1999))
        assertNull(rules.first().evaluate(28000,2999,-1))
        assertTrue(thresholds("每满100减10，满200减8折").isEmpty())
        assertEquals(3010L,cents("30.10"))
        assertNull(cents("0.009"))
    }
}
