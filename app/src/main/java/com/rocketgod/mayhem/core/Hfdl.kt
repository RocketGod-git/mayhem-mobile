package com.rocketgod.mayhem.core

import com.rocketgod.mayhem.core.apps.LatLon
import com.rocketgod.mayhem.core.hfdl.HFDL_ALL_KHZ
import com.rocketgod.mayhem.core.hfdl.HFDL_HACKRF_RATES
import com.rocketgod.mayhem.core.hfdl.HFDL_RTL_RATES
import com.rocketgod.mayhem.core.hfdl.HfdlDecoder
import com.rocketgod.mayhem.core.hfdl.HfdlFit
import com.rocketgod.mayhem.core.hfdl.hfdlPlan
import com.rocketgod.mayhem.core.hfdl.hfdlScores
import com.rocketgod.mayhem.core.hfdl.hfdlTzLon
import com.rocketgod.mayhem.core.hfdl.worthRetune
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * HFDL, the HF band of Flight Msgs: where to listen from here and now (the plan picks the frequencies by location and
 * the hour, then by what the stations' squitters say is in use), the span set to hold the best of them, and every
 * HFDL frequency in it decoded at once ([HfdlDecoder]). A retune happens only when a new plan holds clearly more
 * (worthRetune), and not within two minutes of the last unless a new location fix comes in. Twin of the web's hfdlUi
 * in main.ts.
 */
object Hfdl {
    val log = PacketLog()
    val decoder = HfdlDecoder(log)
    private val _fit = MutableStateFlow<HfdlFit?>(null)
    /** The plan the radio is on (null before the band first opens). */
    val fit: StateFlow<HfdlFit?> = _fit.asStateFlow()
    @Volatile private var planAt = 0L
    @Volatile private var checkAt = 0L

    private fun home(): LatLon? = (Geo.fix.value ?: Geo.lastKnownPos())?.let { LatLon(it.first, it.second) }
    private fun rates(): List<Int> = if (Radio.kind.value == Radio.Kind.RTLSDR) HFDL_RTL_RATES else HFDL_HACKRF_RATES.filter { Radio.canSample(Radio.limits, it) }.ifEmpty { HFDL_HACKRF_RATES }
    /** Whether the connected radio tunes any HFDL frequency at all (no radio: yes, a HackRF may be next). */
    private fun reach(): Boolean = Radio.kind.value == Radio.Kind.NONE || HFDL_ALL_KHZ.any { Radio.canTune(Radio.limits, it * 1000L) }

    /** The plan for here and now on this radio. A radio that cannot reach HF gets the span it would have had, and the screen says why nothing decodes. */
    fun planNow(now: Long = System.currentTimeMillis()): HfdlFit {
        val act = decoder.book.active(now); val tz = hfdlTzLon(now)
        val lim = if (Radio.kind.value == Radio.Kind.NONE) null else Radio.limits
        val fit = hfdlPlan(home(), now, rates(), act, lim?.minHz?.toDouble() ?: 0.0, lim?.maxHz?.toDouble() ?: Double.POSITIVE_INFINITY, tz)
        return if (fit.khz.isNotEmpty()) fit else hfdlPlan(home(), now, rates(), act, 0.0, Double.POSITIVE_INFINITY, tz)
    }
    private fun apply(f: HfdlFit) {
        _fit.value = f; planAt = System.currentTimeMillis()
        decoder.centerHz = f.centerHz; decoder.setChannels(f.khz)
        SdrEngine.configure(SdrEngine.Mode.NONE, f.centerHz, f.rate, 32, 40, true, decoder)
        com.rocketgod.mayhem.Diag.log("HFDL: ${f.khz.size} ${if (f.khz.size == 1) "frequency" else "frequencies"} around %.3f MHz at %.1f MS/s".format(java.util.Locale.US, f.centerHz / 1e6, f.rate / 1e6))
    }
    /** The band opened. */
    fun open() {
        decoder.onSquitter = { replan() }
        decoder.onNote = { com.rocketgod.mayhem.Diag.log(it) }
        apply(planNow())
    }
    /**
     * A new location, squitter or hour: a retune only when the new plan holds clearly more, and not within two minutes
     * of the last unless [force] (a location fix).
     */
    fun replan(force: Boolean = false) {
        if (Apps.playing() != MayhemApp.HFDL) return
        val cur = _fit.value ?: return
        val t = System.currentTimeMillis()
        if (!force && (t - planAt < 120_000 || t - checkAt < 30_000)) return
        checkAt = t
        val act = decoder.book.active(t); val next = planNow(t)
        if (worthRetune(cur, next, hfdlScores(home(), t, act, hfdlTzLon(t)), act)) apply(next)
    }
    /** Why nothing will decode on HFDL with this radio ("" when it reaches HF): a cause the radio itself states. */
    fun why(): String {
        if (reach()) return ""
        val label = Radio.label.ifEmpty { Radio.name }
        if (Radio.kind.value == Radio.Kind.RTLSDR && Radio.caps?.directSampling == true && !SdrEngine.directSampling.value)
            return "$label reaches HF by direct sampling, and direct sampling is off. Turn it on in Settings, RADIO."
        return "$label cannot tune HF, it starts at ${Radio.limits.minHz / 1_000_000} MHz. Nothing will decode here. A HackRF, an RTL-SDR Blog V4 or an R820T dongle with direct sampling reaches HF."
    }
    fun clear() { decoder.book.clear() }
}
