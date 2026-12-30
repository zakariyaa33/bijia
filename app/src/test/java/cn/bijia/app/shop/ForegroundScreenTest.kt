package cn.bijia.app.shop

import android.app.KeyguardManager
import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo as Node
import cn.bijia.app.device.ScreenInterrupted
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAccessibilityService
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundScreenTest {
    @Implements(AccessibilityService::class)
    class WindowShadow : ShadowAccessibilityService() {
        var root: Node? = null
        var transition: List<Node?> = emptyList()
        var reads = 0
        @Implementation fun getRootInActiveWindow(): Node? {
            val index = reads++
            return if (index < transition.size) transition[index] else root
        }
    }

    private val pkg = ShopRules.packages.getValue("京东")
    private val owner by lazy { Robolectric.setupService(ShopService::class.java) }

    @After fun detach() = ShopBridge.detach(owner)

    private fun button(label: String, id: String = "") = Widget(Node().apply {
        // Robolectric uses the source View for identity, including the root and its copies.
        setSource(View(owner))
        packageName = pkg
        viewIdResourceName = "$pkg:id/$id"
        text = label
        isEnabled = true
        isVisibleToUser = true
        isClickable = true
        setBoundsInScreen(Rect(120, 210, 300, 300))
    }, label, null)

    private fun page(vararg widgets: Widget, field: Widget? = null, written: Boolean = false): ForegroundPage {
        val window = ShopWindow(owner, pkg, "", false) { true }
        return ForegroundPage(window.Page(widgets.toList(), 1), Rect(100, 200, 1100, 2200), pkg, field, written)
    }

    @Test fun idOnlySearchAndWrappedTextUseWindowCoordinatesAndNoImage() {
        val bar = button("本周热销", "home_search_bar")
        val entry = page(bar).frame
        assertTrue(entry.jpeg.isEmpty())
        val e = entry.elements.single()
        assertEquals(110, e.x)
        assertEquals(55, e.y)
        assertTrue(e.clickable)
        assertTrue(e.text.contains("搜索"))
        val container = button("")
        val title = Widget(button("商品标题").node.apply { isClickable = false }, "商品标题", container)
        container.children.add(title)
        assertTrue(page(container, title).frame.elements.single().clickable)
        container.children.add(button("加入购物车"))
        assertFalse(page(container, title).frame.elements.single().clickable)
    }

    @Test fun inputReadbackSurvivesDisappearingHintButCannotUsePlaceholderOrAnUnrelatedField() {
        val node = button("").node.apply {
            isEditable = true
            isFocused = true
            hintText = "搜索商品"
        }
        val first = Widget(node, "", null)
        assertEquals("搜索", page(first).frame.elements.single().text)
        node.hintText = null
        node.text = "手机 256G"
        val filled = Widget(node, "", null)
        assertTrue(page(filled).frame.elements.isEmpty())
        val readback = page(filled, field = first, written = true)
        assertEquals("手机 256G", readback.frame.elements.single().text)
        assertSame(filled, readback.input())
        node.isShowingHintText = true
        assertEquals("", page(filled, field = first, written = true).frame.elements.single().text)
    }

    @Test fun literalSearchCanUseKnownSubmitIdButNeverGenericOrPaymentButtons() {
        assertTrue(page(button("搜索", "search_submit")).frame.elements.single().clickable)
        assertFalse(page(button("搜索", "submit")).frame.elements.single().clickable)
        assertFalse(page(button("立即购买", "search_submit")).frame.elements.single().clickable)
        assertThrows(IOException::class.java) { page(button("确认订单")) }
        assertThrows(IOException::class.java) { page(button("登录")) }
    }

    @Test fun duplicateOrExcessiveChildrenNeverProducePartialPages() {
        val root = button("搜索").node
        val child = button("PS5 光驱版").node
        val window = ShopWindow(owner, pkg, "", false, { root }) { true }
        shadowOf(root).addChild(child)
        assertEquals(2, window.inspect()?.items?.size)
        shadowOf(root).addChild(child)
        assertThrows(NeedsManual::class.java) { window.inspect() }
        val large = button("搜索").node
        repeat(620) { shadowOf(large).addChild(child) }
        val largeWindow = ShopWindow(owner, pkg, "", false, { large }) { true }
        assertThrows(NeedsManual::class.java) { largeWindow.inspect() }
    }

    @Test @Config(shadows = [WindowShadow::class])
    fun firstVisitWaitsForOwnWindowAfterSettingsBeforeTryingToLaunch() {
        ShopBridge.attach(owner)
        val window = shadowOf(owner) as WindowShadow
        val settings = button("系统设置").node.apply { packageName = "com.android.settings" }
        window.transition = listOf(null, settings)
        window.root = button("拾价").node.apply { packageName = owner.packageName }
        val screen = ShopBridge.foregroundScreen().waitForLauncherOnce()
        // There is no shop installed in this fixture. Only after the launcher reappears
        // should we reach its package lookup, rather than reporting lost focus.
        val failure = assertThrows(IOException::class.java) { runBlocking { screen.launch(pkg) } }
        assertEquals("无法打开商城，请检查是否安装在同一用户空间", failure.message)
        assertEquals(4, window.reads) // absent, Settings, own window, final focus check
        runBlocking { screen.release() }
    }

    @Test @Config(shadows = [WindowShadow::class])
    fun firstVisitTimesOutWithoutLeavingSettings() {
        ShopBridge.attach(owner)
        val window = shadowOf(owner) as WindowShadow
        window.root = button("系统设置").node.apply { packageName = "com.android.settings" }
        val screen = ShopBridge.foregroundScreen().waitForLauncherOnce()
        val error = assertThrows(ScreenInterrupted::class.java) { runBlocking { screen.launch(pkg) } }
        assertTrue(error.message.orEmpty().contains("尚未就绪"))
        runBlocking { screen.release() }
    }

    @Test @Config(shadows = [WindowShadow::class])
    fun waitingIsOptInAndCannotFollowFocusIntoAnotherAppOrShop() {
        ShopBridge.attach(owner)
        val window = shadowOf(owner) as WindowShadow
        val home = button("拾价").node.apply { packageName = owner.packageName }
        val foreign = button("其他应用").node.apply { packageName = "other.app" }
        val shop = button("京东").node
        window.root = home
        fun reject(sequence: List<Node?>, first: Boolean) {
            window.transition = sequence
            window.reads = 0
            val screen = ShopBridge.foregroundScreen()
            if (first) screen.waitForLauncherOnce()
            assertThrows(ScreenInterrupted::class.java) { runBlocking { screen.launch(pkg) } }
            assertEquals(sequence.size, window.reads)
            runBlocking { screen.release() }
        }
        reject(listOf(null), false)
        reject(listOf(foreign), true)
        reject(listOf(null, shop), true)
        reject(listOf(home, foreign), true)
        reject(listOf(home, shop), true)
    }

    @Test @Config(shadows = [WindowShadow::class])
    fun foregroundVisitWritesAndSubmitsOnlyVerifiedTextAndStopsOnPasswordOrAppSwitch() {
        ShopBridge.attach(owner)
        val window = shadowOf(owner) as WindowShadow
        val root = button("", "root").node.apply {
            isClickable = false
            setBoundsInScreen(Rect(0, 0, 1080, 2400))
        }
        val editor = button("", "editor").node.apply {
            isEditable = true
            isFocused = true
            hintText = "搜索商品"
        }
        shadowOf(root).addChild(editor)
        window.root = root
        val actions = mutableListOf<Int>()
        shadowOf(editor).setOnPerformActionListener { action, args ->
            actions.add(action)
            if (action == Node.ACTION_SET_TEXT) {
                editor.text = args.getCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)
                editor.hintText = null
            }
            true
        }
        val screen = ShopBridge.foregroundScreen()
        runBlocking {
            assertTrue(screen.launch(pkg).jpeg.isEmpty())
            assertEquals("手机 256G", screen.type("手机 256G").elements.single().text)
            screen.enter()
        }
        assertEquals(listOf(Node.ACTION_SET_TEXT, Node.AccessibilityAction.ACTION_IME_ENTER.id), actions)
        editor.isPassword = true
        assertThrows(IOException::class.java) { runBlocking { screen.look() } }
        root.packageName = "other.app"
        assertThrows(ScreenInterrupted::class.java) { runBlocking { screen.look() } }
        runBlocking { screen.release() }
        assertEquals(2, actions.size)
    }

    @Test fun lockedOrInterruptedSessionsCannotLaunchAndOldReleaseCannotCloseNextSession() {
        ShopBridge.attach(owner)
        val initial = ShopBridge.foregroundScreen().waitForLauncherOnce()
        assertThrows(IllegalArgumentException::class.java) { runBlocking { initial.launch("other.app") } }
        val keyguard = shadowOf(requireNotNull(owner.getSystemService(KeyguardManager::class.java)))
        keyguard.setKeyguardLocked(true)
        assertThrows(ScreenInterrupted::class.java) { runBlocking { initial.launch(pkg) } }
        keyguard.setKeyguardLocked(false)
        ShopBridge.interrupt(owner)
        val current = ShopBridge.foregroundScreen()
        runBlocking { initial.release() }
        assertThrows(IllegalStateException::class.java) { ShopBridge.foregroundScreen() }
        ShopBridge.detach(owner)
        assertThrows(ScreenInterrupted::class.java) { runBlocking { current.launch(pkg) } }
        assertThrows(ScreenInterrupted::class.java) { ShopBridge.foregroundScreen() }
    }
}
