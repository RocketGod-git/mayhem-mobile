/**
 * Brand marks for the ProtoPirate tags, detail readout and map pins. Logo outlines and official brand colors come
 * from the simple-icons project (CC0 1.0), loaded from assets/brand-logos.json - the same data the web and Apple
 * apps draw, so all three platforms show identical marks. Makes without an icon fall back to the styled text emblem.
 */
package com.rocketgod.mayhem.core.r433

import android.content.Context
import org.json.JSONObject

object BrandLogos {
    /** A brand mark: its title, its brand color (ARGB), and the 24-unit SVG path to draw. */
    data class Logo(val title: String, val hex: Long, val path: String)

    private val makeToSlug = HashMap<String, String>()
    private val logos = HashMap<String, Logo>()

    fun load(c: Context) {
        if (logos.isNotEmpty()) return
        try {
            val txt = c.assets.open("brand-logos.json").bufferedReader().use { it.readText() }
            val root = JSONObject(txt)
            val m2s = root.getJSONObject("makeToSlug")
            for (k in m2s.keys()) makeToSlug[k.uppercase()] = m2s.getString(k)
            val lj = root.getJSONObject("logos")
            for (slug in lj.keys()) {
                val o = lj.getJSONObject(slug)
                val hexStr = o.getString("hex").removePrefix("#")
                val rgb = hexStr.toLongOrNull(16) ?: 0x888888L
                logos[slug] = Logo(o.getString("title"), 0xFF000000L or rgb, o.getString("path"))
            }
        } catch (_: Exception) { }
    }

    /** The brand mark for one of our make names, or null when none exists. */
    fun of(make: String): Logo? {
        val slug = makeToSlug[make.uppercase()] ?: return null
        return logos[slug]
    }
}
