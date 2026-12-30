package cn.bijia.app

import java.io.File
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import kotlin.concurrent.thread
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import org.json.JSONArray
import org.json.JSONObject

/** Synthetic Responses protocol fixture. Binds only to the loopback interface.
 * The short-lived certificate is trusted only in this test JVM and is never distributed. */
internal class LoopbackResponses(private val reply: ((JSONObject) -> String)? = null) : AutoCloseable {
    private val original=HttpsURLConnection.getDefaultSSLSocketFactory()
    private val server:ServerSocket
    private val listener:Thread
    val endpoint get() = "https://127.0.0.1:${server.localPort}/v1/responses"
    val calls=CopyOnWriteArrayList<String>()
    val token=UUID.randomUUID().toString()
    val secondToken=UUID.randomUUID().toString()
    // Only synthetic account indices and model IDs appear in assertions.
    val catalogReads=CopyOnWriteArrayList<Int>()
    val requests=CopyOnWriteArrayList<Pair<Int,String>>()
    @Volatile var catalogStatus=200
    @Volatile var catalog=listOf("gpt-5.4", "gpt-4.1-mini", "gpt-5.4-mini")
    val secondCatalog=listOf("gpt-5-mini")
    private val urls=mapOf(
        "京东" to "https://item.jd.com/1000000001.html",
        "淘宝" to "https://detail.tmall.com/item.htm?id=1000000002",
        "拼多多" to "https://mobile.yangkeduo.com/goods.html?goods_id=1000000003"
    )
    init {
        val tmp=File("build/tmp/bijia-https").apply { mkdirs() }
        val key=File(tmp,UUID.randomUUID().toString()+".p12")
        val pass=UUID.randomUUID().toString()
        val ks=KeyStore.getInstance("PKCS12")
        try {
            val tool=File(System.getProperty("java.home"),"bin/keytool")
            val process=ProcessBuilder(if(tool.exists()) tool.path else tool.path+".exe","-genkeypair","-alias","test",
                "-storetype","PKCS12","-keyalg","RSA","-keysize","2048","-validity","1","-dname","CN=localhost",
                "-ext","SAN=ip:127.0.0.1","-keystore",key.absolutePath,"-storepass:env","UI_FIXTURE_PASS","-noprompt")
                .apply { environment()["UI_FIXTURE_PASS"]=pass }.redirectErrorStream(true).start()
            val log=process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor()==0) { log }
            key.inputStream().use { ks.load(it,pass.toCharArray()) }
        } finally { key.delete() }
        val km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks,pass.toCharArray()) }
        val tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        // Use the JDK server implementation. Robolectric's Conscrypt provider for Android
        // sockets expects reflective access to the JDK's InetAddress internals.
        val tls=SSLContext.getInstance("TLS","SunJSSE").apply { init(km.keyManagers,tm.trustManagers,null) }
        server=tls.serverSocketFactory.createServerSocket(0,8,InetAddress.getByName("127.0.0.1"))
        listener=thread(isDaemon=true,name="local price fixture") {
            while(!server.isClosed) {
                val client=try { server.accept() } catch(e:SocketException) { if(server.isClosed) break else throw e }
                try {
                    client.use(::serve)
                } catch (_:IOException) {
                    // A changed setting may cancel an in-flight GET. Accept the next connection.
                }
            }
        }
        HttpsURLConnection.setDefaultSSLSocketFactory(tls.socketFactory)
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 5000
        val input = DataInputStream(socket.getInputStream().buffered())
        fun header(): String {
            val line = StringBuilder()
            while (line.length < 8192) {
                val ch = input.readUnsignedByte().toChar()
                if (ch == '\n') return line.toString().trimEnd()
                line.append(ch)
            }
            error("Unexpected header")
        }
        val route = header().substringBeforeLast(' ')
        val headers = generateSequence { header().takeIf { it.isNotEmpty() } }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val account = when (headers["authorization"]) {
            "Bearer $token" -> 1
            "Bearer $secondToken" -> 2
            else -> 0
        }
        if (route == "GET /v1/models") catalogReads += account
        val status = when {
            account == 0 -> 401
            route == "GET /v1/models" -> catalogStatus
            route == "POST /v1/responses" -> 200
            else -> 404
        }
        val data = when {
            status != 200 -> json("error" to json("message" to "Test endpoint unavailable"))
            route == "GET /v1/models" -> {
                val models = if (account == 1) catalog else secondCatalog
                val rows = JSONArray()
                models.forEach { rows.put(json("object" to "model", "id" to it)) }
                json("object" to "list", "data" to rows)
            }
            else -> {
                val length = headers.getValue("content-length").toInt()
                check(length in 1..200000)
                val body = JSONObject(String(ByteArray(length).also { input.readFully(it) }, Charsets.UTF_8))
                check(!body.getBoolean("store"))
                requests += account to body.getString("model")
                respond(body)
            }
        }
        val bytes = data.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\n" +
            "Content-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().use { it.write(head.toByteArray()); it.write(bytes) }
    }

    private fun respond(body:JSONObject):JSONObject {
        val out=JSONArray()
        val input=body.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text")
        val result=reply?.invoke(body) ?: when {
            body.has("tools") -> {
                val market=JSONObject(input).getString("平台")
                calls += market
                val url=urls.getValue(market)
                val price=when (market) { "淘宝" -> 2800; "京东" -> 2900; else -> 2700 }
                val source=json("type" to "url", "url" to url)
                out.put(json("type" to "web_search_call","status" to "completed",
                    "action" to json("type" to "search", "sources" to JSONArray().put(source))))
                val row=json("market" to market,"matched" to true,"spec" to "国行光驱版","title" to "PS5 测试样本",
                    "shop" to "模拟店铺","url" to url,"price" to price,"priceQuote" to "标价 ¥$price",
                    "badge" to if(market=="京东") "京东自营" else "","singleTargetDue" to true)
                json("offers" to JSONArray().put(row)).toString()
            }
            !body.has("text") -> {
                check(input.contains("模拟店铺"))
                calls += "答疑"
                "测试回复，三家均为未核实的网页报价。"
            }
            else -> {
                val followUp=input.contains("价格依据是什么")
                val question=if(!input.contains("只比国行光驱版")) "请确认主机版本。" else ""
                calls += "需求"
                json("intent" to if(followUp) "answer" else "compare","query" to "PS5","spec" to "国行光驱版",
                    "question" to question,"unit" to "台","depth" to "快速","completeFromText" to true).toString()
            }
        }
        out.put(json("type" to "message","content" to JSONArray().put(json("type" to "output_text","text" to result))))
        return json("status" to "completed","output" to out)
    }

    private fun json(vararg values:Pair<String,Any>)=JSONObject().apply { values.forEach { put(it.first,it.second) } }
    override fun close() {
        HttpsURLConnection.setDefaultSSLSocketFactory(original)
        server.close()
        listener.join(1000)
    }
}
