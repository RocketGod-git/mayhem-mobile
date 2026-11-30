package com.rocketgod.mayhem.core.apps

import com.rocketgod.mayhem.core.Dsp
import com.rocketgod.mayhem.core.pager.FmSink
import com.rocketgod.mayhem.core.pager.PagerBch
import com.rocketgod.mayhem.core.pager.PagerChannelRx
import com.rocketgod.mayhem.core.pager.PagerEngine
import com.rocketgod.mayhem.core.pager.PagerPage
import com.rocketgod.mayhem.core.pager.PagerSink
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Sensus FlexNet base stations (the utility network behind many water and electric AMI meters), outbound at
 * 940-941 MHz; the twin of the web app's flexnet.ts. Our own decoder, worked out from our own recordings (the
 * 2026-11-20 roof recording and a 3-minute recording of 940.8625 MHz on 2026-11-28) and public facts. An FCC filing
 * for FlexNet equipment lists 940-941 MHz with 4-level FSK emissions; the radio layer is the FLEX family's:
 *
 * - Frames of 1.875 s, 128 to a cycle. Sync 1 is sent 2-level at 1600 bps: full-deviation tones, dotting, then an
 *   80-bit sync word (0x163B5939, 0x0000, 0xE9C4A6C6, bits as sent with the higher tone a 1) that no FLEX pager
 *   network uses. The frame information word follows, BCH(31,21) plus parity with FLEX's nibble checksum, and its
 *   cycle and frame numbers count one frame every 1.875 s.
 * - The data runs 4-level at 3200 baud: outer about 2.4 kHz, inner a third of it. After 80 symbols come blocks of
 *   512 symbols; as in FLEX at this speed the even symbols feed phases A and B, the odd ones C and D, 8 words each,
 *   bit-interleaved. A block is 16 slots: slot j of the even symbols (phase A and B word j), then slot j of the odd
 *   ones (C and D word j), j from 0 to 7. The low bit of each symbol (phases B and D) is a BCH(32,21) word: 21 bits
 *   of data a slot, read and checked here. The high bit (phases A and C) carries 32 more bits a slot that are check
 *   bits over that same data: across 287 data words heard more than once on four carriers, each always came with the
 *   same 32 (in one of two forms, the bits as sent or those bits xor the low word, which form set by the kind of
 *   frame). They carry no information the data words do not, and are shown as sent.
 * - The same frames go out on several carriers at once, at different deviations (measured: 939.81, 940.0756,
 *   940.8625 and 941.12 MHz; outer tone 7.2, 4.5, 2.4 and 4.5 kHz).
 *
 * What the network sends (measured): every frame carries an idle block, the same in every frame and from every
 * transmitter; every eighth frame is long, opening with a header block (frame 0 of the cycle has its own) and then a
 * message block, whose message overwrites the idle block slot by slot from slot 0, high and low bits together, then
 * idle blocks to the end. So the decoder learns the idle block (the commonest block heard) and reports each frame's
 * other blocks: a header, or a message and how many slots it took, with its slots' words.
 */
class FlexnetDecoder(fs: Double) : FmSink {
    /** One slot of a block: its 21 data bits (low bits, BCH checked; null when the check failed) and its 32 high bits as sent. */
    data class Slot(val lo: Int?, val hi: Int)
    /**
     * A block that is not the idle one: HEADER when (nearly) every slot differs from idle, MESSAGE when the leading
     * [changed] slots do (the rest are idle), BLOCK before the idle block is known. Slot 0 is every block's lead word
     * and is not compared (it differs from block to block even when the rest is idle), but a message's slots start there.
     */
    enum class Kind { HEADER, MESSAGE, BLOCK }
    data class Block(
        val kind: Kind, val changed: Int, val slots: List<Slot>,
        /** A header: the length its first word gives the message after it (0: none), and whether it opens the cycle. */
        val declared: Int? = null, val cycleStart: Boolean = false,
        /** A message, read by its layout (see [parseMessage]). */
        val msg: Message? = null,
    )
    /** A message's control word: its code (bits 8-12), its low byte, and whether the code agrees with the ID count. */
    data class Control(val code: Int, val value: Int, val idsMatch: Boolean)
    /**
     * A message as its words lay out (worked out from our recordings; the meaning of each field is not published):
     * IDs (21-bit words, 18xxxx-1Axxxx in the traffic heard), then a control word whose top byte counts those IDs
     * (0x0B less 4 for each: 0B with none, 07 with one, 03 with two, 1F with three, 1B with four) and whose low byte
     * varies, then data bytes one to a word (00F5xx, 08F4xx, 0806xx), any other words, and a last word that is the same
     * for every message of the same shape (1DB82B after every three-word message heard, 19B929 after five-word ones) and never turns up
     * anywhere else in a message (shown as the route word). Over three hours of traffic the first data byte came from about
     * ten values (shown as the type) and the second never changed for a given ID (shown as the device byte).
     * A message from a short frame (lead word ending 1E) has no control word.
     */
    data class Message(val words: List<Int?>, val ids: List<Int>, val control: Control?, val bytes: List<Int>, val extra: List<Int?>, val last: Int?)
    /** A header block's first word read: the message length it gives (0: none), and whether it opens the cycle. */
    data class Header(val length: Int, val cycleStart: Boolean)
    /** A frame: where it sits in the cycle, how many blocks it ran, its blocks other than idle, the check counts, and
     *  each block's lead word (slot 0's data word; null when its check failed), in order. */
    data class Frame(val cycle: Int, val frame: Int, val fiw: Int, val blocks: Int, val idle: Int, val content: List<Block>,
                     val okB: Int, val total: Int, val leads: List<Int?>)

