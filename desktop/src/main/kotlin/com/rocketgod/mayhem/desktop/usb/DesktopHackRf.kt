package com.rocketgod.mayhem.desktop.usb

import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.platform.CorePlatform
import org.usb4java.BufferUtils
import org.usb4java.ConfigDescriptor
import org.usb4java.Device
import org.usb4java.DeviceDescriptor
import org.usb4java.DeviceHandle
import org.usb4java.DeviceList
import org.usb4java.LibUsb
import java.nio.ByteBuffer
import java.nio.IntBuffer
import kotlin.math.roundToLong

/**
 * Desktop HackRF One receive transport: the same vendor protocol the Android driver speaks, carried by usb4java
 * (libusb 1.0) instead of `android.hardware.usb`.
 *
 * The USB vendor protocol is ported VERBATIM from libhackrf (host/libhackrf/src/hackrf.c) through
 * `app/.../usb/HackRfOne.kt`. Key facts:
 *  - vendor control transfers: bmRequestType IN=0xC0 / OUT=0x40, RECIPIENT_DEVICE; the request byte selects op.
 *  - SET_FREQ (16) and SAMPLE_RATE_SET (6) carry an 8-byte LITTLE-ENDIAN struct as the data stage.
 *  - BASEBAND_FILTER_BANDWIDTH_SET (7) splits the 32-bit bandwidth across wValue (low16) / wIndex (high16).
 *  - LNA/VGA gain are IN transfers carrying the value in wIndex and returning a 1-byte ack; AMP and
 *    TRANSCEIVER_MODE are OUT with the value in wValue and no data stage.
 *  - HackRF streams SIGNED 8-bit IQ; [SdrEngine] wants offset-128 uint8, so each byte is XORed with 0x80.
 *
 * Reads are synchronous (one blocking bulk-IN transfer per buffer): on a desktop the receiver loop owns its thread,
 * and a timeout is a plain retry. The live-control fields below are what the engine (and, once wired, the desktop
 * [com.rocketgod.mayhem.core.platform.RadioControl]) mutates; the RX loop applies any pending change between buffers
 * so IQ never straddles a tune. No transmit path: [txActive] is always false here.
 */
object DesktopHackRf {
    @Volatile var running = false; private set
    @Volatile var shutdownIssue: String? = null; private set
    @Volatile private var stop = false

    /** Clears the abort latch for a new session; must happen before spawning the worker so a later [abort] is not lost. */
    fun prepare() { stop = false }

    /** Stops the session; the RX loop leaves between buffers. Sticky until the next [prepare]. */
    fun abort() { stop = true }

    // ---- Live control (set by the engine via RadioControl; applied by the RX loop) --------------------------------
    @Volatile var targetFreqHz = 92_300_000L      // default: FM broadcast demo station
    @Volatile var targetRateHz = 2_000_000        // 2 Msps — the Pro-clean rate
    /** Total front-end gain in tenths of a dB; used only when no per-stage override is set. */
    @Volatile var targetGainTenthDb = 480
    /** Explicit per-stage gain override (>=0 wins over the [targetGainTenthDb] split). */
    @Volatile var ovrLnaDb = 24
    @Volatile var ovrVgaDb = 24
    @Volatile var ovrAmp = 0                      // 1=on, 0=off, -1=derive from targetGainTenthDb
    /** Antenna port power (libhackrf hackrf_set_antenna_enable): 3.3 V for an inline LNA. Off at every connect. */
    @Volatile var biasT = false
    /** Baseband filter in hertz, or 0 to follow the sample rate (the largest bandwidth under it). */
    @Volatile var bbFilterHz = 0
    /** Crystal correction in parts per million: every tune and receive is moved to cancel it. */
    @Volatile var ppm = 0

    /** Board id / firmware strings read at bring-up, for the UI and the log. */
    @Volatile var boardLabel = ""; private set
    @Volatile var firmware = ""; private set

    /** No transmit path on the desktop yet: a receiver-only session, so the engine never waits for one. */
    @Volatile var txActive = false; private set

    /** The frequency the radio has actually been set to, so a sweep knows when its retune has landed. */
    @Volatile var appliedFreq = 0L; private set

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

    private const val CTRL_IN = 0xC0.toByte()
    private const val CTRL_OUT = 0x40.toByte()
    private const val CTRL_TIMEOUT = 300L
    private const val FREQ_ONE_MHZ = 1_000_000L

    /** Bulk-IN read timeout; a timeout is normal (nothing sampled yet) and the loop simply reads again. */
    private const val BULK_TIMEOUT_MS = 500L
    /** No samples for this long ends the session (the RX stall tracked in upstream issue #25). */
    private const val RX_WATCHDOG_MS = 2_000L
    /** Consecutive buffers whose IQ consumer threw before the session is ended. */
    private const val ONIQ_FAIL_LIMIT = 8
    /** Consecutive failed [applyPending] passes that end the session as stuck. */
    private const val APPLY_FAIL_LIMIT = 20
    /** A stuck streak must also have lasted this long, so a short blip is not fatal (~20 stalled reads). */
    private const val APPLY_FAIL_MS = 10_000L
    /** Placeholder recorded in [applied] for a setting whose control write failed, so it is retried. */
    private const val UNWRITTEN = Int.MIN_VALUE

    private const val VID_HACKRF = 0x1d50
    /** HackRF One (`0x6089`), Jawbreaker (`0x604b`), rad1o (`0xcc15`). */
    private val PIDS = setOf(0x6089, 0x604b, 0xcc15)

