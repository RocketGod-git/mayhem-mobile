package com.rocketgod.mayhem.core.wlan

import com.rocketgod.mayhem.core.IqProcessor
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The 2.4 GHz census processor (port of web/src/dsp/wlan/census.ts): 20 Msps from the radio, every Wi-Fi frame
 * centered on the tuned channel (802.11b DSSS and 802.11a/g OFDM) and every 802.15.4 frame on the channels inside
 * the span.
 *
 * Wi-Fi is bursty, so the front end is only an energy detector over 16-sample blocks (two multiplies a sample);
 * each burst is copied out of a ring and handed to the OFDM preamble detector, and to the DSSS receiver when it has
 * no OFDM preamble. 802.15.4 runs on its own bank of channels on a thread of its own ([ZbThread]), or inline when that
 * thread cannot start. When the decoders fall behind, bursts are counted and skipped rather than queued.
 */

private const val RING = 1 shl 19
private const val MASK = RING - 1
private const val BLK = 16
/** 4 µs of blocks for the smoothed envelope */
private const val AVG = 5
/** the longest burst kept (a 1 Mbps frame of 1600 bytes) */
private const val MAX_BURST = 270_000

/** Every 802.15.4 channel inside the span, fed from one shared float buffer. */
class ZbBank(private val onFrame: (ZbFrame) -> Unit) {
    private var chans: List<ZbChannel> = emptyList()
    private var xf = FloatArray(0)
    private var g = 0L
    private var cpuNs = 0L
    private var samples = 0L
    fun setCenter(hz: Double, maxOff: Double = 7.5e6) {
        chans = zbChannelsIn(hz, maxOff).map { ZbChannel(it.ch, it.offHz, onFrame) }
        g = 0; xf = FloatArray(0)
    }
    val channels: List<Int> get() = chans.map { it.ch }
    /** Signed int8 I,Q. */
    fun push(iq: ByteArray, len: Int) {
        val t0 = System.nanoTime()
        val n = len shr 1
        if (xf.size != 2 * (n + 8)) { val old = xf; xf = FloatArray(2 * (n + 8)); if (old.size >= 16) System.arraycopy(old, old.size - 16, xf, 0, 16) }
        else System.arraycopy(xf, 2 * n, xf, 0, 16)
        val x = xf
        for (j in 0 until 2 * n) x[16 + j] = iq[j].toFloat()
        for (c in chans) c.feed(x, g, n)
        g += n
        samples += n
        cpuNs += System.nanoTime() - t0
    }
    /** ms of work per second of samples since the last call */
    fun load(rate: Int): Double { val v = if (samples > 0) cpuNs / 1e6 / (samples.toDouble() / rate) else 0.0; cpuNs = 0; samples = 0; return v }
}

/** Where 802.15.4 runs: inline, or on a thread of its own (which calls back with frames). */
interface ZbSink {
    fun setCenter(hz: Double)
    /** Signed int8 I,Q; the buffer is the caller's (copy it to keep it). */
    fun push(iq: ByteArray, len: Int)
    fun load(rate: Int): Double
    fun close() {}
    val dropped: Int get() = 0
    val failed: Boolean get() = false
}

private class ZbInline(onFrame: (ZbFrame) -> Unit) : ZbSink {
    val bank = ZbBank(onFrame)
    override fun setCenter(hz: Double) = bank.setCenter(hz)
    override fun push(iq: ByteArray, len: Int) = bank.push(iq, len)
    override fun load(rate: Int) = bank.load(rate)
}

/**
 * 802.15.4 on a thread of its own: its channelizer costs as much as the whole Wi-Fi side, so on a phone the two run
 * on different cores. At most [MAX_OUT] buffers wait; past that they are dropped (and counted), so a slow core never
 * leaves it seconds behind.
 */
class ZbThread(onFrame: (ZbFrame) -> Unit) : ZbSink {
    private class Msg(val iq: ByteArray?, val len: Int, val center: Double)
    private val q = ArrayBlockingQueue<Msg>(MAX_OUT + 4)
    private val out = AtomicInteger(0)
    private val bank = ZbBank(onFrame)
    @Volatile private var loadMs = 0.0
    @Volatile private var dead = false
    @Volatile private var drops = 0
    private val thread: Thread? = runCatching {
        Thread({ loop() }, "wlan-zb").apply { isDaemon = true; start() }
    }.getOrNull()
    override val failed: Boolean get() = thread == null || dead
    override val dropped: Int get() = drops

