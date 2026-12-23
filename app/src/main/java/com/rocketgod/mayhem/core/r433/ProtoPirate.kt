package com.rocketgod.mayhem.core.r433

import com.rocketgod.mayhem.core.SdrEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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

    data class Press(val t: Long, val counter: Long?, val button: String, val btn: Btn, val check: Check, val code: String, val bits: Int, val hz: Long, val repeat: Boolean)
    data class Fob(val key: String, val model: String, val make: String, val id: String, val presses: List<Press>, val first: Long, val last: Long, val data: Map<String, Any?>)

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

    /** A car-key reading (from the receiver's worker, or the debug demo). */
    @Synchronized fun note(h: HeardDevice) {
        if (h.family != "key") return
        val data = h.data
        val prev = fobs[h.key]
        val counter = when (val c = data["counter"]) { is Number -> c.toLong(); null -> null; else -> c.toString().trim().toLongOrNull() }
        val button = (data["button"] ?: data["btn"])?.let { fmtValue(it) } ?: ""
        val presses = ArrayList(prev?.presses ?: emptyList())
        val p = Press(h.lastSeen, counter, button, btnOf(button), checkOf(data), data["code"]?.toString() ?: "", (data["bits"] as? Number)?.toInt() ?: data["bits"]?.toString()?.toIntOrNull() ?: 0,
            h.hz, counter != null && counter > 0 && presses.any { it.counter == counter })
        presses.add(p)
        while (presses.size > 200) presses.removeAt(0)
        fobs[h.key] = Fob(h.key, h.model, prev?.make ?: makeOf(h.model), prev?.id ?: data["id"]?.let { fmtValue(it) }.orEmpty(), presses,
            prev?.first ?: h.lastSeen, h.lastSeen, LinkedHashMap(data))
        _lastPress.value = p.btn to ((_lastPress.value?.second ?: 0) + 1)
        publish()
    }

    @Synchronized fun clear() { fobs.clear(); _lastPress.value = null; publish() }

    private fun publish() { _list.value = fobs.values.sortedByDescending { it.last } }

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
}
