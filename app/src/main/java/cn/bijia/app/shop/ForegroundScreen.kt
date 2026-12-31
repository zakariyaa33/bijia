package cn.bijia.app.shop

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo
import cn.bijia.app.device.Screen
import cn.bijia.app.device.ScreenInterrupted
import cn.bijia.app.device.VScreenElement
import cn.bijia.app.device.VScreenFrame
import cn.bijia.app.device.allowedTarget
import cn.bijia.app.device.cardLeads
import cn.bijia.app.device.detailPrice
import cn.bijia.app.device.fail
import cn.bijia.app.device.guard
import cn.bijia.app.device.leadTitle
import cn.bijia.app.device.visualGrid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.Semaphore
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume

private fun Node.bounds() = Rect().also { getBoundsInScreen(it) }
private fun Widget.same(other: Widget?) = other != null && node == other.node && id == other.id &&
    node.windowId == other.node.windowId && node.packageName == other.node.packageName
private fun changed(): Nothing = fail("商城窗口或控件已改变，已停止操作")
private val searchFieldId = Regex("keyword|query|search|搜一下|搜全网", RegexOption.IGNORE_CASE)
private val submitId = Regex("(?i)(?:btn_?)?(?:search_?submit|submit_?search)(?:_?(?:btn|button))?")
private val nonProductId = Regex("cart|coupon|share|follow|collect|favorite|join|order|checkout|sku|chat|shop_?link|video|taolive|live_?room|(?:^|_)live(?:_|$)",RegexOption.IGNORE_CASE)
private val nonProductLink = Regex("直播|看播|开播|主播|视频|进店|店铺首页|进入店铺|进入会场|去会场|进入专场|逛逛|点击观看")
private val detailBar = Regex("加入购物[车袋]|立即购买|领券购买|单独购买|发起拼单|立即拼单|参与拼单|去拼单")
private val carousel = Regex("Horizontal|Pager|Gallery|Carousel|Banner|Swiper",RegexOption.IGNORE_CASE)

private fun Node.nextDetailPage():Int? {
    val actions=actionList.map { it.id }
    val down=Node.AccessibilityAction.ACTION_SCROLL_DOWN.id
    if(down in actions) return down
    if(Node.AccessibilityAction.ACTION_SCROLL_LEFT.id in actions || Node.AccessibilityAction.ACTION_SCROLL_RIGHT.id in actions)
        return null
    return Node.ACTION_SCROLL_FORWARD.takeIf { it in actions }
}

// A few search buttons contain "submit" in their view id. Only allow this exact exception
// on a literal search button. Never exempt a transaction or a generic submit control.
private fun Widget.blockedAction(): Boolean {
    val description = node.contentDescription?.toString().orEmpty()
    val searchButton = label in ShopRules.submitSearch && submitId.matches(id) &&
        (description.isBlank() || description in ShopRules.submitSearch)
    return (blocked && !searchButton) || ShopRules.unsafeControl(node.hintText?.toString().orEmpty()) ||
        !allowedTarget(VScreenElement(0, label, 0, 0, false)) ||
        !allowedTarget(VScreenElement(0, description, 0, 0, false))
}

private fun Widget.productSearchBar(): Boolean {
    if (node.packageName != "com.xunmeng.pinduoduo" || !node.isClickable || label.isNotBlank()) return false
    val camera = children.singleOrNull { it.label == "拍照搜索" && it.node.isClickable } ?: return false
    val box = node.bounds()
    return children.size == 2 && box.width() > 3 * box.height() &&
        camera.node.bounds().centerX() > box.left + box.width() * .75 &&
        children.any { !it.node.isClickable && it.label.isNotBlank() && !it.blockedAction() }
}

private fun Widget.clickTarget(rows: MutableMap<Widget, Boolean>? = null): Widget? {
    if (node.isEditable || blockedAction()) return null
    // A nested label may belong to a clickable row. Don't cross another control or
    // dispatch to an ambiguous container containing a second button or a payment action.
    val row = generateSequence(this) { it.parent }.take(4).firstOrNull { it.node.isClickable } ?: return null
    // Several labels can have the same clickable parent. Cache only while projecting
    // this one snapshot. Dispatch still checks both old and fresh controls in full.
    val safe = rows?.get(row) ?: (row.node.isEnabled && !row.node.isEditable && !row.blockedAction() &&
        row.descendants().none { it.node.isEditable || it.blockedAction() ||
            (it.node.isClickable && !row.search && !row.productSearchBar()) }).also { rows?.put(row, it) }
    return row.takeIf { safe }
}

private fun Widget.productControl() = !node.isEditable && node.isEnabled && !ShopRules.searchHint.containsMatchIn(label) && !blockedAction() &&
    !nonProductLink.containsMatchIn("$label ${node.contentDescription} ${node.hintText}") &&
    !nonProductId.containsMatchIn(id) && allowedTarget(VScreenElement(0,id,0,0,false))

// The only permitted gesture area is the centre of the visible square product image.
internal fun productPhoto(tile:Rect,bounds:Rect):Rect {
    val area=Rect(tile.left,tile.top,tile.right,tile.top+tile.width())
    if(tile.isEmpty || tile.height()<=tile.width() ||
        !area.intersect(bounds.left,bounds.top+bounds.height()/5,bounds.right,bounds.bottom-bounds.height()/10) ||
        area.height()<tile.width()/3 || area.width()<tile.width()*3/4) fail("可见商品图片区域过小")
    area.inset(area.width()/4,area.height()/4)
    return area
}