    /** Running counts for the tests and the log: frames, frame words that checked, data words checked. */
    class Stats { var syncs = 0; var frames = 0; var fiwBad = 0; var wordsB = 0; var okB = 0; var blocks = 0; var idle = 0; var headers = 0; var messages = 0 }
    val stats = Stats()
    /** Each frame information word that checked (the carrier is FlexNet). */
    var onSync: (() -> Unit)? = null
    /** Every frame, as it ends. */
    var onFrame: ((Frame) -> Unit)? = null

    private val rate = fs
    private var sps = fs / BAUD
    private val toHz = fs / (2 * PI)
    private val dcA = 1.0 / (0.2 * fs)
    // symbol clock
    private var ph = 0.0; private var acc = 0.0; private var nAcc = 0; private var prevS = 0.0
    // the FM's offset (the carrier's frequency error), followed while searching, held through a frame
    private var dc = 0.0
    // sync search
    private var hi = 0; private var mid = 0; private var lo = 0
    private val vals = DoubleArray(80); private var vW = 0
    private var st = SEARCH; private var n = 0; private var word = 0
    private var inv = false; private var dev = 2400.0
    private var cycle = 0; private var frame = 0; private var fiw = 0
    /** The block's data symbols as the clock sampled them ([0]) and a quarter, half and three quarters of a symbol
     *  later ([1]-[3]): a block whose timing slipped (a sample drop, a slow clock) is read at the timing its words
     *  check best at. */
    private val alt = Array(4) { DoubleArray(BLOCK_SYMS) }
    private val altAcc = DoubleArray(4); private val altN = IntArray(4); private val altK = IntArray(4)
    private var mag = 0.0
    private var blocks = 0; private var content = ArrayList<Block>(); private var idleN = 0; private var leads = ArrayList<Int?>()
    private var okB = 0; private var tot = 0
    /** A short block held back until the next one shows whether the frame went on. */
    private var short: Pair<Int, List<Slot>>? = null
    /** The message length the frame's header gave (null: no header seen this frame). */
    private var declared: Int? = null
    /** How often each block (its slots' data words) has been heard: the commonest is the idle block. */
    private class Seen(var n: Int, val slots: List<Slot>)
    private val seen = LinkedHashMap<String, Seen>()
    private var idle: List<Slot>? = null

    /** How far the carrier sits from where the channel was tuned, Hz (the discriminator's offset). */
    val offsetHz: Double get() = dc
    /** The channel was moved [hz] toward the carrier: the offset held is that much less. */
    fun retuned(hz: Double) { dc -= hz }

    /** FM discriminator samples in radians per sample. */
    override fun push(xs: FloatArray, n: Int) {
        for (i in 0 until n) {
            val v = xs[i] * toHz
            if (st == SEARCH) dc += (v - dc) * dcA
            val s = v - dc
            // a crossing belongs at a symbol edge: pull the clock toward it
            if ((s > 0) != (prevS > 0)) { var e = ph; if (e > sps / 2) e -= sps; ph -= e * 0.1 }
            prevS = s
            if (ph > sps * 0.25 && ph < sps * 0.75) { acc += s; nAcc++ }
            ph += 1.0
            if (st == DATA) later(s)
            if (ph >= sps) { ph -= sps; val m = if (nAcc > 0) acc / nAcc else 0.0; acc = 0.0; nAcc = 0; symbol(m) }
        }
    }

