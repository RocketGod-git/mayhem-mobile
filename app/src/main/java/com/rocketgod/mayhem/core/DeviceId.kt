package com.rocketgod.mayhem.core

import android.content.Context
import java.io.BufferedInputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Device identification: the maker behind a Bluetooth company ID or service, and the "notable" devices worth calling
 * out (surveillance and ALPR cameras, body cams, drones, attack tools, trackers, intercept gear), from the one shared
 * table devid.txt (assets/devid.txt.gz). That file is generated in the tests repo from the Bluetooth SIG assigned
 * numbers and the IEEE registries, with the notable rules ported from Wardrive Go; its format is described there.
 *
 * [DeviceId.match] takes what a radio heard (a name or SSID, a MAC, a Bluetooth company ID, service UUIDs, the Apple
 * Continuity type) and returns the first rule that fits, in this order: the name rules, the exact MACs, the MAC
 * prefixes (with the emergency-services upgrade of a cellular router), the company ID, the services, the 128-bit
 * services, Apple Find My. Each hit says why (reason) and from what (source).
 *
 * Twin ports: web/src/devid.ts and core/DeviceId.swift, same names, same order.
 */
enum class DevCat(val label: String, val noun: String, val colorArgb: Long, val priority: Int, val quiet: Boolean, val alert: Boolean) {
    FORENSIC("INTERCEPT", "intercept gear", 0xFFD81B60, 100, false, true),
    SURVEILLANCE("SURVEILLANCE", "camera", 0xFFFF3B3B, 96, false, true),
    SPYCAM("SPY CAM", "camera", 0xFFFF2A2A, 94, false, true),
    GUNSHOT("GUNSHOT SENSOR", "gunshot sensor", 0xFFFF5252, 92, false, true),
    TRAFFIC("ALPR CAM", "ALPR camera", 0xFFFFB300, 90, false, true),
    BODYCAM("BODY CAM", "body cam", 0xFFFF6A00, 88, false, true),
    POLICERADAR("POLICE RADAR", "radar", 0xFF2979FF, 86, false, true),
    LIGHTBAR("LIGHTBAR", "lightbar", 0xFF448AFF, 84, false, true),
    EMERGENCYVEH("EMERGENCY", "emergency services router", 0xFF5C9DFF, 82, false, true),
    RFTOOL("RF TOOL", "RF tool", 0xFFFF4081, 80, false, true),
    HACKTOOL("HACK TOOL", "", 0xFFF50057, 78, false, true),
    FLIPPER("FLIPPER", "", 0xFFFF7BE0, 76, false, true),
    TRACKER("TRACKER", "tracker", 0xFFFFD23B, 74, false, true),
    DRONE("DRONE", "drone", 0xFF16E0FF, 70, false, true),
    GLASSES("SMART GLASSES", "glasses", 0xFFB56BFF, 68, false, true),
    ACTIONCAM("ACTION CAM", "camera", 0xFF37E36B, 60, false, true),
    POLICE("TWO-WAY RADIO", "radio", 0xFF90A4AE, 56, false, true),
    MEDICAL("MEDICAL", "medical device", 0xFF2ECC71, 52, false, true),
    RETAIL("RETAIL BEACON", "beacon", 0xFFFFCA28, 46, false, true),
    MESH("MESH RADIO", "mesh radio", 0xFF7CFFB2, 40, false, true),
    CCTV("CCTV", "CCTV camera", 0xFFD4E157, 34, false, false),
    FLEET("FLEET", "fleet device", 0xFFFF9E80, 30, false, false),
    HOMECAM("HOME CAM", "home camera", 0xFF7C93A6, 20, true, false),
    HEALTH("HEALTH", "", 0xFF43A047, 10, true, false);

    companion object {
        /** Every category, strongest first. */
        val ORDER: List<DevCat> = entries.sortedByDescending { it.priority }
        fun of(name: String): DevCat? = entries.firstOrNull { it.name == name }
    }
}

/**
 * A notable device: [kind] is a per-brand device noun that replaces the category's ("" = the category's); [readable]
 * what to call it ("Flock camera"); [reason] why it was flagged ("MAC block registered to Flock Safety"); [source] what
 * it was flagged from ("IEEE OUI b4:1e:52", "SIG company 0x09C8", "name \"Flock-1A2B\"").
 */
