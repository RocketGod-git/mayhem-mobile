package com.rocketgod.mayhem.core.fleet

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * Talkgroup names: who is talking. Kept per system key (a P25 WACN and system, a DMR network, and so on), so the same
 * talkgroup number on two systems can differ; a name set while the system is unknown is kept under [ANY] and used as
 * the fallback. Names come from the talkgroup card's NAME field or from a CSV a system card imports ([parseCsv]).
 * Everywhere a talkgroup shows it reads "NAME · TG 1234" when a name is known ([label]).
 */
object TgNames {
    /** The key a name set with no system is kept under, used when the system has no name of its own. */
    const val ANY = "*"
    /** Longest name kept. */
    const val MAX_LEN = 80
    @Volatile private var map: Map<String, Map<Int, String>> = emptyMap()
    private val _version = MutableStateFlow(0)
    /** Bumped on every change, so the screen redraws the names. */
    val version: StateFlow<Int> = _version.asStateFlow()
    /** Called after every change (the app keeps the names on the device). */
    @Volatile var onChange: (() -> Unit)? = null

    fun all(): Map<String, Map<Int, String>> = map
    /** The talkgroup's name on [sys] (else the one kept under [ANY]), or "". */
    fun name(sys: String, tg: Int): String = map[sys.ifEmpty { ANY }]?.get(tg) ?: map[ANY]?.get(tg) ?: ""
    /** How many talkgroups [sys] has names for. */
    fun count(sys: String): Int = map[sys.ifEmpty { ANY }]?.size ?: 0
    /** "NAME · TG 1234" when a name is known, else "TG 1234" (the number as the system's radios show it). */
    fun label(sys: String, tg: Int): String {
        val n = name(sys, tg); val t = "TG ${DispatchView.tgText(sys, tg)}"
        return if (n.isEmpty()) t else "$n · $t"
    }

    private fun clean(name: String): String = name.replace(Regex("\\s+"), " ").trim().take(MAX_LEN).trim()
    /** Names one talkgroup (an empty name clears it). */
    @Synchronized fun set(sys: String, tg: Int, name: String) {
        val k = sys.ifEmpty { ANY }; val n = clean(name)
        val m = LinkedHashMap(map[k] ?: emptyMap())
        if (n.isEmpty()) m.remove(tg) else m[tg] = n
        map = LinkedHashMap(map).apply { if (m.isEmpty()) remove(k) else put(k, m) }
        changed()
    }
    /** Adds the names of an import to [sys]; returns how many were named. */
    @Synchronized fun merge(sys: String, names: Map<Int, String>): Int {
        val k = sys.ifEmpty { ANY }
        val m = LinkedHashMap(map[k] ?: emptyMap()); var n = 0
        for ((tg, raw) in names) { val v = clean(raw); if (tg > 0 && v.isNotEmpty()) { m[tg] = v; n++ } }
        if (n == 0) return 0
        map = LinkedHashMap(map).apply { put(k, m) }
        changed()
        return n
    }
    @Synchronized fun clearAll() { map = emptyMap(); changed() }
    private fun changed() { _version.value = _version.value + 1; onChange?.invoke() }

    /** As kept on the device: {"<system key>": {"<tg>": "<name>"}}. */
    fun toJson(): String {
        val o = JSONObject()
        for ((k, m) in map) { val x = JSONObject(); for ((tg, n) in m) x.put(tg.toString(), n); o.put(k, x) }
        return o.toString()
    }
    /** Loads what [toJson] kept (without calling [onChange]). */
    @Synchronized fun load(json: String?) {
        val out = LinkedHashMap<String, Map<Int, String>>()
        runCatching {
            val o = JSONObject(json ?: return@runCatching)
            for (k in o.keys()) {
                val x = o.optJSONObject(k) ?: continue; val m = LinkedHashMap<Int, String>()
                for (t in x.keys()) { val tg = t.toIntOrNull() ?: continue; val n = clean(x.optString(t)); if (tg > 0 && n.isNotEmpty()) m[tg] = n }
                if (m.isNotEmpty()) out[k] = m
            }
        }
        map = out; _version.value = _version.value + 1
    }

