package com.rocketgod.mayhem.core.duplex

import com.rocketgod.mayhem.Diag
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.Tx
import com.rocketgod.mayhem.core.TxBands
import com.rocketgod.mayhem.usb.PlutoSdr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Duplex and Radar: what a radio that sends and receives at once can do that a half-duplex one cannot.
 * - Duplex (THRU, REFLECT, LOOP): a network analyzer (NetSweep). It sweeps live from the moment it opens, sweep after
 *   sweep, on a big display in the waterfall's place that answers what the mode is for; every setting applies at once. BAND picks a common
 *   band (or FROM and TO a band of your own), CAL takes the reference the trace is measured against, and the plot reads
 *   out wherever it is touched.
 * - Radar (MOTION): a CW Doppler radar (DopplerRadar). The orb traces the echo's phase as things move, the micro-Doppler
 *   waterfall shows their speed toward or away over time. It runs from the moment it opens too.
 * Each visit is a session: leaving ends it, and anything still starting from it stops itself, so no tone outlives its
 * screen. [DuplexApps] is the radio and the transmitter around both (web main.ts duplexHost); the screens are
 * ui/DuplexScreen.kt. Twin of web/src/duplex-ui.ts.
 */

class DuplexMeta(val mode: DuplexMode, val word: String, val how: String)

val DUPLEX_MODES = listOf(
    DuplexMeta(DuplexMode.REFLECT, "SWR · S11", "Bridge on TX and RX, antenna on DUT. CAL OPEN first."),
    DuplexMeta(DuplexMode.THRU, "THRU · S21", "TX into the device, device into RX. CAL THRU with a cable first."),
    DuplexMeta(DuplexMode.LOOP, "SELF-TEST", "Nothing to connect. Checks the analyzer."),
)
/** Common bands to sweep, MHz. */
val DUPLEX_BANDS = listOf(
    Triple("2 M", 144, 148), Triple("1.25 M", 222, 225), Triple("70 CM", 420, 450), Triple("33 CM", 902, 928), Triple("23 CM", 1240, 1300),
    Triple("13 CM", 2300, 2450), Triple("9 CM", 3300, 3500), Triple("5 CM", 5650, 5925), Triple("ALL", 70, 6000),
)
val DUPLEX_POINTS = listOf(51, 101, 201)
/** The tone's level, as HackRF TX VGA terms the transmitter maps onto the Pluto's attenuation (61 is full power):
 *  LOW about -53 dBm out, MID about -33, HIGH about -13, all safe into the receiver over a plain cable. */
val DUPLEX_LEVELS = listOf("−53 dBm" to 1, "−33 dBm" to 21, "−13 dBm" to 41)
/** The radar's bands (ISM), MHz: higher turns the same motion into more Doppler. */
val RADAR_BANDS = listOf(915, 2450, 5800)
/** The receive gain a sweep holds, and the radar's. */
const val SWEEP_GAIN = 20
const val RADAR_GAIN = 30
/** Sweeps kept in the history, and Doppler rows for the micro-Doppler waterfall (10 s at 20 a second). */
const val DUPLEX_HISTORY = 120
const val DOP_ROWS = 200
/** Doppler this far over what is usual in its bin reads as something moving. */
const val MOVING_DB = 15.0
/** The micro-Doppler view's half span, m/s. */
const val VIEW_MS = 6.0
const val LIGHT_SPEED = 299_792_458.0

const val DUPLEX_ABOUT = "Antenna turns a radio that sends and receives at once into a scalar network analyzer. The transmitter puts out one tone, both ends step across the band together, and the receiver measures that tone at every step. SWR (S11) reads an antenna through a return-loss bridge or a directional coupler, for its resonance, return loss, SWR and 2:1 bandwidth. THRU (S21) measures a filter, cable, attenuator or amplifier, for its insertion loss or gain and its -3 dB passband. SELF-TEST loops the Pluto's TX into its RX inside the chip, with nothing on the air. Calibrate first, CAL OPEN for SWR and CAL THRU with a cable for THRU, and keep the same band and points after. Power levels are approximate. A plain cable from TX to RX is safe at every level here, and an amplifier needs an attenuator ahead of it. It measures magnitude only, not phase, so there is no Smith chart."
const val RADAR_ABOUT = "Radar turns a radio that sends and receives at once into a Doppler radar. Put an antenna on each port: the transmitter holds one tone and the receiver hears its echoes. Anything that moves turns its echo's phase, the orb traces it, and the waterfall shows its speed toward or away over time. TOWARD and AWAY name the strongest motion and its speed. It learns what is still for two seconds when it starts, so keep clear of the antennas then. Wave a hand, walk past, breathe near it. A higher band turns the same motion into more Doppler."

