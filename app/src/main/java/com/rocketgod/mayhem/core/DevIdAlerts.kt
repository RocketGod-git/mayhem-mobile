package com.rocketgod.mayhem.core

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONObject

/** A notable device heard for the first time this session: [app] "btle" or "wlan", [key] the card key to select. */
data class DevSighting(val app: String, val key: String, val title: String, val hit: DevHit)

/**
 * The Bluetooth and Wi-Fi apps' notable alerts: the per-category switches (one store for both apps, persisted like the
 * Flights alerts) and the first-seen banner event, once per device per session. Quiet categories (home cams, health
 * devices) are listed but never announced. Web: devAlerts in main.ts.
 */
object DevIdAlerts {
    private const val PREFS = "mayhem"
    private const val KEY = "devid.alerts"
    private var ctx: Context? = null
    private val alerts = DevCat.entries.associateWith { it.alert }.toMutableMap()
    // announced once PER SESSION (never persisted, so a relaunch re-arms the banners)
    private val seen = ConcurrentHashMap.newKeySet<String>()
    private val _sightings = MutableSharedFlow<DevSighting>(extraBufferCapacity = 16)
    val sightings: SharedFlow<DevSighting> = _sightings.asSharedFlow()

    @Synchronized
    fun bind(c: Context) {
        if (ctx != null) return
        ctx = c.applicationContext
        val raw = ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getString(KEY, null) ?: return
        runCatching { val o = JSONObject(raw); for (cat in DevCat.entries) if (o.has(cat.name)) alerts[cat] = o.getBoolean(cat.name) }
    }

    /** Whether this category's first-seen banner is on (never for a quiet one). */
    fun isAlerted(cat: DevCat): Boolean = !cat.quiet && (alerts[cat] ?: cat.alert)
    @Synchronized
    fun setAlerted(cat: DevCat, on: Boolean) {
        alerts[cat] = on
        val o = JSONObject(); for (c in DevCat.entries) o.put(c.name, alerts[c])
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putString(KEY, o.toString())?.apply()
    }

    /** Queue the banner for [hit] if its category is on and this device has not been announced this session. */
    fun announce(app: String, key: String, title: String, hit: DevHit) {
        if (isAlerted(hit.cat) && seen.add("$app:$key")) _sightings.tryEmit(DevSighting(app, key, title, hit))
    }
}
