package com.rocketgod.mayhem.core.wlan

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The 2.4 GHz census: every Wi-Fi network, Wi-Fi client and 802.15.4 network and node heard, built from decoded
 * frames (port of web/src/dsp/wlan/model.ts; the same model runs in WlanModel.swift). Encrypted payloads are counted
 * and named, never read. Frames come in from two threads (Wi-Fi on the DSP thread, 802.15.4 on its own), so every
 * method holds the model's lock; the screen reads [snapshot] copies.
 */

/** Wi-Fi channel number of a center frequency: 2.4 GHz (1..14) or 5 GHz (32..177), else 0. */
fun wifiChannel(hz: Double): Int {
    val mhz = Math.round(hz / 1e6).toInt()
    if (mhz == 2484) return 14
    if (mhz in 2412..2472) {
        if ((mhz - 2407) % 5 != 0) return 0
        val c = (mhz - 2407) / 5
        return if (c in 1..13) c else 0
    }
    // 5 GHz: channel = (center - 5000) / 5 (ch 36 = 5180, ch 165 = 5825)
    if (mhz in 5160..5885) return if ((mhz - 5000) % 5 == 0) (mhz - 5000) / 5 else 0
    return 0
}
/** Center frequency of a Wi-Fi channel: 2.4 GHz for 1..14, 5 GHz for 32 and up. */
fun wifiCenter(ch: Int): Double = if (ch == 14) 2484e6 else if (ch <= 14) (2407 + 5 * ch) * 1e6 else (5000 + 5 * ch) * 1e6
fun zbCenter(ch: Int): Double = (2405 + 5 * (ch - 11)) * 1e6

data class WifiWps(
    var manufacturer: String? = null, var model: String? = null, var modelNo: String? = null, var serial: String? = null,
    var deviceName: String? = null, var deviceType: String? = null, var configured: Boolean? = null,
)

data class WifiNet(
    val bssid: String,
    /** "" = hidden */
    var ssid: String,
    /** the channel the beacon says (DS Parameter Set), or the one it was heard on */
    var ch: Int,
    var security: String = "",
    var gen: String = "",
    var rates: List<Double> = emptyList(),
    var country: String = "",
    val vendorIes: MutableList<String> = ArrayList(),
    var wps: WifiWps? = null,
    var beaconTu: Int = 0,
    var beacons: Int = 0,
    var probeResps: Int = 0,
    /** data frames to or from it, and how many were encrypted */
    var data: Int = 0,
    var dataProtected: Int = 0,
    val clients: MutableList<String> = ArrayList(),
    /** latest SNR, dB */
    var snr: Double,
    var phy: String,
    val first: Long,
    var last: Long,
    val random: Boolean,
) {
    fun snap() = copy(rates = rates.toList(), vendorIes = vendorIes.toMutableList(), clients = clients.toMutableList(), wps = wps?.copy())
}

data class WifiClient(
    val mac: String,
    val random: Boolean,
    /** SSIDs it probed for ("" = any network) */
    val probes: MutableList<String> = ArrayList(),
    var probeCount: Int = 0,
    /** the BSSID it talks to, when seen in data or association frames */
    var bssid: String = "",
    val frames: MutableMap<String, Int> = LinkedHashMap(),
    var dataProtected: Int = 0,
    var snr: Double,
    var ch: Int,
    val first: Long,
    var last: Long,
) {
    fun snap() = copy(probes = probes.toMutableList(), frames = LinkedHashMap(frames))
}

data class ZbNode(
    /** the PAN's key ("ch/pan") */
    val panKey: String,
    /** short address (4 hex) or extended (16 hex) */
    val addr: String,
    val pan: Int,
    val frames: MutableMap<String, Int> = LinkedHashMap(),
    var secured: Int = 0,
    var snr: Double,
    val first: Long,
    var last: Long,
    /** a coordinator (sends beacons) */
    var coordinator: Boolean = false,
) {
    fun snap() = copy(frames = LinkedHashMap(frames))
}

