package cn.bijia.app.shop

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Rect
import android.view.Display
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Window
import cn.bijia.app.device.ScreenInterrupted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [MallDisplayScreenTest.DisplayShadow::class])
class MallDisplayScreenTest {
    @Implements(AccessibilityService::class)
    class DisplayShadow : ShadowAccessibilityService() {
        val captures = mutableListOf<Int>()
        var reads = 0

        // The real API returns copies. The stock shadow shares the fixture objects,
        // so recycling a window from one query would erase it for every later query.
        @Implementation override fun getWindowsOnAllDisplays() = super.getWindowsOnAllDisplays().also { displays ->
            reads++
            for (i in 0 until displays.size()) {
                displays.setValueAt(i, displays.valueAt(i).mapTo(mutableListOf()) { Window.obtain(it) })
            }
        }

        @Implementation fun getRootInActiveWindow(): Node? =
            throw AssertionError("Subdisplay visited the main screen")

        @Implementation fun takeScreenshotOfWindow(
            window: Int, executor: Executor, callback: AccessibilityService.TakeScreenshotCallback
        ) {
            captures.add(window)
            executor.execute { callback.onFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) }
        }
    }

    private class Host(val id: Int = 15) : MallDisplayHost {
        val launches = mutableListOf<String>()
        val backs = mutableListOf<Pair<Int, String>>()
        var connected = true
        var closes = 0
        var onCheck: () -> Unit = {}
        override suspend fun open(pkg: String): Int { launches.add(pkg); return id }
        override fun live(displayId: Int, pkg: String): Boolean {
            onCheck()
            return connected && displayId == id && launches.last() == pkg
        }
        override suspend fun back(displayId: Int, pkg: String) { backs.add(displayId to pkg) }
        override suspend fun close() { closes++ }
    }

    private val host = Host()
    private val pkg = ShopRules.packages.getValue("京东")
    private val owner by lazy { Robolectric.setupService(ShopService::class.java) }
    private val service get() = shadowOf(owner) as DisplayShadow

    @Before fun attach() = ShopBridge.attach(owner)
    @After fun detach() = ShopBridge.detach(owner)

    private fun node(label: String) = Node().apply {
        setSource(View(owner))
        packageName = pkg
        text = label
        isEnabled = true
        isVisibleToUser = true
        setBoundsInScreen(Rect(0, 0, 1080, 2160))
    }

    private fun window(root: Node, id: Int = 23, display: Int = host.id): Window {
        val window = Window()
        shadowOf(window).apply {
            setId(id)
            setDisplayId(display)
            setType(Window.TYPE_APPLICATION)
            setRoot(root)
        }
        shadowOf(root).setAccessibilityWindowInfo(window)
        return window
    }

    private fun showResults(actions:MutableList<Int>,label:String="猪肉脯 100g ¥12.90",height:Int=500) {
        val root=node("综合 筛选").apply { isScrollable=true }
        val page=window(root)
        val query=node("猪肉脯").apply { setBoundsInScreen(Rect(40,70,750,170)) }
        val offer=node(label).apply {
            isClickable=true
            setBoundsInScreen(Rect(0,500,540,500+height))
        }
        for(item in listOf(query,offer)) {
            shadowOf(item).setAccessibilityWindowInfo(page)
            shadowOf(item).setOnPerformActionListener { action,_ -> actions.add(action) }
            shadowOf(root).addChild(item)
        }
        service.setWindowsOnDisplay(host.id,listOf(page))
    }

    @Test fun onlyCurrentCapturedResultCanClickItsProductNode() {
        for(height in listOf(500,120)) {
            val actions=mutableListOf<Int>()
            showResults(actions,height=height)
            val screen=MallDisplayScreen(host)
            runBlocking {
                val frame=screen.launch(pkg)
                screen.restoreGrid(frame,"猪肉脯")
                val captured=screen.capture(frame)
                val item=captured.elements.single { "¥" in it.text }
                val card=if(height==500) item.card else -item.n
                screen.openCard(captured,card)
                assertEquals(listOf(Node.ACTION_CLICK),actions)
                assertTrue(runCatching { screen.openCard(captured,card) }.exceptionOrNull() is IOException)
                assertEquals(1,actions.size)
                screen.release()
            }
            assertTrue(service.gesturesDispatched.isEmpty())
        }
    }

    @Test fun aCapturedProductAllowsOneForwardDetailScrollAndNoButtonClicks() {
        val actions=mutableListOf<Int>()
        showResults(actions)
        val screen=MallDisplayScreen(host)
        runBlocking {
            val frame=screen.launch(pkg)
            screen.restoreGrid(frame,"猪肉脯")
            screen.openCard(screen.capture(frame),frame.elements.single { "¥" in it.text }.card)
            val root=node("").apply {
                className="androidx.recyclerview.widget.RecyclerView"
                isScrollable=true
                addAction(Node.AccessibilityAction.ACTION_SCROLL_FORWARD)
            }
            val page=window(root,id=24)
            shadowOf(root).setOnPerformActionListener { action,_ -> actions.add(action) }
            val title=node("炭烤猪肉脯 100g ¥12.90").apply { setBoundsInScreen(Rect(30,1200,1030,1300)) }
            val buy=node("立即购买").apply { isClickable=true; setBoundsInScreen(Rect(660,1980,1050,2150)) }
            for(item in listOf(title,buy)) {
                shadowOf(item).setAccessibilityWindowInfo(page)
                shadowOf(item).setOnPerformActionListener { action,_ -> actions.add(action) }
                shadowOf(root).addChild(item)
            }
            service.setWindowsOnDisplay(host.id,listOf(page))
            screen.look()
            screen.swipe()
            assertTrue(runCatching { screen.swipe() }.exceptionOrNull() is IOException)
            assertEquals(listOf(Node.ACTION_CLICK,Node.ACTION_SCROLL_FORWARD),actions)
            assertTrue(service.gesturesDispatched.isEmpty())
            screen.release()
        }
    }

    @Test fun missingCaptureSubstitutedFramesChangedCardsAndTransactionsCannotOpenDetails() {
        for(reason in listOf("未采集","复制","替换","加购物车","领取优惠券","参与拼单","分享","进入直播","看视频","去会场")) {
            val actions=mutableListOf<Int>()
            val action=if(reason in listOf("未采集","复制","替换")) "" else reason
            showResults(actions,"猪肉脯 100g ¥12.90$action")
            val screen=MallDisplayScreen(host)
            runBlocking {
                val frame=screen.launch(pkg)
                screen.restoreGrid(frame,"猪肉脯")
                val captured=if(reason=="未采集") frame else screen.capture(frame)
                if(reason=="替换") showResults(actions,"猪肉脯 150g ¥19.90")
                val supplied=if(reason=="复制") captured.copy() else captured
                val card=captured.elements.single { "¥" in it.text }.card
                assertTrue(reason,runCatching { screen.openCard(supplied,card) }.exceptionOrNull() is IOException)
                screen.release()
            }
            assertTrue(reason,actions.isEmpty())
            assertTrue(service.gesturesDispatched.isEmpty())
        }
    }

    @Test fun ignoresMainDisplayEvenWhenSameMallIsFocusedAndUsesOnlyTheOwnedWindow() {
        val main = window(node("主屏商品 ¥2999"), id = 12, display = Display.DEFAULT_DISPLAY)
        shadowOf(main).setFocused(true)
        service.setWindowsOnDisplay(Display.DEFAULT_DISPLAY, listOf(main))
        service.setWindowsOnDisplay(host.id, listOf(window(node("商品详情 PS5 ¥2699"))))
        val screen = MallDisplayScreen(host)
        runBlocking {
            val frame = screen.launch(pkg)
            assertEquals("商品详情 PS5 ¥2699", frame.text)
            assertEquals(2, service.reads) // one traversal plus one fresh validation
            assertSame(frame, screen.capture(frame)) // Protected window. No display capture fallback.
            assertEquals(listOf(23), service.captures)
            screen.back()
            assertEquals(listOf(host.id to pkg), host.backs)
            assertTrue(service.globalActionsPerformed.isEmpty())
            assertTrue(service.gesturesDispatched.isEmpty())
            screen.release()
            screen.release()
        }
        assertEquals(1, host.closes)
    }

    @Test fun cancelledHostCheckCannotReadWindowsAfterRelease() {
        val started = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        val returned = CountDownLatch(1)
        host.onCheck = {
            started.complete(Unit)
            unblock.await(5, TimeUnit.SECONDS)
            returned.countDown()
        }
        val screen = MallDisplayScreen(host)
        runBlocking {
            val task = launch { screen.launch(pkg) }
            try {
                withTimeout(2_000) {
                    started.await()
                    task.cancelAndJoin()
                    screen.release()
                }
            } finally {
                unblock.countDown()
            }
        }
        assertTrue(returned.await(2, TimeUnit.SECONDS))
        assertEquals(0, service.reads)
        assertTrue(service.captures.isEmpty())
        assertTrue(host.backs.isEmpty())
        assertEquals(1, host.closes)
    }

    @Test fun blockedAccessibilityReadTimesOutBeforeTheSystemReplies() {
        val wait = CountDownLatch(1)
        val late = CompletableDeferred<Boolean>()
        try {
            val failure = assertThrows(ScreenInterrupted::class.java) {
                runBlocking {
                    withTimeout(2_000) {
                        readShopWindow(300) { active ->
                            wait.await(5, TimeUnit.SECONDS)
                            late.complete(active())
                        }
                    }
                }
            }
            assertTrue(failure.message.orEmpty().contains("无障碍页面超时"))
        } finally {
            wait.countDown()
        }
        assertFalse(runBlocking { withTimeout(2_000) { late.await() } })
    }

    @Test fun searchWritesAndSubmitsOnlyInTheVirtualWindow() {
        val root = node("")
        val page = window(root)
        val input = node("").apply {
            isFocused = true
            isEditable = true
            hintText = "搜索商品"
            setBoundsInScreen(Rect(45, 110, 890, 220))
        }
        shadowOf(input).setAccessibilityWindowInfo(page)
        shadowOf(root).addChild(input)
        val actions = mutableListOf<Int>()
        shadowOf(input).setOnPerformActionListener { action, args ->
            actions.add(action)
            if (action == Node.ACTION_SET_TEXT) {
                input.text = args.getCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)
            }
            true
        }
        service.setWindowsOnDisplay(host.id, listOf(page))
        val screen = MallDisplayScreen(host)
        runBlocking {
            screen.launch(pkg)
            assertEquals("PS5 光驱版", screen.type("PS5 光驱版").elements.single().text)
            screen.enter()
            screen.release()
        }
        assertEquals(listOf(Node.ACTION_SET_TEXT, Node.AccessibilityAction.ACTION_IME_ENTER.id), actions)
    }

    @Test fun onlyValidatedProductAndListNodesReceiveClicksAndScrolls() {
        val root = node("综合 筛选 ¥2499").apply {
            isScrollable = true
            addAction(Node.AccessibilityAction.ACTION_SCROLL_FORWARD)
        }
        val page = window(root)
        val actions = mutableListOf<Int>()
        shadowOf(root).setOnPerformActionListener { action, _ -> actions.add(action) }
        for (label in listOf("PS5 光驱版", "立即购买")) {
            val child = node(label).apply { isClickable = true }
            shadowOf(child).setAccessibilityWindowInfo(page)
            shadowOf(child).setOnPerformActionListener { action, _ -> actions.add(action) }
            shadowOf(root).addChild(child)
        }
        service.setWindowsOnDisplay(host.id, listOf(page))
        val screen = MallDisplayScreen(host)
        val unsafe = runBlocking {
            screen.launch(pkg)
            val cards = screen.swipe()
            screen.tap(cards.elements.single { it.text == "PS5 光驱版" }.n)
                .elements.single { it.text == "立即购买" }.n
        }
        assertThrows(IOException::class.java) { runBlocking { screen.tap(unsafe) } }
        assertEquals(listOf(Node.ACTION_SCROLL_FORWARD, Node.ACTION_CLICK), actions)
        assertTrue(service.gesturesDispatched.isEmpty())
        runBlocking { screen.release() }
    }

    @Test fun wrongDisplayIdOrForeignWindowCannotBeUsedEvenWithTargetUnderneath() {
        for (id in listOf(Display.DEFAULT_DISPLAY, Display.INVALID_DISPLAY)) {
            val invalid = Host(id)
            val screen = MallDisplayScreen(invalid)
            assertThrows(ScreenInterrupted::class.java) { runBlocking { screen.launch(pkg) } }
            runBlocking { screen.release() }
            assertEquals(1, invalid.closes)
        }
        val target = window(node("搜索"))
        val wrongDisplay = window(node("搜索"), display = Display.DEFAULT_DISPLAY)
        val foreign = window(node("").apply { packageName = "foreign.app" }, id = 42)
        val overlay = window(node("搜索")).also { shadowOf(it).setType(Window.TYPE_SYSTEM) }
        for (wrong in listOf(wrongDisplay, foreign, overlay)) {
            service.setWindowsOnDisplay(host.id, listOf(wrong, target))
            val screen = MallDisplayScreen(host)
            assertThrows(ScreenInterrupted::class.java) { runBlocking { screen.launch(pkg) } }
            runBlocking { screen.release() }
        }
        assertTrue(service.captures.isEmpty())
        assertTrue(host.backs.isEmpty())
    }

    @Test fun loginPaymentAndPasswordWindowsAreNeverCaptured() {
        for (danger in listOf(node("请先登录"), node("确认订单"), node("搜索").apply { isPassword = true })) {
            service.setWindowsOnDisplay(host.id, listOf(window(danger)))
            val screen = MallDisplayScreen(host)
            assertThrows(IOException::class.java) { runBlocking { screen.launch(pkg) } }
            runBlocking { screen.release() }
        }
        assertTrue(service.captures.isEmpty())
        assertTrue(host.backs.isEmpty())
    }

    @Test fun aWindowChangeBetweenObservationAndActionStopsTheOperation() {
        val detail = window(node("商品详情 ¥2999"))
        service.setWindowsOnDisplay(host.id, listOf(detail))
        val screen = MallDisplayScreen(host)
        val frame = runBlocking { screen.launch(pkg) }
        service.setWindowsOnDisplay(host.id, listOf(window(node("商品详情 ¥2999"), id = 33)))
        assertSame(frame, runBlocking { screen.capture(frame) })
        assertThrows(IOException::class.java) { runBlocking { screen.back() } }
        assertTrue(service.captures.isEmpty())
        assertTrue(host.backs.isEmpty())
        runBlocking { screen.release() }
    }

    @Test fun losingTheHostStopsBeforeOperatingOnAnyStaleWindow() {
        service.setWindowsOnDisplay(host.id, listOf(window(node("商品详情 ¥2999"))))
        val screen = MallDisplayScreen(host)
        val frame = runBlocking { screen.launch(pkg) }
        host.connected = false
        assertThrows(ScreenInterrupted::class.java) { runBlocking { screen.capture(frame) } }
        assertThrows(ScreenInterrupted::class.java) { runBlocking { screen.back() } }
        assertTrue(service.captures.isEmpty())
        assertTrue(host.backs.isEmpty())
        runBlocking { screen.release() }
        assertEquals(1, host.closes)
    }

    @Test fun noLaunchForForeignPackageOrLockedDeviceAndNoConcurrentForegroundVisit() {
        val screen = MallDisplayScreen(host)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { screen.launch("foreign.app") } }
        assertThrows(IllegalStateException::class.java) { ShopBridge.foregroundScreen() }
        val keyguard = shadowOf(requireNotNull(owner.getSystemService(KeyguardManager::class.java)))
        keyguard.setKeyguardLocked(true)
        assertThrows(ScreenInterrupted::class.java) { runBlocking { screen.launch(pkg) } }
        keyguard.setKeyguardLocked(false)
        ShopBridge.interrupt(owner)
        val other = MallDisplayScreen(host)
        runBlocking { screen.release() }
        assertThrows(IllegalStateException::class.java) { ShopBridge.foregroundScreen() }
        ShopBridge.detach(owner)
        assertThrows(ScreenInterrupted::class.java) { runBlocking { other.launch(pkg) } }
        runBlocking { other.release() }
        assertTrue(host.launches.isEmpty())
    }
}