internal data class DetailSwipe(val x:Int,val startY:Int,val endY:Int)

@Suppress("DEPRECATION")
private fun unchangedPhoto(frame:VScreenFrame,jpeg:ByteArray,area:Rect):Boolean {
    fun region(bytes:ByteArray):Bitmap? {
        val decoder=BitmapRegionDecoder.newInstance(bytes,0,bytes.size,false) ?: return null
        return try {
            val crop=Rect(area.left*decoder.width/frame.width,area.top*decoder.height/frame.height,
                area.right*decoder.width/frame.width,area.bottom*decoder.height/frame.height)
            if(crop.isEmpty) null else decoder.decodeRegion(crop,null)
        } finally { decoder.recycle() }
    }
    val before=region(frame.jpeg) ?: return false
    return try {
        val after=region(jpeg) ?: return false
        try { before.sameAs(after) } finally { after.recycle() }
    } finally { before.recycle() }
}

internal class ForegroundPage(
    val page: ShopWindow.Page, val bounds: Rect, pkg: String, private val field: Widget?, private val written: Boolean
) {
    private val height = bounds.height()
    private fun top(w: Widget) = w.node.bounds().centerY() - bounds.top < height * 0.4
    private val rows = mutableMapOf<Widget, Boolean>()
    // Group descendants only within a single result item. Nested price badges and
    // store links often have their own click actions, unrelated to the product row.
    private val cards = mutableMapOf<Widget, Int>()
    private fun cardId(w: Widget): Int {
        if (page.stage != "搜索结果") return 0
        val card = generateSequence(w) { it.parent }.takeWhile { !it.node.isScrollable }
            .firstOrNull { item ->
                val box = item.node.bounds()
                (item.node.collectionItemInfo != null || item.parent?.node?.isScrollable == true ||
                    item.node.isClickable) && box.width() >= bounds.width() / 3 &&
                    box.height() in height / 12..height * 3 / 4
            } ?: return 0
        return cards.getOrPut(card) { cards.size + 1 }
    }
    private val onlyTopField = page.items.singleOrNull { it.node.isEditable && top(it) }
    private val submit = page.items.singleOrNull { !it.node.isEditable && it.label in ShopRules.submitSearch &&
        top(it) && it.clickTarget(rows) != null }?.node?.bounds()

    private fun element(index: Int, w: Widget): VScreenElement? {
        val node = w.node
        val rect = node.bounds()
        if (rect.isEmpty || !bounds.contains(rect.centerX(), rect.centerY())) return null
        val editable = node.isEditable
        val known = w.same(field)
        val hint = node.hintText?.toString().orEmpty()
        if(w.label=="搜索栏" && w.children.any { it.label==w.label && it.node.bounds()==rect && it.clickTarget(rows)!=null }) return null
        val productBar = top(w) && w.productSearchBar()
        val search = top(w) && (productBar || w.search || searchFieldId.containsMatchIn(w.id) ||
            searchFieldId.containsMatchIn(hint))
        if (!editable && w.label.isBlank() && !search) return null
        val target = if (editable) null else w.clickTarget(rows)
        val label = when {
            editable -> {
                val besideSubmit = submit != null && rect.centerY() in submit.top..submit.bottom &&
                    w === onlyTopField
                // JD draws the search hint on top of the input in a sibling view.
                val placeholder = w === onlyTopField && node.isFocused && submit != null &&
                    node.packageName=="com.jingdong.app.mall" &&
                    w.parent?.children?.any { !it.node.isEditable && !it.node.isClickable &&
                        (it.label.startsWith("搜索") || page.items.any { tag -> tag.label=="搜索历史" }) &&
                        rect.contains(it.node.bounds().centerX(),it.node.bounds().centerY()) } == true
                if (!node.isEnabled || w.blockedAction() || !top(w) ||
                    !(known || search || besideSubmit || placeholder)) return null
                // Some shops clear the hint and description after typing. Only actual text
                // read back from the same input counts, never a placeholder or our query.
                if (known && written) {
                    if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
                } else if (page.stage == "搜索结果" && !node.isShowingHintText && w.label.isNotBlank()) w.label
                else "搜索"
            }
            productBar && target != null -> "搜索栏"
            search && target != null && !ShopRules.searchHint.containsMatchIn(w.label) ->
                "搜索 " + w.label.ifBlank { hint }
            else -> w.label
        }.trim()
        if (label.isEmpty() && !editable) return null
        return VScreenElement(index + 1, label, rect.centerX() - bounds.left, rect.centerY() - bounds.top,
            editable || target != null, editable, node.isFocused, "accessibility",
            cardId(w), rect.left - bounds.left, rect.top - bounds.top, rect.right - bounds.left, rect.bottom - bounds.top,
            selected=node.isSelected || (node.isCheckable && node.isChecked))
    }

    val frame = VScreenFrame(pkg, bounds.width(), height, page.items.mapIndexedNotNull(::element))
        .also { it.guard(pkg) }

    fun widget(n: Int): Widget {
        val element = frame.elements.singleOrNull { it.n == n } ?: changed()
        if (!element.clickable || !allowedTarget(element)) changed()
        return page.items[n - 1]
    }

    fun input(): Widget {
        val e = frame.elements.singleOrNull { it.editable && it.focused } ?: fail("请保持商品搜索框处于输入状态")
        return widget(e.n)
    }

    fun cardRows(card:Int) = frame.elements.filter {
        !it.editable && if(card>0) it.card==card else it.card==0 && it.n == -card
    }

    fun productButton(card:Int,term:String):Widget {
        if(page.stage!="搜索结果" || card==0) fail("当前页面不是商品搜索结果")
        val rows=cardRows(card)
        if(rows.isEmpty()) fail("当前列表已没有该商品卡")
        val container=if(card>0) cards.entries.singleOrNull { it.value==card }?.key ?: fail("无法确定商品卡归属")
            else page.items[rows.single().n-1]
        val children=container.descendants()
        if(!ShopRules.price.containsMatchIn(rows.joinToString(" ") { it.text })) fail("卡内缺少可复核的标价")
        val targets=rows.filter { it.clickable && it.y>height/10 && allowedTarget(it) && ShopRules.matches(it.text,term) }
            .mapNotNull { e ->
                val title=widget(e.n)
                val target=title.clickTarget() ?: return@mapNotNull null
                if(!title.productControl() || !target.productControl()) return@mapNotNull null
                if(card>0 && target!==container && target !in children) return@mapNotNull null
                if(card<0 && target!==title && target.descendants().any { it.label.isNotBlank() && it!==title }) return@mapNotNull null
                if(target.descendants().any { it.node.isClickable || it.blockedAction() }) return@mapNotNull null
                target
            }.distinct()
        if(targets.size>1) fail("商品标题有多个可点击入口")
        targets.singleOrNull()?.let { return it }
        val box=container.node.bounds()
        // JD exposes the product itself and the cart/store buttons as independent
        // accessibility actions. ACTION_CLICK on the row never targets a child.
        if(frame.app==ShopRules.packages["京东"] && card>0 && box.width()>box.height()*2 &&
            container.node.isClickable && container.productControl() && container.label.isBlank()) {
            val product=container.children.singleOrNull { !it.node.isClickable &&
                !it.node.isEditable && ShopRules.matches(it.label,term) && ShopRules.price.containsMatchIn(it.label) }
            if(product!=null && product.productControl() && box.contains(product.node.bounds()) &&
                product.node.bounds().width()>=box.width()*3/4 && product.node.bounds().height()>=box.height()*3/4 &&
                children.none { it.node.isEditable || it!==product && ShopRules.matches(it.label,term) }) return container
        }
        // A nested add-to-cart or coupon button invalidates the row as a whole.
        // Only an independent product image action can still open that product.
        val images=children.filter { image ->
            val r=image.node.bounds()
            image.node.className?.toString()?.endsWith("ImageView")==true &&
                image.node.isClickable && image.productControl() && image.clickTarget()===image &&
                (image.label in setOf("","商品主图","商品图片","商品图","主图") || ShopRules.matches(image.label,term)) &&
                r.width()>=bounds.width()/5 && r.height()>=bounds.width()/5 && box.contains(r)
        }
        if(images.size>1) fail("商品卡中有多个图片入口")
        return images.singleOrNull() ?: fail("商品卡没有可独立点击的安全标题或图片")
    }

    fun gridBounds(tile:Widget) = tile.node.bounds().apply { offset(-bounds.left,-bounds.top) }

    fun gridTiles() = page.items.filter { it.parent?.node?.className?.toString()?.endsWith("RecyclerView")==true }
        .filter { item ->
            val r=gridBounds(item)
            r.width() in frame.width*4/10..frame.width*6/10 && r.height()>r.width() &&
                r.bottom-maxOf(r.top+r.width(), (frame.height*.16).toInt())>=frame.height/16
        }

    // Some product pages render the amount in a graphic, so stage can be unknown.
    // Require both a matching product and a fixed action bar, never a feed or a SKU dialog.
    fun detailAnchors(term:String):List<VScreenElement> {
        if(page.stage !in setOf(null,"商品详情","当前页面") || frame.visualGrid(term) ||
            frame.elements.any { it.editable || it.text in setOf("直播中","直播间","马上上车","去结算") })
            fail("当前不是可翻页的商品详情")
        val title=frame.elements.filter { it.y in height/6..height*9/10 &&
            ShopRules.matchesDetail(it.text,term) && allowedTarget(it) }.maxByOrNull { it.text.length }
            ?: fail("未确认商品详情标题，已停止翻页")
        val bar=frame.elements.filter { it.y>=height*4/5 && detailBar.containsMatchIn(it.text) }
        if(bar.isEmpty()) fail("未确认商品详情底栏，已停止翻页")
        return (listOf(title)+bar).map { it.copy(n=0) }
    }

    fun detailScrollTarget(title:VScreenElement):Widget {
        val candidates=page.items.filter { w ->
            val node=w.node
            if(!node.isScrollable || !node.isEnabled || node.isEditable || w.blockedAction() ||
                carousel.containsMatchIn("${node.className} ${w.id}") || node.nextDetailPage()==null) return@filter false
            val r=node.bounds()
            r.intersect(bounds) && r.width()>=bounds.width()*7/10 && r.height()>height/2 &&
                r.height()>r.width() && r.contains(bounds.left+title.x,bounds.top+title.y)
        }
        return candidates.singleOrNull() ?: fail("未找到唯一可向下翻页的商品详情列表")
    }

    // Taobao's page-forward action skips the variant row. Start a short vertical
    // drag near the product title, with clearance from controls at both ends.
    fun detailSwipe(target:Widget,title:VScreenElement):DetailSwipe {
        val margin=bounds.width()/24
        val viewport=target.node.bounds()
        if(!viewport.intersect(bounds)) changed()
        viewport.inset(margin,margin)
        val starts=mutableListOf<Rect>()
        val buttons=mutableListOf<Rect>()
        val links=mutableListOf<Rect>()
        page.items.forEach { w ->
            if(w===target) return@forEach
            val r=w.node.bounds()
            if(r.isEmpty) return@forEach
            val button=w.node.className?.toString()?.endsWith("Button")==true
            val ids=nonProductId.findAll(w.id).map { it.value.lowercase() }.toSet()
            val unsafe=button || w.node.isEditable || w.blockedAction()
            // Taobao places a square, non-interactive media surface behind the
            // gallery buttons. Its video id alone need not exclude a drag END.
            // Check every overlaid control independently, even within this square.
            val media=!unsafe && !w.node.isClickable && ids==setOf("video") &&
                r.top==bounds.top && r.width()>=bounds.width()*9/10 &&
                r.height() in r.width()*9/10..r.width()*11/10 &&
                (w.label.isBlank() || w.label=="商品视频" || w.label=="商品图片")
            r.inset(-margin,-margin)
            when {
                media -> starts+=r
                unsafe || ids.isNotEmpty() -> buttons+=r
                w.node.isClickable -> links+=r
            }
        }
        val start=title.y.coerceIn(height*62/100,height*76/100)
        fun safe(x:Int,y:Int,end:Int)=viewport.contains(x,y) && viewport.contains(x,end) &&
            starts.none { it.contains(x,y) } && buttons.none { it.intersects(x,end,x+1,y+1) } &&
            links.none { it.contains(x,y) || it.contains(x,end) }
        val columns=listOf(32,64,24,72,42,56,12,86)
        for(distance in listOf(30,25,20,16)) for(dy in listOf(0,3,-3,6,-6)) {
            val y=bounds.top+start+height*dy/100
            val end=y-height*distance/100
            if(y>bounds.top+height*78/100 || end<bounds.top+height/4) continue
            for(percent in columns) {
                val x=bounds.left+bounds.width()*percent/100
                if(safe(x,y,end)) return DetailSwipe(x,y,end)
            }
        }
        // A clickable overlay may cover the whole gallery. End on the static title
        // instead, retaining double clearance above the fixed transaction bar.
        val end=bounds.top+title.y
        val bar=frame.elements.filter { it.y>=height*4/5 && detailBar.containsMatchIn(it.text) }
            .minOfOrNull { bounds.top+it.top } ?: changed()
        val limit=minOf(bounds.top+height*88/100,viewport.bottom-margin,bar-margin*2)
        if(title.clickable || end<bounds.top+height/4) fail("详情页没有可安全短滑的空白区域")
        for(distance in 30 downTo 16) {
            val y=end+height*distance/100
            if(y>limit) continue
            for(percent in columns) {
                val x=bounds.left+bounds.width()*percent/100
                if(x-bounds.left in title.left until title.right && safe(x,y,end)) return DetailSwipe(x,y,end)
            }
        }
        fail("详情页没有可安全短滑的空白区域")
    }
}

