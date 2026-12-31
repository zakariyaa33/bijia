package cn.bijia.app.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import kotlin.coroutines.EmptyCoroutineContext

internal open class ModelProblem(message: String) : IOException(message)
internal class ApiProblem(val status: Int, val parameter: String, message: String) : ModelProblem(message)

internal fun json(vararg fields: Pair<String, Any>): JSONObject =
    JSONObject().apply { fields.forEach { (key, value) -> put(key, value) } }

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else List(length()) { optJSONObject(it) }.filterNotNull()

internal data class Reply(val content: String, val sources: Set<String>, val receipt: String = "") {
    fun data(): JSONObject {
        val start = content.indexOf('{')
        val end = content.lastIndexOf('}')
        if (start >= 0 && end > start) {
            try {
                return JSONObject(content.substring(start, end + 1))
            } catch (_: JSONException) {
                // Do not expose raw responses, which can contain personal information.
            }
        }
        throw IOException("未能解析模型返回的商品信息，请重试或切换模型。")
    }
}

// Only the service response can identify the actual model. Never echo arbitrary proxy
// fields, the requested alias, prompt text, or a full response ID into the activity log.
private val modelName = Regex("""gpt-[0-9]{1,2}(?:\.[0-9]{1,2})?o?(?:-(?:mini|nano|pro|chat|latest|turbo|astra))*(?:-\d{4}-\d{2}-\d{2})?""")
private val responseId = Regex("""resp_[A-Za-z0-9]{12,128}""")

private fun receipt(body: JSONObject): String {
    val name = body.optString("model").takeIf(modelName::matches) ?: "接口未标明 GPT 型号"
    val id = body.optString("id").takeIf(responseId::matches) ?: return name
    return "$name · 回执 …" + id.takeLast(8)
}

/** Responses returns an ordered mix of tool calls, reasoning and final messages. */
internal fun readReply(body: JSONObject): Reply {
    if (body.optString("status") != "completed") {
        throw ModelProblem("模型未完成本次分析，请缩短输入、减少候选商品或稍后重试。")
    }
    val text = StringBuilder()
    val sources = mutableSetOf<String>()
    var searched = false
    for (part in body.optJSONArray("output").objects()) {
        when (part.optString("type")) {
            "web_search_call" -> {
                if (part.optString("status") != "completed") continue
                searched = true
                val action = part.optJSONObject("action") ?: continue
                action.optJSONArray("sources").objects().forEach { sources.add(it.optString("url")) }
                if (action.optString("type") == "open_page") sources.add(action.optString("url"))
            }
            "message" -> {
                if (part.optString("phase") == "commentary") continue
                for (section in part.optJSONArray("content").objects()) {
                    when (section.optString("type")) {
                        "refusal" -> throw ModelProblem("模型未能处理该请求，请检查商品描述和图片。")
                        "output_text" -> {
                            text.append(section.optString("text"))
                            for (ann in section.optJSONArray("annotations").objects()) {
                                if (ann.optString("type") == "url_citation") sources.add(ann.optString("url"))
                            }
                        }
                    }
                }
            }
        }
    }
    if (text.isBlank()) throw ModelProblem("模型未返回可用结果，请重试。")
    sources.remove("")
    return Reply(text.toString().trim(), if (searched) sources else emptySet(), receipt(body))
}

/** No automatic redirects. No blocking socket calls on the activity or accessibility thread. */
internal suspend fun <T> connect(target: URL, block: (HttpsURLConnection) -> T): T =
    suspendCancellableCoroutine { cont ->
        val connection = target.openConnection() as HttpsURLConnection
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        cont.invokeOnCancellation {
            Dispatchers.IO.dispatch(EmptyCoroutineContext) { runCatching { connection.disconnect() } }
        }
        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            if (!cont.isActive) return@dispatch
            val result = runCatching {
                try {
                    block(connection)
                } finally {
                    connection.disconnect()
                }
            }
            cont.resumeWith(result)
        }
    }

