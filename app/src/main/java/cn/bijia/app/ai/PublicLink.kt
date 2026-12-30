package cn.bijia.app.ai

import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.URI
import java.net.URL
import java.nio.charset.Charset

/**
 * Resolve only known product or share paths. The model never receives a share token.
 * No WebView, scripts, browser session, account headers or arbitrary redirect targets.
 */
internal object PublicLink {
    private val compact = Regex("""/[A-Za-z0-9._-]{2,180}""")
    private val pddToken = Regex("""ps=[A-Za-z0-9_-]{2,160}""")
    private val pageTitle = Regex("""(?is)<title[^>]*>([^<]{1,350})</title>""")
    private val invalid = Regex("""登录|注册|验证|访问受限|异常|错误|不存在|已失效|无权|已下架|404|跳转|请稍候|淘！我喜欢|打开APP""",
        RegexOption.IGNORE_CASE)

    internal fun target(value: String, site: String): String? {
        if (ProductLinks.platform(value) != site) return null
        ProductLinks.product(value, site)?.let { return it }
        val uri = URI(value)
        val host = uri.host.lowercase()
        val path = uri.rawPath
        val base = "https://" + host + path
        return when {
            host in listOf("m.tb.cn", "e.tb.cn", "u.jd.com", "3.cn", "p.pinduoduo.com", "pdd.cn") &&
                compact.matches(path) && !path.contains("..") -> base
            host == "mobile.yangkeduo.com" && path in listOf("/goods.html", "/goods2.html") -> {
                uri.rawQuery.orEmpty().split('&').singleOrNull { pddToken.matches(it) }?.let { base + "?" + it }
            }
            else -> null
        }
    }

    internal fun title(header: String): String {
        val value = pageTitle.find(header)?.groupValues?.get(1)?.trim().orEmpty()
            .replace(Regex("""\s+"""), " ").replace("&amp;", "&")
        return if (value.length < 8 || invalid.containsMatchIn(value) || ProductLinks.find(value).any()) "" else value.take(150)
    }

    data class Item(val sku: String?, val title: String)
    private data class Page(val redirect: String? = null, val title: String = "")

    suspend fun lookup(value: String, site: String): Item {
        var current = target(value, site) ?: return Item(null, "")
        val visited = mutableSetOf<String>()
        var sku = ProductLinks.product(current, site)
        val title = withTimeoutOrNull(9000L) {
            repeat(4) {
                if (!visited.add(current)) return@withTimeoutOrNull ""
                val page = try {
                    connect(URL(current)) { conn ->
                        conn.connectTimeout = 3500
                        conn.readTimeout = 3500
                        conn.setRequestProperty("Accept", "text/html")
                        when (conn.responseCode) {
                            301, 302, 303, 307, 308 -> Page(redirect = conn.getHeaderField("Location"))
                            200 -> {
                                if (sku == null) return@connect Page()
                                val encoding = if (conn.contentType.orEmpty().contains("gb", true)) Charset.forName("GB18030")
                                    else Charsets.UTF_8
                                val head = StringBuilder()
                                conn.inputStream.bufferedReader(encoding).use { reader ->
                                    val buf = CharArray(2048)
                                    while (head.length < 32_768) {
                                        val n = reader.read(buf)
                                        if (n < 0) break
                                        head.append(buf, 0, n)
                                        if (head.contains("</title>", true) || head.contains("</head>", true)) break
                                    }
                                }
                                Page(title = title(head.toString()))
                            }
                            else -> Page()
                        }
                    }
                } catch (_: IOException) {
                    return@withTimeoutOrNull ""
                }
                val location = page.redirect ?: return@withTimeoutOrNull page.title
                val resolved = runCatching { URI(current).resolve(location).toString() }.getOrNull()
                    ?: return@withTimeoutOrNull ""
                current = target(resolved, site) ?: return@withTimeoutOrNull ""
                val next = ProductLinks.product(current, site)
                if (sku != null && sku != next) return@withTimeoutOrNull ""
                sku = next
            }
            ""
        }
        return Item(sku, title.orEmpty())
    }
}