    /** The MAX2837's baseband filter bandwidths (libhackrf max2837_ft), in hertz, ascending. */
    val BB_FILTER_BW = intArrayOf(
        1_750_000, 2_500_000, 3_500_000, 5_000_000, 5_500_000, 6_000_000, 7_000_000, 8_000_000,
        9_000_000, 10_000_000, 12_000_000, 14_000_000, 15_000_000, 20_000_000, 24_000_000, 28_000_000
    )

    /** Everything the radio is told in receive, read from the live controls at one instant. The engine moves those
     *  controls from other threads, so a pass that re-read a control after writing it could record a value it never
     *  sent; every write comes from one snapshot, and the snapshot is what is recorded. */
    private data class RxSettings(
        val rateHz: Int, val freqHz: Long, val bbHz: Int, val gainTenthDb: Int,
        val lna: Int, val vga: Int,
        /** 1 on, 0 off, -1 derived from [gainTenthDb]. */
        val amp: Int,
        val bias: Boolean, val ppm: Int = 0,
    )

    /** Exactly what was last written to the radio (null: nothing yet). */
    private var applied: RxSettings? = null

    /** Consecutive [applyPending] passes with a failed control write; a fully successful pass resets it. */
    private var applyFails = 0
    /** When the current failure streak began, so a stuck streak is time-boxed as well as count-boxed. */
    private var applyFailSince = 0L
    /** Set when [applyPending] gave up on a setting it cannot land; the RX loop then ends the session. */
    private var applyStuck = false
    /** True while a retry streak quiets the per-write control log (see [applyPending]). */
    private var ctrlQuiet = false
    /** True once any antenna-power write went to the radio this session, so teardown always attempts OFF. */
    private var antennaTouched = false

    private fun snapshot() = RxSettings(targetRateHz, targetFreqHz, bbFilterHz, targetGainTenthDb, ovrLnaDb, ovrVgaDb, ovrAmp, biasT, ppm)

    /**
     * Blocking: opens the first HackRF on the bus, brings it up and streams IQ until [abort] or an error. Run on a
     * dedicated thread. [onStatus] receives short human-readable state lines for the UI and the log.
     */
    fun start(onStatus: (String) -> Unit) {
        if (running) return
        running = true
        shutdownIssue = null
        appliedFreq = 0L; applied = null
        applyFails = 0; applyFailSince = 0L; applyStuck = false; ctrlQuiet = false; antennaTouched = false
        boardLabel = ""; firmware = ""
        var handle: DeviceHandle? = null
        var claimRc: Int? = null
        var initialized = false
        try {
            // The latch is cleared only by prepare() before the worker starts, so an abort that lands after spawn still wins.
            if (stop) return
            // Pull the engine's current mode/freq/gain into our target fields. If that fails the untouched defaults
            // (92.300 MHz / 2 Msps / LNA 24) would be tuned while the UI shows the user's dial, so abort instead.
            try {
                SdrEngine.syncDriver()
            } catch (t: Exception) {
                val why = describe(t)
                log("syncDriver failed: ${t.javaClass.name}: $why\n${t.stackTraceToString().take(1200)}")
                onStatus("HackRF: cannot read radio settings ($why)")
                return
            }
            val initRc = LibUsb.init(null)
            if (initRc != LibUsb.SUCCESS) {
                log("libusb init failed (${error(initRc)})")
                onStatus("HackRF: libusb init failed (${error(initRc)})")
                return
            }
            initialized = true
            val h = DeviceHandle()
            val opened = openFirst(h, onStatus) { handle = h }
            if (opened == null) {
                onStatus("HackRF: no HackRF found (1d50:6089), or it could not be opened")
                return
            }
            val (epIn, epTx) = opened
            onStatus("HackRF: opened device")
            log("RX endpoint=0x%02x, TX endpoint=%s (expect ep 0x81)".format(epIn.toInt() and 0xff, epTx?.let { "0x%02x".format(it.toInt() and 0xff) } ?: "none"))
            // libusb on Windows cannot claim (WinUSB returns NOT_SUPPORTED); it is also not needed there, so that
            // failure stays a log warning. A busy or otherwise refused interface is surfaced in the status.
            claimRc = LibUsb.claimInterface(h, 0)
            if (claimRc != LibUsb.SUCCESS) {
                if (claimRc == LibUsb.ERROR_NOT_SUPPORTED) {
                    log("claimInterface(0) returned ${error(claimRc)} — continuing (WinUSB needs no claim)")
                } else if (claimRc == LibUsb.ERROR_BUSY) {
                    log("claimInterface(0) failed: interface busy (${error(claimRc)})")
                    onStatus("HackRF: interface busy — close other SDR software")
                } else {
                    log("claimInterface(0) failed (${error(claimRc)})")
                    onStatus("HackRF: cannot claim interface (${error(claimRc)})")
                }
                if (!canControlRadio(claimRc)) return
            }

            onStatus("HackRF · initializing…")
            // Presence probe: BOARD_ID_READ answers a small board id on a genuine HackRF, and identifies a Pro
            val boardId = readBoardId(h)
            boardLabel = boardName(boardId)
            firmware = readVersionString(h)
            log("board id = $boardId ($boardLabel) fw='$firmware' boardRev=${readBoardRev(h)}")
            onStatus("HackRF: $boardLabel, firmware ${firmware.ifEmpty { "?" }}")
            // The engine must know the radio before bring-up: a session that cannot stream or apply Pro
            // gains is not a connection, so a throw here aborts instead of being swallowed.
            try { Radio.attached(Radio.Kind.HACKRF) } catch (t: Exception) {
                log("Radio.attached threw: ${t.javaClass.name}: ${describe(t)}")
                onStatus("HackRF: engine cannot register the radio (${describe(t)})")
                return
            }
            try { SdrEngine.onBoard() } catch (t: Exception) {
                log("SdrEngine.onBoard threw: ${t.javaClass.name}: ${describe(t)}")
                onStatus("HackRF: engine board init failed (${describe(t)})")
                return
            }

            if (!bringUpRx(h, onStatus)) return
            streamLoop(h, epIn, onStatus)
        } catch (t: Throwable) {
            val why = describe(t)
            log("error: ${t.javaClass.name}: $why\n${t.stackTraceToString().take(2000)}")
            onStatus("HackRF stopped: $why")
        } finally {
            // RF state that could not be restored: mode OFF leaving the radio transmitting/receiving, or antenna power
            // leaving 3.3 V on the SMA pin. Both are reported instead of being swallowed; close/exit always run.
            ctrlQuiet = false   // teardown logs fully even if a retry streak had quieted the control log
            val notes = mutableListOf<String>()
            try { SdrEngine.setActive(false) } catch (t: Throwable) { log("setActive(false) threw: ${describe(t)}") }
            val h = handle
            if (h != null) {
                if (canControlRadio(claimRc)) {
                    failure("mode OFF") { setTransceiverMode(h, TRANSCEIVER_MODE_OFF) }?.let { notes += it }
                    // Even an unconfirmed antenna write may have left DC on the port.
                    if (antennaTouched) failure("antenna power OFF") { setAntennaPower(h, false) }?.let { notes += it }
                }
                if (claimRc == LibUsb.SUCCESS) failure("releaseInterface") { LibUsb.releaseInterface(h, 0) }?.let { notes += it }
                voidFailure("close") { LibUsb.close(h) }?.let { notes += it }
            }
            applied = null
            if (initialized) voidFailure("libusb exit") { LibUsb.exit(null) }?.let { notes += it }
            if (notes.isNotEmpty()) {
                val msg = "HackRF: shutdown incomplete (${notes.joinToString(", ")})"
                shutdownIssue = msg
                log(msg)
                runCatching { onStatus(msg) }
            }
            log("RX loop stopped")
            // Publish the teardown outcome before the closing window stops waiting.
            running = false
        }
    }

