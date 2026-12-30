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
        @Implementation fun getRootInActiveWindow() = root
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
        val initial = ShopBridge.foregroundScreen()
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
