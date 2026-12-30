package cn.bijia.app.device

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.annotation.MainThread
import cn.bijia.app.MainActivity
import cn.bijia.app.R
import java.util.UUID

/** The ViewModel owns the job. This service only keeps its user-initiated data transfer in the foreground. */
class PriceTaskService : Service() {
    private class Task(val download:Boolean,val stop: () -> Unit) {
        val stopAction = "cn.bijia.app.STOP_PRICE_" + UUID.randomUUID()
        var service: PriceTaskService? = null
    }

    companion object {
        private const val CHANNEL = "price_task"
        private const val BEGIN = "cn.bijia.app.BEGIN_PRICE"
        private const val NOTIFICATION = 1001
        private var current: Task? = null

        // Agent serializes tasks on Main. Notification callbacks and service lifecycle use the same thread.
        @MainThread
        internal fun begin(context: Context, download:Boolean=false, onStop: () -> Unit): AutoCloseable {
            check(current == null) { "已有任务正在执行。" }
            val task = Task(download,onStop)
            current = task
            try {
                checkNotNull(context.startForegroundService(Intent(context, PriceTaskService::class.java).setAction(BEGIN)))
            } catch (e: RuntimeException) {
                current = null
                throw IllegalStateException("无法启动服务，请在拾价前台重新发起。", e)
            }
            return AutoCloseable {
                if (current === task) {
                    current = null
                    task.service?.finish()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val task = current
        if (intent?.action == BEGIN) {
            task?.service = this
            try {
                // Even a very short job can finish before Android delivers its foreground start.
                startForeground(NOTIFICATION, notification(task), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } catch (_: RuntimeException) {
                cancelTask()
                return START_NOT_STICKY
            }
        } else if (task != null && intent?.action == task.stopAction && task.service === this) {
            cancelTask()
        }
        if (task == null) finish()
        return START_NOT_STICKY
    }

    private fun notification(task: Task?): Notification {
        requireNotNull(getSystemService(NotificationManager::class.java)).createNotificationChannel(
            NotificationChannel(CHANNEL, "比价与模型下载", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tag)
            .setContentTitle(if(task?.download==true) "拾价正在下载本机模型" else "拾价正在比价")
            .setContentText("点按查看进度")
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (task != null) {
            val stop = PendingIntent.getService(this, 0, Intent(this, PriceTaskService::class.java)
                .setAction(task.stopAction), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            builder.addAction(Notification.Action.Builder(null, "停止", stop).build())
        }
        return builder.build()
    }

    private fun finish() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cancelTask() {
        val task = current?.takeIf { it.service === this }
        if (task != null) current = null
        finish()
        task?.stop?.invoke()
    }

    override fun onTaskRemoved(rootIntent: Intent?) = cancelTask()
    override fun onTimeout(startId: Int, fgsType: Int) = cancelTask()

    override fun onDestroy() {
        if (current?.service === this) cancelTask()
        super.onDestroy()
    }
}