/** Opt in only on the very first shop visit of a request started inside this app. */
internal fun Screen.waitForLauncherOnce(): Screen {
    check(this is ForegroundScreen)
    return requireOwnWindow()
}

// A synchronous accessibility Binder call may outlive coroutine cancellation. Bound
// abandoned reads as well as the time spent waiting. Never dispatch an action here.
private val readerSlots = Semaphore(2)
internal suspend fun <T> readShopWindow(
    timeoutMs: Long = 6_000L, read: (active: () -> Boolean) -> T
): T {
    val result = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine<Result<T>> { caller ->
            Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                if (!caller.isActive) return@dispatch
                if (!readerSlots.tryAcquire()) {
                    caller.resume(Result.failure(ScreenInterrupted("商城无障碍服务仍未响应，已停止核价")))
                    return@dispatch
                }
                val value = try {
                    runCatching { read { caller.isActive } }
                } finally {
                    readerSlots.release()
                }
                if (caller.isActive) caller.resume(value)
            }
        }
    } ?: throw ScreenInterrupted("读取商城无障碍页面超时，已停止核价")
    return result.getOrThrow()
}

/** A visit has a single immutable window source. The secondary display never borrows foreground focus. */
internal abstract class NodeScreen : Screen {
    protected val owner = ShopBridge.begin(this)
    protected lateinit var pkg: String
        private set
    private var last: ForegroundPage? = null
    private var cardFrame: VScreenFrame? = null
    private var detailScrollAvailable=false
    private var openedProduct:String?=null
    private var field: Widget? = null
    private var query: String? = null