    // ------------------------------------------------------------------------------------------------ CSV import
    /** Header names (lowercase, letters and digits only) that hold the talkgroup number, best first. */
    private val NUM_COLS = listOf("decimal", "dec", "tgid", "talkgroupid", "talkgroup", "tg", "tgiddec", "value", "id", "groupid", "radioid")
    /** Header names that hold the name: Alpha Tag first, then the description, then an alias or plain name. */
    private val NAME_COLS = listOf("alphatag", "alpha", "description", "desc", "alias", "aliasname", "name", "label", "tgname", "talkgroupname")
    private fun norm(h: String) = h.lowercase().replace(Regex("[^a-z0-9]"), "")
    /**
     * A whole number in a cell: "1234", or the first number that stands on its own in "P25 TG 1234" or
     * "Talkgroup:1234" (a whole token of digits, never part of a word like P25); 0 when none.
     */
    fun numIn(s: String): Int = Regex("(?<![A-Za-z0-9])\\d{1,9}(?![A-Za-z0-9])").find(s)?.value?.toInt() ?: 0

    /**
     * Talkgroup names out of a CSV export, worldwide formats alike:
     *  - RadioReference talkgroups: Decimal, Hex, Alpha Tag, Mode, Description, Tag, Category
     *  - Uniden and Trunk-Recorder talkgroup files, the same columns, with a header or without one
     *  - SDRTrunk alias exports: a Name or Alias column with a Talkgroup, Value or ID column
     *  - any file whose header names a number and a name column (case does not matter)
     *  - a headerless number,name file
     * The name is the Alpha Tag, else the Description, else the alias or name. Comma, semicolon or tab separated.
     */
    fun parseCsv(text: String): Map<Int, String> {
        val rows = csvRows(text.removePrefix("﻿")).map { r -> r.map { it.trim() } }.filter { r -> r.any { it.isNotEmpty() } }
        val out = LinkedHashMap<Int, String>()
        if (rows.isEmpty()) return out
        fun add(tg: Int, name: String) { val v = name.replace(Regex("\\s+"), " ").trim(); if (tg > 0 && v.isNotEmpty()) out[tg] = v }
        val head = rows[0].map { norm(it) }
        val ni = NUM_COLS.firstNotNullOfOrNull { w -> head.indexOf(w).takeIf { it >= 0 } } ?: -1
        val nameCols = NAME_COLS.map { head.indexOf(it) }.filter { it >= 0 && it != ni }
        if (ni >= 0 && nameCols.isNotEmpty()) {
            for (c in rows.drop(1)) add(numIn(c.getOrElse(ni) { "" }), nameCols.map { c.getOrElse(it) { "" } }.firstOrNull { it.isNotBlank() } ?: "")
            return out
        }
        // no header: a Trunk-Recorder row (decimal, the same number in hex, alpha tag, mode, description...) or number,name
        for (c in rows) {
            val n = c[0].takeIf { it.matches(Regex("\\d{1,9}")) }?.toInt() ?: 0
            if (n == 0) continue
            val tr = c.size >= 3 && c[1].matches(Regex("(?i)[0-9a-f]{1,8}")) && c[1].toLong(16) == n.toLong()
            add(n, if (tr) c[2].ifEmpty { c.getOrElse(4) { "" } } else c.getOrElse(1) { "" })
        }
        return out
    }
    /** CSV rows: quoted fields (with doubled quotes and line breaks inside), the separator the first line uses most. */
    fun csvRows(text: String): List<List<String>> {
        val first = text.lineSequence().firstOrNull { it.isNotBlank() } ?: return emptyList()
        val sep = listOf(',', ';', '\t').maxByOrNull { c -> first.count { it == c } }?.takeIf { c -> first.count { it == c } > 0 } ?: ','
        val rows = ArrayList<List<String>>(); var row = ArrayList<String>(); val f = StringBuilder(); var q = false; var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (q) {
                if (ch == '"') { if (i + 1 < text.length && text[i + 1] == '"') { f.append('"'); i++ } else q = false } else f.append(ch)
            } else when (ch) {
                '"' -> q = true
                sep -> { row.add(f.toString()); f.setLength(0) }
                '\r' -> {}
                '\n' -> { row.add(f.toString()); f.setLength(0); rows.add(row); row = ArrayList() }
                else -> f.append(ch)
            }
            i++
        }
        if (f.isNotEmpty() || row.isNotEmpty()) { row.add(f.toString()); rows.add(row) }
        return rows
    }
}