    /** The other three timings of a data symbol: each its own mid-symbol window, [o] quarters of a symbol late. */
    private fun later(s: Double) {
        for (o in 1..3) {
            var p = ph - o * sps / 4; if (p < 0) p += sps
            if (p > sps * 0.25 && p < sps * 0.75) { altAcc[o] += s; altN[o]++ }
            else if (altN[o] > 0 && p >= sps * 0.75 && altK[o] < BLOCK_SYMS) { alt[o][altK[o]++] = altAcc[o] / altN[o]; altAcc[o] = 0.0; altN[o] = 0 }
        }
    }

    private fun symbol(v: Double) {
        when (st) {
            SEARCH -> {
                val b = if (v > 0) 1 else 0
                hi = ((hi shl 1) or (mid ushr 31)) and 0xFFFF
                mid = (mid shl 1) or (lo ushr 31)
                lo = (lo shl 1) or b
                vals[vW] = v; vW = (vW + 1) % 80
                val e = Integer.bitCount(hi xor SYNC_HI) + Integer.bitCount(mid xor SYNC_MID) + Integer.bitCount(lo xor SYNC_LO)
                if (e <= SYNC_ERRS || 80 - e <= SYNC_ERRS) { inv = e > SYNC_ERRS; locked() }
            }
            FIW -> { word = (word shl 1) or (if ((v > 0) != inv) 1 else 0); if (++n == 32) readFiw() }
            SYNC2 -> if (++n == SYNC2_SYMS) { n = 0; st = DATA }
            DATA -> {
                alt[0][n++] = v
                mag += abs(v)
                if (n == BLOCK_SYMS) { n = 0; val m = mag / BLOCK_SYMS; mag = 0.0; block(m); altK.fill(0) }
            }
        }
    }

    /**
     * The sync word is in. Its 80 symbols are known, so a straight-line fit of what was heard to what was sent gives
     * the deviation and what is left of the offset, which is then held for the frame (the 4-level slicer needs both).
     */
    private fun locked() {
        var sv = 0.0; var ss = 0.0; var ssv = 0.0
        for (k in 0 until 80) {
            val v = vals[(vW + k) % 80]; val bit = 79 - k
            val one = when { bit >= 64 -> (SYNC_HI ushr (bit - 64)) and 1; bit >= 32 -> (SYNC_MID ushr (bit - 32)) and 1; else -> (SYNC_LO ushr bit) and 1 }
            val sgn = if ((one == 1) != inv) 1.0 else -1.0
            sv += v; ss += sgn; ssv += sgn * v
        }
        val den = 80 - ss * ss / 80
        val d = if (den > 0) (ssv - ss * sv / 80) / den else 0.0
        val off = (sv - d * ss) / 80
        dev = max(300.0, d); dc += off
        st = FIW; n = 0; word = 0; hi = 0; mid = 0; lo = 0
        stats.syncs++
    }

    private fun readFiw() {
        val c = PagerBch.correct(word)
        val f = if (c == null) -1 else PagerBch.flexData(c)
        if (f < 0 || nibbleSum(f) != 0xF) { stats.fiwBad++; st = SEARCH; return }
        fiw = f; cycle = (f ushr 4) and 0xF; frame = (f ushr 8) and 0x7F
        blocks = 0; content = ArrayList(); idleN = 0; leads = ArrayList(); declared = null; okB = 0; tot = 0; short = null
        stats.frames++
        onSync?.invoke()
        st = SYNC2; n = 0; mag = 0.0; altK.fill(0); altN.fill(0); altAcc.fill(0.0)
        // the data runs at twice the sync's speed: the clock goes on from where it is, in the shorter symbol
        sps = rate / DATA_BAUD; if (ph >= sps) ph -= sps
    }

