package cn.bijia.app.shop

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import cn.bijia.app.device.Screen
import cn.bijia.app.device.ScreenInterrupted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

data class Capture(val platform: String, val text: String, val jpeg: ByteArray?, val stage: String)

class ShopService : AccessibilityService() {
    override fun onServiceConnected() = ShopBridge.attach(this)

    // Binding the service is not consent to read anything. No event initiates collection.
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = ShopBridge.interrupt(this)
    override fun onUnbind(intent: Intent?): Boolean {
        ShopBridge.detach(this)
        return super.onUnbind(intent)
    }
    override fun onDestroy() {
        ShopBridge.detach(this)
        super.onDestroy()
    }

    internal fun bringForward(pkg: String): Boolean {
        if (pkg != packageName && pkg !in ShopRules.packages.values) return false
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        }.getOrDefault(false)
    }

    internal fun launchSearch(pkg: String, term: String): Boolean {
        // Some versions register an HTTPS search link. Pin the intent to the selected shop.
        // If the installed build has no matching handler, use its launcher and search box.
        val (url, key) = when (pkg) {
            "com.taobao.taobao" -> "https://s.taobao.com/search" to "q"
            "com.jingdong.app.mall" -> "https://so.m.jd.com/ware/search.action" to "keyword"
            "com.xunmeng.pinduoduo" -> "https://mobile.yangkeduo.com/search_result.html" to "search_key"
            else -> return false
        }
        val uri = Uri.parse(url).buildUpon().appendQueryParameter(key, term).build()
        val intent = Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            if (intent.resolveActivity(packageManager) == null) false else {
                startActivity(intent)
                true
            }
        }.getOrDefault(false) || bringForward(pkg)
    }
}

object ShopBridge {
    @Volatile private var service: ShopService? = null
    @Volatile private var session: Scan? = null
    @Volatile private var visit: NodeScreen? = null
    @Volatile var onControl: ((String) -> Unit)? = null
    private val state = MutableStateFlow(false)
    val connected: StateFlow<Boolean> get() = state

    @Synchronized internal fun attach(owner: ShopService) {
        if (service !== owner) cancel()
        service = owner
        state.value = true
    }

    @Synchronized internal fun detach(owner: ShopService) {
        if (service !== owner) return
        cancel()
        service = null
        state.value = false
    }

    @Synchronized internal fun interrupt(owner: ShopService) {
        if (service !== owner) return
        visit = null
        session?.control("pause", notify = true)
    }

    internal fun foregroundScreen(): Screen = ForegroundScreen()

    @Synchronized internal fun begin(screen: NodeScreen): ShopService {
        val owner = service ?: throw ScreenInterrupted("请先在系统无障碍设置中开启拾价")
        check(session == null && visit == null) { "已有核价任务正在执行" }
        visit = screen
        return owner
    }

    internal fun current(screen: NodeScreen): Boolean = visit === screen

    @Synchronized internal fun finish(screen: NodeScreen) {
        if (visit === screen) visit = null
    }

    fun returnAfterSearch() {
        val owner=service ?: return
        if(owner.rootInActiveWindow?.packageName?.toString() in ShopRules.packages.values)
            owner.bringForward(owner.packageName)
    }

    fun returnToApp(): Boolean {
        val owner = service ?: return false
        return owner.bringForward(owner.packageName)
    }

    private fun control(name: String) {
        val current = session ?: return
        val action = Runnable { if (session === current) current.control(name, notify = false) }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else Handler(Looper.getMainLooper()).post(action)
    }
    fun pause() = control("pause")
    fun resume() = control("resume")
    @Synchronized fun cancel() {
        visit = null
        session?.job?.cancel()
    }

    suspend fun scan(
        platform: String,
        query: String,
        depth: String,
        allowCart: Boolean,
        status: (String) -> Unit,
        accept: suspend (Capture) -> Unit
    ) {
        val pkg = requireNotNull(ShopRules.packages[platform]) { "暂不支持此平台" }
        val term = query.trim()
        require(term.length in 1..100 && term.none { it.isISOControl() } &&
            !term.contains("://") && ShopRules.norm(term).isNotEmpty()) { "请使用简短的商品搜索词" }

        // A child job lets the user skip one shop without cancelling its caller or the next shop.
        val caller = currentCoroutineContext().minusKey(kotlinx.coroutines.Job)
        var current: Scan? = null
        try {
            withContext(Dispatchers.Main.immediate) {
                val owner = service ?: error("请先在系统无障碍设置中开启拾价前台核价")
                val scan = Scan(owner, currentCoroutineContext().job, platform, pkg, term, depth, allowCart,
                    status = { note -> withContext(caller) { status(note) } },
                    accept = { capture -> withContext(caller) { accept(capture) } })
                synchronized(this@ShopBridge) {
                    check(session == null && visit == null) { "已有核价任务正在执行" }
                    current = scan
                    session = scan
                }
                try { scan.run() } finally {
                    withContext(NonCancellable) {
                        scan.dismiss()
                        if (session === scan) session = null
                    }
                }
            }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!connected.value) error("前台核价服务已断开，请检查无障碍设置")
            if (current?.skipped != true) throw e
            if (current?.count == 0) error("已跳过，未取得可用页面")
        }
    }
}
