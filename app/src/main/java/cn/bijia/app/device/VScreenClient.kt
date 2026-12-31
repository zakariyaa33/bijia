package cn.bijia.app.device

import cn.bijia.app.platforms
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

internal val screenTokenPattern = Regex("""avs_([a-z0-9]{4,12})_([a-zA-Z0-9]{16,64})""")
internal class ScreenInterrupted(message:String):IOException(message)

internal data class VScreenElement(
    val n: Int, val text: String, val x: Int, val y: Int, val clickable: Boolean,
    val editable: Boolean = false, val focused: Boolean = false, val source: String = "",
    val card: Int = 0, val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0,
    val selected: Boolean = false
)

internal data class VScreenFrame(
    val app: String, val width: Int, val height: Int,
    val elements: List<VScreenElement>, val jpeg: ByteArray = byteArrayOf()
) {
    val text: String = elements.map { it.text }.filter { it.isNotBlank() }.joinToString("\n")
}

internal fun VScreenFrame.visualGrid(query:String?):Boolean =
    app==platforms["拼多多"] && !query.isNullOrBlank() && elements.none { it.editable } &&
        elements.any { it.text==query && it.y < height*.15 } &&
        listOf("综合","销量","筛选").all { title -> elements.any { it.text==title && it.y < height*.25 } }

internal interface Screen {
    val supportsLiveDetails:Boolean get()=false
    suspend fun openCard(frame:VScreenFrame,card:Int):VScreenFrame = fail("当前副屏不支持打开商品卡片")
    suspend fun readCards(frame:VScreenFrame):VScreenFrame = frame
    suspend fun launch(pkg: String): VScreenFrame
    suspend fun look(): VScreenFrame
    suspend fun capture(frame: VScreenFrame): VScreenFrame = frame
    suspend fun tap(n: Int): VScreenFrame
    suspend fun type(text: String): VScreenFrame
    suspend fun enter(): VScreenFrame
    suspend fun swipe(up: Boolean = true): VScreenFrame
    suspend fun back(): VScreenFrame
    suspend fun release()
}

/** One sequential shopping task on Agent-VScreen's virtual display. No arbitrary command or URL input. */
internal class VScreenClient(config: DeviceConfig) : Screen {
    private val port = config.screenPort
    private val session = "bijia-" + UUID.randomUUID()
    private val tokenId: String
    private val key: String
    private var pkg: String? = null
    private var generation: String? = null
    private var last: VScreenFrame? = null
    private var shot: String? = null

    init {
        val parts = screenTokenPattern.matchEntire(config.screenToken)
            ?: throw IOException("请填写 Agent-VScreen 的独立 avs_ 令牌。")
        tokenId = parts.groupValues[1]
        key = sha256(parts.groupValues[2].toByteArray())
    }

    override suspend fun launch(pkg: String): VScreenFrame {
        require(pkg in platforms.values) { "仅支持指定商城。" }
        check(this.pkg == null)
        this.pkg = pkg
        return frame(run("launch", pkg))
    }

    override suspend fun look(): VScreenFrame {
        check(pkg != null)
        last = null
        return frame(run("act", "--bare"))
    }

    override suspend fun tap(n: Int): VScreenFrame {
        require(last?.elements?.singleOrNull { it.n == n } != null) { "该元素已失效，请重新核价。" }
        return act("tap #$n")
    }

    override suspend fun type(text: String): VScreenFrame {
        // The server parses a step language even for JSON argv. Never interpolate model commands.
        require(text.isNotBlank() && Regex("""[\p{L}\p{N} +_./()（）\-×*·%]{1,100}""").matches(text)) {
            "请使用简短的商品搜索词。"
        }
        return act("type \"$text\"")
    }

    override suspend fun enter() = act("key enter")
    override suspend fun back() = act("key back")
    override suspend fun swipe(up: Boolean) = act(
        if (up) "swipe 50% 75% 50% 30% 400ms" else "swipe 50% 30% 50% 75% 400ms"
    )

    private suspend fun act(step: String): VScreenFrame {
        check(last != null) { "副屏页面已失效。" }
        last = null
        // app: also matches background task names. The slash targets the foreground pkg/Activity.
        // --bare disables saved before/after steps. A false if-condition is still an HTTP success.
        val reply = run("act", "if app:$pkg/ { $step }", "--bare", "--full")
        screen(reply)
        val steps = reply.optJSONArray("steps")
        if (steps == null || (0 until steps.length()).none { i ->
                val s = steps.optJSONObject(i)
                s?.optString("n") == "1.1" && s.optString("status") == "done"
            }) throw IOException("副屏未执行操作，已停止核价。")
        // An action can return a partial crop or no image, even with --full. A step-free act
        // obtains the current full view and element numbering, without replaying the action.
        return look()
    }

    override suspend fun release() {
        if (pkg == null) return
        last = null
        pkg = null
        // Only end our own turn. 'stop --force' can close a main-screen app and 'release'
        // can destroy a display the user just took over.
        run("done")
    }

