package com.rocketgod.mayhem.core.military

import com.rocketgod.mayhem.core.Dsp
import com.rocketgod.mayhem.core.IqProcessor
import com.rocketgod.mayhem.core.hamplus.quietQuarter
import com.rocketgod.mayhem.core.trains.Ddc
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * The ALE receiver: finds 2G ALE bursts anywhere in an HF span and reads them. Twin of web dsp/military/ale-rx.ts.
 *
 * Finding. The span's spectrum (about 300 Hz a bin) is averaged over the last second or so. An ALE burst fills a band
 * 1.75 kHz wide (its eight tones) on whatever USB channel it is on, so any 2 kHz stretch standing 6 dB over the span's
 * noise and not one steady line gets a reader, wherever it is: no fixed channel list.
 *
 * Reading ([AleDemod]). The stretch is brought down to 8 kHz complex baseband. The tone comb's exact place is found on a
 * fine spectrum (2 Hz a bin), the eight tones are measured with sliding DFTs one symbol long, and sixteen symbol clocks
 * a sixteenth of a symbol apart each read a tone at their instant. Every clock tries the last 147 bits as a word (vote,
 * Golay); the first to read a clean word sets the timing, and from then on a word is read every 49 symbols. A reader
 * that reads nothing for a few seconds is let go, and that frequency is left alone a while.
 */

/** The reader's sample rate (Hz). */
const val ALE_FS = 8_000
/** A word opens a reader's lock with at most this many split votes (of 48) and bits corrected a half; a clean word's
 *  characters must also be what its preamble carries. A word with no more split votes than [ALE_LOCK_BAD_RAW] locks
 *  whatever its characters (link protection scrambles them). */
const val ALE_LOCK_BAD = 12
const val ALE_LOCK_ERR = 3
const val ALE_LOCK_BAD_RAW = 5
/** Locked, a word reads with up to this many split votes; two in a row past it end the burst. */
const val ALE_KEEP_BAD = 22
/** A reader that has read nothing for this long is let go, and its frequency left alone this long (ms). */
const val ALE_IDLE_MS = 4_000.0
const val ALE_HOLD_MS = 15_000.0
/** How far either side of the guess the tone comb is looked for (Hz). */
const val ALE_SEARCH_HZ = 700.0
/** A stretch this many times the noise (6 dB) is a candidate. */
const val ALE_DETECT = 4.0
/** Readers at once, at most and to start with; the measured cost moves it between 1 and the top. */
const val ALE_CAP_MAX = 8
/** Time budget for the readers, ms of processing a second of signal. */
private const val ALE_BUDGET_MS = 300.0
private const val PHASES = 16
private const val FINE_N = 4096

/** One word as read, with where and when. */
data class AleWordRec(val ms: Double, val hz: Long, val word: Int, val ok: Boolean, val bad: Int, val errors: Int)
/** A word as the reader hands it on (reader ms). */
data class AleDemodWord(val word: Int, val bad: Int, val errors: Int, val ok: Boolean, val ms: Double)

private fun hannSym(n: Int) = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / (n - 1))).toFloat() }
private val FINE_WIN = hannSym(FINE_N)

/** Reads ALE from 8 kHz complex baseband whose middle is near the tones' middle. */
class AleDemod(val fs: Double, private val onWord: (AleDemodWord) -> Unit, private val onLost: (Double) -> Unit = {}) {
    /** The tone comb's offset from the baseband's middle (Hz), NaN until found. */
    var combHz = Double.NaN; private set
    private val L = max(8, (fs / ALE_BAUD).roundToInt()); private val T = fs / ALE_BAUD
    private var n = 0L
    private val ri = FloatArray(FINE_N); private val rq = FloatArray(FINE_N); private var rp = 0; private var filled = 0
    private var lastEst = -1e9
    private val wr = DoubleArray(8); private val wi = DoubleArray(8); private val pr = DoubleArray(8) { 1.0 }; private val pi = DoubleArray(8)
    private val yr = Array(8) { DoubleArray(L) }; private val yi = Array(8) { DoubleArray(L) }; private val sr = DoubleArray(8); private val si = DoubleArray(8); private var yp = 0
    private var sinceFull = 0
    private val next = DoubleArray(PHASES) { L + it * T / PHASES }
    private val bits = Array(PHASES) { ByteArray(147) }; private val bitN = IntArray(PHASES)
    /** The clock that holds the lock (-1 none), symbols until its next word, and words that failed running. */
    var lock = -1; private set
    private var due = 0; private var fails = 0
    /** When the last word was read (reader ms), -1 never. */
    var lastWordMs = -1.0; private set
    var words = 0; private set
    private class Cand(val p: Int, val sym: Int, val score: Int, val r: AleDemodWord, val from: Int, val end: Int)
    private var cand: Cand? = null