data class ZbPan(
    /** "ch/pan" */
    val key: String,
    val ch: Int,
    val pan: Int,
    /** Zigbee / Thread / 6LoWPAN / non-standard MAC... */
    var stack: String = "",
    var frames: Int = 0,
    var secured: Int = 0,
    val types: MutableMap<String, Int> = LinkedHashMap(),
    val nodes: MutableList<String> = ArrayList(),
    var snr: Double,
    val first: Long,
    var last: Long,
    /** the payload bytes of the latest frame, hex (only for frames without MAC security) */
    var sample: String = "",
) {
    fun snap() = copy(types = LinkedHashMap(types), nodes = nodes.toMutableList())
}

data class WlanStats(
    var wifiFrames: Int = 0,
    var wifiBad: Int = 0,
    var zbFrames: Int = 0,
    var zbBad: Int = 0,
    var bursts: Int = 0,
    var skipped: Int = 0,
    /** milliseconds of processing per second of samples */
    var cpuMs: Int = 0,
    var zbCpuMs: Int = 0,
    /** buffers the 802.15.4 thread could not keep up with */
    var zbDropped: Int = 0,
    /** where 802.15.4 runs: 1 its own thread, 0 inline, -1 its thread did not start */
    var zbWorker: Int = 0,
    var ht: Int = 0,
    var cck: Int = 0,
)

data class WlanSnap(
    val nets: List<WifiNet> = emptyList(),
    val clients: List<WifiClient> = emptyList(),
    val pans: List<ZbPan> = emptyList(),
    val nodes: List<ZbNode> = emptyList(),
    val stats: WlanStats = WlanStats(),
    val log: List<String> = emptyList(),
    val centerHz: Double = 0.0,
)

private fun bump(r: MutableMap<String, Int>, k: String) { r[k] = (r[k] ?: 0) + 1 }
private fun addUniq(a: MutableList<String>, v: String, max: Int = 64) { if (v !in a && a.size < max) a.add(v) }
private const val MAX_LOG = 300
private fun blank(s: String) = s.isBlank()
private fun hex4(v: Int) = "%04X".format(v)

class WlanModel(private val now: () -> Long = { System.currentTimeMillis() }) {
    val nets = LinkedHashMap<String, WifiNet>()
    val clients = LinkedHashMap<String, WifiClient>()
    val pans = LinkedHashMap<String, ZbPan>()
    val nodes = LinkedHashMap<String, ZbNode>()
    val log = ArrayList<String>()
    @Volatile var version = 0L
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized fun clear() { nets.clear(); clients.clear(); pans.clear(); nodes.clear(); log.clear(); version++ }

    /** Each log line as it is written (the app's PacketLog). */
    @Volatile var onLine: ((String) -> Unit)? = null

    private fun line(s: String) {
        val l = "${clock.format(Date(now()))} $s"
        log.add(0, l)
        onLine?.invoke(l)
        while (log.size > MAX_LOG) log.removeAt(log.size - 1)
    }

    /** A Wi-Fi frame with a good FCS heard on Wi-Fi channel [ch]. Returns the parsed header. */
    @Synchronized fun wifi(psdu: ByteArray, ch: Int, snrDb: Double, phy: String): MacFrame? {
        val f = parseMac(psdu) ?: return null
        val t = now()
        version++
        if (f.type == 0 && (f.subtype == 8 || f.subtype == 5) && f.a3 != null) beacon(f, ch, snrDb, phy, t)
        else if (f.type == 0 && f.subtype == 4 && f.a2 != null) probe(f, ch, snrDb, t)
        else if (f.type == 2 && f.a2 != null) data(f, ch, snrDb, t)
        else if (f.type == 0 && f.a2 != null && f.a3 != null) mgmt(f, ch, snrDb, t)
        return f
    }

