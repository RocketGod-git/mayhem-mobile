package com.rocketgod.mayhem.core.r433

import com.rocketgod.mayhem.core.SdrEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Calendar
import kotlin.math.roundToInt

/** The Devices app: one receiver, the band walk, and how readings are put into words. Twin of the web app's renderR433. */
object Devices {
    /**
     * 433.92 first because most of the protocol set lives there; the four American frequencies are listed separately
     * because they are spread over fourteen megahertz, wider than one span, so hearing all of them means visiting each.
     */
    val BANDS = listOf("433.92" to 433_920_000L, "315.00" to 315_000_000L, "345.00" to 345_000_000L, "310.00" to 310_000_000L,
        "318.00" to 318_000_000L, "303.875" to 303_875_000L, "868.30" to 868_300_000L, "912.60" to 912_600_000L, "915.00" to 915_000_000L,
        // Z-Wave: tuned 420 and 400 kHz below its channels (908.42, 916.00) so neither sits on the radio's DC spike
        "908.00 · Z-WAVE" to 908_000_000L, "915.60 · Z-WAVE" to 915_600_000L)
    /** Most of these sensors report every thirty to sixty seconds. */
    const val DWELL_MS = 20_000L

    val proc = R433Processor()
    val protocols: List<R433Protocol> by lazy { protocolList() }
    /** The protocols rtl_433 ships switched off for having no checksum: nothing in such a frame proves the reading. */
    val doubtful: Set<Int> by lazy { protocols.filter { it.doubtful }.map { it.num }.toSet() }

    private val _band = MutableStateFlow(0)
    val band: StateFlow<Int> = _band.asStateFlow()
    private val _hop = MutableStateFlow(false)
    val hop: StateFlow<Boolean> = _hop.asStateFlow()

    /**
     * Always open on 433.92, whatever the last visit left: that band carries most of the protocol set. Opened from
     * Spectrum, it opens on the frequency Spectrum handed over instead.
     */
    fun open() {
        val hz = com.rocketgod.mayhem.core.Apps.takeHandoff() ?: BANDS[0].second
        _band.value = BANDS.indexOfFirst { it.second == hz }.coerceAtLeast(0)
        proc.centerOf = { SdrEngine.freqHz.value }
        SdrEngine.configure(SdrEngine.Mode.NONE, hz, SdrEngine.IQ_RATE, 32, 40, true, proc)
    }

    fun pickBand(i: Int) { _band.value = i; SdrEngine.tune(BANDS[i].second) }
    fun pickFreq(hz: Long) { BANDS.indexOfFirst { it.second == hz }.takeIf { it >= 0 }?.let { _band.value = it }; SdrEngine.tune(hz) }
    fun nextBand() = pickBand((_band.value + 1) % BANDS.size)
    fun setHop(on: Boolean) { _hop.value = on }

    /** The fields that make the one-line summary, in the order a person would read them. */
    private val SUMMARY = listOf("temperature_C", "temperature_F", "humidity", "pressure_hPa", "pressure_PSI", "pressure_kPa", "moisture",
        "rain_mm", "rain_in", "wind_avg_km_h", "wind_avg_mi_h", "wind_avg_m_s", "leak_detected", "strike_count", "pm2_5_ug_m3", "light_lux")
    /** Bookkeeping the summary line does not need; it is all still shown under the row. */
    private val HIDDEN = setOf("model", "id", "channel", "subtype", "type", "mic", "exception", "message_type", "sequence_num", "unknown1",
        "family", "raw", "raw_msg", "protocol", "code")
    /** Fields too long for the wrapped list; each gets its own line. */
    val LONG = setOf("raw", "raw_msg", "code", "summary", "DifferentialConsumptionIntervals")

    /** How a field is explained when it is not self-evident; tapping the field on a device row shows it. */
    val MEANING = mapOf(
        "raw" to "the frame exactly as it arrived, in the usual hex notation for sensor test codes",
        "raw_msg" to "the decoded bytes, kept because this family still has bits nobody has explained",
        "protocol" to "the number of the decoder that read it",
        "mic" to "which error check the reading passed",
        "exception" to "a bit was set that should not have been; the reading may still be right",
        "battery_mV" to "battery voltage as the sensor measures it",
        "ad_raw" to "the sensor's own reading before it was turned into a percentage",
        "storm_dist" to "the detector's estimate of how far off the leading edge of the storm is",
        "strike_count" to "a running total since the batteries went in, not a rate",
        "rfi" to "broadband interference, which stops the detector hearing strikes at all",
        "consumption_data" to "a meter register reading, not a unit of energy — the multiplier is the utility's",
        "DifferentialConsumptionIntervals" to "consumption in each recent interval, oldest first",
        "tristate" to "the solder links or switches inside the remote: 0 low, 1 high, Z floating",
        "counter" to "advances every button press, which is what stops a recording being replayed",
        "learn" to "the device is being taught to a receiver rather than reporting",
        "heartbeat" to "a periodic check-in, not an event",
    )