    /** Reader time (ms since it started). */
    val ms: Double get() = n * 1000.0 / fs

    /** The tone comb on the fine spectrum: the offset whose eight tone places hold the most power and the places just
     *  outside them the least (a comb one tone off still lines up seven). */
    fun estimate(): Double {
        val nn = FINE_N; val re = FloatArray(nn); val im = FloatArray(nn)
        for (i in 0 until nn) { val j = (rp + i) % nn; re[i] = ri[j] * FINE_WIN[i]; im[i] = rq[j] * FINE_WIN[i] }
        Dsp.fft(re, im)
        val bin = fs / nn; val p = DoubleArray(nn + 1)
        for (k in 0 until nn) { val kk = (k + nn / 2) % nn; p[kk + 1] = (re[k] * re[k] + im[k] * im[k]).toDouble() }
        for (k in 1..nn) p[k] += p[k - 1]
        // power within about 10 Hz of a frequency (Hz from the middle)
        val h = max(1, Math.round(10 / bin).toInt())
        fun near(hz: Double): Double { val c = Math.round(hz / bin).toInt() + nn / 2; val a = max(0, c - h); val b = min(nn, c + h + 1); return if (b > a) p[b] - p[a] else 0.0 }
        var best = 0.0; var bestS = Double.NEGATIVE_INFINITY
        var o = -ALE_SEARCH_HZ
        while (o <= ALE_SEARCH_HZ) {
            var s = 0.0; for (t in ALE_TONES) s += near(o + t - ALE_MID_HZ)
            s -= near(o + ALE_TONES[0] - 250 - ALE_MID_HZ) + near(o + ALE_TONES[7] + 250 - ALE_MID_HZ)
            if (s > bestS) { bestS = s; best = o }
            o += bin
        }
        return best
    }
    private fun setComb(hz: Double) {
        // the first time: the symbol clocks start now, with the sums one symbol in
        if (combHz.isNaN()) for (p in 0 until PHASES) { next[p] = n + L + p * T / PHASES; bitN[p] = 0 }
        combHz = hz
        for (k in 0 until 8) { val a = -2 * PI * (hz + ALE_TONES[k] - ALE_MID_HZ) / fs; wr[k] = cos(a); wi[k] = sin(a) }
    }