    // ---- Enumeration ----------------------------------------------------------------------------------------------

    internal fun canControlRadio(rc: Int?) = rc == LibUsb.SUCCESS || rc == LibUsb.ERROR_NOT_SUPPORTED

    /** The first HackRF-shaped device on the bus, opened: matches 1d50:{6089, 604b, cc15}, opens the handle and reads
     *  its bulk endpoints. The device list is freed afterwards (which an open handle survives). Returns the endpoints —
     *  bulk-IN, bulk-OUT — or null when nothing matched or the device could not be opened. */
    private fun openFirst(h: DeviceHandle, onStatus: (String) -> Unit, onOpened: () -> Unit): Pair<Byte, Byte?>? {
        val list = DeviceList()
        val rc = LibUsb.getDeviceList(null, list)
        if (rc < 0) { log("getDeviceList failed (${error(rc)})"); return null }
        try {
            for (i in 0 until list.getSize()) {
                val d = list.get(i)
                val desc = DeviceDescriptor()
                if (LibUsb.getDeviceDescriptor(d, desc) != LibUsb.SUCCESS) continue
                val vid = desc.idVendor().toInt() and 0xffff
                val pid = desc.idProduct().toInt() and 0xffff
                if (vid != VID_HACKRF || pid !in PIDS) continue
                log("found %04x:%04x at bus ${LibUsb.getBusNumber(d)} address ${LibUsb.getDeviceAddress(d)}".format(vid, pid))
                val openRc = LibUsb.open(d, h)
                if (openRc != LibUsb.SUCCESS) { log("open failed (${error(openRc)})"); return null }
                onOpened() // Transfer ownership before endpoint lookup, callbacks or freeDeviceList can throw.
                val (epIn, epTx) = endpoints(d)
                if (epIn == null) {
                    // No bulk-IN endpoint found in the active configuration: keep the HackRF One's fixed 0x81 as a
                    // fallback, but say so — a silent fallback would hide a descriptor/configuration failure.
                    val msg = "endpoint descriptor unavailable — falling back to bulk-IN 0x81"
                    log(msg)
                    onStatus("HackRF: $msg")
                    return Pair(0x81.toByte(), epTx)
                }
                return Pair(epIn, epTx)
            }
            return null
        } finally {
            LibUsb.freeDeviceList(list, true)
        }
    }

