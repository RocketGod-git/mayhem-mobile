package com.rocketgod.mayhem.core

import android.content.Context
import com.rocketgod.mayhem.core.atlas.Atlas
import com.rocketgod.mayhem.core.fleet.AUTO_HANG_MS
import com.rocketgod.mayhem.core.fleet.Agencies
import com.rocketgod.mayhem.core.fleet.DispatchWho
import com.rocketgod.mayhem.core.atlas.atlasModeOf
import com.rocketgod.mayhem.core.fleet.AutoCall
import com.rocketgod.mayhem.core.fleet.FollowChan
import com.rocketgod.mayhem.core.fleet.followStays
import com.rocketgod.mayhem.core.fleet.AutoSaved
import com.rocketgod.mayhem.core.fleet.AutoView
import com.rocketgod.mayhem.core.fleet.FleetAuto
import com.rocketgod.mayhem.core.fleet.FleetProcessor
import com.rocketgod.mayhem.core.fleet.TEA1_NO_KEY
import com.rocketgod.mayhem.core.fleet.tea1Sieve
import com.rocketgod.mayhem.core.fleet.FleetSnap
import com.rocketgod.mayhem.core.fleet.KnownState
import com.rocketgod.mayhem.core.fleet.SmartNet
import com.rocketgod.mayhem.core.fleet.Lock
import com.rocketgod.mayhem.core.fleet.SystemRow
import com.rocketgod.mayhem.core.fleet.TgPrefs
import com.rocketgod.mayhem.core.fleet.hx
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Dispatch on the phone: what the screen and the scan share around the [FleetProcessor]. The talkgroup preferences
 * (mute, hold, priority) and the system lock, the live audio switch and level, AUTO's band choice (scored by the clear
 * voice heard on each window, [FleetAuto]), the short looks at bands where units report positions, following a call
 * outside the span on a one-channel receiver, and what is kept on the phone between sessions (systems, unit
 * positions, band scores). The storage keys keep the app's internal id, "fleet".
 */
object Dispatch {
    private const val PREFS = "mayhem"
    private const val K_PREFS = "fleet.tgprefs"
    private const val K_LOCK = "fleet.lock"
    /** A fresh key: audio is on by default, and a switch saved off under the old key does not carry over. */
    private const val K_AUDIO = "fleet.audio.v2"
    private const val K_AUTO = "fleet.auto"
    private const val K_KEYS = "fleet.keys"
    private const val K_COLLAPSED = "fleet.agency.collapsed"
    private var ctx: Context? = null
    private var knownFile: File? = null
    private var agenciesFile: File? = null
    private val _collapsed = MutableStateFlow<Set<String>>(emptySet())
    /** The agency headers folded shut in the systems list (by agency key), remembered. */
    val collapsed: StateFlow<Set<String>> = _collapsed.asStateFlow()

    private val _prefs = MutableStateFlow(TgPrefs())
    /** Mute, hold and priority by talkgroup key ("sys/tg", "sys/uN" for a unit). */
    val prefs: StateFlow<TgPrefs> = _prefs.asStateFlow()
    private val _lock = MutableStateFlow<Lock?>(null)
    /** The system (or site) locked on; null is ALL. */
    val lock: StateFlow<Lock?> = _lock.asStateFlow()
    private val _audioOn = MutableStateFlow(true)
    val audioOn: StateFlow<Boolean> = _audioOn.asStateFlow()
    private val _gain = MutableStateFlow(0.8)
    val gain: StateFlow<Double> = _gain.asStateFlow()

    /**
     * A call followed outside the span (its key, and its voice channel [hz]), the center to come back to, and the last
     * resort to come back by. [chan] keeps when the channel went quiet ([followStays]).
     */
    data class Following(val key: String, val hz: Long, val home: Long, val until: Long) { val chan = FollowChan(hz) }
    private val _following = MutableStateFlow<Following?>(null)
    val following: StateFlow<Following?> = _following.asStateFlow()
    /** A frequency put in by hand (0: none): the radio sits [DialShift.fleetShift] above it, off its spike, and the card shows it. */
    private val _dial = MutableStateFlow(0L)
    val dial: StateFlow<Long> = _dial.asStateFlow()
    /** A short look at a band where a position-reporting system lives. */
    data class Visit(val home: Long, val until: Long, val sys: String) {
        /** The last check the call heard was on the air here: the visit goes home [AUTO_HANG_MS] after it, not under it. */
        var heardAt = 0L
    }
    private val _visit = MutableStateFlow<Visit?>(null)
    val visit: StateFlow<Visit?> = _visit.asStateFlow()
    private var lastVisit = 0L
    private var knownAt = 0L

