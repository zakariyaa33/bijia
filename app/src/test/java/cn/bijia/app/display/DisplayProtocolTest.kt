package cn.bijia.app.display

import cn.bijia.app.platforms
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch

class DisplayProtocolTest {
    private val pkg = platforms.getValue("京东")

    private class FakeDisplay(
        private val id: Int = 18,
        private val supported: Boolean = true,
        private val backSucceeds: Boolean = true
    ) : DisplayVisit {
        val calls = mutableListOf<String>()
        override fun probe(): Boolean {
            calls.add("check")
            return supported
        }
        override fun open(shopPackage: String): Int {
            calls.add("open $shopPackage")
            if (!supported) throw SecurityException("do not forward exception messages")
            return id
        }
        override fun goBack(displayId: Int, shopPackage: String): Boolean {
            calls.add("back $displayId $shopPackage")
            return backSucceeds
        }
        override fun close() { calls.add("closed") }
    }

    private fun runVisit(
        visit: FakeDisplay, commands: String, shop: String = pkg, success: Boolean = true
    ): String {
        val output = ByteArrayOutputStream()
        val ok = DisplayProtocol.serve(arrayOf(shop, "10"), commands.byteInputStream(), output) { user ->
            assertEquals(10, user)
            visit
        }
        assertEquals(success, ok)
        return output.toString("US-ASCII")
    }

    @Test fun probeReleasesBeforeReplyThenConsumesOnlyItsAcknowledgement() {
        for (supported in listOf(false, true)) {
            val visit = FakeDisplay(supported = supported)
            val output = object : ByteArrayOutputStream() {
                override fun flush() { assertEquals(listOf("check", "closed"), visit.calls) }
            }
            val input = "CLOSE\r\nBACK\n".byteInputStream()
            assertTrue(DisplayProtocol.serve(arrayOf("CHECK", "0"), input, output) { visit })
            assertEquals(if (supported) "READY\n" else "RESTRICTED\n", output.toString("US-ASCII"))
            assertEquals("BACK\n", input.reader().readText())
            assertEquals(listOf("check", "closed"), visit.calls)
        }
    }

    @Test fun onlyVisitsTheRequestedShopAndStopsAtCloseWithEitherLineEnding() {
        for (shop in platforms.values) {
            val visit = FakeDisplay()
            assertEquals("DISPLAY 18\nOK\nOK\n", runVisit(visit, "BACK\r\nBACK\nCLOSE\r\nBACK\n", shop))
            assertEquals(listOf("open $shop", "back 18 $shop", "back 18 $shop", "closed"), visit.calls)
        }
    }

    @Test fun rejectsBadPackageUserAndExtraArgumentsBeforeCreatingAnyDisplay() {
        val invalid = listOf(
            emptyArray<String>(), arrayOf(pkg), arrayOf("CHECK", "-1"), arrayOf("CHECK", "0", pkg),
            arrayOf(pkg, "-1"), arrayOf(pkg, "+1"), arrayOf(pkg, "01"), arrayOf(pkg, "1\n"),
            arrayOf(pkg, "2147483647"), arrayOf("com.android.settings", "0"), arrayOf("$pkg --help", "0")
        )
        for (args in invalid) {
            val output = ByteArrayOutputStream()
            assertFalse(DisplayProtocol.serve(args, "".byteInputStream(), output) {
                throw AssertionError("Created a display for invalid arguments")
            })
            assertEquals("ERROR\n", output.toString("US-ASCII"))
        }
    }

    @Test fun endOfInputNeverDispatchesPartialCommands() {
        for (commands in listOf("", "B", "BACK", "CLOSE")) {
            val visit = FakeDisplay()
            assertEquals("DISPLAY 18\n", runVisit(visit, commands))
            assertEquals(listOf("open $pkg", "closed"), visit.calls)
        }
    }

    @Test fun unknownOrOversizedLinesCannotExecuteOrSwitchTargets() {
        for (command in listOf("BACK 0", "BACK\rX", "BACK;id", "back", "CHECK", "OPEN", "A".repeat(1024))) {
            val visit = FakeDisplay()
            assertEquals("DISPLAY 18\nERROR\n", runVisit(visit, "$command\nBACK\n", success = false))
            assertEquals(listOf("open $pkg", "closed"), visit.calls)
        }
    }

    @Test fun failuresAreReportedOnceAndAlwaysReleaseTheDisplay() {
        for (visit in listOf(FakeDisplay(0), FakeDisplay(-1), FakeDisplay(supported = false))) {
            assertEquals("ERROR\n", runVisit(visit, "BACK\n", success = false))
            assertEquals(listOf("open $pkg", "closed"), visit.calls)
        }
        val visit = FakeDisplay(backSucceeds = false)
        assertEquals("DISPLAY 18\nERROR\n", runVisit(visit, "BACK\nBACK\n", success = false))
        assertEquals(listOf("open $pkg", "back 18 $pkg", "closed"), visit.calls)
    }

    @Test(timeout = 3000) fun silentStreamExpiresAndReleasesTheVisit() {
        val stalled = object : InputStream() {
            override fun read(): Int {
                CountDownLatch(1).await()
                return -1
            }
        }
        val visit = FakeDisplay()
        val output = ByteArrayOutputStream()
        assertFalse(DisplayProtocol.serve(arrayOf(pkg, "0"), stalled, output, 100L) { visit })
        assertEquals("DISPLAY 18\nERROR\n", output.toString("US-ASCII"))
        assertEquals(listOf("open $pkg", "closed"), visit.calls)
    }
}
