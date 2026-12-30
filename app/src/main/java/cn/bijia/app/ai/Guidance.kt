package cn.bijia.app.ai

import cn.bijia.app.Offer
import cn.bijia.app.device.Listing
import cn.bijia.app.device.safeLabel
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** The cloud picks one opaque reference. Only the device can create a shopping action. */
internal sealed interface NextStep {
    data class Search(val platform: String) : NextStep
    data class Inspect(val check: Recheck) : NextStep
    data object Compare : NextStep
}

private val sensitiveDetail = Regex(
    """地址|收货人|配送至|送至|联系方式|电话|账号|口令|密钥|邮编|邮箱|@|1[3-9][\d* -]{9,}|token\s*[:=]|bearer\s+""",
    RegexOption.IGNORE_CASE
)

// Treat even a selected product label as untrusted. Never serialize a Listing or Offer wholesale.
private fun shareable(value: String) = safeLabel(value) &&
    !sensitiveDetail.containsMatchIn(normalizedSpec(value))

internal fun Offer.reviewable(): Offer? {
    if (!price.isFinite() || price <= 0 || spec.isBlank() || title.isBlank() ||
        !shareable(spec) || !shareable(title)) return null
    return copy(shop = shop.takeIf(::shareable).orEmpty(), discount = discount.takeIf(::shareable).orEmpty(),
        note = note.takeIf(::shareable).orEmpty(), evidence = "")
}

/** A snapshot for a single decision. A response from a previous turn cannot name a new action. */
internal class Guidance(
    pending: List<String>,
    private val visited: List<String>,
    items: List<Listing>,
    attempted: Set<Recheck>
) {
    private val products = items.filter { shareable(it.title) }.map { item ->
        item.copy(shop = item.shop.takeIf(::shareable).orEmpty(),
            offers = item.offers.mapNotNull { it.reviewable() })
    }
    private val choices = buildList<NextStep> {
        pending.forEach { add(NextStep.Search(it)) }
        if (attempted.size < 6) {
            for (item in remainingOptions(products)) {
                if (attempted.count { it.id == item.id } >= 3) continue
                for (option in item.options) {
                    val check = Recheck(item.id, option)
                    if (check !in attempted && shareable(option)) add(NextStep.Inspect(check))
                }
            }
        }
        // Cover every requested platform once, including when the user picked just one.
        if (pending.isEmpty()) add(NextStep.Compare)
    }.mapIndexed { i, step -> "t${visited.size + attempted.size}a$i" to step }.toMap()

    val readyToCompare get() = choices.values.singleOrNull() == NextStep.Compare

    fun resolve(ref: String): NextStep = choices[ref]
        ?: throw IOException("GPT 的指令不在本轮可执行范围，已停止查价。")

    fun payload(input: JSONObject): JSONObject {
        val actions = choices.map { (ref, step) ->
            val row = json("ref" to ref)
            when (step) {
                is NextStep.Search -> row.put("操作", "搜索").put("平台", step.platform)
                is NextStep.Inspect -> row.put("操作", "补查").put("商品编号", step.check.id)
                    .put("规格", step.check.option)
                NextStep.Compare -> row.put("操作", "比较")
            }
        }
        val rows = products.map { item ->
            json("商品编号" to item.id, "平台" to item.platform, "商品" to item.title, "店铺" to item.shop,
                "已查报价" to JSONArray(item.offers.map { it.observation() }))
        }
        return input.put("已搜索平台", JSONArray(visited)).put("商品列表", JSONArray(rows))
            .put("可选操作", JSONArray(actions))
    }
}
