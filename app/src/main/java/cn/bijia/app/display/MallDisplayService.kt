package cn.bijia.app.display

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import cn.bijia.app.platforms
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

// Only fixed operations, scoped to a new, disposable display. No shell interpreter.
internal object DisplayCommands {
    fun launch(id: Int, pkg: String, user: Int, activity: String): List<String> {
        require(id > 0 && pkg in platforms.values && user in USER_RANGE)
        require(activity.isNotBlank() && activity.length <= 512 &&
            activity.all { it.isLetterOrDigit() || it in "._$" })
        return listOf("/system/bin/cmd", "activity", "start-activity", "--user", user.toString(),
            "--display", id.toString(), "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER,
            "-f", "0x18800000", "-n", "$pkg/$activity") // NEW_TASK | MULTIPLE_TASK | EXCLUDE_FROM_RECENTS
    }
    fun back(id: Int): List<String> {
        require(id > 0)
        return listOf("/system/bin/cmd", "input", "-d", id.toString(), "keyevent", "KEYCODE_BACK")
    }
    // A full Android UID must fit into an Int, including the package's app ID.
    val USER_RANGE = 0 until (Int.MAX_VALUE / 100_000)
}

// Some shops have a MAIN/LAUNCHER entry but no DEFAULT category. Resolve their public
// launcher first, then use that exact component for both the system check and startup.
internal fun shopLauncher(manager: PackageManager, pkg: String): ComponentName {
    require(pkg in platforms.values)
    val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
    @Suppress("DEPRECATION")
    val launcher = manager.queryIntentActivities(query, 0).asSequence().mapNotNull { it.activityInfo }
        .firstOrNull { it.packageName == pkg && it.exported && it.enabled &&
            it.applicationInfo?.enabled == true && !it.name.isNullOrBlank() }
    return ComponentName(pkg, checkNotNull(launcher) { "未找到可公开启动的商城入口。" }.name)
}

/** Runs as a non-daemon Shizuku UserService. Only our app receives this binder. */
class MallDisplayService(context: Context) : IMallDisplay.Stub() {
    private val owner = context.applicationInfo.uid
    private val visit = ShopDisplay(context, owner / 100_000)

    private fun <T> asOwner(action: () -> T): T {
        check(Binder.getCallingUid() == owner)
        val calling = Binder.clearCallingIdentity()
        try { return action() } finally { Binder.restoreCallingIdentity(calling) }
    }

    @Synchronized
    override fun open(shopPackage: String): Int = asOwner { visit.open(shopPackage) }

    @Synchronized
    override fun goBack(displayId: Int, shopPackage: String): Boolean =
        asOwner { visit.goBack(displayId, shopPackage) }

    @Synchronized
    override fun close() = asOwner { visit.close() }

    // Transaction reserved by Shizuku for unbinding.
    @Synchronized
    override fun destroy() {
        try { visit.close() } finally { exitProcess(0) }
    }
}

internal interface DisplayVisit : AutoCloseable {
    fun probe(): Boolean
    fun open(shopPackage: String): Int
    fun goBack(displayId: Int, shopPackage: String): Boolean
}

/** Shared by the two authorized launchers. All operations belong to this one disposable display. */
internal class ShopDisplay(private val context: Context, private val user: Int) : DisplayVisit {
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var shop: String? = null
    private var thread: HandlerThread? = null

    private fun create(): Pair<Context, Int> {
        check(display == null)
        require(user in DisplayCommands.USER_RANGE)
        val shell = context.createPackageContext("com.android.shell", 0)
        check(shell.checkSelfPermission("android.permission.ADD_TRUSTED_DISPLAY") ==
            PackageManager.PERMISSION_GRANTED)
        check(shell.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS))
        val manager = checkNotNull(shell.getSystemService(DisplayManager::class.java))
        val drain = HandlerThread("mall-render").apply { start() }
        thread = drain
        // Drain buffers without retaining any frames. The accessibility service
        // requests screenshots only for a validated shop window when needed.
        val sink = ImageReader.newInstance(900, 1800, PixelFormat.RGBA_8888, 3)
        reader = sink
        sink.setOnImageAvailableListener({ source ->
            try { source.acquireLatestImage()?.close() } catch (_: IllegalStateException) { /* closing */ }
        }, Handler(drain.looper))
        // The public SDK's IntDef omits the four AOSP system flags below.
        // The system enforces permissions against the process that made this call.
        @SuppressLint("WrongConstant")
        val vd = checkNotNull(manager.createVirtualDisplay("拾价 · 临时副屏", 900, 1800, 360,
            sink.surface, FLAGS))
        display = vd
        val id = vd.display.displayId
        check(id > 0 && vd.display.isValid)
        return shell to id
    }

    override fun probe(): Boolean = try {
        create()
        true
    } catch (_: Exception) {
        false
    }

    override fun open(shopPackage: String): Int {
        require(shopPackage in platforms.values && display == null)
        try {
            val (shell, id) = create()
            val launcher = shopLauncher(shell.packageManager, shopPackage)
            val target = Intent.makeMainActivity(launcher).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            val activities = checkNotNull(shell.getSystemService(ActivityManager::class.java))
            check(activities.isActivityStartAllowedOnDisplay(shell, id, target))
            check(runFixed(DisplayCommands.launch(id, shopPackage, user, launcher.className)))
            shop = shopPackage
            return id
        } catch (e: Exception) {
            close()
            throw IllegalStateException("系统未允许在独立副屏中启动商城。", e)
        }
    }

    override fun goBack(displayId: Int, shopPackage: String): Boolean {
        val screen = display?.display
        return screen != null && screen.isValid && displayId == screen.displayId && shop == shopPackage &&
            runFixed(DisplayCommands.back(displayId))
    }

    override fun close() {
        shop = null
        try { display?.release() } finally {
            display = null
            try { reader?.close() } finally {
                reader = null
                thread?.quitSafely()
                thread = null
            }
        }
    }

    private fun runFixed(argv: List<String>): Boolean {
        val process = ProcessBuilder(argv).redirectErrorStream(true).start()
        return try {
            process.waitFor(8, TimeUnit.SECONDS) && process.exitValue() == 0 &&
                !process.inputStream.bufferedReader().use { it.readText() }.contains("Error:", ignoreCase = true)
        } finally {
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.close()
            process.outputStream.close()
            process.errorStream.close()
        }
    }

    private companion object {
        // AOSP DisplayManager system flags. No mirroring, secure content,
        // keyguard override or task migration to the default display on close.
        const val DESTROY_ON_REMOVAL = 1 shl 8
        const val TRUSTED = 1 shl 10
        const val OWN_FOCUS = 1 shl 14
        const val KEEP_TOP_FOCUS = 1 shl 16
        const val FLAGS = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DESTROY_ON_REMOVAL or
            TRUSTED or OWN_FOCUS or KEEP_TOP_FOCUS
    }
}