    /** The first bulk-IN and bulk-OUT endpoints of the active configuration (HackRF One: 0x81 / 0x02). */
    private fun endpoints(dev: Device): Pair<Byte?, Byte?> {
        val cfg = ConfigDescriptor()
        val rc = LibUsb.getActiveConfigDescriptor(dev, cfg)
        if (rc != LibUsb.SUCCESS) { log("getActiveConfigDescriptor failed (${error(rc)})"); return Pair(null, null) }
        var epIn: Byte? = null
        var epTx: Byte? = null
        try {
            for (iface in cfg.iface()) {
                for (alt in iface.altsetting()) {
                    for (ep in alt.endpoint()) {
                        if (ep.bmAttributes().toInt() and 0x03 != 2) continue   // bulk transfers only (0x03 = type mask)
                        val addr = ep.bEndpointAddress()
                        val isIn = (addr.toInt() and LibUsb.ENDPOINT_DIR_MASK.toInt()) != 0
                        if (isIn) { if (epIn == null) epIn = addr } else if (epTx == null) epTx = addr
                    }
                }
            }
        } finally {
            LibUsb.freeConfigDescriptor(cfg)
        }
        return Pair(epIn, epTx)
    }

    // ---- Bring-up -------------------------------------------------------------------------------------------------

    /**
     * RX bring-up: clean slate, configure, RECEIVE, then the Pro's cache-busting re-tune. A HackRF left in a stale
     * RECEIVE (a crashed prior session) makes a second RECEIVE a firmware NO-OP that streams all zeros, and a left-on
     * HW sync makes it wait for an external trigger; both are cleared first. The antenna-power write marks the port
     * as touched even when it fails, so teardown still attempts OFF.
     */
    private fun bringUpRx(h: DeviceHandle, onStatus: (String) -> Unit): Boolean {
        val rcOff = setTransceiverMode(h, TRANSCEIVER_MODE_OFF); Thread.sleep(100)
        val rcSync = setHwSyncMode(h, false)

        val want = snapshot()
        val (amp, lna, vga) = gainStages(want)
        val rcSr = setSampleRate(h, want.rateHz)
        val rcBb = setBasebandFilter(h, bbFor(want))
        val hz = hackrfTuneHz(want.freqHz, want.ppm)
        val rcFq = setCenterFreq(h, hz)
        val (rcAmp, rcLna, rcVga) = setGains(h, amp, lna, vga)
        val rcRx = setTransceiverMode(h, TRANSCEIVER_MODE_RECEIVE)
        // ★ The Pro fix: the Pro is not zero-IF — it tunes off-center by Fs/4 and rotates it back to DC in the FPGA.
        // Entering RX clears that shift and only set_tuning_frequency re-applies it, and the firmware caches the
        // frequency, so an unchanged re-tune is a NO-OP: write an off-target frequency first, then the real one.
        Thread.sleep(40)
        setCenterFreq(h, hz + FREQ_ONE_MHZ)
        val rcFq2 = setCenterFreq(h, hz)
        val (rcAmp2, rcLna2, rcVga2) = setGains(h, amp, lna, vga)
        val rcAnt = setAntennaPower(h, want.bias)
        antennaTouched = true   // even a failed write leaves the port state uncertain: teardown must try OFF
        Thread.sleep(60)
        log("cfg rc (>=0 ok, <0 FAILED): modeOff=$rcOff sync=$rcSync rate=$rcSr bb=$rcBb freq=$rcFq amp=$rcAmp lna=$rcLna vga=$rcVga rx=$rcRx · post-RX $rcFq2/$rcAmp2/$rcLna2/$rcVga2/bias=$rcAnt")

        // An abort during bring-up (STOP, or a closing window) ends it here instead of completing a session nobody
        // wants; [start]'s finally still takes the radio out of RX either way.
        if (stop) { log("bring-up aborted while configuring"); return false }

        // Mode OFF (a stale RECEIVE turns the next one into an all-zero no-op), sample rate, the post-RX tune and
        // RECEIVE are mandatory: without them the radio would otherwise be announced as connected while streaming
        // zeros. Fail bring-up before setActive and leave nothing recorded as applied.
        val failed = buildList {
            if (rcOff < 0) add("modeOff=${error(rcOff)}")
            if (rcSr < 0) add("rate=${error(rcSr)}")
            if (rcFq < 0) add("freq=${error(rcFq)}")
            if (rcFq2 < 0) add("freqAfterRx=${error(rcFq2)}")
            if (rcRx < 0) add("rx=${error(rcRx)}")
        }
        if (failed.isNotEmpty()) {
            log("bring-up failed: ${failed.joinToString(", ")}")
            onStatus("HackRF: bring-up failed (${failed.joinToString(", ")})")
            return false
        }

        val gainOk = rcAmp2 >= 0 && rcLna2 >= 0 && rcVga2 >= 0
        appliedFreq = want.freqHz
        // Record only what actually landed: a failed baseband filter, antenna power or gain is left as a differing
        // value so the RX loop retries it (applyPending) instead of treating it as configured.
        applied = want.copy(
            bbHz = if (rcBb >= 0) want.bbHz else UNWRITTEN,
            bias = if (rcAnt >= 0) want.bias else !want.bias,
            lna = if (gainOk) want.lna else UNWRITTEN,
            vga = if (gainOk) want.vga else UNWRITTEN,
            amp = if (gainOk) want.amp else UNWRITTEN,
        )

        if (stop) { log("bring-up aborted before streaming"); return false }

        SdrEngine.sourceLabel = boardLabel
        SdrEngine.onSource(want.rateHz)
        SdrEngine.driftAudio = false
        try { SdrEngine.setActive(true) } catch (t: Exception) {
            // Without active=true the UI can never stop this session, so abort instead of streaming on.
            log("SdrEngine.setActive(true) threw: ${t.javaClass.name}: ${describe(t)}")
            onStatus("HackRF: engine would not start (${describe(t)})")
            return false
        }
        log("streaming IQ @ %.3f MHz, %.2f Msps".format(want.freqHz / 1e6, want.rateHz / 1e6))
        onStatus("$boardLabel · %.3f MHz".format(want.freqHz / 1e6))
        if (want.bias && rcAnt < 0) onStatus("HackRF: antenna power (bias tee) ON failed (${error(rcAnt)})")
        if (!gainOk) onStatus("HackRF: gain setup failed (amp=${error(rcAmp2)}, lna=${error(rcLna2)}, vga=${error(rcVga2)})")
        return true
    }

