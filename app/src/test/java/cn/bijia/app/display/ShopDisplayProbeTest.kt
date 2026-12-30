package cn.bijia.app.display

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** Android framework simulation, not evidence of any particular phone's shell permissions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShopDisplayProbeTest {
    private val app get()=ApplicationProvider.getApplicationContext<Application>()

    private fun probe(granted:Boolean,supported:Boolean):String {
        val manager=checkNotNull(app.getSystemService(DisplayManager::class.java))
        val original=manager.displays.map { it.displayId }
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS,supported)
        val testContext=object:ContextWrapper(app) {
            override fun createPackageContext(packageName:String,flags:Int):Context {
                assertEquals("com.android.shell",packageName)
                assertEquals(0,flags)
                return this
            }
            override fun checkSelfPermission(permission:String):Int {
                assertEquals("android.permission.ADD_TRUSTED_DISPLAY",permission)
                return if(granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            }
        }
        val output=ByteArrayOutputStream()
        val ack=ByteArrayInputStream("CLOSE\n".toByteArray())
        assertTrue(DisplayProtocol.serve(arrayOf("CHECK","0"),ack,output) {
            ShopDisplay(testContext,it)
        })
        assertEquals(original,manager.displays.map { it.displayId })
        return output.toString("UTF-8").trim()
    }

    @Test fun denialOrMissingFeatureProducesNoDisplay() {
        assertEquals("RESTRICTED",probe(granted=false,supported=true))
        assertEquals("RESTRICTED",probe(granted=true,supported=false))
    }

    @Test fun completeProbeCreatesAndReleasesTheFrameworkDisplay() {
        assertEquals("READY",probe(granted=true,supported=true))
        assertEquals("READY",probe(granted=true,supported=true))
    }
}