    private fun beacon(f: MacFrame, ch: Int, snr: Double, phy: String, t: Long) {
        val bssid = f.a3!!
        val ies = f.ies ?: emptyList()
        val ds = ies.firstOrNull { it.id == 3 }?.data
        val n = nets.getOrPut(bssid) {
            WifiNet(bssid, "", if (ds != null && ds.isNotEmpty()) ds[0].toInt() and 0xFF else ch, snr = snr, phy = phy, first = t, last = t, random = isRandomMac(bssid))
        }
        val ssid = ssidOf(f) ?: ""
        // a hidden network sends an empty or zeroed SSID; a probe response may name it
        if (ssid.isNotEmpty() && !blank(ssid)) { if (n.ssid != ssid) { if (n.ssid.isEmpty()) line("NET $ssid $bssid ch ${n.ch}"); n.ssid = ssid } }
        else if (n.beacons == 0 && n.probeResps == 0) line("NET (hidden) $bssid ch ${n.ch}")
        if (ds != null && ds.isNotEmpty()) n.ch = ds[0].toInt() and 0xFF
        n.security = security(f); n.gen = phyGen(f)
        n.rates = ies.filter { it.id == 1 || it.id == 50 }.flatMap { rates(it.data) }.distinct().sorted()
        val cc = ies.firstOrNull { it.id == 7 }?.data
        if (cc != null && cc.size >= 2) n.country = String(charArrayOf((cc[0].toInt() and 0xFF).toChar(), (cc[1].toInt() and 0xFF).toChar())).replace(Regex("[^A-Z]"), "")
        for (e in ies) if (e.id == 221) addUniq(n.vendorIes, vendorIeName(e.data), 24)
        val wpsIe = ies.firstOrNull { e -> e.id == 221 && e.data.size > 4 && e.data[0].toInt() == 0 && e.data[1].toInt() == 0x50 && (e.data[2].toInt() and 0xFF) == 0xF2 && e.data[3].toInt() == 4 }
        if (wpsIe != null) {
            val w = parseWps(wpsIe.data)
            val o = n.wps ?: WifiWps()
            fun keep(v: String?, old: String?) = if (v.isNullOrEmpty()) old else v
            o.manufacturer = keep(w.manufacturer, o.manufacturer); o.model = keep(w.model, o.model); o.modelNo = keep(w.modelNo, o.modelNo)
            o.serial = keep(w.serial, o.serial); o.deviceName = keep(w.deviceName, o.deviceName); o.deviceType = keep(w.deviceType, o.deviceType)
            if (w.state != null) o.configured = w.state == 2
            n.wps = o
        }
        n.beaconTu = f.beaconTu ?: n.beaconTu
        if (f.subtype == 8) n.beacons++ else n.probeResps++
        n.snr = snr; n.phy = phy; n.last = t
    }

