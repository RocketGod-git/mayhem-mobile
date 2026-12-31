package com.rocketgod.mayhem.desktop.usb

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Test

/** The pure HackRF vendor-protocol maths, with no USB handle anywhere. */
class DesktopHackRfProtocolTest {

    /**
     * Calls one helper of the transport object. [putLe32] and [gainStages] are private, so they are reached through
     * reflection: the desktop module is the other lane's file, and the tests must not widen its surface.
     */
    private fun call(name: String, vararg args: Any?): Any? {
        val m = DesktopHackRf::class.java.declaredMethods.first { it.name == name }
        m.isAccessible = true
        return m.invoke(DesktopHackRf, *args)
    }

    /** One RxSettings snapshot; amp is 1 on, 0 off, -1 derived from the total. */
    private fun settings(lna: Int, vga: Int, amp: Int, gainTenthDb: Int): Any {
        val type = DesktopHackRf::class.java.declaredClasses.first { it.simpleName == "RxSettings" }
        val ctor = type.declaredConstructors.first { it.parameterCount == 9 }.apply { isAccessible = true }
        return ctor.newInstance(2_000_000, 100_000_000L, 2_500_000, gainTenthDb, lna, vga, amp, false, 0)
    }

    @Test
    fun putLe32WritesTheVendorStructLayout() {
        val b = ByteBuffer.allocate(8)
        call("putLe32", b, 0, 0x0A0B0C0D)
        call("putLe32", b, 4, -1)

        assertEquals(
            listOf(0x0D, 0x0C, 0x0B, 0x0A, 0xFF, 0xFF, 0xFF, 0xFF),
            b.array().map { it.toInt() and 0xFF },
        )
    }

    @Test
    fun gainStagesRoundToTheRegisterSteps() {
        // A per-stage setting: LNA steps by 8, VGA by 2, so the register gets the step below the request.
        assertEquals(Triple(true, 24, 30), call("gainStages", settings(lna = 25, vga = 31, amp = 1, gainTenthDb = 0)))
        // A total-only setting is split in half first; the +14 dB amp is never switched on implicitly.
        assertEquals(Triple(false, 24, 36), call("gainStages", settings(lna = -1, vga = 0, amp = -1, gainTenthDb = 600)))
    }

    @Test
    fun ppmCorrectionAsksForTheRightFrequency() {
        // A crystal running 20 ppm fast lands on the dial when the host asks 20 ppm lower, and the other way round.
        assertEquals(99_998_000L, DesktopHackRf.hackrfTuneHz(100_000_000L, 20))
        assertEquals(100_002_000L, DesktopHackRf.hackrfTuneHz(100_000_000L, -20))
        assertEquals(100_000_000L, DesktopHackRf.hackrfTuneHz(100_000_000L, 0))
    }

    @Test
    fun basebandFilterIsTheLargestBelowTheRate() {
        assertEquals(1_750_000, DesktopHackRf.bbFilterRoundDownLt(2_000_000))
        assertEquals(2_500_000, DesktopHackRf.bbFilterRoundDownLt(3_000_000))
        // Below the smallest supported bandwidth the smallest is used, as libhackrf does.
        assertEquals(1_750_000, DesktopHackRf.bbFilterRoundDownLt(1_000_000))
    }
}
