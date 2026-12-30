package cn.bijia.app.display

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import cn.bijia.app.MainActivity
import cn.bijia.app.R
import java.util.UUID

internal fun validPairCode(code:String) = code.length==6 && code.all { it in '0'..'9' }

/** A one-use notification reply bound to the currently visible setup flow. */
class PairingReply : BroadcastReceiver() {
    override fun onReceive(context:Context, intent:Intent) {
        val current=pending ?: run {
            // A stale notification can outlive the Activity's process. Never accept its code.
            val visible=context.getSystemService(NotificationManager::class.java)
                ?.activeNotifications?.any { it.id==NUMBER && !it.notification.actions.isNullOrEmpty() }==true
            if(visible) feedback(context,"配对已过期","请回到拾价，重新打开无线调试。")
            return
        }
        if(current.action!=intent.action || SystemClock.elapsedRealtime()>current.expires) return
        val code=RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CODE)?.toString()?.trim() ?: return
        cancel(context)
        current.submit(code)
    }

    companion object {
        internal const val CODE="pair-code"
        internal const val NUMBER=1027
        internal const val CHANNEL="pair_display"
        private const val LIFETIME=180_000L
        private class Request(val action:String,val expires:Long,val submit:(String)->Unit)
        private var pending:Request?=null

        internal fun cancel(context:Context) {
            pending=null
            context.getSystemService(NotificationManager::class.java)?.cancel(NUMBER)
        }

        private fun allowed(context:Context,manager:NotificationManager):Boolean {
            if(Build.VERSION.SDK_INT<34 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                !=PackageManager.PERMISSION_GRANTED) return false
            return manager.areNotificationsEnabled()
        }

        internal fun enabled(context:Context):Boolean = runCatching {
            val manager=context.getSystemService(NotificationManager::class.java) ?: return false
            allowed(context,manager) &&
                manager.getNotificationChannel(CHANNEL)?.importance!=NotificationManager.IMPORTANCE_NONE
        }.getOrDefault(false)

        internal fun openNotificationSettings(activity:Activity):Boolean {
            val manager=activity.getSystemService(NotificationManager::class.java)
            val intents=buildList {
                if(manager!=null && allowed(activity,manager) &&
                    manager.getNotificationChannel(CHANNEL)?.importance==NotificationManager.IMPORTANCE_NONE)
                    add(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE,activity.packageName)
                        .putExtra(Settings.EXTRA_CHANNEL_ID,CHANNEL))
                add(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE,activity.packageName))
                add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+activity.packageName)))
            }
            return launchSystem(activity,intents)
        }

        internal fun show(context:Context,submit:(String)->Unit):Boolean {
            cancel(context)
            if(Build.VERSION.SDK_INT<34 || !enabled(context)) return false
            val manager=context.getSystemService(NotificationManager::class.java) ?: return false
            try {
                manager.createNotificationChannel(NotificationChannel(CHANNEL,"本机副屏配对",NotificationManager.IMPORTANCE_HIGH))
                if(manager.getNotificationChannel(CHANNEL)?.importance==NotificationManager.IMPORTANCE_NONE) return false
            } catch(_:RuntimeException) { return false }
            val action=context.packageName+".PAIR."+UUID.randomUUID()
            val reply=PendingIntent.getBroadcast(context,NUMBER,
                Intent(context,PairingReply::class.java).setAction(action),
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE)
            val notification=Notification.Builder(context,CHANNEL)
                .setSmallIcon(R.drawable.ic_tag)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setContentTitle("拾价 · 输入配对码")
                .setContentText("保留系统配对窗口，展开通知，点「输入配对码」。")
                .setTimeoutAfter(LIFETIME)
                // Opening our Activity now would make Settings dismiss its pairing dialog.
                .setAllowSystemGeneratedContextualActions(false)
                .addAction(Notification.Action.Builder(null,"输入配对码",reply)
                    .setAuthenticationRequired(true)
                    .setAllowGeneratedReplies(false)
                    .addRemoteInput(RemoteInput.Builder(CODE).setLabel("6 位配对码").build()).build())
                .build()
            pending=Request(action,SystemClock.elapsedRealtime()+LIFETIME,submit)
            return try { manager.notify(NUMBER,notification); true }
            catch(_:RuntimeException) { pending=null; false }
        }

        internal fun feedback(context:Context,title:String,message:String,finished:Boolean=true) {
            if(!enabled(context)) return
            val manager=context.getSystemService(NotificationManager::class.java) ?: return
            runCatching {
                val status=Notification.Builder(context,CHANNEL)
                    .setSmallIcon(R.drawable.ic_tag)
                    .setVisibility(Notification.VISIBILITY_SECRET)
                    .setContentTitle(title)
                    .setContentText(message)
                    .setStyle(Notification.BigTextStyle().bigText(message))
                    .setTimeoutAfter(60_000)
                    .setAutoCancel(finished)
                if(finished) status.setContentIntent(PendingIntent.getActivity(context,NUMBER,
                    Intent(context,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE))
                else status.setOnlyAlertOnce(true)
                manager.notify(NUMBER,status.build())
            }
        }

        internal fun openSettings(activity:Activity,split:Boolean=false):Boolean {
            val intents=listOf("android.settings.WIRELESS_DEBUGGING_SETTINGS",
                Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,Settings.ACTION_SETTINGS).map { action ->
                Intent(action).apply {
                    if(split) addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            return launchSystem(activity,intents)
        }

        private fun launchSystem(activity:Activity,intents:List<Intent>):Boolean {
            for(intent in intents) {
                val info=activity.packageManager.resolveActivity(intent,PackageManager.MATCH_SYSTEM_ONLY or
                    PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: continue
                if(runCatching { activity.startActivity(intent.setClassName(info.packageName,info.name)) }.isSuccess)
                    return true
            }
            return false
        }
    }
}

/** Keep a notification-initiated pairing alive while Settings owns the foreground.
 * A code never enters this service or its intent. All lifecycle transitions run on Main. */
class PairingProgress : Service() {
    companion object {
        private var requested=false
        private var running:PairingProgress?=null

        internal fun begin(context:Context) {
            if(Build.VERSION.SDK_INT<34 || !PairingReply.enabled(context)) return
            requested=true
            try {
                checkNotNull(context.startForegroundService(Intent(context,PairingProgress::class.java)))
            } catch(_:RuntimeException) {
                // If the platform declines, leave the normal bound setup flow intact.
                requested=false
            }
        }

        internal fun finish() {
            requested=false
            running?.detach()
        }
    }

    override fun onBind(intent:Intent?) = null

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(Build.VERSION.SDK_INT<34) { stopSelf(); return START_NOT_STICKY }
        try {
            val manager=checkNotNull(getSystemService(NotificationManager::class.java))
            val existing=manager.activeNotifications.firstOrNull { it.id==PairingReply.NUMBER }?.notification
            val note=existing ?: Notification.Builder(this,PairingReply.CHANNEL)
                .setSmallIcon(R.drawable.ic_tag).setContentTitle("拾价正在配对")
                .setVisibility(Notification.VISIBILITY_SECRET).setOnlyAlertOnce(true)
                .setTimeoutAfter(60_000L).build()
            startForeground(PairingReply.NUMBER,note,ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
            running=this
            // A fast result can arrive before the service is scheduled. Preserve its notification.
            if(!requested) detach(existing!=null)
        } catch(_:RuntimeException) { stopSelf() }
        return START_NOT_STICKY
    }

    private fun detach(keep:Boolean=true) {
        if(running===this) running=null
        stopForeground(if(keep) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId:Int) = detach(false)
    override fun onTimeout(startId:Int,fgsType:Int) = detach(false)
    override fun onDestroy() {
        if(running===this) running=null
        super.onDestroy()
    }
}