/** MHz as the screens show it: whole when it is, else to the kHz. */
fun dxMhz(hz: Long): String = if (hz % 1_000_000L == 0L) String.format(Locale.US, "%.0f", hz / 1e6) else String.format(Locale.US, "%.3f", hz / 1e6)

/** The radio and the transmitter around Duplex and Radar (web main.ts duplexHost). */
object DuplexApps {
    /** The network analyzer, and the radar (the same screen's engine on its own). */
    val duplex = DuplexCtl(radarApp = false)
    val radar = DuplexCtl(radarApp = true)

    /** A Duplex or Radar tone is on: it never outlives its screen (see Apps.open). */
    @Volatile var toneOnNow = false; private set

    /** The full-duplex radio, or null. */
    fun radio(): PlutoSdr? = if (Radio.kind.value == Radio.Kind.PLUTO && PlutoSdr.limits.fullDuplex) PlutoSdr else null

    /** The sweep's view of the Pluto: both LOs moved together, the receive LO held there against the app's tuning. */
    val sweepRadio = object : SweepRadio {
        override val blocksOut: Long get() = PlutoSdr.blocksOut
        override fun tuneBoth(hz: Long): Long { SdrEngine.plutoLoHold = hz; return PlutoSdr.tuneBoth(hz) }
    }

    /** The tone on (true when it started). The safety question comes first: the screen asks it while it is due. */
    fun toneOn(hz: Long, txVgaDb: Int): Boolean {
        if (Tx.needsPrompt.value) return false
        val on = Tx.tone(hz, TONE_OFFSET, SWEEP_RATE, txVgaDb)
        if (on) toneOnNow = true
        return on
    }
    fun toneOff() { toneOnNow = false; Tx.stop() }
    /** A transmission still running (one just stopped may take a moment to end). */
    fun txBusy(): Boolean = Tx.active.value
    fun needsPrompt(): Boolean = Tx.needsPrompt.value
    fun toneRefusal(hz: Long): String = Tx.refusal(longArrayOf(hz + TONE_OFFSET))
    /** Whether Settings allows transmitting in protected bands (off: a sweep leaves out the steps in them). */
    fun allowProtected(): Boolean = Tx.allowProtected.value
    /** Every receive block to [f] while set, and [gap] when the radio drops samples. */
    fun tap(f: ((ByteArray, Int) -> Unit)?, gap: (() -> Unit)? = null) {
        SdrEngine.gapTap = if (f != null) gap else null
        SdrEngine.iqTap = f
    }
    /** Hold the receive gain at [db] (the automatic gain off); null gives it back, and the receive LO to the app. */
    fun holdGain(db: Int?) {
        if (db == null) SdrEngine.plutoLoHold = null
        SdrEngine.holdGain(db)
    }
}

/** One frequency's reading as the plot draws it: raw dBFS, or against the reference. */
typealias DxValue = SweepValue
class DxHistory(val v: DoubleArray, val key: String)
class DxCal(val key: String, val db: DoubleArray, val skipped: List<Int>)
class DxHeld(val hz: Double, val overDb: Double, val at: Long)

/**
 * One app's state and its live loop: Duplex ([radarApp] false) or Radar. Every field is read by the screen as it
 * draws; [tick] moves whenever there is something new to draw.
 */