    /**
     * One block of 512 symbols. Each symbol carries two bits; the even symbols' go to phases A (high bit) and B (low
     * bit), the odd symbols' to C and D, each phase 8 words bit-interleaved as FLEX does. Phases B and D carry
     * BCH(32,21) words; A and C do not follow that code. [mag] is the mean distance of the symbols from the center:
     * four levels a third of the deviation apart average two thirds of it; silence (which decodes as all-zero words,
     * and a check passes those) sits well under that and noise well over.
     */
    private fun block(mag: Double) {
        if (mag < dev * 0.35 || mag > dev * 1.3) { end(); return }
        var best: Array<IntArray>? = null; var bestOk = -1
        for (o in 0 until 4) {
            if (o > 0 && altK[o] < BLOCK_SYMS - 1) continue
            val w = phases(alt[o], if (o > 0) altK[o] else BLOCK_SYMS)
            var ok = 0; for (p in intArrayOf(1, 3)) for (x in w[p]) if (PagerBch.correct(x) != null) ok++
            if (ok > bestOk) { bestOk = ok; best = w }
            if (ok == 16) break
        }
        val w = best!!
        // the 16 slots in order: slot j of the even symbols (phases A, B), then of the odd ones (C, D)
        val slots = ArrayList<Slot>(16)
        var b = 0
        for (j in 0 until 8) for (hl in PAIRS) {
            val c = PagerBch.correct(w[hl[1]][j])
            if (c != null) b++
            slots += Slot(if (c == null) null else PagerBch.flexData(c), w[hl[0]][j])
        }
        if (b < BLOCK_MIN_OK) {
            if (short != null || blocks == 0) { end(); return }
            short = b to slots; return
        }
        short?.let { count(it.first, it.second); short = null }
        count(b, slots)
        if (blocks >= MAX_BLOCKS) end()
    }

    /** A block's symbols ([k] of them; a missing last one reads as the center) sliced and dealt into the four phases. */
    private fun phases(v: DoubleArray, k: Int): Array<IntArray> {
        val t = dev * 2 / 3
        fun sl(x: Double): Int { val s = if (inv) -x else x; return if (s > t) 3 else if (s > 0) 2 else if (s > -t) 1 else 0 }
        val w = Array(4) { IntArray(8) }
        for (c in 0 until BLOCK_SYMS / 2) {
            val e = sl(if (2 * c < k) v[2 * c] else 0.0); val o = sl(if (2 * c + 1 < k) v[2 * c + 1] else 0.0); val j = c and 7
            w[0][j] = (w[0][j] shl 1) or (e shr 1); w[1][j] = (w[1][j] shl 1) or (e and 1)
            w[2][j] = (w[2][j] shl 1) or (o shr 1); w[3][j] = (w[3][j] shl 1) or (o and 1)
        }
        return w
    }

    /** A block heard: idle, or kept for the frame with how it differs from idle. */
    private fun count(b: Int, slots: List<Slot>) {
        stats.wordsB += 16; stats.okB += b; stats.blocks++
        okB += b; tot += 16; blocks++; leads += slots[0].lo
        // a block whose every word checked is counted toward the idle block (a broken copy of it would split the count)
        if (b == 16) {
            val key = slots.drop(1).joinToString(",") { it.lo.toString() }
            val e = seen[key] ?: Seen(0, slots)
            e.n++; seen[key] = e
            if (seen.size > 64) seen.entries.removeAll { it.value.n < 2 }
            val top = seen.values.maxByOrNull { it.n }
            if (top != null && top.n >= 3) idle = top.slots
        }
        // a header announces itself: its first word ends DC (DF at the start of the cycle) and gives the message's length
        val h = headerWord(slots[0].lo)
        if (h != null && blocks == 1) {
            declared = h.length
            content += Block(Kind.HEADER, 16, slots, declared = h.length, cycleStart = h.cycleStart); stats.headers++
            return
        }
        // the block after a header holds the message it announced, slot 0 on; the frame's other blocks are filler
        val dn = declared
        if (dn != null && blocks >= 2) {
            if (dn > 0 && blocks == 2) {
                val part = slots.take(dn)
                content += Block(Kind.MESSAGE, dn, part, msg = parseMessage(part.map { it.lo })); stats.messages++
            } else { idleN++; stats.idle++ }
            return
        }
        val id = idle
        if (id != null) {
            // a slot differs when its checked word differs from idle's (a slot that failed its check cannot say)
            val diff = slots.mapIndexed { i, x -> i > 0 && x.lo != null && id[i].lo != null && x.lo != id[i].lo }
            val changed = diff.count { it }
            if (changed == 0) { idleN++; stats.idle++; return }
            // the message runs from slot 0 to its last changed slot
            var last = 15; while (last > 0 && !diff[last]) last--
            if (changed >= 14) { content += Block(Kind.HEADER, 16, slots); stats.headers++; return }
            // a short frame's block opens with its lead word (ending 1E); one that keeps the idle block's lead is the idle
            // block with bit errors, not a message
            val lead = slots[0].lo
            // a lead lost to bit errors and only a few slots off idle: the idle block, damaged
            if (lead == null && changed <= 3) { idleN++; stats.idle++; return }
            val part = slots.subList(0, last + 1).toList()
            if (lead != null && (lead and 0xFF) == 0x1E) {
                if (id[0].lo != null && lead == id[0].lo) { idleN++; stats.idle++; return }
                content += Block(Kind.MESSAGE, last + 1, part, msg = parseMessage(part.drop(1).map { it.lo }, true)); stats.messages++
                return
            }
            content += Block(Kind.MESSAGE, last + 1, part, msg = parseMessage(part.map { it.lo })); stats.messages++
        } else content += Block(Kind.BLOCK, 16, slots)
    }

