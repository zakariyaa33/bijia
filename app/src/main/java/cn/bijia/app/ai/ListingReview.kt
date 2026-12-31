package cn.bijia.app.ai

import cn.bijia.app.Offer
import cn.bijia.app.device.DEVICE_SOURCE
import cn.bijia.app.device.LISTING_SOURCE
import cn.bijia.app.device.Listing
import cn.bijia.app.device.optionLabel
import cn.bijia.app.money
import org.json.JSONObject
import java.text.Normalizer
import kotlin.math.abs

internal data class Recheck(val id: String, val option: String)

private val spaces = Regex("""\s+""")
internal fun normalizedSpec(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC)
    .trim().replace(spaces, " ").lowercase()

internal fun containsOption(spec: String, option: String): Boolean {
    val label = normalizedSpec(option)
    if (label.isEmpty()) return false
    val picked = Regex("(^|[ ,、;/|:])" + Regex.escape(label) + "($|[ ,、;/|:])")
    return picked.containsMatchIn(normalizedSpec(spec))
}

internal fun remainingOptions(items: List<Listing>): List<Listing> {
    val counts = items.groupingBy { it.id }.eachCount()
    return items.mapNotNull { item ->
        if (item.id.isBlank() || counts[item.id] != 1) return@mapNotNull null
        val remaining = item.options.filter { option ->
            optionLabel(option) && item.offers.none {
                // The local numbered-choice protocol predates source labels. Only list
                // leads are explicitly unverified and must leave the SKU available.
                it.source != LISTING_SOURCE && it.platform == item.platform && containsOption(it.spec,option)
            }
        }.distinct()
        if (remaining.isEmpty()) null else item.copy(options = remaining)
    }
}

/** Match the full pair without trimming, truncating or coercing either value from the model. */
internal fun parseRechecks(choices: List<Listing>, result: JSONObject): List<Recheck> {
    val allowed = choices.associate { it.id to it.options }
    val selected = mutableListOf<Recheck>()
    for (row in result.optJSONArray("checks").objects()) {
        val id = row.opt("id") as? String ?: continue
        val option = row.opt("option") as? String ?: continue
        val check = Recheck(id, option)
        if (option !in allowed[id].orEmpty() || check in selected || selected.count { it.id == id } >= 3) continue
        selected.add(check)
        if (selected.size == 6) break
    }
    return selected
}

internal data class ReviewedOffers(
    val summary: String,
    val groups: List<List<Offer>>,
    val lowest: Offer? = null,
    val lowestPer100g: Offer? = null
) {
    val offers = groups.flatten()
}

private val mass = Regex("""(?<![0-9.,])\d+(?:\.\d+)?\s*(?:千克|公斤|kg|克|斤|g)(?![a-wyz])""")
private const val packCount = """([1-9]\d*)\s*(?:袋|包|盒|罐|份|件|瓶|个)?"""
private val beforeWeight = Regex("""$packCount\s*[x×*]\s*$""")
private val afterWeight = Regex("""^\s*(?:装)?\s*[x×*]\s*$packCount""")
private val ambiguousWeight = Regex(
    """[0-9x×*+±~～/至赠送约每起减]|左右|随机|任选|混合装|组合装|多规格|整箱|以上|以下|不少于|不超过|含赠|加量|搭配|""" +
        """(?:多|数|几|单|双|两|[一二三四五六七八九十百]+)\s*(?:小|大)?(?:袋|包|盒|罐|份|件|瓶|个|组|箱)"""
)

// A flavor or other plain label may surround a single mass. Never use a weight from
// the listing title, infer a missing multiplier, or choose between multiple masses.
private fun selectedUnits(spec: String): Double? {
    val label = normalizedSpec(spec)
    val weight = mass.findAll(label).singleOrNull() ?: return null
    val left = label.substring(0, weight.range.first)
    val right = label.substring(weight.range.last + 1)
    val prefix = beforeWeight.find(left)
    val suffix = afterWeight.find(right)
    if (prefix != null && suffix != null) return null
    val rest = left.removeSuffix(prefix?.value.orEmpty()) + " " + right.removePrefix(suffix?.value.orEmpty())
    if (ambiguousWeight.containsMatchIn(rest)) return null
    val count = (prefix ?: suffix)?.groupValues?.get(1)
    return observedUnits("100g", weight.value + (count?.let { "×$it" } ?: ""), 0.0)
}

internal fun gramsInOption(spec: String): Double? = selectedUnits(spec)?.times(100)

