package com.rocketgod.mayhem.core

// same table as web/src/tx-bands.ts: testdata/vectors/tx-bands.json holds both to it. loHz is in a band, hiHz is not.
object TxBands {
    data class Band(val name: String, val loHz: Long, val hiHz: Long)

    private fun band(name: String, lo: Double, hi: Double) = Band(name, Math.round(lo * 1e6), Math.round(hi * 1e6))

    // the narrow emergency bands come before the bands that contain them, so the error names the narrow one
    val BLOCKED: List<Band> = listOf(
        band("121.5 MHz emergency", 121.4, 121.6),
        band("243 MHz emergency", 242.9, 243.1),
        band("aviation VHF", 108.0, 137.0),
        band("406 MHz beacons", 406.0, 406.1),
        band("1030 MHz SSR", 1025.0, 1035.0),
        band("1090 MHz ADS-B", 1085.0, 1095.0),
        band("GNSS L5/E5", 1164.0, 1215.0),
        band("GNSS L2/G2", 1215.0, 1240.0),
        band("GNSS L1/E1/G1", 1559.0, 1610.0),
        band("cell downlink B71", 617.0, 652.0),
        band("cell downlink B12/B13/B17", 729.0, 756.0),
        band("cell downlink B14/B20/B28", 758.0, 821.0),
        // band 5 starts at 869 MHz: 869-870 stays open for the 868/869 MHz LoRa sub-bands (Meshtastic EU, RU, PH)
        band("cell downlink B5", 870.0, 894.0),
        // band 8 starts at 925 MHz: 925-928 stays open for the 902-928 MHz ISM band (US LoRa, 33 cm)
        band("cell downlink B8", 928.0, 960.0),
        band("cell downlink B3", 1805.0, 1880.0),
        band("cell downlink B2/B25", 1930.0, 1995.0),
        band("cell downlink B1/B4/B66", 2110.0, 2200.0),
        band("cell downlink B7", 2620.0, 2690.0),
    )

    /** The first protected band that the span [loHz]..[hiHz] touches, or null. A single frequency is a span of zero width. */
    fun blocked(loHz: Long, hiHz: Long = loHz): Band? = BLOCKED.firstOrNull { loHz < it.hiHz && hiHz >= it.loHz }

    fun message(b: Band) = "blocked: ${b.name}. Allow protected bands in Settings"
}
