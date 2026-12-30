package cn.bijia.app.offline

import androidx.annotation.Keep
import cn.bijia.app.device.LocalModelProblem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

@Keep
private object NativeEngine {
    init { System.loadLibrary("bijia_vision") }
    external fun create(): Long
    external fun load(id:Long, weights:ByteArray, projector:ByteArray, threads:Int, mini:Boolean):Boolean
    external fun reply(id:Long, prompt:ByteArray, jpeg:ByteArray):ByteArray?
    external fun cancel(id:Long)
    external fun destroy(id:Long)
}

/** One lazy model instance per search. Cancellation sets a native flag, freeing waits for decode. */
internal class OnPhoneModel(private val pack:ModelPack, private val store:ModelStore) {
    private val lock=Any()
    private var handle=0L
    private var ready=false

    private fun answer(prompt:String,jpeg:ByteArray):String {
        if(!store.installed(pack)) throw LocalModelProblem("模型尚未准备好，请重新选择模型。")
        val id=synchronized(lock) {
            if(handle==0L) handle=NativeEngine.create()
            handle
        }
        if(id==0L) throw LocalModelProblem("本机推理引擎初始化失败。")
        if(!ready) {
            val cores=Runtime.getRuntime().availableProcessors().coerceIn(1,4)
            ready=NativeEngine.load(id,store.fileFor(pack.weights).absolutePath.toByteArray(),
                store.fileFor(pack.vision).absolutePath.toByteArray(),cores,pack.id.startsWith("minicpm"))
            if(!ready) throw LocalModelProblem("未能加载模型，请释放内存或选择较小的模型。")
        }
        return NativeEngine.reply(id,prompt.toByteArray(),jpeg)?.toString(Charsets.UTF_8)
            ?: throw java.io.IOException("本机模型未能识别当前内容，请换用更明确的商品名或型号。")
    }

    suspend fun infer(prompt:String,jpeg:ByteArray):String = withContext(Dispatchers.Default) {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                synchronized(lock) { if(handle!=0L) NativeEngine.cancel(handle) }
            }
            if(continuation.isActive) {
                val result=runCatching { answer(prompt,jpeg) }.recoverCatching {
                    when(it) {
                        is LinkageError -> throw LocalModelProblem("本机引擎需要支持 ARM64 的安卓手机。")
                        is OutOfMemoryError -> throw LocalModelProblem("可用内存不足，请尝试 1B 模型。")
                        else -> throw it
                    }
                }
                continuation.resumeWith(result)
            }
        }
    }

    suspend fun close() = withContext(Dispatchers.Default+NonCancellable) {
        val id=synchronized(lock) { handle.also { handle=0; ready=false } }
        if(id!=0L) NativeEngine.destroy(id)
    }
}
