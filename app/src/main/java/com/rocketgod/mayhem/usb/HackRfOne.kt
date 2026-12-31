package com.rocketgod.mayhem.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import com.rocketgod.mayhem.Diag
import com.rocketgod.mayhem.core.SdrEngine
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

/**
 * PURE-KOTLIN userspace driver for a HackRF talking to the board directly over Android [UsbDeviceConnection]
 * vendor control / bulk transfers — no native libhackrf. Lifted from Wardrive Go, where it is
 * field-proven on HackRF One and HackRF Pro. It streams raw 8-bit IQ to [SdrEngine], which does the
 * FFT waterfall, FM/AM demod → audio, and the Mode-S decode.
 *
 * Drives HackRF One (`1d50:6089`), Jawbreaker (`0x604b`), rad1o (`0xcc15`), HackRF One r9, and HackRF Pro /
 * "Praline" (board id 5, same PID as the One). This is the HackRF-DIRECT path: a PortaPack running Mayhem must be
 * put in its on-screen "HackRF" mode (it then enumerates as a plain HackRF); its Mayhem serial mode (`0x6018`) is a
 * different protocol, not handled here; [HackRfUsb.portapackToHackRf] switches a board out of it.
 *
 * The USB vendor protocol is ported VERBATIM from libhackrf (host/libhackrf/src/hackrf.c). Key facts:
 *  - vendor control transfers: bmRequestType IN=0xC0 / OUT=0x40, RECIPIENT_DEVICE; the request byte selects op.
 *  - SET_FREQ (16) and SAMPLE_RATE_SET (6) carry an 8-byte LITTLE-ENDIAN struct as the data stage.
 *  - BASEBAND_FILTER_BANDWIDTH_SET (7) puts the 32-bit bandwidth split across wValue (low16) / wIndex (high16).
 *  - LNA/VGA gain are IN transfers carrying the value in wIndex and returning a 1-byte ack; AMP and
 *    TRANSCEIVER_MODE are OUT with the value in wValue and no data stage.
 *  - HackRF streams SIGNED 8-bit IQ; [SdrEngine] wants offset-128 uint8, so we XOR each byte with 0x80.
 * The HackRF mixes to true baseband internally — IQ arrives centred on the tuned frequency, non-inverted.
 * Control (frequency / sample-rate / gain) is read from @Volatile fields the engine mutates; the RX loop applies
 * any pending change between buffers so the UI can retune live.
 */
object HackRfOne {
    @Volatile var running = false; private set
    @Volatile private var stop = false
    fun abort() { stop = true }

    // ---- Live control (set by SdrEngine; applied by the RX loop). Defaults match SdrEngine's WFM start-up. ----
    @Volatile var targetFreqHz = 92_300_000L      // default: FM broadcast demo station
    @Volatile var targetRateHz = 2_000_000        // 2 Msps — the Pro-clean rate (2.4 Msps gave all-zeros on the Pro)
    /** Total front-end gain in tenths of a dB; used only when no per-stage override is set. */
    @Volatile var targetGainTenthDb = 480
    // Explicit per-stage gain override (>=0 wins over the targetGainTenthDb split). The engine always sets these:
    // radio = user's amp/LNA/VGA (default LNA 24 / VGA 24 / amp OFF), ADS-B = Mayhem's proven LNA 32 / VGA 32 / amp ON.
    @Volatile var ovrLnaDb = 24
    @Volatile var ovrVgaDb = 24
    @Volatile var ovrAmp = 0                      // 1=on, 0=off, -1=derive from targetGainTenthDb
    /** Antenna port power (libhackrf hackrf_set_antenna_enable): 3.3 V for an inline LNA. Off at every connect. */
    @Volatile var biasT = false
    /** Baseband filter in hertz, or 0 to follow the sample rate (the largest bandwidth under it, as libhackrf does). */
    @Volatile var bbFilterHz = 0
    /** Crystal correction in parts per million: every tune, receive and transmit, is moved to cancel it. */
    @Volatile var ppm = 0

    /** Board id / firmware string read at bring-up, for the UI. */
    @Volatile var boardLabel = ""; private set

    /** A transmission: the driver leaves RX, streams signed-int8 IQ from [fill] (return bytes written, 0 = done)
     *  on the bulk-OUT pipe at [rateHz] / [freqHz] with TX VGA [txVgaDb] (0..47) and the amp, then brings RX back. */
    class TxJob(val label: String, val freqHz: Long, val rateHz: Int, val txVgaDb: Int, val amp: Boolean, val fill: (ByteArray) -> Int, val onDone: (String?) -> Unit)
    private val txSlot = TxSlot()
    @Volatile private var txCancel = false
    @Volatile var txActive = false; private set
    /** Queue a transmission; the RX loop picks it up between buffers. False if the radio isn't running or busy. */
    fun transmit(job: TxJob): Boolean { if (!running || !txSlot.idle || txActive) return false; txCancel = false; return txSlot.offer(job) }
    fun abortTx() { txCancel = true }
    /** A hop the transmit loop applies before the next buffer goes out (0: none). */
    @Volatile private var txHop = 0L
    /** Move the transmitter mid-transmission (the frequency hopper). */
    fun retuneTx(hz: Long) { if (txActive) txHop = hz }
    @Volatile var firmware = ""; private set

