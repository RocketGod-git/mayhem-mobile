package com.rocketgod.mayhem.core

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What a screen that uses location shows: nothing (location in use, a grid set by hand, or put away), or the card. */
enum class LocationAsk { USE, MANUAL, HIDDEN, ASK, DENIED, BLOCKED }

/**
 * The one decision every location screen follows. [asked]: the system dialog was shown before. [rationale]: Android's
 * shouldShowRequestPermissionRationale, false both before the first ask and once Android stops showing the dialog.
 */
fun locationAsk(granted: Boolean, manual: Boolean, dismissed: Boolean, asked: Boolean, rationale: Boolean): LocationAsk = when {
    granted -> LocationAsk.USE
    manual -> LocationAsk.MANUAL
    dismissed -> LocationAsk.HIDDEN
    !asked -> LocationAsk.ASK
    rationale -> LocationAsk.DENIED
    else -> LocationAsk.BLOCKED
}

internal fun canUseCaptureLocation(current: MayhemApp?, granted: Boolean): Boolean =
    current == MayhemApp.PROTOPIRATE && granted

/** Why each screen wants the position and where it goes, written from what the code does with it. */
val LOCATION_WHY: Map<MayhemApp, String> = mapOf(
    MayhemApp.ADSB to "Flights uses your position to place an aircraft from a single message, center the map and show how far each aircraft is. It stays on this device.",
    MayhemApp.UAT to "Flight UAT uses your position to center the map and show how far each aircraft, airport and weather report is. It stays on this device.",
    MayhemApp.ACARS to "Flight Msgs uses your position to center the map and drop aircraft positions that cannot be right. It stays on this device.",
    MayhemApp.VDL2 to "Flight Msgs uses your position to center the map and drop aircraft positions that cannot be right. It stays on this device.",
    MayhemApp.HFDL to "Flight Msgs uses your position to pick the HFDL ground stations you can hear and to center the map. It stays on this device.",
    MayhemApp.AIRBAND to "Airband uses your position to list the airports near you and their channels. It downloads airport data for the one-degree squares around you (about 100 km) from rocketgod.dev, and your exact position stays on this device.",
    MayhemApp.MILITARY to "Military uses your position to name the UHF channels of the airfields near you. It downloads airfield data for the one-degree squares around you (about 100 km) from rocketgod.dev, and your exact position stays on this device.",
    MayhemApp.FLEET to "Dispatch uses your position to find the agencies near you and to center the map. It downloads license data for the one-degree squares around you (about 100 km) from rocketgod.dev, and your exact position stays on this device.",
    MayhemApp.HD to "HD Radio uses your position to center the map and show how far the transmitter is. It stays on this device.",
    MayhemApp.AIS to "Ships uses your position to center the map and show how far each ship is. It stays on this device.",
    MayhemApp.CELL to "Cell uses your position to pick the cell bands used where you are and show whether you are inside an alert area. It stays on this device.",
    MayhemApp.APRS to "Ham Map uses your position to center the map and show how far each station is. It stays on this device.",
    MayhemApp.HAM to "Ham Radio uses your position as your grid when none is set in Settings, to show how far each contact is. It stays on this device, except in a log you save, which holds that 6-character grid (about 5 km).",
    MayhemApp.JS8 to "JS8 uses your position as your grid when none is set in Settings, to center the map. A heartbeat or CQ you send puts its 4-character grid (about 100 by 200 km) on the air.",
    MayhemApp.LORA to "Mesh uses your position to pick your area's channels and show how far each node is. To find the country, the phone's geocoder service is sent your position rounded to the nearest whole degree (about 110 km).",
    MayhemApp.SAT to "Satellites uses your position to predict passes and work out look angles and Doppler. It stays on this device.",
    MayhemApp.SONDES to "Weather Balloons uses your position to list the launch sites near you, center the map and show how far each balloon is. It stays on this device.",
    MayhemApp.ERT to "Utility Meters uses your position to center the map. It stays on this device.",
    MayhemApp.BTLE to "Bluetooth uses your position to tell when a device keeps moving along with you. It stays on this device.",
)

/** The screens where a grid square set in Settings stands in for the position. */
val LOCATION_GRID_APPS = setOf(MayhemApp.HAM, MayhemApp.JS8, MayhemApp.APRS)

/** The only place a screen asks for location: the card's button, the "Not now" kept per screen, and the answer. */
object LocationGate {
    private val PERMS = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    private var prefs: android.content.SharedPreferences? = null
    /** Bumped on every change the card should redraw for (an answer, a "Not now", a return from the app settings). */
    private val _rev = MutableStateFlow(0)
    val rev: StateFlow<Int> = _rev.asStateFlow()

    fun init(ctx: Context) {
        if (prefs == null) prefs = ctx.applicationContext.getSharedPreferences("geo", Context.MODE_PRIVATE)
    }
    // "askedPrecise" is what earlier versions kept after asking at app start
    private fun asked(): Boolean = prefs?.let { it.getBoolean("asked", false) || it.getBoolean("askedPrecise", false) } ?: false
    private fun dismissed(app: MayhemApp): Boolean = prefs?.getStringSet("notNow", emptySet())?.contains(app.name) == true

    private fun activity(ctx: Context): Activity? {
        var c: Context? = ctx
        while (c is android.content.ContextWrapper && c !is Activity) c = c.baseContext
        return c as? Activity
    }

    fun decide(ctx: Context, app: MayhemApp): LocationAsk {
        init(ctx)
        val a = activity(ctx)
        val rationale = a != null && PERMS.any { a.shouldShowRequestPermissionRationale(it) }
        val manual = app in LOCATION_GRID_APPS && Station.info.value.grid.isNotBlank()
        return locationAsk(Geo.granted(ctx), manual, dismissed(app), asked(), rationale)
    }

    /** "Use my location": the system dialog, or the app's settings page once Android no longer shows it. */
    fun use(ctx: Context, app: MayhemApp) {
        if (decide(ctx, app) == LocationAsk.BLOCKED) { openSettings(ctx); return }
        val a = activity(ctx) ?: return
        prefs?.edit { putBoolean("asked", true) }
        (a as? Geo.Asker)?.askLocation(PERMS)
    }

    /** The dialog answered: location starts if allowed, and the card says so if not. */
    fun answered(ctx: Context) {
        Geo.start(ctx)
        _rev.value++
    }

    fun notNow(app: MayhemApp) {
        val p = prefs ?: return
        p.edit { putStringSet("notNow", p.getStringSet("notNow", emptySet()).orEmpty() + app.name) }
        _rev.value++
    }

    /** A screen's locate or map control: the card comes back if it was put away. */
    fun reopen(app: MayhemApp?) {
        val p = prefs ?: return
        val s = p.getStringSet("notNow", emptySet()).orEmpty()
        if (app == null || app.name !in s) return
        p.edit { putStringSet("notNow", s - app.name) }
        _rev.value++
    }

    /** Back from the app settings or another app: the permission may have changed. */
    fun recheck() { _rev.value++ }

    private fun openSettings(ctx: Context) {
        runCatching { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))) }
            .onFailure { com.rocketgod.mayhem.Diag.log("location: could not open the app settings (${it.message})") }
    }
}