    /** AUTO's choice of window, and the windows it was made for. */
    @Volatile var auto: FleetAuto? = null; private set
    private var autoSig = ""; private var autoSaved = 0L

    fun init(c: Context) {
        ctx = c.applicationContext
        knownFile = File(c.filesDir, "fleet_known.json")
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        runCatching {
            val v = JSONObject(p.getString(K_PREFS, null) ?: "")
            _prefs.value = TgPrefs(strs(v.optJSONArray("mute")), v.optString("hold"), strs(v.optJSONArray("prio")))
        }
        runCatching {
            val v = JSONObject(p.getString(K_KEYS, null) ?: "")
            val adpHex = v.optString("adp")
            val adp = if (adpHex.length == 10) IntArray(5) { adpHex.substring(it * 2, it * 2 + 2).toInt(16) } else null
            val desHex = v.optString("des")
            val des = if (desHex.length == 16) java.lang.Long.parseUnsignedLong(desHex, 16) else null
            _prefs.value = _prefs.value.copy(tea1Key = v.optLong("tea1", -1), nxdnKey = v.optInt("nxdn", -1), adp = adp, des = des, desKid = v.optInt("deskid", -1))
        }
        runCatching {
            val v = JSONObject(p.getString(K_LOCK, null) ?: "")
            val sys = v.optString("sys")
            if (sys.isNotEmpty()) _lock.value = Lock(sys, v.optString("site"), v.optString("label", sys), v.optLong("hz"))
        }
        runCatching {
            val v = JSONObject(p.getString(K_AUDIO, null) ?: "")
            _audioOn.value = v.optBoolean("on", true); _gain.value = v.optDouble("gain", 0.8).takeIf { it.isFinite() && it > 0 } ?: 0.8
        }
        _collapsed.value = p.getStringSet(K_COLLAPSED, null)?.toSet() ?: emptySet()
        agenciesFile = File(c.filesDir, "fleet_agencies.json")
        runCatching { agenciesFile?.takeIf { it.exists() }?.readText() }.getOrNull()?.let { Agencies.load(it) }
        Agencies.onChange = { val f = agenciesFile; val t = Agencies.toJson(); if (f != null) Thread { runCatching { val tmp = File(f.path + ".tmp"); tmp.writeText(t); tmp.renameTo(f) } }.start() }
        DispatchRec.init(c)
    }
    /** Folds an agency header shut, or open again. */
    fun toggleCollapsed(key: String) {
        val v = _collapsed.value.let { if (key in it) it - key else it + key }
        _collapsed.value = v
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putStringSet(K_COLLAPSED, v)?.apply()
    }
    /** The listener's position for the agency lookups: the GPS fix, else the last one this device had (never a guess). */
    fun agencyPos(): Pair<Double, Double>? = Geo.fix.value ?: Geo.lastKnownPos()
    /**
     * The agency name of a call's system now (its single frequency when it has no system), or "" (for RECORDED): the
     * atlas as true data, the listener's own name for it only when the atlas has none.
     */
    fun agencyName(sys: String, hz: Long): String {
        val pos = agencyPos(); val data = Atlas.data.value
        val s = Apps.fleet.snap.value
        val x = if (sys.isNotEmpty()) s?.systems?.firstOrNull { it.key == sys } else null
        val who = DispatchWho(s, { k -> if (x == null || k != x.key || pos == null || data.empty) emptyList() else data.forSystem(Agencies.freqsOf(x), atlasModeOf(x.proto), pos.first, pos.second) },
            { f -> if (pos == null || data.empty) emptyList() else data.at(f, pos.first, pos.second) }, { Agencies.pin(it) }, { Agencies.name(it) })
        val a = who.agency(sys, hz) ?: return ""
        return a.name.ifEmpty { a.own }
    }
    private fun strs(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).map { a.optString(it) }
    private fun put(k: String, v: String?) { ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.apply { if (v == null) remove(k) else putString(k, v) }?.apply() }