    /** One field of a reading, in the units picked in Settings ([DevicesFmt], shared with the card's big line). */
    fun value(k: String, v: Any?): String = DevicesFmt.r433Value(k, v)

    /** The two or three readings that say what a device is doing. */
    fun summary(d: R433Data): String {
        val parts = ArrayList<String>()
        for (k in SUMMARY) { if (!d.containsKey(k)) continue; parts.add(value(k, d[k])); if (parts.size == 3) break }
        if (parts.isEmpty()) for ((k, v) in d) { if (k in HIDDEN || parts.size == 3) continue; parts.add("${k.replace('_', ' ')} ${value(k, v)}") }
        return parts.joinToString(" · ")
    }

    /** `14:23:07`: what someone comparing a reading against the doorbell they just pressed wants to see. */
    fun clock(t: Long): String {
        val c = Calendar.getInstance().apply { timeInMillis = t }
        return "%02d:%02d:%02d".format(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND))
    }

    fun spanLabel(hz: Int) = if (hz >= 1_000_000) "${fmtValue(hz / 1e6)} MHz" else "${(hz / 1e3).roundToInt()} kHz"

    /** What a card calls a thing heard. */
    enum class Kind(val label: String, val group: Filter) {
        CAR_KEY("CAR KEY", Filter.KEY), REMOTE("REMOTE", Filter.REMOTE), TIRE("TIRE SENSOR", Filter.SENSOR), WEATHER("WEATHER", Filter.SENSOR),
        SECURITY("SECURITY", Filter.SENSOR), METER("METER", Filter.SENSOR), SENSOR("SENSOR", Filter.SENSOR), ZWAVE("Z-WAVE", Filter.SENSOR),
        /** The Silver Spring utility mesh: one card for every node heard. */
        METER_MESH("METER MESH", Filter.SENSOR),
        /** A DMR two-way radio system: under ALL only, since it is neither a key, a remote nor a sensor. */
        RADIO("RADIO", Filter.ALL),
    }
    /** The filter row over the cards. */
    enum class Filter(val label: String) { ALL("ALL"), KEY("KEYS"), REMOTE("REMOTES"), SENSOR("SENSORS") }

    private val TIRE = Regex("tpms|tire|tyre")
    private val WEATHERISH = Regex("weather|thermo|temperature|humidity|rain|wind|lightning|hygro|soil|pool|bbq|meat|grill")
    private val SECURITYISH = Regex("door|window|motion|pir|smoke|alarm|security|leak|water|glass|siren|contact")
    private val METERISH = Regex("meter|energy|power|gas|current|consumption|ert")
    private val REMOTEISH = Regex("remote|switch|button|doorbell|bell|keyfob|key fob|gate|garage|blind|shutter|outlet|plug|dimmer")

    /** What a card calls the thing, from who decoded it and what its protocol says it is. */
    fun kind(h: HeardDevice): Kind {
        when (h.family) { "key" -> return Kind.CAR_KEY; "remote" -> return Kind.REMOTE; "weather" -> return Kind.WEATHER; "zwave" -> return Kind.ZWAVE; "ssn" -> return Kind.METER_MESH; "radio" -> return Kind.RADIO }
        val t = "${h.model} ${h.what} ${h.data["type"]?.let { fmtValue(it) } ?: ""}".lowercase()
        return when {
            TIRE.containsMatchIn(t) -> Kind.TIRE
            WEATHERISH.containsMatchIn(t) -> Kind.WEATHER
            SECURITYISH.containsMatchIn(t) -> Kind.SECURITY
            METERISH.containsMatchIn(t) -> Kind.METER
            REMOTEISH.containsMatchIn(t) -> Kind.REMOTE
            else -> Kind.SENSOR
        }
    }

    fun shows(f: Filter, h: HeardDevice) = f == Filter.ALL || kind(h).group == f

    /** How long a device counts as live: a key or remote is a press, a sensor reports every half minute or so. */
    fun liveMs(k: Kind): Long = if (k == Kind.CAR_KEY || k == Kind.REMOTE) 15_000L else 120_000L

    fun ago(ms: Long): String {
        val s = maxOf(0L, (ms / 1000.0).roundToInt().toLong())
        return if (s < 60) "${s}s ago" else if (s < 3600) "${s / 60}m ago" else "${s / 3600}h ${s / 60 % 60}m ago"
    }

    fun mhz(hz: Long) = "%.3f MHz".format(java.util.Locale.US, hz / 1e6)

    /** The big line on a card, and the small one under it: what this thing just said, in the fewest words. */
    fun headline(h: HeardDevice, k: Kind = kind(h)): Pair<String, String> {
        val v = h.data
        if (k == Kind.ZWAVE) { val n = (v["nodes"] as? List<*>)?.size ?: 0; return "$n node${if (n == 1) "" else "s"}" to "${v["from"]} → ${v["to"]} ${v["said"]}" }
        if (k == Kind.METER_MESH) return ssnHeadline(v)
        if (k == Kind.RADIO) return "CC ${fmtValue(v["color_code"])}" to "${fmtValue(v["burst"])} from ${fmtValue(v["from"])}"
        if (k == Kind.CAR_KEY || k == Kind.REMOTE) {
            val big = (v["button"] ?: v["btn"] ?: v["cmd"] ?: v["state"])?.let { fmtValue(it) } ?: "PRESS"
            return big to (v["counter"]?.let { "counter ${fmtValue(it)}" } ?: v["hop"]?.let { "code ${fmtValue(it).take(8)}" } ?: "")
        }
        // a tire or weather sensor: the same helpers write its detail, so the card and the detail agree on the units
        DevicesFmt.r433Measure(v, k == Kind.TIRE)?.let { return it }
        val sum = summary(v).split(" · ")
        return sum[0].ifEmpty { k.label } to sum.drop(1).joinToString(" · ")
    }

    /** One line per reading, for the history in the detail panel. */
    fun historyLine(h: HeardDevice, data: R433Data): String {
        if (h.family == "ssn") return ssnHistLine(data)
        if (h.family == "zwave") return "${data["from"]} → ${data["to"]} ${data["said"]} · ${"%.1f".format(java.util.Locale.US, (data["snr"] as? Number)?.toDouble() ?: 0.0)} dB · ${data["raw"]}"
        val (a, b) = headline(h.copy(data = data))
        return listOf(a, b).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { summary(data) }
    }

    /** The Silver Spring mesh card's two lines: how many nodes, then the collectors and the last frame. */
    fun ssnHeadline(v: R433Data): Pair<String, String> {
        val n = (v["nodes"] as? List<*>)?.size ?: 0; val c = (v["collectors"] as? List<*>)?.size ?: 0
        return "$n node${if (n == 1) "" else "s"}" to "$c collector${if (c == 1) "" else "s"} · ${ssnHistLine(v)}"
    }
    /** One frame in a few words: what it was, from whom to whom. */
    fun ssnHistLine(v: R433Data): String {
        val from = v["from"]?.toString().orEmpty(); val to = v["to"]?.toString().orEmpty()
        val ends = if (from.isNotEmpty() && to.isNotEmpty()) "$from → $to" else if (from.isNotEmpty()) "from $from" else if (to.isNotEmpty()) "to $to" else ""
        val mhz = (v["mhz"] as? Number)?.toDouble() ?: 0.0
        return listOf(v["kind"]?.toString().orEmpty(), ends, v["level_dBm"]?.let { "${fmtValue(it)} dBm" } ?: "",
            if (mhz > 0) "%.1f MHz".format(java.util.Locale.US, mhz) else "").filter { it.isNotEmpty() }.joinToString(" · ")
    }
    fun ssnChannelsText(c: Any?): String {
        val ch = (c as? List<*>).orEmpty().filterIsInstance<Int>()
        if (ch.isEmpty()) return ""
        val lo = 902.3 + 0.3 * ch.first(); val hi = 902.3 + 0.3 * ch.last()
        return "${ch.size} channel${if (ch.size == 1) "" else "s"} · ${"%.1f".format(java.util.Locale.US, lo)}${if (ch.size > 1) "-" + "%.1f".format(java.util.Locale.US, hi) else ""} MHz"
    }
    /** The rest of the mesh card's detail: every node, who talks to whom, the last frame. Label, value, meaning. */
    fun ssnDetailFields(h: HeardDevice): List<Triple<String, String, String>> {
        val v = h.data
        val nodes = (v["nodes"] as? List<*>).orEmpty().filterIsInstance<SsnNode>()
        val links = (v["links"] as? List<*>).orEmpty().filterIsInstance<SsnLink>()
        val kinds = (v["kinds"] as? Map<*, *>).orEmpty()
        val f = ArrayList<Triple<String, String, String>>()
        f.add(Triple("NETWORK", "Silver Spring Networks utility mesh · OUI 00:13:50 · 100 kb/s 2-FSK · 300 kHz channels", "addresses are shown without the 001350 every one of them starts with"))
        f.add(Triple("FRAMES", "${v["frames"]} · ${kinds.entries.joinToString(" · ") { "${it.key} ${it.value}" }}", "REQUEST, CLEAR, DATA and ACK make one exchange; ROUTES is a node\u2019s route advert"))
        f.add(Triple("CHANNELS", ssnChannelsText(v["channels"]), ""))
        for (n in nodes) {
            val parts = arrayListOf(if (n.role == "COLLECTOR") "collector" else if (n.role == "RELAY") "relays for ${n.carries}" else "", "family ${n.family}",
                if (n.sent != 0 || n.got != 0) "sent ${n.sent} · received ${n.got}" else "")
            for (r in n.routes) parts.add("${r.hops} hop${if (r.hops == 1) "" else "s"} to ${ssnShort(r.collector)} via ${ssnShort(r.via)}")
            parts.add(if (n.lastSeen != 0L) "last ${clock(n.lastSeen)}" else "only named in routes, not heard itself")
            f.add(Triple("${n.role} ${ssnShort(n.eui)}", parts.filter { it.isNotEmpty() }.joinToString(" · "), ""))
        }
        for (l in links.take(40)) f.add(Triple("${ssnShort(l.from)} → ${ssnShort(l.to)}", "${l.frames} frame${if (l.frames == 1) "" else "s"} · last ${l.last}", "frames with both addresses"))
        if (links.size > 40) f.add(Triple("MORE LINKS", "${links.size - 40} more", ""))
        f.add(Triple("LAST FRAME", ssnHistLine(v), ""))
        f.add(Triple("RAW", "${v["raw"]}", "the last frame\u2019s payload after descrambling, its CRC-32 checked and left off"))
        f.add(Triple("DECODER", "Silver Spring mesh, our own decoder from recordings, kept only when the CRC-32 checks", ""))
        f.add(Triple("HEARD", "${h.count} frame${if (h.count == 1) "" else "s"} · first ${clock(h.firstSeen)} · last ${clock(h.lastSeen)}", ""))
        return f
    }

    private val ZW_RATE = mapOf("R1" to "R1 9.6 kb/s", "R2" to "R2 40 kb/s", "R3" to "R3 100 kb/s")
    /** Seconds as the poll interval reads best. */
    private fun zwEvery(s: Double) = if (s < 120) "%.1f s".format(java.util.Locale.US, s) else "%.1f min".format(java.util.Locale.US, s / 60)

    /** One Z-Wave network: its nodes, who talks to whom, the last frame raw, and every frame heard. Label, value, meaning. */
    fun zwDetailFields(h: HeardDevice): List<Triple<String, String, String>> {
        val v = h.data
        val nodes = (v["nodes"] as? List<*>).orEmpty().filterIsInstance<ZwNode>()
        val links = (v["links"] as? List<*>).orEmpty().filterIsInstance<ZwLink>()
        val f = ArrayList<Triple<String, String, String>>()
        f.add(Triple("HOME ID", "${v["id"]}", "the network ID every node in it shares"))
        for (n in nodes) {
            val parts = arrayListOf((n.rates.ifEmpty { listOf(n.rate) }).joinToString(", ") { r -> "${ZW_RATE[r] ?: r} · ${"%.2f".format(java.util.Locale.US, zwRateMhz(r, (v["channels"] as? List<*>).orEmpty().filterIsInstance<Double>()))} MHz" },
                n.snr?.let { "SNR %.1f dB".format(java.util.Locale.US, it) } ?: "only heard being polled", "last ${clock(n.lastSeen)}")
            n.poll?.let { parts.add("polled every ${zwEvery(it)}") }
            if (n.last.isNotEmpty()) parts.add(n.last)
            f.add(Triple(if (n.controller) "CONTROLLER ${n.id}" else "NODE ${n.id}", parts.joinToString(" · "), if (n.controller) "the node that polls and commands the others" else ""))
        }
        for (l in links) f.add(Triple("${l.from} → ${l.to}", "${l.frames} frame${if (l.frames == 1) "" else "s"} · last ${l.last}", "frames from one node to another"))
        val snr = (v["snr"] as? Number)?.toDouble() ?: 0.0
        f.add(Triple("LAST FRAME", "${v["from"]} → ${v["to"]} ${v["said"]} · SNR ${"%.1f".format(java.util.Locale.US, snr)} dB", ""))
        f.add(Triple("RAW", "${v["raw"]}", "the frame as it arrived, home ID first, its check last"))
        f.add(Triple("MODULATION", "FSK, ${ZW_RATE["${v["rate"]}"] ?: v["rate"]}${if (v["rate"] == "R1") " Manchester" else " NRZ"}", ""))
        f.add(Triple("DECODER", "Z-Wave, ITU-T G.9959, kept only when the frame check passes", ""))
        f.add(Triple("HEARD", "${h.count} frame${if (h.count == 1) "" else "s"} · first ${clock(h.firstSeen)} · last ${clock(h.lastSeen)}", ""))
        return f
    }
}
