package com.rocketgod.mayhem.core.uat

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FisbTest {
    private class BitWriter {
        private val bits = ArrayList<Int>()
        fun put(v: Int, n: Int): BitWriter { for (k in n - 1 downTo 0) bits.add((v shr k) and 1); return this }
        fun bytes(): ByteArray = ByteArray((bits.size + 7) / 8) { i -> var b = 0; for (k in 0 until 8) b = (b shl 1) or bits.getOrElse(i * 8 + k) { 0 }; b.toByte() }
    }

    private fun apdu(id: Int, tOpt: Int, month: Int = 0, day: Int = 0, hh: Int = 0, mm: Int = 0, ss: Int = 0): BitWriter {
        val w = BitWriter().put(0, 3).put(id, 11).put(0, 1).put(tOpt, 2)
        if (tOpt >= 2) w.put(month, 4).put(day, 5)
        w.put(hh, 5).put(mm, 6)
        if (tOpt and 1 == 1) w.put(ss, 6)
        return w
    }

    /** An uplink with the application-data flag set and one type-0 frame whose length field says [len]. */
    private fun uplink(data: ByteArray, len: Int = data.size, size: Int = 432): ByteArray {
        val msg = ByteArray(size)
        msg[6] = 0x20
        msg[8] = (len shr 1).toByte()
        msg[9] = ((len and 1) shl 7).toByte()
        System.arraycopy(data, 0, msg, 10, minOf(data.size, size - 10))
        return msg
    }

    @Test fun fourByteApduWithFullTimeIsSkipped() {
        val data = apdu(413, 3, 12, 31, 23, 59, 30).bytes().copyOf(4)
        assertTrue(Fisb.products(uplink(data)).isEmpty())
    }

    @Test fun fourByteApduWithDateIsSkipped() {
        val data = apdu(413, 2, 12, 31, 23, 59).bytes().copyOf(4)
        assertTrue(Fisb.products(uplink(data)).isEmpty())
    }

    @Test fun apduCutByTheEndOfTheMessageIsSkipped() {
        val data = apdu(63, 3, 6, 15, 12, 30, 0).bytes()
        // the frame says 30 bytes but the message ends 4 bytes into it
        assertTrue(Fisb.products(uplink(data, len = 30, size = 14)).isEmpty())
    }

    @Test fun fourByteApduWithHourAndMinuteStillParses() {
        val data = apdu(413, 0, hh = 18, mm = 45).bytes()
        assertEquals(4, data.size)
        val p = Fisb.products(uplink(data)).single()
        assertEquals(413, p.id); assertEquals(18, p.hh); assertEquals(45, p.mm)
        assertNull(p.month); assertNull(p.day)
        assertEquals(0, p.payload.size)
    }

    @Test fun fullApduKeepsItsTimeAndPayload() {
        val payload = byteArrayOf(0x11, 0x22, 0x33)
        val data = apdu(64, 3, 6, 15, 12, 30, 7).bytes() + payload
        val p = Fisb.products(uplink(data)).single()
        assertEquals(64, p.id); assertEquals(6, p.month); assertEquals(15, p.day); assertEquals(12, p.hh); assertEquals(30, p.mm)
        assertArrayEquals(payload, p.payload)
    }
}
