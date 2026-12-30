package cn.bijia.app.display

import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.Process
import cn.bijia.app.platforms
import io.github.muntashirakon.adb.AdbConnection
import io.github.muntashirakon.adb.AdbAuthenticationFailedException
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.AdbStream
import io.github.muntashirakon.adb.PairingConnectionCtx
import kotlinx.coroutines.runBlocking
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

// Source is Android's installed base APK, never a path, URL, or instruction supplied by a model.
internal fun visitDestination(apk: String, shop: String, user: Int): String {
    require(shop == "CHECK" || shop in platforms.values)
    require(user in DisplayCommands.USER_RANGE)
    require(apk.startsWith('/') && apk.endsWith("/base.apk") &&
        apk.matches(Regex("""/[a-zA-Z0-9_./~=+@-]+""")) && ".." !in apk)
    return "shell:CLASSPATH='$apk' exec /system/bin/app_process / cn.bijia.app.display.MallDisplayMain $shop $user"
}

internal class VisitPipe(private val input: InputStream, private val output: OutputStream) {
    fun response(): String {
        // Some devices print framework startup warnings. Never surface these raw lines in chat.
        val line=StringBuilder()
        repeat(8192) {
            val c=input.read()
            if (c == -1) return "ERROR"
            if (c == 10) {
                val value=line.toString().trimEnd('\r')
                if (value in listOf("READY","RESTRICTED","OK","ERROR")) return value
                val id=value.removePrefix("DISPLAY ").toIntOrNull()
                if(id!=null && id>0 && value=="DISPLAY $id") return value
                line.clear()
            } else line.append(c.toChar())
        }
        return "ERROR"
    }
    fun back(): Boolean {
        output.write("BACK\n".toByteArray())
        output.flush()
        return response()=="OK"
    }
    fun end() {
        output.write("CLOSE\n".toByteArray())
        output.flush()
    }
}

/**
 * open/goBack serialize their requests on the binder. A read waiting for the
 * shell cannot also hold the only lock that can close its ADB stream.
 */
internal class VisitReads {
    @Volatile private var reading=false
    @Volatile private var closing=false
    val accepting get() = !closing

    fun <T> await(read:()->T):T {
        reading=true
        try {
            check(!closing)
            val response=read()
            check(!closing)
            return response
        } finally { reading=false }
    }

    @Synchronized fun stop(interrupt:()->Unit, cleanup:()->Unit) {
        closing=true
        try {
            if(reading) interrupt()
        } finally {
            try { cleanup() } finally { closing=false }
        }
    }
}

/** Private, bound helper process. No TCP listener and no caller-specified endpoints. */
class LocalLinkService : Service() {
    @Volatile private var connection: AdbConnection? = null
    @Volatile private var visit: AdbStream? = null
    private var pipe: VisitPipe? = null
    @Volatile private var active: Pair<Int,String>? = null
    private val reads=VisitReads()

    private fun endpoint(pair: Boolean) = runBlocking {
        LocalDiscovery(this@LocalLinkService).find(pair, if(pair) 6500 else 8500)
    }

    private fun begin(shop: String): String {
        check(visit == null && reads.accepting && connection?.isConnectionEstablished==true)
        val stream = checkNotNull(connection).open(visitDestination(applicationInfo.sourceDir, shop, Process.myUid()/100000))
        visit=stream
        val client=VisitPipe(stream.openInputStream(),stream.openOutputStream())
        pipe=client
        return reads.await { client.response() }
    }
    private fun end() {
        active=null
        if(visit?.isClosed==false) runCatching { pipe?.end() }
        pipe=null
        runCatching { visit?.close() }
        visit=null
    }
    private val link=object: ILocalLink.Stub() {
        @Synchronized override fun pair(code:String):Int {
            if(visit!=null) return PairResult.Failed.wire
            return performPairing(code,{endpoint(true)},{LinkIdentity.forPairing()}) { endpoint,keys,data ->
                PairingConnectionCtx(checkNotNull(endpoint.address.hostAddress),endpoint.port,data,
                    keys.privateKey,keys.certificate,"Shijia").use { it.start() }
            }.wire
        }
        @Synchronized override fun connect(legacyIdentity:Boolean):Int {
            if(visit!=null) return 0
            return try {
                val endpoint=endpoint(false) ?: return -3
                val identity=if(legacyIdentity) LinkIdentity.Legacy else LinkIdentity.Current
                val keys=try { identity.restore() } catch(_:Exception) { return -4 }
                val adb=AdbConnection.create(checkNotNull(endpoint.address.hostAddress),endpoint.port,
                    keys.privateKey,keys.certificate, Build.VERSION.SDK_INT)
                connection=adb
                adb.setDeviceName("Shijia")
                if(!adb.connect(8,TimeUnit.SECONDS,true)) return 0
                when(begin("CHECK")) {
                    "READY" -> 1
                    "RESTRICTED" -> -1
                    else -> -2
                }
            } catch(_:AdbPairingRequiredException) { -5 }
            catch(_:AdbAuthenticationFailedException) { -5 }
            catch(_:javax.net.ssl.SSLException) { -6 }
            catch(_:java.security.GeneralSecurityException) { -6 }
            catch(_:Exception) { 0 } finally { end() }
        }
        @Synchronized override fun open(shopPackage:String):Int {
            if(shopPackage !in platforms.values || visit!=null || !reads.accepting) return -1
            return try {
                val id=begin(shopPackage).removePrefix("DISPLAY ").toInt()
                check(id>0 && reads.accepting && visit?.isClosed==false && connection?.isConnectionEstablished==true)
                active=id to shopPackage
                id
            } catch (_: Exception) { end(); -1 }
        }
        override fun live(displayId:Int,shopPackage:String):Boolean =
            reads.accepting && connection?.isConnectionEstablished==true && (if(displayId==0 && shopPackage.isEmpty()) true
                else displayId>0 && active==(displayId to shopPackage) && visit?.isClosed==false)

        @Synchronized override fun goBack(displayId:Int,shopPackage:String):Boolean =
            displayId>0 && live(displayId,shopPackage) &&
                runCatching { reads.await { pipe?.back()==true } }.getOrDefault(false)
        override fun closeVisit() = reads.stop(
            interrupt={ runCatching { visit?.close() } },
            cleanup={ synchronized(this) { end() } }
        )
    }
    override fun onBind(intent:Intent):IBinder = link
    override fun onDestroy() {
        super.onDestroy()
        // Terminate only this dedicated private worker. LibADB caches its TLS identity
        // process-wide. Unbinding must drop it and close any outstanding debug socket.
        if (android.app.Application.getProcessName() == "$packageName:displaylink") exitProcess(0)
    }
}
