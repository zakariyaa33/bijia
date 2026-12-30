package cn.bijia.app.offline

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.IBinder
import androidx.annotation.Keep
import cn.bijia.app.device.LocalModelProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.coroutines.EmptyCoroutineContext

@Keep
internal object NativeEngine {
    init { System.loadLibrary("bijia_vision") }
    external fun create(): Long
    external fun load(id:Long, weights:ByteArray, projector:ByteArray, threads:Int, mini:Boolean):Boolean
    external fun reply(id:Long, prompt:ByteArray, jpeg:ByteArray):ByteArray?
    external fun cancel(id:Long)
    external fun destroy(id:Long)
}

/** Calls are serialized by the task. Only the worker process owns native model state. */
internal class OnPhoneModel(
    private val app:Context, private val pack:ModelPack,
    private val bindMs:Long=6_000, private val loadMs:Long=30_000, private val replyMs:Long=45_000,
    private val progress:(String)->Unit={}
) {
    private class Binding:ServiceConnection {
        val connected=kotlinx.coroutines.CompletableDeferred<IVision>()
        @Volatile var lost=false
        var loaded=false
        override fun onServiceConnected(name:ComponentName,service:IBinder) {
            connected.complete(IVision.Stub.asInterface(service))
        }
        private fun disconnected() {
            lost=true
            connected.completeExceptionally(LocalModelProblem("本机识别服务已退出。"))
        }
        override fun onServiceDisconnected(name:ComponentName)=disconnected()
        override fun onBindingDied(name:ComponentName)=disconnected()
        override fun onNullBinding(name:ComponentName)=disconnected()
    }
    private var binding:Binding?=null

    // A blocked Binder call must not be a child job that the deadline needs to join.
    // Cancellation discards its result and releases the only binding to :vision.
    private suspend fun <T:Any> call(ms:Long,step:String,block:()->T):T {
        progress(step)
        return withTimeoutOrNull(ms) {
            suspendCancellableCoroutine<T> { continuation ->
                Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                    if(continuation.isActive) continuation.resumeWith(runCatching(block))
                }
            }
        } ?: throw LocalModelProblem("${step}超时，已停止本轮任务。")
    }

    suspend fun infer(prompt:String,jpeg:ByteArray):String {
        val answer=try {
            val session=binding ?: Binding().also {
                progress("正在启动本机识别服务")
                if(!app.bindService(Intent(app,VisionService::class.java),it,Context.BIND_AUTO_CREATE))
                    throw LocalModelProblem("无法启动本机识别服务。")
                binding=it
            }
            val service=withTimeoutOrNull(bindMs) { session.connected.await() }
                ?: throw LocalModelProblem("本机识别服务启动超时。")
            if(session.lost) throw LocalModelProblem("本机识别服务已退出。")
            if(!session.loaded) {
                when(call(loadMs,"加载 ${pack.title}") { service.load(pack.id) }) {
                    1 -> session.loaded=true
                    -1 -> throw LocalModelProblem("本机模型文件不完整，请重新选择模型。")
                    -2 -> throw LocalModelProblem("无法载入本机推理引擎。")
                    -3 -> throw LocalModelProblem("可用内存不足，请尝试 1B 模型。")
                    else -> throw LocalModelProblem("未能加载模型，请释放内存或选择较小的模型。")
                }
            }
            call(replyMs,"本机模型识别页面") { service.recognize(prompt,binderImage(jpeg)) }
        } catch(e:CancellationException) {
            close()
            throw e
        } catch(e:LocalModelProblem) {
            close()
            throw e
        } catch(_:OutOfMemoryError) {
            close()
            throw LocalModelProblem("识别页面时可用内存不足。")
        } catch(_:Exception) {
            close()
            throw LocalModelProblem("本机识别服务中断，已停止本轮任务。")
        }
        return answer.takeIf { it.isNotBlank() } ?: throw IOException("本机模型未能识别当前页面。")
    }

    fun close() {
        val old=binding ?: return
        binding=null
        old.connected.cancel()
        runCatching { app.unbindService(old) }
    }
}

// Reduce only the copy sent to Binder. Preserve the original bytes as price evidence.
private fun binderImage(jpeg:ByteArray):ByteArray {
    if(jpeg.size<=VisionService.MAX_IMAGE) return jpeg
    val bitmap=BitmapFactory.decodeByteArray(jpeg,0,jpeg.size) ?: throw IOException()
    try {
        val scale=minOf(1.0,1024.0/maxOf(bitmap.width,bitmap.height))
        val small=Bitmap.createScaledBitmap(bitmap,(bitmap.width*scale).toInt().coerceAtLeast(1),
            (bitmap.height*scale).toInt().coerceAtLeast(1),true)
        try {
            val buffer=ByteArrayOutputStream()
            for(quality in listOf(82,60,38)) {
                buffer.reset()
                if(small.compress(Bitmap.CompressFormat.JPEG,quality,buffer) && buffer.size()<=VisionService.MAX_IMAGE)
                    return buffer.toByteArray()
            }
            throw IOException()
        } finally { if(small!==bitmap) small.recycle() }
    } finally { bitmap.recycle() }
}
