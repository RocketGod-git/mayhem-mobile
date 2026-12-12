package com.rocketgod.mayhem.core.hfdl

import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/*
 * The HFDL band's watch panel in Flight Msgs: every frequency being decoded, which stations use it, whether it has been
 * heard (and how well), and what the stations' squitters say is in use. Every watched frequency shows, heard or not.
 * Twin of web/src/hfdl-ui.ts (hfdlWatchRows) and the HFDL bookkeeping of web main.ts (hfdlUi, hfdlActive, hfdlWatched).
 */

/** What a station's squitter said: its frequencies in use, when, and the channel it was heard on. */
data class HfdlSquitterSeen(val khz: List<Int>, val ms: Long, val heardOn: Int)

/** What a squitter said of another station (for the plan only: that station was not heard itself). */
data class HfdlReported(val khz: List<Int>, val ms: Long)

/** The newest position a flight reported (performance and frequency data). */
data class HfdlPosSeen(val lat: Double, val lon: Double, val ms: Long, val icao: String, val khz: Int)

data class HfdlWatchRow(
    val khz: Int, val names: String, val heard: Boolean, val frames: Int, val bad: Int, val squitters: Int, val snr: Int?, val lastMs: Long,
    /** A squitter lists it in use. */
    val listed: Boolean,
)

/** The watched frequencies (the plan's order), each with what is known of it. */
@Suppress("UNUSED_PARAMETER")
fun hfdlWatchRows(watched: List<Int>, stats: List<HfdlChanStat>, sq: Map<Int, HfdlSquitterSeen>, now: Long): List<HfdlWatchRow> {
    val listed = sq.values.flatMap { it.khz }.toSet()
    return watched.map { khz ->
        val s = stats.firstOrNull { it.khz == khz }
        val heardGs = if (s != null && s.gs >= 0) hfdlStationName(s.gs) else ""
        val names = heardGs.ifEmpty { stationsOn(khz).joinToString(", ") { it.short } }
        HfdlWatchRow(khz, names, s != null && s.frames > 0, s?.frames ?: 0, s?.bad ?: 0, s?.squitters ?: 0, s?.snr, s?.lastMs ?: 0L, khz in listed)
    }
}

/** Squitters older than this no longer say what is in use. */
const val HFDL_SQ_FRESH_MS = 20 * 60_000L

/** The frequencies being decoded, best first: the plan's, less any the decoder left out (its budget at the widest rates). */
fun hfdlWatched(fitKhz: List<Int>, stats: List<HfdlChanStat>): List<Int> {
    val on = fitKhz.filter { k -> stats.any { it.khz == k } }
    return on.ifEmpty { fitKhz }
}

/** The longitude the device's time zone stands for (the plan's sense of day and night with no location). */
fun hfdlTzLon(utcMs: Long = System.currentTimeMillis(), tz: TimeZone = TimeZone.getDefault()): Double = tz.getOffset(utcMs) / 60_000.0 / 4

/**
 * What the squitters and position reports said, kept for the screen and the plan. Written on the DSP thread (the
 * decoder notes each squitter and position as it comes), read anywhere through the StateFlows.
 */
class HfdlBook {
    private val _sq = MutableStateFlow<Map<Int, HfdlSquitterSeen>>(emptyMap())
    /** Each station heard by its own squitter: its frequencies in use, when, and the channel it came in on. */
    val sq: StateFlow<Map<Int, HfdlSquitterSeen>> = _sq.asStateFlow()
    private val _reported = MutableStateFlow<Map<Int, HfdlReported>>(emptyMap())
    /** What squitters said of other stations. */
    val reported: StateFlow<Map<Int, HfdlReported>> = _reported.asStateFlow()
    private val _pos = MutableStateFlow<Map<String, HfdlPosSeen>>(emptyMap())
    /** The newest position each flight reported. */
    val pos: StateFlow<Map<String, HfdlPosSeen>> = _pos.asStateFlow()

    fun noteSquitter(m: HfdlSquitterMsg) {
        val own = m.stations.firstOrNull { it.id == m.gs }
        _sq.update { it + (m.gs to HfdlSquitterSeen(own?.khz ?: emptyList(), m.ms, m.khz)) }
        val others = m.stations.filter { it.id != m.gs && it.khz.isNotEmpty() }
        if (others.isNotEmpty()) _reported.update { cur -> cur + others.associate { it.id to HfdlReported(it.khz, m.ms) } }
    }

    fun notePos(m: HfdlPosMsg) {
        val flight = m.flight.trim()
        if (flight.isEmpty() || m.lat == null || m.lon == null) return
        _pos.update { it + (flight to HfdlPosSeen(m.lat, m.lon, m.ms, m.icao, m.khz)) }
    }

    /** What the fresh squitters say is in use (a station's own word wins over what another reported of it). */
    fun active(now: Long = System.currentTimeMillis()): HfdlActive {
        val a: HfdlActive = LinkedHashMap()
        for ((id, s) in _reported.value) if (now - s.ms < HFDL_SQ_FRESH_MS) a[id] = s.khz
        for ((id, s) in _sq.value) if (now - s.ms < HFDL_SQ_FRESH_MS && s.khz.isNotEmpty()) a[id] = s.khz
        return a
    }

    fun clear() { _sq.value = emptyMap(); _reported.value = emptyMap(); _pos.value = emptyMap() }
}
