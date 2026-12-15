package com.rocketgod.mayhem.usb

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RtlSdrBiasTeeTest {
    // The RTL2832U's system block (2) as seen over vendor control transfers: GPO 0x3001, GPOE 0x3003, GPD 0x3004.
    private class FakeDongle(gpo: Int = 0) : UsbCtl {
        val regs = HashMap<Int, Int>().apply { put(GPO, gpo); put(GPOE, 0); put(GPD, 0xff) }
        val gpoWrites = ArrayList<Int>()
        var closed = false

        override fun controlTransfer(requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray?, length: Int, timeout: Int): Int {
            if (closed) return -1
            if (index shr 8 != 2) return length
            if (requestType == 0xC0) { buffer!![0] = (regs[value] ?: 0).toByte(); return length }
            val v = buffer!![0].toInt() and 0xff
            regs[value] = v
            if (value == GPO) gpoWrites.add(v)
            return length
        }
    }

    private class FakeLink(val dongle: FakeDongle, val onStream: () -> Boolean) : RtlSdr.Link {
        var biasWhileStreaming = -1
        override val ctl: UsbCtl get() = dongle
        override fun claim() = 0x81
        override fun clearHalt() {}
        override fun stream(onStatus: (String) -> Unit): Boolean {
            biasWhileStreaming = dongle.regs[GPO]!! and 1
            return onStream()
        }
        override fun release() {}
        override fun close() { dongle.closed = true }
    }

    @After fun reset() { RtlSdr.targetBiasTee = false }

    @Test fun aSessionWithTheBiasTeeOnIsAbortedWithGpio0LowBeforeTheDongleCloses() {
        RtlSdr.targetBiasTee = true
        val d = FakeDongle()
        val link = FakeLink(d) { RtlSdr.abort(); false }
        RtlSdr.session(null, {}) { link }

        assertEquals("bring-up switched the bias tee on", 1, link.biasWhileStreaming)
        assertTrue(d.closed)
        assertEquals("the last GPO write before close clears bit 0", 0, d.gpoWrites.last() and 1)
        assertEquals(0, d.regs[GPO]!! and 1)
        assertFalse(RtlSdr.running)
    }

    @Test fun aSessionThatFailsStillEndsWithGpio0Low() {
        RtlSdr.targetBiasTee = true
        val d = FakeDongle()
        val link = FakeLink(d) { throw IllegalStateException("bulk read failed") }
        RtlSdr.session(null, {}) { link }

        assertEquals(1, link.biasWhileStreaming)
        assertTrue(d.closed)
        assertEquals(0, d.gpoWrites.last() and 1)
    }

    @Test fun aReopenSwitchesTheOldOpenOffAndTheNewOneBackOn() {
        RtlSdr.targetBiasTee = true
        val first = FakeDongle(); val second = FakeDongle()
        val a = FakeLink(first) { true }
        val b = FakeLink(second) { RtlSdr.abort(); false }
        val opens = ArrayDeque(listOf(a, b))
        RtlSdr.session(null, {}) { opens.removeFirstOrNull() }

        assertTrue("reopened", opens.isEmpty())
        assertEquals(1, a.biasWhileStreaming)
        assertTrue(first.closed)
        assertEquals("the stalled open ends with GPIO0 low before it closes", 0, first.gpoWrites.last() and 1)
        assertEquals("the reopened dongle gets the bias tee back", 1, b.biasWhileStreaming)
        assertTrue(second.closed)
        assertEquals(0, second.gpoWrites.last() and 1)
    }

    @Test fun biasTeeEnabledThenAbortedEndsWithGpio0Low() {
        val d = FakeDongle()
        RtlSdr.attach(d)
        RtlSdr.targetBiasTee = true
        RtlSdr.applyBias()
        assertTrue("bias tee switched on", d.gpoWrites.last() and 1 == 1)
        assertEquals("GPIO0 is an output", 1, d.regs[GPOE]!! and 1)

        RtlSdr.abort()
        RtlSdr.biasOff()

        assertEquals("the last GPO write clears bit 0", 0, d.gpoWrites.last() and 1)
        assertEquals(0, d.regs[GPO]!! and 1)
    }

    @Test fun aDongleLeftPoweredIsSwitchedOffAtTheNextOpen() {
        val d = FakeDongle(gpo = 0x01)
        RtlSdr.attach(d)
        RtlSdr.targetBiasTee = false
        RtlSdr.applyBias()
        assertTrue("GPO was written", d.gpoWrites.isNotEmpty())
        assertEquals(0, d.regs[GPO]!! and 1)
    }

    @Test fun switchingOffKeepsTheOtherPins() {
        // GPIO5 high is the V4L's direct antenna path
        val d = FakeDongle(gpo = 0x20)
        RtlSdr.attach(d)
        RtlSdr.targetBiasTee = true
        RtlSdr.applyBias()
        assertEquals(0x21, d.regs[GPO])
        RtlSdr.biasOff()
        assertEquals(0x20, d.regs[GPO])
    }

    @Test fun anOpenThatNeverAppliedTheBiasTeeStillEndsWithGpio0Low() {
        val d = FakeDongle(gpo = 0x01)
        RtlSdr.attach(d)
        RtlSdr.biasOff()
        assertEquals(0, d.regs[GPO]!! and 1)
    }

    private companion object {
        const val GPO = 0x3001; const val GPOE = 0x3003; const val GPD = 0x3004
    }
}