    // ---- IQ streaming ---------------------------------------------------------------------------------------------

    /** One blocking bulk-IN read per buffer; [stop], a failed pipe or a stall ends it. */
    private fun streamLoop(h: DeviceHandle, epIn: Byte, onStatus: (String) -> Unit) {
        var rate = applied?.rateHz ?: targetRateHz
        var size = readSize(rate)
        var buf = BufferUtils.allocateByteBuffer(size)
        val transferred = BufferUtils.allocateIntBuffer()
        var scratch = ByteArray(size)
        SdrEngine.streamStart(rate, size / 2, size / 2)
        var lastData = System.currentTimeMillis()
        var lastStatus = 0L
        var iqFails = 0
        val tuning = RetuneState()
        while (!stop) {
            if (applyPending(h, onStatus, tuning)) {
                val now = applied?.rateHz ?: rate
                if (readSize(now) != size) {
                    size = readSize(now)
                    buf = BufferUtils.allocateByteBuffer(size)
                    transferred.clear()
                    scratch = ByteArray(size)
                }
                rate = now
                SdrEngine.streamStart(rate, size / 2, size / 2)
            }
            if (applyStuck) return   // applyPending has already reported the stuck setting and its last rc
            transferred.put(0, 0)   // a timeout leaves the old count in place; only this transfer's count may be read
            val rc = LibUsb.bulkTransfer(h, epIn, buf, transferred, BULK_TIMEOUT_MS)
            val n = transferred.get(0)
            if (n > 0) {
                copyIq(buf, scratch, n)
                // A consumer that keeps throwing drops every buffer; without counting, lastData kept advancing and
                // the watchdog never fired, so the session looked alive while nothing was decoded.
                val iqError = try { SdrEngine.onIq(scratch, n); null } catch (t: Throwable) { t }
                if (iqError != null) {
                    iqFails++
                    if (iqFails == 1) log("onIq failed: ${iqError.javaClass.name}: ${describe(iqError)}\n${iqError.stackTraceToString().take(1200)}")
                    if (iqFails >= ONIQ_FAIL_LIMIT) {
                        onStatus("$boardLabel: IQ consumer failed $iqFails buffers in a row (${describe(iqError)}) — stopping")
                        log("onIq failed $iqFails consecutive buffers (${iqError.javaClass.name}: ${describe(iqError)}); stopping")
                        return
                    }
                } else {
                    iqFails = 0
                    lastData = System.currentTimeMillis()
                }
            } else when (rc) {
                LibUsb.ERROR_TIMEOUT, LibUsb.SUCCESS -> Unit  // nothing sampled yet, or a zero-length read
                LibUsb.ERROR_NO_DEVICE -> { onStatus("HackRF: disconnected"); log("bulk IN: device gone"); return }
                else -> { onStatus("HackRF: bulk IN failed (${error(rc)})"); log("bulk IN failed (${error(rc)})"); return }
            }
            val now = System.currentTimeMillis()
            if (now - lastData > RX_WATCHDOG_MS) {
                // A pipe that ACKs but delivers nothing would otherwise sit there looking alive forever.
                onStatus("$boardLabel: no samples for ${RX_WATCHDOG_MS / 1000} s — stopping")
                log("RX watchdog: no samples for ${RX_WATCHDOG_MS} ms")
                return
            }
            if (now - lastStatus > 1000L) { lastStatus = now; onStatus("$boardLabel · %.3f MHz".format(appliedFreq / 1e6)) }
        }
    }

    /** Largest read that still returns promptly: 64 KB from 1.5 Msps (16 ms of IQ at 2), else 16 KB. */
    internal fun copyIq(buf: ByteBuffer, scratch: ByteArray, n: Int) {
        buf.get(0, scratch, 0, n) // Absolute read: reuse the direct buffer without moving its position.
        for (k in 0 until n) scratch[k] = (scratch[k].toInt() xor 0x80).toByte() // signed int8 → offset-128
    }

    private fun readSize(rate: Int): Int = if (rate >= 1_500_000) 65536 else 16384

    // A successful rate change requires a tune even if the requested frequency has not changed.
    internal class RetuneState {
        private var pending = false

        fun required(freqChanged: Boolean) = pending || freqChanged

        fun record(finalRc: Int) { pending = finalRc < 0 }
    }

