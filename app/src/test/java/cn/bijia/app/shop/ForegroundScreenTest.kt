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

    private fun page(vararg widgets: Widget, field: Widget? = null, written: Boolean = false,
                     shop: String = pkg): ForegroundPage {
        val window = ShopWindow(owner, shop, "", false) { true }
        return ForegroundPage(window.Page(widgets.toList(), 1), Rect(100, 200, 1100, 2200), shop, field, written)
    }

    private fun child(parent: Widget, label: String, bounds: Rect, clickable: Boolean = true): Widget {
        val shop = parent.node.packageName
        val node = button(label).node.apply {
            packageName = shop
            viewIdResourceName = "$shop:id/content"
            isClickable = clickable
            setBoundsInScreen(bounds)
        }
        return Widget(node, label, parent).also { parent.children.add(it) }
    }

    @Test fun onlyVisibleSelectedOrCheckedVariantsAreMarkedSelected() {
        val selected=button("香辣").apply { node.isSelected=true }
        val checked=button("原味").apply { node.isCheckable=true; node.isChecked=true }
        val unselected=button("蜜汁").apply { node.isCheckable=true }
        val choices=page(selected,checked,unselected).frame.elements
        assertEquals(listOf(true,true,false),choices.map { it.selected })
    }

    @Test fun separateStoreAndCartButtonsNeverReceiveTheJdProductAction() {
        val filters=button("综合 筛选")
        val row=button("").apply { node.setBoundsInScreen(Rect(100,700,1100,1100)) }
        val title=child(row,"猪肉脯 100g ¥12.90",Rect(125,700,1100,1098),clickable=false)
        val store=child(row,"旗舰店",Rect(500,1040,900,1100))
        val cart=child(row,"加购物车",Rect(960,880,1080,1000))
        val result=page(filters,row,title,store,cart)
        val id=result.frame.elements.single { "猪肉脯" in it.text }.card
        assertTrue(id>0)
        assertSame(row,result.productButton(id,"猪肉脯"))
        val second=child(row,"猪肉脯 ¥18.90",Rect(125,700,1100,1098),clickable=false)
        val ambiguous=page(filters,row,title,store,cart,second)
        assertThrows(IOException::class.java) { ambiguous.productButton(id,"猪肉脯") }
    }

    @Test fun onlySufficientlyVisibleImageAreaMayReceiveAGridTap() {
        val bounds=Rect(0,0,900,2000)
        val area=productPhoto(Rect(0,190,450,810),bounds)
        assertTrue(Rect(0,400,450,640).contains(area))
        assertEquals(225,area.centerX())
        assertThrows(IOException::class.java) { productPhoto(Rect(0,0,450,620),bounds) }
        assertThrows(IOException::class.java) { productPhoto(Rect(-300,550,150,1170),bounds) }
        assertThrows(IOException::class.java) { productPhoto(Rect(0,550,450,820),bounds) }
    }

    @Test fun detailScrollingRequiresTheMainVerticalListProductAndBottomBar() {
        fun scroll(name:String,rect:Rect)=button("").apply {
            node.isClickable=false
            node.className=name
            node.isScrollable=true
            node.addAction(Node.AccessibilityAction.ACTION_SCROLL_FORWARD)
            node.setBoundsInScreen(rect)
        }
        val main=scroll("RecyclerView",Rect(100,250,1100,2100))
        val gallery=scroll("ViewPager",Rect(100,250,1100,2100))
        val strip=scroll("RecyclerView",Rect(100,1150,1100,1350))
        val title=button("炭烤猪肉脯 100g").apply { node.setBoundsInScreen(Rect(200,1150,950,1300)) }
        val bar=button("加入购物车").apply { node.setBoundsInScreen(Rect(550,1990,910,2150)) }
        val detail=page(main,gallery,strip,title,bar)
        val anchor=detail.detailAnchors("猪肉脯").first()
        assertSame(main,detail.detailScrollTarget(anchor))
        assertThrows(IOException::class.java) { page(gallery,strip,title,bar).detailScrollTarget(anchor) }
        assertThrows(IOException::class.java) { detail.detailAnchors("牛肉干") }
        assertThrows(IOException::class.java) { page(main,title).detailAnchors("猪肉脯") }
        assertThrows(IOException::class.java) { page(main,title,bar,button("直播中")).detailAnchors("猪肉脯") }
    }

    @Test fun shortDetailDragAvoidsBothButtonsAndTheBottomBarOrStops() {
        val main=button("").apply {
            node.isClickable=false
            node.isScrollable=true
            node.setBoundsInScreen(Rect(100,250,1100,2160))
        }
        val title=child(main,"猪肉脯 500g",Rect(150,1550,1050,1650),clickable=false)
        val bar=button("加入购物车").apply { node.setBoundsInScreen(Rect(100,1990,1100,2160)) }
        fun path(vararg controls:Widget):DetailSwipe {
            val detail=page(main,title,bar,*controls)
            return detail.detailSwipe(main,detail.detailAnchors("猪肉脯").first())
        }
        val original=path()
        assertEquals(600,original.startY-original.endY)
        assertTrue(original.endY>700 && original.startY<1800)
        val share=button("分享").apply {
            node.setBoundsInScreen(Rect(original.x-20,original.startY-20,original.x+20,original.startY+20))
        }
        val coupon=button("领取优惠券").apply {
            node.setBoundsInScreen(Rect(original.x-20,original.endY-20,original.x+20,original.endY+20))
        }
        assertNotEquals(original.x,path(share).x)
        assertNotEquals(original.x,path(coupon).x)
        val cover=button("立即购买").apply { node.setBoundsInScreen(Rect(100,800,1100,1900)) }
        assertThrows(IOException::class.java) { path(cover) }
    }

    @Test fun taobaoMayEndOnStaticMediaButNeverCrossATransactionOrUseClickableMedia() {
        val shop=ShopRules.packages.getValue("淘宝")
        val window=ShopWindow(owner,shop,"",false) { true }
        fun view(label:String,bounds:Rect,id:String="",click:Boolean=true)=button(label,id).apply {
            node.packageName=shop
            node.isClickable=click
            node.setBoundsInScreen(bounds)
        }
        val scroll=view("",Rect(0,0,900,1665),click=false)
        val title=view("猪肉脯 500g",Rect(38,1210,760,1308),click=false)
        val controls=listOf(scroll,title,
            view("款式",Rect(38,914,760,1024)),view("更多",Rect(760,900,866,1039)),
            view("价格",Rect(38,1059,861,1126)),view("店铺",Rect(142,1136,810,1194)),
            view("标签",Rect(38,1334,862,1391)),view("加入购物车",Rect(355,1665,620,1800)))
        val hero=Rect(0,0,900,900)
        val media=view("商品视频",hero,"product_video",false)
        fun path(vararg extra:Widget):DetailSwipe {
            val page=ForegroundPage(window.Page(controls+extra,1),Rect(0,0,900,1800),shop,null,false)
            return page.detailSwipe(scroll,page.detailAnchors("猪肉脯").first())
        }
        val drag=path(media)
        assertFalse(hero.contains(drag.x,drag.startY))
        assertTrue(hero.contains(drag.x,drag.endY))
        val purchase=Rect(0,980,900,1050)
        val below=path(media,view("立即购买",purchase))
        assertTrue(below.startY>below.endY && below.endY>purchase.bottom+900/24)
        val delivery=view("配送",Rect(0,1439,900,1511))
        val overlay=view("图集",hero)
        val alternate=path(media,overlay,delivery)
        assertEquals(1259,alternate.endY)
        assertTrue(alternate.startY in 1548..1584)
        assertFalse(hero.contains(alternate.x,alternate.endY))
        val covered=view("更多服务",Rect(0,1520,900,1665))
        assertThrows(IOException::class.java) { path(media,overlay,delivery,covered) }
        assertThrows(IOException::class.java) { path(media,view("立即购买",Rect(0,980,900,1500))) }
        assertThrows(IOException::class.java) { path(view("商品视频",hero,"product_video"),delivery,covered) }
        assertThrows(IOException::class.java) { path(view("商品视频",hero,"share_video",false),delivery,covered) }
    }

    @Test fun jdOverlappingSearchBarsKeepOnlyTheActualChildTarget() {
        val outer = button("搜索栏")
        val inner = child(outer, "搜索栏", Rect(120, 210, 300, 300))
        val collapsed = page(outer, inner)
        val entry = collapsed.frame.elements.single()
        assertEquals("搜索栏", entry.text)
        assertSame(inner, collapsed.widget(entry.n))

        inner.node.setBoundsInScreen(Rect(320, 210, 500, 300))
        assertEquals(2, page(outer, inner).frame.elements.count { it.text == "搜索栏" })
    }

    @Test fun jdSeparateHintMustOverlapTheFocusedUnlabelledInput() {
        val group = button("").apply { node.isClickable = false }
        val editor = child(group, "", Rect(150, 310, 730, 410)).apply {
            node.isEditable = true
            node.isFocused = true
        }
        val hint = child(group, "搜索商品", Rect(180, 320, 440, 400), clickable = false)
        // The submit control deliberately sits above the editor, outside its centre line.
        val submit = button("搜索").apply { node.setBoundsInScreen(Rect(890, 215, 1040, 280)) }
        fun snapshot() = page(group, editor, hint, submit)
        assertSame(editor, snapshot().input())
        editor.node.isFocused = false
        assertFalse(snapshot().frame.elements.any { it.editable })
        editor.node.isFocused = true
        hint.node.setBoundsInScreen(Rect(750, 320, 970, 400))
        assertFalse(snapshot().frame.elements.any { it.editable })

        group.children.remove(hint)
        val suggested = child(group, "休闲零食", Rect(180, 320, 440, 400), clickable = false)
        assertFalse(page(group, editor, suggested, submit).frame.elements.any { it.editable })
        val history = button("搜索历史").apply { node.setBoundsInScreen(Rect(150, 500, 480, 580)) }
        assertSame(editor, page(group, editor, suggested, submit, history).input())
    }

    @Test fun pddSearchContainerRequiresOneTrailingCameraButtonAndAStaticLabel() {
        val shop = ShopRules.packages.getValue("拼多多")
        val bar = button("").apply {
            node.packageName = shop
            node.setBoundsInScreen(Rect(120, 215, 1060, 330))
        }
        child(bar, "休闲零食", Rect(170, 225, 600, 320), clickable = false)
        val end = Rect(920, 225, 1040, 320)
        val camera = child(bar, "拍照搜索", end)
        fun snapshot() = page(bar, *bar.children.toTypedArray(), shop = shop)
        val valid = snapshot()
        val entry = valid.frame.elements.single { it.text == "搜索栏" }
        assertSame(bar, valid.widget(entry.n))

        camera.node.setBoundsInScreen(Rect(510, 225, 630, 320))
        assertFalse(snapshot().frame.elements.any { it.text == "搜索栏" })
        camera.node.setBoundsInScreen(end)
        child(bar, "扫一扫", Rect(740, 225, 850, 320))
        assertFalse(snapshot().frame.elements.any { it.text == "搜索栏" })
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
