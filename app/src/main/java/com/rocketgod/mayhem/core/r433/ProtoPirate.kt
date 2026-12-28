package com.rocketgod.mayhem.core.r433

import android.content.Context
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.apps.ism.pirate.PPEncode
import com.rocketgod.mayhem.core.apps.ism.pirate.PPTx
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * The ProtoPirate app: car key fobs heard by the Devices decoders (ProtoPirate's car-key protocols and Mayhem's car
 * keys), one fob per key with every press it sent. Receive only. Fed by [R433Processor] with every car-key reading,
 * whichever of the two apps is open. Twin of the web app's protopirate-ui.ts.
 */
object ProtoPirate {
    /** ProtoPirate's own presets. 433.92 at a 2 MHz span also hears Ford's 434.25 and VAG's 434.42. */
    val BANDS = listOf("315.00 · US" to 315_000_000L, "433.92 · EU" to 433_920_000L, "434.25 · FORD" to 434_250_000L, "434.42 · VAG" to 434_420_000L)
    /** How long HOP sits on each band: a press repeats for under a second, so short turns. */
    const val HOP_MS = 6_000L

    const val ABOUT = "ProtoPirate listens for car key fobs and reads every press: the make and protocol, the fob's serial, the button, its rolling counter and whether the frame's own check passed. It runs the same decoders as Devices (ProtoPirate's car-key protocols for Kia, Hyundai, Ford, VW Group, Honda, Subaru, Mazda, Chrysler, Fiat, PSA, Renault, Land Rover, StarLine and Scher-Khan, and Mayhem's car keys) on every burst in the span. 433.92 also hears Ford's 434.25 and VAG's 434.42 in the same span; 315 is most US cars, and HOP takes turns. A counter heard twice on two presses is flagged: a fob never reuses one. Receive only, nothing is ever transmitted."

    enum class Btn(val word: String) { LOCK("LOCK"), UNLOCK("UNLOCK"), TRUNK("TRUNK"), PANIC("PANIC"), OTHER("BUTTON") }
    enum class CheckState { OK, ERR, NONE }
    data class Check(val state: CheckState, val text: String)

    /** What kind of remote a fob is: a car fob, a garage opener, or a gate remote. Its outline reads the type. */
    enum class Kind(val word: String) { CAR("CAR"), GARAGE("GARAGE"), GATE("GATE") }

    /** Where a capture was heard, when precise location is allowed. */
    data class Place(val lat: Double, val lon: Double, val t: Long)

    data class Press(val t: Long, val counter: Long?, val button: String, val btn: Btn, val check: Check, val code: String, val bits: Int, val hz: Long, val repeat: Boolean)
    data class Fob(val key: String, val model: String, val make: String, val id: String, val presses: List<Press>, val first: Long, val last: Long, val data: Map<String, Any?>,
                   val kind: Kind = Kind.CAR, val family: String = "key", val saved: Boolean = false, val places: List<Place> = emptyList())

    /** What kind of remote this is, from its family and model name: a car fob, a garage opener, or a gate remote. */
    fun kindOf(family: String, model: String): Kind {
        if (family == "key") return Kind.CAR
        if (Regex("secplus|security\\+|keeloq|hcs|chamberlain|liftmaster|genie|marantec|hormann|doorbell", RegexOption.IGNORE_CASE).containsMatchIn(model)) return Kind.GARAGE
        return Kind.GATE
    }

    private val fobs = LinkedHashMap<String, Fob>()
    private val _list = MutableStateFlow<List<Fob>>(emptyList())
    /** Every fob, newest press first. */
    val list: StateFlow<List<Fob>> = _list.asStateFlow()
    /** The button of the newest press, and a count that steps with every press (the fob on the card lights it). */
    private val _lastPress = MutableStateFlow<Pair<Btn, Int>?>(null)
    val lastPress: StateFlow<Pair<Btn, Int>?> = _lastPress.asStateFlow()

    private val _band = MutableStateFlow(1)
    val band: StateFlow<Int> = _band.asStateFlow()
    private val _hop = MutableStateFlow(false)
    val hop: StateFlow<Boolean> = _hop.asStateFlow()

    /** The Devices front end, rate and gains, opening on 433.92 (or the frequency Spectrum handed over). */
    fun open() {
        val hz = com.rocketgod.mayhem.core.Apps.takeHandoff() ?: BANDS[1].second
        _band.value = BANDS.indexOfFirst { it.second == hz }.coerceAtLeast(0)
        Devices.proc.centerOf = { SdrEngine.freqHz.value }
        SdrEngine.configure(SdrEngine.Mode.NONE, hz, SdrEngine.IQ_RATE, 32, 40, true, Devices.proc)
    }

    fun pickFreq(hz: Long) { BANDS.indexOfFirst { it.second == hz }.takeIf { it >= 0 }?.let { _band.value = it }; SdrEngine.tune(hz) }
    fun setHop(on: Boolean) { _hop.value = on }
    /** 315 and the 433.92 group are 119 MHz apart: turns between the two, 433.92's span holding Ford and VAG. */
    fun hopNext() { val next = if (_band.value == 0) 1 else 0; _band.value = next; SdrEngine.tune(BANDS[next].second) }

    /** A car-key or remote reading (from the receiver's worker, or the debug demo). */
    @Synchronized fun note(h: HeardDevice) {
        if (h.family != "key" && h.family != "remote") return
        // The ism SecPlus decoders carry no fixed/rolling, so the rtl_433-sourced Security+ tag is the one to keep.
        if (h.family == "remote" && Regex("^secplus v[12]$", RegexOption.IGNORE_CASE).matches(h.model)) return
        ingest(h.key, h.model, h.family, LinkedHashMap(h.data), h.lastSeen, h.hz)
    }