    /**
     * Apply any freq / rate / gain / antenna change the engine requested since the last buffer. Returns true when the
     * stream paused over it (a new rate or a retune settles), so the caller can restart the delivery meter.
     *
     * A control write that keeps failing is retried every buffer, but only the first failure and every 10th pass
     * after it are reported; a streak that outlives [APPLY_FAIL_LIMIT] passes and [APPLY_FAIL_MS] sets [applyStuck],
     * and the RX loop then ends the session.
     */
    private fun applyPending(h: DeviceHandle, onStatus: (String) -> Unit, tuning: RetuneState): Boolean {
        val want = snapshot()
        val have = applied
        val rate = have == null || have.rateHz != want.rateHz
        val needsTune = tuning.required(have == null || have.freqHz != want.freqHz || have.ppm != want.ppm)
        val bb = have == null || have.bbHz != want.bbHz
        val bias = have == null || have.bias != want.bias
        val gain = have == null || have.gainTenthDb != want.gainTenthDb || have.lna != want.lna ||
            have.vga != want.vga || have.amp != want.amp
        if (!(rate || needsTune || bb || bias || gain)) { applyFails = 0; applyFailSince = 0L; return false }
        // A control failure would repeat its writes, logs and status lines before every buffer: report the
        // first failed pass and then every 10th, and end the session outright once a streak outlives the
        // bounds above. The passes in between only retry.
        val report = applyFails == 0 || applyFails % 10 == 0
        ctrlQuiet = !report
        // Every control write is checked: a negative rc (ctrl returns it, it does not throw) is a failed transfer.
        // Nothing that failed is recorded as applied, so the next pass tries it again.
        val rcSr = if (rate) attempt("SAMPLERATE") { setSampleRate(h, want.rateHz) } else 0
        val rateOk = rcSr >= 0
        val rateApplied = rate && rateOk
        if (rateApplied) SdrEngine.onSource(want.rateHz)
        val rcBb = if (rate || bb) attempt("BBFILTER") { setBasebandFilter(h, bbFor(want)) } else 0
        val bbOk = rcBb >= 0
        val rcBias = if (bias) attempt("ANTPOWER") { setAntennaPower(h, want.bias) } else 0
        if (bias) antennaTouched = true
        val biasOk = rcBias >= 0
        if (!biasOk && report) onStatus("HackRF: antenna power ${if (want.bias) "ON" else "OFF"} failed (${error(rcBias)})")
        val tune = needsTune || rateApplied
        var tuneOk = true
        var tuneRc = 0
        if (tune) {
            val hz = hackrfTuneHz(want.freqHz, want.ppm)
            val rcPre = attempt("SETFREQ") { setCenterFreq(h, hz + FREQ_ONE_MHZ) }
            val rcFinal = attempt("SETFREQ") { setCenterFreq(h, hz) }
            tuneRc = rcFinal
            tuning.record(rcFinal)
            // Only the final write is the landing: a failed cache-buster leaves the radio on its old
            // frequency (nothing moved), so it is not a failure; a failed final write is.
            tuneOk = rcFinal >= 0
            if (tuneOk) {
                appliedFreq = want.freqHz
                Thread.sleep(50)   // let the LO relock + the Pro's quarter shift settle before the next read
                onStatus("$boardLabel · %.3f MHz".format(want.freqHz / 1e6))
            } else {
                // A landed pre-tune left the radio at hz + 1 MHz, not at the old centre: move it back to
                // what `applied` records (when there is one) so state and RF agree, then say where it is.
                var leftHz = if (rcPre >= 0) hz + FREQ_ONE_MHZ else appliedFreq
                if (rcPre >= 0 && have != null) {
                    val rcBack = attempt("SETFREQ") { setCenterFreq(h, hackrfTuneHz(have.freqHz, have.ppm)) }
                    if (rcBack >= 0) {
                        leftHz = have.freqHz
                        Thread.sleep(50)   // the restore is a real tune: let the LO relock too
                    }
                }
                if (report) onStatus(
                    "HackRF: retune to %.3f MHz failed (${error(rcFinal)}) — radio left at %.3f MHz".format(
                        want.freqHz / 1e6, leftHz / 1e6
                    )
                )
            }
        }
        var gainOk = true
        var gainWhy = ""
        if (gain) {
            val (amp, lna, vga) = gainStages(want)
            val (rcAmp, rcLna, rcVga) = try { setGains(h, amp, lna, vga) } catch (t: Throwable) {
                if (report) log("setGains threw: ${describe(t)}")
                Triple(-1, -1, -1)
            }
            gainOk = rcAmp >= 0 && rcLna >= 0 && rcVga >= 0
            if (!gainOk) {
                gainWhy = "amp=${error(rcAmp)}, lna=${error(rcLna)}, vga=${error(rcVga)}"
                if (report) onStatus("HackRF: gain change failed ($gainWhy)")
            }
        }
        val allOk = rateOk && bbOk && biasOk && tuneOk && gainOk
        val prev = have
        applied = if (prev == null) {
            if (allOk) want else null
        } else prev.copy(
            rateHz = if (rateOk) want.rateHz else prev.rateHz,
            bbHz = if (bbOk) want.bbHz else prev.bbHz,
            bias = if (biasOk) want.bias else prev.bias,
            freqHz = if (tuneOk) want.freqHz else prev.freqHz,
            ppm = if (tuneOk) want.ppm else prev.ppm,
            gainTenthDb = if (gainOk) want.gainTenthDb else prev.gainTenthDb,
            lna = if (gainOk) want.lna else prev.lna,
            vga = if (gainOk) want.vga else prev.vga,
            amp = if (gainOk) want.amp else prev.amp,
        )
        if (allOk) {
            applyFails = 0; applyFailSince = 0L; ctrlQuiet = false
        } else {
            applyFails++
            if (applyFailSince == 0L) applyFailSince = System.currentTimeMillis()
            val stuck = buildList {
                if (!rateOk) add("sample rate (${error(rcSr)})")
                if (!bbOk) add("baseband filter (${error(rcBb)})")
                if (!biasOk) add("antenna power (${error(rcBias)})")
                if (!tuneOk) add("tune (${error(tuneRc)})")
                if (!gainOk) add("gain ($gainWhy)")
            }
            if (report) log("applyPending: $applyFails consecutive failed passes: ${stuck.joinToString(", ")}")
            if (applyFails >= APPLY_FAIL_LIMIT && System.currentTimeMillis() - applyFailSince >= APPLY_FAIL_MS) {
                ctrlQuiet = false
                val msg = "HackRF: ${stuck.joinToString(", ")} — stuck after $applyFails attempts, stopping"
                log(msg)
                onStatus(msg)
                applyStuck = true
            }
        }
        return rateApplied || (tune && tuneOk)
    }

