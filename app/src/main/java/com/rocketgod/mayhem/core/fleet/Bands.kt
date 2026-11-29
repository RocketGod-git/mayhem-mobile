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
