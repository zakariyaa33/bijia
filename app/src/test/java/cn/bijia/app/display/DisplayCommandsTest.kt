package cn.bijia.app.display

import cn.bijia.app.platforms
import org.junit.Assert.*
import org.junit.Test

class DisplayCommandsTest {
    @Test fun everyCommandRequiresANonDefaultDisplayAndOneOfTheThreeShops() {
        for (id in listOf(-1, 0)) {
            assertThrows(IllegalArgumentException::class.java) { DisplayCommands.back(id) }
            assertThrows(IllegalArgumentException::class.java) { DisplayCommands.launch(id, platforms.getValue("京东"), 0,"Shop") }
        }
        for (invalid in listOf("", "android", "com.android.settings", "com.taobao.taobao --display 0")) {
            assertThrows(IllegalArgumentException::class.java) { DisplayCommands.launch(9, invalid, 0,"Shop") }
        }
        for (invalid in listOf("", "app/Class", "Shop --display 0", "Shop\n")) {
            assertThrows(IllegalArgumentException::class.java) { DisplayCommands.launch(9, platforms.getValue("京东"), 0,invalid) }
        }
    }

    @Test fun launchAndBackUseOnlyTheAssignedDisplay() {
        for (pkg in platforms.values) {
            val args = DisplayCommands.launch(53, pkg, 0, "shop.Start")
            assertEquals("53", args[args.indexOf("--display") + 1])
            assertEquals("$pkg/shop.Start", args[args.indexOf("-n") + 1])
            assertEquals("0", args[args.indexOf("--user") + 1])
            assertFalse(args.contains("-S"))
            assertFalse(args.contains("-d"))
        }
        assertEquals(listOf("/system/bin/cmd", "input", "-d", "53", "keyevent", "KEYCODE_BACK"),
            DisplayCommands.back(53))
    }
}