class DuplexCtl(val radarApp: Boolean) {
    @Volatile var mode: DuplexMode = if (radarApp) DuplexMode.MOTION else DuplexMode.REFLECT; private set
    @Volatile var startHz = 144_000_000L; private set
    @Volatile var stopHz = 148_000_000L; private set
    @Volatile var points = 101; private set
    @Volatile var level = if (radarApp) 2 else 0; private set
    @Volatile var radarMhz = 2450; private set
    /** The analyzer sweeps continuously unless PAUSE is tapped. */
    @Volatile var live = true; private set
    @Volatile private var sweep: NetSweep? = null
    /** The live loop is running (from starting the tone to letting it go). */
    @Volatile private var looping = false
    /** Bumped on every leave: whatever a visit started and is still waiting on stops itself when it sees the change. */
    private val session = AtomicInteger(0)
    /** Something changed that the loop must start over for (band, points, mode, level). */
    @Volatile private var dirty = false
    @Volatile var trace: List<SweepPoint> = emptyList(); private set
    /** The frequency being measured right now (the last point read), for the dial while Duplex sweeps (0: none yet). */
    @Volatile var stepHz = 0L; private set
    /** Finished sweeps, newest last, as the plot read them when they finished. */
    @Volatile var history: List<DxHistory> = emptyList(); private set
    /** The last whole sweep, as the plot read it (with its reference, if any), for the reading line. */
    @Volatile var lastFull: List<DxValue> = emptyList(); private set
    /** The reference per mode, with the band and points it was taken on (a CAL holds for that sweep only). */
    @Volatile private var cal: Map<DuplexMode, DxCal> = emptyMap()
    @Volatile var calNext = false; private set
    @Volatile var note = ""; private set
    /** Which steps the sweep leaves out for protected bands ("" for none). */
    @Volatile var skipNote = ""; private set
    /** The frequency under a finger on the plot, for the readout there (0: none). */
    @Volatile var cursorHz = 0L
    // MOTION
    @Volatile var radar: DopplerRadar? = null; private set
    @Volatile var starting = false; private set
    /** The waterfall's color floor: the spectra's median, averaged over a few seconds so the picture never re-shades at once. */
    @Volatile private var dopFloor: Float? = null
    /** The micro-Doppler picture (ARGB, [wfNb] wide, [DOP_ROWS] tall), one row added per Doppler frame and scrolled,
     *  never drawn again whole. Guarded by [wfLock]. */
    val wfLock = Any()
    var wf: IntArray? = null; private set
    var wfNb = 0; private set
    /** Rows added since the picture was made, so the screen copies it only when it moved. */
    @Volatile var wfRows = 0L; private set
    @Volatile var peak = DopplerRadar.Motion(0.0, 0.0); private set
    /** The last motion read, held a moment so the readout does not flicker between frames. */
    @Volatile var held = DxHeld(0.0, 0.0, -1_000_000_000L); private set
    @Volatile var orbScale = 1e-4

    private val _tick = MutableStateFlow(0L)
    /** Moves whenever the screen has something new to draw. */
    val tick: StateFlow<Long> = _tick.asStateFlow()
    fun refresh() { _tick.value++ }

    val running: Boolean get() = looping || radar != null
    private fun key(): String = "$startHz:$stopHz:$points"
    /** The reference for this mode, band and points, or null. */
    fun calFor(): DoubleArray? = cal[mode]?.takeIf { it.key == key() }?.db
    private fun showing(): Boolean = Apps.playing() == if (radarApp) MayhemApp.DOPPLER else MayhemApp.DUPLEX

    /**
     * Running, if it is not yet and can be: on entry, once the transmit question is answered, once a radio connects,
     * after RUN.
     */
    @Synchronized fun resume() {
        if (!showing()) return
        if (radarApp) {
            if (radar == null && !starting) { starting = true; refresh(); val my = session.get(); Thread({ goMotion(my) }, "radar-start").apply { isDaemon = true; start() } }
        } else if (live && !looping) {
            looping = true
            val my = session.get()
            Thread({ runLive(my) }, "duplex-sweep").apply { isDaemon = true; start() }
        }
    }

    /** Leaving the app: this visit's session ends, and everything it started stops. */
    fun close() {
        session.incrementAndGet()
        sweep?.stop()
        stopMotion()
    }

    /** A setting the live sweep must start over for. */
    private fun changed(clearTrace: Boolean = true) {
        if (clearTrace) { trace = emptyList(); history = emptyList(); lastFull = emptyList(); skipNote = "" }
        dirty = true
        sweep?.stop()
        refresh()
        resume()
    }

    /** The radar again from the top (a new band or level). */
    private fun restartMotion() { if (radar != null) { stopMotion(); resume() } }