    protected abstract fun root(active: () -> Boolean): Node?
    protected abstract suspend fun openShop(): String?
    protected abstract suspend fun goBack(): Boolean
    protected open suspend fun tapProductImage(windowId:Int,tile:Rect):Boolean = false
    protected open suspend fun revealTaobaoSpecs(page:ForegroundPage,swipe:DetailSwipe):Boolean = false

    private suspend fun checkVisit() {
        currentCoroutineContext().ensureActive()
        if (!ShopBridge.current(this)) throw ScreenInterrupted("核价已停止，请检查无障碍服务")
    }

    protected suspend fun checkActive() {
        checkVisit()
        val unlocked = readShopWindow { active ->
            owner.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
                active() && owner.getSystemService(PowerManager::class.java)?.isInteractive == true
        }
        checkVisit()
        if (!unlocked)
            throw ScreenInterrupted("屏幕已关闭或锁定，已停止核价")
    }

    protected suspend fun readRoot(): Node? {
        checkActive()
        val node = readShopWindow { active -> root { active() && ShopBridge.current(this) } }
        checkVisit()
        return node
    }

    private suspend fun inspect(launchingFrom: String? = null): ForegroundPage? {
        checkActive()
        val page = readShopWindow { reading ->
            val active = { reading() && ShopBridge.current(this) }
            // Inspect the root we actually identified. A second fresh root is still
            // required after traversing the page and before each action.
            val first = root(active) ?: return@readShopWindow null
            if (!active()) return@readShopWindow null
            val front = first.packageName?.toString()
            if (front != pkg) {
                if (front != null && front != launchingFrom) leftShop()
                return@readShopWindow null
            }
            // A result list can replace a loading placeholder without a window transition.
            // Invalidate only this shop's subtree before reading back the submitted query.
            if (Build.VERSION.SDK_INT >= 33 && this is MallDisplayScreen && query!=null && active())
                owner.clearCachedSubtree(first)
            try {
                val snapshot=ShopWindow(owner, pkg, "", false, { first }, active).inspect(openedProduct)
                if (this is MallDisplayScreen && query!=null && snapshot!=null) {
                    val input=snapshot.items.singleOrNull { it.node.isEditable && it.same(field) }
                    if(input!=null && active()) {
                        val node=input.node
                        if(!node.refresh() || node.isPassword || !node.isVisibleToUser ||
                            node.windowId!=snapshot.windowId || node.packageName?.toString()!=pkg) return@readShopWindow null
                    }
                }
                snapshot
            } catch (e: NeedsManual) {
                fail(e.why)
            }
        } ?: return null
        val root = readRoot() ?: return null
        if (root.packageName?.toString() != pkg || root.windowId != page.windowId) return null
        if (ShopRules.terminal(page.text) || page.stage == "购物车") fail("遇到交易页面，已停止操作")
        val bounds = root.bounds()
        if (bounds.isEmpty) return null
        return ForegroundPage(page, bounds, pkg, field, query != null)
    }