    private fun loop() {
        var ns = 0L; var samples = 0L; var t = System.nanoTime()
        try {
            while (!dead) {
                val m = q.poll(500, TimeUnit.MILLISECONDS) ?: continue
                if (m.iq == null) { bank.setCenter(m.center); continue }
                val t0 = System.nanoTime()
                bank.push(m.iq, m.len)
                out.decrementAndGet()
                ns += System.nanoTime() - t0; samples += m.len / 2
                if (System.nanoTime() - t > 1_000_000_000L) { loadMs = if (samples > 0) ns / 1e6 / (samples / 20e6) else 0.0; ns = 0; samples = 0; t = System.nanoTime() }
            }
        } catch (_: InterruptedException) {
        } catch (e: Throwable) { dead = true }
    }
    override fun setCenter(hz: Double) { if (!q.offer(Msg(null, 0, hz))) { q.clear(); out.set(0); q.offer(Msg(null, 0, hz)) } }
    override fun push(iq: ByteArray, len: Int) {
        if (out.get() >= MAX_OUT) { drops++; return }
        out.incrementAndGet()
        if (!q.offer(Msg(iq.copyOf(len), len, 0.0))) { out.decrementAndGet(); drops++ }
    }
    override fun load(rate: Int) = loadMs
    override fun close() { dead = true; thread?.interrupt() }

    companion object { const val MAX_OUT = 6 }
}

class WlanCensus(useThread: Boolean = true) : IqProcessor {
    val model = WlanModel()
    var centerHz = 2437e6; private set
    /** The tuned center, read on every buffer (a retune from anywhere starts the census over). */
    @Volatile var centerOf: (() -> Double)? = null
    private var rate = 20_000_000
    private val ringI = ByteArray(2 * RING)
    private var sig = ByteArray(0)
    /** samples received */
    private var abs = 0L
    // the envelope
    private var blkAcc = 0.0; private var blkN = 0
    private val env = DoubleArray(AVG); private var envI = 0; private var envSum = 0.0
    private var floor = 0.0
    private var burstStart = -1L; private var quiet = 0
    val stats = WlanStats()
    private var cpuNs = 0L; private var cpuSamples = 0L
    private var lastPost = 0L
    /** the ms of decoding a second of samples may take before bursts are skipped */
    var budgetMs = 650.0
    private var spent = 0.0; private var spentSince = System.nanoTime()
    var zb: ZbSink = if (useThread) ZbThread { onZb(it) } else ZbInline { onZb(it) }
        private set
    @Volatile var zbOn = true
    @Volatile var wifiOn = true
    private var zbFellBack = false
    private var decoding = false
    /** samples still to drop after a retune */
    var holdOff = 0L
    /** the sample after the newest one in the ring */
    private var ringEnd = 0L

    private val _snap = MutableStateFlow(WlanSnap())
    /** The census as the screen shows it, published about once a second. */
    val snap: StateFlow<WlanSnap> = _snap.asStateFlow()

    init { zb.setCenter(centerHz) }

    /** A decoded 802.15.4 frame (from the bank, wherever it runs). */
    fun onZb(f: ZbFrame) {
        synchronized(stats) { if (!f.fcsOk) { stats.zbBad++; return }; stats.zbFrames++ }
        model.zigbee(f.psdu, f.ch, f.snrDb)
    }

    override fun reset(rate: Int) { this.rate = rate; tuned() }
    /**
     * A retune: the ring, the floor and the 802.15.4 channels start over, and the first 40 ms are dropped: buffers
     * still in flight from the old frequency would put a frame on the wrong channel.
     */
    fun tuned() {
        holdOff = Math.round(0.04 * rate)
        abs = 0; blkAcc = 0.0; blkN = 0; env.fill(0.0); envSum = 0.0; envI = 0; floor = 0.0; burstStart = -1; quiet = 0
        zb.setCenter(centerHz)
    }
    fun setCenter(hz: Double) { if (hz != centerHz) { centerHz = hz; tuned() } }
    fun clear() { model.clear(); synchronized(stats) { stats.apply { wifiFrames = 0; wifiBad = 0; zbFrames = 0; zbBad = 0; bursts = 0; skipped = 0; ht = 0; cck = 0 } }; post() }