    private fun screen(reply: JSONObject): JSONObject {
        val screen = reply.optJSONObject("screen")
        if (screen == null || screen.optString("app") != pkg) {
            throw IOException("副屏当前应用与目标商城不一致，已停止核价。")
        }
        val current = screen.opt("generation")?.toString()
        if (generation != null && current != generation) throw IOException("副屏已重建，请重新核价。")
        generation = current
        return screen
    }

    private fun frame(reply: JSONObject): VScreenFrame {
        val s = screen(reply)
        val elements = s.optJSONArray("elements") ?: throw IOException("副屏未返回页面元素。")
        val width = s.optInt("width")
        val height = s.optInt("height")
        if (width <= 0 || height <= 0) throw IOException("副屏尺寸无效。")
        val items = (0 until elements.length()).mapNotNull { i ->
            val row = elements.optJSONObject(i) ?: return@mapNotNull null
            if (row.optBoolean("password")) throw IOException("副屏出现密码输入框，已停止核价。")
            val n = row.optInt("n")
            val x = row.optInt("x", -1)
            val y = row.optInt("y", -1)
            if (n <= 0 || x !in 0 until width || y !in 0 until height) return@mapNotNull null
            val editable = row.optBoolean("input")
            val label = row.optString("text").ifBlank { row.opt("hint") as? String ?: "" }
            VScreenElement(n, label, x, y, editable || row.optBoolean("tappable") || row.optBoolean("clickable"),
                editable, row.optBoolean("focused"), row.optString("source"))
        }
        // The server can advertise its configured port instead of its actual listening port.
        // Only extract a known shot path. Never follow a returned URL or change the destination.
        shot = Regex("""http://127\.0\.0\.1:\d{1,5}(/v2/shot/vscreen_[A-Za-z0-9_-]+\.jpg)""")
            .matchEntire(s.optString("image"))?.groupValues?.get(1)
        return VScreenFrame(s.getString("app"), width, height, items).also { last = it }
    }

    // Search, focus, refresh and tap guards only need nodes. Download a JPEG for vision on demand.
    override suspend fun capture(frame: VScreenFrame): VScreenFrame {
        check(frame === last) { "副屏页面已失效。" }
        if (frame.jpeg.isNotEmpty()) return frame
        val path = shot ?: throw IOException("副屏未返回有效截图。")
        val jpeg = request(path, null, 8 * 1024 * 1024, 10_000)
        if (jpeg.size < 4 || jpeg[0] != 0xff.toByte() || jpeg[1] != 0xd8.toByte()) {
            throw IOException("副屏截图格式无效。")
        }
        return frame.copy(jpeg = jpeg).also { last = it }
    }

    private suspend fun run(vararg args: String): JSONObject {
        val id = UUID.randomUUID().toString()
        val body = JSONObject().put("session", session).put("request_id", id)
            .put("args", JSONArray(args.toList())).toString().toByteArray()
        val bytes = request("/v2/run", body, 2 * 1024 * 1024, if (args.first() == "done") 5_000 else 75_000)
        val reply = try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (_: org.json.JSONException) {
            throw IOException("副屏返回内容无法识别。")
        }
        if (reply.optString("session") != "$tokenId.$session" || reply.optString("request_id") != id ||
            reply.optBoolean("replayed")) throw IOException("副屏会话或请求不匹配。")
        val notes = reply.optJSONArray("notes")
        val changed = notes != null && (0 until notes.length()).any {
            notes.optJSONObject(it)?.optString("code") == "MAIN_SCREEN_CHANGED"
        }
        if (changed) throw ScreenInterrupted("主屏发生变化，已停止核价。")
        if (reply.opt("ok") != true || reply.optInt("exit", -1) != 0) {
            val code = reply.optString("code").takeIf { Regex("[A-Z0-9_]{1,48}").matches(it) } ?: "UNKNOWN"
            if (code=="USER_TAKEOVER") throw ScreenInterrupted("你已接管副屏，已停止核价。")
            throw IOException("副屏操作未完成（$code）。")
        }
        return reply
    }

    // Agent-VScreen HTTP v2 §7.2. Sign the exact request bytes and check the nonce-bound
    // proof on JSON and JPEG responses before exposing them to the caller.
    private suspend fun request(path: String, body: ByteArray?, limit: Int, timeoutMs: Int): ByteArray {
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val time = System.currentTimeMillis() / 1000
        val method = if (body == null) "GET" else "POST"
        val signature = sha256("$key\n$time\n$nonce\n$method\n$path\n${sha256(body ?: byteArrayOf())}\n$key".toByteArray())
        val headers = mapOf("Content-Type" to "application/json", "X-VScreen-Key" to tokenId, "X-VScreen-Time" to time.toString(),
            "X-VScreen-Nonce" to nonce, "X-VScreen-Sign" to signature)
        return localRequest(port, path, headers, body, limit, timeoutMs) { proof, bytes ->
            val expected = sha256("$key\n$nonce\nresp\n${sha256(bytes)}\n$key".toByteArray())
            if (proof == null || !MessageDigest.isEqual(expected.toByteArray(), proof.toByteArray())) {
                throw IOException("副屏服务签名校验失败。")
            }
        }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }
}