    fun push(xi: FloatArray, xq: FloatArray, count: Int) {
        for (i in 0 until count) {
            val a = xi[i].toDouble(); val b = xq[i].toDouble()
            ri[rp] = xi[i]; rq[rp] = xq[i]; rp = (rp + 1) % FINE_N; if (filled < FINE_N) filled++
            n++
            // the comb: found once a fine spectrum is full, and looked for again every second while nothing is locked
            if (filled >= FINE_N && lock < 0 && n - lastEst >= fs) { lastEst = n.toDouble(); setComb(estimate()) }
            if (combHz.isNaN()) continue
            // the eight sliding DFTs, one symbol long
            val y = yp
            for (k in 0 until 8) {
                val cr = pr[k]; val ci = pi[k]
                val vr = a * cr - b * ci; val vi = a * ci + b * cr
                sr[k] += vr - yr[k][y]; si[k] += vi - yi[k][y]
                yr[k][y] = vr; yi[k][y] = vi
                val nr = cr * wr[k] - ci * wi[k]; pi[k] = cr * wi[k] + ci * wr[k]; pr[k] = nr
            }
            yp = (y + 1) % L
            // now and then the sums are taken again from scratch, and the phasors set back to unit length
            if (++sinceFull >= 4096) {
                sinceFull = 0
                for (k in 0 until 8) {
                    var r = 0.0; var q = 0.0; for (j in 0 until L) { r += yr[k][j]; q += yi[k][j] }
                    sr[k] = r; si[k] = q; val m = 1 / sqrt(pr[k] * pr[k] + pi[k] * pi[k]); pr[k] *= m; pi[k] *= m
                }
            }
            // the symbol clocks whose instant this is
            for (p in 0 until PHASES) {
                if (n < next[p]) continue
                next[p] += T
                if (lock >= 0 && p != lock) continue
                symbol(p)
            }
        }
    }
    /** The tone now, as three bits onto clock [p]; then a word tried (searching) or read (locked). */
    private fun symbol(p: Int) {
        var best = 0; var bv = -1.0
        for (k in 0 until 8) { val v = sr[k] * sr[k] + si[k] * si[k]; if (v > bv) { bv = v; best = k } }
        val t = ALE_TONE_BITS[best]; val bs = bits[p]
        var at = bitN[p]
        bs[at % 147] = ((t shr 2) and 1).toByte(); bs[(at + 1) % 147] = ((t shr 1) and 1).toByte(); bs[(at + 2) % 147] = (t and 1).toByte()
        at += 3; bitN[p] = at
        if (at < 147) return
        val ms = this.ms; val sym = at / 3
        if (lock < 0) {
            val r = aleReadBits(bs, at % 147); val ok = aleReadable(r.word)
            // a candidate: clean enough, and for a word whose characters do not read (protected), no bit corrected at all
            if (r.errors <= ALE_LOCK_ERR && ((r.bad <= ALE_LOCK_BAD && ok) || (r.bad <= ALE_LOCK_BAD_RAW && r.errors == 0))) {
                val score = r.errors * 6 + r.bad + (if (ok) 0 else 10)
                val c = cand; val w = AleDemodWord(r.word, r.bad, r.errors, ok, ms)
                if (c == null) cand = Cand(p, sym, score, w, p, sym + ALE_WORD_SYMS - 1)
                else if (score < c.score) cand = Cand(p, sym, score, w, c.from, c.end)
            }
            // a run of the same word repeated reads clean at more than one place in it: the best place over a whole word wins
            val c = cand
            if (c != null && p == c.from && sym >= c.end) {
                cand = null
                lock = c.p; fails = 0; lastWordMs = c.r.ms; words++
                val k = bitN[c.p] / 3 - c.sym
                due = max(1, ALE_WORD_SYMS - k)
                onWord(c.r)
            }
            return
        }
        if (--due > 0) return
        due = ALE_WORD_SYMS
        val r = aleReadBits(bs, at % 147)
        if (r.bad <= ALE_KEEP_BAD && r.errors <= ALE_LOCK_ERR) {
            fails = 0; lastWordMs = ms; words++
            onWord(AleDemodWord(r.word, r.bad, r.errors, aleReadable(r.word), ms))
            return
        }
        if (++fails >= 2) { lock = -1; fails = 0; cand = null; bitN.fill(0); onLost(ms - 2 * ALE_WORD_SYMS * 1000.0 / ALE_BAUD) }
    }
}

/** A reader on a stretch of the span, as the screen shows it. */
data class AleReaderView(val hz: Long, val locked: Boolean, val words: Int)
data class AleStats(val readers: Int, val cap: Int, val costMs: Double)
/** The span's ALE as the screen shows it: calls being read now, the calls finished (newest first), the words read. */
data class AleSnap(
    val now: Double, val centerHz: Long, val rate: Int, val spanLo: Double, val spanHi: Double,
    val live: List<AleCall>, val calls: List<AleCall>, val words: List<AleWordRec>, val readers: List<AleReaderView>, val stats: AleStats,
)

/**
 * The span's ALE: candidates found on the averaged spectrum, a reader on each (as many as the device keeps up with),
 * words put together into calls, and the calls kept for the screen.
 */
