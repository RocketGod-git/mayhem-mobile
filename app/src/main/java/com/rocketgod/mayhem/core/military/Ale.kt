package com.rocketgod.mayhem.core.military

/*
 * 2G ALE (MIL-STD-188-141, Appendix A): the words, their coding, and calls put together from them. Our own
 * implementation from the published format, no UI and no DSP. Twin of web dsp/military/ale.ts.
 *
 * Air format. Eight tones, 750 to 2500 Hz in 250 Hz steps, one every 8 ms (125 baud), three bits a tone, Gray coded
 * (750 Hz 000, 1000 001, 1250 011, 1500 010, 1750 110, 2000 111, 2250 101, 2500 100). A word is 24 bits: a 3-bit
 * preamble (DATA 0, THRU 1, TO 2, TWAS 3, FROM 4, TIS 5, CMD 6, REP 7) and three 7-bit characters. Each 12-bit half is
 * coded with the extended Golay (24,12) code (generator 0xAE3, the overall parity in the lowest bit); the second
 * half's 12 check bits are sent inverted. The two codewords are interleaved bit by bit (A first, most significant bit
 * first), a stuff bit follows (49 bits), and the 49 bits are sent three times running: 147 bits, 49 tones, 392 ms.
 * The receiver votes each bit over its three copies and corrects up to three errors in each half.
 *
 * Calls. An address is one word (TO, TIS, TWAS, FROM, THRU) and up to four more continuing it (DATA, REP, DATA...), three
 * characters each, '@' filling the last. A scanning call repeats TO <them> for seconds; the call ends with TIS <me>
 * (accepting calls) or TWAS <me> (not). A sounding is TIS or TWAS alone. CMD starts a command or, in printable
 * characters, a short text message (AMD) continued in DATA and REP words. Words protected (link protection) or damaged
 * beyond repair are kept and counted as unreadable, never dropped silently.
 */

const val ALE_BAUD = 125
/** The tones (Hz above the suppressed carrier), lowest first. */
val ALE_TONES = intArrayOf(750, 1000, 1250, 1500, 1750, 2000, 2250, 2500)
/** The tribit each tone carries (Gray coded), and the tone for each tribit. */
val ALE_TONE_BITS = intArrayOf(0, 1, 3, 2, 6, 7, 5, 4)
val ALE_BITS_TONE = IntArray(8).also { a -> for (i in 0 until 8) a[ALE_TONE_BITS[i]] = i }
/** The middle of the tones above the carrier: a USB channel's ALE energy is centered here (Hz). */
const val ALE_MID_HZ = 1_625
/** Bits in one copy of a coded word (48 and the stuff bit), symbols in a whole word (three copies). */
const val ALE_COPY_BITS = 49
const val ALE_WORD_SYMS = 49
/** One word on the air (ms): 49 tones of 8 ms. A word's time is when it ended. */
const val ALE_WORD_MS = 392.0

enum class AlePre { DATA, THRU, TO, TWAS, FROM, TIS, CMD, REP }
val ALE_PRE: List<AlePre> = AlePre.entries
fun alePreCode(p: AlePre): Int = p.ordinal

// ---- Golay (24,12)
private const val GOLAY_G = 0xAE3
/** The 12 check bits of a 12-bit word: the (23,12) remainder and the overall parity. */
private fun checkBits(d: Int): Int {
    var r = d shl 11
    for (i in 22 downTo 11) if ((r shr i) and 1 != 0) r = r xor (GOLAY_G shl (i - 11))
    val c = r and 0x7ff
    return (c shl 1) or ((Integer.bitCount(d) + Integer.bitCount(c)) and 1)
}
private val CHECK = IntArray(4096) { checkBits(it) }
/** Syndrome to error pattern (weight 0 to 3), -1 for a syndrome no such pattern makes (four errors: detected). */
private val SYN = IntArray(4096) { -1 }.also { s ->
    fun syn(e: Int) = (e and 0xfff) xor CHECK[e ushr 12]
    s[0] = 0
    for (a in 0 until 24) {
        s[syn(1 shl a)] = 1 shl a
        for (b in a + 1 until 24) {
            s[syn((1 shl a) or (1 shl b))] = (1 shl a) or (1 shl b)
            for (c in b + 1 until 24) { val e = (1 shl a) or (1 shl b) or (1 shl c); s[syn(e)] = e }
        }
    }
}
/** A 12-bit word coded: data in the top 12 bits, check bits below. */
fun golayEncode(d: Int): Int = ((d and 0xfff) shl 12) or CHECK[d and 0xfff]
data class GolayOut(val data: Int, val errors: Int)
/** A 24-bit codeword corrected: the data and how many bits were wrong (4: too many to correct, data as received). */
fun golayDecode(c: Int): GolayOut {
    val e = SYN[(c and 0xfff) xor CHECK[(c ushr 12) and 0xfff]]
    if (e < 0) return GolayOut((c ushr 12) and 0xfff, 4)
    return GolayOut(((c xor e) ushr 12) and 0xfff, Integer.bitCount(e))
}

