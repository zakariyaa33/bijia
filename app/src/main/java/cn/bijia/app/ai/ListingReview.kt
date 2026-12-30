package cn.bijia.app.ai

import cn.bijia.app.Offer
import cn.bijia.app.device.Listing
import cn.bijia.app.device.optionLabel
import cn.bijia.app.money
import org.json.JSONObject
import java.text.Normalizer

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
            optionLabel(option) && item.offers.none { containsOption(it.spec,option) }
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

/** The model can group references only. All labels and amounts come from local observations. */
internal fun renderReview(offers: List<Offer>, result: JSONObject): String {
    val available = offers.indices.associate { "q$it" to offers[it] }.toMutableMap()
    val lines = mutableListOf<String>()
    for (group in result.optJSONArray("groups").objects()) {
        val refs = group.optJSONArray("refs") ?: continue
        val selected = (0 until refs.length()).mapNotNull { i ->
            val key = refs.opt(i) as? String ?: return@mapNotNull null
            available.remove(key)
        }
        for (sameSpec in selected.groupBy { normalizedSpec(it.spec) }.values) {
            val prices = sameSpec.sortedBy { it.price }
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
            lines.add(first.title + " · " + first.spec + "\n" + comparison + "（" + note + "）")
        }
    }
    if (lines.isEmpty()) return "没有足够依据确认符合需求的同款规格，请核对页面记录。"
    return lines.joinToString("\n\n") + "\n仅比较本轮记录的页面价，优惠资格、运费和最终应付金额尚未核实。"
}
