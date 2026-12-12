package com.rocketgod.mayhem.core

import android.content.Context
import com.rocketgod.mayhem.core.airband.AirFit
import com.rocketgod.mayhem.core.airband.AirbandEngine
import com.rocketgod.mayhem.core.airband.HACKRF_AIR_RATES
import com.rocketgod.mayhem.core.airband.RTL_AIR_RATES
import com.rocketgod.mayhem.core.airband.airFit
import com.rocketgod.mayhem.core.airband.airName
import com.rocketgod.mayhem.core.airband.airScanCenter
import com.rocketgod.mayhem.core.airband.airScanLabels
import com.rocketgod.mayhem.core.airband.airWide
import com.rocketgod.mayhem.core.airband.airScanList
import com.rocketgod.mayhem.core.airband.uses833
import com.rocketgod.mayhem.core.airband.AIR_DC_HZ
import com.rocketgod.mayhem.core.airband.GUARD_HZ
import com.rocketgod.mayhem.core.airband.GUARD_LABEL
import com.rocketgod.mayhem.core.airband.MilScan
import com.rocketgod.mayhem.core.airband.airMhz
import com.rocketgod.mayhem.core.airband.airSpanHalf
import com.rocketgod.mayhem.core.airband.milAirportChans
import com.rocketgod.mayhem.core.airband.milField
import com.rocketgod.mayhem.core.airband.milLabels
import com.rocketgod.mayhem.core.airband.milScanList
import com.rocketgod.mayhem.core.airband.milWindowChans
import com.rocketgod.mayhem.core.airband.milWindowOf
import com.rocketgod.mayhem.core.airband.milWindowStep
import com.rocketgod.mayhem.core.airband.milWindows
import com.rocketgod.mayhem.core.atlas.Atlas
import com.rocketgod.mayhem.core.atlas.AtlasAirport
import com.rocketgod.mayhem.core.hamplus.HpParams
import com.rocketgod.mayhem.core.hamplus.HpPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Airband on the phone: every aviation voice channel in the span at once, AM, on the CB engine's multi-channel AM path
 * ([AirbandEngine]). On open it takes the nearest airport with voice channels from the atlas and the smallest span
 * covering as many of them as fit; the AIRPORT chip picks another within 150 km, or SCAN BAND (118 to 137 MHz, where
 * every channel that shows activity gets a row). With no atlas data it works in SCAN BAND. MIX hears every open channel
 * with the newest talker slightly louder, SOLO one. Remembered on the device: the last airport, the mode, the mutes.
 */
object Airband {
    private const val PREFS = "mayhem"
    private const val K_STATE = "airband.state"
    /** The band (CIVIL VHF or MILITARY UHF) and the UHF field picked, kept apart from the VHF state (as web's mm.airband.band / .uhf). */
    private const val K_BAND = "airband.band"
    private const val K_UHF = "airband.uhf"
    /** The airport id SCAN BAND is kept under. */
    const val SCAN = "SCAN"
    /** Airports offered within this far (km). */
    const val NEAR_KM = 150.0

    val engine = AirbandEngine()
    val log = PacketLog()
    private var ctx: Context? = null

    /** What the screen shows of the plan: the airport (null: SCAN BAND), the span, the channels left outside it. */
    data class View(val airport: AtlasAirport?, val fit: AirFit?, val outside: Int)
    private val _view = MutableStateFlow(View(null, null, 0))
    val view: StateFlow<View> = _view.asStateFlow()
    private val _prefs = MutableStateFlow(HpPrefs())
    /** Mutes, and the channel heard alone in SOLO (hold). */
    val prefs: StateFlow<HpPrefs> = _prefs.asStateFlow()
    private val _solo = MutableStateFlow(false)
    /** SOLO (one channel heard) or MIX (every open channel). */
    val solo: StateFlow<Boolean> = _solo.asStateFlow()
    private val _audioOn = MutableStateFlow(true)
    val audioOn: StateFlow<Boolean> = _audioOn.asStateFlow()
    private val _gain = MutableStateFlow(1.0)
    val gain: StateFlow<Double> = _gain.asStateFlow()
    /** The airport picked by hand: its id, [SCAN], or "" (none: a wide radio scans the band, a narrow one opens the nearest). */
    @Volatile private var airportId = ""
    /** The airport last opened, kept on the device: the next visit opens straight on it while the atlas loads. */
    @Volatile private var lastAp: AtlasAirport? = null
    /** Where SCAN BAND was left on a radio whose span does not hold the band (0: not moved). */
    @Volatile private var scanCenter = 0L