    /** The radio's offset-128 bytes. */
    override fun onIq(iq: ByteArray, len: Int, rate: Int) {
        centerOf?.let { setCenter(it()) }
        if (sig.size < len) sig = ByteArray(len)
        val s = sig
        for (i in 0 until len) s[i] = (iq[i].toInt() xor 0x80).toByte()
        onIqSigned(s, len, rate)
    }

    /** Signed int8 I,Q (recordings, tests). */
    fun onIqSigned(iq: ByteArray, len: Int, rate: Int) {
        if (rate != this.rate) reset(rate)
        val n = len shr 1
        if (holdOff > 0) { holdOff -= n; return }
        // its own thread failed to start: 802.15.4 runs here instead
        if (zb.failed) { zb.close(); zb = ZbInline { onZb(it) }; zb.setCenter(centerHz); zbFellBack = true }
        if (zbOn) zb.push(iq, len)
        val t1 = System.nanoTime()
        if (wifiOn) {
            // into the ring
            val at = ((abs and MASK.toLong()) shl 1).toInt()
            if (at + len <= ringI.size) System.arraycopy(iq, 0, ringI, at, len)
            else { val k = ringI.size - at; System.arraycopy(iq, 0, ringI, at, k); System.arraycopy(iq, k, ringI, 0, len - k) }
            ringEnd = abs + n
            // the envelope, block by block
            var acc = blkAcc; var bn = blkN
            for (i in 0 until n) {
                val a = iq[2 * i].toInt(); val b = iq[2 * i + 1].toInt()
                acc += (a * a + b * b).toDouble()
                if (++bn == BLK) { block(acc / BLK, abs + i + 1); acc = 0.0; bn = 0 }
            }
            blkAcc = acc; blkN = bn
        }
        abs += n
        cpuNs += System.nanoTime() - t1; cpuSamples += n
        if (System.nanoTime() - lastPost > 1_000_000_000L) post()
    }

    /** One block's mean power; [end] is the sample after it. */
    private fun block(p: Double, end: Long) {
        envSum += p - env[envI]; env[envI] = p; envI = (envI + 1) % AVG
        val e = envSum / AVG
        // the floor: a low quantile of the envelope (down fast, up slowly)
        if (floor == 0.0) floor = if (e != 0.0) e else 1.0
        else if (e < floor) floor += 0.02 * (e - floor) else floor += 5e-6 * (e - floor)
        val fl = max(floor, 0.05)
        if (burstStart < 0) {
            if (e > fl * 3.16) { burstStart = end - AVG * BLK; quiet = 0 }
            return
        }
        if (e < fl * 2) quiet++ else quiet = 0
        val len = end - burstStart
        if (quiet >= 2 || len > MAX_BURST) {
            val s = burstStart; val stop = end - quiet * BLK
            burstStart = -1; quiet = 0
            if (stop - s >= 16 * 20) burst(s, stop, fl)
        }
    }

    /** A burst from sample s to e (absolute). */
    private fun burst(s: Long, e: Long, floor: Double) {
        synchronized(stats) { stats.bursts++ }
        if (decoding) return
        // the budget: decoding may take budgetMs in any second (a decaying sum over about the last second)
        val now = System.nanoTime()
        spent *= exp(-(now - spentSince) / 1e9); spentSince = now
        if (spent > budgetMs) { synchronized(stats) { stats.skipped++ }; return }
        val from = maxOf(s - 240, abs - RING + 1, 0L); val to = min(e + 200, ringEnd)
        val n = (to - from).toInt()
        if (n <= 0) return
        decoding = true
        val t0 = System.nanoTime()
        try { decode(from, n, floor) } finally { decoding = false }
        spent += (System.nanoTime() - t0) / 1e6
    }

    /** n samples from absolute sample [from], out of the ring as floats. */
    private fun copy(from: Long, n: Int): Pair<FloatArray, FloatArray> {
        val re = FloatArray(n); val im = FloatArray(n); val r = ringI
        for (j in 0 until n) { val k = (((from + j) and MASK.toLong()) shl 1).toInt(); re[j] = r[k].toFloat(); im[j] = r[k + 1].toFloat() }
        return re to im
    }