internal class Responses(private val key: String, private val model: String, private val endpoint: String) {
    suspend fun request(
        instructions: String,
        input: String,
        image: ByteArray? = null,
        schema: JSONObject? = null,
        domains: List<String> = emptyList(),
        searches: Int = 1,
        tokenLimit: Int = 3000
    ): Reply {
        if (key.isBlank() || key.any { it.code !in 33..126 }) throw IOException("请在设置里填写有效的访问密钥。")
        if (model.isBlank()) throw IOException("请先选择可用模型。")
        val parts = JSONArray().put(json("type" to "input_text", "text" to input))
        if (image != null) {
            if (image.isEmpty() || image.size > 8 * 1024 * 1024) throw IOException("图片无效或超过 8 MB，请重新选择。")
            val data = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(image)
            parts.put(json("type" to "input_image", "image_url" to data, "detail" to "high"))
        }
        val body = json(
            "model" to model.trim(),
            "store" to false,
            "instructions" to instructions,
            "input" to JSONArray().put(json("role" to "user", "content" to parts)),
            "max_output_tokens" to tokenLimit
        )
        if (schema != null) {
            body.put("text", json("format" to json("type" to "json_schema", "name" to "result",
                "strict" to true, "schema" to schema)))
        }
        if (domains.isNotEmpty()) {
            val web = json("type" to "web_search", "external_web_access" to true,
                "filters" to json("allowed_domains" to JSONArray(domains)))
            body.put("tools", JSONArray().put(web))
                .put("tool_choice", "required")
                .put("max_tool_calls", searches)
                .put("include", JSONArray().put("web_search_call.action.sources"))
        }
        return try {
            post(body)
        } catch (e: ApiProblem) {
            // Some models accept search or strict JSON, but not both. Only retry an
            // explicitly rejected format, never an ambiguous, chargeable timeout.
            if (e.status != 400 || schema == null || !(e.parameter == "text" || e.parameter.startsWith("text.format"))) throw e
            body.remove("text")
            body.put("instructions", instructions + "\n请仅输出符合以下 JSON Schema 的 JSON 对象。\n" + schema)
            post(body)
        }
    }

    private suspend fun post(body: JSONObject): Reply = withTimeoutOrNull(110_000L) {
        val target = runCatching { URL(endpoint) }.getOrNull()
        if (target == null || target.protocol != "https" || target.host.isEmpty() ||
            target.userInfo != null || target.ref != null || target.query != null
        ) throw IOException("请使用有效的 HTTPS 接口地址。")
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        try {
            connect(target) { connection ->
                connection.apply {
                    connectTimeout = 15_000
                    readTimeout = 90_000
                    requestMethod = "POST"
                    doOutput = true
                    setFixedLengthStreamingMode(bytes.size)
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer $key")
                }
                connection.outputStream.use { it.write(bytes) }
                val status = connection.responseCode
                if (status !in 200..299) throw problem(status, connection.errorStream)
                val data = connection.inputStream.use { it.readLimited(4 * 1024 * 1024) }
                readReply(JSONObject(data))
            }
        } catch (e: ModelProblem) {
            throw e
        } catch (_: JSONException) {
            throw IOException("接口返回内容无法识别，请核对 Responses 接口地址。")
        } catch (_: SocketTimeoutException) {
            throw IOException("连接 AI 服务超时，请稍后再试。")
        } catch (_: SSLException) {
            throw IOException("无法建立安全连接，请检查网络及接口证书。")
        } catch (_: IOException) {
            throw IOException("无法连接 AI 服务，请检查网络和接口地址。")
        }
    } ?: throw IOException("AI 服务响应超时，请稍后重试。")

    private fun problem(status: Int, stream: InputStream?): ApiProblem {
        val err = runCatching { stream?.use { JSONObject(it.readLimited(65536)).optJSONObject("error") } }.getOrNull()
        val hint = when (status) {
            400, 422 -> "请求参数不兼容，请选用支持图片、联网和结构化输出的模型。"
            401 -> "访问密钥无效或已过期，请在设置中更新。"
            403 -> "该服务或模型当前不可用，请检查账户权限与服务可用地区。"
            404 -> "找不到模型或接口，请检查模型名称和 Responses 地址。"
            408, 504 -> "服务处理超时，请稍后再试。"
            413 -> "图片或对话过长，请缩小图片或开启新对话。"
            429 -> if (err?.optString("code") == "insufficient_quota")
                "API 额度不足，请检查账户余额和预算。" else "请求过于频繁或额度不足，请稍后重试。"
            in 300..399 -> "接口发生重定向，已停止请求以保护密钥。"
            in 500..599 -> "AI 服务暂不可用，请稍后重试。"
            else -> "请求失败，请检查接口设置。"
        }
        return ApiProblem(status, err?.optString("param").orEmpty(), "$hint（HTTP $status）")
    }
}

internal fun InputStream.readLimited(limit: Int): String {
    val reader = bufferedReader(Charsets.UTF_8)
    val buffer = CharArray(4096)
    val output = StringBuilder()
    while (true) {
        val count = reader.read(buffer)
        if (count == -1) return output.toString()
        if (output.length + count > limit) throw ModelProblem("接口响应过大，请缩小搜索范围。")
        output.append(buffer, 0, count)
    }
}
