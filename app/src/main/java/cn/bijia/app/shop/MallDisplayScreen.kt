package cn.bijia.app.shop

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import cn.bijia.app.device.ScreenInterrupted
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** One app-owned virtual display per visit. Only the host can start or leave an activity there. */
internal interface MallDisplayHost {
    suspend fun open(pkg: String): Int
    fun live(displayId: Int, pkg: String): Boolean
    suspend fun back(displayId: Int, pkg: String)
    suspend fun close()
}

internal class MallDisplayScreen(private val host: MallDisplayHost) : NodeScreen() {
    override val supportsLiveDetails=true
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
            // JD leaves an empty non-focused two-pixel edge window over its focused SKU sheet.
            if (pkg==ShopRules.packages["京东"] && !window.isFocused && !node.isEditable &&
                !node.isPassword && node.text.isNullOrEmpty() && node.contentDescription.isNullOrEmpty() &&
                Rect().also { window.getBoundsInScreen(it) }.width() in 1..2) {
                val sheet=displays[id]?.dropWhile { it.id!=window.id }?.getOrNull(1) ?: return null
                if(sheet.displayId!=id || sheet.id<0 || !sheet.isFocused || sheet.isInPictureInPictureMode ||
                    sheet.type!=AccessibilityWindowInfo.TYPE_APPLICATION) leftShop()
                val body=sheet.root ?: return null
                if(body.windowId!=sheet.id || body.packageName?.toString()!=pkg) leftShop()
                return body
            }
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

    // The image occupies the top of the freshly revalidated PDD grid tile.
    override suspend fun tapProductImage(windowId:Int,tile:Rect):Boolean {
        if(pkg!=ShopRules.packages["拼多多"] || tile.isEmpty || tile.height()<=tile.width()) leftShop()
        return displayGesture(windowId,60) { bounds ->
            val photo=productPhoto(tile,bounds)
            Path().apply { moveTo(photo.exactCenterX(),photo.exactCenterY()) }
        }
    }

    override suspend fun revealTaobaoSpecs(page:ForegroundPage,swipe:DetailSwipe):Boolean {
        if(pkg!=ShopRules.packages["淘宝"]) leftShop()
        return displayGesture(page.page.windowId,850) { bounds ->
            if(bounds!=page.bounds || !bounds.contains(swipe.x,swipe.startY) ||
                !bounds.contains(swipe.x,swipe.endY) ||
                swipe.startY-swipe.endY !in (bounds.height()*16/100)..(bounds.height()*3/10)) leftShop()
            Path().apply {
                moveTo(swipe.x.toFloat(),swipe.startY.toFloat())
                lineTo(swipe.x.toFloat(),swipe.endY.toFloat())
            }
        }
    }

    private suspend fun displayGesture(windowId:Int,duration:Long,makePath:(Rect)->Path):Boolean {
        checkActive()
        val id=displayId
        if(id<=Display.DEFAULT_DISPLAY || !host.live(id,pkg)) leftShop()
        val path:Path
        val displays=owner.windowsOnAllDisplays
        try {
            // A gesture could hit an IME or overlay. Unlike a node action, require the
            // expected application itself to be the top window of the owned display.
            val first=displays[id]?.firstOrNull() ?: leftShop()
            if(first.id!=windowId || first.displayId!=id || first.type!=AccessibilityWindowInfo.TYPE_APPLICATION ||
                first.isInPictureInPictureMode || first.root?.packageName?.toString()!=pkg) leftShop()
            val bounds=Rect().also { first.getBoundsInScreen(it) }
            if(Rect().also { first.root?.getBoundsInScreen(it) }!=bounds) leftShop()
            path=makePath(bounds)
        } finally {
            for(i in 0 until displays.size()) displays.valueAt(i).forEach { it.recycle() }
        }
        val gesture=GestureDescription.Builder().setDisplayId(id)
            .addStroke(GestureDescription.StrokeDescription(path,0,duration)).build()
        return suspendCancellableCoroutine { pending ->
            val callback=object:AccessibilityService.GestureResultCallback() {
                override fun onCompleted(description:GestureDescription) { if(pending.isActive) pending.resume(true) }
                override fun onCancelled(description:GestureDescription) { if(pending.isActive) pending.resume(false) }
            }
            if(!ShopBridge.current(this) || displayId!=id || !pending.isActive ||
                !owner.dispatchGesture(gesture,callback,null)) {
                if(pending.isActive) pending.resume(false)
            }
        }
    }

    override suspend fun release() {
        super.release()
        displayId = Display.INVALID_DISPLAY
        if (!opening) return
        opening = false
        withContext(NonCancellable) { host.close() }
    }
}
