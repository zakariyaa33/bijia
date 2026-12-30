package cn.bijia.app.display

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import cn.bijia.app.DisplayStatus
import cn.bijia.app.device.ScreenInterrupted
import cn.bijia.app.displayAccess
import cn.bijia.app.platforms
import cn.bijia.app.shop.MallDisplayHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.IOException

/** One binder per user request, one disposable display per visit. */
internal class DisplaySession(private val app: Context) : MallDisplayHost, ServiceConnection {
    private val args = Shizuku.UserServiceArgs(ComponentName(app, MallDisplayService::class.java))
        .daemon(false).processNameSuffix("mall").tag("mall-display").version(7)
    private val bound = CompletableDeferred<IMallDisplay>()
    @Volatile private var started = false
    @Volatile private var disconnected = false
    @Volatile private var service: IMallDisplay? = null
    @Volatile private var active: Pair<Int, String>? = null

    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        if (started && !disconnected && binder != null && DisplayRpc.probe { binder.pingBinder() })
            bound.complete(IMallDisplay.Stub.asInterface(binder))
        else onServiceDisconnected(name)
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        disconnected = true
        active = null
        bound.completeExceptionally(ScreenInterrupted("副屏已断开，已停止操作。"))
    }

    private suspend fun connect(): IMallDisplay = withTimeoutOrNull(12_000) {
        check(!disconnected)
        if (!started) {
            started = true
            DisplayRpc.call(12_000) { Shizuku.bindUserService(args, this@DisplaySession) }
        }
        bound.await()
    } ?: throw ScreenInterrupted("系统未能启动副屏服务，请确认 Shizuku 运行正常。")

    override suspend fun open(pkg: String): Int {
        check(pkg in platforms.values && active == null)
        if (disconnected || !DisplayRpc.probe { displayAccess(app) == DisplayStatus.Ready })
            throw ScreenInterrupted("副屏授权已失效，本轮已停止。")
        if (!DisplayRpc.call(2000) { app.packageManager.getLaunchIntentForPackage(pkg) != null })
            throw IOException("未找到该商城，请先安装并登录。")
        try {
            val remote = connect()
            service = remote
            val id = DisplayRpc.call(16_000) {
                check(!disconnected && service === remote && displayAccess(app) == DisplayStatus.Ready)
                remote.open(pkg)
            }
            check(id > 0 && service === remote && !disconnected)
            active = id to pkg
            check(live(id, pkg))
            return id
        } catch (e: CancellationException) { throw e }
        catch (e: ScreenInterrupted) { throw e }
        catch (_: Exception) { throw ScreenInterrupted("系统未允许启动独立副屏。已停止，不会切换到主屏。") }
    }

    override fun live(displayId: Int, pkg: String): Boolean {
        if (displayId <= 0 || pkg !in platforms.values || disconnected || active != (displayId to pkg)) return false
        val remote = service ?: return false
        return DisplayRpc.probe { remote.asBinder().isBinderAlive && displayAccess(app) == DisplayStatus.Ready } &&
            !disconnected && service === remote && active == (displayId to pkg)
    }

    override suspend fun back(displayId: Int, pkg: String) {
        val remote = service
        if (remote == null || !live(displayId, pkg) ||
            !DisplayRpc.call(11_000) {
                !disconnected && service === remote && active == (displayId to pkg) &&
                    runCatching { remote.goBack(displayId, pkg) }.getOrDefault(false)
            }
        ) throw ScreenInterrupted("无法确认副屏，已停止操作。")
    }

    override suspend fun close() {
        active = null
        val remote = service ?: return
        service = null
        withContext(NonCancellable) {
            try { DisplayRpc.call(2500) { remote.close() } }
            catch (_: Exception) {
                // The old display may still be closing. Never open a second shop on this binder.
                unbind()
                throw ScreenInterrupted("副屏未能及时关闭，已断开连接。")
            }
        }
    }

    private suspend fun unbind() {
        disconnected = true
        if (!started) return
        started = false
        runCatching {
            DisplayRpc.call(2500) { Shizuku.unbindUserService(args, this@DisplaySession, true) }
        }
    }

    suspend fun finish() = withContext(NonCancellable) {
        try { close() } finally { unbind() }
    }
}