    fun pickMode(m: DuplexMode) { if (m == mode) return; mode = m; note = ""; changed() }
    fun pickPoints(p: Int) { points = p; changed() }
    fun pickLevel(i: Int) {
        level = i
        if (radarApp) { refresh(); restartMotion() } else changed(false)
    }
    fun pickRadarBand(mhz: Int) {
        radarMhz = mhz
        synchronized(wfLock) { wf = null; wfNb = 0 }
        refresh(); restartMotion()
    }
    /** A band, from a preset or typed in; anything not a band (TO under FROM, nothing typed) is ignored. */
    fun setBand(a: Long, z: Long) {
        if (!(a > 0 && z > a)) return
        startHz = a; stopHz = z
        cursorHz = 0
        changed()
    }
    /** RUN and PAUSE: the analyzer sweeps until paused. */
    fun toggleLive() {
        live = !live
        if (live) { note = ""; resume() } else sweep?.stop()
        refresh()
    }
    /** CAL takes the next whole sweep as the reference; with one taken, the same button lets it go. */
    fun calTap() {
        if (calFor() != null) { cal = cal - mode; history = emptyList(); note = "reference cleared"; refresh(); return }
        calNext = true; note = "taking the reference, the next whole sweep becomes it"
        if (!live) live = true
        changed(false)
    }
    /** CLEAR: the micro-Doppler picture starts again. */
    fun clearRadar() {
        synchronized(wfLock) { wf?.fill(0) }
        wfRows++
        peak = DopplerRadar.Motion(0.0, 0.0)
        refresh()
    }

    // ---- the network analyzer ----

    /** Sweep after sweep while live and on screen, starting over whenever a setting changes. */
    private fun runLive(my: Int) {
        fun alive() = my == session.get() && showing()
        var toneKey = ""
        var heldGain = false; var tapped = false
        var lastR: PlutoSdr? = null
        try {
            // the analyzer's timing is built on its rate: wait for the stream to be running at it (the app has just asked)
            for (i in 0 until 40) { if (!alive() || DuplexApps.radio()?.rateHz == SWEEP_RATE) break; Thread.sleep(50) }
            while (live && alive()) {
                // settings read from here on are this sweep's: a change from now starts it over
                dirty = false
                val r = DuplexApps.radio()
                if (r == null) { note = "Antenna needs a radio that sends and receives at once, a PlutoSDR"; break }
                lastR = r
                val lo = max(startHz, r.limits.minHz); val hi = min(stopHz, r.limits.maxHz)
                if (hi <= lo) { note = "${r.label} tunes ${dxMhz(r.limits.minHz)} to ${dxMhz(r.limits.maxHz)} MHz"; break }
                val freqs = sweepFreqs(lo, hi, points)
                val skip = sweepSkip { DuplexApps.allowProtected() }
                val first = sweepStart(freqs, skip)
                if (first == null) { skipNote = ""; note = TxBands.message(TxBands.blocked(freqs[0] + TONE_OFFSET)!!); break }
                // the tone starts over when its level or the loopback changes; otherwise it keeps on, retuned by each step
                val want = "$level:${mode == DuplexMode.LOOP}"
                if (want != toneKey) {
                    if (toneKey.isNotEmpty()) { DuplexApps.toneOff(); for (i in 0 until 30) { if (!DuplexApps.txBusy()) break; Thread.sleep(50) } }
                    if (!alive()) break
                    r.loopback = mode == DuplexMode.LOOP
                    var on = false
                    for (i in 0 until 20) {
                        if (!alive()) break
                        on = DuplexApps.toneOn(first, DUPLEX_LEVELS[level].second)
                        if (on || !DuplexApps.txBusy()) break
                        Thread.sleep(100)
                    }
                    if (!on) { toneKey = ""; note = if (DuplexApps.needsPrompt()) "answer the transmit question to start" else DuplexApps.toneRefusal(first).ifEmpty { "the transmitter is busy with another app" }; break }
                    toneKey = want
                    // running now: a note about why it could not start has had its day
                    if (note.startsWith("answer the transmit") || note.startsWith("the transmitter is busy") || note.startsWith("transmit is switched off") || note.startsWith("blocked: ")) note = ""
                    if (dirty) continue   // changed while the tone was starting: read the settings again
                }
                if (!heldGain) { DuplexApps.holdGain(SWEEP_GAIN); heldGain = true }
                val s = NetSweep(DuplexApps.sweepRadio, SWEEP_RATE)
                sweep = s
                DuplexApps.tap({ b, n -> s.feed(b, n) }); tapped = true
                val takingCal = calNext
                trace = emptyList()
                skipNote = leftOutNote(freqs.filter(skip))
                refresh()
                val pts = s.run(freqs, skip) { p, _ -> trace = trace + p; stepHz = p.hz; refresh() }
                if (!alive()) break
                if (dirty || pts.size != freqs.size) continue   // a setting changed or PAUSE: start over, or stop
                if (takingCal) {
                    cal = cal + (mode to DxCal(key(), DoubleArray(pts.size) { pts[it].db }, s.skipped))
                    calNext = false; history = emptyList(); lastFull = values()
                    note = when (mode) {
                        DuplexMode.REFLECT -> "reference taken, now put the antenna on the test port"
                        DuplexMode.THRU -> "reference taken, now put the device in place of the cable"
                        else -> "reference taken"
                    }
                } else {
                    if (note.startsWith("reference taken")) note = ""
                    val full = values()
                    lastFull = full
                    history = (history + DxHistory(DoubleArray(full.size) { full[it].v }, key())).takeLast(DUPLEX_HISTORY)
                }
            }
        } catch (e: InterruptedException) {
        } catch (t: Throwable) {
            Diag.log("Duplex: ${t.message}")
            note = t.message ?: "stopped"
        } finally {
            if (tapped) DuplexApps.tap(null)
            if (toneKey.isNotEmpty()) DuplexApps.toneOff()
            if (heldGain) DuplexApps.holdGain(null)
            lastR?.loopback = false
            sweep = null
            looping = false
            refresh()
        }
    }

