package com.rocketgod.mayhem.core.flipper

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.rocketgod.mayhem.usb.FlipperSerial
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Finds a Flipper Zero on the USB-OTG port and opens a [FlipperLink] to it, the same way [com.rocketgod.mayhem.core.crow.EvilCrow]
 * does for the Evil Crow: its own USB-permission action and a short-lived receiver, never touching MainActivity's SDR
 * flow. The Flipper is a sub-GHz radio front end, not an SDR; ProtoPirate and the Flipper app watch [link].
 */
object FlipperZero {
    private const val ACTION_PERMISSION = "com.rocketgod.mayhem.FLIPPER_USB_PERMISSION"

    private val _link = MutableStateFlow<FlipperLink?>(null)
    val link: StateFlow<FlipperLink?> = _link.asStateFlow()
    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status.asStateFlow()
    @Volatile private var asking = false
    @Volatile private var opening = false
    /** Runs the link's CLI calls (handshake, listen, stop) off the main thread. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var prefs: android.content.SharedPreferences? = null
    private val _hz = MutableStateFlow(433_920_000L)
    /** The frequency the Flipper listens on whenever it is connected (owner: if connected it should just work). */
    val hz: StateFlow<Long> = _hz.asStateFlow()

    private val _preset = MutableStateFlow(FlipperPreset.OOK650)
    /** The receive preset (AM or FM); FM needs the Mayhem TPP companion on the Flipper. Remembered. */
    val preset: StateFlow<FlipperPreset> = _preset.asStateFlow()

    private val _auto = MutableStateFlow(true)
    /**
     * AUTO (the default): one CC1101 hears one modulation at a time, where an SDR hears them all at once. So AUTO takes
     * turns, [AUTO_DWELL_MS] each on AM 650, FM 47.6, AM 650, FM 23.8 (AM twice: most remotes are AM), and stays on
     * whichever one just decoded for [AUTO_HOLD_MS]: a key decodes on its own modulation without anyone having to know
     * it (the Land Rover keys are FM 23.8, Ford and Kia FM 47.6, most remotes AM).
     */
    val auto: StateFlow<Boolean> = _auto.asStateFlow()
    private const val AUTO_DWELL_MS = 1500L
    private const val AUTO_HOLD_MS = 20_000L
    private var autoJob: kotlinx.coroutines.Job? = null

    fun setAuto(on: Boolean) {
        if (on != _auto.value) com.rocketgod.mayhem.Diag.log("flipper: modulation ${if (on) "AUTO (AM 650, FM 47.6, FM 23.8 in turn, holds on a decode)" else "manual"}")
        _auto.value = on
        prefs?.edit()?.putBoolean("auto", on)?.apply()
        if (!on) setPreset(_preset.value)
    }

    private fun runAuto(l: FlipperLink) {
        autoJob?.cancel()
        autoJob = scope.launch {
            val turns = listOf(FlipperPreset.OOK650, FlipperPreset.FSK476, FlipperPreset.OOK650, FlipperPreset.FSK238LR)
            var i = 0
            while (_link.value === l) {
                kotlinx.coroutines.delay(AUTO_DWELL_MS)
                if (!_auto.value || !l.companion.value || !l.listening.value) continue
                if (System.currentTimeMillis() - l.lastDecode.value < AUTO_HOLD_MS) continue   // stay where it decoded
                i = (i + 1) % turns.size
                l.setPreset(turns[i], quiet = true)
            }
        }
    }

    /** Receive with [p] from now on (FM only takes effect with the companion running), and remember it. Turns AUTO off. */
    fun setPreset(p: FlipperPreset) {
        if (_auto.value) { _auto.value = false; prefs?.edit()?.putBoolean("auto", false)?.apply() }
        _preset.value = p
        prefs?.edit()?.putString("preset", p.wire)?.apply()
        val l = _link.value ?: return
        scope.launch { l.setPreset(p) }
    }

    /** Listen on [hz] from now on, and remember it for the next connect. */
    fun tune(hz: Long) {
        _hz.value = hz
        prefs?.edit()?.putLong("hz", hz)?.apply()
        val l = _link.value ?: return
        scope.launch { l.startRx(hz) }
    }

    private fun usb(ctx: Context) = ctx.getSystemService(Context.USB_SERVICE) as UsbManager

    fun find(ctx: Context): UsbDevice? = runCatching { usb(ctx).deviceList.values.firstOrNull { FlipperSerial.isFlipper(it) } }.getOrNull()

    /** Open the Flipper, asking for USB permission first if needed. Safe to call again while connected. */
    fun connect(ctx: Context) {
        if (_link.value != null) return
        val app = ctx.applicationContext
        val d = find(app)
        if (d == null) { _status.value = "No Flipper Zero found. Plug it into the USB-OTG port with a data cable."; return }
        val mgr = usb(app)
        if (mgr.hasPermission(d)) { openDevice(app, d); return }
        if (asking) return
        asking = true
        _status.value = "Asking for USB permission"
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                asking = false
                runCatching { app.unregisterReceiver(this) }
                val dev = IntentCompat.getParcelableExtra(i, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                if (dev != null && i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) openDevice(app, dev)
                else _status.value = "USB permission denied. Replug and try again."
            }
        }
        ContextCompat.registerReceiver(app, rx, IntentFilter(ACTION_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        val pi = PendingIntent.getBroadcast(app, 1, Intent(ACTION_PERMISSION).setPackage(app.packageName), PendingIntent.FLAG_MUTABLE)
        mgr.requestPermission(d, pi)
    }

    /** Plugged in, or already on the port at launch: open it without waiting for CONNECT. */
    fun autoConnect(ctx: Context) {
        if (_link.value != null) return
        if (find(ctx.applicationContext) == null) return
        connect(ctx)
    }

    fun detached(d: UsbDevice) {
        if (!FlipperSerial.isFlipper(d) || _link.value == null) return
        disconnect()
        _status.value = "Flipper Zero unplugged."
    }

    private fun openDevice(app: Context, d: UsbDevice) {
        // the attach broadcast and the manifest's attach intent can both arrive for one plug-in: open it once
        synchronized(this) { if (opening || _link.value != null) return; opening = true }
        _status.value = "Opening the Flipper Zero"
        scope.launch {
            try {
                val serial = FlipperSerial.open(app, d)
                if (serial == null) { _status.value = "Could not open the Flipper Zero. Replug it and try again."; return@launch }
                val link = FlipperLink(serial) { name -> runCatching { app.assets.open(name).use { it.readBytes() } }.getOrNull() }
                if (!link.handshake()) { _status.value = link.status.value; link.close(); return@launch }
                if (prefs == null) prefs = app.getSharedPreferences("flipper", Context.MODE_PRIVATE)
                prefs?.getLong("hz", 0L)?.takeIf { it > 0 }?.let { _hz.value = it }
                _preset.value = FlipperPreset.of(prefs?.getString("preset", null))
                _auto.value = prefs?.getBoolean("auto", true) ?: true
                _link.value = link
                _status.value = ""
                // the Mayhem TPP companion app (FM presets, RSSI, decodes on the Flipper's screen); AM via rx_raw without it
                link.prepareCompanion()
                link.setPreset(if (_auto.value) FlipperPreset.OOK650 else _preset.value)
                runAuto(link)
                // connected means receiving: straight into ProtoPirate, no LISTEN button
                link.startRx(_hz.value)
            } finally { opening = false }
        }
    }

    fun disconnect() {
        _link.value?.close()
        _link.value = null
        _status.value = ""
    }
}