    private fun end() {
        st = SEARCH; n = 0; short = null; sps = rate / BAUD
        if (blocks == 0) return
        onFrame?.invoke(Frame(cycle, frame, fiw, blocks, idleN, content, okB, tot, leads))
    }

    companion object {
        private const val BAUD = 1600.0
        /** The data's symbol rate: 4-level at 3200 baud, 6400 bps. */
        private const val DATA_BAUD = 3200.0
        /** The sync word as three pieces, first-sent bit at the top: 16 + 32 + 32 = 80 bits. */
        private const val SYNC_HI = 0x163B
        private const val SYNC_MID = 0x59390000
        private val SYNC_LO = 0xE9C4A6C6.toInt()
        /** Bit errors the sync word may carry and still be taken. */
        private const val SYNC_ERRS = 6
        /** Data symbols between the frame information word and the first block: 25 ms, as FLEX's sync 2. */
        private const val SYNC2_SYMS = 80
        /** A block: 160 ms, 512 symbols, 8 words in each of four phases. */
        private const val BLOCK_SYMS = 512
        /** A block counts as sent when this many of its 16 coded words (phases B and D) pass (noise passes about a
         *  quarter of words, so 10 of 16 by chance is about one in 600). A frame ends at the second short block in a
         *  row, or at [MAX_BLOCKS]; a single short block between good ones is counted as received with errors. */
        private const val BLOCK_MIN_OK = 10
        private const val MAX_BLOCKS = 16
        private const val SEARCH = 0; private const val FIW = 1; private const val SYNC2 = 2; private const val DATA = 3
        /** Each slot's phases: high bit, low bit (A and B for the even symbols, C and D for the odd ones). */
        private val PAIRS = arrayOf(intArrayOf(0, 1), intArrayOf(2, 3))
        private fun nibbleSum(d: Int) = ((d and 0xF) + ((d ushr 4) and 0xF) + ((d ushr 8) and 0xF) + ((d ushr 12) and 0xF) + ((d ushr 16) and 0xF) + ((d ushr 20) and 1)) and 0xF
        private fun hex6(v: Int?) = if (v == null) "------" else "%06X".format(v)
        private fun hex2(v: Int) = "%02X".format(v)
        /** The tags of the words that carry one data byte in their low 8 bits. */
        private val BYTE_TAGS = intArrayOf(0x00F5, 0x08F4, 0x0806)

        /**
         * A header block's first word: low byte DC (DF opening the cycle), bits 15-20 clear; bit 13 set when a message
         * follows, and then its length in words is 17 less bits 8-12 (0x2E: 3 words, 0x2C: 5, 0x2A: 7, 0x28: 9, 0x26: 11,
         * 0x2F: 2). Null for any other word.
         */
        fun headerWord(w: Int?): Header? {
            if (w == null || (w ushr 15) != 0) return null
            val lo = w and 0xFF
            if (lo != 0xDC && lo != 0xDF) return null
            val f = (w ushr 8) and 0x7F
            return Header(if (f and 0x20 != 0) 17 - (f and 0x1F) else 0, lo == 0xDF)
        }
        /** A message's words laid out as IDs, control word, data bytes, other words and its last word (see [Message]). */
        fun parseMessage(words: List<Int?>, short: Boolean = false): Message {
            fun isByte(w: Int?) = w != null && (w ushr 8) in BYTE_TAGS
            fun isControl(w: Int?) = w != null && w < 0x2000 && ((w ushr 8) and 3) == 3
            val ids = ArrayList<Int>(); var control: Control? = null; val bytes = ArrayList<Int>(); val extra = ArrayList<Int?>()
            // a long frame's message closes with an ID; a short frame's runs to its data bytes
            val end = if (short) words.size else words.size - 1
            var i = 0
            while (i < end && !isControl(words[i]) && !isByte(words[i])) { words[i]?.let { ids += it }; i++ }
            if (i < end && isControl(words[i])) {
                val w = words[i]!!; val code = (w ushr 8) and 0x1F
                control = Control(code, w and 0xFF, code == ((0x0B - 4 * ids.size) and 0x1F))
                i++
            }
            while (i < end && isByte(words[i])) { bytes += words[i]!! and 0xFF; i++ }
            while (i < end) { extra += words[i]; i++ }
            val last = if (!short && words.size > 1) words[words.size - 1] else null
            return Message(words, ids, control, bytes, extra, last)
        }
        /** A message's fields for a detail panel: what its layout gives, then every word as received. */
        fun messageFields(b: Block): List<MeshField> {
            val m = b.msg; val out = ArrayList<MeshField>()
            if (m != null) {
                if (m.ids.isNotEmpty()) out += MeshField("IDS", m.ids.joinToString(" ") { hex6(it) })
                m.control?.let { c -> out += MeshField("CONTROL", "${hex2(c.code)}:${hex2(c.value)} (code, value)" + if (c.idsMatch) "" else " · its ID count does not match") }
                if (m.bytes.isNotEmpty()) out += MeshField("TYPE", hex2(m.bytes[0]))
                if (m.bytes.size > 1) out += MeshField("DEVICE BYTE", hex2(m.bytes[1]))
                if (m.bytes.size > 2) out += MeshField("DATA", m.bytes.drop(2).joinToString(" ") { hex2(it) })
                if (m.extra.isNotEmpty()) out += MeshField("OTHER WORDS", m.extra.joinToString(" ") { hex6(it) })
                if (m.last != null) out += MeshField("ROUTE WORD", hex6(m.last))
            }
            out += MeshField("WORDS", b.slots.joinToString(" ") { slotText(it) })
            return out
        }
        /** A parsed message in one line. */
        fun messageText(m: Message): String {
            val parts = ArrayList<String>()
            if (m.ids.isNotEmpty()) parts += "IDs " + m.ids.joinToString(" ") { hex6(it) }
            m.control?.let { c -> parts += "control ${hex2(c.code)}:${hex2(c.value)}" + if (c.idsMatch) "" else " (ID count does not match)" }
            if (m.bytes.isNotEmpty()) parts += "type " + hex2(m.bytes[0])
            if (m.bytes.size > 1) parts += "device " + hex2(m.bytes[1])
            if (m.bytes.size > 2) parts += "data " + m.bytes.drop(2).joinToString(" ") { hex2(it) }
            if (m.extra.isNotEmpty()) parts += "then " + m.extra.joinToString(" ") { hex6(it) }
            if (m.last != null) parts += "route " + hex6(m.last)
            return parts.joinToString(" · ")
        }

        fun where(f: Frame): String = "C${f.cycle}F" + f.frame.toString().padStart(3, '0')
        /** A slot as text: its data word, and its high bits after a slash. */
        fun slotText(x: Slot): String = hex6(x.lo) + "/" + "%08X".format(x.hi)
        /** The frame's first lead word as text. */
        fun lead(f: Frame): String = hex6(f.leads.firstOrNull())
        /** What the frame carried, in a few words: idle, or its header and message. */
        fun summary(f: Frame): String {
            if (f.content.isEmpty()) return "idle · lead ${lead(f)} · ${f.blocks} block${if (f.blocks == 1) "" else "s"}"
            return f.content.joinToString(" · ") { b ->
                when (b.kind) {
                    Kind.HEADER -> "header" + (if (b.declared != null) (if (b.declared != 0) " (${b.declared}-word message)" else " (no message)") else "") +
                        (if (b.cycleStart) ", cycle start" else "")
                    Kind.MESSAGE -> "message of ${b.changed} word${if (b.changed == 1) "" else "s"}"
                    Kind.BLOCK -> "block"
                }
            } + " · ${f.blocks} blocks"
        }
        fun line(f: Frame): String {
            val msg = f.content.filter { it.kind != Kind.HEADER }.joinToString(" | ") { b -> b.msg?.let { messageText(it) } ?: b.slots.joinToString(" ") { slotText(it) } }
            return "FLEXNET ${where(f)} ${summary(f)}" + if (msg.isNotEmpty()) " · $msg" else ""
        }
    }
}

