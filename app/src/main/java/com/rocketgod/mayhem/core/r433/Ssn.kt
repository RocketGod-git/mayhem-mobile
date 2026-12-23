package com.rocketgod.mayhem.core.r433

import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Silver Spring Networks utility mesh (902-928 MHz), our own decoder, worked out from recordings. Twin of
 * web/src/dsp/r433/ssn.ts, which says what the recordings show; the short of it:
 * - 2-FSK at 100 kb/s, channel c at 902.3 + 0.3 c MHz.
 * - Preamble, then 18 BF; the frame starts on the sync's last bit, inverted: channel, 3 reserved bits and an 11-bit
 *   length, then the payload and its CRC-32/MPEG-2, XORed with an 8-bit shift register (taps 0x8E) whose seed is
 *   fixed per channel. The header is outside the CRC, so where the channel byte and the seed disagree the seed's
 *   channel is reported.
 * - Payload: control byte (bit 0 destination, bit 1 source), EUI-64 addresses, then link records (9-bit type,
 *   7-bit length) and network records (top 5 bits the type, 16 and up; 11-bit length). Link record 6: an inner
 *   CRC-32 ends the payload. Link record 5: a fragment follows.
 * - Exchanges: REQUEST, CLEAR, DATA, ACK (a level in dBm). Route adverts (ROUTES): 44-byte entries in network
 *   record 16 naming a collector, the hop count and the neighbor the route goes through.
 */

val SSN_SEED_BY_CHANNEL: Map<Int, Int> = mapOf(
    36 to 40, 38 to 42, 39 to 39, 40 to 38, 41 to 37, 42 to 36, 43 to 34, 44 to 35, 45 to 32, 46 to 33, 48 to 59, 49 to 56,
)
private val CHANNEL_BY_SEED: Map<Int, Int> = SSN_SEED_BY_CHANNEL.entries.associate { (c, s) -> s to c }
private const val MAX_CHANNEL = 85
const val SSN_OUI = "001350"
const val SSN_BAUD = 100_000.0
fun ssnChannelMhz(c: Int): Double = ((902.3 + 0.3 * c) * 10).roundToInt() / 10.0

private const val SYNC = 0xAAAA18BFL
private const val MAX_PAYLOAD = 2047

class SsnRecord(val net: Boolean, val type: Int, val value: IntArray)
data class SsnRoute(val collector: String, val hops: Int, val via: String, val b31: Int, val b33: Int)

class SsnFrame(
    val channel: Int, val mhz: Double, val seed: Int,
    val psdu: IntArray, val control: Int, val to: String, val from: String,
    val records: List<SsnRecord>, val rest: Int, val innerOk: Boolean?,
    val routes: List<SsnRoute>, val level: Int?, val seq: Int?, val kind: String,
) {
    val hex: String get() = ssnHex(psdu)
}

fun ssnHex(b: IntArray, from: Int = 0, n: Int = b.size - from): String {
    val sb = StringBuilder(2 * n)
    for (i in 0 until n) { val v = b[from + i]; sb.append("0123456789abcdef"[v shr 4]).append("0123456789abcdef"[v and 15]) }
    return sb.toString()
}

