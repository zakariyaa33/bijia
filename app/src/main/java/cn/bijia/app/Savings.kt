package cn.bijia.app

import java.math.BigDecimal
import java.math.RoundingMode

/** A single, conditional promotion. Always outside the offer ranking. */
data class Threshold(val minimum:Long, val deduction:Long) {
    fun evaluate(before:Long, added:Long=(minimum-before).coerceAtLeast(0), shipping:Long=0):Savings? {
        if (minimum !in 1..9999999999L || deduction !in 1..minimum || before !in 1..9999999999L ||
            added !in 0..9999999999L || shipping !in 0..9999999999L || before+added<minimum) return null
        val total=before+added-deduction+shipping
        return Savings(added,total,before-total)
    }
}
data class Savings(val extra:Long,val total:Long,val saved:Long)

internal fun cents(s:String):Long? {
    if(!s.matches(Regex("""\d{1,8}(?:\.\d{1,2})?"""))) return null
    return s.toBigDecimal().movePointRight(2).longValueExact()
}
private val promo=Regex("""(?<!每)满\s*[￥¥]?\s*(\d{1,8}(?:\.\d{1,2})?)\s*元?\s*(?:立减|减|[-－])\s*[￥¥]?\s*(\d{1,8}(?:\.\d{1,2})?)(?![.\d折%])""")
internal fun thresholds(text:String):List<Threshold> =
    promo.findAll(text).mapNotNull {
        val min=cents(it.groupValues[1]) ?: return@mapNotNull null
        val less=cents(it.groupValues[2]) ?: return@mapNotNull null
        if(less !in 1..min) null else Threshold(min,less)
    }.distinct().take(5).toList()

internal fun priceText(price:Double):String = BigDecimal.valueOf(price).setScale(2,RoundingMode.HALF_UP)
    .stripTrailingZeros().toPlainString()
internal fun unitMoney(price:Double):String = if(price<0.01 && price>0) {
    if(price<0.000001) "<¥0.000001" else "¥"+BigDecimal.valueOf(price).stripTrailingZeros().toPlainString()
} else money(price)
