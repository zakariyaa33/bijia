package cn.bijia.app.shop

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.graphics.Bitmap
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
import cn.bijia.app.device.fail
import cn.bijia.app.device.guard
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

private fun Widget.clickTarget(rows: MutableMap<Widget, Boolean>? = null): Widget? {
    if (node.isEditable || blockedAction()) return null
    // A nested label may belong to a clickable row. Don't cross another control or
    // dispatch to an ambiguous container containing a second button or a payment action.
    val row = generateSequence(this) { it.parent }.take(4).firstOrNull { it.node.isClickable } ?: return null
    // Several labels can have the same clickable parent. Cache only while projecting
    // this one snapshot. Dispatch still checks both old and fresh controls in full.
    val safe = rows?.get(row) ?: (row.node.isEnabled && !row.node.isEditable && !row.blockedAction() &&
        row.descendants().none { it.node.isEditable || it.blockedAction() ||
            (it.node.isClickable && !row.search) }).also { rows?.put(row, it) }
    return row.takeIf { safe }
}

internal class ForegroundPage(
    val page: ShopWindow.Page, val bounds: Rect, pkg: String, private val field: Widget?, private val written: Boolean
) {
    private val height = bounds.height()
    private fun top(w: Widget) = w.node.bounds().centerY() - bounds.top < height * 0.4
    private val rows = mutableMapOf<Widget, Boolean>()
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
        val search = top(w) && (w.search || searchFieldId.containsMatchIn(w.id) ||
            searchFieldId.containsMatchIn(hint))
        if (!editable && w.label.isBlank() && !search) return null
        val target = if (editable) null else w.clickTarget(rows)
        val label = when {
            editable -> {
                val besideSubmit = submit != null && rect.centerY() in submit.top..submit.bottom &&
                    w === onlyTopField
                if (!node.isEnabled || w.blockedAction() || !top(w) ||
                    !(known || search || besideSubmit)) return null
                // Some shops clear the hint and description after typing. Only actual text
                // read back from the same input counts, never a placeholder or our query.
                if (known && written) {
                    if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
                } else if (page.stage == "搜索结果" && !node.isShowingHintText && w.label.isNotBlank()) w.label
                else "搜索"
            }
            search && target != null && !ShopRules.searchHint.containsMatchIn(w.label) ->
                "搜索 " + w.label.ifBlank { hint }
            else -> w.label
        }.trim()
        if (label.isEmpty() && !editable) return null
        return VScreenElement(index + 1, label, rect.centerX() - bounds.left, rect.centerY() - bounds.top,
            editable || target != null, editable, node.isFocused, "accessibility")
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
    private var field: Widget? = null
    private var query: String? = null

    protected abstract fun root(active: () -> Boolean): Node?
    protected abstract suspend fun openShop(): String?
    protected abstract suspend fun goBack(): Boolean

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
            try {
                ShopWindow(owner, pkg, "", false, { first }, active).inspect()
            } catch (_: NeedsManual) {
                fail("页面受保护或内容过多，请自行检查商城")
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
            if (previous.page.windowId != now.page.windowId || previous.bounds != now.bounds ||
                previous.page.stage != now.page.stage) changed()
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

    override suspend fun swipe(up: Boolean) = act { old, now ->
        val target = now.page.scrollTarget() ?: fail("列表未提供无障碍滚动操作")
        if (now.page.stage != "搜索结果" || !target.same(old.page.scrollTarget())) changed()
        perform(now, target, if (up) Node.ACTION_SCROLL_FORWARD else Node.ACTION_SCROLL_BACKWARD)
    }

    override suspend fun back() = act { _, now ->
        if (now.page.stage !in setOf("商品详情", "规格选择", "当前页面")) changed()
        verifyWindow(now)
        goBack()
    }

    override suspend fun release() {
        ShopBridge.finish(this)
        last = null
        field = null
        query = null
    }

    override suspend fun capture(frame: VScreenFrame) = withContext(Dispatchers.IO) {
        val prior = last ?: changed()
        if (frame !== prior.frame) changed()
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
