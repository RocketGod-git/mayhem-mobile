package com.rocketgod.mayhem.core.fleet

/**
 * Dispatch's bands: the land mobile bands its AUTO steps through and a listener can pick, by region. The same as the
 * web app's bands.ts.
 *
 * Every one is a business, public safety or federal band; none is a ham band (Repeaters has those), so AUTO never
 * visits one: 144 to 148 MHz is left out of VHF, and in North America 420 to 450 MHz (70 cm) is left out of what the
 * rest of the world calls TETRA's 380 to 430 MHz. There, 380 to 420 MHz is federal (406.1 to 420 MHz federal land
 * mobile, much of it P25) and is named so. 136 to 144 MHz is federal and land mobile too, and 220 to 222 MHz is land
 * mobile (narrowband business, and rail) in North America only.
 */
/** [id], the [name] shown with the span, [lo] and [hi] Hz, the button's [label]. */
data class FleetBand(val id: String, val name: String, val lo: Long, val hi: Long, val label: String)

object FleetBands {
    private val COMMON_LO = listOf(
        FleetBand("VHF136", "VHF 136–144", 136_000_000L, 144_000_000L, "VHF LO"),
        FleetBand("VHF", "VHF 148–174", 148_000_000L, 174_000_000L, "VHF"),
    )
    private val COMMON_HI = listOf(
        FleetBand("UHF", "UHF 450–470", 450_000_000L, 470_000_000L, "UHF"), FleetBand("TBAND", "T-BAND 470–512", 470_000_000L, 512_000_000L, "T-BAND"),
        FleetBand("700", "700 769–775", 769_000_000L, 775_000_000L, "700"), FleetBand("800", "800 851–869", 851_000_000L, 869_000_000L, "800"), FleetBand("900", "900 935–941", 935_000_000L, 941_000_000L, "900"),
    )
    /** North America: 220 MHz land mobile, and 380 to 420 MHz as the federal band it is there. */
    val NA: List<FleetBand> = COMMON_LO + listOf(FleetBand("220", "220 220–222", 220_000_000L, 222_000_000L, "220"), FleetBand("FED", "FEDERAL 380–420", 380_000_000L, 420_000_000L, "FEDERAL")) + COMMON_HI
    /** Elsewhere: TETRA's 380 to 430 MHz (70 cm is 430 to 440 MHz there). */
    val WORLD: List<FleetBand> = COMMON_LO + listOf(FleetBand("TETRA", "TETRA 380–430", 380_000_000L, 430_000_000L, "TETRA")) + COMMON_HI

    private val NA_ZONES = Regex("^America/(New_York|Detroit|Kentucky/|Indiana/|Chicago|Menominee|North_Dakota/|Denver|Boise|Phoenix|Los_Angeles|Anchorage|Juneau|Sitka|Metlakatla|Yakutat|Nome|Adak|Puerto_Rico|St_Thomas|Toronto|Montreal|Vancouver|Edmonton|Winnipeg|Regina|Halifax|St_Johns|Moncton|Glace_Bay|Goose_Bay|Whitehorse|Dawson|Yellowknife|Iqaluit|Rankin_Inlet|Resolute|Cambridge_Bay|Swift_Current|Atikokan|Creston|Dawson_Creek|Fort_Nelson|Inuvik|Thunder_Bay|Nipigon|Rainy_River|Pangnirtung)")
    /** Whether a time zone is in the United States or Canada (their band plans put 380 to 420 MHz federal). */
    fun northAmericaZone(zone: String): Boolean = Regex("^(US|Canada)/").containsMatchIn(zone) || zone == "Pacific/Honolulu" || zone == "Pacific/Guam" || NA_ZONES.containsMatchIn(zone)
    fun bandsFor(zone: String): List<FleetBand> = if (northAmericaZone(zone)) NA else WORLD

    /**
     * The VHF and UHF ham bands Dispatch keeps out of: the US plan in North America (Repeaters' own), and where 70 cm is
     * 430 to 440 MHz elsewhere (ITU Regions 1 and 3; 144 to 148 MHz covers the 2 m band of every region).
     */
    val HAM_NA: List<LongRange> = listOf(28_000_000L..29_700_000L, 50_000_000L..54_000_000L, 144_000_000L..148_000_000L, 222_000_000L..225_000_000L, 420_000_000L..450_000_000L, 902_000_000L..928_000_000L, 1_240_000_000L..1_300_000_000L)
    val HAM_WORLD: List<LongRange> = listOf(28_000_000L..29_700_000L, 50_000_000L..54_000_000L, 144_000_000L..148_000_000L, 430_000_000L..440_000_000L, 1_240_000_000L..1_300_000_000L)
    fun inHamBand(hz: Long, na: Boolean): Boolean = (if (na) HAM_NA else HAM_WORLD).any { hz >= it.first && hz <= it.last }