    private fun probe(f: MacFrame, ch: Int, snr: Double, t: Long) {
        val c = client(f.a2!!, ch, snr, t)
        val s = ssidOf(f) ?: ""
        val ssid = if (blank(s)) "" else s
        if (ssid !in c.probes) { c.probes.add(ssid); line("PROBE ${c.mac}${if (c.random) " (random)" else ""} ${if (ssid.isNotEmpty()) "for \"$ssid\"" else "for any network"}") }
        c.probeCount++
        bump(c.frames, "probe")
    }

    private fun client(mac: String, ch: Int, snr: Double, t: Long): WifiClient {
        val c = clients.getOrPut(mac) { WifiClient(mac, isRandomMac(mac), snr = snr, ch = ch, first = t, last = t) }
        c.snr = snr; c.ch = ch; c.last = t
        return c
    }

    private fun data(f: MacFrame, ch: Int, snr: Double, t: Long) {
        // to the AP: a1 = BSSID, a2 = station; from the AP: a1 = station, a2 = BSSID; no DS bits: a3 = BSSID
        val bssid: String; val sta: String
        if (f.toDs && !f.fromDs) { bssid = f.a1; sta = f.a2!! }
        else if (f.fromDs && !f.toDs) { bssid = f.a2!!; sta = f.a1 }
        else if (!f.toDs && !f.fromDs) { bssid = f.a3 ?: ""; sta = if (f.a2 == bssid) f.a1 else f.a2!! }
        else return // WDS / mesh: four addresses
        val net = nets[bssid]
        if (net != null) { net.data++; if (f.protected) net.dataProtected++; net.last = t }
        if (sta.isEmpty() || isGroupMac(sta) || sta == bssid) return
        val c = client(sta, ch, if (f.a2 == sta) snr else clients[sta]?.snr ?: snr, t)
        if (bssid.isNotEmpty() && c.bssid != bssid) { c.bssid = bssid; if (net != null) addUniq(net.clients, sta) }
        bump(c.frames, f.name)
        if (f.protected) c.dataProtected++
    }

    private fun mgmt(f: MacFrame, ch: Int, snr: Double, t: Long) {
        // association, authentication and friends between a station and an AP
        val bssid = f.a3!!; val from = f.a2!!; val to = f.a1
        val sta = if (from == bssid) to else from
        if (isGroupMac(sta)) return
        val c = client(sta, ch, snr, t)
        bump(c.frames, f.name)
        if (f.name == "assoc-req" || f.name == "reassoc-req" || f.name == "auth") {
            c.bssid = bssid
            nets[bssid]?.let { addUniq(it.clients, sta) }
            val s = ssidOf(f)
            if (!s.isNullOrEmpty()) addUniq(c.probes, s)
        }
        if (f.name == "deauth" || f.name == "disassoc") line("${f.name.uppercase(Locale.US)} $from -> $to")
    }

    /** An 802.15.4 frame with a good FCS. */
    @Synchronized fun zigbee(psdu: ByteArray, ch: Int, snr: Double): ZbMac? {
        val m = zbParseMac(psdu) ?: return null
        val t = now()
        version++
        if (m.ft == 2 && m.dstPan == null) return m // a bare ACK names nobody
        val pan = m.dstPan ?: m.srcPan ?: -1
        val key = "$ch/$pan"
        val stack = if (m.ft == 4) "non-standard MAC" else zbUpper(m)
        val p = pans[key] ?: ZbPan(key, ch, pan, snr = snr, first = t, last = t).also {
            pans[key] = it
            line("PAN ${if (pan >= 0) hex4(pan) else "----"} ch $ch $stack".trim())
        }
        if (stack.isNotEmpty() && (p.stack.isEmpty() || p.stack == "beacon" || (stack != "MAC-encrypted" && p.stack == "MAC-encrypted"))) p.stack = stack
        p.frames++; p.snr = snr; p.last = t
        bump(p.types, m.type)
        if (m.security) p.secured++
        if (!m.security && m.payload.isNotEmpty()) p.sample = hex(m.payload, 0, minOf(24, m.payload.size))
        for ((addr, isSrc) in listOf(m.src to true, m.dst to false)) {
            if (addr == null || addr == "ffff" || addr == "ffffffffffffffff") continue
            val nk = "$key/$addr"
            val n = nodes[nk] ?: ZbNode(key, addr, pan, snr = if (isSrc) snr else Double.NaN, first = t, last = t).also { nodes[nk] = it; addUniq(p.nodes, addr, 256) }
            if (isSrc) { bump(n.frames, m.type); if (m.security) n.secured++; n.snr = snr; n.last = t; if (m.ft == 0) n.coordinator = true }
        }
        return m
    }

    @Synchronized fun snapshot(stats: WlanStats, centerHz: Double = 0.0): WlanSnap = WlanSnap(
        nets = nets.values.map { it.snap() }.sortedByDescending { it.last },
        clients = clients.values.map { it.snap() }.sortedByDescending { it.last },
        pans = pans.values.map { it.snap() }.sortedByDescending { it.last },
        nodes = nodes.values.map { it.snap() }.sortedByDescending { it.last },
        stats = stats.copy(), log = log.take(100), centerHz = centerHz,
    )
}
