// Manufacturer-key keystore for the KeeLoq / car-key decoders. The keys are embedded at build time as one obfuscated
// base64 blob in the gitignored, generated PPKeysGen.kt (written by tools/pp_keys_gen.py); none appear as plaintext in
// the APK. This object deobfuscates the blob in memory, fills the KIA keys used by the ProtoPirate decoders, and offers
// the manufacturer-scan used by Star Line and the generic KeeLoq remotes. When no key source was available at build time
// the blob is empty and every decoder behaves as before. Twin of web/src/dsp/ism/keeloq-keystore.ts.
package com.rocketgod.mayhem.core.apps.ism.pirate

data class MfCode(val name: String, val type: Int, val key: Long)

object PPKeystore {
    // ---- deobfuscation (twin of tools/pp_keys_gen.py; SplitMix64 keystream XOR) ----
    private val GAMMA = 0x9E3779B97F4A7C15uL.toLong()
    private val MIX1 = 0xBF58476D1CE4E5B9uL.toLong()
    private val MIX2 = 0x94D049BB133111EBuL.toLong()
    private fun rotl64(x: Long, r: Int): Long = (x shl r) or (x ushr (64 - r))
    private val SEED = 0x4D41594845524655L xor rotl64(0x50504B4559533031L, 17) xor rotl64(0x9E3779B97F4A7C15uL.toLong(), 41)

    private fun keystream(n: Int): IntArray {
        val out = IntArray(n)
        var state = SEED
        var i = 0
        while (i < n) {
            state += GAMMA
            var z = state
            z = (z xor (z ushr 30)) * MIX1
            z = (z xor (z ushr 27)) * MIX2
            z = z xor (z ushr 31)
            var j = 0
            while (j < 8 && i < n) { out[i] = ((z ushr (56 - 8 * j)) and 0xFF).toInt(); j++; i++ }
        }
        return out
    }

    private fun b64Decode(s: String): IntArray {
        if (s.isEmpty()) return IntArray(0)
        val alpha = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val tbl = IntArray(128) { -1 }
        for (i in alpha.indices) tbl[alpha[i].code] = i
        val out = ArrayList<Int>(s.length * 3 / 4 + 1)
        var buf = 0; var bits = 0
        for (ch in s) {
            if (ch == '=') break
            val v = if (ch.code < 128) tbl[ch.code] else -1
            if (v < 0) continue
            buf = (buf shl 6) or v; bits += 6
            if (bits >= 8) { bits -= 8; out.add((buf ushr bits) and 0xFF) }
        }
        return out.toIntArray()
    }

    private fun load(): List<MfCode> {
        val raw = b64Decode(PPKeysGen.BLOB_B64)
        if (raw.size < 2) return emptyList()
        val ks = keystream(raw.size)
        val p = IntArray(raw.size) { raw[it] xor ks[it] }
        val count = (p[0] shl 8) or p[1]
        val out = ArrayList<MfCode>(count)
        var i = 2
        var n = 0
        while (n < count && i + 10 <= p.size) {
            val type = p[i++]
            var key = 0L
            for (j in 0 until 8) { key = (key shl 8) or (p[i++].toLong() and 0xFF) }
            val len = p[i++]
            if (i + len > p.size) break
            val bytes = ByteArray(len) { p[i + it].toByte() }
            i += len
            out.add(MfCode(String(bytes, Charsets.UTF_8), type, key))
            n++
        }
        return out
    }

    val mfcodes: List<MfCode> = load()
    private val byName: Map<String, MfCode> = mfcodes.associateBy { it.name }

    /** Whether any manufacturer keys were embedded (false in a dev/fork build without the secret). */
    val hasKeys: Boolean get() = mfcodes.isNotEmpty()

    init {
        // Owner-specified name mapping for the ProtoPirate KIA decoders.
        byName["KIA_Hyundai_V3&4"]?.let { PPKeys.kiaMf = it.key }
        byName["KIA_Hyundai_V5"]?.let { PPKeys.kiaV5 = it.key }
        byName["KH6_a"]?.let { PPKeys.kiaV6A = it.key }
        byName["KH6_b"]?.let { PPKeys.kiaV6B = it.key }
    }

    /** Referencing this triggers the object's init (KIA key install); idempotent. */
    fun ensureInstalled() {}

    // ---- learning types (keeloq_common.c) ----
    private const val SIMPLE = 1; private const val NORMAL = 2; private const val UNKNOWN = 0
    private const val MAGIC_XOR_1 = 4; private const val MAGIC_SERIAL_1 = 6; private const val MAGIC_SERIAL_2 = 7; private const val MAGIC_SERIAL_3 = 8
    private const val M32 = 0xFFFFFFFFL