    // libhackrf vendor request codes (hackrf.h, enum hackrf_vendor_request)
    private const val REQ_SET_TRANSCEIVER_MODE = 1
    private const val REQ_SAMPLE_RATE_SET = 6
    private const val REQ_BASEBAND_FILTER_BW_SET = 7
    private const val REQ_BOARD_ID_READ = 14
    private const val REQ_VERSION_STRING_READ = 15
    private const val REQ_BOARD_REV_READ = 45
    private const val REQ_SET_FREQ = 16
    private const val REQ_AMP_ENABLE = 17
    private const val REQ_SET_LNA_GAIN = 19
    private const val REQ_SET_VGA_GAIN = 20
    private const val REQ_ANTENNA_ENABLE = 23
    private const val REQ_SET_HW_SYNC_MODE = 29
    private const val TRANSCEIVER_MODE_OFF = 0
    private const val TRANSCEIVER_MODE_RECEIVE = 1
    private const val TRANSCEIVER_MODE_TRANSMIT = 2
    private const val REQ_SET_TXVGA_GAIN = 21

    private const val CTRL_IN = 0xC0
    private const val CTRL_OUT = 0x40
    private const val CTRL_TIMEOUT = 300
    private const val FREQ_ONE_MHZ = 1_000_000L
    /** No IQ buffer for this long in the stream loop: the request pool is dead — it only ever shrinks, since a
     *  failed requeue closes its slot for good — so run() is handed control to rebuild it. */
    private const val STALL_MS = 2000L

    /** The MAX2837's baseband filter bandwidths (libhackrf max2837_ft), in hertz, ascending. */
    val BB_FILTER_BW = intArrayOf(
        1_750_000, 2_500_000, 3_500_000, 5_000_000, 5_500_000, 6_000_000, 7_000_000, 8_000_000,
        9_000_000, 10_000_000, 12_000_000, 14_000_000, 15_000_000, 20_000_000, 24_000_000, 28_000_000
    )

    private lateinit var conn: UsbDeviceConnection
    /** The frequency the radio has actually been set to, so a sweep knows when its retune has landed. */
    @Volatile var appliedFreq = 0L; private set
    /** Exactly what was last written to the radio (null: nothing yet, or a transmission changed it). */
    private var applied: RxSettings? = null

    /** Everything the radio is told in receive, read from the live controls at one instant. The engine moves those controls
     *  from other threads, often several in a row (an app switch sets the rate twice and the gains three times), so a pass that
     *  re-read a control after writing it could record a value it never sent, and then never send it: the radio stayed at the
     *  old rate or gain while the app believed the new one. Every write comes from one snapshot, and the snapshot is what is recorded. */
    data class RxSettings(
        val rateHz: Int, val freqHz: Long,
        /** The baseband filter set by hand, 0 = follow the rate. */
        val bbHz: Int,
        val gainTenthDb: Int, val lna: Int, val vga: Int,
        /** 1 on, 0 off, -1 derived from gainTenthDb. */
        val amp: Int,
        val bias: Boolean,
        /** Crystal correction, ppm. */
        val ppm: Int = 0,
    )
    /** One step of a receive retune, in the order it is sent. */
    sealed class RxWrite {
        data class SampleRate(val hz: Int) : RxWrite()
        data class BasebandFilter(val hz: Int) : RxWrite()
        data class AntennaPower(val on: Boolean) : RxWrite()
        /** The Pro's cache-busting pair (1 MHz off, then the target). */
        data class Retune(val hz: Long) : RxWrite()
        data class Gains(val amp: Boolean, val lna: Int, val vga: Int) : RxWrite()
    }

    fun snapshot() = RxSettings(targetRateHz, targetFreqHz, bbFilterHz, targetGainTenthDb, ovrLnaDb, ovrVgaDb, ovrAmp, biasT, ppm)

    /** The writes that take the radio from what it was last told ([have]) to [want], or every one of them when nothing was. */
    fun retunePlan(want: RxSettings, have: RxSettings?): List<RxWrite> {
        val rate = have == null || have.rateHz != want.rateHz
        val freq = have == null || have.freqHz != want.freqHz || have.ppm != want.ppm
        val bb = have == null || have.bbHz != want.bbHz
        val bias = have == null || have.bias != want.bias
        val gain = have == null || have.gainTenthDb != want.gainTenthDb || have.lna != want.lna || have.vga != want.vga || have.amp != want.amp
        val w = ArrayList<RxWrite>()
        if (rate) w.add(RxWrite.SampleRate(want.rateHz))
        if (rate || bb) w.add(RxWrite.BasebandFilter(bbFor(want)))
        if (bias) w.add(RxWrite.AntennaPower(want.bias))
        // Any freq or rate change gets the cache-bust re-tune so the Pro's FPGA quarter shift is re-programmed: without it a
        // mid-stream mode switch (radio to ADS-B) retunes to 1090 but leaves the quarter shift stale, and no aircraft.
        if (freq || rate) w.add(RxWrite.Retune(want.freqHz))
        if (gain) { val g = gainStages(want); w.add(RxWrite.Gains(g.first, g.second, g.third)) }
        return w
    }
    private var dbgBuffers = 0    // one-shot raw-buffer probe counter (first few RX buffers logged)
    private var zeroHintShown = false   // one-shot "all-zero RX" hint per connect