    protected fun hasLaunched() = this::pkg.isInitialized

    final override suspend fun launch(pkg: String): VScreenFrame = withContext(Dispatchers.IO) {
        require(pkg in ShopRules.packages.values && !hasLaunched())
        this@NodeScreen.pkg = pkg
        checkActive()
        awaitPage(openShop(), launching = true)
    }

    protected open fun leftShop(): Nothing = throw ScreenInterrupted("已离开目标商城，核价已停止")

    private suspend fun awaitPage(launchingFrom: String? = null, launching: Boolean = false): VScreenFrame {
        last = null
        cardFrame = null
        val result = withTimeoutOrNull(if (launching) 12_000L else 3_000L) {
            var current: ForegroundPage?
            do {
                current = inspect(launchingFrom)
                if (current == null) delay(180)
            } while (current == null)
            current
        }
        if (result == null) {
            checkVisit()
            if(openedProduct!=null) fail("未取得目标商品的有效详情，已停止查看该商品")
            // Do not repeat the same potentially blocked IPC outside the deadline.
            throw ScreenInterrupted("等待商城无障碍页面超时，已停止核价")
        }
        last = result
        return result.frame
    }

    override suspend fun look() = withContext(Dispatchers.IO) { awaitPage() }

    // Re-read and match the exact window and accessibility node on the worker thread.
    // A model can refer to a menu number but cannot supply a node, gesture or command.
    private suspend fun act(block: suspend (ForegroundPage, ForegroundPage) -> Boolean): VScreenFrame =
        withContext(Dispatchers.IO) {
            val previous = last ?: changed()
            last = null
            val now = inspect() ?: leftShop()
            if (previous.page.windowId != now.page.windowId) fail("商城操作前窗口已切换")
            if (previous.bounds != now.bounds) fail("商城操作前窗口大小或位置已变")
            if (previous.page.stage != now.page.stage) fail("商城操作前页面类型已变")
            if (!block(previous, now)) fail("商城未响应无障碍操作，已停止本次访问")
            delay(350)
            awaitPage()
        }

    private suspend fun verifyWindow(page: ForegroundPage) {
        val root = readRoot() ?: leftShop()
        if (root.packageName?.toString() != pkg) leftShop()
        if (root.windowId != page.page.windowId || root.bounds() != page.bounds) changed()
    }

    private suspend fun perform(now: ForegroundPage, widget: Widget, action: Int, args: Bundle? = null): Boolean {
        val node = widget.node
        val before = node.bounds()
        val focused = node.isFocused
        val editable = node.isEditable
        val text = node.text?.toString()
        val description = node.contentDescription?.toString()
        val hint = node.hintText?.toString()
        verifyWindow(now)
        val refreshed = readShopWindow { active -> active() && ShopBridge.current(this) && node.refresh() }
        if (!refreshed || node.isPassword || !node.isEnabled || !node.isVisibleToUser ||
            node.packageName?.toString() != pkg || node.windowId != now.page.windowId ||
            node.viewIdResourceName.orEmpty().substringAfterLast('/') != widget.id || node.bounds() != before ||
            node.isFocused != focused || node.isEditable != editable || node.text?.toString() != text ||
            node.contentDescription?.toString() != description || node.hintText?.toString() != hint) changed()
        if (action == Node.ACTION_CLICK && !node.isClickable) changed()
        verifyWindow(now)
        checkVisit()
        return node.performAction(action, args)
    }

