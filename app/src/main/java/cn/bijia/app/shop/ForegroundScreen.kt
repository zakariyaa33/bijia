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
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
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

private fun Widget.clickTarget(): Widget? {
    if (node.isEditable || blockedAction()) return null
    // A nested label may belong to a clickable row. Don't cross another control or
    // dispatch to an ambiguous container containing a second button or a payment action.
    val row = generateSequence(this) { it.parent }.take(4).firstOrNull { it.node.isClickable } ?: return null
    if (!row.node.isEnabled || row.node.isEditable || row.blockedAction()) return null
    if (row.descendants().any { it.node.isEditable || it.blockedAction() ||
            (it.node.isClickable && !row.search) }) return null
    return row
}

internal class ForegroundPage(
    val page: ShopWindow.Page, val bounds: Rect, pkg: String, private val field: Widget?, private val written: Boolean
) {
    private val height = bounds.height()
    private fun top(w: Widget) = w.node.bounds().centerY() - bounds.top < height * 0.4
    private val submit = page.items.singleOrNull { !it.node.isEditable && it.label in ShopRules.submitSearch &&
        top(it) && it.clickTarget() != null }?.node?.bounds()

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
        val target = if (editable) null else w.clickTarget()
        val label = when {
            editable -> {
                val besideSubmit = submit != null && rect.centerY() in submit.top..submit.bottom &&
                    page.items.count { it.node.isEditable && top(it) } == 1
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

/** A single user-initiated visit. It never taps coordinates, sends key events or reads the clipboard. */
internal class ForegroundScreen(
    private val owner: ShopService,
    private val active: (ForegroundScreen) -> Boolean,
    private val close: (ForegroundScreen) -> Unit
) : Screen {
    private lateinit var pkg: String
    private var last: ForegroundPage? = null
    private var field: Widget? = null
    private var query: String? = null

    private suspend fun checkActive() {
        currentCoroutineContext().ensureActive()
        if (!active(this)) throw ScreenInterrupted("前台核价已停止，请检查无障碍服务")
        if (owner.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
            owner.getSystemService(PowerManager::class.java)?.isInteractive != true)
            throw ScreenInterrupted("屏幕已关闭或锁定，已停止前台核价")
    }

    private suspend fun inspect(): ForegroundPage? {
        checkActive()
        val job = currentCoroutineContext().job
        val window = ShopWindow(owner, pkg, "", false) { active(this) && job.isActive }
        val page = try { window.inspect() } catch (_: NeedsManual) {
            fail("页面受保护或内容过多，请自行检查商城")
        } ?: return null
        checkActive()
        val root = owner.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != pkg || root.windowId != page.windowId) return null
        if (ShopRules.terminal(page.text) || page.stage == "购物车") fail("遇到交易页面，已停止操作")
        val bounds = root.bounds()
        if (bounds.isEmpty) return null
        return ForegroundPage(page, bounds, pkg, field, query != null)
    }

    override suspend fun launch(pkg: String): VScreenFrame = withContext(Dispatchers.IO) {
        require(pkg in ShopRules.packages.values && !this@ForegroundScreen::pkg.isInitialized)
        this@ForegroundScreen.pkg = pkg
        checkActive()
        val from = owner.rootInActiveWindow?.packageName?.toString() ?: leftShop()
        if (from != owner.packageName && from !in ShopRules.packages.values) leftShop()
        if (from != pkg && !owner.bringForward(pkg)) fail("无法打开商城，请检查是否安装在同一用户空间")
        awaitPage(from)
    }

    private fun leftShop(): Nothing = throw ScreenInterrupted("已离开目标商城，前台核价已停止")

    private suspend fun awaitPage(launchingFrom: String? = null): VScreenFrame {
        last = null
        val result = withTimeoutOrNull(if (launchingFrom == null) 3_000L else 12_000L) {
            var current: ForegroundPage?
            do {
                checkActive()
                val front = owner.rootInActiveWindow?.packageName?.toString()
                if (front != null && front != pkg && front != launchingFrom) leftShop()
                current = if (front == pkg) inspect() else null
                if (current == null) delay(180)
            } while (current == null)
            current
        }
        if (result == null) {
            checkActive()
            if (owner.rootInActiveWindow?.packageName?.toString() != pkg) leftShop()
            fail("读取商城页面超时")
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
        checkActive()
        val root = owner.rootInActiveWindow ?: leftShop()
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
        if (!node.refresh() || node.isPassword || !node.isEnabled || !node.isVisibleToUser ||
            node.packageName?.toString() != pkg || node.windowId != now.page.windowId ||
            node.viewIdResourceName.orEmpty().substringAfterLast('/') != widget.id || node.bounds() != before ||
            node.isFocused != focused || node.isEditable != editable || node.text?.toString() != text ||
            node.contentDescription?.toString() != description || node.hintText?.toString() != hint) changed()
        if (action == Node.ACTION_CLICK && !node.isClickable) changed()
        verifyWindow(now)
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
        owner.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    override suspend fun release() {
        close(this)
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
            if (Build.VERSION.SDK_INT >= 34) screenshot(window) else exclusiveScreenshot(window)
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            // The platform can deny window access or screenshot capture. Keep node evidence.
            null
        }
        checkActive()
        if (jpeg == null || !stable()) frame else frame.copy(jpeg = jpeg)
    }

    // Android 11–13 has no window screenshot API. Refuse a display shared with an IME,
    // system overlay, PiP or another application, even when the target is focused.
    private suspend fun exclusiveScreenshot(window: Int): ByteArray? {
        val info = owner.serviceInfo ?: return null
        val original = info.flags
        val flag = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        fun exclusive(): Boolean {
            val manager = owner.getSystemService(WindowManager::class.java) ?: return false
            val insets = manager.currentWindowMetrics.windowInsets
            if (insets.isVisible(WindowInsets.Type.statusBars()) || insets.isVisible(WindowInsets.Type.navigationBars()) ||
                insets.isVisible(WindowInsets.Type.ime())) return false
            val only = owner.windows.singleOrNull() ?: return false
            return only.id == window && only.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                only.isActive && only.isFocused && !only.isInPictureInPictureMode &&
                Rect().also { only.getBoundsInScreen(it) } == manager.maximumWindowMetrics.bounds &&
                only.root?.packageName?.toString() == pkg
        }
        return try {
            if (original and flag == 0) owner.serviceInfo = info.apply { flags = original or flag }
            if (!exclusive()) return null
            screenshot(window)?.takeIf { exclusive() }
        } finally {
            if (original and flag == 0) owner.serviceInfo = info.apply { flags = original }
        }
    }

    private suspend fun screenshot(window: Int): ByteArray? = withTimeoutOrNull(3_000) {
        checkActive()
        suspendCancellableCoroutine<ByteArray?> { continuation ->
            val callback = object : AccessibilityService.TakeScreenshotCallback {
                override fun onFailure(errorCode: Int) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val jpeg = runCatching {
                        result.hardwareBuffer.use { buffer ->
                            if (!active(this@ForegroundScreen) || !continuation.isActive) return@use null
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
            val executor = java.util.concurrent.Executor { task -> Dispatchers.Default.dispatch(continuation.context, task) }
            if (Build.VERSION.SDK_INT >= 34) owner.takeScreenshotOfWindow(window, executor, callback)
            else owner.takeScreenshot(Display.DEFAULT_DISPLAY, executor, callback)
        }
    }
}