    /** Blocking: opens the device, brings the radio up and streams IQ until [abort] or an error. Run on a
     *  dedicated thread. [onStatus] receives short human-readable state lines for the UI. */
    fun run(ctx: Context, device: UsbDevice, onStatus: (String) -> Unit) {
        if (running) return
        running = true; stop = false
        appliedFreq = 0L; applied = null; dbgBuffers = 0; zeroHintShown = false
        SdrEngine.syncDriver()   // pull the engine's current mode/freq/gain into our target fields before bring-up
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        var c = mgr.openDevice(device) ?: run { onStatus("HackRF: couldn't open device"); running = false; return }
        conn = c
        val reopenTimes = ArrayList<Long>()
        try {
            val ports = claimPorts(c, device) ?: run { Diag.log("HackRF: no bulk-IN endpoint"); onStatus("HackRF: no IQ endpoint"); return }
            var rx = ports.first
            var epTx = ports.second
            Diag.log("HackRF: RX endpoint=0x%02x interfaces=%d (expect ep 0x81)".format(rx.address, device.interfaceCount))
            // NOTE: no CLEAR_FEATURE(HALT) here — libhackrf never issues one; it only perturbs the endpoint.

            Diag.log("=== HackRF bring-up (raw SDR, userspace libhackrf port) ===")
            onStatus("HackRF · initializing…")
            // Presence probe: BOARD_ID_READ answers a small board id on a genuine HackRF (see boardName). This
            // is how a HackRF Pro (board id 5 "Praline") is identified — it shares the HackRF One USB PID (0x6089)
            // and the same libhackrf command set, so this one driver handles One / One r9 / Pro / Jawbreaker / rad1o.
            val boardId = readBoardId()
            boardLabel = boardName(boardId)
            SdrEngine.onBoard()
            Diag.log("HackRF: board id = $boardId ($boardLabel)")
            // Read-backs prove the control plane round-trips AND pin the exact firmware. A non-empty version string
            // here = host↔device control works, so any RX failure is downstream in the RF/mixer path, not transport.
            firmware = readVersionString()
            Diag.log("HackRF: fw='$firmware' boardRev=${readBoardRev()}")

            while (!stop) {
                bringUpRx(onStatus)
                // Another rate wants another pool: straight back in. A stall means the pool is dead.
                var end = streamLoop(c, rx, onStatus)
                while (end == StreamEnd.RATE && !stop && txSlot.idle) end = streamLoop(c, rx, onStatus)
                if (end == StreamEnd.STALL && !stop && txSlot.idle) {
                    // A stream that stops delivering has only ever been fixed by a fresh open of the radio (what
                    // reconnecting by hand did), so reopen it. Each rebuild can park the requests that never came
                    // back — UsbRequests never closes an in-flight one, since closing it crashes the next wait — so
                    // only a burst, more than 6 in 10 s, means the radio has really failed.
                    val now = System.currentTimeMillis()
                    reopenTimes.removeAll { now - it >= 10_000L }
                    reopenTimes.add(now)
                    if (reopenTimes.size > 6) {
                        Diag.log("HackRF: reopened the radio 6 times in 10 s and it still fails — stopping")
                        onStatus("HackRF: stopped streaming — replug it")
                        break
                    }
                    Diag.log("HackRF: no IQ for ${STALL_MS} ms — reopening the radio (${reopenTimes.size} in 10 s)")
                    runCatching { c.releaseInterface(device.getInterface(0)) }
                    runCatching { c.close() }
                    Thread.sleep(100)
                    val nc = mgr.openDevice(device)
                    if (nc == null) { Diag.log("HackRF: could not reopen the radio"); onStatus("HackRF: lost the radio, replug it"); break }
                    c = nc; conn = nc
                    val np = claimPorts(nc, device)
                    if (np == null) { Diag.log("HackRF: no bulk-IN endpoint after reopening"); onStatus("HackRF: no IQ endpoint, replug it"); break }
                    rx = np.first; epTx = np.second
                    continue
                }
                val job = txSlot.take() ?: break
                // a stop that raced the queue never reaches doTransmit: complete the job here or Tx stays
                // "already transmitting" until the process dies
                if (stop) { job.onDone("stopped"); break }
                doTransmit(c, epTx, job, onStatus)
            }
        } catch (t: Throwable) {
            Diag.log("HackRF error: ${t.message}")
            onStatus("HackRF stopped: ${t.message}")
        } finally {
            // a job still queued as the driver died never reaches doTransmit: complete it or Tx stays
            // "already transmitting" forever. The loop takes a job off the slot before doTransmit runs, so a
            // job doTransmit already finished is never told twice. Every step below catches its own failure: a
            // throwing callback must not skip the radio going OFF, the DC bias dropping, or running = false.
            runCatching { txSlot.take()?.onDone("stopped") }.onFailure { Diag.log("HackRF: TX completion failed — ${it.message}") }
            runCatching { SdrEngine.setActive(false) }.onFailure { Diag.log("HackRF: engine stop failed — ${it.message}") }
            runCatching { setTransceiverMode(TRANSCEIVER_MODE_OFF) }.onFailure { Diag.log("HackRF: transceiver OFF failed — ${it.message}") }
            // Never leave DC on the antenna port after we let go of the radio.
            if (biasT || applied?.bias == true) runCatching { setAntennaPower(false) }.onFailure { Diag.log("HackRF: DC bias drop failed — ${it.message}") }
            applied = null
            runCatching { c.close() }
            running = false
            Diag.log("HackRF: RX loop stopped")
        }
    }

