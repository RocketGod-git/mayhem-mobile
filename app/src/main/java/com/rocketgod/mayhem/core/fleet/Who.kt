package com.rocketgod.mayhem.core.fleet

import com.rocketgod.mayhem.core.atlas.AgencyHit
import com.rocketgod.mayhem.core.atlas.agencyKindText

/**
 * A call's agency as true data: the Agency Atlas candidate pinned to its system, else the best match for its system,
 * or for a call with no system, its own frequency. [own] is the listener's own name for the agency, shown labeled as
 * theirs and never shared. [src] is where the license row came from.
 */
data class CallAgency(val name: String, val kind: String, val call: String, val src: String, val own: String)

/**
 * Who is talking, the way Dispatch shows it on the ON AIR card, the live bar, the call rows and RECORDED (the same as
 * the web app): the talkgroup (with the listener's own name for it), the agency from the atlas, the talker (the alias
 * the radio sent and its unit ID). Pure: the atlas hits and the listener's names come in as functions.
 *
 * [hitsOf] a system's atlas candidates (null when the system is not in [snap]); [atHz] the candidates for a single
 * frequency; [pinOf] and [ownOf] the listener's pinned candidate and typed name for a system.
 */
class DispatchWho(
    private val snap: FleetSnap?,
    private val hitsOf: (String) -> List<AgencyHit>? = { null },
    private val atHz: (Long) -> List<AgencyHit> = { emptyList() },
    private val pinOf: (String) -> Agencies.Pin? = { null },
    private val ownOf: (String) -> String = { "" },
) {
    private val unitAliases: Map<String, String> by lazy { snap?.units.orEmpty().filter { it.alias.isNotEmpty() }.associate { it.key to it.alias } }
    private val hzCache = HashMap<Long, List<AgencyHit>>()

    /** The agency of a call on [sys] (or heard on [hz] with no system), or null when nothing is known. */
    fun agency(sys: String, hz: Long): CallAgency? {
        val known = sys.isNotEmpty() && snap?.systems?.any { it.key == sys } == true
        val own = if (known) ownOf(sys) else ""
        val pin = if (known) pinOf(sys) else null
        val hits = if (known) hitsOf(sys).orEmpty() else if (hz > 0) hzCache.getOrPut(hz) { atHz(hz) } else emptyList()
        return pick(hits, pin, own)
    }
    fun agency(c: CallRow): CallAgency? = agency(c.sys, c.hz)

    /** The alias the talking radio sent: the call's own, else the one its unit sent last. */
    fun alias(c: CallRow): String = c.alias.ifEmpty { if (c.src != 0) unitAliases["${c.sys}/${c.src}"] ?: "" else "" }

    /** The talker in a few words: the radio's alias and its unit ID, or the unit ID alone. */
    fun talker(c: CallRow): String { val a = alias(c); return if (a.isNotEmpty() && c.src != 0) "$a (${c.src})" else a.ifEmpty { if (c.src != 0) "UNIT ${c.src}" else "" } }

    /** Who is talking, in one line: the talkgroup (with the listener's name for it), the agency, the talker. */
    fun whoLine(c: CallRow): String {
        val ag = agency(c)
        return listOf(DispatchView.callWho(c), ag?.name?.ifEmpty { ag.own } ?: "", talker(c)).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    /**
     * The live bar's line while calls are on the air but none is heard: who, and why it is quiet. "" when no call is on
     * the air (the bar then says what it listens for).
     */
    fun silentText(calls: List<CallRow>): String {
        val air = calls.filter { it.onAir && it.kind == "call" && !it.outside }
        if (air.isEmpty()) return ""
        fun named(cs: List<CallRow>) = cs.filter { it.tg != 0 } + cs.filter { it.tg == 0 }
        fun who(cs: List<CallRow>) = if (cs[0].tg != 0) "${whoLine(cs[0])}${if (cs.size > 1) ", and ${cs.size - 1} more" else ""}" else if (cs.size == 1) "a call" else "${cs.size} calls"
        val quiet = named(air.filter { !it.encrypted && !it.muted }); val enc = named(air.filter { it.encrypted }); val muted = air.filter { it.muted && !it.encrypted }
        if (quiet.isNotEmpty()) return "${who(quiet)} on the air, voice not heard yet"
        if (enc.isNotEmpty()) return "${who(enc)} on the air, encrypted, not played"
        return "${who(muted)} on the air, muted"
    }

    companion object {
        /** The agency from the atlas hits: the pinned one among them, else the best; else the pin as kept; else the listener's own name. */
        fun pick(hits: List<AgencyHit>, pin: Agencies.Pin?, own: String): CallAgency? {
            val m = (if (pin != null) hits.firstOrNull { it.key == pin.key } else null) ?: hits.firstOrNull()
            if (m != null) return CallAgency(m.name, m.kind, m.call, m.source, own)
            if (pin != null) return CallAgency(pin.name, pin.kind, "", "", own)
            return if (own.isNotEmpty()) CallAgency("", "", "", "", own) else null
        }
        /** The kind as the who line spells it: "Public safety" ("" for other or not known). */
        fun kindText(k: String): String { val t = if (k.isEmpty() || k == "other") "" else agencyKindText(k); return if (t.isEmpty() || t == "other") "" else t.replaceFirstChar { it.uppercase() } }
        /** Frequency in MHz with four decimals, five when the fifth is not zero (6.25 kHz channels). */
        fun mhz4(hz: Long): String { if (hz <= 0) return "-"; val t = "%.5f".format(java.util.Locale.US, hz / 1e6); return if (t.endsWith("0")) t.dropLast(1) else t }
        /** How long ago, short ("now", "12 s", "3 min", "2 h"); "" for a time never stamped (negative). */
        fun ago(ms: Long): String = when {
            ms < 0 -> ""
            ms < 2_000 -> "now"
            ms < 60_000 -> "${ms / 1000} s"
            ms < 3_600_000 -> "${ms / 60_000} min"
            else -> "${ms / 3_600_000} h"
        }
        /** The same as text: "3 min ago", "now", or "" when the time is not known. */
        fun agoText(ms: Long): String = ago(ms).let { if (it.isEmpty() || it == "now") it else "$it ago" }
        /** A CW ID chip's time: how long ago, or "" when it was never stamped (0) or is more than 30 days off. */
        fun idAgo(ago: Long): String = if (ago in 0 until 30L * 86_400_000) ago(ago) else ""
    }
}