    private fun verifiedInput(now: ForegroundPage) {
        val input = now.input()
        if (query == null || !input.same(field) || input.node.isShowingHintText ||
            input.node.text?.toString() != query) fail("提交前无法确认商品搜索词")
    }

    override suspend fun tap(n: Int) = act { old, now ->
        val expected = old.widget(n)
        val live = now.page.items.singleOrNull { it.same(expected) } ?: changed()
        val number = now.page.items.indexOf(live) + 1
        val element = now.frame.elements.singleOrNull { it.n == number } ?: changed()
        if (element.copy(n = n) != old.frame.elements.single { it.n == n } || !allowedTarget(element)) changed()
        if (element.editable) {
            if (query != null) changed()
            field = live
            val action = if (live.node.isClickable) Node.ACTION_CLICK else Node.ACTION_FOCUS
            perform(now, live, action)
        } else {
            if (element.text in ShopRules.submitSearch && query != null) verifiedInput(now)
            val button = live.clickTarget() ?: changed()
            val previous = expected.clickTarget() ?: changed()
            if (!button.same(previous) || button.label != previous.label) changed()
            perform(now, button, Node.ACTION_CLICK)
        }
    }

    override suspend fun type(text: String) = act { old, now ->
        require(text.length in 1..100 && text.none(Char::isISOControl) && "://" !in text &&
            ShopRules.norm(text).isNotBlank() && !ShopRules.sensitive(text))
        val input = now.input()
        if (query != null || !input.same(old.input()) || field != null && !input.same(field)) changed()
        field = input
        query = text
        val args = Bundle().apply { putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        perform(now, input, Node.ACTION_SET_TEXT, args)
    }

    override suspend fun enter() = act { old, now ->
        verifiedInput(old)
        verifiedInput(now)
        perform(now, now.input(), Node.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    fun restoreGrid(frame:VScreenFrame,term:String) {
        if(this !is MallDisplayScreen || query!=null || frame!==last?.frame) changed()
        if(!frame.visualGrid(term) && (last?.page?.stage!="搜索结果" ||
            frame.elements.none { it.y<frame.height*.2 && ShopRules.norm(it.text)==ShopRules.norm(term) })) changed()
        query=term
    }

    override suspend fun readCards(frame: VScreenFrame): VScreenFrame = readGrid(frame,2)

    private suspend fun readGrid(frame: VScreenFrame, retries: Int): VScreenFrame {
        val prior=last ?: changed()
        if (this !is MallDisplayScreen || frame !== prior.frame || !frame.visualGrid(query)) changed()
        cardFrame=null
        val cards=prior.gridTiles().map(prior::gridBounds)
        if (cards.isEmpty()) return frame.copy(elements=emptyList())
        val image=capture(frame)
        if (image.jpeg.isEmpty()) {
            // A loading tile can change between the two capture checks. Re-read
            // the window, query and bounds together. Never repeat a gesture.
            if(retries<=0) fail("未取得副屏商品列表截图")
            delay(450)
            return readGrid(look(),retries-1)
        }
        return recognizeTiles(image,cards).also { cardFrame=it }
    }

    private suspend fun recognizeTiles(image:VScreenFrame,cards:List<Rect>,photo:Rect?=null):VScreenFrame {
        val top=(image.height*.16).toInt()
        val labels=cards.map { Rect(it.left,maxOf(it.top+it.width(),top),it.right,it.bottom) }
        val lines=ListingOcr.read(image.jpeg,image.width,image.height,labels)
        // On this grid the footer truncates long titles. Preserve only product
        // and pack labels from the same tile's picture. Prices stay footer-only.
        val photos=cards.map { Rect(it.left,maxOf(it.top,top),it.right,it.top+it.width()) }
        val words=ListingOcr.read(image.jpeg,image.width,image.height,photos)
        checkActive()
        if(photo!=null && words.any { photo.intersects(it.left,it.top,it.right,it.bottom) &&
                (!allowedTarget(it) || nonProductLink.containsMatchIn(it.text)) }) fail("商品图片点按区域有其他操作提示")
        return image.copy(elements=cn.bijia.app.device.cardLabels(lines,words,requireNotNull(query)))
    }

    fun hasProductEntry(frame:VScreenFrame,card:Int):Boolean {
        val term=query ?: return false
        val current=last ?: return false
        if(frame!==cardFrame || card==0) return false
        if(current.frame.visualGrid(term)) return true
        return try {
            current.productButton(card,term)
            true
        } catch(_:java.io.IOException) { false }
    }

    final override suspend fun openCard(frame:VScreenFrame,card:Int):VScreenFrame {
        if(this !is MallDisplayScreen) fail("只能在商城副屏中打开商品详情")
        if(frame!==cardFrame || card==0) fail("商品卡已失效，请重新读取列表")
        cardFrame=null
        detailScrollAvailable=false
        val term=query ?: fail("尚未确认当前商品搜索词")
        val lead=frame.cardLeads(term).singleOrNull { it.card==card } ?: fail("商品卡标题或价格不符合当前搜索")
        if(nonProductLink.containsMatchIn(lead.text)) fail("该卡片指向直播、视频或其他非商品页面")
        return act { old,now ->
            if(old.frame.visualGrid(term)) return@act openTile(old,now,card,term,lead.text,frame).also {
                if(it) openedProduct=term
            }
            val prior=old.productButton(card,term)
            if(frame.elements!=old.frame.elements || old.cardRows(card).map { it.copy(n=0) }!=now.cardRows(card).map { it.copy(n=0) })
                fail("商品卡内容或位置已变，已停止打开详情")
            val target=now.productButton(card,term)
            if(!target.same(prior) || prior.label!=target.label || prior.node.bounds()!=target.node.bounds())
                fail("商品详情入口已被替换")
            perform(now,target,Node.ACTION_CLICK)
        }.also { detailScrollAvailable=true }
    }

    private suspend fun openTile(old:ForegroundPage,now:ForegroundPage,card:Int,term:String,original:String,frame:VScreenFrame):Boolean {
        if(card<1 || !now.frame.visualGrid(term)) fail("原搜索词对应的副屏商品网格已消失")
        val prior=old.gridTiles().getOrNull(card-1) ?: fail("原网格没有指定商品")
        val box=old.gridBounds(prior)
        val photo=productPhoto(box,Rect(0,0,frame.width,frame.height))
        fun checkedTile(snapshot:ForegroundPage):Widget {
            val tile=snapshot.gridTiles().getOrNull(card-1) ?: fail("刷新后商品卡已离开可见网格")
            if(!tile.same(prior)) fail("商品网格内的无障碍节点已替换")
            if(snapshot.gridBounds(tile)!=box) fail("商品网格内的卡片位置已变")
            if(!tile.productControl()) fail("该商品网格没有可用的安全入口")
            val parents=generateSequence(tile) { it.parent }.toSet()
            if(snapshot.page.items.any { it !in parents && Rect.intersects(photo,snapshot.gridBounds(it)) &&
                    (it.node.isClickable || it.node.isEditable || it.blockedAction() || nonProductLink.containsMatchIn(it.label)) })
                fail("商品图片区域有其他可操作控件")
            return tile
        }
        checkedTile(now)
        val jpeg=captureWindow(now.page.windowId) ?: fail("无法复核商品卡截图")
        if(!unchangedPhoto(frame,jpeg,photo)) fail("复拍商品图片与原图不符")
        // Re-read this tile only. A countdown elsewhere in the card may animate,
        // but both the visible title and the actual price must still match.
        val fresh=recognizeTiles(now.frame.copy(jpeg=jpeg),listOf(box),photo).cardLeads(term).singleOrNull()
            ?: fail("复拍商品卡未识别出标题或价格")
        val price=detailPrice(original) ?: fail("原卡片标价不明确")
        fun fixedTitle(text:String)=leadTitle(text,term)?.substringBefore("限时")?.trimEnd()
        if(nonProductLink.containsMatchIn(fresh.text) || fixedTitle(original).isNullOrBlank() ||
            fixedTitle(fresh.text)!=fixedTitle(original))
            fail("复拍商品卡标题与原文不符")
        if(detailPrice(fresh.text)?.compareTo(price)!=0) fail("复拍商品卡价格与原文不符")
        val live=inspect() ?: leftShop()
        if(live.page.windowId!=now.page.windowId || live.bounds!=now.bounds || !live.frame.visualGrid(term))
            fail("复拍后副屏窗口或商品网格已变")
        val tile=checkedTile(live)
        if(tile.node.isClickable && tile.descendants().none { it.node.isClickable || it.node.isEditable || it.blockedAction() })
            return perform(live,tile,Node.ACTION_CLICK)
        verifyWindow(live)
        return tapProductImage(live.page.windowId,tile.node.bounds())
    }

    override suspend fun swipe(up: Boolean) = act { old, now ->
        if(this is MallDisplayScreen && detailScrollAvailable) {
            detailScrollAvailable=false
            val term=query ?: changed()
            val anchors=old.detailAnchors(term)
            if(!up || anchors!=now.detailAnchors(term)) fail("商品详情内容已变，已停止翻页")
            val prior=old.detailScrollTarget(anchors.first())
            val live=now.detailScrollTarget(anchors.first())
            val action=live.node.nextDetailPage() ?: changed()
            if(!live.same(prior) || live.node.bounds()!=prior.node.bounds() || prior.node.nextDetailPage()!=action) changed()
            if(pkg==ShopRules.packages["淘宝"]) {
                if(Build.VERSION.SDK_INT>=35 && live.node.isGranularScrollingSupported) {
                    val args=Bundle().apply { putFloat(Node.ACTION_ARGUMENT_SCROLL_AMOUNT_FLOAT,0.33f) }
                    return@act perform(now,live,Node.ACTION_SCROLL_FORWARD,args)
                }
                val path=now.detailSwipe(live,anchors.first())
                if(path!=old.detailSwipe(prior,anchors.first())) fail("详情页短滑区域已改变")
                verifyWindow(now)
                return@act revealTaobaoSpecs(now,path)
            }
            return@act perform(now,live,action)
        }
        val target = now.page.scrollTarget() ?: fail("列表未提供无障碍滚动操作")
        val grid=this is MallDisplayScreen && old.frame.visualGrid(query) && now.frame.visualGrid(query)
        if ((!grid && now.page.stage != "搜索结果") || !target.same(old.page.scrollTarget())) changed()
        perform(now, target, if (up) Node.ACTION_SCROLL_FORWARD else Node.ACTION_SCROLL_BACKWARD)
    }

    override suspend fun back() = act { _, now ->
        detailScrollAvailable=false
        if (now.page.stage !in setOf("商品详情", "规格选择", "当前页面")) changed()
        verifyWindow(now)
        goBack()
    }

    override suspend fun release() {
        ShopBridge.finish(this)
        last = null
        cardFrame = null
        detailScrollAvailable=false
        field = null
        query = null
    }

    override suspend fun capture(frame: VScreenFrame) = withContext(Dispatchers.IO) {
        val prior = last ?: changed()
        if (frame !== prior.frame) changed()
        cardFrame=null
        // Keep the node numbers the caller supplied. A changed page can only contribute
        // its original node evidence, never a picture of a different product or window.
        suspend fun stable(): Boolean {
            val fresh = inspect() ?: leftShop()
            return fresh.page.windowId == prior.page.windowId && fresh.bounds == prior.bounds &&
                fresh.frame.elements == frame.elements &&
                fresh.page.items.none { it.node.isEditable && !it.same(field) }
        }
        if (!stable()) return@withContext frame
        val window = prior.page.windowId
        val jpeg = try {
            captureWindow(window)
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            // The platform can deny window access or screenshot capture. Keep node evidence.
            null
        }
        checkActive()
        if (jpeg == null || !stable()) frame else frame.copy(jpeg = jpeg)
    }.also { result ->
        if(this is MallDisplayScreen && last?.page?.stage=="搜索结果" && !frame.visualGrid(query))
            cardFrame=result
    }

    protected open suspend fun captureWindow(window: Int): ByteArray? {
        if (Build.VERSION.SDK_INT < 34) return null
        return screenshot { executor, callback -> owner.takeScreenshotOfWindow(window, executor, callback) }
    }

    protected suspend fun screenshot(
        request: (Executor, AccessibilityService.TakeScreenshotCallback) -> Unit
    ): ByteArray? = withTimeoutOrNull(3_000) {
        checkActive()
        suspendCancellableCoroutine<ByteArray?> { continuation ->
            val callback = object : AccessibilityService.TakeScreenshotCallback {
                override fun onFailure(errorCode: Int) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val jpeg = runCatching {
                        result.hardwareBuffer.use { buffer ->
                            if (!ShopBridge.current(this@NodeScreen) || !continuation.isActive) return@use null
                            val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return@use null
                            try {
                                val image = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return@use null
                                try {
                                    val out = ByteArrayOutputStream()
                                    if (image.compress(Bitmap.CompressFormat.JPEG, 84, out)) out.toByteArray() else null
                                } finally { image.recycle() }
                            } finally { bitmap.recycle() }
                        }
                    }.getOrNull()
                    if (continuation.isActive) continuation.resume(jpeg)
                }
            }
            request(Executor { task -> Dispatchers.Default.dispatch(continuation.context, task) }, callback)
        }
    }
}

internal class ForegroundScreen : NodeScreen() {
    private var firstVisit = false

    internal fun requireOwnWindow() = apply {
        check(!hasLaunched())
        firstVisit = true
    }

    override fun root(active: () -> Boolean): Node? = if (active()) owner.rootInActiveWindow else null

    // The activity may resume before accessibility switches away from Android Settings.
    // Look at package names only. A different app (even a shop) ends this handoff.
    private suspend fun awaitOwnWindow() {
        val ready = withTimeoutOrNull(1_000L) {
            while (true) {
                when (readRoot()?.packageName?.toString()) {
                    owner.packageName -> break
                    null, "com.android.settings" -> delay(80)
                    else -> leftShop()
                }
            }
            true
        }
        if (ready != true) {
            checkActive()
            throw ScreenInterrupted("拾价窗口尚未就绪，请返回拾价后重试")
        }
    }

    override suspend fun openShop(): String {
        if (firstVisit) awaitOwnWindow()
        val from = readRoot()?.packageName?.toString() ?: leftShop()
        if (from != owner.packageName && (firstVisit || from !in ShopRules.packages.values)) leftShop()
        if (from != pkg && !owner.bringForward(pkg)) fail("无法打开商城，请检查是否安装在同一用户空间")
        return from
    }

    override suspend fun goBack() = owner.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

    // Android 11–13 has no window screenshot API. Refuse a display shared with an IME,
    // system overlay, PiP or another application, even when the target is focused.
    override suspend fun captureWindow(window: Int): ByteArray? {
        if (Build.VERSION.SDK_INT >= 34) return super.captureWindow(window)
        val info = owner.serviceInfo ?: return null
        val original = info.flags
        val flag = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        suspend fun exclusive(): Boolean = readShopWindow { active ->
            val manager = owner.getSystemService(WindowManager::class.java) ?: return@readShopWindow false
            val insets = manager.currentWindowMetrics.windowInsets
            if (insets.isVisible(WindowInsets.Type.statusBars()) || insets.isVisible(WindowInsets.Type.navigationBars()) ||
                insets.isVisible(WindowInsets.Type.ime()) || !active()) return@readShopWindow false
            val windows = owner.windows
            try {
                val only = windows.singleOrNull() ?: return@readShopWindow false
                only.id == window && only.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    only.isActive && only.isFocused && !only.isInPictureInPictureMode &&
                    Rect().also { only.getBoundsInScreen(it) } == manager.maximumWindowMetrics.bounds &&
                    active() && ShopBridge.current(this) && only.root?.packageName?.toString() == pkg
            } finally {
                windows.forEach { it.recycle() }
            }
        }
        return try {
            if (original and flag == 0) owner.serviceInfo = info.apply { flags = original or flag }
            if (!exclusive()) return null
            screenshot { executor, callback -> owner.takeScreenshot(Display.DEFAULT_DISPLAY, executor, callback) }
                ?.takeIf { exclusive() }
        } finally {
            if (original and flag == 0) owner.serviceInfo = info.apply { flags = original }
        }
    }

}