    // ---- HackRF vendor protocol (libhackrf hackrf.c) ---------------------------------------------------------------

    private fun readBoardId(h: DeviceHandle): Int {
        val b = BufferUtils.allocateByteBuffer(1)
        val rc = LibUsb.controlTransfer(h, CTRL_IN, REQ_BOARD_ID_READ.toByte(), 0, 0, b, CTRL_TIMEOUT)
        return if (rc == 1) b.get(0).toInt() and 0xff else -1
    }

    // libhackrf hackrf_board_id: 0 Jellybean, 1 Jawbreaker, 2 HackRF One (OG), 3 rad1o, 4 HackRF One r9,
    // 5 Praline = HackRF Pro. All speak the same vendor protocol.
    private fun boardName(id: Int) = when (id) {
        0 -> "Jellybean"; 1 -> "Jawbreaker"; 2 -> "HackRF One"; 3 -> "rad1o"; 4 -> "HackRF One r9"; 5 -> "HackRF Pro"
        else -> "HackRF?"
    }

    /** Firmware version string (VERSION_STRING_READ) — proves the control plane round-trips. */
    private fun readVersionString(h: DeviceHandle): String {
        val b = BufferUtils.allocateByteBuffer(255)
        val rc = runCatching { LibUsb.controlTransfer(h, CTRL_IN, REQ_VERSION_STRING_READ.toByte(), 0, 0, b, CTRL_TIMEOUT) }
            .getOrDefault(-1)
        if (rc <= 0) return ""
        val out = ByteArray(rc)
        b.get(out, 0, rc)
        return String(out, Charsets.US_ASCII).trim()
    }

    /** Board revision byte (BOARD_REV_READ); -1 if the firmware doesn't support it. */
    private fun readBoardRev(h: DeviceHandle): Int {
        val b = BufferUtils.allocateByteBuffer(1)
        val rc = runCatching { LibUsb.controlTransfer(h, CTRL_IN, REQ_BOARD_REV_READ.toByte(), 0, 0, b, CTRL_TIMEOUT) }
            .getOrDefault(-1)
        return if (rc == 1) b.get(0).toInt() and 0xff else -1
    }

    private fun setTransceiverMode(h: DeviceHandle, mode: Int): Int =
        ctrl(h, CTRL_OUT, REQ_SET_TRANSCEIVER_MODE, mode, 0, null, "TRXMODE")

    /** Hardware-sync (external trigger): always disabled, or the firmware waits for a trigger and streams zeros. */
    private fun setHwSyncMode(h: DeviceHandle, on: Boolean): Int =
        ctrl(h, CTRL_OUT, REQ_SET_HW_SYNC_MODE, if (on) 1 else 0, 0, null, "HWSYNC")

    /** Antenna port power (3.3 V for an inline LNA). */
    private fun setAntennaPower(h: DeviceHandle, on: Boolean): Int =
        ctrl(h, CTRL_OUT, REQ_ANTENNA_ENABLE, if (on) 1 else 0, 0, null, "ANTPOWER")

    /**
     * Control-transfer wrapper: logs the exact request / wValue / wIndex / data / rc of every RF-config transfer, so a
     * field log shows precisely what the host sent. Volume is low — config transfers happen at bring-up and on a user
     * retune, never per IQ buffer. [data] is null when the request has no data stage (wLength 0). A retry streak in
     * [applyPending] quiets this log except on its report passes.
     */
    private fun ctrl(h: DeviceHandle, dir: Byte, req: Int, wValue: Int, wIndex: Int, data: ByteBuffer?, tag: String): Int {
        val rc = LibUsb.controlTransfer(h, dir, req.toByte(), (wValue and 0xffff).toShort(), (wIndex and 0xffff).toShort(), data, CTRL_TIMEOUT)
        if (rc < 0 && !ctrlQuiet) log("$tag req=$req wV=$wValue wI=$wIndex rc=${error(rc)}")
        return rc
    }

    /** SAMPLE_RATE_SET carries {uint32 freq_hz, uint32 divider} little-endian; divider is always 1. */
    private fun setSampleRate(h: DeviceHandle, rate: Int): Int {
        val d = BufferUtils.allocateByteBuffer(8)
        putLe32(d, 0, rate); putLe32(d, 4, 1)
        return ctrl(h, CTRL_OUT, REQ_SAMPLE_RATE_SET, 0, 0, d, "SAMPLERATE")
    }

    private fun setBasebandFilter(h: DeviceHandle, bwHz: Int): Int =
        ctrl(h, CTRL_OUT, REQ_BASEBAND_FILTER_BW_SET, bwHz and 0xffff, (bwHz shr 16) and 0xffff, null, "BBFILTER")

