package com.rocketgod.mayhem.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import com.rocketgod.mayhem.Diag
import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.SdrEngine
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * ADALM-Pluto, and the Z7010 boards built on it. A port of the web app's driver (web/src/pluto.ts), which was
 * worked out on the bench.
 *
 * A HackRF or a dongle is driven register by register. A Pluto runs Linux, and its AD9363/AD9364 is reached the way
 * Analog Devices' own libiio reaches it: the IIO daemon's text protocol (VERSION, PRINT, READ, WRITE, OPEN, READBUF,
 * CLOSE, each line ending in CR LF, each reply a signed number line and then its bytes) carried over the USB
 * interface whose name is "IIO". That interface holds bulk endpoint pairs, IN then OUT, one pair per pipe. Three
 * vendor requests to the interface reset, open and close the pipes. Written from that protocol, not from libiio's code.
 *
 *  - Retunes and gain changes go out on the command pipe (pipe 0) while samples keep arriving on the stream pipe, so
 *    nothing is drained and a retune costs the stream nothing.
 *  - The chip's envelope is read from the chip: the tuning range (an AD9363 stops at 325 MHz to 3.8 GHz, an AD9364
 *    does 70 MHz to 6 GHz), the sample rates, and the gain range, which changes with the band (73 dB at 100 MHz, 71
 *    at 2.4 GHz, 62 at 5.5 GHz), so it is read again after every retune.
 *  - Under about 2.08 Msps the AD936x needs a FIR filter loaded to sample at all. Instead, the chip samples at a whole
 *    multiple of the rate an app asks for and this driver decimates with its own lowpass.
 *  - Samples come off the chip as 12-bit I/Q in 16-bit words. Four bits down puts the converter's full scale exactly
 *    on the app's eight-bit full scale, so the AGC and the clip warnings mean what they mean on a HackRF.
 *
 * The traps, each found the hard way on the bench:
 *  - The daemon reads ONE bulk transfer as one command line: a WRITE's line and its value go in two transfers.
 *  - ONE READBUF outstanding at a time: with two, the daemon repeats the channel mask inside a reply.
 *  - The daemon repeats the 8-hex-digit mask line between chunks now and then: it is stepped over wherever a byte
 *    count is expected.
 *  - A buffer is a whole number of host reads, or the last part-filled read waits forever (no short packet).
 *  - The stream runs on the LAST pipe, not pipe 1: a libiio tool killed mid-stream leaves a daemon thread on pipe 1
 *    that the next open of pipe 1 waits on forever, taking the daemon's USB side down with it.
 *
 * Transmit runs alongside receive (full duplex): its own pipe (pipe 1, between the command pipe and the stream's), its
 * own DMA device (cf-ad9361-dds-core-lpc), on the chip's one sample clock. Every generator the app has works here
 * unchanged: a job is in HackRF terms ([HackRfOne.TxJob]), resampled to the chip's rate and mapped onto its
 * attenuation. While it runs, receive keeps streaming, as bursts when transmit leaves too little of the link.
 */
object PlutoSdr {
    /** ADALM-Pluto, and the Z7010 boards that run its firmware. */
    const val VID = 0x0456
    const val PID = 0xb673
    fun isPluto(d: UsbDevice) = d.vendorId == VID && d.productId == PID

    /**
     * What a Pluto will do before bring-up has asked the chip: the widest an AD936x reaches, so nothing is refused in
     * the moment before the chip answers. Bring-up replaces these with the chip's own figures.
     */
    /** Measured in a browser: 6 Msps lost nothing over minutes; 8 lost about 5%, 10 about 24% (16-bit over USB 2.0). */
    const val CLEAN_RATE = 6_000_000
    /** Transmit runs alongside receive: its own pipe and its own DMA, on the chip's one sample clock (full duplex). */
    val DEFAULT_LIMITS = Radio.Limits(70_000_000L, 6_000_000_000L, listOf(200_000..61_440_000), true, CLEAN_RATE, fullDuplex = true)

    @Volatile var limits: Radio.Limits = DEFAULT_LIMITS; private set
    /** Samples a second taken from the board in burst mode (above the clean rate): under it, so the link and the app
     *  keep up whatever the span, with room to spare. */
    private const val BURST_BUDGET = 4_000_000

    @Volatile var running = false; private set
    @Volatile private var stop = false
    fun abort() { stop = true }

    @Volatile var targetFreqHz = 100_000_000L
    @Volatile var targetRateHz = 2_000_000
    /** The one gain: the app's LNA and VGA figures added (its AGC climbs VGA to 62, then LNA). */
    @Volatile var targetGainDb = 40
    /** The AD936x's own slow-attack AGC in place of the app's. */
    @Volatile var hwAgc = false
    @Volatile var ppm = 0

    /** "PlutoSDR · AD9364", once bring-up has read the context. */
    @Volatile var label = "PlutoSDR"; private set
    /** The board's own description (e.g. "Analog Devices PlutoSDR Rev.B (Z7010-AD9364)"). */
    @Volatile var hwModel = ""; private set
    @Volatile var firmware = ""; private set
    /** The transceiver: ad9363 or ad9364. */
    @Volatile var model = ""; private set
    /** The gain range the chip allows at the frequency it is on, in dB. */
    @Volatile var gainRangeDb: Pair<Int, Int> = 0 to 73; private set
    /** The frequency the chip has actually been set to, so a sweep knows when its retune has landed. */
    @Volatile var appliedFreq = 0L; private set

    /** A transmission is running ([transmit] to its onDone). */
    @Volatile var txActive = false; private set
    @Volatile private var txCancel = false
    /** The chip's own digital loopback (TX data straight into RX, the transmitter's LO left off): the transmit path
     *  tested end to end with nothing on the air. Set by Duplex's LOOP only. */
    @Volatile var loopback = false
    /** Blocks of samples handed to the app so far: a block made after a retune is one numbered past what [tuneBoth]
     *  returned (each block is counted before it is handed on). */
    @Volatile var blocksOut = 0L; private set
    /** The rate the stream runs at now (the app's rate, once a change has landed). */
    val rateHz: Int get() = appliedRate

    /** A gain inside what the chip allows at this frequency (never below 0). */
    fun clampGain(db: Int): Int = maxOf(maxOf(0, gainRangeDb.first), minOf(gainRangeDb.second, db))
    /** The gain the chip is running now. */
    val gainDb: Int get() = clampGain(targetGainDb)

    // ---- the protocol constants ----
    /** The vendor requests libiio's USB backend sends to the IIO interface (no data stage, wIndex = the interface). */
    private const val PIPE_RESET = 0
    private const val PIPE_OPEN = 1
    private const val PIPE_CLOSE = 2
    private val ERRNO = mapOf(1 to "not permitted", 2 to "no such attribute", 5 to "I/O error", 16 to "busy", 19 to "no such device",
        22 to "invalid value", 32 to "broken pipe", 110 to "timed out")

    /** The chip said no (a negative status): the pipe is still in step, so the caller may carry on. Anything else
     *  (a timeout, a USB failure) means the replies can no longer be matched to the requests, and the session ends. */
    private class IioRefused(msg: String) : Exception(msg)
    private fun iioErr(what: String, n: Int) = IioRefused("$what: ${ERRNO[-n] ?: "error"} ($n)")
    /** Carry on past a refusal only. */
    private inline fun <T> optional(f: () -> T): T? = try { f() } catch (e: IioRefused) { null }

    /** "[lo step hi]", the form the chip states its ranges in. */
    private val RANGE3 = Regex("""^\[\s*(-?[\d.]+)\s+[-\d.]+\s+(-?[\d.]+)\s*]$""")
    private fun range3(s: String?): Pair<Double, Double>? {
        val m = RANGE3.find((s ?: "").trim()) ?: return null
        val a = m.groupValues[1].toDoubleOrNull() ?: return null
        val b = m.groupValues[2].toDoubleOrNull() ?: return null
        return a to b
    }

    private val HEX_LINE = Regex("^[0-9a-fA-F]+$")
    private val INT_LINE = Regex("^-?\\d+$")

    /**
     * One bulk pipe pair on the IIO interface. Reads are asked for only for what is due, as libiio does: one packet
     * when a reply line or a mask is due, and reads summing to exactly the bytes still missing while a buffer is taken.
     * A USB read ends when it is full or a short packet ends it, and the daemon sends whole buffers (multiples of the
     * 512-byte packet) with no short packet after them, so a read asked for more than is coming would sit holding the
     * buffer's last bytes until the next reply (after a misplaced mask, a 5 s hang). What arrives is queued, and the one
     * reader takes it a line, a count of bytes or a run of samples at a time. Every read on the connection comes back
     * through one pump thread, which hands it to the pipe that queued it.
     */
    private class Pipe(private val c: UsbDeviceConnection, val id: Int, val epIn: UsbEndpoint, val epOut: UsbEndpoint,
                       private val depth: Int, private val readSize: Int) {
        private class Chunk(val b: ByteArray, val len: Int)
        /** A read on the bus: its request, its buffer, and how much it asked for. */
        private class Read(val r: UsbRequest, val b: ByteBuffer) { var size = 0; var discard = false }
        private val lock = Object()
        private val chunks = ArrayDeque<Chunk>()
        private var head = 0
        private var avail = 0
        private var seq = 0L
        private var err: String? = null
        /** The reads in flight, and set-up ones waiting to be used again. */
        private val live = HashMap<UsbRequest, Read>()
        private val idle = ArrayDeque<Read>()
        /** Bytes the reads in flight asked for (they may come back short). */
        private var inflightBytes = 0
        /** Reading whatever comes, for the drain at bring-up and after a slip; otherwise reads go out only as replies are due. */
        @Volatile var draining = false; private set
        /** When bytes last arrived, so a drain can tell when a pipe has gone quiet. */
        @Volatile var lastAt = 0L
        /** Reads that came back empty while wanted (a stall; Android reports no status): a cause for the stream to slip
         *  out of step. */
        @Volatile var stalls = 0

        /** Read whatever comes until [halt]: the drain at bring-up and after a slip. */
        fun start() = synchronized(lock) {
            draining = true; err = null
            // counted as just heard, so "quiet" means nothing for the whole window after the read went out
            lastAt = System.currentTimeMillis()
            if (live.isEmpty()) issue(readSize)
        }
        /** Back to reads on demand. A drain read still out is canceled and what it brings is dropped. */
        fun halt() = synchronized(lock) {
            draining = false
            for (rd in live.values) { rd.discard = true; runCatching { rd.r.cancel() } }
        }
        /** Every request, for teardown: the ones on the bus to be reaped, the idle ones closed here. */
        fun live(): List<UsbRequest> = synchronized(lock) {
            while (idle.isNotEmpty()) runCatching { idle.removeFirst().r.close() }
            live.keys.toList().also { live.clear(); inflightBytes = 0 }
        }

        /** Forget anything queued (a pipe that was reset starts with nothing). */
        fun clear() = synchronized(lock) { chunks.clear(); head = 0; avail = 0 }

        fun fail(why: String) = synchronized(lock) { if (err == null) err = why; seq++; lock.notifyAll() }

        /** Put a read of [size] bytes on the bus (holding [lock]). */
        private fun issue(size: Int) {
            val rd = idle.removeFirstOrNull() ?: run {
                val r = UsbRequest()
                if (!r.initialize(c, epIn)) { r.close(); err = err ?: "IIO pipe $id: could not set up a read"; return }
                r.clientData = this
                Read(r, ByteBuffer.allocateDirect(readSize))
            }
            rd.size = size; rd.discard = false
            rd.b.clear(); rd.b.limit(size)
            live[rd.r] = rd; inflightBytes += size
            if (!rd.r.queue(rd.b)) {
                live.remove(rd.r); inflightBytes -= size
                runCatching { rd.r.close() }
                // a read the system will not even queue means the device is gone, almost always an unplug
                err = err ?: "the Pluto may have been unplugged (USB reads stopped)"
            }
        }

        /**
         * Ask for what is due (holding [lock]): [want] bytes beyond what is queued and in flight, in whole packets (a read
         * shorter than a packet the board sends whole ends in an overflow), or 0 for a reply line of unknown length,
         * which one packet's read answers.
         */
        private fun ask(want: Int) {
            if (want <= 0) { if (live.isEmpty()) issue(512); return }
            var short = want - avail - inflightBytes
            while (short > 0 && live.size < depth) {
                val size = minOf(readSize, (short + 511) / 512 * 512)
                issue(size); short -= size
                if (err != null) return
            }
        }

        /** A read came back (on the pump thread). */
        fun done(r: UsbRequest) {
            synchronized(lock) {
                val rd = live.remove(r) ?: return
                inflightBytes -= rd.size
                val n = rd.b.position()
                if (n > 0 && !rd.discard) {
                    val arr = ByteArray(n)
                    rd.b.rewind(); rd.b.get(arr, 0, n)
                    lastAt = System.currentTimeMillis()
                    chunks.addLast(Chunk(arr, n)); avail += n
                } else if (n == 0 && !rd.discard) {
                    // a stall: clear the halt (CLEAR_FEATURE ENDPOINT_HALT) so the next read can complete
                    stalls++
                    runCatching { c.controlTransfer(0x02, 0x01, 0x00, epIn.address, null, 0, 200) }
                }
                if (rd.discard) runCatching { rd.r.close() } else idle.addLast(rd)
                if (draining && err == null && live.isEmpty()) issue(readSize)
                seq++; lock.notifyAll()
            }
        }

        /** Wait (holding [lock]) until a read comes back, or throw after [ms]. */
        private fun waitMore(ms: Int) {
            err?.let { throw IOException(it) }
            val s = seq
            val end = System.currentTimeMillis() + ms
            while (seq == s) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) throw IOException("IIO pipe $id: no reply in $ms ms")
                lock.wait(left)
            }
            err?.let { throw IOException(it) }
        }
        private fun need(n: Int, ms: Int) { while (avail < n) { ask(n); waitMore(ms) } }
        private fun advance(n0: Int) {
            var n = n0
            avail -= n
            while (n > 0) {
                val c = chunks.first(); val left = c.len - head
                if (n < left) { head += n; return }
                n -= left; chunks.removeFirst(); head = 0
            }
        }
        private fun byteAt(i0: Int): Int {
            var i = i0; var off = head
            for (c in chunks) { if (i < c.len - off) return c.b[off + i].toInt() and 0xff; i -= c.len - off; off = 0 }
            return -1
        }
        private fun takeExact(n: Int): ByteArray {
            val out = ByteArray(n)
            var o = 0
            while (o < n) {
                val c = chunks.first(); val take = minOf(n - o, c.len - head)
                System.arraycopy(c.b, head, out, o, take); o += take; advance(take)
            }
            return out
        }

        /** The bytes up to the next newline, without it (and without a CR before it). */
        fun line(ms: Int = 5000): String {
            synchronized(lock) {
                while (true) {
                    var i = 0
                    while (i < avail) { if (byteAt(i) == 10) break; i++ }
                    if (i < avail) {
                        val b = takeExact(i + 1)
                        return String(b, 0, if (i > 0 && b[i - 1].toInt() == 13) i - 1 else i, Charsets.UTF_8)
                    }
                    if (avail > 4096) throw IOException("IIO pipe $id: reply line too long")
                    ask(0)
                    waitMore(ms)
                }
            }
        }

        /** A reply's leading number: a length, a status, or a negative error. */
        fun int(ms: Int = 5000): Int {
            val before = peekHex()
            val l = line(ms).trim()
            if (!INT_LINE.matches(l)) throw IOException("IIO pipe $id: unexpected reply (bytes $before)")
            return l.toInt()
        }

        fun exact(n: Int, ms: Int = 5000): ByteArray = synchronized(lock) { need(n, ms); takeExact(n) }

        /** Consume the channel mask if it is what comes next: [words] words of eight hex digits and a newline, which the
         *  daemon sends ahead of a buffer's samples. Recognized by its shape, not its value (the daemon states the mask
         *  it actually enabled, which need not be the one asked for). Returns it, or null when the samples start at once. */
        fun takeMask(words: Int, ms: Int = 5000): String? {
            synchronized(lock) {
                val len = words * 8 + 1
                // a mask comes as its own short write; samples come in whole packets, so one packet's read answers either way
                while (avail < len) { ask(0); waitMore(ms) }
                for (i in 0 until len - 1) {
                    val c = byteAt(i)
                    if (!((c in 48..57) || (c in 97..102) || (c in 65..70))) return null
                }
                if (byteAt(len - 1) != 10) return null
                return String(takeExact(len), Charsets.US_ASCII).trim()
            }
        }

        /** A byte count, the masks stepped over before it, and whether the stream had to be put back in step. */
        class Count(val n: Int, val masks: Int, val slipped: Boolean)

        /**
         * A buffer reply's byte count. The daemon repeats the channel mask on its own now and then (after the board's
         * buffers overflowed, it seems), so a mask line here is stepped over: a mask is exactly eight hex digits a word,
         * and a byte count never is (the largest, 1048576, has seven digits). With [expected], the count a chunk should
         * carry, a line that is none of these is put back in step where it can be (see below).
         */
        fun count(words: Int, expected: Int = 0, ms: Int = 5000): Count {
            var masks = 0; var slipped = false
            val mw = words * 8; val cs = if (expected > 0) expected.toString() else ""
            while (true) {
                val before = peekHex()
                val l = line(ms).trim()
                if (l.isEmpty()) continue   // a bare newline between replies carries nothing
                if (l.length == mw && HEX_LINE.matches(l)) { masks++; continue }
                if (INT_LINE.matches(l)) return Count(l.toInt(), masks, slipped)
                // In wide bursts the daemon now and then puts the mask out of its usual place, and the chunk before runs
                // a few bytes long: what arrives here is those leftover samples with the real line glued on after them.
                // Keep the line.
                if (cs.isNotEmpty()) {
                    if (l.endsWith(cs)) return Count(expected, masks, true)
                    if (l.length >= mw && HEX_LINE.matches(l.takeLast(mw))) { masks++; slipped = true; continue }
                    if (seek("$cs\n".toByteArray(Charsets.US_ASCII), 8 shl 20, ms)) return Count(expected, masks, true)
                }
                throw IOException("IIO pipe $id: unexpected reply (bytes $before)")
            }
        }

        /** Drop bytes up to and including the next [pat] (within [max] bytes); false when it does not come. */
        fun seek(pat: ByteArray, max: Int, ms: Int = 5000): Boolean {
            synchronized(lock) {
                var dropped = 0
                while (true) {
                    var i = 0
                    while (i + pat.size <= avail) {
                        var k = 0
                        while (k < pat.size && byteAt(i + k) == (pat[k].toInt() and 0xff)) k++
                        if (k == pat.size) { advance(i + pat.size); return true }
                        i++
                    }
                    val keep = minOf(avail, pat.size - 1); val drop = avail - keep
                    advance(drop); dropped += drop
                    if (dropped > max) return false
                    ask(0)
                    waitMore(ms)
                }
            }
        }

        /** The next few bytes as hex, for an error that needs to show what actually arrived. */
        fun peekHex(n: Int = 24): String = synchronized(lock) {
            (0 until minOf(n, avail)).joinToString(" ") { "%02x".format(byteAt(it)) }
        }

        /** Hand the next [n] bytes to [use] as they arrive, in place, with no copying. The pump only ever adds to the
         *  tail, so the head chunk can be read outside the lock while more arrives. */
        fun consume(n0: Int, ms: Int = 5000, use: (ByteArray, Int, Int) -> Unit) {
            var n = n0
            while (n > 0) {
                val c: Chunk; val off: Int; val take: Int
                synchronized(lock) {
                    while (avail == 0) { ask(n); waitMore(ms) }
                    c = chunks.first(); off = head; take = minOf(n, c.len - head)
                }
                use(c.b, off, take)
                synchronized(lock) { advance(take) }
                n -= take
            }
        }

        fun write(b: ByteArray, ms: Int = 5000) {
            val r = c.bulkTransfer(epOut, b, b.size, ms)
            if (r != b.size) throw IOException("IIO pipe $id: write not taken in $ms ms ($r)")
        }
        fun write(s: String, ms: Int = 5000) = write(s.toByteArray(Charsets.US_ASCII), ms)
    }

    /**
     * Sixteen-bit, twelve-bit-scaled I/Q in, the app's eight-bit I/Q out (offset by 128, which is what [SdrEngine]
     * takes) at the rate the app asked for: one in [k] samples kept, through a windowed-sinc lowpass, when the chip
     * runs [k] times faster than that.
     */
    private class IqOut(private val emit: (ByteArray, Int) -> Unit) {
        private var k = 1
        private var n = 1
        private var taps = FloatArray(1)
        private var hi = FloatArray(2)
        private var hq = FloatArray(2)
        private var pos = 0
        private var phase = 0
        private val carry = ByteArray(4)
        private var carryN = 0
        private var out = ByteArray(0)
        private var outN = 0

        /** Keep one sample in [k], and hand the app blocks of about [blockBytes]. */
        fun configure(k: Int, blockBytes: Int) {
            this.k = k; carryN = 0; outN = 0; pos = 0; phase = 0
            out = ByteArray(blockBytes and 1.inv())
            if (k > 1) {
                // Blackman-windowed sinc: the edge of the passband at 88% of the new Nyquist, gone by the old one's alias
                val nt = 12 * k + 1; val fc = 0.44 / k; val mid = (nt - 1) / 2.0
                val t = FloatArray(nt)
                var sum = 0.0
                for (i in 0 until nt) {
                    val x = i - mid
                    val sinc = if (x == 0.0) 2 * fc else sin(2 * PI * fc * x) / (PI * x)
                    val w = 0.42 - 0.5 * cos(2 * PI * i / (nt - 1)) + 0.08 * cos(4 * PI * i / (nt - 1))
                    t[i] = (sinc * w).toFloat(); sum += t[i]
                }
                for (i in 0 until nt) t[i] = (t[i] / (sum * 16)).toFloat()   // unity gain, and the four bits down to eight-bit scale
                taps = t; n = nt
                hi = FloatArray(2 * nt); hq = FloatArray(2 * nt)
            }
        }

        /** Bytes from the chip, any length and any alignment. Returns the output samples it produced. */
        fun push(b: ByteArray, from: Int, len: Int): Int {
            var made = 0; var j = from; val stop = from + len
            if (carryN > 0) {
                while (carryN < 4 && j < stop) carry[carryN++] = b[j++]
                if (carryN < 4) return 0
                made += sample(carry, 0)
                carryN = 0
            }
            val end = j + ((stop - j) and 3.inv())
            if (k == 1) {
                // straight through: 16-bit little-endian, sign-extended 12-bit, four bits down is exactly the eight-bit range
                var o = outN
                val ob = out; val cap = ob.size
                var i = j
                while (i < end) {
                    val v = ((b[i].toInt() and 0xff) or (b[i + 1].toInt() shl 8)).toShort().toInt() shr 4
                    ob[o++] = (v + 128).toByte()
                    if (o == cap) { outN = o; flush(); o = 0 }
                    i += 2
                }
                outN = o
                made += (end - j) shr 2
            } else {
                var i = j
                while (i < end) { made += sample(b, i); i += 4 }
            }
            for (i in end until stop) carry[carryN++] = b[i]
            return made
        }

        private fun s16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xff) or (b[i + 1].toInt() shl 8)).toShort().toInt()
        private fun clip(a: Float): Int = if (a > 127f) 127 else if (a < -128f) -128 else a.roundToInt()

        private fun sample(b: ByteArray, i: Int): Int {
            val iv = s16(b, i); val qv = s16(b, i + 2)
            if (k == 1) {
                out[outN++] = ((iv shr 4) + 128).toByte(); out[outN++] = ((qv shr 4) + 128).toByte()
                if (outN == out.size) flush()
                return 1
            }
            val p = pos
            hi[p] = iv.toFloat(); hi[p + n] = iv.toFloat(); hq[p] = qv.toFloat(); hq[p + n] = qv.toFloat()
            pos = if (p + 1 == n) 0 else p + 1
            if (++phase < k) return 0
            phase = 0
            val t = taps; val base = p + 1
            var ai = 0f; var aq = 0f
            for (m in 0 until n) { val c = t[m]; ai += c * hi[base + m]; aq += c * hq[base + m] }
            out[outN++] = (clip(ai) + 128).toByte()
            out[outN++] = (clip(aq) + 128).toByte()
            if (outN == out.size) flush()
            return 1
        }

        /** Drop a part-sample carried over: after a resync it belongs to bytes that were skipped. */
        fun resync() { carryN = 0 }

        /** Send what is waiting. [SdrEngine.onIq] copies, so the one buffer is reused. */
        fun flush() {
            if (outN == 0) return
            emit(out, outN)
            outN = 0
        }
    }

    /** The receive settings at one instant, written to the chip from one reading. */
    private data class PlutoRx(val freqHz: Long, val ppm: Int, val gainDb: Int, val hwAgc: Boolean)

    private lateinit var conn: UsbDeviceConnection
    /** Every pipe the IIO interface has. Pipe 0 carries the commands; the stream takes the last one (see claim()). */
    private var pipes: List<Pipe> = emptyList()
    private var ctl: Pipe? = null
    private var rxPipe: Pipe? = null
    private var streamPipe = 1
    private var streamOpen = false
    private var iface = 0
    private var phyId = "ad9361-phy"
    private var rxId = "cf-ad9361-lpc"
    private var maskHex = "00000003"
    private var maskWords = 1
    private var maskSeen = ""
    /** Mask lines the daemon repeated between chunks, stepped over (counted for the log). */
    private var extraMasks = 0
    /** The chip's own sample-rate floor without its FIR filter, and its ceiling. */
    private var hwMin = 2_083_334
    private var hwMax = 61_440_000
    @Volatile private var applied: PlutoRx? = null
    @Volatile private var appliedRate = 0
    private var hwRate = 0
    /** What the stream tells the delivery meter is in flight and a buffer's size, so a retune restarts it alike. */
    private var lastInflight = 0
    private var lastBuf = 1
    /** Times the stream was put back in step in place, and when that was last logged. */
    private var resyncs = 0
    private var resyncSaid = 0L
    /** The stream runs as bursts now (above the clean rate): the delivery meter stays off. */
    @Volatile private var burstNow = false
    /** A control change is being written on pipe 0 (the stream's [kickControl], or a sweep's [tuneBoth]). */
    private val ctlBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Set when a control command failed other than by the chip refusing it: the replies are out of step. */
    @Volatile private var ctlFatal: String? = null
    private var ctlSaid: String? = null
    /** One command at a time on pipe 0: a reply belongs to whoever asked last. */
    private val ctlLock = Any()
    private var ctlExec: ExecutorService? = null
    private var dbgBuffers = 0
    @Volatile private var pumpOn = false
    private var pumpThread: Thread? = null

    /** The transmit DMA device, its channel mask, and the pipe it streams on (pipe 1: commands 0, receive the last). */
    private var txId = ""
    private var txMaskHex = "00000003"
    private var txMaskWords = 1
    private var txPipe: Pipe? = null
    private const val TX_PIPE_ID = 1

    private val conv = IqOut { b, n ->
        if (dbgBuffers < 3) firstLook(b, n)
        blocksOut++
        runCatching { SdrEngine.onIq(b, n) }
    }

    /** Blocking: opens the Pluto, brings it up and streams until [abort] or an error. Run on its own thread. */
    fun run(ctx: Context, device: UsbDevice, onStatus: (String) -> Unit) {
        if (running) return
        running = true; stop = false; dbgBuffers = 0
        applied = null; appliedRate = 0; appliedFreq = 0L; extraMasks = 0; maskSeen = ""
        ctlBusy.set(false); ctlFatal = null; ctlSaid = null; streamOpen = false; burstNow = false; resyncs = 0; resyncSaid = 0L
        txActive = false; txCancel = false; txId = ""; txPipe = null; blocksOut = 0L
        // a fresh board: nothing is known until the chip is asked
        limits = DEFAULT_LIMITS; label = "PlutoSDR"; hwModel = ""; firmware = ""; model = ""
        gainRangeDb = 0 to 73; hwMin = 2_083_334; hwMax = 61_440_000
        SdrEngine.syncDriver()
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val c = mgr.openDevice(device) ?: run { onStatus("Pluto: couldn't open device"); running = false; return }
        conn = c
        val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "pluto-ctl").apply { isDaemon = true } }
        ctlExec = exec
        var claimed: UsbInterface? = null
        try {
            claimed = claim(c, device)
            startPump(c)
            Diag.log("=== Pluto bring-up (IIO daemon protocol over USB) ===")
            onStatus("Pluto · initializing…")
            // An app closed mid-stream leaves the daemon finishing its last buffer, which can land on the new session's
            // first reply. One more bring-up (it drains again first) clears it; a second failure is real.
            try { bringUp() } catch (e: IOException) {
                val m = e.message ?: ""
                if (stop || !(m.contains("unexpected reply") || m.contains("no reply") || m.contains("write not taken"))) throw e
                Diag.log("Pluto: bring-up out of step ($m), the last session's stream was still ending; again")
                streamOpen = false
                Thread.sleep(500)
                bringUp()
            }
            SdrEngine.sourceLabel = label
            SdrEngine.driftAudio = false   // a USB radio is on the phone's clock: its audio goes out untouched
            var active = false
            val slips = ArrayDeque<Long>()
            while (!stop) {
                setRate(targetRateHz)
                SdrEngine.onSource(appliedRate)
                applyRx(true, onStatus)
                if (!active) { SdrEngine.setActive(true); active = true }
                val why = try { stream(onStatus) } catch (e: IOException) {
                    // The stream slipped out of step with the daemon (seen after minutes of wide bursts). Rather than
                    // end the session, reset the pipes, forget what was in flight and carry on; only a run of slips
                    // ends it.
                    if (stop || e.message?.contains("unexpected reply") != true) throw e
                    val now = System.currentTimeMillis()
                    slips.addLast(now)
                    while (slips.isNotEmpty() && now - slips.first() > 60_000) slips.removeFirst()
                    if (slips.size > 3) throw e
                    Diag.log("Pluto: the stream slipped out of step (${e.message}); resetting the pipes and carrying on")
                    recoverPipes()
                    continue
                }
                if (why == Ending.STOP) break
            }
        } catch (t: Throwable) {
            Diag.log("Pluto error: ${t.message}")
            onStatus("Pluto stopped: ${t.message}")
        } finally {
            // a transmission ends first, so its LO is off and its buffer closed before the pipes are reset under it
            if (txActive) { txCancel = true; for (i in 0 until 40) { if (!txActive) break; runCatching { Thread.sleep(50) } } }
            SdrEngine.setActive(false)
            exec.shutdown()
            runCatching { exec.awaitTermination(3, TimeUnit.SECONDS) }
            ctlExec = null
            for (p in pipes) p.halt()
            // close the stream pipe as libiio does, then a clean slate for the next session whatever state the rest is in
            if (streamOpen) { runCatching { pipeCmd(PIPE_CLOSE, streamPipe) }; streamOpen = false }
            runCatching { pipeCmd(PIPE_RESET, 0) }
            stopPump()
            UsbRequests.drainAndClose(c, pipes.flatMap { it.live() })
            pipes = emptyList(); ctl = null; rxPipe = null; txPipe = null
            claimed?.let { runCatching { c.releaseInterface(it) } }
            runCatching { c.close() }
            running = false
            Diag.log("Pluto: RX loop stopped")
        }
    }

    /**
     * Find and claim the IIO interface. libiio finds it by its name string, "IIO". Where Android reports no name, the
     * shape decides: the only function with two or more bulk pairs, IN then OUT (on the board it is interface 5,
     * class 2, three pairs). The network, storage and serial functions have one pair at most.
     */
    private fun claim(c: UsbDeviceConnection, d: UsbDevice): UsbInterface {
        fun bulk(f: UsbInterface) = (0 until f.endpointCount).map { f.getEndpoint(it) }.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        fun paired(f: UsbInterface): Boolean {
            val eps = bulk(f)
            return eps.size >= 4 && eps.size % 2 == 0 &&
                eps.withIndex().all { (i, e) -> e.direction == if (i % 2 == 1) UsbConstants.USB_DIR_OUT else UsbConstants.USB_DIR_IN }
        }
        val all = (0 until d.interfaceCount).map { d.getInterface(it) }
        val named = all.firstOrNull { it.name == "IIO" }
        val it = named ?: all.firstOrNull { paired(it) }
            ?: throw IOException("no IIO interface on this Pluto (firmware older than v0.30 has none)")
        iface = it.id
        if (!c.claimInterface(it, true)) throw IOException("could not claim the Pluto's IIO interface ${it.id}; another app may have it")
        val eps = bulk(it)
        // Pairs in descriptor order, IN before OUT. Pipe 0 carries the commands. The stream takes the LAST pipe, not
        // pipe 1: libiio's own tools stream on pipe 1, and one of them killed mid-stream leaves a daemon thread behind
        // there that the next open of pipe 1 waits on forever. On the last pipe, a stopped tool is never in our way.
        val n = eps.size / 2
        if (n < 2) throw IOException("the IIO interface has $n pipe(s); it needs two")
        // Android before 9 caps a queued read at 16 KB. Any size that divides the 128 KiB a buffer is made of keeps
        // every read complete.
        val big = android.os.Build.VERSION.SDK_INT >= 28
        pipes = List(n) { k ->
            val a = eps[2 * k]; val b = eps[2 * k + 1]
            if (a.direction != UsbConstants.USB_DIR_IN || b.direction != UsbConstants.USB_DIR_OUT) throw IOException("the IIO interface endpoints are not in IN/OUT pairs")
            val stream = k == n - 1
            Pipe(c, k, a, b, if (stream) (if (big) 8 else 64) else 1, if (stream) (if (big) 131_072 else 16_384) else (if (big) 65_536 else 16_384))
        }
        streamPipe = n - 1
        ctl = pipes[0]; rxPipe = pipes[n - 1]
        // transmit takes pipe 1 when there is one between the two (every Pluto firmware with IIO over USB has three)
        txPipe = if (n >= 3) pipes[TX_PIPE_ID] else null
        fun ep(p: Int) = "0x%02x/0x%02x".format(pipes[p].epIn.address, pipes[p].epOut.address)
        Diag.log("Pluto: IIO interface $iface${if (named != null) "" else " (found by its endpoint pairs)"}, $n pipes, command ${ep(0)}, stream pipe ${n - 1} ${ep(n - 1)}${if (n >= 3) ", transmit pipe $TX_PIPE_ID ${ep(TX_PIPE_ID)}" else ""}")
        return it
    }

    // ---- the pump: every read on the connection comes back here ----

    private fun startPump(c: UsbDeviceConnection) {
        pumpOn = true
        pumpThread = Thread({
            var fails = 0
            while (pumpOn) {
                val r = try { c.requestWait(100L) } catch (e: TimeoutException) { continue } catch (e: Exception) {
                    pipes.forEach { it.fail("USB reads failed: ${e.message}") }; break
                }
                if (r == null) {
                    // a Pluto pulled out fails every wait at once, forever
                    if (++fails >= 100) { pipes.forEach { it.fail("USB reads keep failing; the Pluto may have been unplugged") }; break }
                    runCatching { Thread.sleep(2) }
                    continue
                }
                fails = 0
                (r.clientData as? Pipe)?.done(r)
            }
        }, "pluto-usb").apply { isDaemon = true; priority = Thread.MAX_PRIORITY; start() }
    }

    private fun stopPump() {
        pumpOn = false
        runCatching { pumpThread?.join(1000) }
        pumpThread = null
    }

    // ---- bring-up ----

    private fun bringUp() {
        val ctl = ctl!!
        // A client that went away mid-stream (a closed app, a killed tool) can leave a daemon thread still sending its
        // last buffer. Read every pipe until all go quiet, so any such thread can finish before anything waits on it;
        // opening a pipe whose old thread never finishes stops the daemon's USB side until the board restarts.
        for (p in pipes) { p.clear(); p.start() }
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < 3000 && pipes.any { System.currentTimeMillis() - it.lastAt < 300 }) Thread.sleep(50)
        Thread.sleep(150)
        // back to reads on demand, and nothing kept of what the drain read
        for (p in pipes) { p.halt(); p.clear() }
        // then every pipe closed, and the command pipe open
        pipeCmd(PIPE_RESET, 0)
        pipeCmd(PIPE_OPEN, 0)
        ctl.clear()
        val ver = try {
            cmd { p -> p.write("VERSION\r\n", 2500); p.line(2500) }
        } catch (e: Exception) {
            throw IOException("the Pluto's USB service is not answering (${e.message}). A program stopped while it was streaming can leave it like this; unplug the Pluto, plug it back in and connect again")
        }
        val xml = cmd { p ->
            p.write("PRINT\r\n")
            val n = p.int()
            if (n < 0) throw iioErr("PRINT", n)
            String(p.exact(n + 1, 10_000), 0, n, Charsets.UTF_8)
        }
        readContext(xml)
        Diag.log("Pluto: iiod ${ver.trim()} · ${hwModel.ifEmpty { "model unknown" }} · fw ${firmware.ifEmpty { "?" }}")

        // the envelope, from the chip
        var minHz = DEFAULT_LIMITS.minHz; var maxHz = DEFAULT_LIMITS.maxHz; var rates = DEFAULT_LIMITS.rates
        range3(optional { attr("OUTPUT", "altvoltage0", "frequency_available") })?.let { (a, b) -> minHz = a.roundToLong(); maxHz = b.roundToLong() }
        range3(optional { attr("INPUT", "voltage0", "sampling_frequency_available") })?.let { (a, b) ->
            hwMin = ceil(a).toInt(); hwMax = b.toInt(); rates = listOf(200_000..hwMax)
        }
        limits = Radio.Limits(minHz, maxHz, rates, true, CLEAN_RATE, fullDuplex = true)
        readGainRange()
        label = "PlutoSDR · ${model.ifEmpty { "AD936x" }.uppercase()}"
        Diag.log("Pluto: tunes %.0f MHz to %.2f GHz, samples %.3f to %.2f Msps (lower rates decimated here), gain %d to %d dB".format(
            limits.minHz / 1e6, limits.maxHz / 1e9, hwMin / 1e6, hwMax / 1e6, gainRangeDb.first, gainRangeDb.second))

        // the receive LO on, and more kernel buffers for slack against a busy phone
        optional { write("OUTPUT", "altvoltage0", "powerdown", "0") }
        optional {
            cmd { p ->
                p.write("SET $rxId BUFFERS_COUNT 8\r\n")
                val n = p.int()
                if (n < 0) throw iioErr("BUFFERS_COUNT", n)
            }
        }
        pipeCmd(PIPE_OPEN, streamPipe)
        streamOpen = true
        val rx = rxPipe!!
        rx.clear()
        rx.write("TIMEOUT 4000\r\n")
        val t = rx.count(maskWords).n   // count(): steps over a bare line a stopped stream left
        if (t < 0) Diag.log("Pluto: stream timeout not set ($t)")
    }

    /** After a slip: every pipe reset, what the old daemon threads were sending let through and dropped, then the
     *  command and stream pipes open again from nothing. The chip keeps its settings; applyRx writes them anyway. */
    private fun recoverPipes() {
        for (i in 0 until 120) { if (!ctlBusy.get()) break; Thread.sleep(50) }
        streamOpen = false
        pipeCmd(PIPE_RESET, 0)
        for (p in pipes) p.start()
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < 2000 && pipes.any { System.currentTimeMillis() - it.lastAt < 200 }) Thread.sleep(40)
        Thread.sleep(100)
        for (p in pipes) { p.halt(); p.clear() }
        pipeCmd(PIPE_OPEN, 0)
        pipeCmd(PIPE_OPEN, streamPipe)
        streamOpen = true
        val rx = rxPipe!!
        rx.write("TIMEOUT 4000\r\n")
        runCatching { rx.count(maskWords) }
        applied = null
    }

    /** The device ids, the receive channels' mask, the model and firmware, from the context the daemon PRINTs. */
    private fun readContext(xml: String) {
        val xp = android.util.Xml.newPullParser()
        xp.setInput(java.io.StringReader(xml))
        val ctxAttr = HashMap<String, String>()
        val devIds = HashMap<String, String>()
        var curDev: String? = null
        var chanId: String? = null; var chanType: String? = null
        var rxChans = 0; var txChans = 0
        val rxIdx = HashMap<String, Int>()
        val txIdx = HashMap<String, Int>()
        val txDev = "cf-ad9361-dds-core-lpc"
        var ev = xp.eventType
        while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (ev == org.xmlpull.v1.XmlPullParser.START_TAG) {
                fun a(n: String): String? = xp.getAttributeValue(null, n)
                when (xp.name) {
                    "context-attribute" -> { val n = a("name"); if (n != null) ctxAttr[n] = a("value") ?: "" }
                    "device" -> { curDev = a("name"); val id = a("id"); val nm = curDev; if (nm != null && id != null && nm !in devIds) devIds[nm] = id }
                    "channel" -> {
                        if (curDev == "cf-ad9361-lpc") rxChans++ else if (curDev == txDev) txChans++
                        chanId = a("id"); chanType = a("type")
                    }
                    "scan-element" -> {
                        val id = chanId; val idx = a("index")?.toIntOrNull()
                        if (id != null && idx != null) {
                            if (curDev == "cf-ad9361-lpc" && chanType == "input" && id !in rxIdx) rxIdx[id] = idx
                            // the transmit DMA: I and Q are its output scan elements voltage0 and 1
                            if (curDev == txDev && chanType == "output" && id !in txIdx) txIdx[id] = idx
                        }
                    }
                }
            } else if (ev == org.xmlpull.v1.XmlPullParser.END_TAG) {
                when (xp.name) { "device" -> curDev = null; "channel" -> { chanId = null; chanType = null } }
            }
            ev = xp.next()
        }
        hwModel = ctxAttr["hw_model"] ?: ""
        firmware = ctxAttr["fw_version"] ?: ""
        model = (ctxAttr["ad9361-phy,model"] ?: "").ifEmpty { Regex("AD936\\d", RegexOption.IGNORE_CASE).find(hwModel)?.value ?: "" }
        phyId = devIds["ad9361-phy"] ?: throw IOException("this IIO context has no AD936x (ad9361-phy / cf-ad9361-lpc)")
        rxId = devIds["cf-ad9361-lpc"] ?: throw IOException("this IIO context has no AD936x (ad9361-phy / cf-ad9361-lpc)")
        // the mask the daemon expects covers every channel of the device; I and Q are the scan elements voltage0 and 1
        val words = maxOf(1, (rxChans + 31) / 32)
        val mask = IntArray(words)
        for ((id, def) in listOf("voltage0" to 0, "voltage1" to 1)) {
            val idx = rxIdx[id] ?: def
            mask[idx shr 5] = mask[idx shr 5] or (1 shl (idx and 31))
        }
        val sb = StringBuilder()
        for (w in words - 1 downTo 0) sb.append("%08x".format(mask[w]))
        maskHex = sb.toString(); maskWords = words
        txId = devIds[txDev] ?: ""
        if (txId.isNotEmpty()) {
            val tw = maxOf(1, (txChans + 31) / 32)
            val tm = IntArray(tw)
            for ((id, def) in listOf("voltage0" to 0, "voltage1" to 1)) {
                val idx = txIdx[id] ?: def
                tm[idx shr 5] = tm[idx shr 5] or (1 shl (idx and 31))
            }
            val tb = StringBuilder()
            for (w in tw - 1 downTo 0) tb.append("%08x".format(tm[w]))
            txMaskHex = tb.toString(); txMaskWords = tw
        }
    }

    // ---- the stream ----

    private enum class Ending { STOP, RATE }

    /**
     * Samples per kernel buffer at the chip's rate: about 25 ms, inside libiio's 1 MiB bulk ceiling, and always a whole
     * number of host reads (32768 samples = one 128 KiB read). A buffer is a multiple of the 512-byte USB packet and the
     * daemon sends no short packet after it, so a host read left part-filled at its end would wait for bytes that only
     * come with the next request; ending exactly on a read keeps every read complete.
     */
    private fun bufSamples(): Int = minOf(262_144, maxOf(32_768, (hwRate * 0.025 / 32_768).roundToInt() * 32_768))

    /** The rate the chip side runs the app at for [want]: inside 200 ksps and the chip's ceiling. */
    private fun clampRate(want: Int): Int = maxOf(limits.rates[0].first, minOf(hwMax, want))

    /**
     * Stream until stop or a new rate. One READBUF is asked for at a time, as libiio does: with two waiting, the daemon
     * now and then repeats the channel mask inside a reply, which puts every later byte nine out of place. The board's
     * kernel buffers keep filling meanwhile, so asking again costs only a round trip. Each reply is a byte count line,
     * the channel mask, then the samples, possibly in several such chunks.
     */
    private fun stream(onStatus: (String) -> Unit): Ending {
        val p = rxPipe!!
        val s = bufSamples(); val bytes = s * 4; val k = hwRate / appliedRate
        p.write("OPEN $rxId $s $maskHex\r\n")
        val st = p.count(maskWords).n
        if (st < 0) throw iioErr("OPEN", st)
        val out = appliedRate
        conv.configure(k, maxOf(4096, minOf(65_536, (out * 2 * 0.02).roundToInt())))
        lastInflight = 8 * s / k + 8 * 131_072 / 4 / k; lastBuf = s / k
        // Past the clean rate the link cannot carry every sample, nor the phone process them. Then the stream runs as
        // bursts: each buffer is still a contiguous slice at the full rate (a clean picture of the whole span), but only
        // as many are asked for as BURST_BUDGET allows; the board overwrites the rest. Nothing between slices is
        // reported lost, since nothing was meant to be kept: the delivery meter is off (a rate of 0 never reports a gap).
        // A transmission running alongside takes its share of the link first; receive gets what is left, as bursts if
        // that cannot carry it whole (a waterfall that keeps moving beats a transmission with holes in it).
        val clean = limits.cleanRate
        fun budget(): Int = if (txActive) maxOf(1_000_000, clean - hwRate) else clean
        val burst = out > clean
        var bursting = out > budget()
        burstNow = bursting
        if (bursting) SdrEngine.streamStart(0, 0, 1) else SdrEngine.streamStart(out, lastInflight, lastBuf)
        var tokens = s.toDouble(); var lastT = System.nanoTime()
        var outstanding = false; var remain = 0; var fresh = false
        var ending: Ending? = null
        fun ask() {
            if (ending == null && !outstanding) {
                if (out > budget()) {
                    while (true) {
                        val now = System.nanoTime()
                        tokens = minOf(s.toDouble(), tokens + (now - lastT) / 1e9 * minOf(BURST_BUDGET, budget())); lastT = now
                        if (tokens >= s || stop || clampRate(targetRateHz) != appliedRate) break
                        Thread.sleep(4)
                    }
                    tokens -= s
                }
                p.write("READBUF $rxId $bytes\r\n")
                outstanding = true; remain = bytes; fresh = true
            }
        }
        ask()
        var lastStatus = 0L
        Diag.log("Pluto: streaming %.3f MHz at %.3f Msps%s, %d samples a buffer%s".format(targetFreqHz / 1e6, out / 1e6,
            if (k > 1) " (chip at %.3f, decimated $k:1)".format(hwRate / 1e6) else "", s,
            if (burst) ", as bursts of %.1f ms, %d a second".format(s * 1000.0 / out, (BURST_BUDGET.toDouble() / s).roundToInt()) else ""))
        val trace = ArrayDeque<String>()
        fun tr(t: String) { trace.addLast(t); if (trace.size > 14) trace.removeFirst() }
        try {
            while (outstanding) {
                val got = p.count(maskWords, bytes)
                val n = got.n; val masks = got.masks
                if (masks > 0) extraMasks += masks
                if (got.slipped) {
                    // put back in step in place: the part-sample carried over belongs to the bytes that were dropped
                    conv.resync()
                    resyncs++
                    val now = System.currentTimeMillis()
                    if (now - resyncSaid > 10_000) { resyncSaid = now; Diag.log("Pluto: stream back in step ($resyncs times so far): the daemon misplaced a mask, a few samples dropped") }
                }
                tr("len $n${if (masks > 0) " after $masks mask" else ""} (req $remain${if (fresh) " new" else ""})")
                if (n < 0) throw iioErr("READBUF", n)
                if (n == 0) { outstanding = false; ask(); continue }   // the daemon cut this one short
                if (fresh) {
                    fresh = false
                    val m = p.takeMask(maskWords)
                    tr("mask ${m ?: "none"}")
                    if (m != null && m != maskSeen) { maskSeen = m; if (m != maskHex) Diag.log("Pluto: the daemon reports channel mask $m (asked for $maskHex)") }
                }
                p.consume(n) { b, off, len -> conv.push(b, off, len) }
                conv.flush()
                // a transmission starting or ending moves the link's room: the delivery meter goes off for bursts, and
                // starts over (rather than count the bursts as lost) once every sample comes again
                val nowBurst = out > budget()
                if (nowBurst != bursting) {
                    burstNow = nowBurst
                    if (nowBurst) SdrEngine.streamStart(0, 0, 1) else SdrEngine.streamStart(out, lastInflight, lastBuf)
                    bursting = nowBurst
                }
                remain -= n
                if (remain <= 0) outstanding = false
                ctlFatal?.let { throw IOException(it) }
                kickControl(onStatus)
                if (ending == null) {
                    if (stop) ending = Ending.STOP
                    else if (clampRate(targetRateHz) != appliedRate) ending = Ending.RATE
                }
                ask()
                val now = System.currentTimeMillis()
                if (now - lastStatus > 1000) { lastStatus = now; onStatus("$label · %.3f MHz".format((applied?.freqHz ?: targetFreqHz) / 1e6)) }
            }
        } catch (e: Exception) {
            Diag.log("Pluto: stream trace (${p.stalls} stalled reads): ${trace.joinToString(" | ")}")
            throw e
        }
        p.write("CLOSE $rxId\r\n")
        val cl = runCatching { p.count(maskWords).n }.getOrDefault(-5)
        if (cl < 0) Diag.log("Pluto: CLOSE $cl")
        if (extraMasks > 0) { Diag.log("Pluto: stepped over $extraMasks repeated mask line(s)"); extraMasks = 0 }
        return ending ?: Ending.STOP
    }

    /** A first look at the samples, as the other drivers do: all zero or under one count says something is wrong. */
    private fun firstLook(b: ByteArray, n: Int) {
        dbgBuffers++
        var nz = 0; var mn = 127; var mx = -128
        for (i in 0 until n) { val v = (b[i].toInt() and 0xff) - 128; if (v != 0) nz++; if (v < mn) mn = v; if (v > mx) mx = v }
        Diag.log("Pluto raw: n=$n nonZero=$nz/$n min=$mn max=$mx")
        if (nz == 0) Diag.log("Pluto: all-zero samples. Check the antenna on the RX port.")
    }

    // ---- control (pipe 0, alongside the stream) ----

    private fun snapshot() = PlutoRx(targetFreqHz, ppm, targetGainDb, hwAgc)
    private fun pending(): Boolean = applied != snapshot()

    /** Apply a waiting change without holding up the stream: the command pipe is separate. */
    private fun kickControl(onStatus: (String) -> Unit) {
        if (ctlBusy.get() || !pending()) return
        val exec = ctlExec ?: return
        if (!ctlBusy.compareAndSet(false, true)) return
        try {
            exec.execute {
                try { applyRx(false, onStatus); ctlSaid = null }
                catch (e: IioRefused) {
                    // the chip said no: the pipe is still in step, so the stream carries on
                    if (e.message != ctlSaid) Diag.log("Pluto: control refused, ${e.message}")
                    ctlSaid = e.message
                } catch (t: Throwable) {
                    // a timeout or a USB failure: replies can no longer be matched to requests
                    ctlFatal = "control failed, ${t.message}"
                } finally { ctlBusy.set(false) }
            }
        } catch (t: Throwable) { ctlBusy.set(false) }
    }

    /** Everything waiting, written from one reading of the controls; [all] writes it all regardless. */
    private fun applyRx(all: Boolean, onStatus: (String) -> Unit) {
        val want = snapshot(); val had = if (all) null else applied
        var retuned = false
        if (had == null || had.freqHz != want.freqHz || had.ppm != want.ppm) {
            val hz = (want.freqHz / (1 + want.ppm / 1e6)).roundToLong().coerceIn(limits.minHz, limits.maxHz)
            write("OUTPUT", "altvoltage0", "frequency", hz.toString())
            appliedFreq = want.freqHz
            readGainRange()   // the gain table, and so its range, depends on the band
            retuned = true
            onStatus("$label · %.3f MHz".format(want.freqHz / 1e6))
        }
        if (retuned || had == null || had.gainDb != want.gainDb || had.hwAgc != want.hwAgc) {
            if (had == null || had.hwAgc != want.hwAgc) write("INPUT", "voltage0", "gain_control_mode", if (want.hwAgc) "slow_attack" else "manual")
            if (!want.hwAgc) write("INPUT", "voltage0", "hardwaregain", clampGain(want.gainDb).toString())
        }
        applied = want
        if (retuned && appliedRate > 0 && !burstNow) SdrEngine.streamStart(appliedRate, lastInflight, lastBuf)
    }

    private fun readGainRange() {
        range3(optional { attr("INPUT", "voltage0", "hardwaregain_available") })?.let { (a, b) ->
            gainRangeDb = kotlin.math.floor(a).toInt() to kotlin.math.floor(b).toInt()
        }
    }

    /**
     * The chip runs at the app's rate, or at the smallest whole multiple of it the chip can sample at, and the analog
     * filter is set to the app's span so what the decimation throws away is mostly gone already.
     */
    private fun setRate(want: Int) {
        val rate = clampRate(want)
        val k = if (rate >= hwMin) 1 else ceil(hwMin.toDouble() / rate).toInt()
        val hw = rate * k
        write("INPUT", "voltage0", "sampling_frequency", hw.toString())
        val bw = range3(optional { attr("INPUT", "voltage0", "rf_bandwidth_available") })
        val bwHz = maxOf(bw?.first?.toInt() ?: 200_000, minOf(bw?.second?.toInt() ?: 56_000_000, rate))
        optional { write("INPUT", "voltage0", "rf_bandwidth", bwHz.toString()) }
        hwRate = hw; appliedRate = rate
    }

    // ---- transmit (pipe 1, alongside receive) ----

    /**
     * The transmit side of [IqOut]: a generator's signed eight-bit I/Q at its own rate in, the DAC's sixteen-bit words
     * at the chip's rate out. Transmit and receive share the chip's one sample clock, so the generator is resampled to
     * whatever receive runs at (Catmull-Rom between its samples) rather than the clock moved under receive. Eight bits
     * up puts the app's full scale on the DAC's twelve-bit full scale, left-aligned as the DAC takes it.
     */
    private class TxFeed(private val fill: (ByteArray) -> Int, genRate: Int, chipRate: Int) {
        private val src = ByteArray(65_536)
        private var n = 0
        private var i = 0
        /** The four generator samples around the output point, I and Q, oldest first. */
        private val wi = FloatArray(4)
        private val wq = FloatArray(4)
        private var frac = 0.0
        /** Generator samples per chip sample. */
        private var step = genRate.toDouble() / chipRate
        /** Zeros let through the window after the generator ended, so its last samples go out whole. */
        private var tail = 0
        var done = false; private set

        init { repeat(3) { shift() } }   // the window full before the first output

        private fun shift() {
            var si = 0f; var sq = 0f
            if (i >= n && tail == 0) {
                n = maxOf(0, fill(src)) shr 1; i = 0
                if (n == 0) tail = 1
            }
            if (i < n) { si = src[2 * i].toFloat(); sq = src[2 * i + 1].toFloat(); i++ }
            else if (++tail > 4) done = true
            wi[0] = wi[1]; wi[1] = wi[2]; wi[2] = wi[3]; wi[3] = si
            wq[0] = wq[1]; wq[1] = wq[2]; wq[2] = wq[3]; wq[3] = sq
        }

        /** The chip's clock moved under a transmission (receive changed rate): keep the generator's own rate. */
        fun setRates(genRate: Int, chipRate: Int) { step = genRate.toDouble() / chipRate }

        private fun clip16(v: Long): Short = (if (v > 32767) 32767 else if (v < -32768) -32768 else v).toShort()

        /** Fill [out] (I, Q words); returns the samples made, fewer than asked only when the generator has ended. */
        fun produce(out: ShortArray): Int {
            val nOut = out.size shr 1
            var k = 0
            if (step == 1.0 && frac == 0.0) {
                // the generator already runs at the chip's rate: its samples go straight through (eight bits up)
                while (k < nOut) {
                    shift()
                    if (done) break
                    out[2 * k] = (wi[1] * 256f).toInt().toShort(); out[2 * k + 1] = (wq[1] * 256f).toInt().toShort()
                    k++
                }
                java.util.Arrays.fill(out, 2 * k, out.size, 0)
                return k
            }
            while (k < nOut) {
                while (frac >= 1) { frac -= 1; shift() }
                if (done) break
                val t = frac
                val ci = wi[1] + 0.5 * t * (wi[2] - wi[0] + t * (2 * wi[0] - 5 * wi[1] + 4 * wi[2] - wi[3] + t * (3 * (wi[1] - wi[2]) + wi[3] - wi[0])))
                val cq = wq[1] + 0.5 * t * (wq[2] - wq[0] + t * (2 * wq[0] - 5 * wq[1] + 4 * wq[2] - wq[3] + t * (3 * (wq[1] - wq[2]) + wq[3] - wq[0])))
                out[2 * k] = clip16(Math.round(ci * 256)); out[2 * k + 1] = clip16(Math.round(cq * 256))
                frac += step
                k++
            }
            java.util.Arrays.fill(out, 2 * k, out.size, 0)
            return k
        }
    }

    /**
     * Start a transmission; receive carries on while it runs. False when the radio is down, already sending, or has no
     * transmit pipe. [job] is in HackRF terms, so every generator the app has works here unchanged.
     */
    fun transmit(job: HackRfOne.TxJob): Boolean {
        if (!running || txActive || txPipe == null || txId.isEmpty()) return false
        txActive = true; txCancel = false
        Thread({ doTransmit(job) }, "pluto-tx").apply { isDaemon = true; priority = Thread.MAX_PRIORITY; start() }
        return true
    }
    fun abortTx() { txCancel = true }

    /** The transmitter's LO moved mid-transmission, on the command pipe while the samples keep flowing (a hopper). The
     *  move lands as the samples being made now go out, a few buffers (under 0.1 s) after they were made. */
    fun retuneTx(hz: Long) {
        if (!txActive) return
        val lo = (hz / (1 + ppm / 1e6)).roundToLong().coerceIn(limits.minHz, limits.maxHz)
        val exec = ctlExec ?: return
        runCatching {
            exec.execute {
                try { write("OUTPUT", "altvoltage1", "frequency", lo.toString()) }
                catch (t: Throwable) { Diag.log("Pluto TX: retune failed, ${t.message}") }
            }
        }
    }

    /**
     * One step of a sweep: the transmitter and the receiver both to [hz], blocking until both have landed. Returns the
     * block count then; blocks numbered more than one past it were sampled wholly after the move (the one in between
     * may straddle it). The LOs settle in well under a block (about 20 ms) once written.
     */
    fun tuneBoth(hz: Long): Long {
        val lo = (hz / (1 + ppm / 1e6)).roundToLong().coerceIn(limits.minHz, limits.maxHz)
        targetFreqHz = hz
        for (i in 0 until 200) { if (ctlBusy.compareAndSet(false, true)) break; Thread.sleep(5) }
        try {
            if (txActive) write("OUTPUT", "altvoltage1", "frequency", lo.toString())
            write("OUTPUT", "altvoltage0", "frequency", lo.toString())
            applied = (applied ?: snapshot()).copy(freqHz = hz)
            appliedFreq = hz
        } finally { ctlBusy.set(false) }
        return blocksOut
    }

    /** HackRF gain terms onto the AD936x's transmit attenuation: the most a HackRF gives (47 dB VGA + the 14 dB amp)
     *  is 0 dB, the chip's full power, and every dB less is a dB more attenuation. */
    private fun txAttenDb(job: HackRfOne.TxJob): Double = (job.txVgaDb + (if (job.amp) 14 else 0) - 61).toDouble().coerceIn(-89.75, 0.0)

    private fun doTransmit(job: HackRfOne.TxJob) {
        val p = txPipe
        var err: String? = null
        var pipeOpen = false; var bufOpen = false; var loUp = false; var loop = false
        try {
            if (p == null) throw IOException("no transmit pipe")
            // one clock for both: a generator faster than receive runs now raises it (receive then shows the wider span)
            if (job.rateHz > hwRate + 1) {
                SdrEngine.setRate(minOf(hwMax, job.rateHz))
                for (i in 0 until 100) { if (!running || hwRate + 1 >= job.rateHz) break; Thread.sleep(30) }
            }
            var chip = hwRate
            if (chip == 0) throw IOException("receive has not started yet")
            val att = txAttenDb(job)
            val lo = (job.freqHz / (1 + ppm / 1e6)).roundToLong()
            if (lo < limits.minHz || lo > limits.maxHz) throw IOException("%.3f MHz is outside what this Pluto tunes".format(java.util.Locale.US, job.freqHz / 1e6))
            Diag.log("Pluto TX: %s at %.4f MHz, %.3f Msps on the chip's %.3f, attenuation %.2f dB%s".format(java.util.Locale.US, job.label, job.freqHz / 1e6,
                job.rateHz / 1e6, chip / 1e6, att, if (loopback) ", digital loopback with the transmitter LO off" else ""))
            // silent until samples flow: full attenuation first, then the LO, the filter, the buffer, and the gain last
            write("OUTPUT", "voltage0", "hardwaregain", "-89.75")
            write("OUTPUT", "altvoltage1", "frequency", lo.toString())
            val bw = range3(optional { attr("OUTPUT", "voltage0", "rf_bandwidth_available") })
            val bwHz = maxOf(bw?.first?.toInt() ?: 200_000, minOf(bw?.second?.toInt() ?: 40_000_000, job.rateHz))
            optional { write("OUTPUT", "voltage0", "rf_bandwidth", bwHz.toString()) }
            if (loopback) { writeDebug("loopback", "1"); loop = true }
            else { write("OUTPUT", "altvoltage1", "powerdown", "0"); loUp = true }
            pipeCmd(PIPE_OPEN, TX_PIPE_ID); pipeOpen = true
            p.clear()
            p.write("TIMEOUT 4000\r\n")
            p.count(txMaskWords)
            // about 20 ms a buffer: short enough that a stop is heard at once, long enough to keep the DAC fed
            val s = maxOf(16_384, minOf(262_144, (chip * 0.02 / 8192).roundToInt() * 8192)); val bytes = s * 4
            p.write("OPEN $txId $s $txMaskHex\r\n")
            val st = p.count(txMaskWords).n
            if (st < 0) throw iioErr("OPEN (transmit)", st)
            bufOpen = true
            val feed = TxFeed(job.fill, job.rateHz, chip)
            val words = ShortArray(s * 2)
            val bb = ByteBuffer.allocate(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val raw = bb.array()
            var first = true
            while (!txCancel && running) {
                if (hwRate != chip && hwRate != 0) { chip = hwRate; feed.setRates(job.rateHz, chip) }
                val made = feed.produce(words)
                if (made == 0 && !first) break
                bb.clear(); bb.asShortBuffer().put(words)
                writeBuf(p, raw, bytes)
                if (first) { first = false; if (!loopback) write("OUTPUT", "voltage0", "hardwaregain", "%.2f".format(java.util.Locale.US, att)) }
                if (made < s) break
            }
            // one buffer of silence after the last, so what the DMA holds at the end is nothing, not the signal
            java.util.Arrays.fill(raw, 0)
            runCatching { writeBuf(p, raw, bytes) }
        } catch (t: Throwable) { err = t.message ?: t.javaClass.simpleName }
        finally {
            runCatching { write("OUTPUT", "voltage0", "hardwaregain", "-89.75") }
            if (loUp) runCatching { write("OUTPUT", "altvoltage1", "powerdown", "1") }
            if (loop) runCatching { writeDebug("loopback", "0") }
            if (bufOpen && p != null) runCatching { p.write("CLOSE $txId\r\n"); p.count(txMaskWords, 0, 2000) }
            if (pipeOpen) runCatching { pipeCmd(PIPE_CLOSE, TX_PIPE_ID) }
            txActive = false
            Diag.log("Pluto TX: ${if (err != null) "stopped, $err" else "done"}")
            runCatching { job.onDone(err) }
        }
    }

    /** One buffer out: the command, the daemon's go-ahead, the samples (a transfer of their own), the count taken. */
    private fun writeBuf(p: Pipe, raw: ByteArray, bytes: Int) {
        p.write("WRITEBUF $txId $bytes\r\n")
        val a = p.count(txMaskWords).n
        if (a < 0) throw iioErr("WRITEBUF", a)
        if (android.os.Build.VERSION.SDK_INT >= 28) p.write(if (raw.size == bytes) raw else raw.copyOf(bytes))
        else {
            // Android before 9 caps one bulk transfer at 16 KB: the samples go in whole packets' worth of that
            var o = 0
            while (o < bytes) { val m = minOf(16_384, bytes - o); p.write(raw.copyOfRange(o, o + m)); o += m }
        }
        val b = p.count(txMaskWords).n
        if (b < 0) throw iioErr("WRITEBUF", b)
    }

    // ---- the protocol ----

    private fun <T> cmd(f: (Pipe) -> T): T = synchronized(ctlLock) { f(ctl!!) }

    /** A channel attribute of the AD936x control device. */
    private fun attr(dir: String, chan: String, name: String): String = cmd { p ->
        p.write("READ $phyId $dir $chan $name\r\n")
        val n = p.int()
        if (n < 0) throw iioErr("READ $chan $name", n)
        String(p.exact(n + 1), 0, n, Charsets.UTF_8).trimEnd('\u0000').trim()
    }

    private fun write(dir: String, chan: String, name: String, value: String) = cmd { p ->
        val v = (value + "\u0000").toByteArray(Charsets.US_ASCII)   // libiio sends the terminator with the value
        // Two transfers, never one: over USB the daemon takes a whole bulk transfer as the command line, so a value sent
        // in the same transfer is swallowed with it and the daemon waits for value bytes that never come.
        p.write("WRITE $phyId $dir $chan $name ${v.size}\r\n")
        p.write(v)
        val n = p.int()
        if (n < 0) throw iioErr("WRITE $chan $name=$value", n)
    }

    /** A debug attribute of the AD936x control device (the chip's loopback lives here). */
    private fun writeDebug(name: String, value: String) = cmd { p ->
        val v = (value + "\u0000").toByteArray(Charsets.US_ASCII)
        p.write("WRITE $phyId DEBUG $name ${v.size}\r\n")
        p.write(v)
        val n = p.int()
        if (n < 0) throw iioErr("WRITE debug $name=$value", n)
    }

    private fun pipeCmd(req: Int, pipe: Int) {
        val r = conn.controlTransfer(0x41, req, pipe, iface, null, 0, 1000)
        if (r < 0) throw IOException("IIO pipe control $req/$pipe failed ($r)")
        if (req == PIPE_RESET) Thread.sleep(20)
    }
}