/**
 * The FlexNet hunter: a peak-held spectrum of the span finds the carriers inside 939.5-941.25 MHz, and each of the
 * strongest gets its own narrow channel receiver ([PagerChannelRx]) and FlexNet decoder. A carrier that shows no
 * FlexNet sync in [TRIAL_MS] gives its receiver up (other services share the band), and image copies of a stronger
 * carrier (see [PagerEngine.imageOf]) are skipped. Runs on the DSP thread, from [MetersProcessor].
 */
class FlexnetHunter {
    /** Where the radio is tuned. */
    var centerHz = 0L
    /** Each frame a base station sent, with its carrier frequency and level over the span's noise. */
    var onFrame: ((Long, FlexnetDecoder.Frame, Float) -> Unit)? = null
    /** The clock (tests replay recordings faster than real time). */
    var clock: () -> Long = { System.currentTimeMillis() }

    private class Slot(var hz: Long, val since: Long) {
        @Volatile var lastSync = 0L
        lateinit var rx: PagerChannelRx
        var dec: FlexnetDecoder? = null
    }
    private var center = 0L; private var rate = 0; private var started = 0L; private var lastManage = 0L
    private var peak = FloatArray(0)
    private val slots = ArrayList<Slot>()
    private val tried = HashMap<Long, Long>()
    private val re = FloatArray(1024); private val im = FloatArray(1024)
    private val hann = FloatArray(1024) { (0.5 - 0.5 * kotlin.math.cos(2 * PI * it / 1023)).toFloat() }
    private var dcI = 0f; private var dcQ = 0f
    private var iq = FloatArray(0); private var qq = FloatArray(0)
    private var levels = emptyMap<Long, Float>()
    /** The survey's level for the carrier nearest [hz] (within a channel), 0 when none is listed. */
    private fun levelNear(hz: Long): Float = levels.entries.filter { abs(it.key - hz) < 12_500 }.minByOrNull { abs(it.key - hz) }?.value ?: 0f
    /** The receivers now: frequency and when each last synced (tests). */
    val receivers: List<Pair<Long, Long>> get() = slots.map { it.hz to it.lastSync }

