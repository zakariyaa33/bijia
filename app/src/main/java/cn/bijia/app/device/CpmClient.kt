package cn.bijia.app.device

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import cn.bijia.app.ai.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import kotlin.random.Random

internal class LocalModelProblem(message:String):IOException(message)

// The answer is only in the image, never in the prompt. No shop or user data is needed.
private fun digitImage(number:Int):ByteArray {
    val bitmap=Bitmap.createBitmap(320,160,Bitmap.Config.ARGB_8888)
    return try {
        val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color=Color.BLACK
            textSize=110f
            textAlign=Paint.Align.CENTER
        }
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            drawText(number.toString(),160f,120f,paint)
        }
        ByteArrayOutputStream().use {
            if(!bitmap.compress(Bitmap.CompressFormat.JPEG,95,it)) throw IOException("测试图生成失败")
            it.toByteArray()
        }
    } finally { bitmap.recycle() }
}

/** MobiInfer serves the model loaded in its app. Compatible servers advertise IDs via /models. */
internal class CpmClient(private val config: DeviceConfig) {
    private val headers = mapOf(
        "Authorization" to "Bearer ${config.cpmToken}",
        "Content-Type" to "application/json"
    )

    suspend fun ready() {
        if(config.model.compatible) {
            val data=request("/v1/models",null,5_000).optJSONArray("data")
            val row=(0 until (data?.length() ?: 0)).mapNotNull { data?.optJSONObject(it) }
                .singleOrNull { it.optString("id")==config.modelId } ?: wrongModel()
            val inputs=row.optJSONObject("architecture")?.optJSONArray("input_modalities")
            if(inputs!=null && (0 until inputs.length()).none { inputs.optString(it)=="image" })
                throw LocalModelProblem("所选模型没有图像输入能力，请检查视觉投影文件。")
            return
        }
        val status = request("/v1/status", null, 5_000)
        if (status.opt("ready") != true) throw LocalModelProblem("请先在 MobiInfer 启动本机 API 服务。")
        checkModel(status.optString("model_id"))
    }

    suspend fun probe(number:Int=Random.nextInt(100,1000)) = withContext(Dispatchers.Default) {
        ready()
        checkDigits(number,digitImage(number))
    }

    internal suspend fun checkDigits(number:Int, jpeg:ByteArray) {
        val answer=complete("""请读出图片中的三位数字，只输出一个 JSON 对象，键为 n，值为该整数。""",jpeg,32)
        val observed=try { JSONObject(answer).optInt("n",-1) } catch(_:JSONException) { -1 }
        if(observed!=number) throw LocalModelProblem("本机模型未通过看图和指令测试，请检查视觉组件或切换模型。")
    }

    suspend fun infer(prompt: String, jpeg: ByteArray): String = withContext(Dispatchers.Default) {
        // Check again before each screenshot in case the user switched models between steps.
        ready()
        complete(prompt,jpeg,512)
    }

    private suspend fun complete(prompt:String,jpeg:ByteArray,limit:Int):String {
        val parts = JSONArray()
            .put(json("type" to "text", "text" to prompt))
            .put(json("type" to "image_url", "image_url" to json(
                "url" to "data:image/jpeg;base64,${Base64.getEncoder().encodeToString(jpeg)}"
            )))
        val body = json(
            "model" to config.modelId,
            "messages" to JSONArray().put(json("role" to "user", "content" to parts)),
            "stream" to false,
            "temperature" to 0,
            "max_tokens" to limit,
            "chat_template_kwargs" to json("enable_thinking" to false)
        )
        val reply = request("/v1/chat/completions", body.toString().toByteArray(), 90_000)
        checkModel(reply.optString("model"))
        val choice = reply.optJSONArray("choices")?.optJSONObject(0)
        if (reply.has("error") || choice?.optString("finish_reason") != "stop") {
            throw LocalModelProblem("端侧模型未完成本次识别，请重试。")
        }
        val text = choice.optJSONObject("message")?.opt("content") as? String
        return text?.trim()?.takeIf { it.isNotEmpty() } ?: throw LocalModelProblem("端侧模型未返回识别结果。")
    }

    private suspend fun request(path: String, body: ByteArray?, timeoutMs: Int): JSONObject {
        val bytes = localRequest(config.cpmPort, path, headers, body, 128 * 1024, timeoutMs)
        return try {
            JSONObject(bytes.toString(Charsets.UTF_8))
        } catch (_: JSONException) {
            throw LocalModelProblem("本机模型服务返回的数据格式异常。")
        }
    }

    private fun checkModel(model: String) {
        // The app uses the catalog ID, while its embedded server defaults to the GGUF filename.
        if(model!=config.modelId && (config.model.compatible || model!=config.model.filename)) wrongModel()
    }

    private fun wrongModel():Nothing =
        throw LocalModelProblem("本机模型与所选的${config.model.title}不一致，请检查加载的模型。")
}