    // ---- the radar ----

    private fun goMotion(my: Int) {
        fun alive() = my == session.get() && showing()
        try {
            val r = DuplexApps.radio()
            if (r == null) { note = "Radar needs a radio that sends and receives at once, a PlutoSDR"; return }
            val hz = radarMhz * 1_000_000L
            if (hz < r.limits.minHz || hz > r.limits.maxHz) { note = "${r.label} tunes ${dxMhz(r.limits.minHz)} to ${dxMhz(r.limits.maxHz)} MHz"; return }
            r.loopback = false
            var on = false
            // the radar's timing is built on its rate: wait for the stream to be running at it (the app has just asked)
            for (i in 0 until 40) { if (!alive() || r.rateHz == SWEEP_RATE) break; Thread.sleep(50) }
            // a tone still ending (the last band's, a moment ago) is let finish first
            for (i in 0 until 20) {
                if (!alive()) break
                on = DuplexApps.toneOn(hz, DUPLEX_LEVELS[level].second)
                if (on || !DuplexApps.txBusy()) break
                Thread.sleep(100)
            }
            if (on && !alive()) { DuplexApps.toneOff(); return }   // left while it was starting: nothing is left on
            if (!on) { note = if (DuplexApps.needsPrompt()) "answer the transmit question to start" else DuplexApps.toneRefusal(hz).ifEmpty { "the transmitter is busy with another app" }; return }
            DuplexApps.holdGain(RADAR_GAIN)
            DuplexApps.sweepRadio.tuneBoth(hz)
            if (!alive()) { DuplexApps.toneOff(); DuplexApps.holdGain(null); return }
            dopFloor = null; orbScale = 1e-4; note = ""
            synchronized(wfLock) { wf = null; wfNb = 0 }
            val rd = DopplerRadar(SWEEP_RATE, TONE_OFFSET, { spec -> onFrame(spec) })
            // a frame drawn across a break is covered by the one before it (taking it off would scroll the waterfall back)
            rd.onBreak = { wfRepeat() }
            radar = rd
            DuplexApps.tap({ b, n -> rd.feed(b, n) }, { rd.gap() })
            Diag.log("Radar: on $radarMhz MHz")
        } catch (e: InterruptedException) {
        } catch (t: Throwable) {
            Diag.log("Radar: ${t.message}")
            note = t.message ?: "stopped"
        } finally {
            starting = false
            refresh()
        }
    }

    private fun onFrame(spec: FloatArray) {
        val sorted = spec.copyOf(); sorted.sort()
        val med = sorted[spec.size shr 1]
        val f = dopFloor
        dopFloor = if (f == null) med else f + 0.05f * (med - f)
        wfRow(spec)
        val p = radar?.motion(MOVING_DB) ?: DopplerRadar.Motion(0.0, 0.0)
        peak = p
        if (p.overDb >= MOVING_DB) held = DxHeld(p.hz, p.overDb, System.currentTimeMillis())
        refresh()
    }