    fun onIq(buf: ByteArray, len: Int, rate: Int) {
        val t = clock()
        if (centerHz != center || rate != this.rate) {
            center = centerHz; this.rate = rate; started = t; slots.clear(); tried.clear(); peak = FloatArray(0)
        }
        if (!covers(center, rate)) return
        val n = len / 2
        if (n == 0) return
        var si = 0.0; var sq = 0.0
        for (k in 0 until n) { si += (buf[2 * k].toInt() and 0xff) - 127.4f; sq += (buf[2 * k + 1].toInt() and 0xff) - 127.4f }
        dcI += ((si / n).toFloat() - dcI) * 0.3f; dcQ += ((sq / n).toFloat() - dcQ) * 0.3f
        if (iq.size < n) { iq = FloatArray(n); qq = FloatArray(n) }
        for (k in 0 until n) { iq[k] = (buf[2 * k].toInt() and 0xff) - 127.4f - dcI; qq[k] = (buf[2 * k + 1].toInt() and 0xff) - 127.4f - dcQ }
        scan(n)
        for (s in slots) { s.rx.configure(center, rate); s.rx.process(iq, qq, n) }
        if (t - started > 1500 && t - lastManage > 500) { lastManage = t; manage(t) }
    }

    private fun scan(n: Int) {
        if (peak.size != 1024) peak = FloatArray(1024) { -200f }
        var start = 0
        while (start + 1024 <= n) {
            for (k in 0 until 1024) { re[k] = iq[start + k] * hann[k]; im[k] = qq[start + k] * hann[k] }
            Dsp.fft(re, im)
            for (k in 0 until 1024) {
                val s = (k + 512) % 1024
                val db = (10.0 * ln(re[s] * re[s] + im[s] * im[s] + 1e-9) / ln(10.0)).toFloat()
                peak[k] = if (db > peak[k]) db else peak[k] - 0.02f
            }
            start += 8192
        }
    }

