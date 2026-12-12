package com.rocketgod.mayhem.core

import android.content.Context
import com.rocketgod.mayhem.core.airband.GUARD_HZ
import com.rocketgod.mayhem.core.airband.GUARD_LABEL
import com.rocketgod.mayhem.core.airband.HACKRF_AIR_RATES
import com.rocketgod.mayhem.core.airband.MIL_DWELL_MS
import com.rocketgod.mayhem.core.airband.MIL_HANG_MS
import com.rocketgod.mayhem.core.airband.MIL_LO
import com.rocketgod.mayhem.core.airband.RTL_AIR_RATES
import com.rocketgod.mayhem.core.airband.airMhz
import com.rocketgod.mayhem.core.airband.airSpanHalf
import com.rocketgod.mayhem.core.airband.milField
import com.rocketgod.mayhem.core.airband.milLabels
import com.rocketgod.mayhem.core.airband.milWindowChans
import com.rocketgod.mayhem.core.airband.milWindowOf
import com.rocketgod.mayhem.core.airband.milWindowStep
import com.rocketgod.mayhem.core.airband.milWindows
import com.rocketgod.mayhem.core.atlas.Atlas
import com.rocketgod.mayhem.core.cb.CbSnap
import com.rocketgod.mayhem.core.hamplus.HpParams
import com.rocketgod.mayhem.core.hamplus.HpPrefs
import com.rocketgod.mayhem.core.military.HFGCS_FREQS
import com.rocketgod.mayhem.core.military.HFGCS_PREF
import com.rocketgod.mayhem.core.military.HF_TOP_HZ
import com.rocketgod.mayhem.core.military.MIL_BANDS
import com.rocketgod.mayhem.core.military.MilBand
import com.rocketgod.mayhem.core.military.MilitaryEngine
import com.rocketgod.mayhem.core.military.hfInSpan
import com.rocketgod.mayhem.core.military.hfgcsFit
import com.rocketgod.mayhem.core.military.khz
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.max

/**
 * The Military app: HFGCS voice, ALE and military air UHF, the bands picked watched in turn. On HF the HFGCS watcher
 * and the ALE reader share the span; with UHF picked too the radio takes turns, HF for [MIL_HF_DWELL_MS] then a UHF
 * window for [MIL_DWELL_MS], either staying while traffic is on the air there and [MIL_HANG_MS] after. A band is off
 * only when this radio cannot tune it. Remembered on the device: the bands, the HFGCS frequencies picked, an HF center
 * set by hand, the audio and the mutes. Twin of the web's milUi in main.ts.
 */
object Military {
    private const val PREFS = "mayhem"
    private const val K_STATE = "military.v1"
    /** On HF the span stays this long before a UHF window gets its turn (ms). */
    const val MIL_HF_DWELL_MS = 20_000.0
    val NAMES: Map<MilBand, String> = mapOf(MilBand.HFGCS to "HFGCS VOICE", MilBand.ALE to "ALE", MilBand.UHF to "MIL AIR UHF")
    val SUBS: Map<MilBand, String> = mapOf(MilBand.HFGCS to "USB · 4.7–15 MHZ", MilBand.ALE to "2G · ANY HF CHANNEL", MilBand.UHF to "AM · 225–400 MHZ")

    val engine = MilitaryEngine()
    /** The frame's log (the app writes its transmissions and calls to its own lists). */
    val log = PacketLog()
    private var ctx: Context? = null

    private val _on = MutableStateFlow(mapOf(MilBand.HFGCS to true, MilBand.ALE to true, MilBand.UHF to false))
    /** The bands picked (HFGCS and ALE by default; UHF is opt-in). */
    val on: StateFlow<Map<MilBand, Boolean>> = _on.asStateFlow()
    private val _hf = MutableStateFlow(HFGCS_FREQS)
    /** The HFGCS frequencies picked. */
    val hfPicks: StateFlow<List<Long>> = _hf.asStateFlow()
    @Volatile private var hfCenter = 0L
    private val _audioOn = MutableStateFlow(true)
    val audioOn: StateFlow<Boolean> = _audioOn.asStateFlow()
    private val _gain = MutableStateFlow(1.0)
    val gain: StateFlow<Double> = _gain.asStateFlow()
    private val _mute = MutableStateFlow<List<String>>(emptyList())
    val mute: StateFlow<List<String>> = _mute.asStateFlow()

