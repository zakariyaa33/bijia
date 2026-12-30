package cn.bijia.app.display

import android.Manifest
import android.app.Application
import android.content.pm.ServiceInfo
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import cn.bijia.app.Agent
import cn.bijia.app.DisplayStatus
import cn.bijia.app.Mode
import cn.bijia.app.Panel
import cn.bijia.app.offline.ModelStore
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PairingLifecycleTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    private fun withAgent(probe: () -> DisplayStatus, test: (Agent) -> Unit) {
        val store=ViewModelStore()
        val provider=ViewModelProvider(store,object:ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T:ViewModel> create(modelClass:Class<T>):T =
                Agent(app,ModelStore(app)) { probe() } as T
        })
        try { test(provider[Agent::class.java]) } finally { store.clear() }
    }

    @Test fun aSavedIdentityDoesNotEraseARefusedDisplayOnResumeOrSend() {
        val prefs=app.getSharedPreferences("preferences",0)
        LinkIdentity.rememberPairing(prefs)
        try {
            withAgent({ DisplayStatus.Missing }) { agent ->
                assertEquals(DisplayStatus.Paired,agent.displayStatus)
                ReflectionHelpers.setField(agent,"builtInRestricted",true)
                agent.refreshDisplayStatus()
                assertEquals(DisplayStatus.Restricted,agent.displayStatus)
                agent.draft="PS5"
                agent.send()
                assertEquals(DisplayStatus.Restricted,agent.displayStatus)
                assertEquals(Panel.LocalPermission,agent.panel)
                assertEquals("PS5",agent.draft)
                assertFalse(agent.sendAfterSave)
            }
        } finally { prefs.edit().remove("paired_display_v2").commit() }
    }

    @Test fun aReplacementWaitsForTheOldDisplayToCloseBeforeCheckingReadiness() {
        var status=DisplayStatus.BuiltIn
        withAgent({ status }) { agent ->
            val closing=CompletableDeferred<Unit>()
            val old=CoroutineScope(Dispatchers.Unconfined).launch {
                try { awaitCancellation() }
                finally { withContext(NonCancellable) { closing.await(); status=DisplayStatus.Restricted } }
            }
            ReflectionHelpers.setField(agent,"work",old)
            agent.mode=Mode.Device
            agent.draft="只查光驱版"
            try {
                agent.send()
                assertTrue(old.isCancelled)
                assertEquals(Panel.None,agent.panel)
            } finally { closing.complete(Unit) }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(Panel.LocalPermission,agent.panel)
            assertEquals(DisplayStatus.Restricted,agent.displayStatus)
            assertEquals("只查光驱版",agent.draft)
        }
    }

    @Test fun replyProgressIsShortLivedAndNeverPassesTheCodeThroughTheService() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service=Robolectric.setupService(PairingProgress::class.java)
        try {
            assertTrue(PairingReply.show(app) {})
            PairingReply.cancel(app)
            PairingReply.feedback(app,"拾价正在配对","请保持系统窗口打开",false)
            PairingProgress.begin(app)
            val intent=checkNotNull(shadowOf(app).nextStartedService)
            assertEquals(PairingProgress::class.java.name,intent.component?.className)
            assertNull(intent.extras)
            service.onStartCommand(intent,0,1)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,service.foregroundServiceType)
            assertFalse(shadowOf(service).isForegroundStopped)
            PairingProgress.finish()
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertTrue(shadowOf(service).isForegroundStopped)
        } finally {
            PairingProgress.finish()
            PairingReply.cancel(app)
            service.onDestroy()
        }
    }
}
