package cn.bijia.app.device

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import kotlin.concurrent.thread

/** A null reply simulates a disconnect after the server has received the entire request. */
internal class LocalHttpStub(private val respond: (Request) -> Reply?) : AutoCloseable {
    class Request(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)
    class Reply(val body: ByteArray, val proof: String? = null)

    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val port = server.localPort
    private var failure: Throwable? = null
    private val listener = thread(isDaemon = true, name = "local-api-test") {
        try {
            while (!server.isClosed) {
                val client = try { server.accept() } catch (e: SocketException) {
                    if (server.isClosed) break else throw e
                }
                client.use(::serve)
            }
        } catch (e: Throwable) {
            failure = e
            server.close()
        }
    }

    private fun serve(client: Socket) {
        client.soTimeout = 5000
        val input = DataInputStream(client.getInputStream().buffered())
        fun line(): String {
            val result = StringBuilder()
            while (result.length < 8192) {
                val c = input.readUnsignedByte().toChar()
                if (c == '\n') return result.toString().trimEnd()
                result.append(c)
            }
            error("Oversized HTTP header")
        }
        val (method, path) = line().split(' ')
        val headers = generateSequence { line().takeIf { it.isNotEmpty() } }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val length = headers["content-length"]?.toInt() ?: 0
        check(length in 0..1_000_000)
        val body = ByteArray(length).also { input.readFully(it) }
        val reply = respond(Request(method, path, headers, body)) ?: return
        val proof = reply.proof?.let { "X-VScreen-Proof: $it\r\n" }.orEmpty()
        val head = "HTTP/1.1 200 OK\r\n${proof}Content-Length: ${reply.body.size}\r\nConnection: close\r\n\r\n"
        client.getOutputStream().apply { write(head.toByteArray()); write(reply.body) }
    }

    override fun close() {
        server.close()
        listener.join(6000)
        check(!listener.isAlive)
        failure?.let { throw it }
    }
}
