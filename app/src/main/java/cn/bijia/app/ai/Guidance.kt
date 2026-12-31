package cn.bijia.app.ai

import cn.bijia.app.Offer
import cn.bijia.app.device.DEVICE_SOURCE
import cn.bijia.app.device.LISTING_SOURCE
import cn.bijia.app.device.Listing
import cn.bijia.app.device.optionLabel
import cn.bijia.app.device.safeLabel
import cn.bijia.app.platforms
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/** The cloud picks one opaque reference. Only the device can create a shopping action. */
internal sealed interface NextStep {
    data class Search(val platform: String) : NextStep
    data class Details(val id: String) : NextStep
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
    if (source == LISTING_SOURCE || !price.isFinite() || price <= 0 || spec.isBlank() || title.isBlank() ||
        !shareable(spec) || !shareable(title)) return null
    return copy(shop = shop.takeIf(::shareable).orEmpty(), discount = discount.takeIf(::shareable).orEmpty(),
        note = note.takeIf(::shareable).orEmpty(), evidence = "")
}

// A fresh list page and its first SKU page can have identical visit and attempt counts.
private val pageSequence = AtomicLong()

/** A snapshot for a single decision. A response from a previous turn cannot name a new action. */
internal class Guidance(
    pending: List<String>,
    private val visited: List<String>,
    items: List<Listing>,
    attempted: Set<Recheck>,
    private val detailIds: Set<String> = emptySet(),
    attemptedDetails: Set<String> = emptySet(),
    private val live: Boolean = false,
    private val requireVariantSwitch: Boolean = false,
    selectedSpec: String? = null
) {
    init {
        require(!live || (pending.isEmpty() && items.map { it.platform }.distinct().size <= 1))
    }
    private val products = items.filter {
        it.platform in platforms && it.id.isNotBlank() && shareable(it.id) &&
            it.title.isNotBlank() && shareable(it.title)
    }.map { item ->
        item.copy(shop = item.shop.takeIf(::shareable).orEmpty(),
            offers = item.offers.filter { it.platform == item.platform }.mapNotNull { offer ->
                when (offer.source) {
                    DEVICE_SOURCE -> offer.reviewable()
                    // The parent card supplies the title and shop. A missing, private or ambiguous
                    // label must not suppress a detail action or attest to an actual selected SKU.
                    LISTING_SOURCE -> Offer(item.platform, item.title, "", offer.price,
                        offer.spec.takeIf(::shareable).orEmpty(), source = LISTING_SOURCE)
                    else -> null
                }
            })
    }
    private val turn = if (live) "t0${pageSequence.incrementAndGet()}"
        else "t${visited.size + attempted.size + attemptedDetails.size}"
    val variantPage = live && detailIds.isEmpty()
    private val tried = attempted.groupBy({ it.id }, { it.option })
    // A selected option can be visible before the price is trustworthy. Never invent an
    // observation for it, and do not offer the same control as a switch.
    private val selection = selectedSpec?.takeIf {
        variantPage && products.size == 1 && it.isNotBlank() && shareable(it)
    }

    private val choices = buildList<NextStep> {
        pending.forEach { add(NextStep.Search(it)) }
        if (detailIds.isNotEmpty() && attemptedDetails.size < 3) {
            val counts = items.groupingBy { it.id }.eachCount()
            for (item in products) {
                if (item.id.isBlank() || counts[item.id] != 1 || item.id !in detailIds || item.id in attemptedDetails) continue
                if (item.offers.isEmpty() || item.offers.any { it.source == LISTING_SOURCE }) {
                    add(NextStep.Details(item.id))
                }
            }
        }
        if (attempted.size < 6) {
            for (item in remainingOptions(products)) {
                val previous = tried[item.id].orEmpty()
                if (previous.size >= 3) continue
                val known = previous.mapTo(mutableSetOf(), ::optionIdentity)
                item.offers.filter { it.source == DEVICE_SOURCE }.mapTo(known) { optionIdentity(it.spec) }
                selection?.let { known.add(optionIdentity(it)) }
                for (option in item.options) {
                    if (selection != null && containsOption(selection, option)) continue
                    if (shareable(option) && known.add(optionIdentity(option))) add(NextStep.Inspect(Recheck(item.id, option)))
                }
            }
        }
        // Cover every requested platform once, including when the user picked just one.
        if (pending.isEmpty()) add(NextStep.Compare)
    }.mapIndexed { i, step -> "${turn}a$i" to step }.toMap()

    val readyToCompare get() = choices.values.singleOrNull() == NextStep.Compare

    fun actionSchema() = json("type" to "string", "enum" to JSONArray(choices.keys.toList()))

    fun resolve(ref: String): NextStep = choices[ref]
        ?: throw IOException("GPT 的指令不在本轮可执行范围，已停止查价。")

    fun payload(input: JSONObject): JSONObject {
        val actions = choices.map { (ref, step) ->
            val row = json("ref" to ref)
            when (step) {
                is NextStep.Search -> row.put("操作", "搜索").put("平台", step.platform)
                is NextStep.Details -> row.put("操作", "详情").put("商品编号", step.id)
                is NextStep.Inspect -> {
                    row.put("操作", "补查").put("商品编号", step.check.id).put("规格", step.check.option)
                    if (variantPage) gramsInOption(step.check.option)?.let { row.put("选项净重克", it) }
                }
                NextStep.Compare -> row.put("操作", if (live) "结束本页核对" else "比较")
            }
            row
        }
        val rows = products.map { item ->
            val (clues, checked) = item.offers.partition { it.source == LISTING_SOURCE }
            val row = json("商品编号" to item.id, "平台" to item.platform, "商品" to item.title, "店铺" to item.shop,
                "已查报价" to JSONArray(checked.map { it.observation() }))
            if (variantPage) {
                row.put("已尝试规格", JSONArray(tried[item.id].orEmpty().filter {
                    optionLabel(it) && shareable(it)
                }))
                selection?.let { row.put("当前选中项", it) }
            }
            if (clues.isNotEmpty() || item.id in detailIds) {
                row.put("列表线索", JSONArray(clues.map { it.observation() }.ifEmpty {
                    listOf(json("列表标价" to "未知", "标题标注规格" to "未知"))
                }))
            }
            row
        }
        if (live) input.put("页面类型", if (variantPage) "规格选择" else "商品列表")
        if (variantPage) input.put("本平台仍需切换核价", requireVariantSwitch)
        return input.put("决策范围", if (live) "当前页面" else "全程")
            .put("已搜索平台", JSONArray(visited)).put("商品列表", JSONArray(rows))
            .put("可选操作", JSONArray(actions))
    }
}