// ---- words
/** A word from its preamble and three characters (7-bit codes). */
fun aleWord(pre: AlePre, text: String): Int {
    fun c(i: Int): Int = (if (i < text.length && text[i].code != 0) text[i].code else 0x40) and 0x7f
    return (alePreCode(pre) shl 21) or (c(0) shl 14) or (c(1) shl 7) or c(2)
}
/** One copy of a word on the air: the two codewords interleaved, A first, and the stuff bit (49 bits). */
fun aleCopyBits(word: Int, stuff: Int = 0): IntArray {
    val a = golayEncode(word ushr 12); val b = golayEncode(word and 0xfff) xor 0xfff
    val out = IntArray(49); var k = 0
    for (i in 23 downTo 0) { out[k++] = (a ushr i) and 1; out[k++] = (b ushr i) and 1 }
    out[48] = stuff and 1
    return out
}
/** A word's 49 tones (indexes into [ALE_TONES]): three copies, three bits a tone, first bit most significant. */
fun aleWordTones(word: Int): IntArray {
    val one = aleCopyBits(word); val bits = one + one + one
    return IntArray(49) { i -> ALE_BITS_TONE[(bits[3 * i] shl 2) or (bits[3 * i + 1] shl 1) or bits[3 * i + 2]] }
}

/** A word read back: the 24 bits, the copies that disagreed (of 48) and the bits corrected (the worse half). */
data class AleRead(val word: Int, val bad: Int, val errors: Int)
/** The last 147 bits (three copies, oldest first) voted and corrected. [bits] is read from [at] on, wrapping at its length. */
fun aleReadBits(bits: ByteArray, at: Int = 0): AleRead {
    val l = bits.size
    fun g(i: Int) = bits[(at + i) % l].toInt()
    var a = 0; var b = 0; var bad = 0
    for (i in 0 until 48) {
        val s = g(i) + g(i + ALE_COPY_BITS) + g(i + 2 * ALE_COPY_BITS)
        if (s == 1 || s == 2) bad++
        val v = if (s >= 2) 1 else 0
        if (i and 1 != 0) b = (b shl 1) or v else a = (a shl 1) or v
    }
    val da = golayDecode(a); val db = golayDecode(b xor 0xfff)
    return AleRead((da.data shl 12) or db.data, bad, maxOf(da.errors, db.errors))
}

data class AleFields(val pre: AlePre, val codes: IntArray, val text: String)
/** The preamble and the three characters of a word. */
fun aleFields(word: Int): AleFields {
    val codes = intArrayOf((word ushr 14) and 0x7f, (word ushr 7) and 0x7f, word and 0x7f)
    return AleFields(ALE_PRE[(word ushr 21) and 7], codes, String(CharArray(3) { codes[it].toChar() }))
}
/** The address characters (the basic 38: A to Z, 0 to 9, @ and ?). */
fun aleBasic(c: Int): Boolean = c in 0x41..0x5a || c in 0x30..0x39 || c == 0x40 || c == 0x3f
/** The message characters (the expanded 64: space to underscore). */
fun aleExpanded(c: Int): Boolean = c in 0x20..0x5f
/** Whether a word's characters are what its preamble carries: an address in the basic 38, DATA and REP in the
 *  expanded 64, a CMD anything (commands are binary). */
fun aleReadable(word: Int): Boolean {
    val f = aleFields(word)
    if (f.pre == AlePre.CMD) return true
    if (f.pre == AlePre.DATA || f.pre == AlePre.REP) return f.codes.all { aleExpanded(it) }
    return f.codes.all { aleBasic(it) }
}

/** The words of an address after its first word's preamble: TO ABC, DATA DEF, REP GHI... ('@' fills the end). */
fun aleAddressWords(first: AlePre, addr: String): List<Int> {
    val s = addr.uppercase(); val n = maxOf(1, (s.length + 2) / 3)
    return (0 until n).map { i -> aleWord(if (i == 0) first else if (i % 2 == 1) AlePre.DATA else AlePre.REP, s.substring(minOf(s.length, 3 * i), minOf(s.length, 3 * i + 3)).padEnd(3, '@')) }
}

