package cn.bijia.app.display

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import cn.bijia.app.platforms
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Single-visit entry point in an already-authorized Android shell. No listener, service
 * registration or files. Losing the calling app's stream ends the visit.
 */
object MallDisplayMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val output = FileOutputStream(FileDescriptor.out)
        val context = try {
            check(Build.VERSION.SDK_INT >= 34 && Process.myUid() == Process.SHELL_UID)
            // app_process in tool mode has no Application or prepared main thread.
            @Suppress("DEPRECATION")
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            // Same framework bootstrap as Shizuku's UserService. These public methods
            // are outside the app SDK. If the OS does not expose them, stop here.
            val clazz = Class.forName("android.app.ActivityThread")
            val activity = clazz.getMethod("systemMain").invoke(null)
            clazz.getMethod("getSystemContext").invoke(activity) as Context
        } catch (_: Throwable) {
            runCatching { output.reply("ERROR") }
            return
        }
        // A hard limit also covers a stuck system binder. Death of this client
        // releases its virtual display even if the framework never replied.
        Handler(Looper.getMainLooper()).postDelayed({ exitProcess(1) }, 210_000L)
        thread(name = "mall-visit") {
            val ok = DisplayProtocol.serve(args, System.`in`, output) { ShopDisplay(context, it) }
            exitProcess(if (ok) 0 else 1)
        }
        Looper.loop()
    }
}

private fun OutputStream.reply(line: String) {
    write((line + "\n").toByteArray(Charsets.US_ASCII))
    flush()
}

internal object DisplayProtocol {
    fun serve(
        args: Array<String>, input: InputStream, output: OutputStream,
        lifetimeMs: Long = 200_000L, connect: (Int) -> DisplayVisit
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lifetimeMs)
        val reader = Executors.newSingleThreadExecutor { r -> Thread(r, "mall-input").apply { isDaemon = true } }
        return try {
            require(args.size == 2 && (args[0] == "CHECK" || args[0] in platforms.values))
            val pkg = args[0]
            val user = args[1].toInt()
            require(user in DisplayCommands.USER_RANGE && user.toString() == args[1])
            if (pkg == "CHECK") {
                val ready = connect(user).use { it.probe() }
                output.reply(if (ready) "READY" else "RESTRICTED")
                // The host acknowledges the last line before closing its ADB stream.
                // The probe display has already been released, so no command can act on it.
                runCatching {
                    val ack = reader.submit(Callable { readCommand(input) })
                    val command = ack.get(5, TimeUnit.SECONDS)
                    check(command == null || command == "CLOSE")
                }
                return true
            }
            connect(user).use { visit ->
                val id = visit.open(pkg)
                check(id > 0)
                output.reply("DISPLAY $id")
                var backs = 0
                while (true) {
                    val next = reader.submit(Callable { readCommand(input) })
                    when (next.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                        null, "CLOSE" -> break
                        "BACK" -> {
                            check(++backs <= 40 && visit.goBack(id, pkg))
                            output.reply("OK")
                        }
                        else -> throw IllegalArgumentException()
                    }
                }
            }
            true
        } catch (_: Exception) {
            runCatching { output.reply("ERROR") }
            false
        } finally {
            reader.shutdownNow()
        }
    }

    // Only complete, bounded ASCII commands are actionable. A truncated BACK
    // followed by disconnect must never generate input on the display.
    private fun readCommand(input: InputStream): String? {
        val line = StringBuilder(5)
        while (true) {
            when (val c = input.read()) {
                -1 -> return null
                '\n'.code -> return line.toString()
                '\r'.code -> {
                    require(input.read() == '\n'.code)
                    return line.toString()
                }
                else -> {
                    require(line.length < 5 && c in 'A'.code..'Z'.code)
                    line.append(c.toChar())
                }
            }
        }
    }
}