    /** A reading from the air or a file, listed newest-first; a place is kept when precise location is allowed. */
    @Synchronized fun ingest(key: String, model: String, family: String, data: Map<String, Any?>, when_: Long, hz: Long) {
        val prev = fobs[key]
        val counter = when (val c = data["counter"]) { is Number -> c.toLong(); null -> null; else -> c.toString().trim().toLongOrNull() }
        val button = (data["button"] ?: data["btn"])?.let { fmtValue(it) } ?: ""
        val presses = ArrayList(prev?.presses ?: emptyList())
        val p = Press(when_, counter, button, btnOf(button), checkOf(data), data["code"]?.toString() ?: "", (data["bits"] as? Number)?.toInt() ?: data["bits"]?.toString()?.toIntOrNull() ?: 0,
            hz, counter != null && counter > 0 && presses.any { it.counter == counter })
        presses.add(p)
        while (presses.size > 200) presses.removeAt(0)
        val places = ArrayList(prev?.places ?: emptyList())
        com.rocketgod.mayhem.core.Geo.lastKnownPos()?.let { (lat, lon) ->
            if (places.none { kotlin.math.abs(it.lat - lat) < 1e-4 && kotlin.math.abs(it.lon - lon) < 1e-4 }) places.add(Place(lat, lon, when_))
        }
        val saved = prev?.saved ?: savedKeys.contains(key)
        fobs[key] = Fob(key, model, prev?.make ?: makeOf(model), prev?.id ?: data["id"]?.let { fmtValue(it) }.orEmpty(), presses,
            prev?.first ?: when_, when_, LinkedHashMap(data), kindOf(family, model), family, saved, places)
        _lastPress.value = p.btn to ((_lastPress.value?.second ?: 0) + 1)
        if (saved) persist()
        publish()
    }

    @Synchronized fun clear() {
        val keep = fobs.filterValues { it.saved }
        fobs.clear(); fobs.putAll(keep); _lastPress.value = null; publish()
    }

    // saved pinned to the top (saved mark), then newest first
    private fun publish() { _list.value = fobs.values.sortedWith(compareByDescending<Fob> { it.saved }.thenByDescending { it.last }) }

    /** The maker a protocol belongs to, as its emblem reads. */
    private val MAKES: List<Pair<Regex, String>> = listOf(
        Regex("^ford", RegexOption.IGNORE_CASE) to "FORD", Regex("^kia", RegexOption.IGNORE_CASE) to "KIA", Regex("hyundai", RegexOption.IGNORE_CASE) to "HYUNDAI",
        Regex("^vag\\b|volkswagen|^vw\\b|audi|skoda|seat", RegexOption.IGNORE_CASE) to "VW GROUP", Regex("^honda", RegexOption.IGNORE_CASE) to "HONDA",
        Regex("^subaru", RegexOption.IGNORE_CASE) to "SUBARU", Regex("^mazda", RegexOption.IGNORE_CASE) to "MAZDA", Regex("chrysler|jeep|dodge", RegexOption.IGNORE_CASE) to "CHRYSLER",
        Regex("^fiat", RegexOption.IGNORE_CASE) to "FIAT", Regex("^renault", RegexOption.IGNORE_CASE) to "RENAULT", Regex("^psa\\b|peugeot|citro", RegexOption.IGNORE_CASE) to "PEUGEOT · CITROEN",
        Regex("land ?rover", RegexOption.IGNORE_CASE) to "LAND ROVER", Regex("suzuki", RegexOption.IGNORE_CASE) to "SUZUKI", Regex("mitsubishi", RegexOption.IGNORE_CASE) to "MITSUBISHI",
        Regex("star ?line", RegexOption.IGNORE_CASE) to "STARLINE", Regex("scher", RegexOption.IGNORE_CASE) to "SCHER-KHAN",
    )
    fun makeOf(model: String): String {
        for ((re, m) in MAKES) if (re.containsMatchIn(model)) return m
        return (model.split(Regex("[\\s_-]")).firstOrNull()?.ifEmpty { null } ?: model).uppercase()
    }

    /** What the button does, from its decoded name. */
    fun btnOf(s: String): Btn = when {
        Regex("unlock|open", RegexOption.IGNORE_CASE).containsMatchIn(s) -> Btn.UNLOCK
        Regex("lock|close", RegexOption.IGNORE_CASE).containsMatchIn(s) -> Btn.LOCK
        Regex("trunk|boot|hatch|tail", RegexOption.IGNORE_CASE).containsMatchIn(s) -> Btn.TRUNK
        Regex("panic|alarm|horn", RegexOption.IGNORE_CASE).containsMatchIn(s) -> Btn.PANIC
        else -> Btn.OTHER
    }

    /** The integrity check a decoder printed, read as passed, failed or not checked. */
    fun checkOf(d: Map<String, Any?>): Check {
        for (k in listOf("crc", "chk", "checksum", "check", "crc_byte")) {
            val v = d[k] ?: continue
            val s = fmtValue(v)
            val name = if (k == "crc" || k == "crc_byte") "CRC" else "CHECK"
            if (Regex("\\bOK\\b", RegexOption.IGNORE_CASE).containsMatchIn(s)) return Check(CheckState.OK, "$name OK")
            if (Regex("BAD|ERR|WRONG|FAIL", RegexOption.IGNORE_CASE).containsMatchIn(s)) return Check(CheckState.ERR, "$name ERR")
            return Check(CheckState.NONE, "${k.uppercase().replaceFirst('_', ' ')} $s")
        }
        return Check(CheckState.NONE, "NO CHECK")
    }