private val CRC_TABLE = IntArray(256).also { t ->
    for (i in 0 until 256) {
        var c = i shl 24
        repeat(8) { c = if (c < 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
        t[i] = c
    }
}

/** CRC-32/MPEG-2: polynomial 04C11DB7, register all ones, most significant bit first, nothing XORed at the end. */
fun ssnCrc32(b: IntArray, from: Int, n: Int): Long {
    var c = -1
    for (i in 0 until n) c = (c shl 8) xor CRC_TABLE[((c ushr 24) xor b[from + i]) and 0xFF]
    return c.toLong() and 0xFFFFFFFFL
}
private fun be32(b: IntArray, at: Int): Long =
    ((b[at].toLong() shl 24) or (b[at + 1].toLong() shl 16) or (b[at + 2].toLong() shl 8) or b[at + 3].toLong()) and 0xFFFFFFFFL

private val STREAMS = HashMap<Int, IntArray>()
@Synchronized private fun keystream(seed: Int): IntArray = STREAMS.getOrPut(seed) {
    val s = IntArray(MAX_PAYLOAD + 4)
    var reg = seed and 0xFF
    for (i in s.indices) {
        var byte = 0
        repeat(8) {
            byte = (byte shl 1) or (reg shr 7)
            var p = reg and 0x8E; p = p xor (p shr 4); p = p xor (p shr 2); p = p xor (p shr 1)
            reg = ((reg shl 1) or (p and 1)) and 0xFF
        }
        s[i] = byte
    }
    s
}

private fun seedOrder(channel: Int): List<Int> {
    val own = SSN_SEED_BY_CHANNEL[channel]
    val out = ArrayList<Int>(255)
    if (own != null) out.add(own)
    for (s in 1 until 256) if (s != own) out.add(s)
    return out
}

/** Read a payload (control byte onward) into its parts. Null when it is too short to hold its own addresses. */
fun ssnParse(psdu: IntArray, channel: Int = -1, seed: Int = 0): SsnFrame? {
    if (psdu.isEmpty()) return null
    val control = psdu[0]
    var at = 1
    var to = ""; var from = ""
    if (control and 1 != 0) { if (at + 8 > psdu.size) return null; to = ssnHex(psdu, at, 8); at += 8 }
    if (control and 2 != 0) { if (at + 8 > psdu.size) return null; from = ssnHex(psdu, at, 8); at += 8 }
    val records = ArrayList<SsnRecord>()
    var checkMarker = false; var fragment = false
    while (at + 2 <= psdu.size) {
        if (checkMarker && psdu.size - at == 4) break
        val h = (psdu[at] shl 8) or psdu[at + 1]
        val net = h and 0x8000 != 0
        val type = if (net) (h shr 11) and 0x1F else h shr 7
        val len = if (net) h and 0x07FF else h and 0x7F
        if (at + 2 + len > psdu.size) break
        records.add(SsnRecord(net, type, psdu.copyOfRange(at + 2, at + 2 + len)))
        at += 2 + len
        if (!net && type == 6) checkMarker = true
        if (!net && type == 5) { fragment = true; break }
    }
    var rest = psdu.size - at
    var innerOk: Boolean? = null
    if (checkMarker && !fragment && rest == 4) { innerOk = ssnCrc32(psdu, 0, at) == be32(psdu, at); rest = 0 }

    val routes = ArrayList<SsnRoute>()
    for (r in records) {
        if (!r.net || r.type != 16 || r.value.size % 44 != 0) continue
        val e = r.value
        var k = 0
        while (k + 44 <= e.size) {
            if (e[k] == 0x21 && e[k + 2] == 0x10) routes.add(SsnRoute(ssnHex(e, k + 20, 8), e[k + 1], ssnHex(e, k + 36, 8), e[k + 31], e[k + 33]))
            k += 44
        }
    }
    fun link(t: Int) = records.firstOrNull { !it.net && it.type == t }
    val l9 = link(9); val l4 = link(4)
    val level = if (l9 != null && l9.value.size == 1) (l9.value[0] shl 24) shr 24 else null
    val seq = if (l4 != null && l4.value.size == 2) (l4.value[0] shl 8) or l4.value[1] else null
    val hasNet = records.any { it.net }
    fun onlyLink(types: Set<Int>) = records.isNotEmpty() && records.all { !it.net && it.type in types }
    val addr = control and 3
    val kind = when {
        routes.isNotEmpty() && addr == 2 -> "ROUTES"
        hasNet && to.isNotEmpty() -> "DATA"
        addr == 3 && onlyLink(setOf(2, 8)) -> "REQUEST"
        addr == 1 && onlyLink(setOf(9)) -> "ACK"
        addr == 1 && onlyLink(setOf(2)) -> "CLEAR"
        else -> "FRAME"
    }
    return SsnFrame(channel, if (channel >= 0) ssnChannelMhz(channel) else 0.0, seed, psdu, control, to, from, records, rest, innerOk, routes, level, seq, kind)
}

/** Every frame in a row of bits, either polarity. A frame counts only when its CRC checks with some seed. */
fun ssnFrames(bit: (Int) -> Int, n: Int): List<SsnFrame> {
    val out = ArrayList<SsnFrame>()
    for (inv in 0..1) {
        var w = 0L
        var i = 0
        while (i < n) {
            w = ((w shl 1) or (bit(i) xor inv).toLong()) and 0xFFFFFFFFL
            if (i < 31 || w != SYNC) { i++; continue }
            val start = i
            fun byteAt(k: Int): Int { var v = 0; for (b in 0 until 8) v = (v shl 1) or (1 xor inv xor bit(start + 8 * k + b)); return v }
            val avail = (n - start) / 8
            if (avail < 3 + 1 + 4) { i++; continue }
            val channel = byteAt(0); val h1 = byteAt(1)
            if (h1 and 0xF8 != 0) { i++; continue }
            val len = ((h1 and 7) shl 8) or byteAt(2)
            if (len < 1 || 3 + len + 4 > avail) { i++; continue }
            val raw = IntArray(len + 4) { byteAt(3 + it) }
            val buf = IntArray(len + 4)
            for (seed in seedOrder(channel)) {
                val ks = keystream(seed)
                for (k in buf.indices) buf[k] = raw[k] xor ks[k]
                if (ssnCrc32(buf, 0, len) != be32(buf, len)) continue
                val ch = if (SSN_SEED_BY_CHANNEL[channel] == seed) channel else CHANNEL_BY_SEED[seed] ?: (if (channel <= MAX_CHANNEL) channel else -1)
                val f = ssnParse(buf.copyOfRange(0, len), ch, seed)
                if (f != null) { out.add(f); i = start + 8 * (3 + len + 4) - 1; w = 0 }
                break
            }
            i++
        }
    }
    return out
}

/**
 * Every frame in a burst's samples (interleaved I and Q), at [rate] samples a second: the FM discriminator, its slow
 * drift taken out with a running mean over about 40 bits, each bit integrated over its middle 60% at 10 phases a bit.
 * Twin of ssnDemod in ssn.ts.
 */
fun ssnDemod(iq: (Int) -> Float, n: Int, rate: Double): List<SsnFrame> {
    val sps = rate / SSN_BAUD
    if (n < 64 || sps < 2 || sps > 40) return emptyList()
    val d = FloatArray(n)
    for (k in 1 until n) {
        val i0 = iq(2 * k - 2); val q0 = iq(2 * k - 1); val i1 = iq(2 * k); val q1 = iq(2 * k + 1)
        d[k] = atan2(q1 * i0 - i1 * q0, i1 * i0 + q1 * q0)
    }
    val half = max(8, (20 * sps).roundToInt())
    val pre = DoubleArray(n + 1)
    for (k in 0 until n) pre[k + 1] = pre[k] + d[k]
    val y = FloatArray(n)
    for (k in 0 until n) {
        val a = max(0, k - half); val b = min(n, k + half + 1)
        y[k] = (d[k] - (pre[b] - pre[a]) / (b - a)).toFloat()
    }
    fun at(x: Double): Float { val i = floor(x).toInt(); val f = (x - i).toFloat(); return if (i + 1 < n) y[i] * (1 - f) + y[i + 1] * f else y[n - 1] }
    val out = ArrayList<SsnFrame>(); val seen = HashSet<String>()
    val nbits = max(0, floor((n - 2) / sps).toInt() - 1)
    val bits = IntArray(nbits)
    for (p in 0 until 10) {
        val off = 1 + sps * p / 10
        for (k in 0 until nbits) {
            var s = 0f
            for (j in 0 until 6) s += at(off + sps * (k + 0.2 + 0.12 * j))
            bits[k] = if (s > 0) 1 else 0
        }
        for (f in ssnFrames({ bits[it] }, nbits)) if (seen.add(f.hex)) out.add(f)
    }
    return out
}
fun ssnDemod(iq: ByteArray, n: Int, rate: Double): List<SsnFrame> = ssnDemod({ iq[it].toFloat() }, n, rate)
fun ssnDemod(iq: FloatArray, n: Int, rate: Double): List<SsnFrame> = ssnDemod({ iq[it] }, n, rate)

/** An address as the screen shows it: the part after Silver Spring's OUI, upper case. */
fun ssnShort(eui: String): String = (if (eui.startsWith(SSN_OUI)) eui.substring(6) else eui).uppercase()

fun ssnRecordText(r: SsnRecord): String {
    val v = if (r.value.size > 8) "(${r.value.size} bytes)" else ssnHex(r.value).uppercase()
    return "${if (r.net) "N" else "L"}${r.type}${if (v.isNotEmpty()) " $v" else ""}"
}
fun ssnRouteText(r: SsnRoute): String = "${ssnShort(r.collector)} in ${r.hops} hop${if (r.hops == 1) "" else "s"} via ${ssnShort(r.via)}"

/** A frame as the decoder list reports it: flat fields, routes and records as text, the whole payload as hex. */
fun ssnData(f: SsnFrame): R433Data {
    val out = data("model" to "SilverSpring-Mesh", "type" to "Meter", "kind" to f.kind, "channel" to f.channel, "mhz" to f.mhz)
    if (f.to.isNotEmpty()) out["to"] = f.to
    if (f.from.isNotEmpty()) out["from"] = f.from
    if (f.routes.isNotEmpty()) out["routes"] = f.routes.joinToString(", ") { ssnRouteText(it) }
    f.level?.let { out["level_dBm"] = it }
    f.seq?.let { out["sequence"] = it }
    out["records"] = f.records.joinToString(" · ") { ssnRecordText(it) } + (if (f.rest != 0) " +${f.rest} bytes" else "")
    f.innerOk?.let { out["inner_crc"] = if (it) "ok" else "bad" }
    out["seed"] = f.seed
    out["len"] = f.psdu.size
    out["data"] = f.hex
    out["mic"] = "CRC"
    return out
}

// ---- the network: every node, who talks to whom, and the routes to the collectors ----

data class SsnNodeRoute(val collector: String, val hops: Int, val via: String, val b31: Int, val b33: Int, val at: Long)
data class SsnNode(
    val eui: String, val family: String, val role: String, val sent: Int, val got: Int, val lastSeen: Long, val mhz: Double,
    val routes: List<SsnNodeRoute>, val carries: Int, val last: String,
)
data class SsnLink(val from: String, val to: String, val frames: Int, val last: String)
data class SsnNet(val nodes: List<SsnNode>, val links: List<SsnLink>, val collectors: List<String>, val frames: Int, val channels: List<Int>, val kinds: Map<String, Int>)

/** Everything heard from the mesh, kept across frames. One network: nothing on the air names it. Twin of SsnNets. */
class SsnNets {
    private class N(val eui: String) {
        val family = if (eui.length == 16) eui.substring(6, 10).uppercase() else ""
        var sent = 0; var got = 0; var lastSeen = 0L; var mhz = 0.0; var last = ""
        val routes = ArrayList<SsnNodeRoute>()
    }
    private class L(val from: String, val to: String) { var frames = 0; var last = "" }
    private val nodes = LinkedHashMap<String, N>()
    private val links = LinkedHashMap<String, L>()
    private var frames = 0
    private val channels = HashSet<Int>()
    private val kinds = LinkedHashMap<String, Int>()

    @Synchronized fun clear() { nodes.clear(); links.clear(); frames = 0; channels.clear(); kinds.clear() }
    val size: Int get() = nodes.size

    private fun node(eui: String) = nodes.getOrPut(eui) { N(eui) }

    @Synchronized fun add(f: SsnFrame, wall: Long): SsnNet {
        frames++
        if (f.channel >= 0) channels.add(f.channel)
        kinds[f.kind] = (kinds[f.kind] ?: 0) + 1
        if (f.from.isNotEmpty()) { val s = node(f.from); s.sent++; s.last = f.kind; s.lastSeen = wall; s.mhz = f.mhz }
        if (f.to.isNotEmpty()) { val d = node(f.to); d.got++; d.lastSeen = wall; d.mhz = f.mhz }
        if (f.from.isNotEmpty() && f.to.isNotEmpty()) {
            val l = links.getOrPut("${f.from}>${f.to}") { L(f.from, f.to) }
            l.frames++; l.last = f.kind
        }
        if (f.kind == "ROUTES" && f.from.isNotEmpty()) {
            val s = node(f.from)
            for (r in f.routes) {
                val nr = SsnNodeRoute(r.collector, r.hops, r.via, r.b31, r.b33, wall)
                val i = s.routes.indexOfFirst { it.collector == r.collector }
                if (i >= 0) s.routes[i] = nr else s.routes.add(nr)
                node(r.collector); node(r.via)
            }
            s.routes.sortBy { it.collector }
        }
        return snapshot()
    }

    @Synchronized fun snapshot(): SsnNet {
        val collectors = sortedSetOf<String>(); val carried = HashMap<String, MutableSet<String>>()
        for (n in nodes.values) for (r in n.routes) { collectors.add(r.collector); carried.getOrPut(r.via) { HashSet() }.add(n.eui) }
        fun hops(n: SsnNode) = if (n.routes.isEmpty()) 99 else n.routes.minOf { it.hops }
        fun rank(n: SsnNode) = when (n.role) { "COLLECTOR" -> 0; "RELAY" -> 1; else -> 2 }
        val list = nodes.values.map { n ->
            val role = if (n.eui in collectors) "COLLECTOR" else if (carried.containsKey(n.eui)) "RELAY" else "NODE"
            SsnNode(n.eui, n.family, role, n.sent, n.got, n.lastSeen, n.mhz, n.routes.toList(), carried[n.eui]?.size ?: 0, n.last)
        }.sortedWith(compareBy<SsnNode> { rank(it) }.thenBy { hops(it) }.thenByDescending { it.sent + it.got }.thenBy { it.eui })
        val ls = links.values.map { SsnLink(it.from, it.to, it.frames, it.last) }
            .sortedWith(compareByDescending<SsnLink> { it.frames }.thenBy { it.from }.thenBy { it.to })
        return SsnNet(list, ls, collectors.toList(), frames, channels.sorted(), LinkedHashMap(kinds))
    }
}

data class SsnTreeRow(val depth: Int, val label: String, val note: String)

/** The routes as a tree, one per collector, each node under the neighbor its route goes through. Twin of ssnTree. */
fun ssnTree(nodes: List<SsnNode>): List<SsnTreeRow> {
    val rows = ArrayList<SsnTreeRow>()
    val collectors = nodes.flatMap { n -> n.routes.map { it.collector } }.toSortedSet()
    for (c in collectors) {
        val route = LinkedHashMap<String, Pair<Int, String>>()
        for (n in nodes) for (r in n.routes) if (r.collector == c) route[n.eui] = r.hops to r.via
        val kids = HashMap<String, MutableList<String>>()
        for ((eui, r) in route) kids.getOrPut(r.second) { ArrayList() }.add(eui)
        for (k in kids.values) k.sortWith(compareBy<String> { route[it]!!.first }.thenBy { it })
        val gaps = kids.keys.filter { it != c && !route.containsKey(it) }.sorted()
        val reach = route.size
        rows.add(SsnTreeRow(0, ssnShort(c), "collector · $reach node${if (reach == 1) " advertises" else "s advertise"} a route to it"))
        val seen = hashSetOf(c)
        fun walk(eui: String, depth: Int) {
            for (k in kids[eui] ?: emptyList<String>()) {
                if (!seen.add(k)) continue
                val h = route[k]!!.first
                rows.add(SsnTreeRow(depth, ssnShort(k), "$h hop${if (h == 1) "" else "s"}"))
                walk(k, depth + 1)
            }
        }
        walk(c, 1)
        for (g in gaps) {
            if (!seen.add(g)) continue
            val h = (kids[g] ?: emptyList<String>()).minOf { route[it]!!.first } - 1
            rows.add(SsnTreeRow(1, ssnShort(g), "$h hop${if (h == 1) "" else "s"}, by its neighbors (its own advert not heard)"))
            walk(g, 2)
        }
    }
    return rows
}