    private fun mirror(key: Long): Long {
        var r = 0L
        var i = 0
        while (i < 64) { r = r or (((key ushr i) and 0xFF) shl (56 - i)); i += 8 }
        return r
    }
    private fun magicXor1(serial: Long, xor: Long): Long { val s = serial and 0x0FFFFFFF; return ((s shl 32) or s) xor xor }
    private fun magicSerial1(serial: Long, man: Long): Long {
        val s = serial and 0x0FFFFFFF
        return (man and M32) or (s shl 40) or ((((s and 0xFF) + ((s ushr 8) and 0xFF)) and 0xFF) shl 32)
    }
    private fun magicSerial2(data: Long, man: Long): Long {
        var m = man
        val p = intArrayOf((data and 0xFF).toInt(), ((data ushr 8) and 0xFF).toInt(), ((data ushr 16) and 0xFF).toInt(), ((data ushr 24) and 0xFF).toInt())
        fun set(byteIdx: Int, v: Int) { val sh = byteIdx * 8; m = (m and (0xFFL shl sh).inv()) or ((v.toLong() and 0xFF) shl sh) }
        set(7, p[0]); set(6, p[1]); set(5, p[2]); set(4, p[3])
        return m
    }
    private fun magicSerial3(data: Long, man: Long): Long = (man and 0xFFFFFFFFFF000000uL.toLong()) or (data and 0xFFFFFF)

    data class KeeloqMatch(val name: String, val decrypt: Long, val cnt: Long)

    /** keeloq.c scan: 4-bit button, 28-bit serial, 10-bit serial discriminator. KIA keys (type >= 9) are skipped. */
    fun keeloqScan(fix: Long, hop: Long): KeeloqMatch? {
        val btn = (fix ushr 28) and 0xF
        val serial = fix and 0x0FFFFFFF
        val disc = serial and 0x3FF
        for (m in mfcodes) {
            if (m.type >= 9) continue
            val tries = ArrayList<Long>(4)
            when (m.type) {
                SIMPLE -> tries.add(KeeLoq.decrypt(hop, m.key))
                NORMAL -> tries.add(KeeLoq.decrypt(hop, KeeLoq.normalLearning(fix, m.key)))
                UNKNOWN -> {
                    tries.add(KeeLoq.decrypt(hop, m.key)); tries.add(KeeLoq.decrypt(hop, mirror(m.key)))
                    tries.add(KeeLoq.decrypt(hop, KeeLoq.normalLearning(fix, m.key)))
                    tries.add(KeeLoq.decrypt(hop, KeeLoq.normalLearning(fix, mirror(m.key))))
                }
                MAGIC_XOR_1 -> tries.add(KeeLoq.decrypt(hop, magicXor1(serial, m.key)))
                MAGIC_SERIAL_1 -> tries.add(KeeLoq.decrypt(hop, magicSerial1(serial, m.key)))
                MAGIC_SERIAL_2 -> tries.add(KeeLoq.decrypt(hop, magicSerial2(fix and M32, m.key)))
                MAGIC_SERIAL_3 -> tries.add(KeeLoq.decrypt(hop, magicSerial3(fix and M32, m.key)))
                else -> {}                              // secure (BFT) and FAAC need a seed not present here
            }
            for (dec in tries) if (((dec ushr 28) and 0xF) == btn && ((dec ushr 16) and 0x3FF) == disc)
                return KeeloqMatch(m.name, dec, dec and 0xFFFF)
        }
        return null
    }

    /** star_line.c selector: 8-bit button, 8-bit serial check, learning types simple / normal / unknown only. */
    fun starLineScan(fix: Long, hop: Long): KeeloqMatch? {
        val endSerial = fix and 0xFF
        val btn = (fix ushr 24) and 0xFF
        for (m in mfcodes) {
            if (m.type >= 9) continue
            val tries = ArrayList<Long>(4)
            when (m.type) {
                SIMPLE -> tries.add(KeeLoq.decrypt(hop, m.key))
                NORMAL -> tries.add(KeeLoq.decrypt(hop, KeeLoq.normalLearning(fix, m.key)))
                UNKNOWN -> {
                    tries.add(KeeLoq.decrypt(hop, m.key)); tries.add(KeeLoq.decrypt(hop, mirror(m.key)))
                    tries.add(KeeLoq.decrypt(hop, KeeLoq.normalLearning(fix, m.key)))
                    tries.add(KeeLoq.decrypt(hop, KeeLoq.normalLearning(fix, mirror(m.key))))
                }
                else -> {}
            }
            for (dec in tries) if (((dec ushr 24) and 0xFF) == btn && ((dec ushr 16) and 0xFF) == endSerial)
                return KeeloqMatch(m.name, dec, dec and 0xFFFF)
        }
        return null
    }
}