    /** Largest supported baseband bandwidth strictly less than [rate] (falls back to the smallest). */
    fun bbFilterRoundDownLt(rate: Int): Int {
        var chosen = BB_FILTER_BW[0]
        for (bw in BB_FILTER_BW) { if (bw < rate) chosen = bw else break }
        return chosen
    }

    /** The baseband filter for a setting: the one set by hand, else the largest under the rate (libhackrf's rule). */
    private fun bbFor(s: RxSettings): Int = if (s.bbHz > 0) s.bbHz else bbFilterRoundDownLt(s.rateHz)

    /** What to ask the radio for so it lands on [hz] when its crystal runs [ppm] fast. */
    fun hackrfTuneHz(hz: Long, ppm: Int): Long = (hz / (1 + ppm / 1e6)).roundToLong()

    /** SET_FREQ carries {uint32 freq_mhz, uint32 freq_hz} little-endian (freq = mhz*1e6 + hz). */
    private fun setCenterFreq(h: DeviceHandle, freqHz: Long): Int {
        val mhz = freqHz / FREQ_ONE_MHZ
        val hz = freqHz - mhz * FREQ_ONE_MHZ
        val d = BufferUtils.allocateByteBuffer(8)
        putLe32(d, 0, mhz.toInt()); putLe32(d, 4, hz.toInt())
        return ctrl(h, CTRL_OUT, REQ_SET_FREQ, 0, 0, d, "SETFREQ")
    }

    /**
     * The three stages (amp, LNA, VGA) a setting asks for: the per-stage override when set (the normal path — the
     * engine always sets all three), else a split of the single total. LNA 0..40 in steps of 8, VGA 0..62 in steps of
     * 2; the +14 dB amp is never switched on implicitly, because it overloads strong FM broadcast.
     */
    private fun gainStages(s: RxSettings): Triple<Boolean, Int, Int> {
        if (s.lna >= 0) return Triple(s.amp > 0, s.lna.coerceIn(0, 40) and 0x07.inv(), s.vga.coerceIn(0, 62) and 0x01.inv())
        val total = (s.gainTenthDb / 10).coerceIn(0, 40 + 62)
        val lna = (total / 2).coerceIn(0, 40) and 0x07.inv()
        val vga = (total - lna).coerceIn(0, 62) and 0x01.inv()
        return Triple(false, lna, vga)
    }

    /** Returns (ampRc, lnaRc, vgaRc) — the three control-transfer results, for the config diagnostic. */
    private fun setGains(h: DeviceHandle, amp: Boolean, lna: Int, vga: Int): Triple<Int, Int, Int> =
        Triple(setAmp(h, amp), setLnaGain(h, lna), setVgaGain(h, vga))

    private fun setAmp(h: DeviceHandle, on: Boolean): Int =
        ctrl(h, CTRL_OUT, REQ_AMP_ENABLE, if (on) 1 else 0, 0, null, "AMP")

    /** RF LNA gain (IN, 1-byte ack, value in wIndex). */
    private fun setLnaGain(h: DeviceHandle, db: Int): Int =
        ctrl(h, CTRL_IN, REQ_SET_LNA_GAIN, 0, db, BufferUtils.allocateByteBuffer(1), "LNA")

    /** Baseband VGA gain (IN, 1-byte ack, value in wIndex). */
    private fun setVgaGain(h: DeviceHandle, db: Int): Int =
        ctrl(h, CTRL_IN, REQ_SET_VGA_GAIN, 0, db, BufferUtils.allocateByteBuffer(1), "VGA")

    private fun putLe32(b: ByteBuffer, off: Int, v: Int) {
        b.put(off, (v and 0xff).toByte())
        b.put(off + 1, ((v shr 8) and 0xff).toByte())
        b.put(off + 2, ((v shr 16) and 0xff).toByte())
        b.put(off + 3, ((v shr 24) and 0xff).toByte())
    }

    // ---- Diagnostics ----------------------------------------------------------------------------------------------

    /** libusb's own name for a return code, so a field log is readable without the headers. */
    private fun error(rc: Int): String = runCatching { "${LibUsb.errorName(rc)} ($rc)" }.getOrDefault("rc=$rc")

    /** Short cause for a status line: the exception message, or its class when the message is null. */
    private fun describe(t: Throwable): String = t.message ?: t.javaClass.simpleName

    /** Runs one control write and returns its rc; a throw is logged with [tag] (unless a retry streak has quieted
     * the control log) and reported as a failure (-1). */
    private fun attempt(tag: String, body: () -> Int): Int =
        try { body() } catch (t: Throwable) { if (!ctrlQuiet) log("$tag threw: ${describe(t)}"); -1 }

    /** Runs one step and returns a failure description (rc < 0 or throw), or null on success. */
    private fun failure(tag: String, body: () -> Int): String? =
        try {
            val rc = body()
            if (rc < 0) "$tag (${error(rc)})" else null
        } catch (t: Throwable) {
            "$tag threw: ${describe(t)}"
        }

    /** [failure] for a call that returns nothing (close / library exit): only a throw counts. */
    private fun voidFailure(tag: String, body: () -> Unit): String? =
        try { body(); null } catch (t: Throwable) { "$tag threw: ${describe(t)}" }

    /** Diagnostics go to whatever log sink the platform installed; a missing one must never break the transport. */
    private fun log(msg: String) {
        runCatching { CorePlatform.installed?.log?.log("HackRF", msg) }
    }
}
