package cn.bijia.app.display

import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import androidx.test.core.app.ApplicationProvider
import cn.bijia.app.device.ScreenInterrupted
import cn.bijia.app.platforms
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DisplayRpcTest {
    private val pkg = platforms.getValue("京东")

    private open class Worker : ILocalLink.Stub() {
        override fun pair(code: String) = error("No pairing in a display test")
        override fun connect(legacyIdentity: Boolean) = 1
        override fun live(displayId: Int, shopPackage: String) = true
        override fun open(shopPackage: String) = error("No real launch")
        override fun goBack(displayId: Int, shopPackage: String) = error("No input")
        override fun closeVisit() = Unit
    }

    private fun link(vararg workers: Worker): BuiltInLink {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val context = object : ContextWrapper(app) {
            var index = 0
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                conn.onServiceConnected(service.component, workers[index++])
                return true
            }
            override fun unbindService(conn: ServiceConnection) = Unit
        }
        return BuiltInLink(context) {}
    }

    @Test fun stalledStatusAndWindowChecksFailClosedWithoutCallingBinderOnCallerThread() = runBlocking {
        val caller = Thread.currentThread()
        val probe = AtomicReference<Thread>()
        val gate = CountDownLatch(1)
        val worker = object : Worker() {
            override fun live(displayId: Int, shopPackage: String): Boolean {
                probe.set(Thread.currentThread())
                // Return true if a caller waits indefinitely. A bounded probe must reject this.
                gate.await(5, TimeUnit.SECONDS)
                return true
            }
        }
        val host = link(worker)
        try {
            assertEquals(1, host.connect(LinkIdentity.Current))
            val elapsed = measureTimeMillis {
                assertFalse(host.connected)
                assertFalse(host.live(52, pkg))
            }
            assertNotNull(probe.get())
            assertNotSame(caller, probe.get())
            assertTrue("Unbounded probes: $elapsed ms", elapsed < 3500)
        } finally {
            gate.countDown()
            host.disconnect()
        }
    }

    @Test fun lateSuccessFromDetachedWorkerCannotRestoreAccess() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val host = link(object : Worker() {
            override fun connect(legacyIdentity: Boolean): Int {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                return 1
            }
        })
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { host.connect(LinkIdentity.Current) }.exceptionOrNull()
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            host.disconnect()
        } finally { release.countDown() }
        assertTrue(pending.await() is ScreenInterrupted)
        assertFalse(host.connected)
        assertFalse(host.live(52, pkg))
    }

    @Test fun blockedCloseTimesOutAndCannotDetachAReplacementWorker() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val host = link(object : Worker() {
            override fun closeVisit() {
                entered.countDown()
                release.await(8, TimeUnit.SECONDS)
            }
        }, Worker())
        assertEquals(1, host.connect(LinkIdentity.Current))
        val elapsed = measureTimeMillis {
            val finishing = async(start = CoroutineStart.UNDISPATCHED) { host.close() }
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                host.disconnect()
                assertEquals(1, host.connect(LinkIdentity.Current))
                finishing.await()
                assertTrue(host.connected)
            } finally {
                release.countDown()
                host.disconnect()
            }
        }
        assertTrue("Unbounded release: $elapsed ms", elapsed < 5500)
    }

    @Test fun cancellationDoesNotWaitForAnUninterruptibleRemoteOperation() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delayed = async(start = CoroutineStart.UNDISPATCHED) {
            DisplayRpc.call(16_000) {
                entered.countDown()
                // A Binder transaction can ignore an interrupt until the remote service replies.
                while (true) {
                    try { release.await(6, TimeUnit.SECONDS); break }
                    catch (_: InterruptedException) { /* still waiting for the peer */ }
                }
                37
            }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val elapsed = measureTimeMillis { delayed.cancel(); delayed.join() }
            assertTrue(delayed.isCancelled)
            assertTrue("Blocked cancellation: $elapsed ms", elapsed < 2000)
            assertTrue(DisplayRpc.call(1000) { true })
        } finally { release.countDown() }
    }

    @Test fun closingInterruptsAReadBeforeWaitingForTheCommandLock() {
        val reads = VisitReads()
        val command = Any()
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val outcome = AtomicReference<Result<Int>>()
        val reader = thread {
            synchronized(command) {
                outcome.set(runCatching {
                    reads.await {
                        entered.countDown()
                        unblock.await(5, TimeUnit.SECONDS)
                        42
                    }
                })
            }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            reads.stop(
                interrupt = { assertFalse(reads.accepting); unblock.countDown() },
                cleanup = { synchronized(command) { assertTrue(outcome.get().isFailure) } }
            )
            assertTrue(reads.accepting)
            assertEquals(7, reads.await { 7 })
        } finally {
            unblock.countDown()
            reader.join(2000)
        }
    }
}
