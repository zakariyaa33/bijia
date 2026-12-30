package cn.bijia.app.offline

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.IBinder
import kotlin.system.exitProcess

/** Native calls run on Binder threads in a private process, never in the UI process.
 * The main thread remains free to end the process if native code stops responding. */
class VisionService : Service() {
    private var handle=0L
    private var loaded:String?=null
    private val engine=object:IVision.Stub() {
        @Synchronized override fun load(modelId:String):Int {
            if(loaded==modelId) return 1
            if(handle!=0L) return 0
            val pack=modelPacks.singleOrNull { it.id==modelId } ?: return 0
            val store=ModelStore(this@VisionService)
            if(!store.installed(pack)) return -1
            return try {
                val id=NativeEngine.create()
                if(id==0L) return 0
                handle=id
                val ok=NativeEngine.load(id,store.fileFor(pack.weights).absolutePath.toByteArray(),
                    store.fileFor(pack.vision).absolutePath.toByteArray(),
                    Runtime.getRuntime().availableProcessors().coerceIn(1,4),pack.id.startsWith("minicpm"))
                if(ok) { loaded=modelId; 1 } else 0
            } catch(_:LinkageError) { -2 }
            catch(_:OutOfMemoryError) { -3 }
        }

        @Synchronized override fun recognize(prompt:String,jpeg:ByteArray):String {
            if(loaded==null || prompt.length !in 1..MAX_PROMPT || jpeg.size>MAX_IMAGE) return ""
            return NativeEngine.reply(handle,prompt.toByteArray(),jpeg)?.toString(Charsets.UTF_8).orEmpty()
        }
    }

    override fun onBind(intent:Intent):IBinder=engine
    override fun onDestroy() {
        super.onDestroy()
        // The process exclusively owns the mappings and buffers. Do not free them from
        // another thread while the native encoder/decoder may still be using them.
        if(Application.getProcessName()=="$packageName:vision") exitProcess(0)
    }

    internal companion object {
        const val MAX_PROMPT=16_384
        const val MAX_IMAGE=512*1024
    }
}