    private fun stopMotion() {
        val r = radar ?: return
        Diag.log(String.format(Locale.US, "Radar: stopped, still echo %.0f dBFS, LOs %.1f Hz apart, %d breaks in the tone skipped", r.stillDb, abs(r.offsetHz), r.breaks))
        radar = null
        DuplexApps.tap(null)
        DuplexApps.toneOff()
        DuplexApps.holdGain(null)
        note = ""
        refresh()
    }

    /** Doppler Hz to speed, m/s (positive: toward). */
    fun speed(hz: Double): Double = hz * LIGHT_SPEED / (radarMhz * 1e6) / 2

    /** The bins on view: about ±6 m/s, what people and things near the antennas do, whatever the band. */
    fun view(): Triple<Int, Int, Int> {
        val n = DopplerRadar.N
        val half = max(96, min(n / 2, (2 * VIEW_MS / (LIGHT_SPEED / (radarMhz * 1e6)) / (DopplerRadar.OUT_RATE.toDouble() / n)).roundToInt()))
        return Triple(half, n / 2 - half, 2 * half)
    }

    /** One Doppler frame onto the waterfall: the picture moves down a row and the frame is colored in at the top, its
     *  colors from a floor that follows the spectra's median (slowly), 40 dB up to full. */
    private fun wfRow(spec: FloatArray) {
        val (_, b0, nb) = view()
        val floor = dopFloor ?: 0f
        synchronized(wfLock) {
            var img = wf
            if (img == null || wfNb != nb) { img = IntArray(nb * DOP_ROWS); wf = img; wfNb = nb }
            System.arraycopy(img, 0, img, nb, nb * (DOP_ROWS - 1))
            for (i in 0 until nb) {
                val t = (spec[b0 + i] - floor - 3f) / 40f
                val k = (t * 255).roundToInt().coerceIn(0, 255)
                img[i] = (LUT[k] and 0x00ffffff) or ((if (t > 0) 255 else 90) shl 24)
            }
        }
        wfRows++
    }
    /** A frame drawn across a break is covered by the row before it. */
    private fun wfRepeat() {
        synchronized(wfLock) { val img = wf ?: return; System.arraycopy(img, wfNb, img, 0, wfNb) }
        wfRows++
    }

    /** The trace as the mode reads it: raw dB full scale, or against the reference. */
    fun values(): List<DxValue> {
        val c = calFor(); val left = cal[mode]?.skipped
        // a step the reference left out has nothing to be read against, so it has no value either
        return trace.mapIndexed { i, p -> DxValue(p.hz, if (c != null && i < c.size && c[i].isFinite()) p.db - c[i] else if (c != null && left?.contains(i) == true) Double.NaN else p.db) }
    }

    /** The status line's head: what is running, in words. */
    fun head(): String = if (mode == DuplexMode.MOTION)
        listOf("$radarMhz MHz", String.format(Locale.US, "λ %.1f cm", LIGHT_SPEED / (radarMhz * 1e6) * 100),
            if (radar != null) "ON" else if (starting) "STARTING" else "OFF").joinToString(" · ")
    else {
        val step = (stopHz - startHz).toDouble() / max(1, points - 1)
        val steps = if (step >= 1e6) String.format(Locale.US, "%.2f MHz", step / 1e6) else "${Math.round(step / 1e3)} kHz"
        listOf("$points points", "$steps steps",
            if (calFor() != null) "CALIBRATED" else "NOT CALIBRATED", if (live) "LIVE" else "PAUSED").joinToString(" · ")
    }

    /** Whether a sweep is running now (the progress bar over the plot). */
    val sweeping: Boolean get() = sweep?.running == true

    companion object {
        /** The heat palette as a table (256 steps), so a row costs a lookup a pixel: blue at the floor round to red,
         *  washing out to white at the very top (ui/Waterfall.kt heat). */
        val LUT = IntArray(256) { i ->
            val t = i / 255f
            val sat = if (t > 0.85f) ((1f - t) / 0.15f).coerceIn(0f, 1f) else 1f
            android.graphics.Color.HSVToColor(floatArrayOf(240f * (1f - t), sat, (0.10f + t * 1.5f).coerceIn(0f, 1f)))
        }
    }
}
