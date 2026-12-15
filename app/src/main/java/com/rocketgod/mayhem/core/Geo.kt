package com.rocketgod.mayhem.core

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat
import com.rocketgod.mayhem.Diag
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The phone's own position: the CPR reference that lets ADS-B place an aircraft from a single position frame
 * (dump1090 decodeCPRrelative), the spot the map centers on before any aircraft shows up, and where Dispatch looks up
 * the agencies around you. That last one needs the precise position: an approximate one can name the next county's.
 */
object Geo {
    private val _fix = MutableStateFlow<Pair<Double, Double>?>(null)
    val fix: StateFlow<Pair<Double, Double>?> = _fix.asStateFlow()
    private var listening = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) { set(l) }
        @Deprecated("Deprecated in Java") override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private const val PREFS = "geo"
    private var prefs: android.content.SharedPreferences? = null
    private var app: Context? = null
    /** The last position this device reported, kept between visits (null when there never was one). */
    @Volatile private var last: Pair<Double, Double>? = null

    /** Load the last position known, so a map can open there before (or without) a fix. */
    fun init(ctx: Context) {
        if (prefs != null) return
        app = ctx.applicationContext
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).also { prefs = it }
        val la = p.getString("lat", null)?.toDoubleOrNull(); val lo = p.getString("lon", null)?.toDoubleOrNull()
        if (la != null && lo != null && la.isFinite() && lo.isFinite()) last = la to lo
    }
    fun lastKnownPos(): Pair<Double, Double>? = last
    /** Rough middles of the US time zones, for a device that has never reported a position. */
    private val ZONE_MIDS = mapOf(
        "America/Los_Angeles" to (36.0 to -120.0), "America/Phoenix" to (33.5 to -112.0), "America/Denver" to (39.7 to -105.0), "America/Boise" to (43.6 to -116.2),
        "America/Chicago" to (38.0 to -92.0), "America/New_York" to (40.0 to -77.0), "America/Detroit" to (42.5 to -84.0), "America/Indiana/Indianapolis" to (39.8 to -86.2),
        "America/Anchorage" to (61.2 to -149.9), "Pacific/Honolulu" to (21.3 to -157.9), "America/Puerto_Rico" to (18.2 to -66.5),
    )
    /** The region this device's time zone points at, or null outside the table. */
    fun zoneGuess(): Pair<Double, Double>? = runCatching { ZONE_MIDS[java.util.TimeZone.getDefault().id] }.getOrNull()
    fun saveLastPos(p: Pair<Double, Double>) {
        last = p
        prefs?.edit()?.putString("lat", p.first.toString())?.putString("lon", p.second.toString())?.apply()
    }

    /** A fix less certain than this (meters) is a guess from the network, not where you are: it is never used or kept. */
    const val ROUGH_M = 5_000f
    private var roughLogged = false

    private fun set(l: Location) {
        if (l.hasAccuracy() && l.accuracy > ROUGH_M) {
            if (!roughLogged) { roughLogged = true; Diag.log("location only approximate (about %.0f km), not used".format(l.accuracy / 1000f)) }
            return
        }
        val first = _fix.value == null
        _fix.value = l.latitude to l.longitude
        saveLastPos(l.latitude to l.longitude)
        // the log reaches shared dumps and crash emails: no coordinates in it
        if (first) Diag.log("GPS fix for single-frame CPR" + if (l.hasAccuracy()) " (±%.0f m)".format(l.accuracy) else "")
    }

    // the geocoder is a network service: it is told only the nearest whole degree (about 110 km)
    fun coarse(lat: Double, lon: Double): Pair<Double, Double> = Math.round(lat).toDouble() to Math.round(lon).toDouble()

    /**
     * The country the position is in (the LoRa app's local presets follow it): looked up again only when the rounded
     * position changes, so the geocoder is barely used. Off the main thread: the lookup blocks on the network.
     */
    private var countryAt: Pair<Double, Double>? = null
    private val geocoding = java.util.concurrent.atomic.AtomicBoolean(false)
    fun countryFor(pos: Pair<Double, Double>) {
        val ctx = app ?: return
        val c = coarse(pos.first, pos.second)
        if (c == countryAt) return
        if (!android.location.Geocoder.isPresent() || !geocoding.compareAndSet(false, true)) return
        countryAt = c
        kotlin.concurrent.thread(isDaemon = true, name = "geo-country") {
            try {
                val g = android.location.Geocoder(ctx, java.util.Locale.US)
                @Suppress("DEPRECATION")
                val cc = countryNear(pos, c) { lat, lon -> g.getFromLocation(lat, lon, 1)?.firstOrNull()?.countryCode }
                if (!cc.isNullOrEmpty()) com.rocketgod.mayhem.core.lora.LoraLocal.gpsCountry = cc.uppercase(java.util.Locale.US)
            } catch (e: Exception) {
                // no network or no geocoder backend: try again on the next fix
                countryAt = null
                Diag.log("location: country lookup failed (${e.message})")
            } finally { geocoding.set(false) }
        }
    }

    // a rounded point at sea asks all 8 whole-degree neighbours, in an order the fix never changes: the nearest with a country wins
    fun countryNear(fix: Pair<Double, Double>, c: Pair<Double, Double>, lookup: (Double, Double) -> String?): String? {
        lookup(c.first, c.second)?.takeIf { it.isNotEmpty() }?.let { return it }
        val k = Math.cos(Math.toRadians(fix.first))
        var best: String? = null; var bestD = Double.MAX_VALUE
        for (dLat in -1..1) for (dLon in -1..1) {
            if (dLat == 0 && dLon == 0) continue
            val lat = c.first + dLat
            if (lat < -90 || lat > 90) continue
            val lon = c.second + dLon
            val cc = lookup(lat, if (lon > 180) lon - 360 else if (lon < -180) lon + 360 else lon)?.takeIf { it.isNotEmpty() } ?: continue
            val d = (lat - fix.first) * (lat - fix.first) + (lon - fix.second) * (lon - fix.second) * k * k
            if (d < bestD) { bestD = d; best = cc }
        }
        return best
    }

    fun granted(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    // MainActivity asks through the ActivityResult contract, so a refused tap can point to the app's settings
    interface Asker { fun askLocation(perms: Array<String>, tapped: Boolean) }

    /** Ask for it from a screen that wants it (ADS-B, AIS, APRS); only when it is not already allowed. */
    fun ask(ctx: Context, tapped: Boolean = false) {
        var c: Context? = ctx
        while (c is android.content.ContextWrapper && c !is Activity) c = c.baseContext
        if (c is Activity) request(c, tapped) else start(ctx)
    }

    fun precise(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    private var preciseAsked = false

    /**
     * Precise location, asked for when the app opens. Allowed only as approximate: asked again for precise once each time
     * the app opens (Android itself stops showing it after two refusals). Never allowed: asked once on the first open of
     * this version, then a no is remembered (Settings can still allow it). The result comes back through [start].
     */
    fun request(activity: Activity, tapped: Boolean = false) {
        val perms = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (precise(activity)) { start(activity); return }
        if (granted(activity)) {
            start(activity)
            if (preciseAsked) return
            preciseAsked = true
            (activity as? Asker)?.askLocation(perms, false)
            return
        }
        val p = activity.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!tapped && p.getBoolean("askedPrecise", false)) return
        p.edit().putBoolean("askedPrecise", true).apply()
        (activity as? Asker)?.askLocation(perms, tapped)
    }

    /** Use the last known fix right away and keep listening at a low rate. Safe to call repeatedly. */
    fun start(ctx: Context) {
        if (!granted(ctx)) return
        AdsbDecoder.refProvider = { _fix.value }
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        try {
            var best: Location? = null
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
                val l = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
                if (best == null || l.time > best.time) best = l
            }
            best?.let { set(it) }
            if (!listening) {
                listening = true
                for (p in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)) {
                    if (runCatching { lm.isProviderEnabled(p) }.getOrDefault(false))
                        runCatching { lm.requestLocationUpdates(p, 30_000L, 200f, listener, Looper.getMainLooper()) }
                }
            }
        } catch (e: SecurityException) {
            Diag.log("location: ${e.message}")
        }
        if (_fix.value == null) Diag.log("no GPS fix yet — ADS-B positions need even+odd frame pairs until one arrives")
    }

    fun stop() {
        if (!listening) return
        listening = false
        val lm = app?.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        runCatching { lm.removeUpdates(listener) }
    }
}
