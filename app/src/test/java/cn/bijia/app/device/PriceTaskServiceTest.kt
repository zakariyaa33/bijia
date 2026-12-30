package cn.bijia.app.device

import android.app.Application
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import cn.bijia.app.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PriceTaskServiceTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    private fun start(service: PriceTaskService, id: Int = 1) {
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals(PriceTaskService::class.java.name, intent.component?.className)
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, id))
    }

    @Test fun onlyCurrentNotificationCanStopAndCompletionDoesNotCancel() {
        val service = Robolectric.setupService(PriceTaskService::class.java)
        val shadow = shadowOf(service)
        var stopped = 0
        val old = PriceTaskService.begin(app) { fail("Closing a completed task must not call stop") }
        start(service)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.foregroundServiceType)
        val notification = shadow.lastForegroundNotification
        assertEquals(MainActivity::class.java.name, shadowOf(notification.contentIntent).savedIntent.component?.className)
        val staleStop = shadowOf(notification.actions.single().actionIntent).savedIntent
        old.close()
        assertTrue(shadow.isForegroundStopped)
        val next = PriceTaskService.begin(app) { stopped++ }
        start(service, 2)
        val newStop = shadowOf(shadow.lastForegroundNotification.actions.single().actionIntent).savedIntent
        old.close()
        service.onStartCommand(staleStop, 0, 3)
        assertEquals(0, stopped)
        assertFalse(shadow.isForegroundStopped)
        service.onStartCommand(newStop, 0, 4)
        next.close()
        service.onDestroy()
        assertEquals(1, stopped)
        assertTrue(shadow.isForegroundStopped)
        assertTrue(shadow.isStoppedBySelf)
    }

    @Test fun endingBeforeServiceStartupDoesNotLeaveAnOrphan() {
        val service = Robolectric.setupService(PriceTaskService::class.java)
        PriceTaskService.begin(app) { fail("Job has already finished") }.close()
        start(service)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertNull(shadowOf(service).lastForegroundNotification)
    }

    @Test fun removedTimeoutDestructionAndFailedPromotionCancelExactlyOnce() {
        for (cause in listOf("removed", "timeout", "destroyed", "denied")) {
            val service = Robolectric.setupService(PriceTaskService::class.java)
            var stopped = 0
            val task = PriceTaskService.begin(app) { stopped++ }
            if (cause == "denied") shadowOf(service).setThrowInStartForeground(SecurityException())
            start(service)
            when (cause) {
                "removed" -> service.onTaskRemoved(Intent())
                "timeout" -> service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                "destroyed" -> service.onDestroy()
            }
            task.close()
            assertEquals(cause, 1, stopped)
            assertTrue(cause, shadowOf(service).isStoppedBySelf)
            assertNull(cause, shadowOf(service).lastForegroundNotification)
        }
    }
}