data class DevHit(val brand: String, val cat: DevCat, val kind: String, val readable: String, val reason: String, val source: String)

object DeviceId {
    private open class Rule(val cat: DevCat, val brand: String, val kind: String, val note: String)
    private class Prefix(val registry: String, cat: DevCat, brand: String, kind: String, note: String) : Rule(cat, brand, kind, note)
    private class LongRule(val ble: Boolean, cat: DevCat, brand: String, kind: String, note: String) : Rule(cat, brand, kind, note)
    private class NameRule(val op: String, val pat: String, val re: Regex?, val ble: Boolean, val stop: Boolean,
                           cat: DevCat, brand: String, kind: String, note: String) : Rule(cat, brand, kind, note)

    private class Tables {
        val companies = HashMap<Int, String>(5000)
        val members = HashMap<Int, String>(1000)
        val prefixes = HashMap<String, Prefix>()
        val exact = HashMap<String, Rule>()
        val idCompany = HashMap<Int, Rule>()
        val idService = HashMap<Int, Rule>()
        val long = HashMap<String, LongRule>()
        val nameRules = ArrayList<NameRule>()
        val logitech = HashSet<String>()
    }
    @Volatile private var t = Tables()

    private val _ready = MutableStateFlow(false)
    /** True once the table is in (the cards redraw with makers and flags). */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    /** Reads devid.txt. Safe to call again (the tables are replaced). */
    fun parse(text: String) {
        val n = Tables()
        for (raw in text.split('\n')) {
            val line = raw.removeSuffix("\r")
            if (line.isEmpty() || line[0] == '#') continue
            val f = line.split('\t')
            fun g(i: Int) = f.getOrElse(i) { "" }
            // a category this build does not know (from a newer table) is skipped rather than shown wrong
            fun cat(i: Int) = DevCat.of(g(i))
            when (f[0]) {
                "C" -> g(1).toIntOrNull(16)?.let { n.companies[it] = g(2) }
                "U" -> g(1).toIntOrNull(16)?.let { n.members[it] = g(2) }
                "O" -> cat(3)?.let { n.prefixes[g(1).lowercase(Locale.ROOT)] = Prefix(g(2), it, g(4), g(5), g(6)) }
                "M" -> cat(2)?.let { n.exact[g(1).lowercase(Locale.ROOT)] = Rule(it, g(3), g(4), g(5)) }
                "I" -> cat(3)?.let { c ->
                    val v = g(1).toIntOrNull(16) ?: return@let
                    (if (g(2) == "service") n.idService else n.idCompany)[v] = Rule(c, g(4), g(5), g(6))
                }
                "G" -> cat(3)?.let { n.long[g(1).lowercase(Locale.ROOT)] = LongRule(g(2) == "ble", it, g(4), g(5), g(6)) }
                "N" -> {
                    val stop = g(4) == "-"
                    val c = if (stop) DevCat.SURVEILLANCE else cat(4) ?: continue
                    val re = if (g(1) == "re") runCatching { Regex(g(2)) }.getOrNull() ?: continue else null
                    n.nameRules.add(NameRule(g(1), g(2), re, g(3) == "ble", stop, c, g(5), g(6), g(7)))
                }
                "L" -> n.logitech.add(g(1).lowercase(Locale.ROOT))
            }
        }
        t = n
        _ready.value = true
    }

