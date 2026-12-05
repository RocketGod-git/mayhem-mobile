package com.rocketgod.mayhem.core

import com.rocketgod.mayhem.model.Aircraft

/**
 * Category of a notable aircraft. [priority] breaks a tie when one matches more than one and orders the list (higher =
 * more attention); [colorArgb] themes the chip, the card line, the banner and the map mark. Twin ports: web
 * dsp/adsb-notable.ts and NotableAircraft.swift carry the same categories, ranges and prefixes.
 */
enum class AircraftNotableCat(val label: String, val colorArgb: Long, val priority: Int) {
    EMERGENCY("EMERGENCY", 0xFFFF2A2A, 100),   // reserved squawk: red
    SPECIAL("SPECIAL", 0xFFFFC107, 90),        // Air Force One / Marine One / blimps / display teams: gold
    MILITARY("MILITARY", 0xFF6ABF4B, 80),      // mil ICAO block or mil callsign: olive green
    POLICE("POLICE / GOV", 0xFF42A5F5, 70),    // announced law-enforcement / government callsign: blue
    MEDEVAC("MEDEVAC", 0xFF2ECC71, 60);        // air ambulance / HEMS callsign: green

    companion object { fun fromLabel(l: String?): AircraftNotableCat? = entries.firstOrNull { it.label == l?.trim() } }
}

/** One classification result. [reason] is a short human phrase ("squawk 7700 · general emergency", "USAF airlift (Reach)"). */
data class AircraftNotableHit(val cat: AircraftNotableCat, val reason: String)

/**
 * Flags "notable" aircraft straight from the ADS-B fields we already decode (the ICAO24 address, the callsign and the
 * squawk) plus, for law enforcement, the registered operator from the cached [AircraftInfo] lookup. Identity
 * classification, not an RF sweep; a pure synchronous lookup safe to call from the decode path and in views alike.
 *
 * Confidence, high to low: a reserved squawk (EMERGENCY); a curated telephony prefix (SPECIAL / MILITARY / POLICE /
 * MEDEVAC); a military ICAO block (the canonical readsb / dump1090-fa table); then law enforcement by operator or an
 * N...PD registration.
 */
object NotableAircraft {

    // reserved squawks (ICAO-reserved worldwide)
    private val emergencySquawk = mapOf("7500" to "hijack", "7600" to "radio failure", "7700" to "general emergency")

    // military ICAO24 allocation ranges (inclusive, hex)
    private val milRanges = listOf(
        0x0A4000L..0x0A4FFFL, 0x33FF00L..0x33FFFFL, 0x350000L..0x37FFFFL, 0x3A8000L..0x3AFFFFL,
        0x3B0000L..0x3BFFFFL, 0x3EA000L..0x3EBFFFL, 0x3F4000L..0x3FBFFFL, 0x400000L..0x40003FL,
        0x43C000L..0x43CFFFL, 0x444000L..0x446FFFL, 0x44F000L..0x44FFFFL, 0x457000L..0x457FFFL,
        0x45F400L..0x45F4FFL, 0x468000L..0x4683FFL, 0x473C00L..0x473C0FL, 0x478100L..0x4781FFL,
        0x480000L..0x480FFFL, 0x48D800L..0x48D87FL, 0x497C00L..0x497CFFL, 0x498420L..0x49842FL,
        0x4B7000L..0x4B7FFFL, 0x4B8200L..0x4B82FFL, 0x506F32L..0x506F3FL, 0x70C070L..0x70C07FL,
        0x710258L..0x71028FL, 0x710380L..0x71039FL, 0x738A00L..0x738AFFL, 0x7CF800L..0x7CFAFFL,
        0x800200L..0x8002FFL, 0xADF7C8L..0xAFFFFFL, 0xC0CDF9L..0xC3FFFFL, 0xE40000L..0xE41FFFL,
    )

    // callsign telephony prefixes (same order as the web / Apple ports)
    private val milCall = listOf(
        "RCH" to "USAF airlift (Reach)", "CNV" to "US Navy",
        "EVAC" to "US aeromedical evacuation", "SNTRY" to "USAF AWACS (Sentry)",
        "GRZLY" to "USAF", "DOOM" to "USAF bomber", "SLAM" to "USAF", "QID" to "USAF",
        "RRR" to "RAF (Ascot)", "CFC" to "Canadian Forces", "GAF" to "German Air Force",
        "FAF" to "French Air Force", "IAM" to "Italian Air Force", "NAF" to "NATO",
        "ASY" to "Australian Air Force", "KAF" to "allied air force", "PLF" to "Polish Air Force",
    )
    private val specialCall = listOf(
        "AF1" to "Air Force One", "AF2" to "Air Force Two", "SAM" to "US Special Air Mission (VIP)",
        "SPAR" to "USAF VIP (SPAR)", "EXEC1F" to "Air Force One", "VENUS" to "Marine One (USMC VIP)",
        "GOODYEAR" to "Goodyear blimp", "BLIMP" to "airship", "SNOOPY" to "MetLife blimp",
        "BLUE" to "US Navy Blue Angels", "ANGEL" to "display team", "THUNDER" to "USAF Thunderbirds",
    )
    private val policeCall = listOf(
        "NPAS" to "UK police air service", "POLICE" to "police", "SHERIFF" to "sheriff",
        "OMAHA" to "US Customs & Border Protection", "CBP" to "US Customs & Border Protection",
        "HOMELAND" to "US DHS", "COASTGUARD" to "Coast Guard", "RESCUE" to "SAR / Coast Guard",
    )
    private val medevacCall = listOf(
        "LIFE" to "air ambulance", "MEDIC" to "air ambulance", "MERCY" to "air ambulance",
        "ANGEL1" to "air ambulance", "STARFLIGHT" to "air ambulance", "LIFEGUARD" to "medevac (lifeguard)",
        "MEDEVAC" to "medevac", "HEMS" to "helicopter EMS", "AIRMED" to "air ambulance",
    )

