package com.rocketgod.mayhem.core

import android.content.Context
import com.rocketgod.mayhem.model.Aircraft
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** A notable aircraft heard for the first time this session: the banner event. */
data class NotableSighting(val icao: String, val call: String, val hit: AircraftNotableHit, val lat: Double?, val lon: Double?)

/** One logged flight, kept per ICAO. Its strongest notable category is retained even after it drops off the air. */
data class JournalEntry(
    val icao: String, var call: String, var cat: AircraftNotableCat?, var reason: String,
    var squawk: String, val firstMs: Long, var lastMs: Long, var count: Int,
)

/**
 * The Flights journal: one row per aircraft ever heard on this device, its strongest notable category kept, persisted
 * so it is a real log (the live store shows only what is on the air now). Also carries the per-session first-seen
 * banner event and the per-category alert prefs. Fed from [AdsbStore.merge]; bound to a context by the Flights screen.
 */
object AdsbJournal {
    private const val PREFS = "mayhem"
    private const val KEY_JOURNAL = "adsb_journal"
    private const val KEY_ALERTS = "adsb_alerts"
    private const val CAP = 1000

    private var ctx: Context? = null
    private val byIcao = ConcurrentHashMap<String, JournalEntry>()
    private val _flow = MutableStateFlow<List<JournalEntry>>(emptyList())
    /** Every logged flight, newest activity first. */
    val flow: StateFlow<List<JournalEntry>> = _flow.asStateFlow()

    private val _sightings = MutableSharedFlow<NotableSighting>(extraBufferCapacity = 16)
    /** A notable aircraft heard for the first time this session; the banner collects it. */
    val sightings: SharedFlow<NotableSighting> = _sightings.asSharedFlow()

    private val alerts = AircraftNotableCat.entries.associateWith { true }.toMutableMap()
    // announced once PER SESSION (never persisted, so a relaunch re-arms the banners)
    private val bannerSeen = ConcurrentHashMap.newKeySet<String>()

    @Synchronized
    fun bind(c: Context) {
        if (ctx != null) return
        ctx = c.applicationContext
        loadAlerts(); loadJournal()
    }

    fun isAlerted(cat: AircraftNotableCat): Boolean = alerts[cat] ?: true
    @Synchronized
    fun setAlerted(cat: AircraftNotableCat, on: Boolean) { alerts[cat] = on; saveAlerts() }

    /** Re-arm the first-seen banners after the live list is cleared. */
    fun rearm() = bannerSeen.clear()

    fun clearJournal() {
        byIcao.clear(); _flow.value = emptyList()
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.remove(KEY_JOURNAL)?.apply()
    }

    /**
     * Log every live aircraft, keep each one's strongest category, and queue a first-seen sighting (once per ICAO per
     * session, per enabled category). Pure classification + a persisted log; safe from the decode thread.
     */
    fun record(planes: Collection<Aircraft>, nowMs: Long) {
        var changed = false
        for (a in planes) {
            val info = AircraftInfo.get(a.icao)
            val hit = NotableAircraft.classify(a.icao, a.flight, a.squawk, info?.owner, info?.reg)
            val call = a.flight?.trim().orEmpty()
            val e = byIcao[a.icao]
            if (e == null) {
                byIcao[a.icao] = JournalEntry(a.icao, call, hit?.cat, hit?.reason ?: "", a.squawk ?: "", nowMs, nowMs, 1)
                changed = true
            } else {
                e.lastMs = nowMs; e.count++
                if (call.isNotEmpty() && e.call != call) { e.call = call; changed = true }
                val sq = a.squawk
                if (!sq.isNullOrEmpty() && e.squawk != sq) { e.squawk = sq; changed = true }
                if (hit != null && hit.cat.priority > (e.cat?.priority ?: 0)) { e.cat = hit.cat; e.reason = hit.reason; changed = true }
            }
            if (hit != null && isAlerted(hit.cat) && bannerSeen.add(a.icao)) {
                _sightings.tryEmit(NotableSighting(a.icao, call.ifEmpty { a.icao.uppercase() }, hit, a.lat, a.lon))
            }
        }
        if (byIcao.size > CAP) {
            val keep = byIcao.values.sortedByDescending { it.lastMs }.take(CAP)
            byIcao.clear(); for (j in keep) byIcao[j.icao] = j
            changed = true
        }
        if (changed) { _flow.value = byIcao.values.sortedByDescending { it.lastMs }; saveJournal() }
    }

    private fun loadAlerts() {
        val raw = ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getString(KEY_ALERTS, null) ?: return
        runCatching { val o = JSONObject(raw); for (c in AircraftNotableCat.entries) if (o.has(c.name)) alerts[c] = o.getBoolean(c.name) }
    }
    private fun saveAlerts() {
        val o = JSONObject(); for (c in AircraftNotableCat.entries) o.put(c.name, alerts[c])
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putString(KEY_ALERTS, o.toString())?.apply()
    }

    private var lastSave = 0L
    private fun saveJournal() {
        val c = ctx ?: return
        val now = System.currentTimeMillis(); if (now - lastSave < 1500) return; lastSave = now
        val arr = JSONArray()
        for (j in byIcao.values.sortedByDescending { it.lastMs }.take(CAP)) arr.put(JSONObject().apply {
            put("i", j.icao); put("c", j.call); put("k", j.cat?.name ?: ""); put("r", j.reason)
            put("s", j.squawk); put("f", j.firstMs); put("l", j.lastMs); put("n", j.count)
        })
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_JOURNAL, arr.toString()).apply()
    }
    private fun loadJournal() {
        val raw = ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getString(KEY_JOURNAL, null) ?: return
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i); val icao = o.optString("i"); if (icao.isEmpty() || byIcao.containsKey(icao)) continue
                byIcao[icao] = JournalEntry(
                    icao, o.optString("c"), AircraftNotableCat.entries.firstOrNull { it.name == o.optString("k") },
                    o.optString("r"), o.optString("s"), o.optLong("f"), o.optLong("l"), o.optInt("n", 1),
                )
            }
            _flow.value = byIcao.values.sortedByDescending { it.lastMs }
        }
    }
}