    /** Parses the table from a stream, gzipped or not. */
    fun parse(raw: InputStream) {
        val b = if (raw.markSupported()) raw else BufferedInputStream(raw)
        b.mark(2)
        val gz = b.read() == 0x1f && b.read() == 0x8b
        b.reset()
        parse((if (gz) GZIPInputStream(b, 1 shl 16) else b).bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    @Volatile private var loading = false
    /** Reads assets/devid.txt.gz once, off the caller's thread. */
    fun load(c: Context) {
        if (loading) return
        loading = true
        val ctx = c.applicationContext
        kotlin.concurrent.thread(isDaemon = true, name = "devid") {
            for (name in listOf("devid.txt", "devid.txt.gz")) {
                val raw = runCatching { BufferedInputStream(ctx.assets.open(name), 1 shl 16) }.getOrNull() ?: continue
                runCatching { raw.use { parse(it) } }
                break
            }
        }
    }

    /** The Bluetooth SIG company identifier's registered name ("" when unknown). */
    fun sigCompany(id: Int): String = t.companies[id] ?: ""
    /** The Bluetooth SIG member service UUID's registered owner ("" when unknown). */
    fun sigService(uuid: Int): String = t.members[uuid] ?: ""

    private fun hex4(v: Int) = "%04X".format(Locale.ROOT, v and 0xFFFF)
    /** "b41e52" -> "b4:1e:52", "70b3d571f" -> "70:b3:d5:71:f". */
    private fun colons(h: String) = h.chunked(2).joinToString(":")
    private val HEX_ONLY = Regex("^[0-9a-f]+$")
    /** The 16-bit value of a service UUID: a short "fd5f" / "0xFD5F", or a 128-bit one on the Bluetooth base UUID only. */
    fun shortUuid(u: String): Int? {
        val s = u.trim().lowercase(Locale.ROOT)
        if (s.endsWith("-0000-1000-8000-00805f9b34fb") && s.length >= 8) return s.substring(4, 8).toIntOrNull(16)
        if (s.length <= 6) { val x = s.removePrefix("0x"); return if (HEX_ONLY.matches(x)) x.toIntOrNull(16) else null }
        return null
    }

    /** The brand and the device noun, without saying a word twice: "Flock" + "camera" is "Flock camera", "Hidden camera"
     *  + "camera" stays "Hidden camera", "Evil Crow RF" + "RF tool" is "Evil Crow RF tool". */
    fun readableOf(brand: String, noun: String): String {
        if (noun.isEmpty() || brand.lowercase(Locale.ROOT).contains(noun.lowercase(Locale.ROOT))) return brand
        val last = brand.split(' ').last().lowercase(Locale.ROOT)
        val words = noun.split(' ')
        return if (words[0].lowercase(Locale.ROOT) == last) "$brand ${words.drop(1).joinToString(" ")}".trim() else "$brand $noun"
    }

    private fun hit(r: Rule, reason: String, source: String, kind: String = r.kind, cat: DevCat = r.cat) =
        DevHit(r.brand, cat, kind, readableOf(r.brand, kind.ifEmpty { cat.noun }), reason, source)

    private val SSID_SPLIT = Regex("[^a-z0-9]+|(?<=[a-z])(?=[0-9])|(?<=[0-9])(?=[a-z])")
    private val FIRE_EXACT = setOf("engine", "ladder", "battalion", "hazmat", "brush", "tanker", "vfd")
    private val POLICE_HAS = listOf("police", "sheriff", "trooper", "patrol", "marshal", "statepolice", "constable")
    private val POLICE_EXACT = setOf("swat", "deputy", "dps")
    private val EMS_HAS = listOf("ambulance", "medic", "rescue", "acadian")
    private val EMS_EXACT = setOf("ems", "emt", "amr", "medevac", "medflight", "lifeflight", "falck")
    /**
     * The emergency service a cellular router's SSID names ("fire", "police", "EMS"), or null. The SSID is split into
     * alphanumeric tokens (on other characters and on letter/digit boundaries, so "LAPD12" is lapd, 12). Fire wins over
     * police over EMS. Only ever asked of a Cradlepoint or Sierra Wireless router.
     */
    fun emergencyServiceOf(ssid: String?): String? {
        val s = ssid?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (s.isEmpty()) return null
        val toks = s.split(SSID_SPLIT).filter { it.isNotEmpty() }
        if (toks.isEmpty()) return null
        fun agency(t: String, suf: String) = t == suf || (t.length in 3..5 && t.endsWith(suf) && t.all { it in 'a'..'z' })
        if (toks.any { (it.contains("fire") && !it.contains("firewall")) || it == "cdf" || it == "ocfa" || agency(it, "fd") || it in FIRE_EXACT }) return "fire"
        if (toks.any { t -> POLICE_HAS.any { t.contains(it) } || t == "chp" || agency(t, "pd") || t in POLICE_EXACT }) return "police"
        if (toks.any { t -> EMS_HAS.any { t.contains(it) } || t in EMS_EXACT }) return "EMS"
        return null
    }

    private fun hexOf(mac: String?) = mac.orEmpty().filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }.lowercase(Locale.ROOT)

    /** A device carrying one of Flock Raven's custom services that is plainly something else: a Logitech MAC block or a
     *  Mevo name (Logitech's Mevo cameras use one). A real Raven is neither. */
    fun isRavenImposter(name: String?, mac: String?): Boolean {
        if (name.orEmpty().lowercase(Locale.ROOT).contains("mevo")) return true
        val h = hexOf(mac)
        return h.length >= 6 && h.substring(0, 6) in t.logitech
    }
    private const val RAVEN = "Flock Raven"

    private fun nameMatches(r: NameRule, l: String): Boolean = when (r.op) {
        "re" -> r.re?.containsMatchIn(l) == true
        "eq" -> l == r.pat
        "pre" -> l.startsWith(r.pat)
        "has" -> l.contains(r.pat)
        else -> false
    }

    /**
     * The notable identity of a device, or null. [name]: its advertised name or SSID; [mac]: its address (ignored when
     * locally administered); [companyId]: the Bluetooth manufacturer-data company ID; [uuids]: its service UUIDs ("fd5f",
     * "0xFD5F" or 128-bit); [appleType]: the first Apple Continuity type byte; [ble]: heard over Bluetooth (some name
     * rules and the Meshtastic service count only there). First match wins, in Wardrive Go's order.
     */
    fun match(name: String?, mac: String?, companyId: Int?, uuids: List<String> = emptyList(), appleType: Int? = null, ble: Boolean = false): DevHit? {
        val tb = t
        val shown = name.orEmpty().trim()
        val l = shown.lowercase(Locale.ROOT)
        if (l.isNotEmpty()) for (r in tb.nameRules) {
            if (r.ble && !ble) continue
            if (!nameMatches(r, l)) continue
            if (r.stop) return null
            return hit(r, r.note, "name \"$shown\"")
        }
        val h = hexOf(mac)
        if (h.length == 12 && (h.substring(0, 2).toInt(16) and 2) == 0) {
            tb.exact[h]?.let { return hit(it, it.note, "MAC ${colons(h)}") }
            for (n in intArrayOf(6, 7, 9)) {
                val p = tb.prefixes[h.substring(0, n)] ?: continue
                val src = "IEEE ${if (p.registry == "MA-L") "OUI" else p.registry} ${colons(h.substring(0, n))}"
                // a cellular router whose SSID names an emergency service is that service's router; a plain Cradlepoint is
                // everywhere and says nothing about who runs it, so it is not notable (and no other rule applies to it)
                if (p.cat == DevCat.FLEET && p.kind == "cellular router") {
                    val svc = emergencyServiceOf(name)
                    if (svc != null) {
                        val word = if (svc == "fire") "fire department" else svc
                        return hit(p, "${p.brand} router whose network name says $word", "$src + name \"$shown\"", "$word router", DevCat.EMERGENCYVEH)
                    }
                    if (p.brand == "Cradlepoint") return null
                }
                return hit(p, "MAC block registered to ${p.note}", src)
            }
        }
        if (companyId != null && companyId >= 0) {
            val r = tb.idCompany[companyId]
            if (r != null && !(r.brand == RAVEN && isRavenImposter(name, mac))) return hit(r, "Bluetooth ${r.note}", "SIG company 0x${hex4(companyId)}")
        }
        for (u in uuids) {
            val v = shortUuid(u) ?: continue
            val r = tb.idService[v] ?: continue
            if (r.brand == RAVEN && isRavenImposter(name, mac)) continue
            val sig = v in 0x1800..0x18FF || v >= 0xFC00
            return hit(r, "Bluetooth ${r.note}", "${if (sig) "SIG service" else "service"} 0x${hex4(v)}")
        }
        for (u in uuids) {
            val k = u.trim().lowercase(Locale.ROOT)
            val r = tb.long[k] ?: continue
            if (ble || !r.ble) return hit(r, r.note, "service $k")
        }
        if (appleType == 0x12) return hit(Rule(DevCat.TRACKER, "Apple Find My", "", ""), "Apple Find My beacon away from its owner", "Apple type 0x12")
        return null
    }
}
