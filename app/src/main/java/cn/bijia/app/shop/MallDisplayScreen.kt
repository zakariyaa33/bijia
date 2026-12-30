package cn.bijia.app.shop

import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import cn.bijia.app.device.ScreenInterrupted
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** One app-owned virtual display per visit. Only the host can start or leave an activity there. */
internal interface MallDisplayHost {
    suspend fun open(pkg: String): Int
    fun live(displayId: Int, pkg: String): Boolean
    suspend fun back(displayId: Int, pkg: String)
    suspend fun close()
}

internal class MallDisplayScreen(private val host: MallDisplayHost) : NodeScreen() {
    private var displayId = Display.INVALID_DISPLAY
    private var opening = false

    override suspend fun openShop(): String? {
        if (Build.VERSION.SDK_INT < 34) throw ScreenInterrupted("副屏核价需要 Android 14 或更高版本")
        opening = true
        val id = host.open(pkg)
        if (id <= Display.DEFAULT_DISPLAY) throw ScreenInterrupted("未能建立独立副屏，已停止核价")
        displayId = id
        return null
    }

    override fun leftShop(): Nothing =
        throw ScreenInterrupted("副屏无法访问目标商城，已停止核价。请确认商城支持副屏并已登录")

    override fun root(active: () -> Boolean): AccessibilityNodeInfo? {
        val id = displayId
        if (id <= Display.DEFAULT_DISPLAY || !active()) leftShop()
        if (!host.live(id, pkg)) throw ScreenInterrupted("副屏连接或授权已失效，已停止核价")
        if (!active()) return null
        // Android orders interactive windows from top to bottom. Focus may stay on
        // the user's main display. Never inspect that display, search for our package
        // under an unrelated window or fall back to rootInActiveWindow.
        val displays = owner.windowsOnAllDisplays
        try {
            if (!active()) return null
            val window = displays[id]?.firstOrNull {
                it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD
            } ?: return null
            if (window.displayId != id || window.id < 0 || window.isInPictureInPictureMode ||
                window.type != AccessibilityWindowInfo.TYPE_APPLICATION) leftShop()
            val node = window.root ?: return null
            if (!active()) return null
            if (node.windowId != window.id || node.packageName?.toString() != pkg) leftShop()
            return node
        } finally {
            // Android returns copies for all displays. Release even a rejected window
            // without asking for a root on any other display.
            for (i in 0 until displays.size()) {
                displays.valueAt(i).forEach { it.recycle() }
            }
        }
    }

    override suspend fun goBack(): Boolean {
        checkActive()
        if (displayId <= Display.DEFAULT_DISPLAY) leftShop()
        host.back(displayId, pkg)
        return true
    }

    override suspend fun release() {
        super.release()
        displayId = Display.INVALID_DISPLAY
        if (!opening) return
        opening = false
        withContext(NonCancellable) { host.close() }
    }
}
