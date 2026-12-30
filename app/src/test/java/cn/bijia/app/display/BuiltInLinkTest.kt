package cn.bijia.app.display

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import androidx.test.core.app.ApplicationProvider
import cn.bijia.app.platforms
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class BuiltInLinkTest {
    private val apk="/data/app/~~AB-_/cn.bijia.app-Qa92==/base.apk"

    @Test fun onlyOurInstalledCodeAndAFixedShopOrSelfTestCanBeLaunched() {
        for(shop in platforms.values+"CHECK") {
            val cmd=visitDestination(apk,shop,0)
            assertTrue(cmd.endsWith("cn.bijia.app.display.MallDisplayMain $shop 0"))
            assertTrue(cmd.startsWith("shell:CLASSPATH='$apk' exec /system/bin/app_process / "))
        }
        for(shop in listOf("","com.android.settings","CHECK 1","com.taobao.taobao\n", "京东"))
            assertThrows(IllegalArgumentException::class.java) { visitDestination(apk,shop,0) }
        for(path in listOf("/base.apk'","../base.apk","/data/../base.apk","/data/app/a;b/base.apk","/data/app/injected.dex"))
            assertThrows(IllegalArgumentException::class.java) { visitDestination(path,"CHECK",0) }
        assertThrows(IllegalArgumentException::class.java) { visitDestination(apk,"CHECK",-1) }
    }

    @Test fun pipeNeverAcceptsTheMainDisplayAndOnlyWritesBackOrClose() {
        val out=ByteArrayOutputStream()
        val stream=VisitPipe(ByteArrayInputStream("Warning: startup\r\nDISPLAY 12\r\nOK\r\n".toByteArray()),out)
        assertEquals("DISPLAY 12",stream.response())
        assertTrue(stream.back())
        stream.end()
        assertEquals("BACK\nCLOSE\n",out.toString("UTF-8"))
        val largest="DISPLAY ${Int.MAX_VALUE}"
        assertEquals(largest,VisitPipe(ByteArrayInputStream("$largest\n".toByteArray()),out).response())
        for(line in listOf("DISPLAY 0","DISPLAY -1","DISPLAY 01","DISPLAY +1","DISPLAY 2147483648",
            "DISPLAY 12 next","DISPLAY 99.0","OKAY","x".repeat(9000))) {
            assertEquals("ERROR",VisitPipe(ByteArrayInputStream((line+"\n").toByteArray()),out).response())
        }
    }

    @Test fun failedProbeNeverEnablesShoppingAndSuccessfulPairingDoesNotAcceptASecondDevice()=runBlocking {
        val app=ApplicationProvider.getApplicationContext<Application>()
        var detached=0
        var result=-1
        val events=mutableListOf<String>()
        val binder=object:ILocalLink.Stub() {
            override fun pair(code:String):Int {
                events+="pair"
                return if(code=="012345") PairResult.Paired.wire else PairResult.NoWindow.wire
            }
            override fun connect(legacyIdentity:Boolean):Int {
                events+=if(legacyIdentity) "legacy" else "current"
                return result
            }
            override fun live(displayId:Int,shopPackage:String)=
                (displayId==0 && shopPackage.isEmpty()) || (displayId==32 && shopPackage==platforms["京东"])
            override fun open(shopPackage:String):Int=error("no shop during setup")
            override fun goBack(displayId:Int,shopPackage:String):Boolean=error("no key during setup")
            override fun closeVisit() { events+="close" }
        }
        val context=object:ContextWrapper(app) {
            override fun bindService(service:Intent,conn:ServiceConnection,flags:Int):Boolean {
                assertEquals(ComponentName(app,LocalLinkService::class.java),service.component)
                conn.onServiceConnected(service.component,binder)
                return true
            }
            override fun unbindService(conn:ServiceConnection) { detached++ }
        }
        val link=BuiltInLink(context) {}
        for(code in listOf("12345","0123456","12 345","12345x","")) {
            assertTrue(runCatching { link.pair(code) }.isFailure)
        }
        assertEquals(PairResult.NoWindow,link.pair("654321"))
        assertEquals(PairResult.Paired,link.pair("012345"))
        assertEquals(-1,link.connect(LinkIdentity.Current))
        assertFalse(link.connected)
        link.disconnect()
        result=1
        assertEquals(1,link.connect(LinkIdentity.Legacy))
        assertTrue(link.connected)
        assertFalse(link.live(0,platforms.getValue("京东")))
        assertFalse(link.live(32,"android"))
        assertTrue(link.live(32,platforms.getValue("京东")))
        link.close()
        link.disconnect()
        assertFalse(link.connected)
        assertEquals(2,detached)
        assertEquals(listOf("pair","pair","current","legacy","close"),events)
    }
}
