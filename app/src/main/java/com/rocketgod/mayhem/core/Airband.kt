package com.rocketgod.mayhem.core

import android.content.Context
import com.rocketgod.mayhem.core.airband.AirFit
import com.rocketgod.mayhem.core.airband.AirbandEngine
import com.rocketgod.mayhem.core.airband.HACKRF_AIR_RATES
import com.rocketgod.mayhem.core.airband.RTL_AIR_RATES
import com.rocketgod.mayhem.core.airband.airFit
import com.rocketgod.mayhem.core.airband.airName
import com.rocketgod.mayhem.core.airband.airScanCenter
import com.rocketgod.mayhem.core.airband.airScanList
import com.rocketgod.mayhem.core.airband.uses833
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
    /** The airport picked (its id), [SCAN], or "" for the nearest. */
    @Volatile private var airportId = ""
    /** Where SCAN BAND was left on a radio whose span does not hold the band (0: not moved). */
    @Volatile private var scanCenter = 0L

    fun init(c: Context) {
        ctx = c.applicationContext
        runCatching {
            val v = JSONObject(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_STATE, null) ?: "")
            airportId = v.optString("airport"); scanCenter = v.optLong("scanCenter")
            _solo.value = v.optString("mode") == "solo"
            _audioOn.value = v.optBoolean("on", true)
            _gain.value = v.optDouble("gain", 1.0).takeIf { it.isFinite() && it > 0 } ?: 1.0
            val m = v.optJSONArray("mute") ?: JSONArray()
            _prefs.value = HpPrefs(mute = (0 until m.length()).map { m.optString(it) }, hold = if (_solo.value) v.optString("solo") else "")
        }
    }
    private fun save() {
        val p = _prefs.value
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putString(K_STATE, JSONObject().put("airport", airportId).put("scanCenter", scanCenter)
            .put("mode", if (_solo.value) "solo" else "mix").put("solo", p.hold).put("on", _audioOn.value).put("gain", _gain.value).put("mute", JSONArray(p.mute)).toString())?.apply()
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

    /** The airport id kept: [SCAN], an airport's, or "" (the nearest, when there is one). */
    fun picked(): String = airportId
    /** Tunes to an airport (its id, [SCAN] for the band, "" for the nearest) and watches its channels. */
    fun pick(id: String) {
        val list = airports()
        val a = when (id) { SCAN -> null; "" -> list.firstOrNull(); else -> list.firstOrNull { it.icao == id } ?: list.firstOrNull() }
        airportId = if (id == SCAN) SCAN else a?.icao ?: ""
        save()
        apply(a)
    }

    private fun apply(a: AtlasAirport?) {
        val rates = rates()
        if (a != null) {
            val fit = airFit(a.freqs.map { it.hz }, rates)
            if (fit.covered.isNotEmpty()) {
                val byHz = a.freqs.distinctBy { it.hz }.associateBy { it.hz }
                _view.value = View(a, fit, fit.missing.size)
                go(fit.centerHz, fit.rate, fit.covered.map { it to airName(byHz[it]) }, false)
                return
            }
        }
        val rate = rates.max(); val center = airScanCenter(rate, scanCenter)
        _view.value = View(null, AirFit(rate, center, emptyList(), emptyList()), 0)
        go(center, rate, airScanList(uses833(runCatching { java.util.TimeZone.getDefault().id }.getOrDefault(""))).map { it to "" }, true)
    }
    private fun go(center: Long, rate: Int, chans: List<Pair<Long, String>>, scan: Boolean) {
        engine.setChannels(chans, scan)
        engine.centerHz = center
        if (Apps.playing() == MayhemApp.AIRBAND) {
            if (SdrEngine.rateHz.value != rate) SdrEngine.setRate(rate)
            SdrEngine.tune(center)
        }
    }

    /** A tap on the waterfall or a frequency keyed: the span moves there (and SCAN BAND keeps it for next time). */
    fun retune(hz: Long) {
        engine.centerHz = hz
        SdrEngine.tune(hz)
        if (_view.value.airport == null) { scanCenter = hz; save() }
    }

    /** The app opened: the radio on the airport (or the band), the prefs, the audio. */
    fun open() {
        pick(if (airportId == SCAN) SCAN else airportId)
        val f = _view.value.fit
        SdrEngine.configure(SdrEngine.Mode.NONE, f?.centerHz ?: engine.centerHz, f?.rate ?: rates().max(), 32, 40, true, engine)
        push()
    }
    /** Every half second while the screen is up: the nearest airport is taken once the atlas has come in. */
    fun tick() {
        if (_view.value.airport == null && airportId != SCAN && airports().isNotEmpty()) pick(airportId)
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