    private val _uhf = MutableStateFlow(false)
    /** MILITARY UHF (225 to 400 MHz) picked instead of CIVIL VHF. */
    val uhf: StateFlow<Boolean> = _uhf.asStateFlow()
    /** UHF: the field picked ("" SCAN BAND), the one open, its channels (and which the span holds), the labels, the scan. */
    @Volatile private var uhfAirport = ""
    @Volatile private var uhfAp: AtlasAirport? = null
    @Volatile private var uhfBase: List<Pair<Long, String>> = emptyList()
    @Volatile private var uhfLabels: Map<Long, String> = mapOf(GUARD_HZ to GUARD_LABEL)
    @Volatile private var uhfScan: MilScan? = null
    @Volatile private var uhfWins: List<Long> = emptyList()
    @Volatile private var uhfRate = 0
    /** SCAN BAND on UHF as the screen shows it: the window (of how many), its edges, seconds left, paused, held by traffic. */
    data class UhfScanView(val idx: Int, val n: Int, val lo: Long, val hi: Long, val left: Int, val paused: Boolean, val held: Boolean)
    private val _uhfScan = MutableStateFlow<UhfScanView?>(null)
    val uhfScanView: StateFlow<UhfScanView?> = _uhfScan.asStateFlow()

    fun init(c: Context) {
        ctx = c.applicationContext
        runCatching {
            val sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            _uhf.value = sp.getString(K_BAND, "vhf") == "uhf"; uhfAirport = sp.getString(K_UHF, "") ?: ""
        }
        runCatching {
            val v = JSONObject(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_STATE, null) ?: "")
            airportId = v.optString("airport"); scanCenter = v.optLong("scanCenter")
            _solo.value = v.optString("mode") == "solo"
            _audioOn.value = v.optBoolean("on", true)
            _gain.value = v.optDouble("gain", 1.0).takeIf { it.isFinite() && it > 0 } ?: 1.0
            val m = v.optJSONArray("mute") ?: JSONArray()
            _prefs.value = HpPrefs(mute = (0 until m.length()).map { m.optString(it) }, hold = if (_solo.value) v.optString("solo") else "")
            lastAp = v.optJSONObject("ap")?.let { apFrom(it) }
        }
    }
    private fun apJson(a: AtlasAirport): JSONObject = JSONObject().put("ident", a.icao).put("name", a.name).put("lat", a.lat).put("lon", a.lon).put("km", a.km)
        .put("chans", JSONArray(a.freqs.map { JSONObject().put("hz", it.hz).put("type", it.type).put("desc", it.desc) }))
    private fun apFrom(o: JSONObject): AtlasAirport? {
        val id = o.optString("ident"); val ch = o.optJSONArray("chans") ?: return null
        if (id.isEmpty()) return null
        val freqs = (0 until ch.length()).mapNotNull { k -> ch.optJSONObject(k)?.let { c -> c.optLong("hz").takeIf { it > 0 }?.let { com.rocketgod.mayhem.core.atlas.AtlasAir(it, id, o.optString("name"), c.optString("type"), c.optString("desc"), o.optDouble("lat"), o.optDouble("lon")) } } }
        return if (freqs.isEmpty()) null else AtlasAirport(id, o.optString("name"), o.optDouble("lat"), o.optDouble("lon"), o.optDouble("km"), freqs)
    }
    private fun save() {
        val p = _prefs.value
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putString(K_STATE, JSONObject().put("airport", airportId).put("scanCenter", scanCenter)
            .put("mode", if (_solo.value) "solo" else "mix").put("solo", p.hold).put("on", _audioOn.value).put("gain", _gain.value).put("mute", JSONArray(p.mute))
            .put("ap", lastAp?.let { apJson(it) }).toString())?.apply()
    }
    private fun push() {
        engine.setPrefs(_prefs.value)
        engine.setParams(HpParams(engine.params.thresholdDb, HpParams.Mode.MIX, if (_audioOn.value) _gain.value else 0.0))
    }

    /** The airports with voice channels within 150 km, nearest first (empty with no position or no atlas). */
    fun airports(): List<AtlasAirport> {
        val pos = Geo.fix.value ?: Geo.lastKnownPos() ?: return emptyList()
        return Atlas.data.value.airports(pos.first, pos.second, NEAR_KM)
    }

    private fun rates(): List<Int> {
        val all = if (Radio.kind.value == Radio.Kind.RTLSDR) RTL_AIR_RATES else HACKRF_AIR_RATES
        return all.filter { Radio.canSample(Radio.limits, it) }.ifEmpty { listOf(2_000_000) }
    }
    private val eu: Boolean get() = uses833(runCatching { java.util.TimeZone.getDefault().id }.getOrDefault(""))

    /** The airport id picked by hand: [SCAN], an airport's, or "" (none). */
    fun picked(): String = if (_uhf.value) uhfAirport else airportId
    /** A channel's label: on VHF the receiver's; on UHF GUARD and the fields' own names (also for channels heard in other windows), else the frequency. */
    fun label(hz: Long): String {
        if (!_uhf.value) return engine.label(hz)
        val ap = uhfAp
        val n = if (ap != null) uhfBase.firstOrNull { kotlin.math.abs(it.first - hz) < 1_000 }?.second ?: (if (hz == GUARD_HZ) GUARD_LABEL else null) else uhfLabels[hz]
        return if (n != null) "$n ${airMhz(hz)}" else airMhz(hz)
    }
    /** The name part of a label ("" for a plain frequency). */
    fun nameOf(hz: Long): String { val l = label(hz); return if (' ' in l) l.substring(0, l.lastIndexOf(' ')) else "" }
    /** The fields near that publish UHF channels (OurAirports, through the atlas), nearest first. */
    fun uhfAirports(): List<AtlasAirport> {
        val pos = Geo.fix.value ?: Geo.lastKnownPos() ?: return emptyList()
        return Atlas.data.value.uhfAirports(pos.first, pos.second, NEAR_KM)
    }
    /** How many SCAN BAND windows the band takes on this radio. */
    fun uhfWindowCount(): Int = uhfWins.size
    /** A pick in the AIRPORT list (an id, or [SCAN]): remembered, and it wins until SCAN BAND is picked again. */
    fun pick(id: String) {
        if (_uhf.value) { uhfAirport = if (id == SCAN) "" else id; ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putString(K_UHF, uhfAirport)?.apply(); uhfApply(); return }
        airportId = id; save(); apply()
    }

    /**
     * The airport to open: none for SCAN BAND (picked by hand, or by default on a radio whose span covers most of the
     * band), else the one picked by hand, else the nearest ([kept]: the last one opened, while the atlas loads).
     */
    private fun target(aps: List<AtlasAirport>, kept: AtlasAirport?): AtlasAirport? {
        if (airportId == SCAN || (airportId.isEmpty() && airWide(rates()))) return null
        return aps.firstOrNull { it.icao == airportId } ?: aps.firstOrNull() ?: kept
    }

    /** Tunes and sets up the receiver for the airport picked (or SCAN BAND). */
    private fun apply() {
        if (_uhf.value) { uhfApply(); return }
        val aps = airports()
        // with the atlas not read yet, the airport last opened (when it is still the one wanted) opens at once, so the
        // span is set once: no SCAN BAND first and the airport's span a moment later
        val la = lastAp
        val kept = if (Atlas.data.value.empty && la != null && (airportId.isEmpty() || airportId == la.icao)) la else null
        val rates = rates()
        val a = target(aps, kept)
        if (a != null && a != lastAp) { lastAp = a; save() }
        if (a != null) {
            val chans = a.freqs.distinctBy { it.hz }
            val fit = airFit(chans.map { it.hz }, rates)
            _view.value = View(a, fit, fit.missing.size)
            go(fit.centerHz, fit.rate, chans.map { it.hz to airName(it) }, false)
            return
        }
        val rate = rates.max(); val center = airScanCenter(rate, scanCenter)
        _view.value = View(null, AirFit(rate, center, emptyList(), emptyList()), 0)
        val labels = airScanLabels(aps)
        go(center, rate, airScanList(eu).map { it to (labels[it] ?: "") }, true)
    }
    private fun go(center: Long, rate: Int, chans: List<Pair<Long, String>>, scan: Boolean, uhf: Boolean = false) {
        engine.setChannels(chans, scan, uhf)
        engine.centerHz = center
        if (Apps.playing() == MayhemApp.AIRBAND) {
            if (SdrEngine.rateHz.value != rate) SdrEngine.setRate(rate)
            SdrEngine.tune(center)
        }
    }

    /** A tap on the waterfall or a frequency keyed: the span moves there (and SCAN BAND keeps it for next time). */
    fun retune(hz: Long) {
        if (_uhf.value) { uhfTuned(hz); return }
        engine.centerHz = hz
        SdrEngine.tune(hz)
        if (_view.value.airport == null) { scanCenter = hz; save() }
    }

    /** The app opened: straight to the final span (the airport, the one kept while the atlas loads, or the band). */
    fun open() {
        apply()
        val f = _view.value.fit
        SdrEngine.configure(SdrEngine.Mode.NONE, f?.centerHz ?: engine.centerHz, f?.rate ?: rates().max(), 32, 40, true, engine)
        push()
    }
    /**
     * The atlas arrived (or changed): SCAN BAND staying SCAN BAND only takes the new labels, the same airport with the
     * same channels keeps its span, and anything else opens anew.
     */
    fun atlasReady() {
        if (Apps.playing() != MayhemApp.AIRBAND) return
        if (_uhf.value) { uhfAtlas(); return }
        val aps = airports(); val want = target(aps, null); val cur = _view.value.airport
        if (want == null && cur == null) { engine.setLabels(airScanLabels(aps)); return }
        fun chans(a: AtlasAirport?) = a?.freqs?.map { it.hz }?.distinct()?.joinToString(",") ?: ""
        if (want?.icao != cur?.icao || chans(want) != chans(cur)) apply()
        else if (want != null) { _view.value = _view.value.copy(airport = want); lastAp = want; save() }
    }

    // ---- the military UHF band: 225 to 400 MHz AM, a field's published channels or the band window by window (web milAir*)

    /** CIVIL VHF or MILITARY UHF: remembered on the device; the receiver moves to the band picked. */
    fun setBand(uhf: Boolean) {
        if (uhf == _uhf.value) return
        _uhf.value = uhf
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putString(K_BAND, if (uhf) "uhf" else "vhf")?.apply()
        if (!uhf) _uhfScan.value = null
        apply()
        if (Apps.playing() == MayhemApp.AIRBAND) push()
    }
    /** SCAN BAND on UHF runs at the radio's widest Airband rate. */
    private fun uhfRateNow(): Int = rates().max()
    /** Tunes and sets up the receiver for UHF: the field picked, or SCAN BAND (the window holding GUARD first). */
    private fun uhfApply() {
        val aps = uhfAirports()
        uhfLabels = milLabels(aps.map { milField(it) })
        val ap = if (uhfAirport.isNotEmpty()) aps.firstOrNull { it.icao == uhfAirport } else null
        uhfAp = ap
        if (ap != null) {
            uhfScan = null; _uhfScan.value = null
            val base = milAirportChans(milField(ap))
            val fit = airFit(base.map { it.first }, rates())
            val covered = base.filter { it.first in fit.covered }.toMutableList()
            // GUARD joins the field's channels whenever the span holds it
            val d = kotlin.math.abs(GUARD_HZ - fit.centerHz)
            if (base.none { it.first == GUARD_HZ } && d <= airSpanHalf(fit.rate) - 12_500 && d >= AIR_DC_HZ) covered.add(GUARD_HZ to GUARD_LABEL)
            uhfBase = (base + covered.filter { c -> base.none { it.first == c.first } }).sortedBy { it.first }
            _view.value = View(ap, fit, fit.missing.size)
            go(fit.centerHz, fit.rate, covered.sortedBy { it.first }, false, uhf = true)
            return
        }
        uhfBase = emptyList()
        val rate = uhfRateNow(); val wins = milWindows(rate); val now = System.currentTimeMillis().toDouble()
        val prev = uhfScan
        val idx = if (prev != null && uhfRate == rate) prev.idx else kotlin.math.max(0, milWindowOf(GUARD_HZ, rate))
        uhfRate = rate; uhfWins = wins; val sc = MilScan(wins.size, now, idx); uhfScan = sc
        _view.value = View(null, AirFit(rate, wins[sc.idx], emptyList(), emptyList()), 0)
        uhfWindow(wins[sc.idx])
        publishScan(now)
    }
    /** The receiver on one window of the band: its channels, named where the data names them. */
    private fun uhfWindow(center: Long) {
        go(center, uhfRate, milWindowChans(center, uhfRate).map { it to (uhfLabels[it] ?: "") }, true, uhf = true)
    }
    /** The span moved by hand on UHF (the waterfall, the keypad): SCAN BAND pauses there, on every channel in the span. */
    private fun uhfTuned(hz: Long) {
        engine.centerHz = hz; SdrEngine.tune(hz)
        val sc = uhfScan ?: return
        if (uhfAp != null) return
        sc.paused = true; sc.moved(kotlin.math.max(0, milWindowOf(hz, uhfRate)), System.currentTimeMillis().toDouble())
        val half = airSpanHalf(uhfRate) - 4_000
        engine.setChannels(milScanList().filter { kotlin.math.abs(it - hz) <= half && kotlin.math.abs(it - hz) >= AIR_DC_HZ }.map { it to (uhfLabels[it] ?: "") }, true, true)
        engine.centerHz = hz
        _view.value = _view.value.copy(fit = AirFit(uhfRate, hz, emptyList(), emptyList()))
        publishScan(System.currentTimeMillis().toDouble())
    }
    /** Twice a second while Airband is open: on UHF SCAN BAND the next window once this one has had its time and nothing in it is on the air. */
    fun tick() {
        if (!_uhf.value || uhfAp != null || Apps.playing() != MayhemApp.AIRBAND) return
        val sc = uhfScan ?: return
        val now = System.currentTimeMillis().toDouble()
        val open = (engine.snap.value as? com.rocketgod.mayhem.core.cb.CbSnap)?.chans?.any { it.open } == true
        val to = sc.step(now, open)
        if (to != null) uhfGo(to)
        publishScan(now)
    }
    private fun uhfGo(idx: Int) {
        val c = uhfWins.getOrNull(idx) ?: return
        _view.value = _view.value.copy(fit = AirFit(uhfRate, c, emptyList(), emptyList()))
        uhfWindow(c)
    }
    /** PAUSE HERE / RESUME SCAN ("pause"), and NEXT WINDOW ("next"). */
    fun scanCtl(what: String) {
        val sc = uhfScan ?: return; val now = System.currentTimeMillis().toDouble()
        if (what == "pause") { sc.paused = !sc.paused; if (!sc.paused) { sc.moved(sc.idx, now); uhfGo(sc.idx) } }
        else { val to = (sc.idx + 1) % sc.n; sc.moved(to, now); uhfGo(to) }
        publishScan(now)
    }
    private fun publishScan(now: Double) {
        val sc = uhfScan
        if (sc == null || uhfAp != null) { _uhfScan.value = null; return }
        val half = milWindowStep(uhfRate) / 2; val c = _view.value.fit?.centerHz ?: uhfWins.getOrNull(sc.idx) ?: 0L
        _uhfScan.value = UhfScanView(sc.idx, sc.n, c - half, c + half - 25_000, sc.left(now), sc.paused, sc.hold > now)
    }
    /** The atlas arrived on UHF: the fields list fills and the labels update in place (nothing is retuned on SCAN BAND). */
    private fun uhfAtlas() {
        val aps = uhfAirports(); uhfLabels = milLabels(aps.map { milField(it) })
        if (uhfAirport.isNotEmpty() && uhfAp?.icao != uhfAirport && aps.any { it.icao == uhfAirport }) { uhfApply(); return }
        if (uhfAp == null) engine.setLabels(uhfLabels)
    }

    fun mute(key: String) {
        val p = _prefs.value
        _prefs.value = p.copy(mute = if (key in p.mute) p.mute - key else p.mute + key)
        save(); push()
    }
    /** SOLO on one channel (a long press, or its card), or back to MIX with "" or a second press on it. */
    fun soloOn(key: String) {
        val next = if (key.isEmpty() || key == _prefs.value.hold) "" else key
        _solo.value = next.isNotEmpty()
        _prefs.value = _prefs.value.copy(hold = next)
        save(); push()
    }
    /** MIX or SOLO from the switch; SOLO with nothing picked takes the channel heard last. */
    fun setSolo(on: Boolean) {
        if (!on) { soloOn(""); return }
        val k = _prefs.value.hold.ifEmpty { engine.playing.lastOrNull() ?: engine.snap.value?.tiles?.maxByOrNull { it.lastMs }?.key ?: "" }
        if (k.isEmpty()) { _solo.value = true; save(); return }
        soloOn(k)
    }
    fun setAudio(on: Boolean, gain: Double = _gain.value) { _audioOn.value = on; _gain.value = gain.coerceIn(0.0, 1.5); save(); push() }
    fun clear() { engine.clear() }
}
