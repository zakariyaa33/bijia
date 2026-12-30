package cn.bijia.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import rikka.shizuku.Shizuku

internal enum class DisplayStatus {
    Unsupported, Missing, Stopped, Denied, Restricted, Ready, Paired, Connecting, BuiltIn;
    val usable get() = this==Ready || this==BuiltIn
}

internal fun displayAccess(context: Context): DisplayStatus {
    if (Build.VERSION.SDK_INT < 34) return DisplayStatus.Unsupported
    if (!Shizuku.pingBinder()) {
        return if (context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api") == null)
            DisplayStatus.Missing else DisplayStatus.Stopped
    }
    return try {
        when {
            Shizuku.getVersion() < 13 -> DisplayStatus.Stopped
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> DisplayStatus.Denied
            !context.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS) ||
                Shizuku.checkRemotePermission("android.permission.ADD_TRUSTED_DISPLAY") !=
                    PackageManager.PERMISSION_GRANTED -> DisplayStatus.Restricted
            else -> DisplayStatus.Ready
        }
    } catch (_: RuntimeException) {
        DisplayStatus.Stopped
    }
}

internal class DisplayAccess(private val refresh: () -> Unit) : AutoCloseable {
    private val received = Shizuku.OnBinderReceivedListener { refresh() }
    private val lost = Shizuku.OnBinderDeadListener { refresh() }
    private val result = Shizuku.OnRequestPermissionResultListener { request, _ ->
        if (request == REQUEST) refresh()
    }
    init {
        Shizuku.addBinderReceivedListener(received)
        Shizuku.addBinderDeadListener(lost)
        Shizuku.addRequestPermissionResultListener(result)
    }
    fun request() = Shizuku.requestPermission(REQUEST)
    override fun close() {
        Shizuku.removeBinderReceivedListener(received)
        Shizuku.removeBinderDeadListener(lost)
        Shizuku.removeRequestPermissionResultListener(result)
    }
    companion object { private const val REQUEST = 1201 }
}
