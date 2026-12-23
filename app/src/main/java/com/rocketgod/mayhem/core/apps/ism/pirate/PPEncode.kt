/**
 * Encoders for ProtoPirate's EMULATE: the inverse of the receive decoders, built from the published algorithms, so
 * the next press of a remote can be transmitted with its counter stepped on. Each encoder returns a pulse train in
 * the Flipper `.sub` convention (signed microseconds, positive = carrier on / tone high, negative = off / tone low).
 * Pure functions, no radio: the caller turns the pulses into a RAW `.sub` and hands it to the Transmit app's gate and
 * safety modal, which decide whether a single one ever reaches the air. Twin of the web app's pp-encode.ts.
 *
 * KeeLoq re-encrypts with the manufacturer key; Security+ re-obfuscates with its published encoding; fixed-code
 * remotes (Princeton and the like) are sent as heard. A protocol with no encoder here keeps EMULATE disabled.
 */
package com.rocketgod.mayhem.core.apps.ism.pirate

/** A ready-to-send transmission: the pulse train, OOK or FSK, where, and the Flipper `.sub` key-file fields. */
data class PPTx(val pulses: IntArray, val fsk: Boolean, val shiftHz: Int, val fields: Map<String, String>)

object PPEncode {
    private const val MASK32 = 0xFFFFFFFFL
    private fun hex16(v: Long): String = String.format(java.util.Locale.US, "%016X", v)
    private fun hx(v: Long, w: Int): String = java.lang.Long.toHexString(v).uppercase().padStart(w, '0')
    /** Transmit a value most-significant bit first through per-bit pulse makers. */
    private inline fun bitsMsb(data: Long, n: Int, one: () -> Unit, zero: () -> Unit) {
        for (i in n - 1 downTo 0) if ((data ushr i) and 1L == 1L) one() else zero()
    }

    // ---- LevelDuration builder (pp_emit / pp_emit_merge) ------------------------------------------------
    private class LD(val list: ArrayList<Pair<Boolean, Int>> = ArrayList()) {
        fun emit(level: Boolean, us: Int) { list.add(level to us) }
        fun merge(level: Boolean, us: Int) {
            val last = list.lastOrNull()
            if (last != null && last.first == level) list[list.size - 1] = level to (last.second + us) else list.add(level to us)
        }
        fun shortPairs(te: Int, pairs: Int) { for (p in 0 until pairs) { emit(true, te); emit(false, te) } }
        fun toPulses(): IntArray = IntArray(list.size) { if (list[it].first) list[it].second else -list[it].second }
    }

    private fun crc8poly(bytes: IntArray): Int = PPMath.crc8(bytes, 0x7F, 0x00)