// ---- calls
/** A word as the receiver hands it on: when, and whether it read clean. */
data class AleWordIn(val ms: Double, val word: Int, val ok: Boolean, val bad: Int = 0, val errors: Int = 0)
data class AleCall(
    val id: Int, var hz: Long, var startMs: Double, var endMs: Double, var live: Boolean,
    /** The stations called (TO), the calling station (TIS or TWAS, or FROM) and how it signed ("", TIS, TWAS, FROM). */
    val to: MutableList<String>, var from: String, var sign: String,
    /** A net or relay named in THRU. */
    var thru: String,
    /** Text messages (AMD) and other commands (their codes in hex, as nothing more is known of them here). */
    val msgs: MutableList<String>, val cmds: MutableList<String>,
    /** Words read clean, and words that were protected or too damaged to read. */
    var words: Int, var unreadable: Int,
) {
    fun copyDeep(): AleCall = copy(to = to.toMutableList(), msgs = msgs.toMutableList(), cmds = cmds.toMutableList())
}
/** What a call was: a call to someone, a sounding (a station announcing itself), or only unreadable words. */
fun aleKind(c: AleCall): String = when {
    c.to.isNotEmpty() -> "CALL"
    c.from.isNotEmpty() -> "SOUNDING"
    c.msgs.isNotEmpty() -> "MESSAGE"
    else -> "UNREADABLE"
}
private fun trimFill(s: String) = s.trimEnd('@').trimStart('@')
private fun printable(codes: List<Int>) = codes.all { aleExpanded(it) }
private fun hex(codes: List<Int>) = codes.joinToString("") { "%02X".format(it) }

/**
 * Puts one channel's words together into calls. Words come in order; [end] closes the call (the burst is over).
 * A new call starts when a TO follows a TIS or TWAS (the next station's call on the same channel).
 */
class AleAssembler(var hz: Long, private val done: (AleCall) -> Unit, private val nextId: () -> Int) {
    var call: AleCall? = null; private set
    private class Sec(val pre: AlePre, var text: String, val codes: MutableList<Int>)
    private var sec: Sec? = null

    fun push(w: AleWordIn) {
        if (!w.ok) { open(w.ms).unreadable++; close(); call!!.endMs = w.ms; return }
        val f = aleFields(w.word)
        // a TO after the caller signed (TIS or TWAS) is the next call on the channel
        val c0 = call
        if (f.pre == AlePre.TO && c0 != null && ((c0.sign.isNotEmpty() && c0.sign != "FROM") || sec?.pre == AlePre.TIS || sec?.pre == AlePre.TWAS)) end(w.ms)
        val c = open(w.ms)
        c.words++; c.endMs = w.ms
        if (f.pre == AlePre.DATA || f.pre == AlePre.REP) {
            val s = sec
            if (s != null) { s.text += f.text; s.codes.addAll(f.codes.toList()) }
            else if (printable(f.codes.toList())) sec = Sec(AlePre.CMD, f.text, f.codes.toMutableList())
            else c.unreadable++
            return
        }
        close()
        sec = Sec(f.pre, f.text, f.codes.toMutableList())
    }
    /** The address or message being read now goes into the call. */
    private fun close() {
        val s = sec; val c = call; sec = null
        if (s == null || c == null) return
        val a = trimFill(s.text)
        when (s.pre) {
            AlePre.TO -> if (a.isNotEmpty() && a !in c.to) c.to.add(a)
            AlePre.TIS, AlePre.TWAS -> { c.from = a; c.sign = s.pre.name }
            AlePre.FROM -> if (c.from.isEmpty()) { c.from = a; c.sign = "FROM" }
            AlePre.THRU -> c.thru = a
            AlePre.CMD -> {
                if (printable(s.codes)) { val t = s.text.trimEnd(); if (t.isNotEmpty() && t !in c.msgs) c.msgs.add(t) }
                else { val h = hex(s.codes); if (h !in c.cmds) c.cmds.add(h) }
            }
            else -> {}
        }
    }
    private fun open(ms: Double): AleCall = call ?: AleCall(nextId(), hz, ms - ALE_WORD_MS, ms, true, ArrayList(), "", "", "", ArrayList(), ArrayList(), 0, 0).also { call = it }
    /** The burst ended: the call is finished. */
    fun end(ms: Double? = null) {
        close()
        val c = call ?: return; call = null
        c.live = false; if (ms != null && ms > c.endMs && c.words == 0 && c.unreadable == 0) c.endMs = ms
        done(c)
    }
    /** The call being read now, its address so far included (for the live list). */
    fun peek(): AleCall? {
        val c = (call ?: return null).copyDeep()
        val s = sec
        if (s != null) { val a = trimFill(s.text); if (s.pre == AlePre.TO && a.isNotEmpty() && a !in c.to) c.to.add(a) else if ((s.pre == AlePre.TIS || s.pre == AlePre.TWAS) && a.isNotEmpty()) { c.from = a; c.sign = s.pre.name } }
        return c
    }
}
