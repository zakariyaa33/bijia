package cn.bijia.app.offline

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import androidx.test.core.app.ApplicationProvider
import cn.bijia.app.device.LocalModelProblem
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Real service client, in-process Binder doubles. No model files, JNI or phone required. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnPhoneModelTest {
    private val pack=modelPacks.first()
    private val jpeg=byteArrayOf(-1,-40,-1,-39)

    private class Worker(
        val loadModel:()->Int={ 1 },
        val reply:(String)->String={ "新结果 $it" }
    ):IVision.Stub() {
        val models=CopyOnWriteArrayList<String>()
        val prompts=CopyOnWriteArrayList<String>()
        val images=CopyOnWriteArrayList<ByteArray>()

        override fun load(modelId:String):Int {
            models.add(modelId)
            return loadModel()
        }

        override fun recognize(prompt:String,jpeg:ByteArray):String {
            prompts.add(prompt)
            images.add(jpeg.copyOf())
            return reply(prompt)
        }
    }

    // A null worker accepts the bind but never reports a connected service.
    private class Bindings(vararg val workers:Worker?):ContextWrapper(
        ApplicationProvider.getApplicationContext<Context>()
    ) {
        val bound=CopyOnWriteArrayList<ServiceConnection>()
        val unbound=CopyOnWriteArrayList<ServiceConnection>()
        override fun getApplicationContext():Context=this
        override fun bindService(service:Intent,conn:ServiceConnection,flags:Int):Boolean {
            bound.add(conn)
            workers.getOrNull(bound.lastIndex)?.let { connect(bound.lastIndex,it) }
            return true
        }

        fun connect(index:Int,worker:Worker) {
            bound[index].onServiceConnected(ComponentName(this,VisionService::class.java),worker)
        }

        override fun unbindService(conn:ServiceConnection) { unbound.add(conn) }

        fun assertReleased(count:Int) {
            assertEquals(count,bound.size)
            assertEquals(bound.toList(),unbound.toList())
        }
    }

    // Native work may ignore thread interrupts. Give the double a hard deadline
    // so even a broken cancellation implementation cannot hang the test suite.
    private class BlockedCall {
        val started=CountDownLatch(1)
        val release=CountDownLatch(1)
        val returned=CountDownLatch(1)
        fun block() {
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8)
            started.countDown()
            try {
                while(System.nanoTime()<deadline) {
                    try {
                        if(release.await(deadline-System.nanoTime(),TimeUnit.NANOSECONDS)) return
                        break // Robolectric can freeze the test clock during a blocking wait.
                    } catch(_:InterruptedException) { /* simulate an uninterruptible native call */ }
                }
                error("Test worker was not released")
            } finally {
                returned.countDown()
            }
        }

        fun assertStillBlocked() {
            assertEquals(0L,started.count)
            assertEquals(1L,returned.count)
        }
    }

    private suspend fun expectTimeout(model:OnPhoneModel) {
        val error=runCatching { withTimeout(4_000) { model.infer("首次",jpeg) } }.exceptionOrNull()
        assertTrue("Expected a model timeout, got $error",error is LocalModelProblem)
        assertTrue(error?.message.orEmpty().contains("超时"))
    }

    @Test fun twoRequestsShareOneLoadedWorkerAndRepeatedCloseOnlyUnbindsOnce()=runBlocking {
        val worker=Worker()
        val app=Bindings(worker)
        val stages=mutableListOf<String>()
        val model=OnPhoneModel(app,pack,progress={ stages.add(it) })
        try {
            withTimeout(4_000) {
                assertEquals("新结果 第一次",model.infer("第一次",jpeg))
                assertEquals("新结果 第二次",model.infer("第二次",jpeg))
            }
            assertEquals(listOf(pack.id),worker.models.toList())
            assertEquals(listOf("第一次","第二次"),worker.prompts.toList())
            assertEquals(4,stages.size)
            assertTrue(stages[0].contains("启动"))
            assertTrue(stages[1].contains(pack.title))
            assertTrue(stages.drop(2).all { it.contains("识别") })
            worker.images.forEach { assertArrayEquals(jpeg,it) }
            assertTrue(app.unbound.isEmpty())
        } finally { model.close() }
        model.close()
        app.assertReleased(1)
    }

    @Test fun bindTimeoutReleasesAndIgnoresLateConnection()=runBlocking {
        val late=Worker()
        val replacement=Worker()
        val app=Bindings(null,replacement)
        val model=OnPhoneModel(app,pack,bindMs=250)
        try {
            expectTimeout(model)
            app.assertReleased(1)
            assertEquals("新结果 重试",withTimeout(3_000) { model.infer("重试",jpeg) })
            app.connect(0,late)
            assertEquals("新结果 继续",withTimeout(3_000) { model.infer("继续",jpeg) })
            assertTrue(late.models.isEmpty() && late.prompts.isEmpty())
            assertEquals(listOf(pack.id),replacement.models.toList())
        } finally { model.close() }
        app.assertReleased(2)
    }

    @Test fun cancelWhileBindingReleasesWithoutWaitingForAServiceCallback()=runBlocking {
        val app=Bindings(null,Worker())
        val model=OnPhoneModel(app,pack)
        val pending=launch(start=CoroutineStart.UNDISPATCHED) { model.infer("取消",jpeg) }
        try {
            assertEquals(1,app.bound.size)
            assertFalse(pending.isCompleted)
            withTimeout(2_000) { pending.cancelAndJoin() }
            assertTrue(pending.isCancelled)
            app.assertReleased(1)
            assertEquals("新结果 重试",withTimeout(2_000) { model.infer("重试",jpeg) })
        } finally {
            pending.cancel()
            model.close()
        }
        app.assertReleased(2)
    }

    @Test fun loadTimeoutCanRetryBeforeTheOldLoadReturns()=runBlocking {
        val blocked=BlockedCall()
        val old=Worker(loadModel={ blocked.block(); 1 })
        val app=Bindings(old,Worker())
        val model=OnPhoneModel(app,pack,loadMs=600)
        try {
            expectTimeout(model)
            app.assertReleased(1)
            blocked.assertStillBlocked()
            assertEquals("新结果 重试",withTimeout(2_000) { model.infer("重试",jpeg) })
            blocked.assertStillBlocked()
            assertTrue(old.prompts.isEmpty())
        } finally {
            blocked.release.countDown()
            model.close()
        }
        assertTrue(blocked.returned.await(2,TimeUnit.SECONDS))
        app.assertReleased(2)
    }

    @Test fun lateRecognitionCannotCompleteOrInvalidateTheReplacementRequest()=runBlocking {
        val stale=BlockedCall()
        val fresh=BlockedCall()
        val old=Worker { stale.block(); "过期结果" }
        val replacement=Worker { if(it=="重试") fresh.block(); "新结果 $it" }
        val app=Bindings(old,replacement)
        val model=OnPhoneModel(app,pack,replyMs=1_200)
        try {
            expectTimeout(model)
            app.assertReleased(1)
            stale.assertStillBlocked()
            val retry=async(Dispatchers.Default) { model.infer("重试",jpeg) }
            assertTrue(fresh.started.await(2,TimeUnit.SECONDS))
            stale.release.countDown()
            assertTrue(stale.returned.await(1,TimeUnit.SECONDS))
            assertFalse(retry.isCompleted)
            fresh.release.countDown()
            assertEquals("新结果 重试",withTimeout(2_000) { retry.await() })
            assertEquals("新结果 继续",withTimeout(2_000) { model.infer("继续",jpeg) })
            assertEquals(listOf(pack.id),replacement.models.toList())
            assertEquals(listOf("重试","继续"),replacement.prompts.toList())
        } finally {
            stale.release.countDown()
            fresh.release.countDown()
            model.close()
        }
        app.assertReleased(2)
    }

    @Test fun cancelDuringLoadDoesNotWaitForNativeCode() { cancelWhileBlocked(loading=true) }
    @Test fun cancelDuringRecognitionDoesNotWaitForNativeCode() { cancelWhileBlocked(loading=false) }

    private fun cancelWhileBlocked(loading:Boolean)=runBlocking {
        val blocked=BlockedCall()
        val old=if(loading) Worker(loadModel={ blocked.block(); 1 })
            else Worker { blocked.block(); "过期结果" }
        val app=Bindings(old,Worker())
        val model=OnPhoneModel(app,pack)
        val result=CompletableDeferred<Throwable?>()
        val task=launch(Dispatchers.Default) {
            result.complete(runCatching { model.infer("取消",jpeg) }.exceptionOrNull())
        }
        try {
            assertTrue(blocked.started.await(3,TimeUnit.SECONDS))
            withTimeout(2_000) { task.cancelAndJoin() }
            assertTrue(withTimeout(1_000) { result.await() } is CancellationException)
            app.assertReleased(1)
            blocked.assertStillBlocked()
            assertEquals("新结果 重试",withTimeout(2_000) { model.infer("重试",jpeg) })
            blocked.assertStillBlocked()
        } finally {
            blocked.release.countDown()
            task.cancel()
            model.close()
        }
        assertTrue(blocked.returned.await(2,TimeUnit.SECONDS))
        app.assertReleased(2)
    }

    @Test fun emptyRecognitionIsAnImageErrorNotAnEngineFailure()=runBlocking {
        val app=Bindings(Worker { "" })
        val model=OnPhoneModel(app,pack)
        try {
            val failure=runCatching { withTimeout(3_000) { model.infer("价格",jpeg) } }.exceptionOrNull()
            assertTrue(failure is IOException && failure !is LocalModelProblem)
        } finally { model.close() }
        app.assertReleased(1)
    }
}