    /** The carriers in FlexNet's band, strongest first, image copies marked. */
    internal fun carriers(): List<PagerEngine.Carrier> {
        val n = peak.size
        if (n == 0) return emptyList()
        val floor = peak.copyOf().also { it.sort() }[n / 2]
        val bin = rate.toDouble() / n
        val reach = max(1, (10_000 / bin).toInt())
        val out = ArrayList<PagerEngine.Carrier>()
        for (k in 0 until n) {
            val hz = center + (k - n / 2) * bin; val p = peak[k]
            if (hz < LO || hz > HI || abs(k - n / 2) < 2 || p < floor + SURVEY_DB) continue
            var top = true
            for (j in max(0, k - reach)..minOf(n - 1, k + reach)) if (peak[j] > p || (peak[j] == p && j < k)) { top = false; break }
            if (!top) continue
            // the middle of the carrier's band (its edges 15 dB down): a 4-level carrier is two humps, and the
            // stronger one is not its center
            var lo = k; var hi = k
            while (lo > 0 && k - lo < 2 * reach && peak[lo - 1] > p - 15) lo--
            while (hi < n - 1 && hi - k < 2 * reach && peak[hi + 1] > p - 15) hi++
            out += PagerEngine.Carrier(((center + ((lo + hi) / 2.0 - n / 2) * bin) / 625).roundToLong() * 625, p - floor)
        }
        val ranked = out.sortedByDescending { it.db }
        for (c in ranked) c.image = PagerEngine.imageOf(c, ranked, rate)
        return ranked
    }

    private fun manage(t: Long) {
        val list = carriers()
        levels = list.associate { it.hz to it.db }
        // a receiver that never synced in its trial gives way
        slots.removeAll { s ->
            val gone = (s.lastSync == 0L && t - s.since > TRIAL_MS) || (s.lastSync > 0 && t - s.lastSync > RETRY_MS)
            if (gone) tried[s.hz] = t
            gone
        }
        for (c in list) {
            if (slots.size >= SLOTS) break
            // one 12.5 kHz channel holds one carrier (a 4-level carrier can show two humps)
            if (c.image != null || slots.any { abs(it.hz - c.hz) < 12_500 }) continue
            val w = tried[c.hz]
            if (w != null && t - w < RETRY_MS) continue
            slots += slot(c.hz, t)
        }
    }

    private fun slot(hz: Long, t: Long): Slot {
        val s = Slot(hz, t)
        val quiet = object : PagerSink { override fun onPage(p: PagerPage) {} }
        s.rx = PagerChannelRx(hz, quiet, { r ->
            val dec = FlexnetDecoder(r)
            dec.onSync = { s.lastSync = clock() }
            dec.onFrame = { f ->
                onFrame?.invoke(((s.hz + dec.offsetHz) / 1250).roundToLong() * 1250, f, levelNear(s.hz))
                // the survey's estimate can sit on one of a 4-level carrier's humps: between frames the receiver moves
                // onto the carrier its decoder measured (its filters and decoder carry on, the decoder's offset moved the same)
                val off = dec.offsetHz
                if (abs(off) > 1500) { val to = ((s.hz + off) / 625).roundToLong() * 625; dec.retuned((to - s.hz).toDouble()); s.hz = to; s.rx.retune(to) }
            }
            s.dec = dec
            listOf(dec)
        }, 13_000.0)
        s.rx.configure(center, rate)
        return s
    }

    companion object {
        /** FlexNet's outbound band. */
        const val LO = 939_500_000L
        const val HI = 941_250_000L
        /** Spans wider than this skip FlexNet: a narrow receiver at the wide rate costs more than the Meters app can spare. */
        const val MAX_RATE = 5_000_000
        private const val SLOTS = 3
        /** A carrier gets this long to show a FlexNet sync, and is left alone this long after one that never did. */
        private const val TRIAL_MS = 15_000L
        private const val RETRY_MS = 90_000L
        private const val SURVEY_DB = 8f

        /** Whether the span holds FlexNet's band at a rate it can follow. */
        fun covers(centerHz: Long, rate: Int): Boolean =
            rate <= MAX_RATE && centerHz - rate * 0.45 < HI && centerHz + rate * 0.45 > LO
    }
}
