package com.rocketgod.mayhem.usb

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RtlSdrBiasTeeTest {
    // The RTL2832U's system block (2) as seen over vendor control transfers: GPO 0x3001, GPOE 0x3003, GPD 0x3004.
    private class FakeDongle(gpo: Int = 0) : UsbCtl {
        val regs = HashMap<Int, Int>().apply { put(GPO, gpo); put(GPOE, 0); put(GPD, 0xff) }
        val gpoWrites = ArrayList<Int>()

        override fun controlTransfer(requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray?, length: Int, timeout: Int): Int {
            if (index shr 8 != 2) return length
            if (requestType == 0xC0) { buffer!![0] = (regs[value] ?: 0).toByte(); return length }
            val v = buffer!![0].toInt() and 0xff
            regs[value] = v
            if (value == GPO) gpoWrites.add(v)
            return length
        }
    }

    @After fun reset() { RtlSdr.targetBiasTee = false }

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
