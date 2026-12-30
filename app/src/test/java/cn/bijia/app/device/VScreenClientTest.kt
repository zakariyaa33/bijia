package cn.bijia.app.device

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

class VScreenClientTest {
    private val pkg = "com.jingdong.app.mall"

    @Test fun signedSessionReadsFullPicturesAndExecutesOnlyGuardedActions() = runBlocking {
        Fixture().use { api ->
            val client = api.client()
            val first = client.launch(pkg)
            assertEquals("搜索\n测试商品", first.text)
            assertTrue(first.elements.first().let { it.clickable && it.editable && it.focused && it.n == 3 })
            assertEquals("accessibility", first.elements.first().source)
            assertEquals("ocr", first.elements.last().source)
            assertEquals(0,api.shots)
            val withImage=client.capture(first)
            assertArrayEquals(api.jpeg, withImage.jpeg)
            assertSame(withImage,client.capture(withImage))
            client.tap(3)
            assertTrue(runCatching { client.capture(withImage) }.isFailure)
            client.type("PS5 光驱版")
            client.enter()
            client.swipe()
            client.back()
            client.release()
            client.release()
            assertEquals(listOf("launch", pkg), api.calls.first())
            val actions = listOf("tap #3", "type \"PS5 光驱版\"", "key enter", "swipe 50% 75% 50% 30% 400ms", "key back")
            actions.forEachIndexed { idx, step ->
                assertEquals(listOf("act", "if app:$pkg/ { $step }", "--bare", "--full"), api.calls[1 + idx * 2])
                assertEquals(listOf("act", "--bare"), api.calls[2 + idx * 2])
            }
            assertEquals(listOf("done"), api.calls.last())
            assertEquals(12, api.calls.size)
            assertEquals(1, api.shots)
        }
    }

    @Test fun rejectsInjectedStepsAndUnknownTargetsBeforeSending() = runBlocking {
        Fixture().use { api ->
            val c = api.client()
            assertTrue(runCatching { c.launch("com.other") }.isFailure)
            c.launch(pkg)
            listOf("手机; back", "手机；tap #1", "手机\"\nenter", "手机} else { back").forEach { bad ->
                assertTrue(runCatching { c.type(bad) }.isFailure)
            }
            assertTrue(runCatching { c.tap(45) }.isFailure)
            assertEquals(1, api.calls.size)
            c.release()
        }
    }

    @Test fun rejectsBadProofSessionForeignScreensPasswordsAndOffDeviceUrls() = runBlocking {
        for (fault in listOf("proof", "shotProof", "session", "id", "app", "main", "password", "url", "replay")) {
            Fixture().use { api ->
                api.fault = fault
                val c = api.client()
                assertTrue(fault, runCatching { c.capture(c.launch(pkg)) }.exceptionOrNull() is IOException)
                assertEquals(fault, if (fault == "shotProof") 1 else 0, api.shots)
            }
        }
    }

    @Test fun doesNotRetryAnInterruptedActionOrCloseTheUsersApp() = runBlocking {
        for (fault in listOf("disconnect", "USER_TAKEOVER", "APP_IN_USE", "BUSY", "skipped", "generation")) {
            Fixture().use { api ->
                val c = api.client()
                c.launch(pkg)
                api.fault = fault
                assertTrue(fault, runCatching { c.tap(3) }.exceptionOrNull() is IOException)
                assertTrue(runCatching { c.tap(3) }.isFailure)
                api.fault = ""
                c.release()
                assertEquals(fault, listOf("launch", "act", "done"), api.calls.map { it.first() })
            }
        }
    }

    /** HTTP v2 fixture. Every request, including GET /v2/shot, must prove possession of the secret. */
    private inner class Fixture : AutoCloseable {
        private val secret = "SyntheticSecretForTestOnly"
        private val key = hash(secret.toByteArray())
        private val nonces = mutableSetOf<String>()
        private val ids = mutableSetOf<String>()
        private var session: String? = null
        val jpeg = byteArrayOf(-1, -40, -1, -39)
        val calls = CopyOnWriteArrayList<List<String>>()
        @Volatile var shots = 0
        @Volatile var fault = ""

        private val server = LocalHttpStub(::serve)

        fun client() = VScreenClient(DeviceConfig(1024, "modelToken", server.port, "avs_test_$secret"))

        private fun hash(bytes: ByteArray) = BigInteger(1, MessageDigest.getInstance("SHA-256").digest(bytes))
            .toString(16).padStart(64, '0')

        private fun serve(e: LocalHttpStub.Request): LocalHttpStub.Reply? {
            val body = e.body
            val path = e.path
            val headers = e.headers
            val nonce = headers.getValue("x-vscreen-nonce")
            val time = headers.getValue("x-vscreen-time")
            val signed = listOf(key, time, nonce, e.method, path, hash(body), key).joinToString("\n")
            check(headers["authorization"] == null && headers["x-vscreen-key"] == "test")
            check(nonces.add(nonce) && nonce.matches(Regex("[a-zA-Z0-9]{8,64}")))
            check(headers["x-vscreen-sign"] == hash(signed.toByteArray()))
            val bytes = if (path == "/v2/run") {
                check(e.method == "POST" && headers.getValue("content-type").startsWith("application/json"))
                val request = JSONObject(String(body, Charsets.UTF_8))
                val id = request.getString("request_id")
                check(ids.add(id))
                if (session == null) session = request.getString("session")
                check(session == request.getString("session"))
                val args = request.getJSONArray("args")
                calls.add(List(args.length()) { args.getString(it) })
                if (fault == "disconnect") return null
                reply(id).toString().toByteArray()
            } else {
                check(e.method == "GET" && path == "/v2/shot/vscreen_demo.jpg")
                shots++
                jpeg
            }
            val proof = hash(listOf(key, nonce, "resp", hash(bytes), key).joinToString("\n").toByteArray())
            val bad = fault == "proof" || (fault == "shotProof" && bytes === jpeg)
            return LocalHttpStub.Reply(bytes, if (bad) "wrong" else proof)
        }

        private fun reply(id: String): JSONObject {
            val failure = fault in setOf("USER_TAKEOVER", "APP_IN_USE", "BUSY")
            val input = JSONObject("""{"n":3,"text":"","hint":"搜索","x":21,"y":16,"source":"accessibility","input":true,"focused":true}""")
            val product = JSONObject("""{"n":4,"text":"测试商品","x":21,"y":200,"source":"ocr","tappable":true}""")
            if (fault == "password") input.put("password", true)
            val screen = JSONObject().put("app", if (fault == "app") "other.app" else pkg)
                .put("generation", if (fault == "generation") 2 else 1)
                .put("width", 720).put("height", 1440)
                .put("elements", JSONArray().put(input).put(product))
            val action = calls.last().size > 2
            if (!action) screen.put("image", if (fault == "url") "https://other.invalid/v2/shot/vscreen_demo.jpg"
                else "http://127.0.0.1:18765/v2/shot/vscreen_demo.jpg")
            val result = JSONObject().put("session", if (fault == "session") "wrong" else "test.$session")
                .put("request_id", if (fault == "id") "wrong" else id)
                .put("replayed", fault == "replay").put("ok", !failure).put("exit", if (failure) 1 else 0)
                .put("code", if (failure) fault else "OK").put("screen", screen)
            if (fault == "main") result.put("notes", JSONArray("""[{"code":"MAIN_SCREEN_CHANGED"}]"""))
            if (action && fault != "skipped") result.put("steps", JSONArray("""[{"n":"1","status":"done"},{"n":"1.1","status":"done"}]"""))
            return result
        }

        override fun close() = server.close()
    }
}