class AleScanner(
    private val clock: () -> Double = { System.currentTimeMillis().toDouble() },
    private val perf: () -> Double = { System.nanoTime() / 1e6 },
) : IqProcessor {
    @Volatile var centerHz = 10_000_000L
    /** Calls finished, newest first (the screen's log), and every word read, newest first. */
    private val calls = ArrayList<AleCall>(); private val words = ArrayList<AleWordRec>()
    @Volatile var cap = ALE_CAP_MAX
    @Volatile var fixedCap = 0
    var costMs = 0.0; private set
    @Volatile var followClock = true
    private var rate = 0; private var nfft = 4096; private var avg = FloatArray(0); private var frames = 0
    private var fi = FloatArray(0); private var fq = FloatArray(0)
    private var samples = 0L; private var baseMs = 0.0; private var lastCenter = Long.MIN_VALUE; private var lastFrame = -1e9; private var lastPost = 0.0
    private class Reader(val offHz: Double, val ddc: Ddc, val startMs: Double) {
        lateinit var demod: AleDemod; lateinit var asm: AleAssembler
        var oi = FloatArray(0); var oq = FloatArray(0); var dialHz = 0L
    }
    private var readers = ArrayList<Reader>()
    private val hold = HashMap<Long, Double>()
    private var ids = 1
    private val lock = Any()
    private val _snap = MutableStateFlow<AleSnap?>(null)
    /** Published twice a second of signal. */
    val snap: StateFlow<AleSnap?> = _snap.asStateFlow()

    fun nowMs(): Double = baseMs + samples * 1000.0 / max(1, rate)

    override fun reset(rate: Int) { synchronized(lock) { resetLocked(rate) } }
    private fun resetLocked(rate: Int) {
        this.rate = rate; samples = 0; baseMs = clock()
        nfft = 1 shl max(12, min(16, ceil(kotlin.math.log2(rate / 300.0)).toInt()))
        avg = FloatArray(nfft); frames = 0; endAll(); hold.clear()
    }
    private fun endAll() { val now = nowMs(); for (r in readers) r.asm.end(now); readers = ArrayList() }
    fun clear() { synchronized(lock) { calls.clear(); words.clear() } }
    /** The span came back (or moved): the readers end and the average starts over. */
    fun restart() { synchronized(lock) { endAll(); avg.fill(0f); frames = 0; hold.clear(); lastCenter = centerHz } }

    override fun onIq(iq: ByteArray, len: Int, rate: Int) { synchronized(lock) { onIqLocked(iq, len, rate) } }
    private fun onIqLocked(iq: ByteArray, len: Int, rate: Int) {
        if (rate != this.rate) resetLocked(rate)
        val center = centerHz
        if (center != lastCenter) { lastCenter = center; endAll(); avg.fill(0f); frames = 0; hold.clear() }
        val n = len / 2
        if (fi.size < n) { fi = FloatArray(n); fq = FloatArray(n) }
        for (k in 0 until n) { fi[k] = (iq[2 * k].toInt() and 0xff) - 127.5f; fq[k] = (iq[2 * k + 1].toInt() and 0xff) - 127.5f }
        val t0 = perf()
        if (followClock && abs(nowMs() - clock()) > 3_000) baseMs = clock() - samples * 1000.0 / rate
        // a spectrum frame every 50 ms of signal (a frame is shorter than a tone: the average over many shows the burst)
        val nn = nfft; val startMs = nowMs()
        var off = 0
        while (off + nn <= n) {
            val ms = startMs + off * 1000.0 / rate
            if (ms - lastFrame >= 50) { lastFrame = ms; frame(off, ms) }
            off += nn
        }
        for (r in readers) {
            val m = r.ddc.maxOut(n)
            if (r.oi.size < m) { r.oi = FloatArray(m); r.oq = FloatArray(m) }
            val k = r.ddc.push(fi, fq, n, r.oi, r.oq)
            r.demod.push(r.oi, r.oq, k)
        }
        samples += n
        val now = nowMs()
        // readers that read nothing are let go
        val keep = ArrayList<Reader>()
        for (r in readers) {
            val idle = if (r.demod.lastWordMs < 0) now - r.startMs else if (r.demod.lock >= 0) 0.0 else now - (r.startMs + r.demod.lastWordMs)
            if (idle < ALE_IDLE_MS) { keep.add(r); continue }
            r.asm.end(now)
            hold[Math.round(r.offHz / 500)] = now + (if (r.demod.words > 0) 2_000.0 else ALE_HOLD_MS)
        }
        readers = keep
        // what the readers cost: the cap follows it
        val spent = perf() - t0; val sec = n.toDouble() / rate
        if (readers.isNotEmpty() && sec > 0) {
            costMs = 0.9 * costMs + 0.1 * (spent / sec / readers.size)
            if (fixedCap == 0 && costMs > 0) cap = max(1, min(ALE_CAP_MAX, floor(ALE_BUDGET_MS / costMs).toInt()))
        }
        if (fixedCap > 0) cap = fixedCap
        if (now - lastPost >= 500) { lastPost = now; _snap.value = snapshotLocked(now) }
    }

    /** One spectrum frame into the average, and new candidates from it. */
    private fun frame(off: Int, ms: Double) {
        val nn = nfft; val re = FloatArray(nn); val im = FloatArray(nn)
        for (k in 0 until nn) { val w = (0.5 - 0.5 * cos(2 * PI * k / nn)).toFloat(); re[k] = fi[off + k] * w; im[k] = fq[off + k] * w }
        Dsp.fft(re, im)
        val a = if (frames < 10) 1f / (frames + 1) else 0.1f
        for (k in 0 until nn) { val kk = (k + nn / 2) % nn; avg[kk] += a * (re[k] * re[k] + im[k] * im[k] - avg[kk]) }
        frames++
        if (frames < 12) return
        detect(ms)
    }
    private class CandK(var k: Int, var v: Double)
    private fun detect(ms: Double) {
        val nn = nfft; val bin = rate.toDouble() / nn; val p = avg
        val w = max(3, Math.round(1_750 / bin).toInt()); val half = rate * 0.44
        val lo = max(1, ceil(nn / 2 - half / bin).toInt()); val hi = min(nn - w - 1, floor(nn / 2 + half / bin).toInt() - w)
        if (hi <= lo) return
        val noise = quietQuarter(p.copyOfRange(lo, hi), hi - lo).toDouble().let { if (it == 0.0) 1e-12 else it }
        // the running mean of w bins, and its strongest stretches 3 kHz apart
        val cand = ArrayList<CandK>()
        var s = 0.0; for (k in lo until lo + w) s += p[k]
        val means = DoubleArray(nn)
        for (k in lo until hi) { means[k] = s / w; s += p[k + w] - p[k] }
        val sep = max(1, Math.round(3_000 / bin).toInt())
        for (k in lo + 1 until hi - 1) {
            val v = means[k]
            if (v < ALE_DETECT * noise || v < means[k - 1] || v < means[k + 1]) continue
            // one steady line is not a burst: no bin holds most of the stretch's power
            var mx = 0.0; for (j in k until k + w) mx = max(mx, p[j].toDouble())
            if (mx > 0.6 * v * w) continue
            val c = cand.firstOrNull { abs(it.k - k) < sep }
            if (c != null) { if (v > c.v) { c.k = k; c.v = v } } else cand.add(CandK(k, v))
        }
        cand.sortByDescending { it.v }
        for (c in cand) {
            if (readers.size >= cap) break
            // the stretch's middle: the centroid of its power over the noise, a little wider than the window
            var sw = 0.0; var sk = 0.0
            for (j in max(lo, c.k - (w shr 1)) until min(hi + w, c.k + w + (w shr 1))) { val v = max(0.0, p[j] - 2 * noise); sw += v; sk += v * j }
            val offHz = ((if (sw > 0) sk / sw else c.k + w / 2.0) + 0.5 - nn / 2) * bin
            if (abs(offHz) < 3_000) continue // the receiver's own DC
            if (readers.any { r -> abs(r.offHz + (if (r.demod.combHz.isNaN()) Double.NaN else r.demod.combHz) - offHz) < 2_000 || abs(r.offHz - offHz) < 2_000 }) continue
            val hk = Math.round(offHz / 500); val until = hold[hk] ?: 0.0
            if (ms < until) continue
            start(offHz, ms)
        }
        hold.entries.removeAll { it.value < ms }
    }
    /** A reader on a stretch [offHz] from the center (its middle). */
    fun start(offHz: Double, ms: Double) {
        val ddc = Ddc(1_400.0, ALE_FS.toDouble(), 63); ddc.reset(rate.toDouble()); ddc.offsetHz = offHz
        val r = Reader(offHz, ddc, ms)
        fun dial(): Long = Math.round(centerHz + offHz + (if (r.demod.combHz.isNaN()) 0.0 else r.demod.combHz) - ALE_MID_HZ)
        r.asm = AleAssembler(0, { c -> finished(c, dial()) }, { ids++ })
        r.demod = AleDemod(ddc.outRate, { w ->
            r.dialHz = dial(); r.asm.hz = r.dialHz
            val at = r.startMs + w.ms
            words.add(0, AleWordRec(at, r.dialHz, w.word, w.ok, w.bad, w.errors))
            if (words.size > 500) words.subList(500, words.size).clear()
            r.asm.push(AleWordIn(at, w.word, w.ok, w.bad, w.errors))
        }, { lost -> r.asm.end(r.startMs + lost) })
        readers.add(r)
    }
    private fun finished(c: AleCall, hz: Long) {
        c.hz = hz
        calls.add(0, c); if (calls.size > 300) calls.subList(300, calls.size).clear()
    }

    fun snapshot(): AleSnap = synchronized(lock) { snapshotLocked(nowMs()) }
    private fun snapshotLocked(now: Double): AleSnap {
        val live = readers.mapNotNull { it.asm.peek() }
        val half = rate * 0.44
        return AleSnap(now, centerHz, rate, centerHz - half, centerHz + half, live, calls.take(200).map { it.copyDeep() }, words.take(200),
            readers.map { AleReaderView(if (it.dialHz != 0L) it.dialHz else Math.round(centerHz + it.offHz - ALE_MID_HZ), it.demod.lock >= 0, it.demod.words) },
            AleStats(readers.size, cap, (costMs * 10).roundToInt() / 10.0))
    }
}