    private fun count(ok: Boolean) = synchronized(stats) { if (ok) stats.wifiFrames++ else stats.wifiBad++ }

    /**
     * One burst: its first 70 µs say what it is. An OFDM preamble there (each frame is its own burst: SIFS is longer
     * than the detector's hang time), else a Barker correlation peak; anything else is not read at all.
     */
    private fun decode(from: Long, n: Int, floor: Double) {
        val ch = wifiChannel(centerHz)
        val head = 1400
        var (re, im) = copy(from, min(n, head))
        var starts = ofdmDetect(re, im, 0, min(n, 900), 3 * floor)
        var dsss = false
        if (starts.isEmpty() && n >= 4200) dsss = dsssPhase(re, im) >= 0
        // neither at the start: something else (802.15.4, Bluetooth) held the channel first; an OFDM frame may follow
        if (starts.isEmpty() && !dsss && n > 900) { val c = copy(from, n); re = c.first; im = c.second; starts = ofdmDetect(re, im, 900, n, 3 * floor) }
        if (starts.isNotEmpty()) {
            if (re.size < n) { val c = copy(from, n); re = c.first; im = c.second }
            val rx = OfdmRx(re, im)
            // frames back to back inside one burst: look again after each
            var guard = 0
            while (starts.isNotEmpty() && guard < 8) {
                var end = 0
                for (s in starts) {
                    val r = rx.frame(s) ?: continue
                    end = max(end, if (r.lsigOk) r.end else s + 400)
                    if (!r.lsigOk) continue
                    if (r.ht) { synchronized(stats) { stats.ht++ }; continue }
                    val p = r.psdu ?: continue
                    count(r.fcsOk)
                    if (r.fcsOk) model.wifi(p, ch, r.snrDb, "${r.rate} Mbps OFDM")
                }
                if (n - end < 600) break
                starts = ofdmDetect(re, im, end, min(n, end + 900), 3 * floor)
                guard++
            }
            return
        }
        if (!dsss) return
        if (re.size < n) { val c = copy(from, n); re = c.first; im = c.second }
        // DSSS: one frame at the start, then any that follows inside the burst (an ACK after SIFS)
        var at = 0
        var tries = 0
        while (tries < 3 && re.size - at >= 4200) {
            val r = dsssDecode(re, im, at) ?: return
            if (r.hdrOk && (r.rate == 5.5 || r.rate == 11.0)) synchronized(stats) { stats.cck++ }
            val p = r.psdu
            if (p != null) {
                count(r.fcsOk)
                if (r.fcsOk) model.wifi(p, ch, snrOf(re, im, at, at + r.end, floor), "${fmtRate(r.rate)} Mbps DSSS")
            }
            if (!r.hdrOk) return
            at += max(r.end - 240, 4000)
            tries++
        }
    }
    private fun fmtRate(r: Double) = if (r == Math.floor(r)) r.toInt().toString() else r.toString()

    private fun snrOf(re: FloatArray, im: FloatArray, a: Int, b0: Int, floor: Double): Double {
        var p = 0.0
        val b = min(b0, re.size)
        var i = a
        while (i < b) { p += re[i] * re[i] + im[i] * im[i]; i += 4 }
        p /= max(1.0, (b - a) / 4.0)
        return round(10 * log10(max(1e-6, p / floor - 1)) * 10) / 10
    }

    /** ms of processing per second of samples, Wi-Fi side */
    private fun load(): Double { val v = if (cpuSamples > 0) cpuNs / 1e6 / (cpuSamples.toDouble() / rate) else 0.0; cpuNs = 0; cpuSamples = 0; return v }

    fun post() {
        lastPost = System.nanoTime()
        val st = synchronized(stats) {
            stats.cpuMs = Math.round(load()).toInt()
            stats.zbCpuMs = Math.round(zb.load(rate)).toInt()
            stats.zbDropped = zb.dropped
            stats.zbWorker = if (zbFellBack) -1 else if (zb is ZbInline) 0 else 1
            stats.copy()
        }
        _snap.value = model.snapshot(st, centerHz)
    }
}
