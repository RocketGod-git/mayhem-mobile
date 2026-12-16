package com.rocketgod.mayhem.core.wlan

import android.content.Context
import com.rocketgod.mayhem.core.SdrEngine
import java.io.BufferedInputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The Wi-Fi app: the census on the radio at 20 Msps, the sweep through Wi-Fi channels 1 to 13 and 2480 MHz (802.15.4
 * channels 25 and 26), then the 5 GHz channels on a radio that reaches them, and the vendor table the cards name makers
 * from (web: wlan-ui.ts and the main.ts screen glue).
 */
object Wlan {
    /** One sweep stop: its chip label and the center it tunes. */
    class Stop(val label: String, val hz: Long)
    /** 2.4 GHz: Wi-Fi channels 1 to 13, then 2480 MHz for 802.15.4 channels 25 and 26. */
    val STOPS_24: List<Stop> = (1..13).map { Stop("$it", wifiCenter(it).toLong()) } + Stop("2480", 2_480_000_000L)
    /** 5 GHz: the UNII-1/2A/2C/3 20 MHz channels. Only a radio that tunes past 5 GHz (a HackRF or a Pluto, not a dongle)
     *  reaches these, so [stopsFor] drops them on a radio whose top is below them. */
    private val CH_5 = intArrayOf(36, 40, 44, 48, 52, 56, 60, 64, 100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140, 144, 149, 153, 157, 161, 165)
    /** Every stop the sweep knows, 2.4 GHz then 5 GHz; a radio takes the subset it can tune ([stopsFor]). */
    val STOPS: List<Stop> = STOPS_24 + CH_5.map { Stop("$it", wifiCenter(it).toLong()) }
    /** A stop at 5 GHz (drawn in its own tint). */
    fun is5(s: Stop) = s.hz > 3_000_000_000L
    /** The stops a radio whose highest tunable frequency is [maxHz] reaches. One that reaches none (a dongle tops out at
     *  1.766 GHz) still gets the 2.4 GHz list, so the screen has a channel to sit on while it says the radio can't. */
    fun stopsFor(maxHz: Long): List<Stop> = STOPS.filter { it.hz <= maxHz }.ifEmpty { STOPS_24 }
    /** The stops the radio attached reaches now. */
    fun stops(): List<Stop> = stopsFor(com.rocketgod.mayhem.core.Radio.limits.maxHz)
    const val DWELL_MS = 400L
    const val RATE = 20_000_000

    val census = WlanCensus()
    /** The census log, newest first, for the LOG view and the picture-in-picture line. */
    val log = com.rocketgod.mayhem.core.PacketLog().also { l -> census.model.onLine = { l.add(it) } }

    private val _stop = MutableStateFlow(0)
    /** The stop tuned now. */
    val stop: StateFlow<Int> = _stop.asStateFlow()
    private val _sweep = MutableStateFlow(true)
    /** SWEEP: step through every stop, [DWELL_MS] on each (the screen runs the clock). */
    val sweep: StateFlow<Boolean> = _sweep.asStateFlow()

    private var ctx: Context? = null
    fun init(c: Context) { ctx = c.applicationContext; com.rocketgod.mayhem.core.DeviceId.load(c) }

    fun open() {
        census.centerOf = { SdrEngine.freqHz.value.toDouble() }
        val s = stops()
        if (_stop.value >= s.size) _stop.value = 0
        SdrEngine.configure(SdrEngine.Mode.NONE, s[_stop.value].hz, RATE, 32, 32, false, census)
        loadOui()
        ctx?.let { com.rocketgod.mayhem.core.DeviceId.load(it) }
    }

    fun go(i: Int) { val s = stops(); val k = ((i % s.size) + s.size) % s.size; _stop.value = k; SdrEngine.tune(s[k].hz) }
    fun setSweep(on: Boolean) { _sweep.value = on }
    fun clear() { census.clear(); log.clear() }

    // ---- vendors ------------------------------------------------------------------------------------------------
    private val oui = HashMap<String, String>()
    @Volatile private var ouiLoaded = false
    private val _ouiReady = MutableStateFlow(false)
    /** True once the vendor table is in (the cards redraw with makers). */
    val ouiReady: StateFlow<Boolean> = _ouiReady.asStateFlow()

    /** Reads assets/oui.txt ("name<TAB>OUI,OUI,..." lines, gzipped in the source tree) once, off the caller's thread. */
    fun loadOui() {
        if (ouiLoaded) return
        ouiLoaded = true
        val c = ctx ?: return
        kotlin.concurrent.thread(isDaemon = true, name = "wlan-oui") {
            for (name in listOf("oui.txt", "oui.txt.gz")) {
                val raw = runCatching { BufferedInputStream(c.assets.open(name), 1 shl 16) }.getOrNull() ?: continue
                runCatching { parseOui(raw) }
                break
            }
            _ouiReady.value = true
        }
    }

    /** Parses the table from a stream, gzipped or not. */
    fun parseOui(raw: InputStream) {
        val b = if (raw.markSupported()) raw else BufferedInputStream(raw)
        b.mark(2)
        val gz = b.read() == 0x1f && b.read() == 0x8b
        b.reset()
        val m = HashMap<String, String>(60_000)
        (if (gz) GZIPInputStream(b, 1 shl 16) else b).bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                if (line.isEmpty() || line[0] == '#') continue
                val tab = line.indexOf('\t')
                if (tab < 0) continue
                val name = line.substring(0, tab)
                for (o in line.substring(tab + 1).split(',')) if (o.isNotEmpty()) m[o.trim().uppercase()] = name
            }
        }
        synchronized(oui) { oui.putAll(m) }
    }

    /** A network's notable identity: its SSID and BSSID ([com.rocketgod.mayhem.core.DeviceId]); null when ordinary. */
    fun notableOf(n: WifiNet): com.rocketgod.mayhem.core.DevHit? = com.rocketgod.mayhem.core.DeviceId.match(n.ssid.ifEmpty { null }, n.bssid, null)
    /** A client's notable identity, from its MAC alone (a randomized one never matches). */
    fun notableOf(c: WifiClient): com.rocketgod.mayhem.core.DevHit? = com.rocketgod.mayhem.core.DeviceId.match(null, c.mac, null)

    /** The company behind a MAC address, "" when it is randomized or unknown. */
    fun vendorOf(mac: String): String {
        if (mac.length < 8 || (mac.substring(0, 2).toInt(16) and 2) != 0) return ""
        val k = mac.replace(":", "").substring(0, 6).uppercase()
        return synchronized(oui) { oui[k] } ?: ""
    }
}