// Only de-duplicate labels for planning. A click and its proof still use the exact
// original label. "250g×2" and "500g", or different flavors, must stay distinct.
internal fun optionIdentity(spec: String): String {
    val label = normalizedSpec(spec)
    if (selectedUnits(label) == null) return label
    val weight = mass.find(label) ?: return label
    val grams = observedUnits("g", weight.value, 0.0) ?: return label
    return label.substring(0, weight.range.first).trimEnd() + grams + "g" +
        label.substring(weight.range.last + 1).trimStart()
}

internal fun Offer.per100g(): Double? {
    if (source != DEVICE_SOURCE || !price.isFinite() || price <= 0) return null
    val amount = price / (selectedUnits(spec) ?: return null)
    if (!amount.isFinite() || amount <= 0) return null
    if (unitPrice == null && unit.isBlank()) return amount
    if (normalizedSpec(unit) !in setOf("100g", "100克")) return null
    return unitPrice?.takeIf { it.isFinite() && it > 0 && abs(it - amount) < 0.000001 }
}

internal fun Offer.withSelectedWeight(): Offer {
    if (unitPrice != null || unit.isNotBlank()) return this
    val amount = per100g() ?: return this
    return copy(unitPrice = amount, unit = "100g")
}

/** The report and its summary must use the same approved local observations. */
internal fun approvedReview(offers: List<Offer>, result: JSONObject): ReviewedOffers {
    // Keep the original indices. Dropping a lead must never remap its reference to a detail price.
    val available = offers.indices.filter { offers[it].source == DEVICE_SOURCE && offers[it].reviewable() != null }
        .associate { "q$it" to offers[it].withSelectedWeight() }.toMutableMap()
    val approved = mutableMapOf<String, Offer>()
    val lines = mutableListOf<String>()
    val groups = mutableListOf<List<Offer>>()
    for (group in result.optJSONArray("groups").objects()) {
        val refs = group.optJSONArray("refs") ?: continue
        val different = group.opt("different") == true
        val selected = (0 until refs.length()).mapNotNull { i ->
            val key = refs.opt(i) as? String ?: return@mapNotNull null
            val local = available.remove(key) ?: return@mapNotNull null
            if (different) local.copy(risk = "可能是边角料、试用装等不同商品形态，单列参考。" + local.risk)
            else local.also { approved[key] = it }
        }
        for (sameSpec in selected.groupBy { normalizedSpec(it.spec) }.values) {
            val prices = sameSpec.sortedBy { it.price }
            groups.add(prices)
            val first = prices.first()
            val comparison = prices.joinToString("，") {
                it.platform + " " + it.shop.ifBlank { "店铺未显示" } + " " + money(it.price)
            }
            val range = prices.last().price - first.price
            val note = when {
                prices.size == 1 -> "仅一条记录"
                range == 0.0 -> "页面同价"
                else -> "最高与最低相差" + money(range)
            }
            val label = if (different) "另列参考（商品形态待核实）· " else ""
            lines.add(label + first.title + " · 已选 " + first.spec + "\n" + comparison + "（" + note + "）")
        }
    }
    if (lines.isEmpty()) return ReviewedOffers("本轮没有符合要求的已选规格核价记录，无法比价。", emptyList())
    // Validate the selected reference. Never replace it with a locally chosen winner.
    fun confirmedLow(field: String, amount: (Offer) -> Double?): Offer? {
        val ref = result.opt(field) as? String ?: return null
        val choice = approved[ref] ?: return null
        val selected = amount(choice) ?: return null
        val values = approved.values.mapNotNull(amount)
        return choice.takeIf { values.size >= 2 && values.none { it < selected } }
    }
    val lowest = confirmedLow("lowestRef") { it.price }
    val per100 = confirmedLow("lowestPer100gRef") { it.per100g() }
    val summary = buildString {
        fun item(offer: Offer) = offer.platform + " " + offer.title + " · 已选 " + offer.spec
        lowest?.let { appendLine("本轮已选规格最低价 " + money(it.price) + " · " + item(it)) }
        per100?.let { appendLine("可折算样本每100克最低 " + money(requireNotNull(it.unitPrice)) + " · " + item(it)) }
        if (groups.flatten().size > approved.size) appendLine("另列的不同商品形态未参与最低价比较。")
        append(lines.joinToString("\n\n"))
        append("\n仅比较本轮已核实选中规格的详情页价格，优惠资格、运费和最终应付金额尚未核实。")
    }
    return ReviewedOffers(summary, groups, lowest, per100)
}

internal fun renderReview(offers: List<Offer>, result: JSONObject) = approvedReview(offers, result).summary
