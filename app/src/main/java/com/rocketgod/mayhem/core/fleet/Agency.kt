package com.rocketgod.mayhem.core.fleet

import com.rocketgod.mayhem.core.atlas.AgencyHit
import com.rocketgod.mayhem.core.atlas.AtlasData
import com.rocketgod.mayhem.core.atlas.agencyKey
import com.rocketgod.mayhem.core.atlas.atlasModeOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * The agency a system is: the name the listener typed (it overrides everything), the atlas candidate the listener
 * pinned, or the atlas's best match on the frequencies the system was heard on. [sure]: good enough to group systems
 * under (typed, pinned, or a match the atlas is sure of, [AtlasData.sure]). [hits] the atlas candidates (up to 3).
 */
data class AgencyLabel(val key: String, val name: String, val kind: String, val how: String, val sure: Boolean, val hits: List<AgencyHit>) {
    companion object { const val NAMED = "named"; const val PINNED = "pinned"; const val MATCH = "match" }
}

/** One agency's systems in the list (two or more), in the list's order. */
data class AgencyGroup(val key: String, val name: String, val systems: List<SystemRow>)

/**
 * Agency names per system key, kept the way talkgroup names are: the candidate pinned from the AGENCY section and the
 * NAME the listener typed. Kept on the device as {"pins": {sys: {key, name, kind}}, "names": {sys: name}}.
 */
object Agencies {
    const val MAX_LEN = 80
    data class Pin(val key: String, val name: String, val kind: String)
    @Volatile private var pins: Map<String, Pin> = emptyMap()
    @Volatile private var names: Map<String, String> = emptyMap()
    private val _version = MutableStateFlow(0)
    /** Bumped on every change, so the screen redraws. */
    val version: StateFlow<Int> = _version.asStateFlow()
    @Volatile var onChange: (() -> Unit)? = null

    fun pin(sys: String): Pin? = pins[sys]
    fun name(sys: String): String = names[sys] ?: ""
    /** Pins a candidate to [sys], or unpins with null (a tap on the pinned one). */
    @Synchronized fun setPin(sys: String, hit: AgencyHit?) {
        pins = LinkedHashMap(pins).apply { if (hit == null) remove(sys) else put(sys, Pin(hit.key, hit.name, hit.kind)) }
        changed()
    }
    /** The listener's own name for [sys] (empty clears it). */
    @Synchronized fun setName(sys: String, name: String) {
        val n = name.replace(Regex("\\s+"), " ").trim().take(MAX_LEN).trim()
        names = LinkedHashMap(names).apply { if (n.isEmpty()) remove(sys) else put(sys, n) }
        changed()
    }
    @Synchronized fun clearAll() { pins = emptyMap(); names = emptyMap(); changed() }
    private fun changed() { _version.value = _version.value + 1; onChange?.invoke() }

    fun toJson(): String {
        val p = JSONObject(); for ((k, v) in pins) p.put(k, JSONObject().put("key", v.key).put("name", v.name).put("kind", v.kind))
        val n = JSONObject(); for ((k, v) in names) n.put(k, v)
        return JSONObject().put("pins", p).put("names", n).toString()
    }
    @Synchronized fun load(text: String) {
        runCatching {
            val o = JSONObject(text)
            val p = LinkedHashMap<String, Pin>(); val n = LinkedHashMap<String, String>()
            o.optJSONObject("pins")?.let { j -> for (k in j.keys()) { val v = j.optJSONObject(k) ?: continue; if (v.optString("key").isNotEmpty()) p[k] = Pin(v.optString("key"), v.optString("name"), v.optString("kind")) } }
            o.optJSONObject("names")?.let { j -> for (k in j.keys()) { val v = j.optString(k).trim(); if (v.isNotEmpty()) n[k] = v } }
            pins = p; names = n; _version.value = _version.value + 1
        }
    }

    /** Every frequency a system was heard on: its channels, control channels, logical channels and site channels. */
    fun freqsOf(x: SystemRow): List<Long> {
        val out = ArrayList<Long>(x.heardHz)
        for (st in x.sites) { out.addAll(st.ccHz); for (l in st.lcns) out.add(l.hz) }
        for (l in x.lpcns) out.add(l.hz)
        return out.filter { it > 0 }
    }

    /**
     * [sys]'s agency from the [hits] the atlas found for it (empty with no atlas or no position): the typed name, the
     * pin, else the best hit. Null when none of them is there.
     */
    fun label(sys: String, hits: List<AgencyHit>): AgencyLabel? {
        val n = name(sys)
        if (n.isNotEmpty()) return AgencyLabel(agencyKey(n), n, pins[sys]?.kind ?: "", AgencyLabel.NAMED, true, hits)
        val p = pins[sys]
        if (p != null) return AgencyLabel(p.key, p.name, p.kind, AgencyLabel.PINNED, true, hits)
        val b = hits.firstOrNull() ?: return null
        return AgencyLabel(b.key, b.name, b.kind, AgencyLabel.MATCH, AtlasData.sure(hits), hits)
    }

    /** Every system's agency (no entry when it has none): its frequencies matched in the atlas near [pos]. */
    fun labels(systems: List<SystemRow>, data: AtlasData, pos: Pair<Double, Double>?): Map<String, AgencyLabel> {
        val out = HashMap<String, AgencyLabel>()
        for (x in systems) {
            val hits = if (pos == null || data.empty) emptyList() else data.forSystem(freqsOf(x), atlasModeOf(x.proto), pos.first, pos.second)
            label(x.key, hits)?.let { out[x.key] = it }
        }
        return out
    }

    /**
     * The systems list with agencies: systems that share a sure agency (two or more) sit under it, at the place of the
     * first of them; a single system and one with no agency stay as they are. Each item is a [SystemRow] or an [AgencyGroup].
     */
    fun grouped(systems: List<SystemRow>, labels: Map<String, AgencyLabel>): List<Any> {
        val by = LinkedHashMap<String, MutableList<SystemRow>>()
        for (x in systems) { val l = labels[x.key]; if (l != null && l.sure && l.key.isNotEmpty()) by.getOrPut(l.key) { ArrayList() }.add(x) }
        val groups = by.filterValues { it.size >= 2 }
        val done = HashSet<String>(); val out = ArrayList<Any>()
        for (x in systems) {
            val l = labels[x.key]; val g = if (l != null && l.sure) groups[l.key] else null
            if (g == null) { out.add(x); continue }
            if (done.add(l!!.key)) {
                // the name the group shows: one the listener typed among them, else the first system's
                val name = labels[(g.firstOrNull { name(it.key).isNotEmpty() } ?: g[0]).key]?.name ?: l.name
                out.add(AgencyGroup(l.key, name, g))
            }
        }
        return out
    }
}
