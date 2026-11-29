// Twin of web/src/dsp/ism/pirate/hyundai-fsk.ts. Worked out from a Hyundai ix20 (2011) lock press, not a ProtoPirate port.
package com.rocketgod.mayhem.core.apps.ism.pirate

import com.rocketgod.mayhem.core.apps.MeshField

/**
 * Hyundai FSK: 2-FSK about ±35 kHz on 433.92 MHz, Manchester at 500 us a half bit (1 kbit/s; upper tone then lower is
 * a 1). A press is about 100 ms of zero bits, then the same frame four times, each after a 4 ms hold on the upper
 * tone: seven zero bits, the bits 1 0, then a 32-bit ID that stays the same, a 32-bit code that changes every press,
 * a check byte (the XOR of the eight before it) and one more byte. The buttons are not known yet: only lock has been
 * heard, so the button is not shown.
 */
class PPHyundaiFsk : PPDecoder("Hyundai FSK", PPModulation.FM, PPConst(500, 1000, 150, 72)) {
    /** Half bits since the last break: true is the upper tone (the FM list also runs every decoder inverted). */
    private val half = ArrayList<Boolean>()
    private var lastKey = ""
    private var code = 0L; private var check = 0; private var extra = 0

    override fun reset() { super.reset(); half.clear() }

    override fun feed(level: Boolean, duration: Int) {
        val n = if (isShort(duration)) 1 else if (isLong(duration)) 2 else 0
        if (n > 0) {
            repeat(n) { half.add(level) }
            if (half.size > 600) half.subList(0, half.size - 600).clear()
            return
        }
        // a hold (the 4 ms gap between copies, upper tone) closes a frame: its first half completes the last bit
        if (duration >= 2500 && level) half.add(true)
        frame()
        half.clear()
    }

    /** The frame at the end of the half bits: zeros, then 1 0, then 80 bits. */
    private fun frame() {
        val h = half
        var s = h.size - 164
        while (s >= 10) {
            val at = s; s--
            // the sync: 1 (upper, lower) then 0 (lower, upper), after five zero bits (lower, upper)
            if (!(h[at] && !h[at + 1] && !h[at + 2] && h[at + 3])) continue
            if ((1..5).any { k -> h[at - 2 * k] || !h[at - 2 * k + 1] }) continue
            val bits = IntArray(80)
            var good = true
            for (k in 0 until 80) {
                val a = h[at + 4 + 2 * k]; val b = h[at + 5 + 2 * k]
                if (a == b) { good = false; break }
                bits[k] = if (a) 1 else 0
            }
            if (!good) continue
            val by = IntArray(10) { k -> var v = 0; for (j in 0 until 8) v = (v shl 1) or bits[8 * k + j]; v }
            var x = 0; for (k in 0 until 8) x = x xor by[k]
            if (x != by[8]) continue
            val id = (by[0].toLong() shl 24) or (by[1].toLong() shl 16) or (by[2].toLong() shl 8) or by[3].toLong()
            if (id == 0L || id == 0xFFFFFFFFL) continue
            val key = by.joinToString("") { "%02X".format(it) }
            // the four copies of one press read the same: one hit a press
            if (key == lastKey) return
            lastKey = key
            code = (by[4].toLong() shl 24) or (by[5].toLong() shl 16) or (by[6].toLong() shl 8) or by[7].toLong()
            check = by[8]; extra = by[9]
            data = (id shl 32) or code; dataCountBit = 80; serial = id
            emit()
            return
        }
    }

    override fun describe(): PPHit = PPHit(name, dataCountBit, lastKey, serial, null, null,
        listOf(MeshField("Code", hx("%08X", code)), MeshField("Check", hx("%02X", check.toLong()) + " - OK"), MeshField("Extra", hx("%02X", extra.toLong()))))

    override fun cString(h: PPHit): String =
        "${h.name} ${h.bits}bit | Key:${h.key} | " + hx("Sn:%08X", h.serial ?: 0) + " | Code:${h.field("Code")} | Check:${h.field("Check")}"
}