    /** The decoded fields as nibble ranges in the raw key, found by matching each decoded value against it. */
    enum class Seg(val word: String) { SYNC("SYNC"), SERIAL("SERIAL"), BUTTON("BUTTON"), COUNTER("COUNTER"), HOP("ROLLING CODE"), CRC("CHECK"), DATA("OTHER") }

    fun segmentsOf(code: String, d: Map<String, Any?>): List<Seg> {
        val c = code.uppercase()
        val kinds = MutableList(c.length) { Seg.DATA }
        fun free(i: Int, n: Int): Boolean { for (k in i until i + n) if (k >= c.length || kinds[k] != Seg.DATA) return false; return true }
        fun mark(i: Int, n: Int, k: Seg) { for (j in i until i + n) kinds[j] = k }
        fun claimed(i: Int) = i in kinds.indices && kinds[i] != Seg.DATA
        fun place(tok: String, k: Seg, fromEnd: Boolean = false, near: Boolean = false) {
            if (tok.isEmpty()) return
            val starts = ArrayList<Int>()
            var i = c.indexOf(tok)
            while (i >= 0) { starts.add(i); i = c.indexOf(tok, i + 1) }
            if (fromEnd) starts.reverse()
            for (s in starts) {
                if (!free(s, tok.length)) continue
                // a short token (a button nibble) is only trusted next to a field already placed
                if (near && !claimed(s - 1) && !claimed(s + tok.length)) continue
                mark(s, tok.length, k); return
            }
        }
        val id = (d["id"]?.let { fmtValue(it) } ?: "").uppercase().removePrefix("0X")
        if (id.length >= 4) place(id, Seg.SERIAL)
        val cnt = when (val v = d["counter"]) { is Number -> v.toLong(); null -> null; else -> v.toString().trim().toLongOrNull() }
        if (cnt != null && cnt > 0) {
            val h = cnt.toString(16).uppercase()
            for (w in listOf(h.length, 4, 6)) { if (Seg.COUNTER in kinds) break; place(h.padStart(w, '0'), Seg.COUNTER) }
        }
        val hop = (d["hop"]?.let { fmtValue(it) } ?: "").uppercase().removePrefix("0X")
        if (hop.length >= 4) place(hop, Seg.HOP)
        val bt = Regex("^([0-9A-F]{1,2})\\b", RegexOption.IGNORE_CASE).find(d["button"]?.let { fmtValue(it) } ?: "")?.groupValues?.get(1)?.uppercase() ?: ""
        place(bt, Seg.BUTTON, near = true)
        val crcRaw = (d["crc"] ?: d["chk"] ?: d["checksum"])?.let { fmtValue(it) } ?: ""
        val ct = Regex("^([0-9A-F]{1,4})\\b", RegexOption.IGNORE_CASE).find(crcRaw)?.groupValues?.get(1)?.uppercase() ?: ""
        if (ct.isNotEmpty() && !crcRaw.equals("OK", ignoreCase = true)) place(ct, Seg.CRC, fromEnd = true)
        val first = kinds.indexOfFirst { it != Seg.DATA }
        if (first > 0) mark(0, first, Seg.SYNC)
        return kinds
    }

    // ---- saved store (SharedPreferences) -----------------------------------------------------------------
    private var ctx: Context? = null
    private val savedKeys = HashSet<String>()
    private const val PREF = "mayhem"; private const val PREF_KEY = "pp_saved"