    // ====================================================================================================
    // Princeton PT2262 / EV1527 fixed-code remotes
    // ====================================================================================================
    fun princetonEncode(serial: Int, button: Int, teShort: Int = 390, repeats: Int = 4): PPTx {
        val teLong = teShort * 3
        val data = (((serial and 0xFFFFF) shl 4) or (button and 0xF))
        val pulses = ArrayList<Int>()
        fun frame() {
            bitsMsb(data.toLong() and MASK32, 24, { pulses.add(teLong); pulses.add(-teShort) }, { pulses.add(teShort); pulses.add(-teLong) })
            pulses.add(teShort); pulses.add(-teShort * 31)
        }
        repeat(maxOf(1, repeats)) { frame() }
        return PPTx(pulses.toIntArray(), false, 0, mapOf("Protocol" to "Princeton", "Bit" to "24", "Key" to hex16(data.toLong() and MASK32),
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx((button and 0xF).toLong(), 1), "TE" to teShort.toString(), "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    // ====================================================================================================
    // KeeLoq HCS2xx/3xx rolling code
    // ====================================================================================================
    enum class KeeloqLearn { SIMPLE, NORMAL }
    fun keeloqHop(serial: Int, button: Int, counter: Int, learnedKey: Long): Long {
        val disc = serial and 0x3FF
        val plain = ((button.toLong() and 0xF) shl 28) or ((disc.toLong()) shl 16) or (counter.toLong() and 0xFFFF)
        return KeeLoq.encrypt(plain and MASK32, learnedKey) and MASK32
    }
    fun keeloqLearnedKey(fix: Long, mkey: Long, learn: KeeloqLearn): Long =
        if (learn == KeeloqLearn.NORMAL) KeeLoq.normalLearning(fix, mkey) else mkey

    fun keeloqEncode(serial: Int, button: Int, counter: Int, learnedKey: Long, teShort: Int = 400, repeats: Int = 3): PPTx {
        val fix = ((button.toLong() and 0xF) shl 28) or (serial.toLong() and 0x0FFFFFFF)
        val hop = keeloqHop(serial, button, counter, learnedKey)
        val rev = (fix shl 32) or hop
        val data = PPMath.reverseKey(rev, 64)
        val teLong = teShort * 2
        val pulses = ArrayList<Int>()
        fun frame() {
            for (i in 0 until 11) { pulses.add(teShort); pulses.add(-teShort) }
            pulses.add(teShort); pulses.add(-teShort * 10)
            bitsMsb(data, 64, { pulses.add(teShort); pulses.add(-teLong) }, { pulses.add(teLong); pulses.add(-teShort) })
            pulses.add(teShort); pulses.add(-teShort * 10)
        }
        repeat(maxOf(1, repeats)) { frame() }
        return PPTx(pulses.toIntArray(), false, 0, mapOf("Protocol" to "KeeLoq", "Bit" to "64", "Key" to hex16(data),
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx((button and 0xF).toLong(), 1), "Cnt" to hx((counter and 0xFFFF).toLong(), 1), "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    // ====================================================================================================
    // Security+ 1.0
    // ====================================================================================================
    fun toBase3(value: Int, digits: Int): IntArray {
        val out = IntArray(digits)
        var v = value.toLong() and MASK32
        for (i in digits - 1 downTo 0) { out[i] = (v % 3).toInt(); v /= 3 }
        return out
    }
    private fun secV1Digit(d: Int, pulses: ArrayList<Int>, te: Int = 500) {
        when (d) { 0 -> { pulses.add(-te * 3); pulses.add(te) }; 1 -> { pulses.add(-te * 2); pulses.add(te * 2) }; else -> { pulses.add(-te); pulses.add(te * 3) } }
    }
    fun secplusV1Digits(rolling: IntArray, fixed: IntArray): Pair<IntArray, IntArray> {
        fun packet(off: Int): IntArray {
            val out = ArrayList<Int>(); var acc = 0
            for (i in 0 until 10) {
                val a = rolling[off + i]; out.add(a); acc += a
                val b = (fixed[off + i] + acc) % 3; out.add(b); acc += fixed[off + i]
            }
            return out.toIntArray()
        }
        return packet(0) to packet(10)
    }
    fun secplusV1Encode(rolling: IntArray, fixed: IntArray, te: Int = 500, repeats: Int = 1): PPTx {
        val (packet1, packet2) = secplusV1Digits(rolling, fixed)
        val pulses = ArrayList<Int>()
        fun half(startHigh: Int, digits: IntArray) { pulses.add(startHigh); for (d in digits) secV1Digit(d, pulses, te); pulses.add(-te * 120) }
        repeat(maxOf(1, repeats)) { half(te, packet1); half(te * 3, packet2) }
        return PPTx(pulses.toIntArray(), false, 0, mapOf("Protocol" to "Secplus_v1", "Bit" to "42", "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    // ====================================================================================================
    // Security+ 2.0
    // ====================================================================================================
    private fun reverse8e(v: Int): Int { var r = 0; for (i in 0 until 8) r = (r shl 1) or ((v ushr i) and 1); return r }
    fun reverse32(x: Long): Long = (((reverse8e((x and 0xff).toInt()).toLong() shl 24) or (reverse8e(((x ushr 8) and 0xff).toInt()).toLong() shl 16) or
        (reverse8e(((x ushr 16) and 0xff).toInt()).toLong() shl 8) or reverse8e(((x ushr 24) and 0xff).toInt()).toLong())) and MASK32

    private val V2_INVERT_E = mapOf(
        0x0 to booleanArrayOf(true, true, false), 0x1 to booleanArrayOf(false, true, false), 0x2 to booleanArrayOf(false, false, true),
        0x4 to booleanArrayOf(true, true, true), 0x5 to booleanArrayOf(true, false, true), 0x6 to booleanArrayOf(false, true, true),
        0x8 to booleanArrayOf(true, false, false), 0x9 to booleanArrayOf(false, false, false), 0xa to booleanArrayOf(true, false, true))
    private val V2_ORDER_E = mapOf(
        0x0 to intArrayOf(0, 2, 1), 0x1 to intArrayOf(2, 0, 1), 0x2 to intArrayOf(0, 1, 2), 0x4 to intArrayOf(1, 2, 0), 0x5 to intArrayOf(1, 0, 2),
        0x6 to intArrayOf(2, 1, 0), 0x8 to intArrayOf(1, 2, 0), 0x9 to intArrayOf(2, 1, 0), 0xa to intArrayOf(0, 1, 2))

    private fun secplusV2Half(fixed20: Int, roll: IntArray, isHalf2: Boolean): IntArray {
        val head = ((roll[0] and 3) shl 6) or ((roll[1] and 3) shl 4) or ((roll[2] and 3) shl 2) or (roll[3] and 3)
        // Only nine indicator nibbles are valid; an invalid frame falls back to a no-op mapping instead of throwing, so
        // a malformed capture leaves EMULATE disabled rather than crashing (a real Security+ 2.0 head is always valid).
        val inv = V2_INVERT_E[head and 0x0f] ?: booleanArrayOf(false, false, false)
        val ord = V2_ORDER_E[head shr 4] ?: intArrayOf(0, 1, 2)
        val fp0 = (fixed20 shr 10) and 0x3ff; val fp1 = fixed20 and 0x3ff
        val fp2 = ((roll[4] and 3) shl 8) or ((roll[5] and 3) shl 6) or ((roll[6] and 3) shl 4) or ((roll[7] and 3) shl 2) or (roll[8] and 3)
        val fin = intArrayOf(fp0, fp1, fp2)
        val invApplied = intArrayOf(fin[ord[0]], fin[ord[1]], fin[ord[2]])
        val raw = IntArray(3) { if (inv[it]) invApplied[it].inv() and 0x3ff else invApplied[it] }
        var x30 = 0
        for (i in 0 until 10) {
            x30 = x30 or (((raw[2] shr i) and 1) shl (3 * i))
            x30 = x30 or (((raw[1] shr i) and 1) shl (3 * i + 1))
            x30 = x30 or (((raw[0] shr i) and 1) shl (3 * i + 2))
        }
        val bits = IntArray(42)
        bits[1] = if (isHalf2) 1 else 0
        for (i in 0 until 8) bits[4 + i] = (head shr (7 - i)) and 1
        for (i in 0 until 30) bits[12 + i] = (x30 shr (29 - i)) and 1
        return bits
    }
    fun secplusV2Packets(fixed: Long, rolling: Int): Pair<IntArray, IntArray> {
        val rollingTemp = reverse32(((rolling.toLong() and 0x0FFFFFFF) shl 4) and MASK32)
        val d = toBase3(rollingTemp.toInt(), 18)
        val h1 = IntArray(9); val h2 = IntArray(9)
        h2[8] = d[0]; h1[8] = d[1]
        for (i in 0 until 4) { h2[4 + i] = d[2 + i]; h1[4 + i] = d[6 + i] }
        for (i in 0 until 4) { h2[i] = d[10 + i]; h1[i] = d[14 + i] }
        val fixTop = ((fixed ushr 20) and 0xFFFFF).toInt(); val fixLow = (fixed and 0xFFFFF).toInt()
        return secplusV2Half(fixTop, h1, false) to secplusV2Half(fixLow, h2, true)
    }
    private val V2_PREAMBLE_BITS: IntArray = run {
        val b = ArrayList<Int>(); for (by in intArrayOf(0xaa, 0xaa, 0x95, 0x60)) for (i in 7 downTo 0) b.add((by shr i) and 1); b.subList(0, 28).toIntArray()
    }
    fun secplusV2WireRow(packet: IntArray): IntArray {
        val row = ArrayList(V2_PREAMBLE_BITS.toList())
        for (i in 1 until 42) { val b = packet[i]; if (b != 0) { row.add(0); row.add(1) } else { row.add(1); row.add(0) } }
        return row.toIntArray()
    }
    fun secplusV2Encode(fixed: Long, rolling: Int, te: Int = 250): PPTx {
        val (half1, half2) = secplusV2Packets(fixed, rolling)
        val pulses = ArrayList<Int>()
        fun rowPulses(row: IntArray) { for (b in row) pulses.add(if (b != 0) te else -te); pulses.add(-te * 40) }
        rowPulses(secplusV2WireRow(half1)); rowPulses(secplusV2WireRow(half2))
        return PPTx(pulses.toIntArray(), false, 0, mapOf("Protocol" to "Security+ 2.0", "Bit" to "40", "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    // ====================================================================================================
    // Kia family - plain-field fobs (V0, V1, V2, V7)
    // ====================================================================================================
    private fun manchesterPairs(pulses: ArrayList<Int>, data: Long, bits: Int, te: Int) {
        for (i in bits downTo 2) { val bit = ((data ushr (i - 2)) and 1L).toInt(); pulses.add(if (bit != 0) te else -te); pulses.add(if (bit != 0) -te else te) }
    }
    private fun pwmPairs(pulses: ArrayList<Int>, data: Long, bits: Int, teShort: Int, teLong: Int) {
        for (i in bits - 1 downTo 0) { val d = if ((data ushr i) and 1L == 1L) teLong else teShort; pulses.add(d); pulses.add(-d) }
    }
    private fun shortPairs(pulses: ArrayList<Int>, te: Int, count: Int) { for (i in 0 until count) { pulses.add(te); pulses.add(-te) } }

    private fun kiaV0Raw(serial: Int, button: Int, counter: Int, crc: Int): Long {
        val high = (0x0F000000L or ((counter.toLong() and 0xFFFF) shl 8) or ((serial.toLong() ushr 20) and 0xFF)) and MASK32
        val low = (((serial.toLong() and 0x000FFFFF) shl 12) or ((button.toLong() and 0x0F) shl 8) or (crc.toLong() and 0xFF)) and MASK32
        return (high shl 32) or low
    }
    private fun kiaV0Crc(data: Long): Int = crc8poly(intArrayOf(48, 40, 32, 24, 16, 8).map { ((data ushr it) and 0xFF).toInt() }.toIntArray())
    fun kiaV0Encode(serial: Int, button: Int, counter: Int): PPTx {
        val data = kiaV0Raw(serial, button, counter, kiaV0Crc(kiaV0Raw(serial, button, counter, 0)))
        val te = 250; val teLong = 500; val pulses = ArrayList<Int>()
        pulses.add(750); pulses.add(-750)
        shortPairs(pulses, te, 0x13F); pwmPairs(pulses, data, 61, te, teLong)
        pulses.add(1500); pulses.add(-1500)
        shortPairs(pulses, te, 0x0F); pwmPairs(pulses, data, 61, te, teLong)
        pulses.add(1000)
        return PPTx(pulses.toIntArray(), true, 23_800, mapOf("Protocol" to "Kia V0", "Bit" to "61", "Key" to hex16(data),
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx((button and 0xF).toLong(), 1), "Cnt" to hx((counter and 0xFFFF).toLong(), 1), "Preset" to "FuriHalSubGhzPreset2FSKDev238Async"))
    }

    private fun kiaCrc4(bytes: IntArray, offset: Int): Int = (bytes.fold(0) { c, b -> c xor ((b and 0x0F) xor (b ushr 4)) } + offset) and 0x0F
    fun kiaV1Encode(serial: Int, button: Int, counter: Int, bursts: Int = 3): PPTx {
        val s = serial.toLong() and MASK32; val cnt = counter and 0xFFF; val cntHigh = (cnt shr 8) and 0xF
        val crc = kiaCrc4(intArrayOf(((s ushr 24) and 0xFF).toInt(), ((s ushr 16) and 0xFF).toInt(), ((s ushr 8) and 0xFF).toInt(), (s and 0xFF).toInt(), button and 0xFF, cnt and 0xFF, cntHigh), 1)
        val data = (s shl 24) or ((button.toLong() and 0xFF) shl 16) or ((cnt.toLong() and 0xFF) shl 8) or ((cntHigh.toLong()) shl 4) or crc.toLong()
        val teShort = 800; val teLong = 1600; val pulses = ArrayList<Int>()
        for (b in 0 until maxOf(1, bursts)) {
            if (b > 0) pulses.add(-25_000)
            for (i in 0 until 90) { pulses.add(-teLong); pulses.add(teLong) }
            pulses.add(-teShort)
            manchesterPairs(pulses, data, 57, teShort)
        }
        return PPTx(pulses.toIntArray(), false, 0, mapOf("Protocol" to "Kia V1", "Bit" to "57", "Key" to hx(data, 15),
            "Serial" to s.toString(), "Btn" to hx((button and 0xFF).toLong(), 1), "Cnt" to hx(cnt.toLong(), 1), "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    fun kiaV2Encode(serial: Int, button: Int, counter: Int, bursts: Int = 2): PPTx {
        val s = serial.toLong() and MASK32; val cnt = counter and 0xFFF
        val rawCnt = ((cnt shl 4) or (cnt shr 8)) and 0xFFF
        var data = (s shl 20) or ((button.toLong() and 0x0F) shl 16) or ((rawCnt.toLong()) shl 4)
        val dwc = data ushr 4
        val crc = (intArrayOf(0, 8, 16, 24, 32, 40).fold(0) { c, sh -> val bt = ((dwc ushr sh) and 0xFF).toInt(); c xor ((bt and 0x0F) xor (bt ushr 4)) } + 1) and 0x0F
        data = (data and 0x0FL.inv()) or crc.toLong()
        val teShort = 500; val teLong = 1000; val pulses = ArrayList<Int>()
        for (b in 0 until maxOf(1, bursts)) {
            for (i in 0 until 252) { pulses.add(-teLong); pulses.add(teLong) }
            pulses.add(-teShort)
            manchesterPairs(pulses, data, 55, teShort)
        }
        return PPTx(pulses.toIntArray(), false, 0, mapOf("Protocol" to "Kia V2", "Bit" to "53", "Key" to hx(data, 14),
            "Serial" to s.toString(), "Btn" to hx((button and 0x0F).toLong(), 1), "Cnt" to hx(cnt.toLong(), 1), "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    fun kiaV7Encode(serial: Int, button: Int, counter: Int, repeats: Int = 3): PPTx {
        val s = serial and 0x0FFFFFFF; val btn = button and 0x0F; val cnt = counter and 0xFFFF
        val bytes = intArrayOf(0x4C, (cnt shr 8) and 0xFF, cnt and 0xFF, (s ushr 20) and 0xFF, (s ushr 12) and 0xFF, (s ushr 4) and 0xFF, ((s and 0x0F) shl 4) or btn, 0)
        bytes[7] = PPMath.crc8(bytes.copyOfRange(0, 7), 0x7F, 0x4C)
        val data = PPMath.bytesToU64BE(bytes)
        val te = 250; val tail = 0x7D0; val pulses = ArrayList<Int>()
        fun frame(pairs: Int) {
            for (i in 0 until pairs) { pulses.add(te); pulses.add(-te) }
            pulses.add(te)
            for (bit in 63 downTo 0) { val v = ((data ushr bit) and 1L).toInt(); pulses.add(if (v != 0) te else -te); pulses.add(if (v != 0) -te else te) }
            pulses.add(te); pulses.add(-tail)
        }
        repeat(maxOf(1, repeats)) { frame(0x13F); frame(0x0F) }
        return PPTx(pulses.toIntArray(), true, 23_800, mapOf("Protocol" to "Kia V7", "Bit" to "64", "Key" to hex16(data),
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx(btn.toLong(), 1), "Cnt" to hx(cnt.toLong(), 1), "Preset" to "FuriHalSubGhzPreset2FSKDev238Async"))
    }

    // ---- Kia V3/V4 (KeeLoq + manufacturer key) ----
    fun kiaV3V4Encode(serial: Int, button: Int, counter: Int, v3: Boolean = false, repeats: Int = 3): PPTx {
        val plain = ((counter.toLong() and 0xFFFF) or ((serial.toLong() and 0x3FF) shl 16) or ((button.toLong() and 0x0F) shl 28)) and MASK32
        val encrypted = KeeLoq.encrypt(plain, PPKeys.kiaMf ?: 0L) and MASK32
        val serialBtn = ((serial.toLong() and 0x0FFFFFFF) or ((button.toLong() and 0x0F) shl 28)) and MASK32
        val rb = intArrayOf(
            PPMath.reverseBits8((encrypted and 0xFF).toInt()), PPMath.reverseBits8(((encrypted ushr 8) and 0xFF).toInt()),
            PPMath.reverseBits8(((encrypted ushr 16) and 0xFF).toInt()), PPMath.reverseBits8(((encrypted ushr 24) and 0xFF).toInt()),
            PPMath.reverseBits8((serialBtn and 0xFF).toInt()), PPMath.reverseBits8(((serialBtn ushr 8) and 0xFF).toInt()),
            PPMath.reverseBits8(((serialBtn ushr 16) and 0xFF).toInt()), PPMath.reverseBits8(((serialBtn ushr 24) and 0xFF).toInt()))
        val data = PPMath.bytesToU64BE(rb)
        val txKey = PPMath.reverseKey((serialBtn shl 32) or encrypted, 64)
        val teShort = 400; val teLong = 800; val sync = 1200; val end = 800; val pulses = ArrayList<Int>()
        fun emitBit(bit: Int) { val first = if (bit != 0) teShort else teLong; val second = if (bit != 0) teLong else teShort; pulses.add(if (v3) first else -first); pulses.add(if (v3) -second else second) }
        repeat(maxOf(1, repeats)) {
            for (i in 0 until 12) { pulses.add(if (v3) teShort else -teShort); pulses.add(if (v3) -teShort else teShort) }
            pulses.add(if (v3) teShort else -teShort); pulses.add(if (v3) -sync else sync)
            for (i in 63 downTo 0) emitBit(((txKey ushr i) and 1L).toInt())
            for (b in 3 downTo 0) emitBit(0)
            pulses.add(if (v3) end else -end); pulses.add(if (v3) -end else end)
        }
        return PPTx(pulses.toIntArray(), true, 23_800, mapOf("Protocol" to (if (v3) "Kia V3" else "Kia V4"), "Bit" to "68", "Key" to hex16(data),
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx((button and 0xF).toLong(), 1), "Cnt" to hx((counter and 0xFFFF).toLong(), 1), "Preset" to "FuriHalSubGhzPreset2FSKDev238Async"))
    }

    // ---- Kia V5 (keyed mixer) ----
    private fun kiaV5MixerEncode(serial: Int, counter: Int, button: Int): Long {
        val mf = PPKeys.kiaV5 ?: 0L
        val ks = IntArray(8) { ((mf ushr ((7 - it) * 8)) and 0xFF).toInt() }
        var stateA = ((serial ushr 8) and 0x0F) or ((button and 0x0F) shl 4)
        var stateB = (counter ushr 8) and 0xFF
        var stateC = serial and 0xFF
        var stateD = counter and 0xFF
        var ksIdx = 0
        for (roundI in 0 until 18) {
            var r = ks[ksIdx]; ksIdx = (ksIdx + 1) and 0x07
            var runningD = stateD
            for (step in 0 until 8) {
                var base = if ((stateA and 0x80) == 0) (if ((stateA and 0x04) == 0) 0x74 else 0x2E) else (if ((stateA and 0x04) == 0) 0x3A else 0x5C)
                if (stateC and 0x10 != 0) base = ((base ushr 4) and 0x0F) or ((base and 0x0F) shl 4)
                if (stateB and 0x02 != 0) base = (base and 0x3F) shl 2
                base = base and 0xFF
                var baseFinal = base
                if (runningD and 0x02 != 0) baseFinal = ((base and 0x7F) shl 1) and 0xFF
                val carryB = (stateB and 0x01) != 0; val carryC = (stateC and 0x01) != 0; val carryA = (stateA and 0x01) != 0
                var newD = runningD ushr 1; if (carryB) newD = newD or 0x80
                runningD = runningD xor stateC
                stateB = stateB ushr 1; if (carryC) stateB = stateB or 0x80
                stateC = stateC ushr 1; if (carryA) stateC = stateC or 0x80
                val feedback = (((runningD xor r) shl 7) xor baseFinal) and 0xFF
                stateA = stateA ushr 1; if (feedback and 0x80 != 0) stateA = stateA or 0x80
                r = r ushr 1
                runningD = newD
            }
            stateD = runningD
        }
        return ((stateA.toLong() shl 24) or (stateC.toLong() shl 16) or (stateB.toLong() shl 8) or stateD.toLong()) and MASK32
    }
    private fun kiaV5Crc(data: Long): Int {
        var crc = 0
        for (i in 63 downTo 0) { val bit = ((data ushr i) and 1L).toInt(); val shiftedOut = (crc ushr 1) and 1; crc = ((crc and 1) shl 1) or bit; if (shiftedOut != 0) crc = crc xor 3 }
        return crc and 3
    }
    fun kiaV5Encode(serial: Int, button: Int, counter: Int, repeats: Int = 2): PPTx {
        val mixer = kiaV5MixerEncode(serial and 0x0FFFFFFF, counter and 0xFFFF, button and 0x0F)
        val yekNew = ((button.toLong() and 0x0F) shl 60) or ((serial.toLong() and 0x0FFFFFFF) shl 32) or mixer
        var data = 0L
        for (i in 0 until 8) { val b = ((yekNew ushr (i * 8)) and 0xFF).toInt(); data = data or (PPMath.reverseBits8(b).toLong() shl ((7 - i) * 8)) }
        val crc = kiaV5Crc(data)
        val te = 400; val teLong = 800; val pulses = ArrayList<Int>()
        fun manBit(bit: Int) { pulses.add(if (bit != 0) -te else te); pulses.add(if (bit != 0) te else -te) }
        repeat(maxOf(1, repeats)) {
            for (p in 0 until 200) { pulses.add(te); pulses.add(-te) }
            pulses.add(-te); pulses.add(teLong); pulses.add(-te); pulses.add(te)
            for (b in 63 downTo 0) manBit(((data ushr b) and 1L).toInt())
            manBit(0); manBit((crc shr 1) and 1); manBit(crc and 1)
            pulses.add(-te); pulses.add(te)
        }
        return PPTx(pulses.toIntArray(), true, 23_800, mapOf("Protocol" to "Kia V5", "Bit" to "64", "Key" to hex16(data),
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx((button and 0xF).toLong(), 1), "Cnt" to hx((counter and 0xFFFF).toLong(), 1), "Preset" to "FuriHalSubGhzPreset2FSKDev238Async"))
    }

    // ---- Kia V6 (AES-128) ----
    private val sbox = intArrayOf(0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
        0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
        0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
        0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
        0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
        0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
        0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
        0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
        0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
        0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
        0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
        0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
        0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
        0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
        0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
        0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16)
    private val rcon = intArrayOf(0x01,0x02,0x04,0x08,0x10,0x20,0x40,0x80,0x1b,0x36)
    private fun gfMul2(x: Int): Int = (((x ushr 7) * 0x1b) xor (x shl 1)) and 0xFF
    private fun subBytes(s: IntArray) { for (i in 0 until 16) s[i] = sbox[s[i]] }
    private fun shiftRows(s: IntArray) {
        var t = s[1]; s[1] = s[5]; s[5] = s[9]; s[9] = s[13]; s[13] = t
        t = s[2]; s[2] = s[10]; s[10] = t
        t = s[6]; s[6] = s[14]; s[14] = t
        t = s[3]; s[3] = s[15]; s[15] = s[11]; s[11] = s[7]; s[7] = t
    }
    private fun mixColumns(s: IntArray) {
        for (i in 0 until 4) {
            val a = s[i*4]; val b = s[i*4+1]; val c = s[i*4+2]; val d = s[i*4+3]
            s[i*4] = gfMul2(a) xor gfMul2(b) xor b xor c xor d
            s[i*4+1] = a xor gfMul2(b) xor gfMul2(c) xor c xor d
            s[i*4+2] = a xor b xor gfMul2(c) xor gfMul2(d) xor d
            s[i*4+3] = gfMul2(a) xor a xor b xor c xor gfMul2(d)
        }
    }
    private fun addRoundKey(s: IntArray, k: IntArray, off: Int) { for (i in 0 until 16) s[i] = s[i] xor k[off + i] }
    private fun keyExpansion(key: IntArray): IntArray {
        val rk = IntArray(176)
        for (i in 0 until 16) rk[i] = key[i]
        for (i in 4 until 44) {
            val p = (i - 1) * 4
            var b0 = rk[p]; var b1 = rk[p+1]; var b2 = rk[p+2]; var b3 = rk[p+3]
            if (i % 4 == 0) { val n0 = sbox[b1] xor rcon[i/4-1]; val n1 = sbox[b2]; val n2 = sbox[b3]; val n3 = sbox[b0]; b0 = n0; b1 = n1; b2 = n2; b3 = n3 }
            val q = (i - 4) * 4
            b0 = b0 xor rk[q]; b1 = b1 xor rk[q+1]; b2 = b2 xor rk[q+2]; b3 = b3 xor rk[q+3]
            rk[i*4] = b0; rk[i*4+1] = b1; rk[i*4+2] = b2; rk[i*4+3] = b3
        }
        return rk
    }
    private fun aes128Encrypt(ek: IntArray, data: IntArray): IntArray {
        val s = data.copyOf()
        addRoundKey(s, ek, 0)
        for (round in 1 until 10) { subBytes(s); shiftRows(s); mixColumns(s); addRoundKey(s, ek, round * 16) }
        subBytes(s); shiftRows(s); addRoundKey(s, ek, 160)
        return s
    }
    private const val XOR_MASK_LOW = 0x84AF25FBL
    private const val XOR_MASK_HIGH = 0x638766ABL
    private fun kiaV6AesKey(): IntArray {
        fun half(ks: Long): IntArray { val lo = (ks and MASK32) xor XOR_MASK_LOW; val hi = XOR_MASK_HIGH xor ((ks ushr 32) and MASK32); return PPMath.u64ToBytesBE((hi shl 32) or lo) }
        return half(PPKeys.kiaV6A ?: 0L) + half(PPKeys.kiaV6B ?: 0L)
    }
    data class KiaV6Parts(val p1Low: Long, val p1High: Long, val p2Low: Long, val p2High: Long, val p3: Int)
    private fun kiaV6EncryptPayload(fxField: Int, serial: Int, btn: Int, cnt: Int): KiaV6Parts {
        val plain = IntArray(16)
        plain[0] = fxField and 0xFF
        plain[4] = (serial ushr 16) and 0xFF; plain[5] = (serial ushr 8) and 0xFF; plain[6] = serial and 0xFF
        plain[7] = btn and 0x0F
        plain[8] = (cnt ushr 24) and 0xFF; plain[9] = (cnt ushr 16) and 0xFF; plain[10] = (cnt ushr 8) and 0xFF; plain[11] = cnt and 0xFF
        plain[12] = sbox[cnt and 0xFF]
        plain[15] = PPMath.crc8(plain.copyOfRange(0, 15), 0x07, 0xFF)
        val enc = aes128Encrypt(keyExpansion(kiaV6AesKey()), plain)
        val fxHi = 0x20 or (fxField ushr 4); val fxLo = fxField and 0x0F
        return KiaV6Parts(
            p1High = ((fxHi.toLong() shl 24) or (fxLo.toLong() shl 16) or (enc[0].toLong() shl 8) or enc[1].toLong()) and MASK32,
            p1Low = ((enc[2].toLong() shl 24) or (enc[3].toLong() shl 16) or (enc[4].toLong() shl 8) or enc[5].toLong()) and MASK32,
            p2High = ((enc[6].toLong() shl 24) or (enc[7].toLong() shl 16) or (enc[8].toLong() shl 8) or enc[9].toLong()) and MASK32,
            p2Low = ((enc[10].toLong() shl 24) or (enc[11].toLong() shl 16) or (enc[12].toLong() shl 8) or enc[13].toLong()) and MASK32,
            p3 = ((enc[14] shl 8) or enc[15]) and 0xFFFF)
    }
    fun kiaV6Encode(serial: Int, button: Int, counter: Int, fxField: Int = 0): PPTx {
        val parts = kiaV6EncryptPayload(fxField, serial, button and 0x0F, counter)
        val te = 200; val teLong = 400; val pulses = ArrayList<Int>()
        fun manBit(bit: Int) { pulses.add(if (bit != 0) -te else te); pulses.add(if (bit != 0) te else -te) }
        fun message(preamblePairs: Int) {
            for (i in 0 until preamblePairs) { pulses.add(te); pulses.add(-te) }
            pulses.add(-te); pulses.add(teLong); pulses.add(-te)
            for (b in 60 downTo 0) { val word = if (b >= 32) parts.p1High else parts.p1Low; val sh = if (b >= 32) b - 32 else b; manBit(((word.inv() ushr sh) and 1L).toInt()) }
            for (b in 63 downTo 0) { val word = if (b >= 32) parts.p2High else parts.p2Low; val sh = if (b >= 32) b - 32 else b; manBit(((word.inv() ushr sh) and 1L).toInt()) }
            for (b in 15 downTo 0) manBit(((parts.p3.toLong().inv() ushr b) and 1L).toInt())
        }
        message(640); pulses.add(-teLong); message(38); pulses.add(-teLong)
        val key = hex16((parts.p1High shl 32) or parts.p1Low)
        return PPTx(pulses.toIntArray(), true, 23_800, mapOf("Protocol" to "Kia V6", "Bit" to "144", "Key" to key,
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx((button and 0xF).toLong(), 1), "Cnt" to hx(counter.toLong() and MASK32, 1), "Preset" to "FuriHalSubGhzPreset2FSKDev238Async"))
    }

    // ====================================================================================================
    // Subaru
    // ====================================================================================================
    private fun subaruEncodeCount(KB: IntArray, count: Int) {
        val lo = count and 0xFF; val hi = (count shr 8) and 0xFF
        KB[4] = KB[4] and (0xC0.inv() and 0xFF); KB[5] = KB[5] and (0xC3.inv() and 0xFF); KB[6] = KB[6] and (0x03.inv() and 0xFF)
        if ((lo and 0x01) == 0) KB[4] = KB[4] or 0x40
        if ((lo and 0x02) == 0) KB[4] = KB[4] or 0x80
        if ((lo and 0x04) == 0) KB[5] = KB[5] or 0x01
        if ((lo and 0x08) == 0) KB[5] = KB[5] or 0x02
        if ((lo and 0x10) == 0) KB[6] = KB[6] or 0x01
        if ((lo and 0x20) == 0) KB[6] = KB[6] or 0x02
        if ((lo and 0x40) == 0) KB[5] = KB[5] or 0x40
        if ((lo and 0x80) == 0) KB[5] = KB[5] or 0x80
        var SER0 = KB[3]; var SER1 = KB[1]; var SER2 = KB[2]
        val totalRot = (4 + lo) and 0xFF
        for (i in 0 until totalRot) {
            val tBit = (SER0 shr 7) and 1
            SER0 = ((SER0 shl 1) and 0xFE) or ((SER1 shr 7) and 1)
            SER1 = ((SER1 shl 1) and 0xFE) or ((SER2 shr 7) and 1)
            SER2 = ((SER2 shl 1) and 0xFE) or tBit
        }
        val rel = (SER0 xor KB[0]) and 0xFF
        KB[4] = (KB[4] and 0xC0) or ((rel shr 2) and 0x3F)
        KB[5] = (KB[5] and 0xCF) or ((rel shl 4) and 0x30)
        var T1 = 0xFF; var T2 = 0xFF
        if (hi and 0x04 != 0) T1 = T1 and (0x10.inv() and 0xFF)
        if (hi and 0x08 != 0) T1 = T1 and (0x20.inv() and 0xFF)
        if (hi and 0x02 != 0) T2 = T2 and (0x80.inv() and 0xFF)
        if (hi and 0x01 != 0) T2 = T2 and (0x40.inv() and 0xFF)
        if (hi and 0x40 != 0) T1 = T1 and (0x01.inv() and 0xFF)
        if (hi and 0x80 != 0) T1 = T1 and (0x02.inv() and 0xFF)
        if (hi and 0x20 != 0) T2 = T2 and (0x08.inv() and 0xFF)
        if (hi and 0x10 != 0) T2 = T2 and (0x04.inv() and 0xFF)
        val newSh1 = T1 xor SER1; val newSh2 = T2 xor SER2
        KB[5] = KB[5] and (0x0C.inv() and 0xFF); KB[6] = KB[6] and (0xC0.inv() and 0xFF)
        KB[7] = (KB[7] and 0xF0) or ((newSh1 shr 4) and 0x0F)
        if (newSh1 and 0x04 != 0) KB[5] = KB[5] or 0x04
        if (newSh1 and 0x08 != 0) KB[5] = KB[5] or 0x08
        if (newSh1 and 0x02 != 0) KB[6] = KB[6] or 0x80
        if (newSh1 and 0x01 != 0) KB[6] = KB[6] or 0x40
        KB[6] = (KB[6] and 0xC3) or ((newSh2 shr 2) and 0x3C)
        KB[7] = (KB[7] and 0x0F) or ((newSh2 shl 4) and 0xF0)
    }
    fun subaruEncode(serial: Int, button: Int, counter: Int, repeats: Int = 2): PPTx {
        val b = IntArray(8)
        b[0] = button and 0x0F; b[1] = (serial shr 16) and 0xFF; b[2] = (serial shr 8) and 0xFF; b[3] = serial and 0xFF
        subaruEncodeCount(b, counter and 0xFFFF)
        val key = PPMath.bytesToU64BE(b)
        val te = 800; val teLong = 1600; val gap = 2800; val sync = 2800; val pulses = ArrayList<Int>()
        repeat(maxOf(1, repeats)) {
            for (i in 0 until 75) { pulses.add(-teLong); pulses.add(teLong) }
            pulses.add(-gap); pulses.add(sync)
            for (i in 63 downTo 0) { val bit = ((key ushr i) and 1L).toInt(); if (bit != 0) { pulses.add(-teLong); pulses.add(te) } else { pulses.add(-te); pulses.add(teLong) } }
            pulses.add(-gap); pulses.add(sync)
        }
        return PPTx(pulses.toIntArray(), false, 0, mapOf("Protocol" to "Subaru", "Bit" to "64", "Key" to hex16(key),
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx((button and 0xF).toLong(), 1), "Cnt" to hx((counter and 0xFFFF).toLong(), 1), "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    // ====================================================================================================
    // Mazda V0
    // ====================================================================================================
    private fun mazdaV0Checksum(serial: Int, button: Int, counter: Int): Int {
        val c = counter and 0xFFFFF
        return (((serial ushr 24) and 0xFF) + ((serial ushr 16) and 0xFF) + ((serial ushr 8) and 0xFF) + (serial and 0xFF) +
            ((c shr 8) and 0xFF) + (c and 0xFF) + ((((c shr 16) and 0x0F) or ((button and 0x0F) shl 4)) and 0xFF)) and 0xFF
    }
    private fun mazdaV0EncodeKey(serial: Int, button: Int, counter: Int): Long {
        val c = counter and 0xFFFFF; val data = IntArray(8)
        data[0] = (serial ushr 24) and 0xFF; data[1] = (serial ushr 16) and 0xFF; data[2] = (serial ushr 8) and 0xFF; data[3] = serial and 0xFF
        data[4] = ((button and 0x0F) shl 4) or ((c shr 16) and 0x0F); data[5] = (c shr 8) and 0xFF; data[6] = c and 0xFF
        data[7] = mazdaV0Checksum(serial, button, c)
        val stored5 = (data[6] and 0x55) or (data[5] and 0xAA); val stored6 = (data[6] and 0xAA) or (data[5] and 0x55)
        val xorMask = stored5 xor stored6; val replaceSecond = PPMath.parity(data[7].toLong(), 8) == 0
        val forwardMask = if (replaceSecond) stored5 else stored6
        data[5] = if (replaceSecond) stored5 else xorMask; data[6] = if (replaceSecond) xorMask else stored6
        for (i in 0 until 5) data[i] = data[i] xor forwardMask
        return PPMath.bytesToU64BE(data)
    }
    fun mazdaV0Encode(serial: Int, button: Int, counter: Int, repeats: Int = 2): PPTx {
        val key = mazdaV0EncodeKey(serial, button, counter)
        val te = 250; val gap = 0xCB20; val syncByte = 0xD7; val tail = 0x5A; val pulses = ArrayList<Int>()
        fun manByte(value: Int) { for (bit in 7 downTo 0) { val v = (value shr bit) and 1; pulses.add(if (v != 0) te else -te); pulses.add(if (v != 0) -te else te) } }
        repeat(maxOf(1, repeats)) {
            for (i in 0 until 12) manByte(0xFF)
            pulses.add(-gap)
            manByte(0xFF); manByte(0xFF); manByte(syncByte)
            for (bi in 0 until 8) manByte((((key ushr (56 - bi * 8)) and 0xFF).toInt()).inv() and 0xFF)
            manByte(tail)
            pulses.add(-gap)
        }
        return PPTx(pulses.toIntArray(), true, 23_800, mapOf("Protocol" to "Mazda V0", "Bit" to "64", "Key" to hex16(key),
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx((button and 0xF).toLong(), 1), "Cnt" to hx((counter and 0xFFFFF).toLong(), 1), "Preset" to "FuriHalSubGhzPreset2FSKDev238Async"))
    }

    // ====================================================================================================
    // Differential run-length (Ford V0, Fiat V0)
    // ====================================================================================================
    private fun diffBits(pulses: ArrayList<Int>, value: Long, hiBit: Int, nbits: Int, teShort: Int, teLong: Int, startPrev: Boolean? = null): Boolean {
        var prev: Boolean; var startI = 0
        if (startPrev == null) {
            val first = ((value ushr hiBit) and 1L) == 1L
            if (first) pulses.add(teLong) else { pulses.add(teShort); pulses.add(-teLong) }
            prev = first; startI = 1
        } else prev = startPrev
        for (i in startI until nbits) {
            val curr = ((value ushr (hiBit - i)) and 1L) == 1L
            if (!prev && !curr) { pulses.add(teShort); pulses.add(-teShort) }
            else if (!prev && curr) pulses.add(teLong)
            else if (prev && !curr) pulses.add(-teLong)
            else { pulses.add(-teShort); pulses.add(teShort) }
            prev = curr
        }
        return prev
    }

    private val FORD_V0_CRC_MATRIX = intArrayOf(
        0xDA,0xB5,0x55,0x6A,0xAA,0xAA,0xAA,0xD5,0xB6,0x6C,0xCC,0xD9,0x99,0x99,0x99,0xB3,
        0x71,0xE3,0xC3,0xC7,0x87,0x87,0x87,0x8F,0x0F,0xE0,0x3F,0xC0,0x7F,0x80,0x7F,0x80,
        0x00,0x1F,0xFF,0xC0,0x00,0x7F,0xFF,0x80,0x00,0x00,0x00,0x3F,0xFF,0xFF,0xFF,0x80,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x7F,0x23,0x12,0x94,0x84,0x35,0xF4,0x55,0x84)
    private fun fordV0MatrixCrc(buf: IntArray): Int {
        var crc = 0
        for (row in 0 until 8) {
            var xorSum = 0
            for (col in 0 until 8) xorSum = xorSum xor (FORD_V0_CRC_MATRIX[row * 8 + col] and buf[col + 1])
            if (PPMath.parity(xorSum.toLong(), 8) != 0) crc = crc or (1 shl row)
        }
        return crc
    }
    private fun fordV0Checksum(serial: Int, count: Int, button: Int): Int =
        (((count ushr 24) and 0xFF) + ((count ushr 16) and 0xFF) + ((count ushr 8) and 0xFF) + (count and 0xFF) +
            ((serial ushr 24) and 0xFF) + ((serial ushr 16) and 0xFF) + ((serial ushr 8) and 0xFF) + (serial and 0xFF) + ((button and 0xFF) shl 3)) and 0xFF
    private fun fordV0EncodeKey(header: Int, serial: Int, button: Int, count: Int, checksum: Int): Long {
        val buf = IntArray(8)
        buf[0] = header and 0xFF
        buf[1] = (serial ushr 24) and 0xFF; buf[2] = (serial ushr 16) and 0xFF; buf[3] = (serial ushr 8) and 0xFF; buf[4] = serial and 0xFF
        buf[5] = ((button and 0x0F) shl 3) or ((count ushr 16) and 0x0F)
        val countMid = (count ushr 8) and 0xFF; val countLow = count and 0xFF
        val postXor6 = (countMid and 0xAA) or (countLow and 0x55); val postXor7 = (countLow and 0xAA) or (countMid and 0x55)
        val parityBit = if (checksum != 0) PPMath.parity(checksum.toLong(), 8) == 1 else false
        if (parityBit) {
            val xb = postXor7
            buf[1] = buf[1] xor xb; buf[2] = buf[2] xor xb; buf[3] = buf[3] xor xb; buf[4] = buf[4] xor xb; buf[5] = buf[5] xor xb; buf[6] = postXor6 xor xb; buf[7] = postXor7
        } else {
            val xb = postXor6
            buf[1] = buf[1] xor xb; buf[2] = buf[2] xor xb; buf[3] = buf[3] xor xb; buf[4] = buf[4] xor xb; buf[5] = buf[5] xor xb; buf[6] = postXor6; buf[7] = postXor7 xor xb
        }
        return PPMath.bytesToU64BE(buf)
    }
    fun fordV0Encode(serial: Int, button: Int, counter: Int): PPTx {
        val count = counter
        val checksum = fordV0Checksum(serial, count, button)
        val key1 = fordV0EncodeKey(0, serial, button, count, checksum)
        val crcBuf = IntArray(9); val k1b = PPMath.u64ToBytesBE(key1); for (i in 0 until 8) crcBuf[i] = k1b[i]; crcBuf[8] = checksum
        val crcTx = fordV0MatrixCrc(crcBuf) xor 0x80
        val key2 = ((checksum shl 8) or crcTx) and 0xFFFF
        val txKey1 = key1.inv(); val txKey2 = key2.inv() and 0xFFFF
        val te = 250; val teLong = 500; val gap = 3500; val pulses = ArrayList<Int>()
        val bursts = 6
        for (burst in 0 until bursts) {
            pulses.add(te); pulses.add(-teLong)
            for (i in 0 until 4) { pulses.add(teLong); pulses.add(-teLong) }
            pulses.add(te); pulses.add(-gap)
            val prev = diffBits(pulses, txKey1, 63, 64, te, teLong)
            diffBits(pulses, txKey2.toLong(), 15, 16, te, teLong, prev)
            if (burst < bursts - 1) pulses.add(-teLong * 100)
        }
        return PPTx(pulses.toIntArray(), false, 0, mapOf("Protocol" to "Ford V0", "Bit" to "64", "Key" to hex16(key1),
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx((button and 0xF).toLong(), 1), "Cnt" to hx((count and 0xFFFFF).toLong(), 1), "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    fun fiatV0Encode(fix: Int, endbyte: Int, hop: Int): PPTx {
        val data = ((hop.toLong() and MASK32) shl 32) or (fix.toLong() and MASK32)
        val endSend = (endbyte and 0x7F) shr 1
        val te = 200; val teLong = 400; val gap = 800; val inter = 25000; val pulses = ArrayList<Int>()
        val bursts = 3
        for (burst in 0 until bursts) {
            if (burst > 0) pulses.add(-inter)
            for (i in 0 until 150) { pulses.add(te); pulses.add(-te) }
            pulses[pulses.size - 1] = -gap
            val prev = diffBits(pulses, data, 63, 64, te, teLong)
            val prev2 = diffBits(pulses, endSend.toLong(), 5, 6, te, teLong, prev)
            if (prev2) pulses.add(-te)
            pulses.add(-te * 8)
        }
        return PPTx(pulses.toIntArray(), false, 0, mapOf("Protocol" to "Fiat V0", "Bit" to "71", "Key" to hex16(data),
            "Serial" to (fix.toLong() and MASK32).toString(), "Btn" to hx((endbyte and 0x3F).toLong(), 1), "Cnt" to hx(hop.toLong() and MASK32, 1), "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    // ====================================================================================================
    // Honda Static / V1 / V2 (+ Land Rover as Honda V2)
    // ====================================================================================================
    private fun hondaStaticSetBits(packet: IntArray, start: Int, len: Int, value: Int) {
        for (i in 0 until len) { val v = (value / (1 shl (len - 1 - i))) and 1; if (v != 0) { val p = start + i; packet[p shr 3] = packet[p shr 3] or (1 shl (7 - (p and 7))) } }
    }
    fun hondaStaticEncode(serial: Int, button: Int, counter: Int, repeats: Int = 2): PPTx {
        val packet = IntArray(8)
        hondaStaticSetBits(packet, 0, 4, button and 0x0F)
        hondaStaticSetBits(packet, 4, 28, serial)
        hondaStaticSetBits(packet, 32, 24, counter and 0xFFFFFF)
        var chk = 0; for (i in 0 until 7) chk = chk xor packet[i]
        hondaStaticSetBits(packet, 56, 8, chk)
        val sync = 700; val el = 63; val pulses = ArrayList<Int>()
        repeat(maxOf(1, repeats)) {
            pulses.add(sync)
            for (i in 0 until 160) pulses.add(if (i and 1 != 0) el else -el)
            for (bit in 0 until 64) { val v = (packet[bit shr 3] shr (bit.inv() and 7)) and 1; pulses.add(if (v != 0) -el else el); pulses.add(if (v != 0) el else -el) }
            val lastBit = packet[7] and 1; pulses.add(if (lastBit != 0) -sync else sync)
        }
        return PPTx(pulses.toIntArray(), true, 23_800, mapOf("Protocol" to "Honda Static", "Bit" to "64", "Key" to hex16(PPMath.bytesToU64BE(packet)),
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx((button and 0xF).toLong(), 1), "Cnt" to hx((counter and 0xFFFFFF).toLong(), 1), "Preset" to "FuriHalSubGhzPreset2FSKDev238Async"))
    }

    private const val HV1_TE = 1000; private const val HV1_GAP = 5000
    private val HONDA_V1_BUTTON_CODES = mapOf(0 to 0x00080808, 8 to 0x00088888, 9 to 0x00099190, 10 to 0x000FA7A0)
    private fun hondaV1ButtonValid(b: Int): Boolean = b <= 10 && ((0x701 ushr b) and 1) != 0
    private fun hondaV1ButtonCode(b: Int): Int = if (hondaV1ButtonValid(b)) HONDA_V1_BUTTON_CODES[b]!! else 0x00088888
    private fun hondaV1BuildKey(serial: Int, button: Int, counter: Int): Long {
        val table = hondaV1ButtonCode(button)
        val low = (((table and 0xFFFF).toLong() shl 16) or (counter.toLong() and 0xFFFF)) and MASK32
        val high = (((serial.toLong() and 0x0FFFFFFF) shl 4) or (table.toLong() ushr 16)) and MASK32
        return (high shl 32) or low
    }
    private fun hondaV1CrcFold(v: Int): Int {
        val lo = v and 0x0F; val hi = v ushr 4
        val s = if ((hi and 1) != 0) lo else -lo
        var out = (s - hi) and 7
        out = out or (((v ushr 3) and 1) shl 3)
        if (((v ushr 1) and 1) != 0 && (((v ushr 4) xor (v ushr 5)) and 1) != 0) out = out xor 0x04
        return out and 0x0F
    }
    private fun hondaV1WireOrder(data: Long): IntArray {
        val c = (hondaV1CrcFold((data and 0xFFFF).toInt()) xor hondaV1CrcFold(((data ushr 40) and 0xFF).toInt()) xor 1) and 0x0F
        var mask = 0x09; if ((c and 1) == 0) mask = if ((c and 2) != 0) 0x0B else 0x0F
        val o = (c xor mask) and 0x0F
        return if ((c and 0x08) != 0) intArrayOf(o, c) else intArrayOf(c, o)
    }
    private fun hondaV1AppendFrame(up: LD, frame: IntArray) {
        val gen = LD()
        for (bi in 0 until 80) {
            val bit: Int = if (bi >= 12) { val di = (bi - 12) shr 3; val shift = (11 - bi) and 7; (frame[di] shr shift) and 1 } else (bi.inv() and 1)
            gen.merge(bit != 0, HV1_TE); gen.merge(bit == 0, HV1_TE)
        }
        for (ld in gen.list.subList(2, gen.list.size)) up.list.add(ld)
        val tailLevel = !up.list.last().first
        up.emit(tailLevel, HV1_TE)
        if (!tailLevel) up.emit(true, HV1_TE)
        up.emit(false, HV1_GAP)
    }
    fun hondaV1Encode(serial: Int, button: Int, counter: Int): PPTx {
        val data = hondaV1BuildKey(serial, button, counter)
        val frame = IntArray(9); val fb = PPMath.u64ToBytesBE(data); for (i in 0 until 8) frame[i] = fb[i]
        val order = hondaV1WireOrder(data); val first = order[0]; val second = order[1]
        val up = LD()
        up.shortPairs(HV1_TE, 90)
        up.list[179] = false to HV1_GAP
        for (crc in intArrayOf(first, second)) { frame[8] = (crc shl 4) and 0xFF; for (r in 0 until 2) hondaV1AppendFrame(up, frame) }
        return PPTx(up.toPulses(), false, 0, mapOf("Protocol" to "Honda V1", "Bit" to "68", "Key" to hex16(data),
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx((button and 0xF).toLong(), 1), "Cnt" to hx((counter and 0xFFFF).toLong(), 1), "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    private const val HV2_SIG_UNLOCK = 0xA285E3; private const val HV2_SIG_LOCK = 0xC20363; private const val HV2_BTN_LOCK = 0x02; private const val HV2_BTN_UNLOCK = 0x04
    private fun hondaV2Check(c: Int): Int {
        val c0 = ((c ushr 1) xor (c ushr 2) xor (c ushr 3) xor (c ushr 4) xor (c ushr 6)) and 1
        val c1 = ((c ushr 0) xor (c ushr 2) xor (c ushr 3) xor (c ushr 4) xor (c ushr 5) xor (c ushr 6) xor 1) and 1
        val c2 = ((c ushr 1) xor (c ushr 3) xor (c ushr 4) xor (c ushr 5) xor (c ushr 6)) and 1
        return c0 or (c1 shl 1) or (c2 shl 2)
    }
    private fun hondaV2Tail(c: Int): Int = if ((((c ushr 0) xor (c ushr 2) xor (c ushr 4) xor (c ushr 5)) and 1) != 0) 0xFFFF else 0x7FFF
    private fun hondaV2BuildKey(signature: Int, serial: Int, count: Int): Long {
        val kb = IntArray(8)
        kb[0] = (signature shr 16) and 0xFF; kb[1] = (signature shr 8) and 0xFF; kb[2] = signature and 0xFF
        kb[3] = (serial shr 16) and 0xFF; kb[4] = (serial shr 8) and 0xFF; kb[5] = serial and 0xFF
        kb[6] = (count shr 1) and 0xFF
        kb[7] = (if ((count and 1) != 0) 0x80 else 0x00) or hondaV2Check(count)
        return PPMath.bytesToU64BE(kb)
    }
    private class BoolRef(var b: Boolean)
    private fun hondaV2AddBit(up: LD, prev: BoolRef, bit: Boolean) {
        val te = 250; val tl = 500
        if (!prev.b && !bit) { up.emit(true, te); up.emit(false, te) }
        else if (!prev.b && bit) up.emit(true, tl)
        else if (prev.b && !bit) up.emit(false, tl)
        else { up.emit(false, te); up.emit(true, te) }
        prev.b = bit
    }
    fun hondaV2Encode(serial: Int, button: Int, counter: Int): PPTx {
        val sig = if ((button and 0xFF) == HV2_BTN_LOCK) HV2_SIG_LOCK else if ((button and 0xFF) == HV2_BTN_UNLOCK) HV2_SIG_UNLOCK else HV2_SIG_LOCK
        val serial24 = serial and 0xFFFFFF; val count = counter and 0x1FF
        val key = hondaV2BuildKey(sig, serial24, count)
        val kb = PPMath.u64ToBytesBE(key)
        val up = LD()
        for (i in 0 until 319) { up.emit(true, 250); up.emit(false, 250) }
        up.emit(true, 750); up.emit(false, 750); up.emit(true, 250)
        val prev = BoolRef(true)
        hondaV2AddBit(up, prev, false)
        for (bi in 2 until 64) hondaV2AddBit(up, prev, ((kb[bi shr 3] shr (7 - (bi and 7))) and 1) != 0)
        val tail = hondaV2Tail(count)
        for (bi in 0 until 16) hondaV2AddBit(up, prev, ((tail shr (15 - bi)) and 1) != 0)
        hondaV2AddBit(up, prev, true)
        up.emit(false, 50_000)
        return PPTx(up.toPulses(), true, 23_800, mapOf("Protocol" to "Honda V2", "Bit" to "81", "Key" to hex16(key),
            "Serial" to serial24.toString(), "Btn" to hx((button and 0xFF).toLong(), 1), "Cnt" to hx(count.toLong(), 1), "Preset" to "FuriHalSubGhzPreset2FSKDev238Async"))
    }

    // ====================================================================================================
    // Renault V0 (reuses PPRenaultV0.buildKey)
    // ====================================================================================================
    private const val RV0_TE_SHORT = 0x7D; private const val RV0_TE_LONG = 0xFA; private const val RV0_SYNC_HIGH = 1000; private const val RV0_PREAMBLE_PAIRS = 16
    private const val RV0_BURST_COUNT = 3; private const val RV0_INTER_BURST = 0x61A8; private const val RV0_FINAL_LOW = 250; private const val RV0_MIN_BITS = 0x52
    private class IntRef(var s: Int)
    private fun renaultV0EmitDecodedBit(up: LD, state: IntRef, bit: Boolean) {
        if (state.s == 1) {
            if (bit) { up.merge(false, RV0_TE_SHORT); up.merge(true, RV0_TE_SHORT); return }
            state.s = 2; up.merge(false, RV0_TE_LONG); return
        }
        if (bit) { state.s = 1; up.merge(true, RV0_TE_LONG); return }
        up.merge(true, RV0_TE_SHORT); up.merge(false, RV0_TE_SHORT)
    }
    private fun renaultV0GetBit(data: Long, key2: Long, i: Int): Boolean =
        if (i <= 0x3F) ((data ushr (63 - i)) and 1L) != 0L else ((key2 ushr (0x51 - i)) and 1L) != 0L
    fun renaultV0Encode(serial: Int, button: Int, counter: Int): PPTx {
        val built = PPRenaultV0.buildKey(serial.toLong() and 0xFFFFFF, button and 0xFF, counter and 0xFF)
        val data = built.first; val key2 = built.second
        val up = LD()
        for (burst in 0 until RV0_BURST_COUNT) {
            up.merge(true, RV0_SYNC_HIGH)
            val state = IntRef(1)
            for (p in 0 until RV0_PREAMBLE_PAIRS) renaultV0EmitDecodedBit(up, state, true)
            for (bi in 0 until RV0_MIN_BITS) renaultV0EmitDecodedBit(up, state, renaultV0GetBit(data, key2, bi))
            if (state.s == 2) up.merge(true, RV0_TE_SHORT)
            up.merge(false, if (burst + 1 < RV0_BURST_COUNT) RV0_INTER_BURST else RV0_FINAL_LOW)
        }
        return PPTx(up.toPulses(), false, 0, mapOf("Protocol" to "Renault V0", "Bit" to "82", "Key" to hex16(data),
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx((button and 0xFF).toLong(), 1), "Cnt" to hx((counter and 0xFF).toLong(), 1), "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    // ====================================================================================================
    // Fiat V1 (BCM Hitag2; reuses PPFiatV1.generateAuthenticator)
    // ====================================================================================================
    private val HITAG2_KNOWN_KEYS = arrayOf(
        intArrayOf(0xB7,0x92,0x80,0xAE,0xCC,0x37), intArrayOf(0xD4,0x24,0x28,0xF7,0xD9,0x66), intArrayOf(0x4D,0x34,0x3F,0xD4,0xE7,0xB6),
        intArrayOf(0x6D,0x6B,0xF2,0x1D,0x3A,0x1A), intArrayOf(0xA3,0xF3,0xAC,0xF7,0xB9,0x10), intArrayOf(0x4D,0x49,0x4B,0x52,0x4F,0x4E),
        intArrayOf(0xCD,0x49,0x4B,0x52,0x4F,0x4E), intArrayOf(0x33,0xFA,0x2F,0xCD,0xC3,0x3B), intArrayOf(0xF6,0x1A,0xEF,0x9C,0xD0,0x1B))
    private val FIAT_V1_BUTTONS = intArrayOf(0x1, 0x2, 0x4, 0x8)
    private fun fiatV1ResolveKey(uid: Long, button: Int, control: Int, hop: Long): IntArray? {
        for (k in HITAG2_KNOWN_KEYS) {
            if (PPFiatV1.generateAuthenticator(uid, button, control, k, 0) == hop) return k
            for (b in FIAT_V1_BUTTONS) if (PPFiatV1.generateAuthenticator(uid, b, control, k, 0) == hop) return k
        }
        return null
    }
    private fun fiatV1BuildRaw(uid: Long, button: Int, control: Int, auth: Long, tail: Int): IntArray {
        val raw = IntArray(13)
        raw[1] = 0x01
        raw[2] = ((uid ushr 24) and 0xFF).toInt(); raw[3] = ((uid ushr 16) and 0xFF).toInt(); raw[4] = ((uid ushr 8) and 0xFF).toInt(); raw[5] = (uid and 0xFF).toInt()
        raw[6] = ((button and 0x0F) shl 4) or ((control ushr 6) and 0x0F)
        raw[7] = ((control and 0x3F) shl 2) or (((auth ushr 30) and 0x03).toInt())
        raw[8] = ((auth ushr 22) and 0xFF).toInt(); raw[9] = ((auth ushr 14) and 0xFF).toInt(); raw[10] = ((auth ushr 6) and 0xFF).toInt()
        raw[11] = ((((auth shl 2) and 0xFF).toInt()) or (tail and 0x03)) and 0xFF
        var x = 0x01; for (i in 0 until 12) x = x xor raw[i]; raw[12] = x and 0xFF
        return raw
    }
    fun fiatV1Encode(uid: Int, button: Int, control: Int, hop: Long? = null): PPTx {
        val u = uid.toLong() and MASK32; val btn = button and 0x0F; val ctrl = control and 0x03FF
        val key = (if (hop != null) fiatV1ResolveKey(u, btn, ctrl, hop and MASK32) else null) ?: HITAG2_KNOWN_KEYS[0]
        val auth = PPFiatV1.generateAuthenticator(u, btn, ctrl, key, 0) and MASK32
        val raw = fiatV1BuildRaw(u, btn, ctrl, auth, 2)
        val te = 100; val lead = 850; val gap = 1230; val up = LD()
        up.merge(true, lead)
        for (bi in 0 until 104) { val bit = ((raw[bi shr 3] shr (7 - (bi and 7))) and 1) != 0; up.merge(bit, te); up.merge(!bit, te) }
        up.merge(false, gap)
        return PPTx(up.toPulses(), false, 0, mapOf("Protocol" to "Fiat V1", "Bit" to "102",
            "Serial" to u.toString(), "Btn" to hx(btn.toLong(), 1), "Cnt" to hx(ctrl.toLong(), 1), "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    // ====================================================================================================
    // Star Line (KeeLoq)
    // ====================================================================================================
    fun starLineEncode(serial: Int, button: Int, counter: Int, learnedKey: Long): PPTx {
        val fix = (((button and 0xFF).toLong() shl 24) or (serial.toLong() and 0x00FFFFFF)) and MASK32
        val decrypt = (((button and 0xFF).toLong() shl 24) or ((serial.toLong() and 0xFF) shl 16) or (counter.toLong() and 0xFFFF)) and MASK32
        val hop = KeeLoq.encrypt(decrypt, learnedKey) and MASK32
        val yek = (fix shl 32) or hop
        val data = PPMath.reverseKey(yek, 64)
        val teShort = 250; val teLong = 500; val up = LD()
        for (r in 0 until 2) {
            for (i in 0 until 6) { up.emit(true, 1000); up.emit(false, 1000) }
            for (i in 64 downTo 1) { val te = if (((data ushr (i - 1)) and 1L) == 1L) teLong else teShort; up.emit(true, te); up.emit(false, te) }
        }
        return PPTx(up.toPulses(), false, 0, mapOf("Protocol" to "Star Line", "Bit" to "64", "Key" to hex16(data),
            "Serial" to (serial.toLong() and MASK32).toString(), "Btn" to hx((button and 0xFF).toLong(), 1), "Cnt" to hx((counter and 0xFFFF).toLong(), 1), "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    // ====================================================================================================
    // Renault V1 (Hitag2 variant)
    // ====================================================================================================
    private const val MASK48 = (1L shl 48) - 1
    private fun rv1I4(x: Long, a: Int, b: Int, c: Int, d: Int): Int =
        ((((x ushr a) and 1L) shl 3) or (((x ushr b) and 1L) shl 2) or (((x ushr c) and 1L) shl 1) or ((x ushr d) and 1L)).toInt()
    private fun rv1F20(s: Long): Int {
        val s0 = (0x3C65 ushr rv1I4(s, 2, 3, 5, 6)) and 1
        val s1 = (0x0EE5 ushr rv1I4(s, 8, 12, 14, 15)) and 1
        val s2 = (0x0EE5 ushr rv1I4(s, 17, 21, 23, 26)) and 1
        val s3 = (0x0EE5 ushr rv1I4(s, 28, 29, 31, 33)) and 1
        val s4 = (0x3C65 ushr rv1I4(s, 34, 43, 44, 46)) and 1
        return (0x0DD3929B ushr ((s0 shl 4) or (s1 shl 3) or (s2 shl 2) or (s3 shl 1) or s4)) and 1
    }
    private fun rv1Lfsr(s: Long): Long {
        val fb = (s xor (s ushr 2) xor (s ushr 3) xor (s ushr 6) xor (s ushr 7) xor (s ushr 8) xor (s ushr 16) xor (s ushr 22) xor (s ushr 23) xor (s ushr 26) xor (s ushr 30) xor (s ushr 41) xor (s ushr 42) xor (s ushr 43) xor (s ushr 46) xor (s ushr 47)) and 1L
        return ((s ushr 1) or (fb shl 47)) and MASK48
    }
    private fun renaultV1Authenticator(uid: Long, button: Int, counter: Int, key: IntArray): Long {
        var key64 = 0L; for (i in 0 until 6) key64 = (key64 shl 8) or (key[i].toLong() and 0xFF)
        val nonce = (((counter and 0x3FF) shl 4) or (button and 0x0F)).toLong() and MASK32
        var state = 0L
        for (i in 32 until 48) state = ((state shl 1) or ((key64 ushr i) and 1L)) and MASK48
        for (i in 0 until 32) state = ((state shl 1) or ((uid ushr i) and 1L)) and MASK48
        for (i in 0 until 32) {
            val nonceBit = rv1F20(state).toLong() xor ((nonce ushr (31 - i)) and 1L)
            state = ((state ushr 1) or (((nonceBit xor ((key64 ushr (31 - i)) and 1L)) and 1L) shl 47)) and MASK48
        }
        var hop = 0L
        for (i in 0 until 32) { hop = ((hop shl 1) or rv1F20(state).toLong()) and MASK32; state = rv1Lfsr(state) }
        return hop and MASK32
    }
    private fun renaultV1ResolveKey(uid: Long, button: Int, counter: Int, hop: Long): IntArray? {
        for (k in HITAG2_KNOWN_KEYS) {
            if (renaultV1Authenticator(uid, button, counter, k) == hop) return k
            for (b in intArrayOf(0x1, 0x2, 0x4, 0x8)) if (renaultV1Authenticator(uid, b, counter, k) == hop) return k
        }
        return null
    }
    private fun renaultV1AddBits(up: LD, value: Long, nbits: Int) {
        val te = 125
        for (i in nbits downTo 1) { if ((value ushr (i - 1)) and 1L == 1L) { up.emit(true, te); up.emit(false, te) } else { up.emit(false, te); up.emit(true, te) } }
    }
    fun renaultV1Encode(uid: Int, button: Int, counter: Int, hop: Long? = null): PPTx {
        val u = uid.toLong() and MASK32; val btn = button and 0x0F; val cnt10 = counter and 0x3FF; val tail = 0
        val key = (if (hop != null) renaultV1ResolveKey(u, btn, cnt10, hop and MASK32) else null) ?: HITAG2_KNOWN_KEYS[0]
        val auth = renaultV1Authenticator(u, btn, cnt10, key) and MASK32
        val raw = IntArray(11)
        raw[0] = ((u ushr 24) and 0xFF).toInt(); raw[1] = ((u ushr 16) and 0xFF).toInt(); raw[2] = ((u ushr 8) and 0xFF).toInt(); raw[3] = (u and 0xFF).toInt()
        raw[4] = ((btn and 0x0F) shl 4) or ((cnt10 shr 6) and 0x0F)
        raw[5] = ((cnt10 and 0x3F) shl 2) or (((auth ushr 30) and 0x03).toInt())
        raw[6] = ((auth ushr 22) and 0xFF).toInt(); raw[7] = ((auth ushr 14) and 0xFF).toInt(); raw[8] = ((auth ushr 6) and 0xFF).toInt()
        raw[9] = ((((auth shl 2) and 0xFC).toInt()) or (tail and 0x03)) and 0xFF
        var x = 0; for (i in 0 until 10) x = x xor raw[i]; raw[10] = x and 0xFF
        val data = PPMath.bytesToU64BE(raw.copyOfRange(0, 8))
        val key2 = ((raw[8] shl 16) or (raw[9] shl 8) or raw[10]).toLong() and MASK32
        val te = 125; val up = LD()
        for (i in 0 until 250) { up.emit(true, te); up.emit(false, te) }
        for (frame in 0 until 3) {
            up.emit(false, 1500); up.emit(true, 1000)
            renaultV1AddBits(up, 1L, 16)
            renaultV1AddBits(up, data, 64)
            renaultV1AddBits(up, key2, 24)
        }
        return PPTx(up.toPulses(), false, 0, mapOf("Protocol" to "Renault V1", "Bit" to "88", "Key" to hex16(data),
            "Serial" to u.toString(), "Btn" to hx(btn.toLong(), 1), "Cnt" to hx(cnt10.toLong(), 1), "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    // ====================================================================================================
    // PSA (Peugeot / Citroen), mode 0x23
    // ====================================================================================================
    private fun psaSecondStageXorEncrypt(b: IntArray) {
        val e6 = b[8]; val e7 = b[9]
        val p = intArrayOf(b[2], b[3], b[4], b[5], b[6], b[7])
        val e5 = p[5] xor e7 xor e6; val e0 = p[2] xor e5; val e2 = p[4] xor e0; val e4 = p[3] xor e2; val e3 = p[0] xor e5; val e1 = p[1] xor e3
        b[2] = e0 and 0xFF; b[3] = e1 and 0xFF; b[4] = e2 and 0xFF; b[5] = e3 and 0xFF; b[6] = e4 and 0xFF; b[7] = e5 and 0xFF
    }
    private fun psaCalcChecksum(b: IntArray) { var s = 0; for (i in 2 until 8) s += (b[i] and 0xF) + ((b[i] ushr 4) and 0xF); b[11] = (s * 0x10) and 0xFF }
    fun psaEncode(serial: Int, button: Int, counter: Int, crc: Int, key1High: Int = 0x000A0000, key2Low: Int = 0): PPTx {
        val b = IntArray(48)
        val ser = serial and 0xFFFFFF; val cnt = counter and 0xFFFF
        val init = intArrayOf((ser shr 16) and 0xFF, (ser shr 8) and 0xFF, ser and 0xFF, (cnt shr 8) and 0xFF, cnt and 0xFF, crc and 0xFF)
        val initButton = button and 0xF
        val hasKey2 = (key2Low and 0xFFFF) != 0
        val b9list = if (hasKey2) intArrayOf(key2Low and 0xFF) else IntArray(256) { if (it < 128) it * 2 + 1 else (it - 128) * 2 }
        var found = false
        loop@ for (b9 in b9list) {
            for (bh in 0 until 16) {
                b[2] = init[0]; b[3] = init[1]; b[4] = init[2]; b[5] = init[3]; b[6] = init[4]; b[7] = init[5]
                b[8] = (initButton or (bh shl 4)) and 0xFF; b[9] = b9 and 0xFF
                psaSecondStageXorEncrypt(b); psaCalcChecksum(b)
                if ((((b[11] xor b[8]) and 0xF0)) == 0) { b[8] = (b[8] and 0x0F) or (b[11] and 0xF0); b[13] = b[9] xor b[8]; found = true; break@loop }
            }
        }
        if (!found) {
            b[2] = init[0]; b[3] = init[1]; b[4] = init[2]; b[5] = init[3]; b[6] = init[4]; b[7] = init[5]
            b[8] = initButton; b[9] = if (hasKey2) (key2Low and 0xFF) else 0x23
            psaSecondStageXorEncrypt(b); psaCalcChecksum(b); b[8] = (b[8] and 0x0F) or (b[11] and 0xF0); b[13] = b[9] xor b[8]
        }
        b[0] = (key1High ushr 24) and 0xFF; b[1] = (key1High ushr 16) and 0xFF
        val key1High2 = ((b[0].toLong() shl 24) or (b[1].toLong() shl 16) or (b[2].toLong() shl 8) or b[3].toLong()) and MASK32
        val key1Low = ((b[4].toLong() shl 24) or (b[5].toLong() shl 16) or (b[6].toLong() shl 8) or b[7].toLong()) and MASK32
        val validation = ((b[8] shl 8) or b[9]) and 0xFFFF
        val te = 250; val teLong = 500; val pulses = ArrayList<Int>()
        for (i in 0 until 80) { pulses.add(te); pulses.add(-te) }
        pulses.add(-te); pulses.add(teLong); pulses.add(-te)
        val key1 = (key1High2 shl 32) or key1Low
        for (bit in 63 downTo 0) { val v = ((key1 ushr bit) and 1L).toInt(); pulses.add(if (v != 0) te else -te); pulses.add(if (v != 0) -te else te) }
        for (bit in 15 downTo 0) { val v = (validation shr bit) and 1; pulses.add(if (v != 0) te else -te); pulses.add(if (v != 0) -te else te) }
        pulses.add(1000); pulses.add(-1000)
        return PPTx(pulses.toIntArray(), false, 0, mapOf("Protocol" to "PSA", "Bit" to "128", "Key" to hex16(key1),
            "Serial" to ser.toString(), "Btn" to hx((button and 0xF).toLong(), 1), "Cnt" to hx(cnt.toLong(), 1), "Preset" to "FuriHalSubGhzPresetOok650Async"))
    }

    // ====================================================================================================
    // Ford V1 / V2 (FM Manchester)
    // ====================================================================================================
    private fun fordV1Crc16(b: IntArray, from: Int, to: Int): Int = PPMath.crc16(b.copyOfRange(from, to), 0x1021, 0x0000)
    private fun fordV1AirFromPlain(plain: IntArray): IntArray {
        val x = (plain[6] and 0xAA) or (plain[7] and 0x55)
        val b7 = (plain[7] and 0xAA) or (plain[6] and 0x55)
        val air = IntArray(9)
        air[0] = plain[0]; air[8] = plain[8]; air[6] = x; air[7] = (b7 xor x) and 0xFF
        for (i in 1..5) air[i] = (plain[i] xor x) and 0xFF
        return air
    }
    fun fordV1Encode(serial: Int, button: Int, counter: Int): PPTx {
        val s = serial.toLong() and MASK32; val btn = button and 0x0F; val cnt = counter and 0xFFFFF
        val plain = IntArray(9)
        plain[0] = (s and 0xFF).toInt(); plain[1] = ((s ushr 24) and 0xFF).toInt(); plain[2] = ((s ushr 16) and 0xFF).toInt(); plain[3] = ((s ushr 8) and 0xFF).toInt()
        plain[4] = (s and 0xFF).toInt()
        plain[5] = ((btn and 0x0F) shl 4) or ((cnt ushr 16) and 0x0F)
        plain[6] = (cnt ushr 8) and 0xFF; plain[7] = cnt and 0xFF
        plain[8] = (plain[5] + plain[6] + plain[7]) and 0xFF
        val air9 = fordV1AirFromPlain(plain)
        val raw = IntArray(17)
        raw[0] = 0x80
        raw[4] = 0x08; raw[5] = ((s ushr 8) and 0xFF).toInt()
        for (i in 0 until 9) raw[6 + i] = air9[i]
        val crc = fordV1Crc16(raw, 3, 15)
        raw[15] = (crc ushr 8) and 0xFF; raw[16] = crc and 0xFF
        val te = 65; val teLong = 130; val pulses = ArrayList<Int>()
        for (i in 0 until 400) { pulses.add(teLong); pulses.add(-teLong) }
        pulses.add(teLong); pulses.add(-te)
        for (by in 0 until 17) for (bit in 7 downTo 0) { val v = (raw[by] shr bit) and 1; pulses.add(if (v != 0) te else -te); pulses.add(if (v != 0) -te else te) }
        pulses.add(-260)
        var key1 = 0L; for (i in 0 until 7) key1 = (key1 shl 8) or raw[i].toLong()
        return PPTx(pulses.toIntArray(), true, 23_800, mapOf("Protocol" to "Ford V1", "Bit" to "136", "Key" to hex16(key1),
            "Serial" to s.toString(), "Btn" to hx(btn.toLong(), 1), "Cnt" to hx(cnt.toLong(), 1), "Preset" to "FuriHalSubGhzPreset2FSKDev238Async"))
    }

    fun fordV2Encode(serial: Int, button: Int, counter: Int, bursts: Int = 3): PPTx {
        val s = serial.toLong() and MASK32; val btn = button and 0xFF; val cnt = counter and 0xFFFF
        val raw = IntArray(13)
        raw[0] = 0x7F; raw[1] = 0xA7; raw[2] = ((s ushr 24) and 0xFF).toInt(); raw[3] = ((s ushr 16) and 0xFF).toInt(); raw[4] = ((s ushr 8) and 0xFF).toInt(); raw[5] = (s and 0xFF).toInt()
        raw[6] = btn
        raw[7] = ((cnt ushr 9) and 0x7F) or ((PPMath.parity8(btn) and 1) shl 7)
        raw[8] = (cnt ushr 1) and 0xFF
        raw[9] = (cnt and 1) shl 7
        val te = 240; val syncLo = 476; val pulses = ArrayList<Int>()
        fun burst() {
            for (i in 0 until 70) { pulses.add(-te); pulses.add(te) }
            pulses.add(-syncLo); pulses.add(te)
            for (bitPos in 1 until 104) { val v = (raw[bitPos shr 3] shr (7 - (bitPos and 7))) and 1; pulses.add(if (v != 0) te else -te); pulses.add(if (v != 0) -te else te) }
        }
        for (b in 0 until maxOf(1, bursts)) { burst(); if (b + 1 < maxOf(1, bursts)) pulses.add(16_000) }
        val key = PPMath.bytesToU64BE(raw.copyOfRange(0, 8))
        return PPTx(pulses.toIntArray(), true, 23_800, mapOf("Protocol" to "Ford V2", "Bit" to "104", "Key" to hex16(key),
            "Serial" to s.toString(), "Btn" to hx(btn.toLong(), 1), "Cnt" to hx(cnt.toLong(), 1), "Preset" to "FuriHalSubGhzPreset2FSKDev238Async"))
    }
}
