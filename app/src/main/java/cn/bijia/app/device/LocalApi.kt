package cn.bijia.app.device

import cn.bijia.app.Offer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import kotlin.coroutines.EmptyCoroutineContext

enum class LocalModel(val label:String, val title:String, internal val id:String, internal val filename:String) {
    FLAGSHIP("旗舰 35B","MiniCPM-V 4.7 Q3","minicpm-v-4_7","minicpm47-les-hexagon.gguf"),
    LIGHT("轻量 4B","Qwen3-VL 4B","qwen3-vl-4b-instruct","Qwen3VL-4B-Instruct-Q4_K_M.gguf"),
    MINI("迷你 1B","MiniCPM-V 4.7 1B","minicpm-v-4.7-1b",""),
    CUSTOM("自定义","自定义视觉模型","","");

    val compatible:Boolean get() = this==MINI || this==CUSTOM
}

internal fun validLocalModelId(id:String) = id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:/+-]{0,159}")) &&
    !id.startsWith("sk-") && !id.startsWith("avs_")

data class DeviceConfig(
    val cpmPort:Int, val cpmToken:String, val screenPort:Int, val screenToken:String,
    val model:LocalModel=LocalModel.FLAGSHIP, val customId:String=""
) {
    val modelId:String get() = if(model==LocalModel.CUSTOM) customId else model.id
    init {
        require(cpmPort in 1024..65535 && screenPort in 1024..65535 && screenPort != cpmPort)
        require(cpmToken != screenToken && listOf(cpmToken,screenToken).all {
            it.length in 1..1024 && it.all { c -> c.code in 33..126 } && !it.startsWith("sk-")
        })
        if(model==LocalModel.CUSTOM) {
            require(validLocalModelId(customId) && customId!=cpmToken && customId!=screenToken)
        } else require(customId.isEmpty())
    }
    override fun toString() = "DeviceConfig(redacted)"
}

internal data class Listing(
    val id:String, val platform:String, val title:String, val shop:String,
    val options:List<String>, val offers:List<Offer>
)

// No host, proxy or redirect is ever taken from a model response.
internal suspend fun localRequest(
    port:Int, path:String, headers:Map<String,String>, body:ByteArray?, limit:Int, timeoutMs:Int,
    verify: ((String?, ByteArray) -> Unit)? = null
):ByteArray {
    require(port in 1024..65535 && path.startsWith("/") && !path.startsWith("//") &&
        path.none { it.isISOControl() || it == '\\' } && limit > 0 && timeoutMs > 0)
    return withTimeoutOrNull(timeoutMs.toLong()) {
        suspendCancellableCoroutine { cont ->
            val c = URL("http","127.0.0.1",port,path).openConnection(Proxy.NO_PROXY) as HttpURLConnection
            cont.invokeOnCancellation {
                Dispatchers.IO.dispatch(EmptyCoroutineContext) { runCatching { c.disconnect() } }
            }
            Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                if (!cont.isActive) return@dispatch
                val result = runCatching {
                    try {
                        c.instanceFollowRedirects = false
                        c.useCaches = false
                        c.connectTimeout = minOf(3000,timeoutMs)
                        c.readTimeout = timeoutMs
                        c.requestMethod = if(body==null) "GET" else "POST"
                        c.setRequestProperty("Accept-Encoding","identity")
                        headers.forEach { (k,v) -> c.setRequestProperty(k,v) }
                        if (body != null) {
                            c.doOutput = true
                            c.setFixedLengthStreamingMode(body.size)
                            c.outputStream.use { it.write(body) }
                        }
                        val status=c.responseCode
                        if(status!=200) throw IOException("本机服务请求失败（HTTP $status）")
                        if(c.contentLengthLong>limit) throw IOException("本机响应过大")
                        val bytes=c.inputStream.use { stream ->
                            val out=ByteArrayOutputStream()
                            val buffer=ByteArray(16384)
                            while(true) {
                                val n=stream.read(buffer)
                                if(n<0) break
                                if(!cont.isActive || n>limit-out.size()) throw IOException("本机响应超限")
                                out.write(buffer,0,n)
                            }
                            out.toByteArray()
                        }
                        verify?.invoke(c.getHeaderField("X-VScreen-Proof"),bytes)
                        bytes
                    } finally { c.disconnect() }
                }
                cont.resumeWith(result)
            }
        }
    } ?: throw IOException("本机服务请求超时")
}
