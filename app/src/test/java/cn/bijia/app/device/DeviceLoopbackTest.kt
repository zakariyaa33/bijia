package cn.bijia.app.device

import cn.bijia.app.Plan
import cn.bijia.app.ai.json
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest
import java.util.Base64

/** Only the two loopback servers and the final planning decision are simulated. */
class DeviceLoopbackTest {
    private val pkg = "com.jingdong.app.mall"
    private val secret = "SyntheticScreenSecret"
    private val key = hash(secret.toByteArray())
    private fun hash(data: ByteArray) = BigInteger(1, MessageDigest.getInstance("SHA-256").digest(data))
        .toString(16).padStart(64, '0')

    private val pages = listOf(
        listOf("推荐关键词", "消息"),
        listOf("搜索商品"),
        listOf("手机 A"),
        listOf("综合", "筛选", "手机 A 国行", "¥3299"),
        listOf("手机 A 国行", "品牌旗舰店", "已选：256GB", "到手价 ¥3299", "512GB", "商品详情")
    )
    private var page = -1
    private val downloads = mutableListOf<Int>()
    private var session: String? = null
    private fun image(index: Int) = byteArrayOf(-1, -40, index.toByte(), -1, -39)

    private fun command(body: JSONObject): JSONObject {
        val sid = body.getString("session")
        if (session == null) session = sid
        assertEquals(session, sid)
        val args = body.getJSONArray("args")
        val reply = json("session" to "test.$sid", "request_id" to body.getString("request_id"), "ok" to true, "exit" to 0)
        when (args.getString(0)) {
            "launch" -> { assertEquals(pkg, args.getString(1)); page = 0 }
            "done" -> { assertEquals(4, page); page++; return reply }
            "act" -> if (args.getString(1) != "--bare") {
                val action = listOf("tap #1", "type \"手机 A\"", "key enter", "tap #3")[page]
                assertEquals("if app:$pkg/ { $action }", args.getString(1))
                page++
                reply.put("steps", JSONArray("""[{"n":"1","status":"done"},{"n":"1.1","status":"done"}]"""))
            }
            else -> error("Unexpected screen command")
        }
        val elements = pages[page].mapIndexed { i, label ->
            json("n" to i+1, "x" to 300, "y" to 100+i*150, "text" to label, "source" to "accessibility",
                "tappable" to true, "input" to (page in 1..2), "focused" to (page in 1..2))
        }
        return reply.put("screen", json("app" to pkg, "width" to 1080, "height" to 2000, "generation" to 1,
            "elements" to JSONArray(elements), "image" to "http://127.0.0.1:18765/v2/shot/vscreen_$page.jpg"))
    }

    private fun screen(r: LocalHttpStub.Request): LocalHttpStub.Reply {
        val nonce = r.headers.getValue("x-vscreen-nonce")
        val signature = listOf(key, r.headers.getValue("x-vscreen-time"), nonce, r.method, r.path, hash(r.body), key)
        assertEquals(hash(signature.joinToString("\n").toByteArray()), r.headers["x-vscreen-sign"])
        val bytes = when (r.path) {
            "/v2/run" -> command(JSONObject(String(r.body, Charsets.UTF_8))).toString().toByteArray()
            "/v2/shot/vscreen_$page.jpg" -> image(page).also { downloads.add(page) }
            else -> error("Unexpected screen request")
        }
        return LocalHttpStub.Reply(bytes, hash("$key\n$nonce\nresp\n${hash(bytes)}\n$key".toByteArray()))
    }

    private var inferences = 0
    private fun model(r: LocalHttpStub.Request): LocalHttpStub.Reply {
        assertEquals("Bearer local-model", r.headers["authorization"])
        val id = LocalModel.MINI.id
        if (r.path == "/v1/models") return LocalHttpStub.Reply("""{"data":[{"id":"$id"}]}""".toByteArray())
        assertEquals("/v1/chat/completions", r.path)
        val request = JSONObject(String(r.body, Charsets.UTF_8))
        assertEquals(id, request.getString("model"))
        val parts = request.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        val jpeg = image(if (inferences++ == 0) 0 else 4)
        assertEquals("data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg),
            parts.getJSONObject(1).getJSONObject("image_url").getString("url"))
        val text = if (inferences == 1) """{"text":"推荐关键词","n":1}""" else
            """{"title":1,"shop":2,"selected":3,"price":4,"options":[5],"match":true}"""
        val choice = json("finish_reason" to "stop", "message" to json("content" to text))
        return LocalHttpStub.Reply(json("model" to id, "choices" to JSONArray().put(choice)).toString().toByteArray())
    }

    @Test fun signedShopVisitSendsCurrentImagesRecordsPriceAndEndsTurn() = runBlocking {
        val logs = mutableListOf<String>()
        var reviewed = false
        val items = LocalHttpStub(::screen).use { output ->
            LocalHttpStub(::model).use { vision ->
                val config = DeviceConfig(vision.port, "local-model", output.port, "avs_test_$secret", LocalModel.MINI)
                DeviceRun({ VScreenClient(config) }, CpmClient(config)::infer, { _, listings ->
                    assertEquals(listOf("512GB"), listings.single().options)
                    reviewed = true
                    emptyList()
                }, {}, { logs.add(it) }, { offer, shot ->
                    assertArrayEquals(image(4), shot)
                    offer.copy(evidence = "detail")
                }, {}).collect(Plan("手机 A", "国行"), listOf("京东"), "快速")
            }
        }
        assertEquals(logs.toString(), 5, page)
        assertEquals(2, inferences)
        assertEquals(listOf(0,4),downloads)
        assertTrue(reviewed)
        val offer = items.single().offers.single()
        assertEquals(3299.0, offer.price, 0.0)
        assertEquals("256GB", offer.spec)
        assertEquals("detail", offer.evidence)
        assertFalse(offer.verified)
    }
}