    /** Where the radio is and what comes next, as the screen shows it. kind: "hf", "uhf" or "" (nothing to watch). */
    data class Watch(val kind: String, val lo: Long, val hi: Long, val next: String, val left: Int, val held: Boolean, val paused: Boolean, val watching: List<Long>, val uhfWindows: Int)
    private val _watch = MutableStateFlow(Watch("", 0, 0, "", 0, false, false, emptyList(), 0))
    val watch: StateFlow<Watch> = _watch.asStateFlow()

    @Volatile private var cur = ""
    @Volatile private var uhfIdx = 0
    @Volatile private var until = 0.0
    @Volatile private var hold = 0.0
    @Volatile private var paused = false
    @Volatile private var rate = 0
    @Volatile private var hfC = 0L
    @Volatile private var watching: List<Long> = emptyList()
    @Volatile private var uhfWins: List<Long> = emptyList()
    @Volatile private var uhfLabels: Map<Long, String> = mapOf(GUARD_HZ to GUARD_LABEL)

    fun init(c: Context) {
        ctx = c.applicationContext
        runCatching {
            val v = JSONObject(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_STATE, null) ?: return)
            v.optJSONObject("on")?.let { o -> _on.value = MIL_BANDS.associateWith { o.optBoolean(it.name.lowercase(), _on.value[it] == true) } }
            v.optJSONArray("hf")?.let { a -> val got = (0 until a.length()).map { a.optLong(it) }; _hf.value = HFGCS_FREQS.filter { it in got } }
            hfCenter = v.optLong("hfCenter"); _audioOn.value = v.optBoolean("audioOn", true)
            _gain.value = v.optDouble("gain", 1.0).takeIf { it.isFinite() && it > 0 } ?: 1.0
            val m = v.optJSONArray("mute") ?: JSONArray(); _mute.value = (0 until m.length()).map { m.optString(it) }
        }
    }
    private fun save() {
        val on = JSONObject(); for (b in MIL_BANDS) on.put(b.name.lowercase(), _on.value[b] == true)
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putString(K_STATE, JSONObject().put("on", on).put("hf", JSONArray(_hf.value))
            .put("hfCenter", hfCenter).put("audioOn", _audioOn.value).put("gain", _gain.value).put("mute", JSONArray(_mute.value)).toString())?.apply()
    }
    private fun pushParams() {
        val p = HpParams(engine.hf.params.thresholdDb, HpParams.Mode.MIX, if (_audioOn.value) _gain.value else 0.0)
        engine.hf.setParams(p); engine.uhf.setParams(HpParams(engine.uhf.params.thresholdDb, HpParams.Mode.MIX, p.volume))
    }
    private fun pushPrefs() { val p = HpPrefs(mute = _mute.value); engine.hf.setPrefs(p); engine.uhf.setPrefs(p) }

    /** The rate the app runs at: a HackRF's widest Airband rate (20 MS/s holds every HFGCS frequency), an RTL-SDR 2.4 MS/s. */
    private fun milRate(): Int {
        val all = if (Radio.kind.value == Radio.Kind.RTLSDR) RTL_AIR_RATES else HACKRF_AIR_RATES
        return all.filter { Radio.canSample(Radio.limits, it) }.maxOrNull() ?: 2_000_000
    }

    /** Why a band is not on this radio ("" when it is): HF needs a radio that tunes below 24 MHz. Nothing attached: nothing dimmed. */
    fun why(b: MilBand): String {
        if (Radio.kind.value == Radio.Kind.NONE) return ""
        val l = Radio.limits
        val lo = if (b == MilBand.UHF) MIL_LO else HFGCS_FREQS[0]
        if (Radio.canTune(l, lo)) return ""
        val range = "outside this radio's ${l.minHz / 1_000_000}–${l.maxHz / 1_000_000} MHz"
        return if (b != MilBand.UHF && Radio.kind.value == Radio.Kind.RTLSDR && Radio.caps?.directSampling == true) "$range, turn on Direct sampling in the radio settings to reach HF" else range
    }
    fun whyAll(): Map<MilBand, String> = MIL_BANDS.associateWith { why(it) }
    private fun hfOn(): Boolean = (_on.value[MilBand.HFGCS] == true && why(MilBand.HFGCS).isEmpty()) || (_on.value[MilBand.ALE] == true && why(MilBand.ALE).isEmpty())
    private fun uhfOn(): Boolean = _on.value[MilBand.UHF] == true && why(MilBand.UHF).isEmpty()

    /** HFGCS labels its channels by frequency, UHF by GUARD and the fields near that publish theirs. */
    fun label(hz: Long): String = if (hz < HF_TOP_HZ) "HFGCS ${khz(hz)} kHz" else uhfLabels[hz]?.let { "$it ${airMhz(hz)}" } ?: airMhz(hz)

    private class HfPlan(val centerHz: Long, val watching: List<Long>)
    /** The HF span: the HFGCS picks fitted at the app's rate (or the center set by hand), and which picks it holds. */
    private fun hfPlan(): HfPlan {
        val r = if (rate > 0) rate else milRate()
        val picks = _hf.value.ifEmpty { HFGCS_PREF.take(1) }
        val c = if (hfCenter > 0) hfCenter else hfgcsFit(picks, listOf(r)).centerHz
        return HfPlan(c, if (_on.value[MilBand.HFGCS] == true) hfInSpan(_hf.value, c, r) else emptyList())
    }
    /** The HFGCS picks the span holds now (or would, on HF). */
    fun watchingNow(): List<Long> = hfPlan().watching
    private fun fields() = (Geo.fix.value ?: Geo.lastKnownPos())?.let { Atlas.data.value.uhfAirports(it.first, it.second, Airband.NEAR_KM) }.orEmpty()

    private fun bandsToEngine() {
        engine.on = mapOf(MilBand.HFGCS to (_on.value[MilBand.HFGCS] == true && why(MilBand.HFGCS).isEmpty()), MilBand.ALE to (_on.value[MilBand.ALE] == true && why(MilBand.ALE).isEmpty()), MilBand.UHF to uhfOn())
    }

    /** Sets the radio up for the bands picked and starts where it should: HF when picked, else the UHF window holding GUARD. */
    private fun apply() {
        rate = milRate(); uhfWins = milWindows(rate)
        uhfLabels = milLabels(fields().map { milField(it) })
        bandsToEngine()
        if (uhfIdx >= uhfWins.size) uhfIdx = 0
        if (uhfIdx == 0) uhfIdx = max(0, milWindowOf(GUARD_HZ, rate))
        val first = if (hfOn()) "hf" else if (uhfOn()) "uhf" else ""
        cur = ""
        val hz = if (first == "uhf") uhfWins[uhfIdx] else hfPlan().centerHz
        engine.centerHz = hz
        SdrEngine.configure(SdrEngine.Mode.NONE, hz, rate, 32, 40, true, engine)
        pushParams(); pushPrefs()
        go(first)
    }
    /** The radio to HF or to the current UHF window, with that band's channels. */
    private fun go(kind: String) {
        val now = System.currentTimeMillis().toDouble()
        cur = kind; hold = 0.0
        until = now + if (kind == "hf") MIL_HF_DWELL_MS else MIL_DWELL_MS
        if (kind.isEmpty()) { watching = emptyList(); publish(); return }
        val hz: Long
        if (kind == "hf") {
            val p = hfPlan(); hz = p.centerHz; hfC = hz; watching = p.watching
            engine.hf.setChannels(p.watching)
        } else {
            hz = uhfWins[uhfIdx]
            engine.uhf.setChannels(milWindowChans(hz, rate).map { it to (uhfLabels[it] ?: "") }, true, true)
        }
        engine.centerHz = hz
        if (Apps.playing() == MayhemApp.MILITARY) SdrEngine.tune(hz)
        publish()
    }
    /** Where to go next: HF and UHF take turns when both are picked; UHF alone steps through its windows. */
    fun next() {
        val hf = hfOn(); val uhf = uhfOn()
        when (cur) {
            "hf" -> go(if (uhf) "uhf" else if (hf) "hf" else "")
            "uhf" -> { uhfIdx = (uhfIdx + 1) % max(1, uhfWins.size); go(if (hf) "hf" else if (uhf) "uhf" else "") }
            else -> go(if (hf) "hf" else if (uhf) "uhf" else "")
        }
    }
    /** What comes after this, as the screen says it ("" when the radio stays). */
    private fun nextName(): String {
        val hf = hfOn(); val uhf = uhfOn()
        return when (cur) {
            "hf" -> if (uhf) "UHF" else ""
            "uhf" -> if (hf) "HF" else if (uhfWins.size > 1) "the next UHF window" else ""
            else -> ""
        }
    }
    /** Twice a second while the app is open: stay while traffic is on the air (and a little after), else move on when this turn is over. */
    fun tick() {
        if (cur.isEmpty() || Apps.playing() != MayhemApp.MILITARY) { publish(); return }
        val now = System.currentTimeMillis().toDouble()
        val busy = if (cur == "hf") (engine.hf.snap.value as? CbSnap)?.chans?.any { it.open } == true || engine.ale.snap.value?.readers?.any { it.locked } == true
            else (engine.uhf.snap.value as? CbSnap)?.chans?.any { it.open } == true
        if (busy) hold = now + MIL_HANG_MS
        if (!paused && nextName().isNotEmpty() && now >= until && now >= hold) next()
        publish()
    }
    fun togglePause() { paused = !paused; if (!paused) until = System.currentTimeMillis() + MIL_DWELL_MS; publish() }
    /** The span moved by hand (the waterfall, the keypad): on HF that center is kept (and the HFGCS picks it holds are watched); on UHF the window there. */
    fun retune(hz: Long) {
        if (cur.isEmpty()) { SdrEngine.tune(hz); return }
        if (hz < HF_TOP_HZ) {
            hfCenter = hz; save()
            val p = hfPlan(); hfC = hz; watching = p.watching
            engine.hf.setChannels(p.watching); engine.centerHz = hz; SdrEngine.tune(hz)
            if (cur != "hf") { cur = "hf"; until = System.currentTimeMillis() + MIL_HF_DWELL_MS }
        } else {
            val i = milWindowOf(hz, rate); if (i < 0) { SdrEngine.tune(hz); return }
            uhfIdx = i; paused = true; go("uhf")
        }
        publish()
    }
    fun open() {
        paused = false
        apply()
    }
    /** The atlas arrived: UHF labels follow (nothing is retuned). */
    fun atlasReady() {
        if (Apps.playing() != MayhemApp.MILITARY) return
        uhfLabels = milLabels(fields().map { milField(it) })
        if (cur == "uhf") engine.uhf.setLabels(uhfLabels)
    }
    /** A band chip: toggles in or out; at least one stays picked. Returns the reason when the radio cannot reach it. */
    fun setBand(b: MilBand): String {
        val w = why(b); if (w.isNotEmpty()) return "${NAMES[b]}, $w"
        val nx = _on.value.toMutableMap(); nx[b] = nx[b] != true
        if (MIL_BANDS.none { nx[it] == true && why(it).isEmpty() }) return ""
        _on.value = nx; save(); paused = false
        if (Apps.playing() == MayhemApp.MILITARY) apply() else publish()
        return ""
    }
    /** An HFGCS frequency chip: in or out of the picks; the HF span refits to them (a center set by hand is let go). */
    fun setHf(hz: Long) {
        val p = _hf.value
        _hf.value = if (hz in p) p - hz else HFGCS_FREQS.filter { it == hz || it in p }
        hfCenter = 0; save()
        if (cur == "hf") go("hf") else publish()
    }
    fun setAudio(on: Boolean, gain: Double = _gain.value) { _audioOn.value = on; _gain.value = gain.coerceIn(0.0, 1.5); save(); pushParams() }
    fun toggleMute(key: String) { val m = _mute.value; _mute.value = if (key in m) m - key else m + key; save(); pushPrefs() }
    fun replay(eng: String, id: Int, label: String): Boolean = (if (eng == "uhf") engine.uhf else engine.hf).replayTx(listOf(id), label, "tx")
    fun stopReplay() { engine.hf.stopReplay(); engine.uhf.stopReplay() }
    fun clear() { engine.hf.clear(); engine.uhf.clear(); engine.ale.clear() }

    private fun publish() {
        val now = System.currentTimeMillis().toDouble()
        val r = if (rate > 0) rate else milRate()
        val half = airSpanHalf(r).toLong()
        val c = if (cur == "hf") hfC else uhfWins.getOrNull(uhfIdx) ?: 0L
        val wh = if (cur == "uhf") milWindowStep(r) / 2 else half
        _watch.value = Watch(cur, c - wh, c + wh, nextName(), max(0, ceil((until - now) / 1000).toInt()), hold > now, paused, if (cur == "hf") watching else hfPlan().watching, uhfWins.size)
    }
}