    // first category wins a shared key (special, then military, then police, then medevac)
    private val callMap: Map<String, AircraftNotableHit> = buildMap {
        for ((k, r) in specialCall) putIfAbsent(k, AircraftNotableHit(AircraftNotableCat.SPECIAL, r))
        for ((k, r) in milCall) putIfAbsent(k, AircraftNotableHit(AircraftNotableCat.MILITARY, r))
        for ((k, r) in policeCall) putIfAbsent(k, AircraftNotableHit(AircraftNotableCat.POLICE, r))
        for ((k, r) in medevacCall) putIfAbsent(k, AircraftNotableHit(AircraftNotableCat.MEDEVAC, r))
    }

    // longest token first (sortedByDescending is stable, so ties keep the concatenation order), so a longer specific
    // token is tested before a shorter prefix it contains (ANGEL1 before ANGEL, LIFEGUARD before LIFE)
    private val longestFirst: List<String> =
        (specialCall + milCall + policeCall + medevacCall).map { it.first }.distinct().sortedByDescending { it.length }

    // law enforcement by registered operator / registration
    private val leoOwner = listOf(
        "POLICE", "SHERIFF", "HIGHWAY PATROL", "STATE PATROL", "PUBLIC SAFETY", "LAW ENFORCEMENT", "CONSTABULARY",
        "TROOPER", "BORDER PROTECTION", "BORDER PATROL", "HOMELAND SECURITY", "BUREAU OF INVESTIGATION",
        "DRUG ENFORCEMENT", "MARSHALS SERVICE", "GENDARMERIE", "CARABINIERI", "GUARDIA CIVIL", "POLIZEI",
        "POLITIE", "POLICIA", "POLIZIA", "POLICJA",
    )

    private val npd = Regex("^N[1-9][0-9]{0,2}PD$")
    private val airline = Regex("^[A-Z]{3}[0-9]{1,4}[A-Z]{0,2}$")

    private fun normalized(s: String?): String? {
        if (s == null) return null
        val cs = s.trim().uppercase().replace(" ", "")
        return cs.ifEmpty { null }
    }

    /** True if the ICAO24 hex address sits in a military-reserved block. */
    fun isMilIcao(icao: String?): Boolean {
        val v = icao?.trim()?.toLongOrNull(16) ?: return false
        return milRanges.any { v in it }
    }

    /** Callsign prefix match: full string, then the de-numbered root ("RCH445" and "RCH 4" both reduce to "RCH"). */
    private fun matchCallsign(flight: String?): AircraftNotableHit? {
        val cs = normalized(flight) ?: return null
        var root = cs
        while (root.isNotEmpty() && root.last().isDigit()) root = root.dropLast(1)
        if (root.isEmpty()) root = cs
        for (key in longestFirst) if (cs == key || cs.startsWith(key) || root == key) callMap[key]?.let { return it }
        return null
    }

    private fun lawEnforcement(operator: String?, registration: String?): AircraftNotableHit? {
        if (operator != null) {
            val u = operator.uppercase()
            if (leoOwner.any { u.contains(it) }) return AircraftNotableHit(AircraftNotableCat.POLICE, operator)
        }
        val reg = normalized(registration)
        if (reg != null && npd.matches(reg)) return AircraftNotableHit(AircraftNotableCat.POLICE, "police registration $reg")
        return null
    }

    /** Airline-style callsign (SWA1234): scheduled carriers, which the background operator lookup skips. */
    fun isAirlineCallsign(flight: String?): Boolean = normalized(flight)?.let { airline.matches(it) } ?: false

    /**
     * Classify an aircraft from its decoded fields, or null if nothing notable. Priority: a reserved squawk always
     * wins; then a special / VIP / police / medevac / military callsign; then a military ICAO block; then law
     * enforcement by registered operator (once the lookup has it) or an N...PD registration.
     */
    fun classify(icao: String?, flight: String?, squawk: String?, operator: String? = null, registration: String? = null): AircraftNotableHit? {
        val sq = squawk?.trim()
        if (sq != null) emergencySquawk[sq]?.let { return AircraftNotableHit(AircraftNotableCat.EMERGENCY, "squawk $sq · $it") }
        matchCallsign(flight)?.let { return it }
        if (isMilIcao(icao)) return AircraftNotableHit(AircraftNotableCat.MILITARY, "military ICAO block")
        return lawEnforcement(operator, registration ?: flight)
    }

    fun classify(a: Aircraft, operator: String? = null, registration: String? = null): AircraftNotableHit? =
        classify(a.icao, a.flight, a.squawk, operator, registration)
}