    /** Read the saved remotes back in at startup (called from MainActivity, like Tx.load). */
    @Synchronized fun load(c: Context) {
        ctx = c.applicationContext
        try {
            val raw = ctx!!.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(PREF_KEY, "[]") ?: "[]"
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val key = o.getString("key"); savedKeys.add(key)
                if (fobs.containsKey(key)) continue
                val data = LinkedHashMap<String, Any?>()
                val dj = o.optJSONObject("data"); if (dj != null) for (k in dj.keys()) data[k] = dj.get(k)
                val places = ArrayList<Place>()
                val pj = o.optJSONArray("places"); if (pj != null) for (j in 0 until pj.length()) { val pp = pj.getJSONObject(j); places.add(Place(pp.getDouble("lat"), pp.getDouble("lon"), pp.optLong("t"))) }
                val model = o.getString("model"); val family = o.optString("family", "key")
                val button = o.optString("button"); val counter = if (o.has("counter") && !o.isNull("counter")) o.getLong("counter") else null
                val press = Press(o.optLong("last"), counter, button, btnOf(button), checkOf(data), o.optString("code"), o.optInt("bits"), 0, false)
                fobs[key] = Fob(key, model, makeOf(model), o.optString("id"), listOf(press), o.optLong("last"), o.optLong("last"), data, kindOf(family, model), family, true, places)
            }
            publish()
        } catch (_: Exception) { }
    }
    private fun persist() {
        val c = ctx ?: return
        try {
            val arr = JSONArray()
            for (f in fobs.values) if (f.saved) {
                val p = f.presses.lastOrNull()
                val o = JSONObject()
                o.put("key", f.key); o.put("model", f.model); o.put("family", f.family); o.put("id", f.id); o.put("last", f.last)
                o.put("button", p?.button ?: ""); if (p?.counter != null) o.put("counter", p.counter) else o.put("counter", JSONObject.NULL)
                o.put("code", p?.code ?: ""); o.put("bits", p?.bits ?: 0)
                val dj = JSONObject(); for ((k, v) in f.data) dj.put(k, v?.toString() ?: JSONObject.NULL); o.put("data", dj)
                val pj = JSONArray(); for (pl in f.places) pj.put(JSONObject().put("lat", pl.lat).put("lon", pl.lon).put("t", pl.t)); o.put("places", pj)
                arr.put(o)
            }
            c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(PREF_KEY, arr.toString()).apply()
        } catch (_: Exception) { }
    }
    @Synchronized fun toggleSave(key: String) {
        val f = fobs[key] ?: return
        val now = !f.saved
        if (now) savedKeys.add(key) else savedKeys.remove(key)
        fobs[key] = f.copy(saved = now)
        persist(); publish()
    }

    // ---- EMULATE -----------------------------------------------------------------------------------------
    /** The car-key protocols we can emulate: a builder and the buttons that protocol's fob carries. */
    class CarProto(val encode: (serial: Int, button: Int, counter: Int) -> PPTx, val buttons: Map<Btn, Int>)
    private val CAR_ENCODERS: Map<String, CarProto> = mapOf(
        "Kia V0" to CarProto({ s, b, c -> PPEncode.kiaV0Encode(s, b, c) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x3, Btn.PANIC to 0x4)),
        "Kia V1" to CarProto({ s, b, c -> PPEncode.kiaV1Encode(s, b, c) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x3, Btn.PANIC to 0x4)),
        "Kia V2" to CarProto({ s, b, c -> PPEncode.kiaV2Encode(s, b, c) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x3, Btn.PANIC to 0x4)),
        "Kia V4" to CarProto({ s, b, c -> PPEncode.kiaV3V4Encode(s, b, c, false) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x3, Btn.PANIC to 0x4)),
        "Kia V3" to CarProto({ s, b, c -> PPEncode.kiaV3V4Encode(s, b, c, true) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x3, Btn.PANIC to 0x4)),
        "Kia V3/V4" to CarProto({ s, b, c -> PPEncode.kiaV3V4Encode(s, b, c, false) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x3, Btn.PANIC to 0x4)),
        "Kia V5" to CarProto({ s, b, c -> PPEncode.kiaV5Encode(s, b, c) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x3, Btn.PANIC to 0x4)),
        "Kia V6" to CarProto({ s, b, c -> PPEncode.kiaV6Encode(s, b, c) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x3, Btn.PANIC to 0x4)),
        "Kia V7" to CarProto({ s, b, c -> PPEncode.kiaV7Encode(s, b, c) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x3, Btn.PANIC to 0x8)),
        "Subaru" to CarProto({ s, b, c -> PPEncode.subaruEncode(s, b, c) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x3, Btn.PANIC to 0x4)),
        "Mazda V0" to CarProto({ s, b, c -> PPEncode.mazdaV0Encode(s, b, c) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x4, Btn.PANIC to 0x8)),
        "Ford V0" to CarProto({ s, b, c -> PPEncode.fordV0Encode(s, b, c) }, mapOf(Btn.LOCK to 0x2, Btn.UNLOCK to 0x4, Btn.TRUNK to 0x8, Btn.PANIC to 0x1)),
        "Ford V1" to CarProto({ s, b, c -> PPEncode.fordV1Encode(s, b, c) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x4, Btn.PANIC to 0x8)),
        "Ford V2" to CarProto({ s, b, c -> PPEncode.fordV2Encode(s, b, c) }, mapOf(Btn.LOCK to 0x10, Btn.UNLOCK to 0x11, Btn.TRUNK to 0x13, Btn.PANIC to 0x14)),
        // Panic (0x8) is left out: a press built with it does not decode as Honda Static again, so it is not offered
        "Honda Static" to CarProto({ s, b, c -> PPEncode.hondaStaticEncode(s, b, c) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x4)),
        "Honda V1" to CarProto({ s, b, c -> PPEncode.hondaV1Encode(s, b, c) }, mapOf(Btn.LOCK to 0x08, Btn.UNLOCK to 0x00, Btn.TRUNK to 0x09, Btn.PANIC to 0x0A)),
        "Honda V2" to CarProto({ s, b, c -> PPEncode.hondaV2Encode(s, b, c) }, mapOf(Btn.LOCK to 0x02, Btn.UNLOCK to 0x04)),
        "Fiat V1" to CarProto({ s, b, c -> PPEncode.fiatV1Encode(s, b, c) }, mapOf(Btn.LOCK to 0x4, Btn.UNLOCK to 0x8, Btn.TRUNK to 0x2, Btn.PANIC to 0x1)),
        "Renault V1" to CarProto({ s, b, c -> PPEncode.renaultV1Encode(s, b, c) }, mapOf(Btn.LOCK to 0x1, Btn.UNLOCK to 0x2, Btn.TRUNK to 0x4, Btn.PANIC to 0x8)),
        "Fiat V0" to CarProto({ s, b, c -> PPEncode.fiatV0Encode(s, b, c) }, emptyMap()),
    )
    /** Why a car protocol that was heard still cannot be emulated, by model, when no encoder is wired. */
    private fun carDisabledReason(model: String): String = when {
        Regex("vag", RegexOption.IGNORE_CASE).containsMatchIn(model) -> "this VAG fob needs the AUT64 keys, which are not in the keystore yet"
        Regex("chrysler", RegexOption.IGNORE_CASE).containsMatchIn(model) -> "Chrysler V0 sends two serial blocks and a 6-bit seed, not a plain counter, and a single capture does not retain both decrypted blocks needed to build the next press"
        Regex("hyundai|fiat v2|scher", RegexOption.IGNORE_CASE).containsMatchIn(model) -> "this car-key protocol has no encoder (receive only)"
        // ProtoPirate's "Land Rover V0" is Honda V2; this decoder's key is a different protocol with no encoder
        Regex("land rover fsk", RegexOption.IGNORE_CASE).containsMatchIn(model) -> "this Land Rover key sends an encrypted 64-bit hop with the button inside it, so a new press cannot be built (receive only)"
        // the Renault V0 encoder builds the parity bits but not the checksum the key carries, so its presses fail it
        Regex("renault v0", RegexOption.IGNORE_CASE).containsMatchIn(model) -> "a press built for this Renault key does not pass its checksum, so it would not be accepted (receive only)"
        else -> "this car-key rolling code has no re-encoder yet, so a stepped press cannot be built"
    }

    sealed class Build { data class Ok(val protocol: String, val tx: PPTx) : Build(); data class Err(val reason: String) : Build() }
    data class EmuInfo(val ok: Boolean, val reason: String, val protocol: String)
    data class BtnChoice(val value: Int, val label: String, val btn: Btn)

    private fun field(d: Map<String, Any?>, vararg names: String): String {
        for (n in names) for ((k, v) in d) if (k.equals(n, true)) return fmtValue(v)
        return ""
    }
    private fun numField(d: Map<String, Any?>, name: String): Double? = when (val v = d[name]) { is Number -> v.toDouble(); null -> null; else -> v.toString().trim().toDoubleOrNull() }
    private fun hexField(d: Map<String, Any?>, name: String): Long? {
        val v = d[name] ?: return null
        val s = fmtValue(v).trim().removePrefix("0x").removePrefix("0X").takeWhile { it.isLetterOrDigit() }
        return s.toLongOrNull(16)?.and(0xFFFFFFFFL)
    }
    private fun serialOf(f: Fob): Int = ((f.id.ifBlank { "0" }.removePrefix("0x").removePrefix("0X").toLongOrNull(16) ?: 0L) and 0xFFFFFFFFL).toInt()
    fun lastButtonValue(f: Fob): Int {
        val bs = (f.data["button"]?.let { fmtValue(it) } ?: f.presses.lastOrNull()?.button ?: "").removePrefix("0x").removePrefix("0X")
        val m = Regex("^([0-9A-Fa-f]{1,2})").find(bs)
        return m?.groupValues?.get(1)?.toIntOrNull(16) ?: 0
    }
    fun lastCounter(f: Fob): Long? = f.presses.lastOrNull()?.counter ?: numField(f.data, "counter")?.toLong()

    /** Build the next press for a remote and button, or say why it cannot. Counter is stepped on by the caller. */
    fun buildPress(f: Fob, button: Int, counter: Int): Build =
        // An encoder that hits invalid or keyless input (a corrupt capture, a missing key) must leave EMULATE disabled,
        // never crash: any throw becomes a no-press. VAG has no Kotlin encoder and stays disabled through the branch
        // below; this guard keeps that true for every other protocol the same way.
        try { buildPressOrThrow(f, button, counter) } catch (_: Throwable) { Build.Err("this capture cannot be re-encoded into a press") }

    private fun buildPressOrThrow(f: Fob, button: Int, counter: Int): Build {
        val serial = serialOf(f)
        val model = f.model
        // A PT2262 reading names its code as tri-state symbols (0, 1, F), 8 for the address and 4 for the data pins.
        // Each symbol is two bits on air (0 = 00, 1 = 11, F = 01), so the code is rebuilt from the symbols, never
        // read as hex. Its data pins are sent as heard.
        if (Regex("pt2262", RegexOption.IGNORE_CASE).containsMatchIn(model)) {
            val tri = f.id.trim() + field(f.data, "button", "btn").ifBlank { f.presses.lastOrNull()?.button ?: "" }.trim()
            if (!Regex("[01Ff]{12}").matches(tri)) return Build.Err("this PT2262 capture does not hold a full 12-symbol code")
            var d = 0; for (ch in tri) d = (d shl 2) or when (ch) { '0' -> 0; '1' -> 3; else -> 1 }
            return Build.Ok("Princeton", PPEncode.princetonEncode(d ushr 4, d and 0xF))
        }
        // Only the Princeton (EV1527-style) code goes out as Princeton. Came, Nice Flo, Linear, Faac, Holtek, SMC5326,
        // Clemsa, Gate TX and the doorbells each have their own frame, so sending them as Princeton would not be the
        // same remote; they stay receive only until each has its own encoder.
        if (Regex("princeton", RegexOption.IGNORE_CASE).containsMatchIn(model))
            return Build.Ok("Princeton", PPEncode.princetonEncode(serial and 0xFFFFF, button and 0xF))
        if (Regex("keeloq", RegexOption.IGNORE_CASE).containsMatchIn(model)) {
            val man = field(f.data, "manufacturer", "mf").trim()
            if (man.isEmpty() || man.contains("unknown", true)) return Build.Err("KeeLoq needs the manufacturer key, and this capture matched none")
            val mc = com.rocketgod.mayhem.core.apps.ism.pirate.PPKeystore.mfcodes.find { it.name == man } ?: return Build.Err("the manufacturer key for this KeeLoq remote is not in the keystore")
            if (mc.type != 1 && mc.type != 2) return Build.Err("this KeeLoq learning type is not supported for emulation yet")
            val fix = ((button.toLong() and 0xF) shl 28) or (serial.toLong() and 0x0FFFFFFF)
            val learned = PPEncode.keeloqLearnedKey(fix, mc.key, if (mc.type == 2) PPEncode.KeeloqLearn.NORMAL else PPEncode.KeeloqLearn.SIMPLE)
            return Build.Ok("KeeLoq", PPEncode.keeloqEncode(serial and 0x0FFFFFFF, button and 0xF, counter and 0xFFFF, learned))
        }
        if (Regex("secplus.*1|security\\+.*1|secplus_?v1", RegexOption.IGNORE_CASE).containsMatchIn(model)) {
            val fixed = numField(f.data, "fixed"); val rolling = numField(f.data, "rolling")
            if (fixed == null || rolling == null) return Build.Err("Security+ 1.0 needs the fixed and rolling codes, not in this capture")
            val nextState = ((PPEncode.reverse32(rolling.toLong() and 0xFFFFFFFFL) + 1) and 0xFFFFFFFFL).toInt()
            return Build.Ok("Secplus_v1", PPEncode.secplusV1Encode(PPEncode.toBase3(nextState, 20), PPEncode.toBase3((fixed.toLong() and 0xFFFFFFFFL).toInt(), 20)))
        }
        if (Regex("secplus.*2|security\\+.*2|secplus_?v2", RegexOption.IGNORE_CASE).containsMatchIn(model)) {
            val fixedStr = field(f.data, "fixed"); val rolling = numField(f.data, "rolling")
            val fixed = fixedStr.toLongOrNull() ?: hexField(f.data, "fixed")
            if (fixed == null || rolling == null) return Build.Err("Security+ 2.0 needs the fixed and rolling codes, not in this capture")
            return Build.Ok("Secplus_v2", PPEncode.secplusV2Encode(fixed, ((rolling.toLong() + 1) and 0xFFFFFFFFL).toInt()))
        }
        if (f.family == "key" && model == "Star Line") {
            val man = field(f.data, "mf", "manufacturer").trim()
            if (man.isEmpty() || man.contains("unknown", true)) return Build.Err("Star Line needs the manufacturer key, and this capture matched none")
            val mc = com.rocketgod.mayhem.core.apps.ism.pirate.PPKeystore.mfcodes.find { it.name == man } ?: return Build.Err("the manufacturer key for this Star Line remote is not in the keystore")
            if (mc.type != 1 && mc.type != 2) return Build.Err("this Star Line learning type is not supported for emulation yet")
            val fix = (((button.toLong() and 0xFF) shl 24) or (serial.toLong() and 0x00FFFFFF)) and 0xFFFFFFFFL
            val learned = PPEncode.keeloqLearnedKey(fix, mc.key, if (mc.type == 2) PPEncode.KeeloqLearn.NORMAL else PPEncode.KeeloqLearn.SIMPLE)
            return Build.Ok("Star Line", PPEncode.starLineEncode(serial and 0x00FFFFFF, button and 0xFF, counter and 0xFFFF, learned))
        }
        if (f.family == "key" && model == "Fiat V1")
            return Build.Ok(model, PPEncode.fiatV1Encode(serial, button and 0x0F, counter and 0x3FF, hexField(f.data, "auth")))
        if (f.family == "key" && model == "Renault V1")
            return Build.Ok(model, PPEncode.renaultV1Encode(serial, button and 0x0F, counter and 0x3FF, hexField(f.data, "hop")))
        if (f.family == "key" && model == "PSA") {
            val type = hexField(f.data, "type")
            if (type != 0x23L) return Build.Err("this PSA frame is a TEA (type 0x36) capture, whose serial and counter are not recovered, so a stepped press cannot be built")
            val code = fmtValue(f.data["code"] ?: "0").removePrefix("0x").removePrefix("0X")
            val key1High = ((code.toLongOrNull(16) ?: 0L) ushr 32).toInt()
            return Build.Ok(model, PPEncode.psaEncode(serial and 0xFFFFFF, button and 0x0F, counter and 0xFFFF, ((hexField(f.data, "crc") ?: 0L) and 0xFF).toInt(), key1High, 0))
        }
        if (f.family == "key") {
            val car = CAR_ENCODERS[model] ?: return Build.Err(carDisabledReason(model))
            return Build.Ok(model, car.encode(serial, button and 0xFF, counter))
        }
        return Build.Err("this remote has no encoder yet (receive only)")
    }

    /** Whether a remote can be emulated, and if not, why - shown in the disabled button's caption. */
    fun emulator(f: Fob): EmuInfo = when (val b = buildPress(f, lastButtonValue(f), ((lastCounter(f) ?: 0L) + 1).toInt())) {
        is Build.Err -> EmuInfo(false, b.reason, "")
        is Build.Ok -> EmuInfo(true, "", b.protocol)
    }
    /** Whether this remote rolls (a stepping counter), which alone earns the desync warning. */
    fun isRolling(f: Fob): Boolean = when {
        f.family == "key" -> true
        Regex("keeloq|secplus|security\\+|hcs", RegexOption.IGNORE_CASE).containsMatchIn(f.model) -> true
        else -> f.presses.any { it.counter != null && it.counter > 0 }
    }
    /** The buttons to offer: a car fob's own buttons, else the one it was heard sending. The heard button is default. */
    fun buttonChoices(f: Fob): List<BtnChoice> {
        val car = if (f.family == "key") CAR_ENCODERS[f.model] else null
        if (car != null && car.buttons.isNotEmpty())
            return listOf(Btn.LOCK, Btn.UNLOCK, Btn.TRUNK, Btn.PANIC).filter { car.buttons[it] != null }.map { BtnChoice(car.buttons[it]!!, it.word, it) }
        val heard = lastButtonValue(f)
        val txt = (f.data["button"]?.let { fmtValue(it) } ?: f.presses.lastOrNull()?.button ?: "").trim()
        val label = if (txt.isNotEmpty() && !Regex("^0x?[0-9a-f]+$", RegexOption.IGNORE_CASE).matches(txt)) txt.uppercase() else "BUTTON $heard"
        return listOf(BtnChoice(heard, label, btnOf(txt)))
    }

    /** Hand a built press to the Transmit app's SubGHz tab; nothing is sent until REPLAY is pressed there behind the gate. */
    fun emulate(tx: PPTx, hz: Long, protocol: String) {
        val sub = com.rocketgod.mayhem.core.analyzer.toSub(tx.pulses.toList(), hz.toDouble(), tx.fsk, tx.shiftHz.toDouble())
        com.rocketgod.mayhem.core.Tx.handOff(com.rocketgod.mayhem.core.Tx.SubHandoff(sub, hz, "ProtoPirate emulate: $protocol"))
    }

    // ---- files -------------------------------------------------------------------------------------------
    /** A Flipper SubGhz Key File for a remote, with the protocol fields and a Lat/Lon when a place is known. */
    fun keySub(f: Fob, freqHz: Long): String {
        val p = f.presses.lastOrNull()
        val lines = arrayListOf("Filetype: Flipper SubGhz Key File", "Version: 1", "Frequency: ${if ((p?.hz ?: 0L) > 0) p!!.hz else freqHz}",
            "Preset: FuriHalSubGhzPresetOok650Async", "Protocol: ${f.model}")
        if ((p?.bits ?: 0) > 0) lines.add("Bit: ${p!!.bits}")
        if (f.id.isNotEmpty()) lines.add("Serial: ${f.id}")
        if (!p?.button.isNullOrEmpty()) lines.add("Btn: ${p!!.button}")
        if (p?.counter != null) lines.add("Cnt: ${p.counter}")
        if (!p?.code.isNullOrEmpty()) lines.add("Key: ${p!!.code}")
        for ((k, v) in f.data) if (k !in setOf("model", "id", "button", "counter", "code", "bits", "key")) lines.add("$k: ${fmtValue(v)}")
        f.places.lastOrNull()?.let { lines.add("Lat: %.6f".format(java.util.Locale.US, it.lat)); lines.add("Lon: %.6f".format(java.util.Locale.US, it.lon)) }
        return lines.joinToString("\n") + "\n"
    }
    fun exportFileName(f: Fob): String = "${f.make.replace(Regex("\\W+"), "_")}_${f.id.ifEmpty { "remote" }}.sub"

    // Live bursts (the Evil Crow) pass the same checks the SDR path applies in R433Processor.reportKey: a weak decoder
    // or a gate remote is shown only once the same press is heard twice within 1.5 s, and a press repeated within
    // 1.2 s counts once. Without them every frame a weak decoder misread showed up as a new remote.
    private val liveUnconfirmed = HashMap<String, Pair<String, Long>>()
    private val livePress = HashMap<String, Pair<String, Long>>()
    private fun livePass(r: com.rocketgod.mayhem.core.r433.KeyReading): Boolean {
        fun field(n: String) = r.fields.firstOrNull { it.first == n }?.second ?: ""
        val id = r.id.ifEmpty { field("FIXED") }
        val press = field("HOP").ifEmpty { field("COUNTER") }.ifEmpty { r.raw }
        val key = "${r.family}/${r.model}/${id.ifEmpty { r.raw }}"
        val now = System.currentTimeMillis()
        if (r.family == "remote" || r.model in WEAK_KEYS) {
            val seen = liveUnconfirmed[key]
            if (seen == null || seen.first != press || now - seen.second > 1500) {
                liveUnconfirmed[key] = press to now
                if (liveUnconfirmed.size > 500) liveUnconfirmed.clear()
                return false
            }
        }
        val last = livePress[key]
        if (last != null && last.first == press && now - last.second < 1200) return false
        livePress[key] = press to now
        if (livePress.size > 500) livePress.clear()
        return true
    }

    /**
     * Open a Flipper `.sub` (RAW pulses or a decoded key file), decoding it into the list. Returns a status line.
     * [live] marks a burst straight off a receiver, which goes through the same checks as the SDR path.
     */
    @Synchronized fun openSub(text: String, name: String, live: Boolean = false): String {
        val raw = com.rocketgod.mayhem.core.analyzer.parseSub(text)
        if (raw != null && raw.pulses.isNotEmpty()) {
            var n = 0
            val kd = com.rocketgod.mayhem.core.r433.KeyDecoders { r ->
                if ((r.family == "key" || r.family == "remote") && (!live || livePass(r))) { ingestReading(r, name, raw.freqHz.toLong()); n++ }
            }
            kd.feedPulses(raw.pulses, raw.fsk)
            return "$name decoded $n reading${if (n == 1) "" else "s"}"
        }
        return openKeySub(text, name)
    }

    private fun ingestReading(r: com.rocketgod.mayhem.core.r433.KeyReading, name: String, hz: Long) {
        val data = LinkedHashMap<String, Any?>(); data["model"] = r.model; data["id"] = r.id; data["code"] = r.raw; data["bits"] = r.bits
        for ((k, v) in r.fields) data[k.lowercase().replace(Regex("[^a-z0-9]+"), "_")] = v
        ingest("file:$name/${r.family}/${r.model}/${r.id.ifEmpty { r.raw }}", r.model, r.family, data, System.currentTimeMillis(), hz)
    }

    /**
     * A live receiver that hands over its demodulated level stream rather than bursts (the Flipper Zero's rx_raw): every
     * interval (signed us, + carrier) goes into one long-lived set of decoders, the way the SDR slicer feeds them, and an
     * idle of [gapUs] or more starts a fresh burst. Splitting into frames instead would cut the keys whose own gaps run
     * long (Chrysler, Fiat V0, Ford V0, Kia V1). Readings pass the same live gate as the Evil Crow's bursts; [onHit] hears each
     * one that does (the Flipper puts it on its screen). Returns the feed; call it from one thread (the receiver's).
     */
    fun liveStream(
        name: String,
        freqHz: () -> Long,
        gapUs: Int = 100_000,
        fsk: () -> Boolean = { false },
        slope: () -> Boolean = { false },
        onHit: ((com.rocketgod.mayhem.core.r433.KeyReading) -> Unit)? = null,
    ): (Int) -> Unit {
        // one frame decoded by both sets (raw and trimmed, below) is one press
        var lastRaw = ""; var lastAt = 0L
        val onReading: (com.rocketgod.mayhem.core.r433.KeyReading) -> Unit = { r ->
            val now = System.currentTimeMillis()
            if (!(r.raw.isNotEmpty() && r.raw == lastRaw && now - lastAt < 2000)) {
                lastRaw = r.raw; lastAt = now
                val hit = synchronized(this) {
                    ((r.family == "key" || r.family == "remote") && livePass(r)).also { if (it) ingestReading(r, name, freqHz()) }
                }
                if (hit) onHit?.invoke(r)
            }
        }
        val kd = com.rocketgod.mayhem.core.r433.KeyDecoders(onReading)
        // On FM the CC1101's slicer can sit off the tones' middle, so one tone reads long and the other short (a Land
        // Rover key measured about 37 us each way). An SDR re-centers continuously; this does the same: a second decoder
        // set gets the stream with the running mark/gap difference trimmed out. The raw set keeps running, so a code whose
        // marks and gaps differ on purpose decodes exactly as before.
        val kdTrim = com.rocketgod.mayhem.core.r433.KeyDecoders(onReading)
        val trim = dutyTrim()
        // [slope]: an AM preset that also hears FSK keys on its filter's slopes, so the FM decoders run as well, on
        // both polarities (which slope a key lands on decides which way its levels read)
        val kdSlope = com.rocketgod.mayhem.core.r433.KeyDecoders(onReading)
        val kdSlopeInv = com.rocketgod.mayhem.core.r433.KeyDecoders(onReading)
        return { us ->
            val d = kotlin.math.abs(us)
            // [fsk]: the radio is on a 2-FSK preset, so a level is a frequency (the FM decoders), not carrier on/off
            if (fsk()) {
                kd.fsk(us > 0, d)
                val t = trim(us); kdTrim.fsk(t > 0, kotlin.math.abs(t))
            } else {
                kd.ook(us > 0, d)
                if (slope()) { kdSlope.fsk(us > 0, d); kdSlopeInv.fsk(us < 0, d) }
            }
            if (d >= gapUs) { kd.reset(); kdTrim.reset(); kdSlope.reset(); kdSlopeInv.reset() }
        }
    }
    private fun openKeySub(text: String, name: String): String {
        val kv = HashMap<String, String>(); var lat: Double? = null; var lon: Double? = null; var freq = 433_920_000L
        for (line in text.split(Regex("\\r?\\n"))) {
            val i = line.indexOf(':'); if (i < 0) continue
            val k = line.substring(0, i).trim(); val v = line.substring(i + 1).trim(); kv[k] = v
            when (k) { "Lat" -> lat = v.toDoubleOrNull(); "Lon" -> lon = v.toDoubleOrNull(); "Frequency" -> freq = v.toLongOrNull() ?: freq }
        }
        val proto = kv["Protocol"] ?: "Unknown"
        if (Regex("raw", RegexOption.IGNORE_CASE).containsMatchIn(proto)) return "$name is RAW but carried no pulses"
        val family = if (Regex("ford|kia|hyundai|honda|subaru|mazda|chrysler|fiat|renault|psa|vag|star ?line|scher|suzuki|mitsubishi|land ?rover", RegexOption.IGNORE_CASE).containsMatchIn(proto)) "key" else "remote"
        val data = LinkedHashMap<String, Any?>(); data["model"] = proto
        kv["Serial"]?.let { data["id"] = it }; kv["Sn"]?.let { data["id"] = it }; kv["Btn"]?.let { data["button"] = it }
        kv["Cnt"]?.let { data["counter"] = it.toIntOrNull(16) }; kv["Key"]?.let { data["code"] = it }; kv["Bit"]?.let { data["bits"] = it.toIntOrNull() }
        val key = "file:$name/$family/$proto/${data["id"] ?: kv["Key"] ?: name}"
        ingest(key, proto, family, data, System.currentTimeMillis(), freq)
        if (lat != null && lon != null) { val f = fobs[key]; if (f != null) fobs[key] = f.copy(places = f.places + Place(lat, lon, System.currentTimeMillis())); publish() }
        return "opened $proto from $name"
    }

    /**
     * Re-centers a 2-FSK slicer's output: running means of the marks and the gaps (20 us to 2 ms, the last 16 of each)
     * and half their difference moved from the long side to the short (the web's dutyTrim). Tested on the recordings
     * of two Land Rover keys with 20 to 50 us of bias added: 14 of 14 frames decode, where the raw stream decodes none
     * past 37 us; no other protocol fixture loses a decode with the raw set running beside it.
     */
    fun dutyTrim(): (Int) -> Int {
        var mk = 0.0; var gp = 0.0; var nm = 0; var ng = 0
        return { us ->
            val d = kotlin.math.abs(us)
            if (d in 20..2000) {
                if (us > 0) { if (nm < 16) nm++; mk += (d - mk) / nm } else { if (ng < 16) ng++; gp += (d - gp) / ng }
            }
            if (nm == 0 || ng == 0 || d > 2000) us
            else {
                val b = (mk - gp) / 2
                val v = Math.round(if (us > 0) d - b else d + b).toInt().coerceAtLeast(1)
                if (us > 0) v else -v
            }
        }
    }

    /** The brand mark for a make (brand color + SVG path), or null when none; drawn as a vector on the tag and pins. */
    fun brandLogo(make: String) = com.rocketgod.mayhem.core.r433.BrandLogos.of(make)
}