    /** Claim interface 0 and find its bulk endpoints: the IQ one (required) and the TX one (may be absent). */
    private fun claimPorts(c: UsbDeviceConnection, device: UsbDevice): Pair<UsbEndpoint, UsbEndpoint?>? {
        val intf = device.getInterface(0)
        c.claimInterface(intf, true)
        var epRx: UsbEndpoint? = null
        var epTx: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN && epRx == null) epRx = ep
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_OUT && epTx == null) epTx = ep
        }
        return epRx?.let { it to epTx }
    }

    /** RX bring-up: clean slate, configure, RECEIVE, then the Pro's cache-busting re-tune. Re-run after every TX. */
    private fun bringUpRx(onStatus: (String) -> Unit) {
        // Clean slate BEFORE configuring: force transceiver OFF, then clear hardware-sync. A HackRF left in a
        // stale RECEIVE (a crashed prior session) makes a second RECEIVE a firmware NO-OP that never re-runs the
        // RX front-end/clock bring-up → it ACKs + streams but delivers ALL ZEROS. And if HW-sync was left
        // enabled, the firmware waits for an external trigger and streams zeros. Both are one-shot fixes;
        // libhackrf is never in these states because it forces OFF on close.
        setTransceiverMode(TRANSCEIVER_MODE_OFF); Thread.sleep(100)   // Pro/Praline FPGA needs longer settle
        setHwSyncMode(false)

        // Config, capturing each control-transfer return code. A negative rc = the transfer FAILED — if the
        // front-end config doesn't land, the ADC streams near-zero IQ (the "all-zeros, iqRMS≈0.85, gain has no
        // effect" symptom). Every value comes from one snapshot of the live controls.
        val want = snapshot()
        val g = gainStages(want)
        val rcSr = setSampleRate(want.rateHz)
        val rcBb = setBasebandFilter(bbFor(want))
        val hz = hackrfTuneHz(want.freqHz, want.ppm)
        val rcFq = setCenterFreq(hz)
        val (rcAmp, rcLna, rcVga) = setGains(g.first, g.second, g.third)
        val rcRx = setTransceiverMode(TRANSCEIVER_MODE_RECEIVE)
        // ★ THE PRO FIX — cache-busting post-RECEIVE re-tune. Source-confirmed against Mayhem radio.cpp
        // (set_tuning_frequency, PRALINE path): the Pro is NOT zero-IF. It tunes the analog passband off-center
        // by Fs/4 and the iCE40 FPGA rotates it back to DC (the "quarter shift", FPGA_REG_RX_PSTEP). Entering RX
        // (set_direction) CLEARS the quarter shift, and ONLY set_tuning_frequency re-applies it — tuning
        // off-center without the rotation puts the signal outside the decimation filter's passband and it
        // disappears entirely (== all-zeros). The firmware's tuning path caches the frequency, so an unchanged
        // re-tune is a NO-OP → write an off-target freq FIRST to bust the cache, THEN the real target. Also
        // re-apply gains (entering RX can reset them on the Pro). Harmless on a standard zero-IF HackRF.
        Thread.sleep(40)
        setCenterFreq(hz + 1_000_000L)   // cache-bust: make the real target below differ from the cached freq
        val rcFq2 = setCenterFreq(hz)     // real target → re-runs tuning AFTER RX → re-programs the FPGA quarter shift
        val (rcAmp2, rcLna2, rcVga2) = setGains(g.first, g.second, g.third)
        setAntennaPower(want.bias)
        appliedFreq = want.freqHz
        applied = want   // a control moved during bring-up differs from this, so the first applyPendingRetune sends it
        Thread.sleep(60)   // RFFC5072 LO relock + FPGA quarter-shift/decim recompute settle before RX reads
        Diag.log("HackRF cfg rc (>=0 ok, <0 FAILED): sampleRate=$rcSr basebandFilter=$rcBb setFreq=$rcFq amp=$rcAmp lna=$rcLna vga=$rcVga rxMode=$rcRx · post-RX cachebust+reassert(freq=$rcFq2 amp=$rcAmp2 lna=$rcLna2 vga=$rcVga2)")
        SdrEngine.sourceLabel = boardLabel
        SdrEngine.onSource(want.rateHz)
        SdrEngine.driftAudio = false   // a USB radio is on the phone's clock: its audio goes out untouched
        SdrEngine.setActive(true)
        Diag.log("HackRF: streaming IQ @ %.3f MHz, %.2f Msps".format(want.freqHz / 1e6, want.rateHz / 1e6))
        onStatus("$boardLabel · %.3f MHz".format(want.freqHz / 1e6))

    }

    /** Transmit one job on the bulk-OUT pipe, then leave the radio OFF for the caller to bring RX back. */
    private fun doTransmit(c: UsbDeviceConnection, epTx: UsbEndpoint?, job: TxJob, onStatus: (String) -> Unit) {
        if (epTx == null) { job.onDone("no bulk-OUT endpoint"); return }
        txActive = true
        SdrEngine.setActive(false)
        var err: String? = null
        try {
            Diag.log("HackRF TX: ${job.label} @ %.4f MHz, %.2f Msps, txvga=%d amp=%s".format(job.freqHz / 1e6, job.rateHz / 1e6, job.txVgaDb, job.amp))
            onStatus("TX · ${job.label}")
            setTransceiverMode(TRANSCEIVER_MODE_OFF); Thread.sleep(50)
            setSampleRate(job.rateHz); setBasebandFilter(bbFilterRoundDownLt(job.rateHz))
            val hz = hackrfTuneHz(job.freqHz, ppm)
            setCenterFreq(hz + 1_000_000L); setCenterFreq(hz)
            setAmp(job.amp); setTxVgaGain(job.txVgaDb.coerceIn(0, 47))
            Thread.sleep(40)
            setTransceiverMode(TRANSCEIVER_MODE_TRANSMIT)
            val buf = ByteArray(16384)
            var sent = 0L
            while (!stop && !txCancel) {
                val n = job.fill(buf)
                if (n <= 0) break
                // a hop asked for while this buffer was made goes out with it (within one buffer, 4 ms at 2 Msps)
                val hop = txHop
                if (hop != 0L) { txHop = 0L; setCenterFreq(hackrfTuneHz(hop, ppm)) }
                val rc = c.bulkTransfer(epTx, buf, n, 1000)
                if (rc < 0) { err = "bulk OUT failed ($rc)"; break }
                sent += rc
            }
            java.util.Arrays.fill(buf, 0)
            repeat(2) { c.bulkTransfer(epTx, buf, buf.size, 500) }
            Diag.log("HackRF TX: done, %.1f MB sent%s".format(sent / 1e6, if (txCancel) " (stopped)" else ""))
        } catch (t: Throwable) {
            err = t.message ?: t.javaClass.simpleName
            Diag.log("HackRF TX failed: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { setTransceiverMode(TRANSCEIVER_MODE_OFF) }
            runCatching { setAmp(false) }
            runCatching { Thread.sleep(60) }
            txActive = false
            appliedFreq = 0L; applied = null
            job.onDone(err ?: if (txCancel) "stopped" else null)   // an abort is never a success
        }
    }

    // ---- IQ streaming (async UsbRequest pool) ----------------------------------------------------------------
    /** Reads kept in flight at [rate], so a stalled moment (a busy audio thread, say) doesn't overflow the radio and
     *  drop samples - the loss bursts heard as audio pops. From 10 Msps up, 32 x 64 KB (52 ms at 20); at the wide
     *  audio rates, 16 x 64 KB (~213 ms at 2.4 Msps) where the phone takes 64 KB reads (Android 9 on); 12 x 16 KB at
     *  the narrow rates where a stall is unlikely and latency matters more. */
    private fun readPool(rate: Int): Pair<Int, Int> =
        if (rate >= 10_000_000 && android.os.Build.VERSION.SDK_INT >= 28) 32 to 65536
        else if (rate >= 10_000_000) 48 to 16384
        else if (rate >= 1_500_000 && android.os.Build.VERSION.SDK_INT >= 28) 16 to 65536
        else 12 to 16384

    /** Why the RX stream loop let go of the radio: a stop or a queued transmission (leave), another sample rate
     *  (another pool), or a dead async pool (a stall — reopen the radio). */
    private enum class StreamEnd { STOP, RATE, STALL }

    /** Streams until stop, a transmission, a rate that wants another pool ([RATE]), or a stall ([STALL]). */
    private fun streamLoop(c: UsbDeviceConnection, rx: UsbEndpoint, onStatus: (String) -> Unit): StreamEnd {
        val rate = applied?.rateHz ?: targetRateHz
        val (nbuf, bufSz) = readPool(rate)
        val buffers = Array(nbuf) { ByteBuffer.allocateDirect(bufSz) }
        val reqs = ArrayList<UsbRequest>(nbuf)
        var ok = true
        for (i in 0 until nbuf) {
            val r = UsbRequest()
            val init = runCatching { r.initialize(c, rx) }
            if (!init.getOrDefault(false)) {
                ok = false
                Diag.log("HackRF: request $i/$nbuf initialize failed — ${init.exceptionOrNull()?.javaClass?.simpleName ?: "returned false"}")
                runCatching { r.close() }
                break
            }
            r.clientData = i; buffers[i].clear()
            val queued = runCatching { r.queue(buffers[i]) }
            if (!queued.getOrDefault(false)) {
                ok = false
                Diag.log("HackRF: request $i/$nbuf queue failed — ${queued.exceptionOrNull()?.javaClass?.simpleName ?: "returned false"}")
                runCatching { r.close() }   // a request that never queued is not left for the finalizer
                break
            }
            reqs.add(r)
        }
        if (!ok) {
            UsbRequests.drainAndClose(c, reqs)
            streamLoopSync(c, rx, onStatus); return StreamEnd.STOP
        }
        val scratch = ByteArray(bufSz)
        var lastStatus = 0L
        // The pool only ever shrinks: a requeue that fails closes its slot for good, and once no requests are left
        // every wait below times out and the loop would spin silently forever — no data, no status, no retry.
        // StreamStall remembers when a buffer last arrived: none for 2 s, or a long run of empty waits, and control
        // goes back to run(), which re-enters here with a fresh pool.
        val stall = StreamStall(STALL_MS, System.currentTimeMillis())
        SdrEngine.streamStart(rate, nbuf * bufSz / 2, bufSz / 2)
        try {
            while (!stop && txSlot.idle) {
                if (stall.stalled(System.currentTimeMillis())) return StreamEnd.STALL
                if (applyPendingRetune(onStatus)) {
                    val now = applied?.rateHz ?: rate
                    if (readPool(now) != readPool(rate)) return StreamEnd.RATE
                    SdrEngine.streamStart(now, nbuf * bufSz / 2, bufSz / 2)
                }
                val req = try { c.requestWait(100L) } catch (e: TimeoutException) { null }
                if (req == null) { stall.emptyWait(); if (stall.stalled(System.currentTimeMillis())) return StreamEnd.STALL; continue }
                stall.request()
                val idx = req.clientData as? Int ?: -1
                if (idx in 0 until nbuf) {
                    val b = buffers[idx]
                    val n = b.position()
                    var len = 0
                    if (n in 1..bufSz) {
                        b.rewind(); b.get(scratch, 0, n); len = n
                        // One-shot raw-buffer probe on the RAW signed samples (before conversion): are they literal
                        // zeros (RX/clock not sampling) or real data we're misreading? Logs the first few buffers.
                        if (dbgBuffers < 3) {
                            dbgBuffers++
                            var nz = 0; var mn = 127; var mx = -128
                            val hex = StringBuilder()
                            for (k in 0 until n) { val v = scratch[k].toInt(); if (v != 0) nz++; if (v < mn) mn = v; if (v > mx) mx = v }
                            for (k in 0 until minOf(16, n)) hex.append("%02x ".format(scratch[k].toInt() and 0xff))
                            Diag.log("HackRF raw: n=$n nonZero=$nz/$n min=$mn max=$mx first16=[$hex]")
                            if (!zeroHintShown && nz * 50 < n) {
                                zeroHintShown = true
                                Diag.log("HackRF: RX is all-zero samples — front-end delivering nothing. Check the antenna and a data-capable OTG cable / powered hub. (A HackRF Pro inside a PortaPack running Mayhem streams zeros to a raw-SDR host until the device is put in on-screen 'HackRF' mode.)")
                                onStatus("HackRF: no signal, check the antenna, the cable and PortaPack mode")
                            }
                        }
                        for (k in 0 until n) scratch[k] = (scratch[k].toInt() xor 0x80).toByte()   // signed int8 → offset-128 uint8
                    }
                    b.clear()
                    if (!runCatching { req.queue(b) }.getOrDefault(false)) {
                        Diag.log("HackRF: requeue slot $idx failed — rebuilding it")
                        runCatching { req.close() }
                        val nr = UsbRequest()
                        val init = runCatching { nr.initialize(c, rx) }
                        if (init.getOrDefault(false)) {
                            nr.clientData = idx; b.clear()
                            val queued = runCatching { nr.queue(b) }
                            if (queued.getOrDefault(false)) reqs[idx] = nr
                            else {
                                runCatching { nr.close() }
                                Diag.log("HackRF: rebuilt slot $idx queue failed — ${queued.exceptionOrNull()?.javaClass?.simpleName ?: "returned false"}; the pool is one smaller")
                            }
                        } else {
                            Diag.log("HackRF: rebuilt slot $idx initialize failed — ${init.exceptionOrNull()?.javaClass?.simpleName ?: "returned false"}; the pool is one smaller")
                        }
                    }
                    if (len > 0) { stall.data(System.currentTimeMillis()); runCatching { SdrEngine.onIq(scratch, len) } }
                    val now = System.currentTimeMillis()
                    if (now - lastStatus > 1000L) { lastStatus = now; onStatus("$boardLabel · %.3f MHz".format(appliedFreq / 1e6)) }
                }
            }
        } finally {
            UsbRequests.drainAndClose(c, reqs)
        }
        return StreamEnd.STOP
    }

    private fun streamLoopSync(c: UsbDeviceConnection, rx: UsbEndpoint, onStatus: (String) -> Unit) {
        Diag.log("HackRF: async RX unavailable — synchronous fallback")
        val buf = ByteArray(16384)
        SdrEngine.streamStart(applied?.rateHz ?: targetRateHz, buf.size / 2, buf.size / 2)
        while (!stop && txSlot.idle) {
            if (applyPendingRetune(onStatus)) SdrEngine.streamStart(applied?.rateHz ?: targetRateHz, buf.size / 2, buf.size / 2)
            val n = c.bulkTransfer(rx, buf, buf.size, 500)
            if (n > 0) {
                for (k in 0 until n) buf[k] = (buf[k].toInt() xor 0x80).toByte()
                runCatching { SdrEngine.onIq(buf, n) }
            }
        }
    }

    /** Apply any freq / rate / gain change the engine requested since the last buffer (retune between buffers so
     *  IQ never straddles a tune). */
    private fun applyPendingRetune(onStatus: (String) -> Unit): Boolean {
        // The controls are read once, written from that one reading and recorded as sent; a control moved meanwhile
        // differs from the record and goes out on the next pass.
        val want = snapshot()
        val plan = retunePlan(want, applied)
        if (plan.isEmpty()) return false
        for (w in plan) when (w) {
            is RxWrite.SampleRate -> runCatching { setSampleRate(w.hz); SdrEngine.onSource(w.hz) }
            is RxWrite.BasebandFilter -> runCatching { setBasebandFilter(w.hz) }
            is RxWrite.AntennaPower -> runCatching { setAntennaPower(w.on) }
            is RxWrite.Retune -> {
                val hz = hackrfTuneHz(w.hz, want.ppm)
                runCatching { setCenterFreq(hz + 1_000_000L); setCenterFreq(hz) }
                appliedFreq = w.hz
                Thread.sleep(50)   // let the RFFC5072 LO relock + FPGA quarter-shift/decim settle before the next read
                onStatus("$boardLabel · %.3f MHz".format(w.hz / 1e6))
            }
            is RxWrite.Gains -> runCatching { setGains(w.amp, w.lna, w.vga) }
        }
        applied = want
        // a new rate, and a retune's settling pause, are not lost samples
        return plan.any { it is RxWrite.SampleRate || it is RxWrite.Retune }
    }

    // ================= HackRF vendor protocol (libhackrf hackrf.c) =================

    private fun readBoardId(): Int {
        val b = ByteArray(1)
        val r = conn.controlTransfer(CTRL_IN, REQ_BOARD_ID_READ, 0, 0, b, 1, CTRL_TIMEOUT)
        return if (r == 1) b[0].toInt() and 0xff else -1
    }
    // libhackrf hackrf_board_id enum: 0 Jellybean, 1 Jawbreaker, 2 HackRF One (OG), 3 rad1o, 4 HackRF One r9,
    // 5 Praline = HackRF Pro. All speak the same vendor protocol, so this driver drives them all.
    private fun boardName(id: Int) = when (id) {
        0 -> "Jellybean"; 1 -> "Jawbreaker"; 2 -> "HackRF One"; 3 -> "rad1o"; 4 -> "HackRF One r9"; 5 -> "HackRF Pro"; else -> "HackRF?"
    }

    /** Firmware version string (VERSION_STRING_READ) — proves control round-trips + identifies the firmware. */
    private fun readVersionString(): String {
        val b = ByteArray(255)
        val r = runCatching { conn.controlTransfer(CTRL_IN, REQ_VERSION_STRING_READ, 0, 0, b, b.size, CTRL_TIMEOUT) }.getOrDefault(-1)
        return if (r > 0) String(b, 0, r, Charsets.US_ASCII).trim() else "?(rc=$r)"
    }
    /** Board revision byte (BOARD_REV_READ); -1 if the request isn't supported by this firmware. */
    private fun readBoardRev(): Int {
        val b = ByteArray(1)
        val r = runCatching { conn.controlTransfer(CTRL_IN, REQ_BOARD_REV_READ, 0, 0, b, 1, CTRL_TIMEOUT) }.getOrDefault(-1)
        return if (r == 1) b[0].toInt() and 0xff else -1
    }

    private fun setTransceiverMode(mode: Int): Int =
        ctrl(CTRL_OUT, REQ_SET_TRANSCEIVER_MODE, mode, 0, null, 0, "TRXMODE")

    /** Hardware-sync (external trigger) mode. We always disable it — if a prior app left it on, the firmware
     *  waits for a trigger and streams zeros. */
    private fun setHwSyncMode(on: Boolean): Int =
        ctrl(CTRL_OUT, REQ_SET_HW_SYNC_MODE, if (on) 1 else 0, 0, null, 0, "HWSYNC")

    /** Control-transfer wrapper: logs the EXACT request/wValue/wIndex/data/rc of every RF-config transfer so a
     *  diag capture shows precisely what the host sent (to diff against libhackrf when RX comes up all-zero).
     *  Volume is low — config transfers only happen at bring-up + on a user retune, never per IQ buffer. */
    private fun ctrl(dir: Int, req: Int, wValue: Int, wIndex: Int, data: ByteArray?, len: Int, tag: String): Int {
        val rc = conn.controlTransfer(dir, req, wValue, wIndex, data, len, CTRL_TIMEOUT)
        val hex = if (data != null && len > 0) " data=[" + (0 until minOf(len, 8)).joinToString(" ") { "%02x".format(data[it].toInt() and 0xff) } + "]" else ""
        Diag.log("HackRF tx %-9s %s req=%d wV=0x%04x wI=0x%04x len=%d rc=%d%s".format(
            tag, if (dir == CTRL_IN) "IN " else "OUT", req, wValue, wIndex, len, rc, hex))
        return rc
    }

    /** SAMPLE_RATE_SET carries {uint32 freq_hz, uint32 divider} little-endian; we use divider=1. The baseband
     *  filter is set separately by the caller (so each return code can be checked independently). */
    private fun setSampleRate(rate: Int): Int {
        val d = ByteArray(8)
        putLe32(d, 0, rate); putLe32(d, 4, 1)
        return ctrl(CTRL_OUT, REQ_SAMPLE_RATE_SET, 0, 0, d, 8, "SAMPLERATE")
    }

    private fun setBasebandFilter(bwHz: Int): Int =
        ctrl(CTRL_OUT, REQ_BASEBAND_FILTER_BW_SET, bwHz and 0xffff, (bwHz shr 16) and 0xffff, null, 0, "BBFILTER")
    /** Largest supported baseband bandwidth strictly less than [rate] (falls back to the smallest). */
    fun bbFilterRoundDownLt(rate: Int): Int {
        var chosen = BB_FILTER_BW[0]
        for (bw in BB_FILTER_BW) { if (bw < rate) chosen = bw else break }
        return chosen
    }

    /** The baseband filter for a setting: the one set by hand, else the largest under the rate (libhackrf's rule). */
    /** What to ask the radio for so it lands on [hz] when its crystal runs [ppm] fast. */
    fun hackrfTuneHz(hz: Long, ppm: Int): Long = Math.round(hz / (1 + ppm / 1e6))
    fun bbFor(s: RxSettings): Int = if (s.bbHz > 0) s.bbHz else bbFilterRoundDownLt(s.rateHz)

    /** Antenna port power on or off (ANTENNA_ENABLE, OUT with the value in wValue and no data stage). */
    private fun setAntennaPower(on: Boolean): Int = ctrl(CTRL_OUT, REQ_ANTENNA_ENABLE, if (on) 1 else 0, 0, null, 0, "ANTPOWER")

    /** SET_FREQ carries {uint32 freq_mhz, uint32 freq_hz} little-endian (freq = mhz*1e6 + hz). */
    private fun setCenterFreq(freqHz: Long): Int {
        val mhz = (freqHz / FREQ_ONE_MHZ)
        val hz = (freqHz - mhz * FREQ_ONE_MHZ)
        val d = ByteArray(8)
        putLe32(d, 0, mhz.toInt()); putLe32(d, 4, hz.toInt())
        return ctrl(CTRL_OUT, REQ_SET_FREQ, 0, 0, d, 8, "SETFREQ")
    }

    // ---- Gain: amp(0/14) + LNA(0..40/8) + VGA(0..62/2) — the MAX2837 stages Mayhem's receiver_model surfaces ----
    /** Returns (ampRc, lnaRc, vgaRc) — the three control-transfer results, for the config diagnostic. */
    /** The three stages (amp, LNA, VGA) a setting asks for: the per-stage override when set (the normal path, the engine
     *  always sets all three), else a split of the single total. */
    fun gainStages(s: RxSettings): Triple<Boolean, Int, Int> {
        if (s.lna >= 0) return Triple(s.amp > 0, s.lna.coerceIn(0, 40) and 0x07.inv(), s.vga.coerceIn(0, 62) and 0x01.inv())
        // Fallback split of a single total across LNA + VGA, amp OFF: the +14 dB amp overloads strong FM
        // broadcast (ADC rails → silence/static), so it is never switched on implicitly.
        val total = (s.gainTenthDb / 10).coerceIn(0, 40 + 62)
        val lna = (total / 2).coerceIn(0, 40) and 0x07.inv()
        val vga = (total - lna).coerceIn(0, 62) and 0x01.inv()
        return Triple(false, lna, vga)
    }
    private fun setGains(amp: Boolean, lna: Int, vga: Int) = Triple(setAmp(amp), setLnaGain(lna), setVgaGain(vga))
    private fun setAmp(on: Boolean): Int =
        ctrl(CTRL_OUT, REQ_AMP_ENABLE, if (on) 1 else 0, 0, null, 0, "AMP")
    private fun setLnaGain(db: Int): Int =
        ctrl(CTRL_IN, REQ_SET_LNA_GAIN, 0, db and 0xffff, ByteArray(1), 1, "LNA")   // RF LNA (IN, 1-byte ack)
    private fun setVgaGain(db: Int): Int =
        ctrl(CTRL_IN, REQ_SET_VGA_GAIN, 0, db and 0xffff, ByteArray(1), 1, "VGA")   // baseband VGA (IN, 1-byte ack)
    private fun setTxVgaGain(db: Int): Int =
        ctrl(CTRL_IN, REQ_SET_TXVGA_GAIN, 0, db and 0xffff, ByteArray(1), 1, "TXVGA")   // TX IF gain 0..47 (IN, 1-byte ack)

    private fun putLe32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xff).toByte()
        b[off + 1] = ((v shr 8) and 0xff).toByte()
        b[off + 2] = ((v shr 16) and 0xff).toByte()
        b[off + 3] = ((v shr 24) and 0xff).toByte()
    }
}

