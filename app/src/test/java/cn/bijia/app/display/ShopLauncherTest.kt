package cn.bijia.app.display

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.test.core.app.ApplicationProvider
import cn.bijia.app.platforms
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class ShopLauncherTest {
    private val pm get()=ApplicationProvider.getApplicationContext<Application>().packageManager

    private fun register(pkg:String,exported:Boolean=true,category:String=Intent.CATEGORY_LAUNCHER,enabled:Boolean=true):ComponentName {
        val name=ComponentName(pkg,"sample.launcher.Store")
        val manager=shadowOf(pm)
        val activity=manager.addActivityIfNotPresent(name)
        activity.exported=exported
        activity.enabled=enabled
        activity.applicationInfo.enabled=true
        manager.addOrUpdateActivity(activity)
        manager.addIntentFilterForActivity(name,IntentFilter(Intent.ACTION_MAIN).also { it.addCategory(category) })
        return name
    }

    @Test fun launcherWithoutDefaultCategoryStaysBoundToItsShopAndDisplay() {
        for(pkg in platforms.values) {
            val name=register(pkg)
            val chosen=shopLauncher(pm,pkg)
            assertEquals(name,chosen)
            val command=DisplayCommands.launch(27,pkg,0,chosen.className)
            assertEquals(name.flattenToString(),command[command.indexOf("-n")+1])
            assertEquals("27",command[command.indexOf("--display")+1])
        }
    }

    @Test fun privateAndNonLauncherActivitiesCannotBecomeVisitTargets() {
        val shops=platforms.values.toList()
        register(shops[0],exported=false)
        register(shops[1],category=Intent.CATEGORY_DEFAULT)
        register(shops[2],enabled=false)
        register("other.example")
        for(pkg in shops) assertThrows(IllegalStateException::class.java) { shopLauncher(pm,pkg) }
        assertThrows(IllegalArgumentException::class.java) { shopLauncher(pm,"other.example") }
    }
}
