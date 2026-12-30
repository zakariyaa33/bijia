package cn.bijia.app.display

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import cn.bijia.app.device.ScreenInterrupted
import cn.bijia.app.platforms
import cn.bijia.app.shop.MallDisplayHost
import kotlinx.coroutines.*
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** Bound only during user-initiated setup or comparison. Keep the UI cancellable even if a
 * vendor's debugging service does not reply. Unbinding the worker closes its sockets. */
internal class BuiltInLink(private val app:Context, private val lost:()->Unit) : MallDisplayHost {
    private val binding=AtomicReference<Binding?>()
    val connected get() = checkWorker(0,"")

    private inner class Binding:ServiceConnection {
        val ready=CompletableDeferred<ILocalLink>()
        @Volatile var channel:ILocalLink?=null
        override fun onServiceConnected(name:ComponentName?,binder:IBinder?) {
            if(binding.get()!==this) return
            if(binder==null || !DisplayRpc.probe { binder.pingBinder() }) return onServiceDisconnected(name)
            ready.complete(ILocalLink.Stub.asInterface(binder))
        }
        override fun onNullBinding(name:ComponentName?) = onServiceDisconnected(name)
        override fun onBindingDied(name:ComponentName?) = onServiceDisconnected(name)
        override fun onServiceDisconnected(name:ComponentName?) {
            val wasReady=channel!=null
            if(detach(this) && wasReady) lost()
        }
    }

    private suspend fun bind():Pair<Binding,ILocalLink> {
        val current=binding.get() ?: Binding().also {
            check(binding.compareAndSet(null,it))
            check(app.bindService(Intent(app,LocalLinkService::class.java),it,Context.BIND_AUTO_CREATE))
        }
        val worker=withTimeoutOrNull(6000) { current.ready.await() }
            ?: throw ScreenInterrupted("本机副屏服务启动超时。")
        ensureCurrent(current)
        return current to worker
    }

    private fun ensureCurrent(current:Binding) {
        if(binding.get()!==current) throw ScreenInterrupted("本机副屏连接已断开。")
    }

    private fun checkWorker(id:Int,pkg:String):Boolean {
        val current=binding.get() ?: return false
        val worker=current.channel ?: return false
        return DisplayRpc.probe { worker.live(id,pkg) } && binding.get()===current
    }

    suspend fun pair(code:String):PairResult {
        require(validPairCode(code))
        val (current,worker)=bind()
        val result=DisplayRpc.call(18_000) { ensureCurrent(current); worker.pair(code) }
        ensureCurrent(current)
        return PairResult.fromWire(result)
    }

    suspend fun connect(identity:LinkIdentity):Int {
        val (current,worker)=bind()
        val result=DisplayRpc.call(26_000) { ensureCurrent(current); worker.connect(identity==LinkIdentity.Legacy) }
        if(result==1) current.channel=worker
        ensureCurrent(current)
        return result
    }

    private fun detach(active:Binding):Boolean {
        if(!binding.compareAndSet(active,null)) return false
        active.ready.completeExceptionally(ScreenInterrupted("本机连接已断开。"))
        runCatching { app.unbindService(active) }
        return true
    }

    fun disconnect() { binding.get()?.let { detach(it) } }

    override suspend fun open(pkg:String):Int {
        require(pkg in platforms.values)
        val installed=DisplayRpc.call(2000) { app.packageManager.getLaunchIntentForPackage(pkg)!=null }
        if(!installed) throw IOException("未找到商城，请先安装并登录。")
        val current=binding.get() ?: throw ScreenInterrupted("本机副屏连接已断开。")
        val worker=current.channel ?: throw ScreenInterrupted("本机副屏连接已断开。")
        try {
            val id=DisplayRpc.call(16_000) { ensureCurrent(current); worker.open(pkg) }
            ensureCurrent(current)
            check(id>0 && live(id,pkg))
            return id
        } catch(e:CancellationException) { throw e }
        catch(e:ScreenInterrupted) { throw e }
        catch(_:Exception) { throw ScreenInterrupted("无法在独立副屏中启动商城，已停止操作。") }
    }

    override fun live(displayId:Int,pkg:String):Boolean = displayId>0 && pkg in platforms.values &&
        checkWorker(displayId,pkg)

    override suspend fun back(displayId:Int,pkg:String) {
        val current=binding.get() ?: throw ScreenInterrupted("本机副屏连接已断开。")
        val worker=current.channel
        if(worker==null || displayId<=0 || pkg !in platforms.values ||
            !DisplayRpc.call(11_000) { ensureCurrent(current); worker.goBack(displayId,pkg) })
            throw ScreenInterrupted("副屏连接失效，已停止操作。")
        ensureCurrent(current)
    }

    override suspend fun close() {
        val current=binding.get() ?: return
        val worker=current.channel ?: return
        try { DisplayRpc.call(2500) { ensureCurrent(current); worker.closeVisit() } }
        catch(_:Exception) { detach(current) }
    }
}