    /** What the processor is told: the talkgroup preferences and the lock. */
    private fun prefsMsg() = _prefs.value.copy(lock = _lock.value, force = Apps.fleetForce.value)
    /** ONE FREQ set or cleared: the processor is told. */
    fun forceChanged() = pushPrefs(Apps.fleet)
    private fun pushPrefs(f: FleetProcessor) = f.setPrefs(prefsMsg())

    /** Toggles mute or priority on a talkgroup, or holds it (one at a time). */
    fun pref(kind: String, key: String) {
        val p = _prefs.value
        val next = when (kind) {
            "hold" -> p.copy(hold = if (p.hold == key) "" else key)
            "mute" -> p.copy(mute = if (key in p.mute) p.mute - key else p.mute + key)
            else -> p.copy(prio = if (key in p.prio) p.prio - key else p.prio + key)
        }
        _prefs.value = next
        put(K_PREFS, JSONObject().put("mute", JSONArray(next.mute)).put("hold", next.hold).put("prio", JSONArray(next.prio)).toString())
        pushPrefs(Apps.fleet)
    }
    /** Running fraction of the TEA1 sieve (0..1), or -1 when idle. */
    private val _tea1Progress = MutableStateFlow(-1.0)
    val tea1Progress: StateFlow<Double> = _tea1Progress.asStateFlow()

    /** Set the decrypt keys (manual entry or a recovered one): effective at once and persisted. */
    fun setKeys(tea1: Long = _prefs.value.tea1Key, nxdn: Int = _prefs.value.nxdnKey, adp: IntArray? = _prefs.value.adp,
                des: Long? = _prefs.value.des, desKid: Int = _prefs.value.desKid) {
        _prefs.value = _prefs.value.copy(tea1Key = tea1, nxdnKey = nxdn, adp = adp, des = des, desKid = desKid)
        put(K_KEYS, JSONObject().put("tea1", tea1).put("nxdn", nxdn).put("adp", adp?.joinToString("") { "%02x".format(it) } ?: "")
            .put("des", des?.let { java.lang.Long.toHexString(it).padStart(16, '0') } ?: "").put("deskid", desKid).toString())
        pushPrefs(Apps.fleet)
    }

    /** A key an auto-crack recovered: persist and reflect it in the UI. */
    fun onRecovered(proto: String, value: Long) {
        when (proto) {
            "NXDN" -> if (_prefs.value.nxdnKey != value.toInt()) setKeys(nxdn = value.toInt())
            "TETRA" -> if (_prefs.value.tea1Key != value) setKeys(tea1 = value)
        }
    }