    /**
     * The band the receiver is on: the one of the window it was sent to when the center is within 2 MHz of it, else the
     * band holding the center, else the nearest one within 2 MHz. (The first band within 2 MHz of the center used to win,
     * so a window at the bottom of T-band showed as UHF, and one at the top of VHF LO as VHF.)
     */
    fun bandAt(bands: List<FleetBand>, hz: Long, windowBand: String = ""): FleetBand? {
        fun near(b: FleetBand) = hz >= b.lo - 2_000_000L && hz <= b.hi + 2_000_000L
        val w = if (windowBand.isNotEmpty()) bands.firstOrNull { it.id == windowBand } else null
        if (w != null && near(w)) return w
        bands.firstOrNull { hz >= it.lo && hz <= it.hi }?.let { return it }
        var best: FleetBand? = null; var d = Long.MAX_VALUE
        for (b in bands) { val e = if (hz < b.lo) b.lo - hz else hz - b.hi; if (e <= 2_000_000L && e < d) { d = e; best = b } }
        return best ?: w
    }
}

/**
 * Ranges the listener added by hand: scanned alongside the built-in bands, pickable and droppable the same way, and
 * never kept out for being a ham band (the listener chose them). Up to eight; a custom id is "C" plus its creation
 * time, so it survives one being dropped. And ONE FREQ: one frequency pinned to one protocol. Twin of web main.ts.
 */
object FleetCustom {
    const val MAX = 8
    const val RANGE_ERR = "Check the numbers: low and high from 25 to 1300 MHz with high above low, at least 25 kHz apart, and up to eight ranges."
    const val FORCE_ERR = "Enter a frequency from 25 to 1300 MHz, then pick a protocol."
    /** The protocols a single frequency can be pinned to (internal class, chip label); "" is AUTO, back to the scan. */
    val FORCE_PROTOS: List<Pair<String, String>> = listOf("" to "AUTO", "P25" to "P25", "P25 PHASE 2 TDMA" to "P25 P2", "DMR" to "DMR", "NXDN" to "NXDN", "TETRA" to "TETRA")
    fun forceLabel(proto: String): String = FORCE_PROTOS.firstOrNull { it.first == proto }?.second ?: proto

    /** A range's chip label, in whole MHz where it is whole, three places where it is not. */
    fun rangeLabel(lo: Long, hi: Long): String {
        fun mhz(hz: Long) = if (hz % 1_000_000L == 0L) "${hz / 1_000_000L}" else String.format(java.util.Locale.US, "%.3f", hz / 1e6)
        return "${mhz(lo)}–${mhz(hi)}"
    }
    fun band(id: String, lo: Long, hi: Long): FleetBand { val l = rangeLabel(lo, hi); return FleetBand(id, "CUSTOM $l", lo, hi, l) }
    /** Whether a new range may be added to [count] kept ones. */
    fun rangeOk(lo: Long, hi: Long, count: Int): Boolean = lo >= 25_000_000L && hi <= 1_300_000_000L && hi - lo >= 25_000L && count < MAX
    fun forceOk(hz: Long): Boolean = hz in 25_000_000L..1_300_000_000L
    /** MHz typed ("420", "420,5") to Hz, or null. */
    fun parseMhz(text: String): Long? {
        val v = text.trim().replace(',', '.'); if (v.isEmpty()) return null
        val d = v.toDoubleOrNull() ?: return null
        return if (d.isFinite()) Math.round(d * 1e6) else null
    }

    /** As kept: [{"id","lo","hi"}]. */
    fun toJson(list: List<FleetBand>): String = org.json.JSONArray(list.map { org.json.JSONObject().put("id", it.id).put("lo", it.lo).put("hi", it.hi) }).toString()
    fun fromJson(text: String?): List<FleetBand> = runCatching {
        val a = org.json.JSONArray(text ?: return emptyList())
        (0 until a.length()).mapNotNull { i ->
            val r = a.optJSONObject(i) ?: return@mapNotNull null
            val id = r.optString("id"); val lo = Math.round(r.optDouble("lo")); val hi = Math.round(r.optDouble("hi"))
            if (id.isEmpty() || lo <= 0 || hi <= lo) null else band(id, lo, hi)
        }.take(MAX)
    }.getOrDefault(emptyList())
    fun forceToJson(f: ForceProto): String = org.json.JSONObject().put("hz", f.hz).put("proto", f.proto).toString()
    fun forceFromJson(text: String?): ForceProto? = runCatching {
        val o = org.json.JSONObject(text ?: return null); val hz = Math.round(o.optDouble("hz")); val p = o.optString("proto")
        if (hz > 0 && p.isNotEmpty()) ForceProto(hz, p) else null
    }.getOrNull()
}
