package cn.bijia.app.shop

import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo as Node
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** One user-initiated foreground pass on one package. All control mutations run on Main. */
internal class Scan(
    private val service: ShopService,
    val job: Job,
    private val platform: String,
    private val pkg: String,
    private val query: String,
    private val depth: String,
    private val allowCart: Boolean,
    private val status: suspend (String) -> Unit,
    private val accept: suspend (Capture) -> Unit
) {
    private val strip = ShopStrip(service) { control(it, notify = true) }
    @Volatile private var paused = false
    @Volatile private var manual = false
    @Volatile private var reading = false
    private var hidden = false
    private var relaunch = false
    private var busy = false
    private var message = "正在打开商城"
    private var lastAction = SystemClock.elapsedRealtime()
    private val handler = Handler(Looper.getMainLooper())
    private val endPause = Runnable { if (paused && job.isActive) control("stop", notify = true) }
    private val window = ShopWindow(service, pkg, query, allowCart) { job.isActive && !paused && !manual }
    private val readOnly = ShopWindow(service, pkg, query, false) { job.isActive && !paused && manual && reading }
    var skipped = false
        private set
    var count = 0
        private set

    private fun update() = strip.update(platform, message, manual, paused, busy, hidden)
    fun dismiss() {
        handler.removeCallbacks(endPause)
        strip.dismiss()
    }

    fun control(name: String, notify: Boolean) {
        if (!job.isActive) return
        lastAction = SystemClock.elapsedRealtime()
        when (name) {
            "pause" -> paused = true
            "resume" -> {
                relaunch = hidden || (!notify && paused)
                hidden = false
                paused = false
            }
            "manual" -> {
                manual = true
                message = "手动打开目标页后点读取"
            }
            "read" -> if (!busy && manual && !paused) reading = true
            "back" -> {
                paused = true
                hidden = ShopBridge.returnToApp()
            }
            "next" -> {
                skipped = true
                job.cancel()
            }
            "stop" -> job.cancel()
        }
        // The model callback can be awaiting its own pause gate. Run the watchdog
        // independently of that callback so a paused session cannot live forever.
        handler.removeCallbacks(endPause)
        if (paused && job.isActive) handler.postDelayed(endPause, 180_000L)
        update()
        if (notify && name in setOf("pause", "resume", "stop", "back")) ShopBridge.onControl?.invoke(name)
    }

    private suspend fun note(text: String) {
        message = text
        update()
        status(text)
    }

    private suspend fun checkState(automatic: Boolean = true) {
        job.ensureActive()
        while (paused) delay(180)
        if (relaunch) {
            relaunch = false
            service.bringForward(pkg)
            delay(750)
        }
        if (automatic && manual) throw NeedsManual("手动打开目标页后点读取")
    }

    private suspend fun inspect(automatic: Boolean = true): ShopWindow.Page? {
        checkState(automatic)
        val page = withContext(Dispatchers.IO) { (if (automatic) window else readOnly).inspect() }
        checkState(automatic)
        return page
    }

    private suspend fun find(tries: Int, matches: (ShopWindow.Page) -> Boolean): ShopWindow.Page? {
        repeat(tries) {
            val page = inspect()
            if (page != null && matches(page)) return page
            delay(330)
        }
        return null
    }

    private suspend fun capture(page: ShopWindow.Page, automatic: Boolean = true) {
        checkState(automatic)
        busy = true
        try {
            note("正在读取${page.stage ?: "当前页面"}")
            val source = if (automatic) window else readOnly
            val data = withContext(Dispatchers.IO) { source.capture(platform, page) }
                ?: throw NeedsManual("页面不稳定，请停在商品页后点读取")
            checkState(automatic)
            note("正在分析${data.stage} · 第 ${count + 1} 页")
            checkState(automatic)
            accept(data)
            count++
            checkState(automatic)
        } finally {
            busy = false
            update()
        }
    }

    suspend fun run() {
        check(runCatching { strip.show() }.isSuccess) { "无法显示核价控制条，请检查无障碍设置" }
        update()
        try {
            note("正在搜索 ${query.take(25)}")
            checkState()
            check(service.launchSearch(pkg, query)) { "无法打开商城，请检查是否安装在同一用户空间" }
            delay(1200)
            val initial = find(18) { isResult(it) || it.input != null || searchBox(it) != null }
                ?: throw NeedsManual("请在$platform 搜索「${query.take(18)}」，再点读取")
            val first = if (isResult(initial)) initial else search(initial)
            collect(first)
        } catch (request: NeedsManual) {
            manualLoop(request.why)
        }
        check(count > 0) { "未取得有效商品页面，可用商品截图补充" }
    }

    private fun isResult(page: ShopWindow.Page) = page.stage == "搜索结果" &&
        (page.matching(query) || page.items.any { it.search && ShopRules.norm(it.label) == ShopRules.norm(query) })

    private fun searchBox(page: ShopWindow.Page) =
        page.button { it.label in ShopRules.submitSearch } ?:
            page.button { it.search && it.label.length < 40 && !it.node.isEditable }

    private suspend fun search(initial: ShopWindow.Page): ShopWindow.Page {
        val manualSearch = "请手动搜索「${query.take(18)}」后点读取"
        if (initial.stage in setOf("确认订单", "购物车", "规格选择")) throw NeedsManual(manualSearch)
        if (initial.input == null && !initial.click(searchBox(initial), Tap.SEARCH)) throw NeedsManual(manualSearch)
        val page = find(10) { it.input != null } ?: throw NeedsManual(manualSearch)
        if (!page.act(page.input, Node.ACTION_SET_TEXT, query)) throw NeedsManual(manualSearch)
        delay(390)
        val ready = find(6) { it.input?.label == query } ?: throw NeedsManual(manualSearch)
        val go = ready.button { it.label in ShopRules.submitSearch }
        val submitted = if (go != null) ready.click(go, Tap.SUBMIT_SEARCH)
            else ready.act(ready.input, Node.AccessibilityAction.ACTION_IME_ENTER.id, query)
        if (!submitted) throw NeedsManual(manualSearch)
        delay(900)
        return find(18, ::isResult) ?: throw NeedsManual("请确认搜索结果，停稳后点读取")
    }

    private suspend fun collect(first: ShopWindow.Page) {
        var page = first
        val limit = when (depth) { "快速" -> 1; "深度" -> 3; else -> 2 }
        for (index in 1..limit) {
            capture(page)
            if (index == limit) break
            val current = inspect()?.takeIf { isResult(it) } ?: break
            if (!current.act(current.scrollTarget(), Node.ACTION_SCROLL_FORWARD)) break
            delay(950)
            page = find(5) { isResult(it) && it.text != current.text } ?: break
        }
        if (depth == "快速" && !allowCart) return

        val current = inspect()?.takeIf { isResult(it) }
        if (current == null || !current.click(current.product(query), Tap.PRODUCT)) {
            if (allowCart) throw NeedsManual("未锁定同款，请打开目标商品后点读取")
            return
        }
        delay(950)
        val detail = find(12) { it.stage == "商品详情" && it.matching(query) }
            ?: throw NeedsManual("请确认同款商品后点读取")
        capture(detail)
        if (allowCart) verify()
    }

    // Every mutation requires the optional per-run grant, a title match and a unique literal
    // control. No generic confirmation, purchase, payment, or order-submission action exists.
    private suspend fun verify() {
        if (!allowCart) return
        val manualPrice = "请手动核对规格，在订单确认页点读取，勿提交"
        var detail = inspect()?.takeIf { it.stage == "商品详情" && it.matching(query) }
            ?: throw NeedsManual(manualPrice)
        if (!ShopRules.externalCost.containsMatchIn(detail.text)) {
            val coupon = detail.button { it.direct && it.label in ShopRules.freeCoupon }
            if (coupon != null && detail.click(coupon, Tap.COUPON)) {
                note("已点免费领券，正在检查商品页")
                delay(900)
                detail = inspect()?.takeIf { it.stage == "商品详情" && it.matching(query) }
                    ?: throw NeedsManual(manualPrice)
            }
        }
        val picker = detail.button { it.direct && it.label in ShopRules.skuOpen }
        if (picker != null && detail.click(picker, Tap.SPEC)) delay(750)
        var page = inspect() ?: throw NeedsManual(manualPrice)
        if (page.stage == "规格选择") {
            val terms = query.split(Regex("""[\s,，、;/；]+""")).map(ShopRules::norm).filter { it.length >= 2 }.toSet()
            // Only literal SKU option labels explicitly present in the search request.
            for (term in terms) {
                val option = page.button { it.direct && !it.node.isSelected &&
                    ShopRules.norm(it.label) == term && !ShopRules.externalCost.containsMatchIn(it.label) &&
                    Regex("sku|spec|option|attr|variant", RegexOption.IGNORE_CASE).containsMatchIn(it.id) }
                if (option != null && page.click(option, Tap.OPTION)) {
                    delay(450)
                    page = inspect()?.takeIf { it.stage == "规格选择" } ?: throw NeedsManual(manualPrice)
                }
            }
            capture(page)
            page = inspect() ?: throw NeedsManual(manualPrice)
        }
        val specified = page.items.any { item -> ShopRules.selectedSpec(item.label, query) }
        if (page.stage !in setOf("商品详情", "规格选择") || !specified ||
            !page.matching(query) || ShopRules.externalCost.containsMatchIn(page.text)) throw NeedsManual(manualPrice)
        val add = page.button { it.direct && it.label in ShopRules.addToCart }
        if (add == null || !page.click(add, Tap.ADD)) throw NeedsManual(manualPrice)
        note("已点加购，正在核对购物车")
        delay(850)
        val next = inspect() ?: throw NeedsManual(manualPrice)
        if (next.stage == "商品详情" && next.matching(query)) {
            val cart = next.button { it.label == "购物车" || it.label == "去购物车" }
            if (cart != null && next.click(cart, Tap.CART)) delay(850)
        }
        val cart = find(5) { it.stage == "购物车" && it.matching(query) }
            ?: throw NeedsManual(manualPrice)
        // Do not change existing cart selections. The only checkout route is a single
        // selected, matching item with an explicit “去结算(1)” action.
        val selected = cart.items.filter { it.node.isCheckable && it.node.isChecked }
        val row = selected.singleOrNull()?.parent?.descendants().orEmpty()
        if (row.count { it.node.isCheckable } != 1 || row.none { ShopRules.matches(it.label, query) } ||
            ShopRules.externalCost.containsMatchIn(cart.text)) throw NeedsManual(manualPrice)
        val go = cart.button { it.direct && ShopRules.settleOne.matches(it.label) }
        if (go == null || !cart.click(go, Tap.CHECKOUT)) throw NeedsManual(manualPrice)
        delay(950)
        val confirmation = find(10) { it.stage == "确认订单" && it.matching(query) }
            ?: throw NeedsManual(manualPrice)
        capture(confirmation)
        // Terminal state. Never interact with ANY control on the confirmation page.
    }

    private suspend fun manualLoop(reason: String) {
        manual = true
        lastAction = SystemClock.elapsedRealtime()
        note(reason)
        val timeout = if (count == 0) 70L else 45L
        var previous = -1L
        while (true) {
            checkState(automatic = false)
            val left = timeout - (SystemClock.elapsedRealtime() - lastAction) / 1000
            if (left <= 0) return
            if (left != previous) {
                strip.update(platform, "${left}s · $message", true, paused, busy, hidden)
                previous = left
            }
            if (!reading) { delay(200); continue }
            try {
                val page = inspect(automatic = false)
                if (page == null) throw NeedsManual("请停在$platform 商品页后点读取")
                if (page.stage == null) throw NeedsManual("无法识别此页，可换商品页或回助手发送截图")
                capture(page, automatic = false)
                note("已采集 $count 页，可继续读取或点完成")
            } catch (request: NeedsManual) {
                note(request.why)
            } finally {
                lastAction = SystemClock.elapsedRealtime()
                reading = false
            }
        }
    }
}