    /** Run the TEA1 sieve over the captured encrypted slots on a background thread; applies the key if found. */
    fun tea1Crack() {
        if (_tea1Progress.value >= 0) return
        val slots = Apps.fleet.tea1SlotsSnapshot()
        if (slots.size < 4) return
        _tea1Progress.value = 0.0
        Thread {
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 32)
            val missBudget = maxOf(2, slots.size / 5)
            val key = tea1Sieve(slots, missBudget, threads) { f -> _tea1Progress.value = f }
            if (key != TEA1_NO_KEY) setKeys(tea1 = key)
            _tea1Progress.value = -1.0
        }.start()
    }

    /** A tap on the talkgroup grid: follow that talkgroup (only it is heard), or back to ALL with "". The follow is the hold. */
    fun followTalkgroup(key: String) {
        val next = com.rocketgod.mayhem.core.fleet.DispatchView.followTap(_prefs.value.hold, key)
        if (next != _prefs.value.hold) pref("hold", if (next.isEmpty()) _prefs.value.hold else next)
    }
    fun setAudio(on: Boolean, gain: Double = _gain.value) {
        _audioOn.value = on; _gain.value = gain.coerceIn(0.0, 1.5)
        put(K_AUDIO, JSONObject().put("on", on).put("gain", _gain.value).toString())
        Apps.fleet.setAudio(on, _gain.value)
    }
    /** Plays a call's kept audio again. */
    fun replay(key: String) { Thread { Apps.fleet.callAudio(key)?.let { playPcm(it) } }.start() }
    @Volatile private var playGen = 0
    /**
     * Plays 8 kHz audio (a kept call, a recorded one) on the speaker, paced to the speaker so a long call is heard whole
     * rather than overrun the buffer; a newer replay stops this one, and so does a speaker that stopped taking audio.
     * Runs on the caller's thread.
     */
    fun playPcm(pcm: FloatArray) = playBlocks(sequenceOf(pcm))
    /** The same, for audio read a block at a time (a recording played from its file). */
    fun playBlocks(blocks: Sequence<FloatArray>) {
        val gen = ++playGen
        Apps.fleet.replayBlocks(blocks) { b ->
            var waited = 0
            while (out.size() > 24_000 && gen == playGen && waited < 1_500) { Thread.sleep(20); waited += 20 }
            if (gen != playGen || waited >= 1_500) false else { out.push(b); true }
        }
    }

    /** The short system title, the way its card names it. */
    fun sysTitle(x: SystemRow): String = when {
        x.proto == "MPT1327" -> "MPT SYS ${x.sysId}"
        x.proto == "EDACS" -> if (x.trunk.startsWith("EDACS EA")) "EDACS SYS ${hx(x.sysId, 4)}" else "EDACS SITE ${x.sysId}"
        x.proto == "LTR" -> if (x.trunk == "LTR") "LTR AREA ${x.sysId}" else "PASSPORT SITE ${x.sysId}"
        x.proto == "DMR" && x.trunk == "CONNECT PLUS" -> "CON+ ${if (x.net >= 0) "NET ${x.net}" else "CC ${x.cc}"}"
        x.proto == "DMR" && x.trunk == "CAPACITY MAX" -> "CAP MAX ${if (x.net >= 0) "NET ${x.net}" else "CC ${x.cc}"}"
        x.proto == "DMR" && x.trunk == "XPT" -> "XPT CC ${x.cc}"
        x.proto == "DMR" && x.trunk == "LINKED CAPACITY PLUS" -> "LCP CC ${x.cc}"
        x.proto == "DPMR" -> "dPMR CC ${x.cc}"
        x.proto == "SMARTNET" -> "TYPE II SYS ${hx(x.sysId, 4)}"
        x.proto == "NXDN" && x.trunk == "CONVENTIONAL" -> "NXDN RAN ${x.sysId}"
        x.proto == "NXDN" && x.trunk == "TYPE-D" -> "TYPE-D SITE ${x.sysId}"
        x.proto == "NXDN" -> "${x.model} SYS ${x.sysId}"
        x.proto == "TETRA" -> "MCC ${x.wacn} · MNC ${x.sysId}"
        x.proto == "P25" -> "WACN ${hx(x.wacn, 5)} · SYS ${hx(x.sysId, 3)}"
        x.net >= 0 -> "${x.model} NET ${x.net}"
        x.trunk == "CAPACITY PLUS" -> "CAP+ CC ${x.cc}"
        else -> "CC ${x.cc}${if (x.fid > 0) " · FID ${hx(x.fid, 2)}" else ""}"
    }
    /** A lock for a system (and a site), named the way its card names it, with its control channel to come back to. */
    fun lockFor(sysKey: String, siteLabel: String = ""): Lock? {
        val x = Apps.fleet.snap.value?.systems?.firstOrNull { it.key == sysKey } ?: return null
        val site = if (siteLabel.isNotEmpty()) x.sites.firstOrNull { it.label == siteLabel } else x.sites.firstOrNull()
        val hz = site?.ccHz?.firstOrNull() ?: x.sites.firstOrNull { it.ccHz.isNotEmpty() }?.ccHz?.firstOrNull() ?: 0L
        return Lock(x.key, siteLabel, "${sysTitle(x)}${if (siteLabel.isNotEmpty()) " · SITE $siteLabel" else ""}", hz)
    }
    /** Lock on one system (or one of its sites), or back to ALL with null. Tunes to the locked system when it is out of the span. */
    fun setLock(l: Lock?) {
        _lock.value = l
        put(K_LOCK, l?.let { JSONObject().put("sys", it.sys).put("site", it.site).put("label", it.label).put("hz", it.hz).toString() })
        pushPrefs(Apps.fleet)
        if (l != null) tuneLock()
        dwell()
    }
    /** LOCK from the mode switch: the system picked, else the one being heard, else one on the air, else the busiest. */
    fun lockSomething(selectedSys: String?): Boolean {
        if (_lock.value != null) return true
        val s = Apps.fleet.snap.value; val now = System.currentTimeMillis()
        val playing = s?.calls?.firstOrNull { it.key == s.playing }
        val sys = selectedSys?.takeIf { it.isNotEmpty() } ?: playing?.sys?.takeIf { it.isNotEmpty() } ?: s?.calls?.firstOrNull { it.onAir && it.sys.isNotEmpty() }?.sys
            ?: s?.systems?.filter { now - it.lastMs < 15_000 }?.maxByOrNull { it.grants }?.key ?: ""
        val l = if (sys.isNotEmpty()) lockFor(sys) else null
        if (l != null) setLock(l)
        return l != null
    }

    // ------------------------------------------------------------------------------------------------ the scan
    /** [paused]: the scan is paused by hand (the ‹ ❚❚ › buttons), so the receiver stays on the window you put it on. */
    data class Scan(val windows: List<FleetProcessor.Window> = emptyList(), val idx: Int = 0, val dwellEnd: Long = 0L, val found: Boolean = false, val paused: Boolean = false)
    private val _scan = MutableStateFlow(Scan())
    val scan: StateFlow<Scan> = _scan.asStateFlow()

    /** The Dispatch app opened (or its band or span changed): the windows, the prefs, the kept state, the lock, the audio. */
    fun open(windows: List<FleetProcessor.Window>, rate: Int, restore: Boolean) {
        val f = Apps.fleet
        _scan.value = Scan(windows, 0, System.currentTimeMillis() + 6_000, false)
        _following.value = null; _dial.value = 0L
        pushPrefs(f)
        if (restore) loadKnown()?.let { f.restore(it) }
        _visit.value = null; lastVisit = System.currentTimeMillis() - 60_000
        // a saved lock starts on the window holding the locked system's control channel
        val lk = _lock.value
        if (lk != null && lk.hz != 0L) { val half = rate * 0.4; val i = windows.indexOfFirst { abs(it.hz - lk.hz) < half }; if (i > 0) { _scan.value = _scan.value.copy(idx = i); tune(windows[i].hz) } }
        f.audioOut = { out.push(it) }
        f.setAudio(_audioOn.value, _gain.value)
        dwell()
    }
    /** The ranges changed: the new windows, staying on the same window number where there still is one. */
    fun rewindow(windows: List<FleetProcessor.Window>) {
        val sc = _scan.value; val i = if (sc.idx < windows.size) sc.idx else 0
        _scan.value = sc.copy(windows = windows, idx = i)
        if (windows.isNotEmpty()) SdrEngine.tune(windows[i].hz)
        dwell()
    }
    /** Steps to window [idx] (a band picked anew starts at 0). */
    fun restart(windows: List<FleetProcessor.Window>) {
        _scan.value = Scan(windows, 0, System.currentTimeMillis() + 6_000, false)
        if (windows.isNotEmpty()) tune(windows[0].hz)
        dwell()
    }
    private fun sig(windows: List<FleetProcessor.Window>) = "${Apps.fleetBand.value}|${windows.joinToString(",") { "${it.hz}" }}"
    /** AUTO for these windows: kept when they are the same, else made anew from the saved scores. */
    private fun dwell() {
        val sc = _scan.value; val now = System.currentTimeMillis()
        _scan.value = sc.copy(found = false, dwellEnd = now + 6_000)
        val sig = sig(sc.windows)
        val a = auto
        if (a == null || autoSig != sig) {
            autoSig = sig
            val na = FleetAuto(sc.windows.size, now, sc.idx, loadAuto(sig)); auto = na
            // a reload with a known best band starts on it
            if (_lock.value == null && na.idx != sc.idx && na.idx in sc.windows.indices) { _scan.value = _scan.value.copy(idx = na.idx); tune(sc.windows[na.idx].hz) }
        } else a.moved(sc.idx, now)
    }
    /** The scan, a look, a follow: the radio moves for the app, and a frequency put in by hand is no longer what it shows. */
    private fun tune(hz: Long) { _dial.value = 0L; SdrEngine.tune(hz) }
    /**
     * One frequency put in by hand (a digit, the keypad, a tap on the waterfall, a favorite, the lock's control channel):
     * the radio goes [DialShift.fleetShift] above it, clear of its spike, and the card shows the frequency itself. [hold]
     * pauses the scan so the receiver stays where it was put (the ‹ ❚❚ › control resumes it).
     */
    fun dialTo(hz: Long, hold: Boolean = true) {
        val lo = DialShift.loFor(hz, DialShift.fleetShift(SdrEngine.rateHz.value), SdrEngine.FREQ_MIN_HZ, minOf(SdrEngine.FREQ_MAX_HZ, Radio.limits.maxHz))
        if (hold && !_scan.value.paused) _scan.value = _scan.value.copy(paused = true)
        SdrEngine.tune(lo)
        _dial.value = hz
    }
    /** Brings the locked system's control channel into the span, if it is not there. */
    private fun tuneLock() {
        val l = _lock.value ?: return; if (l.hz == 0L) return
        val s = Apps.fleet.snap.value
        if (s != null && l.hz > s.spanLo + 20_000 && l.hz < s.spanHi - 20_000) return
        val half = Apps.fleetRate() * 0.4; val sc = _scan.value
        val w = sc.windows.withIndex().map { it.index to abs(it.value.hz - l.hz) }.filter { it.second < half }.minByOrNull { it.second }
        _following.value = null
        // the window only when it holds the control channel clear of the spike; else the control channel itself, dialed
        val win = w?.let { DialShift.lockWindow(l.hz, sc.windows[it.first].hz) }
        if (w != null && win != null) { _scan.value = sc.copy(idx = w.first); tune(win) } else dialTo(l.hz, hold = false)
    }
    /**
     * Every two minutes in AUTO, a look of 18 s at a band where a system with unit positions was heard and the span does
     * not reach, so its positions stay fresh; never on a band the listener picked, never while locked, and never while the
     * call being heard is on the air.
     */
    private fun visitDue(s: FleetSnap, now: Long): Boolean {
        // only AUTO leaves its band to check positions: a band the listener tapped holds, LOCK never leaves its system, and
        // a hand pause (manual control) never leaves at all
        if (_lock.value != null || Apps.fleetForce.value != null || _scan.value.paused || Apps.fleetBand.value != "AUTO" || now - lastVisit < 120_000) return false
        if (_audioOn.value && s.calls.any { it.key == s.playing && it.onAir }) return false
        // a look away only when nothing clear has played for a while
        val a = auto; if (a != null && now - a.lastClear < 15_000) return false
        fun out(hz: Long) = hz < s.spanLo + 20_000 || hz > s.spanHi - 20_000
        val target = s.systems.filter { it.positions && it.heardHz.isNotEmpty() && it.heardHz.all { h -> out(h) } }.minByOrNull { it.lastMs }
        if (target == null) { lastVisit = now; return false }
        val span = s.spanHi - s.spanLo
        _visit.value = Visit(s.centerHz, now + 18_000, target.key)
        tune((target.heardHz[0] + span * 0.2).roundToLong())
        return true
    }
    /** One receiver, one channel: a call outside the span is followed there, and the radio comes back when it ends. */
    private fun follow(s: FleetSnap, now: Long) {
        val f = _following.value
        if (f != null) {
            // the voice channel is followed, not the call row: a fade that ends the row, or the gap before a reply, keeps the
            // radio there; 3 s with nothing on the air on it (FOLLOW_QUIET_MS) brings it home
            if (!followStays(f.chan, s.calls, now) || now > f.until) { _following.value = null; tune(f.home) }
            return
        }
        val t = s.follow ?: return
        if (!_audioOn.value) return
        val span = s.spanHi - s.spanLo; val home = s.centerHz; val lk = _lock.value
        val cc = s.carriers.firstOrNull { it.role == "control" && it.hz > s.spanLo && it.hz < s.spanHi && (lk == null || it.sys == lk.sys) }
        val center = DialShift.followCenter(t.hz, cc?.hz, span, DialShift.fleetShift(SdrEngine.rateHz.value))
        // the radio stays with the call's channel while anything is on the air there and through its quiet hang, with ten
        // minutes as a last resort
        _following.value = Following(t.key, t.hz, home, now + 600_000)
        tune(center)
    }

    /** Every half second while Dispatch is open: following, visits, the lock, AUTO, and keeping what was heard. */
    fun tick(now: Long) {
        val f = Apps.fleet; val s = f.snap.value
        if (now - knownAt > 15_000) { knownAt = now; saveKnown() }
        if (s != null) follow(s, now)
        val sc = _scan.value
        if (_following.value != null) { _scan.value = sc.copy(dwellEnd = max(sc.dwellEnd, now + 6_000)); return }
        // paused by hand (the ‹ ❚❚ › control): stay on this window until the scan is resumed, never leaving for a position
        // look or the band scan
        // a pinned frequency (ONE FREQ) holds the same way
        if (sc.paused || Apps.fleetForce.value != null) { if (_visit.value != null) { _visit.value = null; lastVisit = now }; _scan.value = sc.copy(found = true, dwellEnd = now + 6_000); return }
        // a look at a band where units report positions: back home when it is over
        val v = _visit.value
        if (v != null) { if (s != null && _audioOn.value && s.calls.any { it.key == s.playing && it.onAir }) v.heardAt = now; if (now >= v.until && now - v.heardAt >= AUTO_HANG_MS) { tune(v.home); _visit.value = null; lastVisit = now; _scan.value = sc.copy(dwellEnd = max(sc.dwellEnd, now + 6_000)) }; return }
        if (s != null && visitDue(s, now)) return
        // locked: the receiver stays with the locked system (and goes back to it if something moved it)
        val lk = _lock.value
        if (lk != null) {
            _scan.value = sc.copy(found = true, dwellEnd = now + 6_000)
            if (s != null && lk.hz != 0L && (lk.hz < s.spanLo || lk.hz > s.spanHi)) tuneLock()
            return
        }
        val live = s != null && s.carriers.any { (it.role == "control" || it.role == "rest") && it.hz > s.spanLo && it.hz < s.spanHi && now - it.lastDecodeMs < 5_000 }
        // AUTO holds the window where clear voice is heard, looks elsewhere now and then, and scans while nothing has earned it
        val a = auto
        if (a != null && s != null) {
            val to = a.step(AutoView(now, s.calls.map { AutoCall(it.key, it.onAir, it.encrypted, it.tg, it.audioMs) }, if (_audioOn.value) s.playing else "", live, s.systems.size))
            var next = sc.copy(found = a.mode != "scan" || a.found, dwellEnd = if (a.mode == "hold") now + 6_000 else a.until)
            if (to != null && to != next.idx && to in next.windows.indices) { next = next.copy(idx = to); tune(next.windows[to].hz) }
            _scan.value = next
            saveAuto(now)
        }
    }
    /** ‹ and ›: the previous or next window of the band, and the scan pauses there; [dir] 0 pauses or resumes. */
    fun stepWindow(dir: Int) {
        val sc = _scan.value; val n = sc.windows.size
        if (dir == 0) { val p = !sc.paused; if (p && _visit.value != null) { tune(_visit.value!!.home); _visit.value = null; lastVisit = System.currentTimeMillis() }; _scan.value = sc.copy(paused = p); return }
        if (n < 2) return
        val i = ((sc.idx + dir) % n + n) % n
        _scan.value = sc.copy(idx = i, paused = true); tune(sc.windows[i].hz); auto?.moved(i, System.currentTimeMillis())
    }
    /** What the head line says the scan is doing. */
    fun scanText(now: Long): String {
        val sc = _scan.value; val v = _visit.value; val a = auto
        fun left(t: Long) = max(0L, (t - now + 999) / 1000)
        val autoBand = Apps.fleetBand.value == "AUTO"
        val force = Apps.fleetForce.value
        return when {
            force != null -> "ONE FREQ · ${com.rocketgod.mayhem.core.fleet.FleetCustom.forceLabel(force.proto)}"
            v != null -> "CHECKING POSITIONS · BACK IN ${left(v.until)} s"
            _lock.value != null -> "LOCKED"
            sc.windows.size > 1 && sc.paused -> "PAUSED · ${sc.idx + 1}/${sc.windows.size}"
            sc.windows.size > 1 -> when (a?.mode) {
                "hold" -> "${if (autoBand) "ALL BANDS" else "PICKED BANDS"} · HOLDING WHERE THE VOICE IS"
                "survey" -> "${if (autoBand) "ALL BANDS" else "PICKED BANDS"} · FIRST PASS · ${sc.idx + 1}/${sc.windows.size} · NEXT ${left(sc.dwellEnd)} s"
                "look" -> "LOOKING AROUND · BACK IN ${left(sc.dwellEnd)} s"
                else -> "${if (autoBand) "ALL BANDS" else "PICKED BANDS"} · ${sc.idx + 1}/${sc.windows.size} · ${if (sc.found) "STAYING" else "NEXT"} ${left(sc.dwellEnd)} s"
            }
            else -> "HOLDING"
        }
    }

    // ------------------------------------------------------------------------------------------------ kept on the phone
    /** Systems and unit positions: every position ever decoded stays on the map. */
    fun saveKnown() {
        val file = knownFile ?: return
        val k = runCatching { Apps.fleet.known() }.getOrNull() ?: return
        if (k.systems.isEmpty() && k.units.isEmpty() && k.plans.isEmpty()) return
        Thread { runCatching { val tmp = File(file.path + ".tmp"); tmp.writeText(k.toJson().toString()); tmp.renameTo(file) } }.start()
    }
    /** A Type II channel plan entered (or forgotten, null) for the control channel on [ccHz]: kept on the phone at once. */
    fun setPlan(ccHz: Long, plan: SmartNet.Custom?) { Apps.fleet.setOswPlan(ccHz, plan); saveKnown() }
    private fun loadKnown(): KnownState? = runCatching { knownFile?.takeIf { it.exists() }?.readText()?.let { KnownState.fromJson(JSONObject(it)) } }.getOrNull()
    /** CLEAR forgets what was kept too. */
    fun forget() { runCatching { knownFile?.delete() } }
    private fun loadAuto(sig: String): AutoSaved? = runCatching {
        val v = JSONObject(ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getString(K_AUTO, null) ?: return null)
        if (v.optString("sig") != sig) return null
        val sv = v.getJSONObject("saved")
        AutoSaved(sv.getJSONArray("scores").let { a -> (0 until a.length()).map { a.optDouble(it) } }, sv.optJSONArray("listen")?.let { a -> (0 until a.length()).map { a.optDouble(it) } }, sv.optLong("ms"))
    }.getOrNull()
    private fun saveAuto(now: Long) {
        val a = auto ?: return
        if (now - autoSaved < 10_000) return
        autoSaved = now
        val sv = a.save(now)
        put(K_AUTO, JSONObject().put("sig", autoSig).put("saved", JSONObject().put("scores", JSONArray(sv.scores)).put("listen", JSONArray(sv.listen ?: emptyList<Double>())).put("ms", sv.ms)).toString())
    }

    // ------------------------------------------------------------------------------------------------ the speaker
    /** Dispatch's audio to the radio's own speaker path: 48 kHz mono, handed over after each buffer. */
    val out = AudioRing(48_000 * 4)
    class AudioRing(cap: Int) {
        private val buf = FloatArray(cap); private var r = 0; private var w = 0; private var n = 0
        @Synchronized fun push(x: FloatArray) {
            for (v in x) { buf[w] = v; w = (w + 1) % buf.size; if (n < buf.size) n++ else r = (r + 1) % buf.size }
        }
        @Synchronized fun drain(dst: FloatArray, max: Int): Int {
            val k = minOf(max, n, dst.size)
            for (i in 0 until k) { dst[i] = buf[r]; r = (r + 1) % buf.size }
            n -= k; return k
        }
        @Synchronized fun clear() { r = 0; w = 0; n = 0 }
        @Synchronized fun size(): Int = n
    }
    /** The processor the radio runs for Dispatch: the [FleetProcessor] with its audio on the speaker. */
    class WithSpeaker(private val f: FleetProcessor) : IqProcessor by f {
        override val producesAudio: Boolean get() = true
        override fun drainAudio(dst: FloatArray, max: Int): Int = out.drain(dst, max)
        override val pacedAudio: Boolean get() = true
    }
}
