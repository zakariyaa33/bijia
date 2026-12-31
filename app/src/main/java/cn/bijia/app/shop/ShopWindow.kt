package cn.bijia.app.shop

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo as Node
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import kotlin.coroutines.resume

internal class NeedsManual(val why: String) : RuntimeException(why)

private fun Node.label(): String = text?.toString()?.trim().orEmpty().ifBlank {
    contentDescription?.toString()?.trim().orEmpty()
}.take(260)

internal class Widget(val node: Node, val label: String, val parent: Widget?) {
    val id = node.viewIdResourceName.orEmpty().substringAfterLast('/')
    val search = ShopRules.searchHint.containsMatchIn("$id ${node.hintText} ${node.contentDescription} $label")
    val blocked = (!node.isEditable && (node.text?.length ?: 0) > 260) ||
        (label.isEmpty() && !node.isEditable && ShopRules.sensitive(node.text?.toString().orEmpty())) ||
        ShopRules.unsafeControl("$label $id ${node.contentDescription}")
    val direct = node.isClickable && !node.isEditable && !blocked
    val children = mutableListOf<Widget>()

    fun descendants(): List<Widget> = buildList {
        fun appendChildren(item: Widget) {
            for (child in item.children) {
                add(child)
                appendChildren(child)
            }
        }
        appendChildren(this@Widget)
    }

    // Only an explicit control, or an unambiguous, non-transactional wrapper immediately
    // around it. Never click a generic confirm button, or click by screen coordinates.
    fun target(product: Boolean = false): Widget? {
        if (blocked || node.isEditable) return null
        val candidate = if (direct) this else parent?.takeIf { it.direct } ?: return null
        val below = candidate.descendants()
        if (below.any { it.blocked || it.node.isEditable || it.node.isClickable }) return null
        if (!product && (below.any { it.label.isNotEmpty() && it.label != label } ||
                candidate.label.isNotEmpty() && candidate.label != label)) return null
        return candidate
    }
}

private val orderMarker=Regex("订单编号|收货人|收货地址|支付方式|实付款|查看物流")

internal fun passivePaymentNotice(node:Node,parent:Widget?,label:String):Boolean {
    val notice="确认收货后再付款"
    if(notice !in label || node.text?.toString()?.trim()!=label) return false
    val rest=label.replaceFirst(notice,"")
    return !ShopRules.sensitive(rest) && !ShopRules.terminal(rest) && !orderMarker.containsMatchIn(rest) &&
        node.className?.toString()=="android.widget.TextView" && node.isVisibleToUser &&
        !node.isPassword && !node.isEditable && !node.isClickable && !node.isLongClickable &&
        node.contentDescription.isNullOrEmpty() && node.childCount==0 &&
        parent!=null && !parent.node.isClickable && !parent.node.isEditable &&
        node.actionList.none { it.id==Node.ACTION_CLICK || it.id==Node.ACTION_LONG_CLICK }
}