/**
 * The single TX job handed from transmit() to the RX loop. Taking it off the slot transfers the job's completion to
 * the taker, so a stop racing the queue and the driver teardown can never both call onDone on it.
 */
internal class TxSlot {
    @Volatile private var job: HackRfOne.TxJob? = null
    /** True when no transmission is waiting (the stream loops run only then). */
    val idle: Boolean get() = job == null
    /** Queue a job; false when one is already waiting. */
    fun offer(j: HackRfOne.TxJob): Boolean {
        if (job != null) return false
        job = j
        return true
    }
    /** Take the waiting job; null when there is none, and only the taker completes it. */
    fun take(): HackRfOne.TxJob? {
        val j = job
        job = null
        return j
    }
}

/**
 * Stall decision for HackRfOne.streamLoop: the async request pool only ever shrinks, so no buffer for [stallMs] or a
 * long run of empty requestWait passes means it is dead and the loop must hand control back to run(), which reopens
 * the radio.
 */
internal class StreamStall(private val stallMs: Long, nowMs: Long) {
    private var lastData = nowMs
    private var emptyWaits = 0
    /** A rebuild is due: silence past the limit, or a run of timeouts with no request at all. */
    fun stalled(nowMs: Long): Boolean = nowMs - lastData > stallMs || emptyWaits >= EMPTY_WAITS
    /** A requestWait pass that returned null. */
    fun emptyWait() { emptyWaits++ }
    /** A request arrived (with or without data): the loop is alive, so the timeout run starts over. */
    fun request() { emptyWaits = 0 }
    /** An IQ buffer arrived. */
    fun data(nowMs: Long) { lastData = nowMs }
    companion object { const val EMPTY_WAITS = 200 }
}
