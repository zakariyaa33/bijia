package cn.bijia.app.ai

import cn.bijia.app.defaultModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.SSLException

/** The account catalog has no capability flags. Ordering is a hint, never a compatibility test. */
object ModelCatalog {
    private val preferred = listOf(defaultModel, "gpt-5.4")
    private val snapshot = Regex("""-\d{4}-\d{2}-\d{2}$""")
    private val general = Regex("""(?:gpt-[456](?:\.\d+|o)?(?:-(?:mini|nano))?|o[134](?:-mini)?)""")
    private val id = Regex("""[^\s\p{Cc}\p{Cf}]{1,512}""")

    suspend fun list(token: String, endpoint: String): List<String> = withContext(Dispatchers.IO) {
        withTimeoutOrNull(30_000L) {
            try {
                load(token, endpoint) { url ->
                    connect(url) { connection ->
                        connection.requestMethod = "GET"
                        connection.connectTimeout = 8000
                        connection.readTimeout = 15_000
                        connection.setRequestProperty("Accept", "application/json")
                        connection.setRequestProperty("Authorization", "Bearer $token")
                        val status = connection.responseCode
                        if (status != 200) throw failure(status)
                        JSONObject(connection.inputStream.use { it.readLimited(8 * 1024 * 1024) })
                    }
                }
            } catch (e: ModelProblem) {
                throw e
            } catch (_: JSONException) {
                throw ModelProblem("模型列表格式异常，请检查接口地址。")
            } catch (_: SSLException) {
                throw ModelProblem("无法安全连接模型列表接口，请检查证书和网络。")
            } catch (_: SocketTimeoutException) {
                throw ModelProblem("获取模型列表超时，请重试。")
            } catch (_: IOException) {
                throw ModelProblem("无法连接模型列表接口，请检查网络和地址。")
            }
        } ?: throw ModelProblem("获取模型列表超时，请重试。")
    }

    /** All requests, including pagination, use the validated original host and port. */
    internal suspend fun load(token: String, endpoint: String, get: suspend (URL) -> JSONObject): List<String> {
        if (token.length !in 1..1024 || token.any { it.code !in 33..126 })
            throw ModelProblem("请填写有效的 API 密钥或后端令牌。")
        val origin = runCatching { URI(endpoint.trim()) }.getOrNull()
        if (origin == null || origin.scheme != "https" || origin.host.isNullOrBlank() ||
            origin.rawUserInfo != null || origin.rawQuery != null || origin.rawFragment != null ||
            origin.port == 0 || origin.port > 65535 || !origin.rawPath.trimEnd('/').endsWith("/responses") ||
            origin.normalize().rawPath != origin.rawPath
        ) throw ModelProblem("请填写以 /responses 结尾的完整 HTTPS 地址。")
        val official = origin.host.equals("api.openai.com", true) && origin.port in setOf(-1, 443)
        if (!official && token.startsWith("sk-")) throw ModelProblem("个人后端仅可使用专用令牌。")
        val path = origin.rawPath.trimEnd('/').removeSuffix("responses") + "models"
        val base = "https://" + origin.rawAuthority + path
        val seen = mutableSetOf<String>()
        val ids = mutableSetOf<String>()
        var query = ""
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = get(URL(base + query))
            val rows = page.optJSONArray("data") ?: throw ModelProblem("接口未返回模型列表，请检查地址和权限。")
            for (item in rows.objects()) {
                val name = item.opt("id") as? String ?: continue
                if (id.matches(name) && name!=token && (token.length<12 || !name.contains(token))) ids.add(name)
            }
            if (page.has("has_more") && page.opt("has_more") !is Boolean)
                throw ModelProblem("模型列表分页格式异常，请检查接口。")
            if (!page.optBoolean("has_more", false)) break
            val after = page.opt("last_id") as? String
            if (after == null || !id.matches(after) || !seen.add(after) || seen.size > 100)
                throw ModelProblem("模型列表分页异常，请稍后重新获取。")
            query = "?after=" + URLEncoder.encode(after, "UTF-8")
        }
        return ids.sortedWith(compareBy<String> { rank(it) }.thenBy { it })
    }

    private fun rank(value: String): Int {
        val alias = value.replace(snapshot, "")
        val position = preferred.indexOf(alias)
        return when {
            position >= 0 -> position * 2 + if (alias == value) 0 else 1
            general.matches(alias) -> 10
            else -> 20
        }
    }

    internal fun failure(status: Int): ModelProblem {
        val message = when (status) {
            401 -> "密钥或令牌无效，请检查后重试。"
            403 -> "没有读取模型列表的权限，请检查密钥权限和服务可用地区。"
            404, 405 -> "未找到模型列表接口，请检查后端是否开放 GET /models。"
            429 -> "获取模型列表过于频繁，请稍后重试。"
            in 300..399 -> "模型接口要求跳转，已停止以保护凭据。"
            in 500..599 -> "模型列表服务暂不可用，请稍后重试。"
            else -> "无法获取模型列表，请检查设置。"
        }
        return ApiProblem(status, "models", "$message（HTTP $status）")
    }
}
