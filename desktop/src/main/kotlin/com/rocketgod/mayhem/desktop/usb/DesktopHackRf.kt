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

    private fun snapshot() = RxSettings(targetRateHz, targetFreqHz, bbFilterHz, targetGainTenthDb, ovrLnaDb, ovrVgaDb, ovrAmp, biasT, ppm)

    /**
     * Blocking: opens the first HackRF on the bus, brings it up and streams IQ until [abort] or an error. Run on a
     * dedicated thread. [onStatus] receives short human-readable state lines for the UI and the log.
     */
    fun start(onStatus: (String) -> Unit) {
        if (running) return
        running = true
        appliedFreq = 0L; applied = null
        boardLabel = ""; firmware = ""
        var handle: DeviceHandle? = null
        var claimed = false
        var antennaOn = false
        var initialized = false
        try {
            // The latch is cleared only by prepare() before the worker starts, so an abort that lands after spawn still wins.
            if (stop) return
            runCatching { SdrEngine.syncDriver() }   // pull the engine's current mode/freq/gain into our target fields
            val initRc = LibUsb.init(null)
            if (initRc != LibUsb.SUCCESS) {
                log("libusb init failed (${error(initRc)})")
                onStatus("HackRF: libusb init failed (${error(initRc)})")
                return
            }
            initialized = true
            val h = DeviceHandle()
            val opened = openFirst(h)
            if (opened == null) {
                onStatus("HackRF: no HackRF found (1d50:6089), or it could not be opened")
                return
            }
            val (epIn, epTx) = opened
            handle = h
            onStatus("HackRF: opened device")
            log("RX endpoint=0x%02x, TX endpoint=%s (expect ep 0x81)".format(epIn.toInt() and 0xff, epTx?.let { "0x%02x".format(it.toInt() and 0xff) } ?: "none"))
            // libusb on Windows cannot claim (WinUSB returns NOT_SUPPORTED); it is also not needed there, so a
            // failure is a warning for the log, not the end of the session.
            val claimRc = LibUsb.claimInterface(h, 0)
            claimed = claimRc == LibUsb.SUCCESS
            if (!claimed) log("claimInterface(0) returned ${error(claimRc)} — continuing")

            onStatus("HackRF · initializing…")
            // Presence probe: BOARD_ID_READ answers a small board id on a genuine HackRF, and identifies a Pro
            val boardId = readBoardId(h)
            boardLabel = boardName(boardId)
            firmware = readVersionString(h)
            log("board id = $boardId ($boardLabel) fw='$firmware' boardRev=${readBoardRev(h)}")
            onStatus("HackRF: $boardLabel, firmware ${firmware.ifEmpty { "?" }}")
            runCatching { Radio.attached(Radio.Kind.HACKRF) }
            runCatching { SdrEngine.onBoard() }

            bringUpRx(h, onStatus) { antennaOn = it }
            streamLoop(h, epIn, onStatus)
        } catch (t: Throwable) {
            log("error: ${t.message}")
            onStatus("HackRF stopped: ${t.message}")
        } finally {
            runCatching { SdrEngine.setActive(false) }
            val h = handle
            if (h != null) {
                runCatching { setTransceiverMode(h, TRANSCEIVER_MODE_OFF) }
                // Never leave DC on the antenna port after we let go of the radio.
                if (antennaOn || biasT) runCatching { setAntennaPower(h, false) }
                if (claimed) runCatching { LibUsb.releaseInterface(h, 0) }
                runCatching { LibUsb.close(h) }
            }
            applied = null
            if (initialized) runCatching { LibUsb.exit(null) }
            running = false
            log("RX loop stopped")
        }
    }

    // ---- Enumeration ----------------------------------------------------------------------------------------------

    /** The first HackRF-shaped device on the bus, opened: matches 1d50:{6089, 604b, cc15}, opens the handle and reads
     *  its bulk endpoints. The device list is freed afterwards (which an open handle survives). Returns the endpoints —
     *  bulk-IN, bulk-OUT — or null when nothing matched or the device could not be opened. */
    private fun openFirst(h: DeviceHandle): Pair<Byte, Byte?>? {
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
                val (epIn, epTx) = endpoints(d)
                return Pair(epIn ?: 0x81.toByte(), epTx)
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
     * HW sync makes it wait for an external trigger; both are cleared first. [onAntenna] reports the port power.
     */
    private fun bringUpRx(h: DeviceHandle, onStatus: (String) -> Unit, onAntenna: (Boolean) -> Unit) {
        setTransceiverMode(h, TRANSCEIVER_MODE_OFF); Thread.sleep(100)
        setHwSyncMode(h, false)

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
        setAntennaPower(h, want.bias); onAntenna(want.bias)
        appliedFreq = want.freqHz
        applied = want
        Thread.sleep(60)
        log("cfg rc (>=0 ok, <0 FAILED): rate=$rcSr bb=$rcBb freq=$rcFq amp=$rcAmp lna=$rcLna vga=$rcVga rx=$rcRx · post-RX $rcFq2/$rcAmp2/$rcLna2/$rcVga2")

        SdrEngine.sourceLabel = boardLabel
        SdrEngine.onSource(want.rateHz)
        SdrEngine.driftAudio = false
        runCatching { SdrEngine.setActive(true) }
        log("streaming IQ @ %.3f MHz, %.2f Msps".format(want.freqHz / 1e6, want.rateHz / 1e6))
        onStatus("$boardLabel · %.3f MHz".format(want.freqHz / 1e6))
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
        while (!stop) {
            if (applyPending(h, onStatus)) {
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
            transferred.put(0, 0)   // a timeout leaves the old count in place; only this transfer's count may be read
            val rc = LibUsb.bulkTransfer(h, epIn, buf, transferred, BULK_TIMEOUT_MS)
            val n = transferred.get(0)
            if (n > 0) {
                buf.get(scratch, 0, n)                    // absolute get: the buffer's position stays at 0
                for (k in 0 until n) scratch[k] = (scratch[k].toInt() xor 0x80).toByte()   // signed int8 → offset-128
                runCatching { SdrEngine.onIq(scratch, n) }
                lastData = System.currentTimeMillis()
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
    private fun readSize(rate: Int): Int = if (rate >= 1_500_000) 65536 else 16384

    /**
     * Apply any freq / rate / gain / antenna change the engine requested since the last buffer. Returns true when the
     * stream paused over it (a new rate or a retune settles), so the caller can restart the delivery meter.
     */
    private fun applyPending(h: DeviceHandle, onStatus: (String) -> Unit): Boolean {
        val want = snapshot()
        val have = applied
        val rate = have == null || have.rateHz != want.rateHz
        val freq = have == null || have.freqHz != want.freqHz || have.ppm != want.ppm
        val bb = have == null || have.bbHz != want.bbHz
        val bias = have == null || have.bias != want.bias
        val gain = have == null || have.gainTenthDb != want.gainTenthDb || have.lna != want.lna ||
            have.vga != want.vga || have.amp != want.amp
        if (!(rate || freq || bb || bias || gain)) return false
        if (rate) runCatching { setSampleRate(h, want.rateHz); SdrEngine.onSource(want.rateHz) }
        if (rate || bb) runCatching { setBasebandFilter(h, bbFor(want)) }
        if (bias) runCatching { setAntennaPower(h, want.bias) }
        if (freq || rate) {
            val hz = hackrfTuneHz(want.freqHz, want.ppm)
            runCatching { setCenterFreq(h, hz + FREQ_ONE_MHZ); setCenterFreq(h, hz) }
            appliedFreq = want.freqHz
            Thread.sleep(50)   // let the LO relock + the Pro's quarter shift settle before the next read
            onStatus("$boardLabel · %.3f MHz".format(want.freqHz / 1e6))
        }
        if (gain) {
            val (amp, lna, vga) = gainStages(want)
            runCatching { setGains(h, amp, lna, vga) }
        }
        applied = want
        return rate || freq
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
     * retune, never per IQ buffer. [data] is null when the request has no data stage (wLength 0).
     */
    private fun ctrl(h: DeviceHandle, dir: Byte, req: Int, wValue: Int, wIndex: Int, data: ByteBuffer?, tag: String): Int {
        val rc = LibUsb.controlTransfer(h, dir, req.toByte(), (wValue and 0xffff).toShort(), (wIndex and 0xffff).toShort(), data, CTRL_TIMEOUT)
        if (rc < 0) log("$tag req=$req wV=$wValue wI=$wIndex rc=${error(rc)}")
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

    /** Diagnostics go to whatever log sink the platform installed; a missing one must never break the transport. */
    private fun log(msg: String) {
        runCatching { CorePlatform.installed?.log?.log("HackRF", msg) }
    }
}