internal class ShopWindow(
    private val service: ShopService,
    private val pkg: String,
    private val term: String,
    private val allowCart: Boolean,
    private val readRoot: () -> Node? = { service.rootInActiveWindow },
    private val active: () -> Boolean
) {
    private fun root(): Node? {
        if (!active() || service.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) return null
        return readRoot()?.takeIf { it.packageName?.toString() == pkg }
    }

    inner class Page(val items: List<Widget>, val windowId: Int) {
        val text = items.filter { !it.node.isEditable }.map { it.label }
            .filter { it.isNotEmpty() }.joinToString("\n")
        val stage = ShopRules.stage(text)
        val input get() = items.singleOrNull { it.node.isEditable && it.search && !it.blocked }

        fun matching(query: String) = items.any { !it.node.isEditable && ShopRules.matches(it.label, query) }

        fun button(condition: (Widget) -> Boolean) = items.asSequence().filter(condition)
            .mapNotNull { it.target() }.distinct().singleOrNull()

        fun product(query: String): Widget? {
            if (stage != "搜索结果") return null
            return items.asSequence()
                .filter { it.label.length >= 5 && !it.search && ShopRules.matches(it.label, query) }
                .mapNotNull { it.target(product = true) }
                .firstOrNull { view ->
                    val labels = listOf(view.label) + view.descendants().map { it.label }
                    ShopRules.price.containsMatchIn(labels.joinToString("")) &&
                        labels.none { it in ShopRules.addToCart || it.contains("领券") }
                }
        }

        fun scrollTarget(): Widget? = items.filter { item ->
            item.node.isScrollable && !item.node.isEditable &&
                item.node.actionList.any { it.id == Node.ACTION_SCROLL_FORWARD }
        }.maxByOrNull {
            val r = Rect()
            it.node.getBoundsInScreen(r)
            r.width() * r.height()
        }

        // Check the current foreground window and the exact node immediately before each action.
        // In particular, never reuse a list row after a network/model request.
        suspend fun click(widget: Widget?, tap: Tap) = act(widget, Node.ACTION_CLICK, tap = tap)

        suspend fun act(widget: Widget?, action: Int, query: String? = null, tap: Tap? = null): Boolean =
            withContext(Dispatchers.IO) {
                if (widget == null || !active()) return@withContext false
                val now = inspect() ?: return@withContext false
                if (now.windowId != windowId || now.stage != stage || ShopRules.terminal(now.text) ||
                    (tap != null && tap !in setOf(Tap.SEARCH, Tap.SUBMIT_SEARCH, Tap.PRODUCT) && now.text != text)
                ) return@withContext false
                val live = now.items.singleOrNull {
                    it.node == widget.node && it.id == widget.id && it.label == widget.label
                } ?: return@withContext false
                now.perform(live, action, query, tap)
            }

        private fun perform(widget: Widget, action: Int, query: String?, tap: Tap?): Boolean {
            if (!active() || root()?.windowId != windowId) return false
            val node = widget.node
            if (!node.refresh() || node.packageName?.toString() != pkg || node.windowId != windowId ||
                node.isPassword || !node.isEnabled || !node.isVisibleToUser || widget.label != node.label() ||
                widget.id != node.viewIdResourceName.orEmpty().substringAfterLast('/') ||
                ShopRules.unsafeControl("${node.label()} ${node.contentDescription} ${widget.id}")) return false
            val args = when (action) {
                Node.ACTION_CLICK -> {
                    if (!widget.direct || !node.isClickable || node.isEditable) return false
                    val children = widget.descendants()
                    if (tap == null || children.any { it.blocked || it.node.isEditable || it.node.isClickable }) return false
                    val labels = (listOf(widget.label) + children.map { it.label }).filter { it.isNotEmpty() }.distinct()
                    val label = if (tap == Tap.PRODUCT) labels.joinToString(" ") else labels.singleOrNull() ?: return false
                    if (!ShopRules.canTap(tap, label, widget.id, text, term, allowCart)) return false
                    null
                }
                Node.ACTION_SET_TEXT -> {
                    if (!widget.search || query != term || !node.isEditable || stage in setOf("购物车", "规格选择")) return false
                    Bundle().apply { putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query) }
                }
                Node.AccessibilityAction.ACTION_IME_ENTER.id -> {
                    if (!widget.search || query != term || !node.isEditable || !node.isFocused || node.text?.toString() != query ||
                        node.actionList.none { it.id == action }) return false
                    null
                }
                Node.ACTION_SCROLL_FORWARD -> if (node.isScrollable && stage == "搜索结果") null else return false
                else -> return false
            }
            return active() && node.performAction(action, args)
        }
    }

    // Only visible nodes of the explicitly requested shop participate in a capture.
    // No clipboard, notification, password field or other app's window is ever read.
    fun inspect(openedProduct:String?=null): Page? {
        val root = root() ?: return null
        val items = mutableListOf<Widget>()
        var paymentNotice=false
        // Charge every requested slot before the Binder call, including missing
        // children and nodes rejected for belonging to a different window.
        // JD's search page includes the entire suggestion feed in its node tree.
        var remaining = if (pkg == "com.jingdong.app.mall") 2047 else 619 // plus the root
        val seen = hashSetOf<Node>()
        fun visit(node: Node, parent: Widget?, depth: Int) {
            if (!active() || node.packageName?.toString() != pkg || node.windowId != root.windowId) return
            if (depth > 48 || !seen.add(node)) throw NeedsManual("页面过于复杂，请改用商品截图")
            if (node.isPassword) throw NeedsManual("请自行完成验证，返回商品页后点读取")
            val visible = node.isVisibleToUser
            val editable = node.isEditable
            val hint = "${node.hintText} ${node.viewIdResourceName} ${node.contentDescription}"
            val readable = visible && (!editable || ShopRules.searchHint.containsMatchIn(hint))
            var label = if (readable) node.label() else ""
            // Suppress the non-interactive pay-later explanation on a validated
            // product only. Its widget remains blocked, including for parent taps.
            if(!openedProduct.isNullOrBlank() && pkg==ShopRules.packages["拼多多"] &&
                passivePaymentNotice(node,parent,label) && !ShopRules.sensitive(hint)) {
                paymentNotice=true
                label=""
            }
            if (visible && ShopRules.sensitive("$label $hint")) {
                throw NeedsManual("请自行完成验证，返回商品页后点读取")
            }
            val item = if (visible) Widget(node, label, parent).also {
                items.add(it)
                parent?.children?.add(it)
            } else null
            val children = node.childCount
            if (children > remaining) throw NeedsManual("页面过于复杂，请改用商品截图")
            remaining -= children
            for (idx in 0 until children) {
                if (!active()) return
                node.getChild(idx)?.let { visit(it, item, depth + 1) }
            }
        }
        visit(root, null, 0)
        if (!active() || items.isEmpty()) return null
        val page = Page(items, root.windowId)
        if(paymentNotice) {
            val matched=items.any { !it.node.isEditable && ShopRules.matchesDetail(it.label,openedProduct.orEmpty()) }
            val marker=orderMarker.find(page.text)?.value
            val detail=ShopRules.detail.containsMatchIn(page.text)
            if(!detail || ShopRules.terminal(page.text) || ShopRules.sensitive(page.text) ||
                page.stage in setOf("购物车","搜索结果") || marker!=null) {
                throw NeedsManual("无法确认商品详情，停止核价")
            }
            if(!matched) return null
        }
        if (ShopRules.sensitive(page.text)) throw NeedsManual("请自行完成验证，返回商品页后点读取")
        return page
    }

    // Never fall back to a whole-display screenshot: a foldable may show two different apps.
    suspend fun capture(platform: String, page: Page): Capture? {
        val stage = page.stage ?: return null
        if (!active()) return null
        val jpeg = if (Build.VERSION.SDK_INT >= 34 && root()?.windowId == page.windowId) {
            withTimeoutOrNull(3000) {
                suspendCancellableCoroutine<ByteArray?> { continuation ->
                    val executor = Executor { task -> Dispatchers.Default.dispatch(continuation.context, task) }
                    val callback = object : AccessibilityService.TakeScreenshotCallback {
                        override fun onFailure(errorCode: Int) {
                            if (continuation.isActive) continuation.resume(null)
                        }
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val bytes = runCatching {
                                result.hardwareBuffer.use { buffer ->
                                    if (!active() || !continuation.isActive) return@use null
                                    val source = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return@use null
                                    try { encode(source) } finally { source.recycle() }
                                }
                            }.getOrNull()
                            if (continuation.isActive) continuation.resume(bytes)
                        }
                    }
                    try { service.takeScreenshotOfWindow(page.windowId, executor, callback) }
                    catch (_: SecurityException) { continuation.resume(null) }
                }
            }
        } else null
        val current = withContext(Dispatchers.IO) { inspect() }
        if (current == null || current.windowId != page.windowId || current.stage != stage) return null
        if (!active()) return null
        // A carousel, countdown or split-screen resize may have changed the page. Keep
        // node evidence but never associate an unstable screenshot with a verified price.
        val stable = current.text == page.text
        return Capture(platform, ShopRules.clean(page.text).take(6000), jpeg.takeIf { stable }, stage)
    }

    private fun encode(source: Bitmap): ByteArray? {
        val ratio = (1640f / maxOf(source.width, source.height)).coerceAtMost(1f)
        val copy = source.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        try {
            val scaled = Bitmap.createScaledBitmap(copy, (copy.width * ratio).toInt().coerceAtLeast(1),
                (copy.height * ratio).toInt().coerceAtLeast(1), true)
            try {
                val out = ByteArrayOutputStream()
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 84, out)) return null
                return out.toByteArray()
            } finally { if (scaled !== copy) scaled.recycle() }
        } finally { copy.recycle() }
    }
}
