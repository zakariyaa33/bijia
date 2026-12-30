package cn.bijia.app.display

import android.os.Looper
import cn.bijia.app.device.ScreenInterrupted
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Binder transactions may outlive the caller, even after interrupt(). Bound both
 * the wait and the number of outstanding calls. Keep probes independent of long
 * calls so a blocked launch cannot consume all the threads used for liveness.
 */
internal object DisplayRpc {
    private fun pool(name: String, count: Int) =
        ThreadPoolExecutor(count, count, 30, TimeUnit.SECONDS, ArrayBlockingQueue(count),
            { task -> Thread(task, name).apply { isDaemon = true } }).apply { allowCoreThreadTimeOut(true) }

    private val operations = pool("display-visit", 4)
    private val probes = pool("display-check", 2)

    // These synchronous gates must fail closed. In particular, do not cache a
    // previously successful check when the display may have been revoked.
    fun probe(check: () -> Boolean): Boolean {
        val timeout = if (Looper.myLooper() === Looper.getMainLooper()) 80L else 750L
        val task = FutureTask { check() }
        return try {
            probes.execute(task)
            task.get(timeout, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            false
        } finally {
            task.cancel(true)
        }
    }

    suspend fun <T : Any> call(timeoutMs: Long, block: () -> T): T =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<T> { result ->
                val task = FutureTask {
                    if (result.isActive) result.resumeWith(runCatching(block))
                }
                result.invokeOnCancellation { task.cancel(true) }
                try {
                    operations.execute(task)
                } catch (_: RejectedExecutionException) {
                    result.resumeWith(Result.failure(ScreenInterrupted("副屏服务未响应，请重新连接。")))
                }
            }
        } ?: throw ScreenInterrupted("副屏服务响应超时，已停止本次操作。请检查连接后重试。")
}
