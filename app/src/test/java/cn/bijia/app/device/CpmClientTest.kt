package cn.bijia.app.device

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue

class CpmClientTest {
    private data class Request(val method: String, val path: String, val auth: String?, val body: String)

    private val requests = LinkedBlockingQueue<Request>()
    private val replies = LinkedBlockingQueue<String>()
    private val server = LocalHttpStub {
        requests.add(Request(it.method, it.path, it.headers["authorization"], String(it.body, Charsets.UTF_8)))
        LocalHttpStub.Reply((replies.poll() ?: "{}").toByteArray())
    }
    private val client = CpmClient(DeviceConfig(server.port, "cpm-test", 18080, "screen-test"))
    private val status = """{"ready":true,"model_id":"minicpm47-les-hexagon.gguf"}"""
    private val reply = """{"model":"minicpm47-les-hexagon.gguf","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"  98元  "}}]}"""
    private val jpeg = byteArrayOf(-1, -40, -1, -39)

    @After fun stop() = server.close()

    @Test fun sendsOneJpegWithTheLocalKeyAndThinkingOff() = runBlocking {
        replies.add(status)
        replies.add(reply)
        assertEquals("98元", client.infer("读价格", jpeg))
        assertEquals(Request("GET", "/v1/status", "Bearer cpm-test", ""), requests.remove())
        val post = requests.remove()
        assertEquals("POST", post.method)
        assertEquals("/v1/chat/completions", post.path)
        assertEquals("Bearer cpm-test", post.auth)
        val json = JSONObject(post.body)
        assertEquals("minicpm-v-4_7", json.getString("model"))
        assertFalse(json.getBoolean("stream"))
        assertFalse(json.getJSONObject("chat_template_kwargs").getBoolean("enable_thinking"))
        val parts = json.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals(2, parts.length())
        assertEquals("读价格", parts.getJSONObject(0).getString("text"))
        val image = parts.getJSONObject(1)
        assertEquals("image_url", image.getString("type"))
        assertEquals("data:image/jpeg;base64,/9j/2Q==", image.getJSONObject("image_url").getString("url"))
    }

    @Test fun rechecksReadinessAndNeverSendsScreenToOtherModels() {
        replies.add("""{"ready":true,"model_id":"minicpm-v-4_7"}""")
        runBlocking { client.ready() }
        for (invalid in listOf(status.replace("true", "false"),
            status.replace("minicpm47-les-hexagon.gguf", "q2k-full"), "{}")) {
            replies.add(invalid)
            assertThrows(IOException::class.java) { runBlocking { client.infer("读价格", jpeg) } }
        }
        assertEquals(4, requests.size)
        assertTrue(requests.all { it.method == "GET" && it.body.isEmpty() })
    }

    @Test fun refusesModelChangesTruncationAndInvalidContent() {
        for (invalid in listOf(reply.replace("minicpm47-les-hexagon.gguf", "other"),
            reply.replace("stop", "length"), reply.replace("\"  98元  \"", "null"), "private-data")) {
            replies.add(status)
            replies.add(invalid)
            val error = assertThrows(IOException::class.java) { runBlocking { client.infer("读价格", jpeg) } }
            assertFalse(error.message.orEmpty().contains("private-data"))
        }
    }

    @Test fun lightModelUsesMobiInferButCannotSendImageToFlagship() {
        val light=CpmClient(DeviceConfig(server.port,"cpm-test",18080,"screen-test",LocalModel.LIGHT))
        replies.add(status)
        assertThrows(LocalModelProblem::class.java) { runBlocking { light.infer("商品",jpeg) } }
        assertEquals("GET",requests.remove().method)
        val name="Qwen3VL-4B-Instruct-Q4_K_M.gguf"
        replies.add(status.replace("minicpm47-les-hexagon.gguf",name))
        replies.add(reply.replace("minicpm47-les-hexagon.gguf",name))
        assertEquals("98元", runBlocking { light.infer("商品",jpeg) })
        assertEquals("/v1/status",requests.remove().path)
        assertEquals("qwen3-vl-4b-instruct",JSONObject(requests.remove().body).getString("model"))
    }

    @Test fun oneBAndCustomUseTheExactLocalModelIdAndRequireImageInput() {
        val config=DeviceConfig(server.port,"cpm-test",18080,"screen-test",LocalModel.MINI)
        assertEquals("minicpm-v-4.7-1b",config.modelId)
        for(chosen in listOf(config,config.copy(model=LocalModel.CUSTOM,customId="local/small-vl:Q4"))) {
            val local=CpmClient(chosen)
            val models="""{"data":[{"id":"${chosen.modelId}","architecture":{"input_modalities":["image","text"]}}]}"""
            for(invalid in listOf(models.replace("\"image\",",""),models.replace(chosen.modelId,"other"))) {
                replies.add(invalid)
                assertThrows(LocalModelProblem::class.java) { runBlocking { local.infer("商品",jpeg) } }
                assertEquals("/v1/models",requests.remove().path)
                assertTrue(requests.isEmpty())
            }
            replies.add(models)
            replies.add(reply.replace("minicpm47-les-hexagon.gguf",chosen.modelId))
            assertEquals("98元", runBlocking { local.infer("商品",jpeg) })
            assertEquals("/v1/models",requests.remove().path)
            assertEquals(chosen.modelId,JSONObject(requests.remove().body).getString("model"))
            replies.add(models)
            replies.add(reply)
            assertThrows(LocalModelProblem::class.java) { runBlocking { local.infer("商品",jpeg) } }
            assertEquals(2,requests.size)
            requests.clear()
        }
        for(invalid in listOf("","new id","sk-secret","avs_123","model\nid","cpm-test","a".repeat(161))) {
            assertThrows(IllegalArgumentException::class.java) { config.copy(model=LocalModel.CUSTOM,customId=invalid) }
        }
    }

    @Test fun onlyCorrectDigitsInJsonPassTheLocalVisionProbe() {
        fun result(value:String) = JSONObject(reply).apply {
            getJSONArray("choices").getJSONObject(0).getJSONObject("message").put("content",value)
        }.toString()
        replies.add(result("""{"n":739}"""))
        runBlocking { client.checkDigits(739,jpeg) }
        val sent=JSONObject(requests.remove().body)
        assertFalse(sent.toString().contains("739"))
        assertEquals(32,sent.getInt("max_tokens"))
        for(invalid in listOf("739","ok","{}", """{"n":740}""")) {
            replies.add(result(invalid))
            assertThrows(LocalModelProblem::class.java) { runBlocking { client.checkDigits(739,jpeg) } }
        }
    }
}
