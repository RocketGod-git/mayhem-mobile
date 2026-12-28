package com.rocketgod.mayhem.core.crow

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.rocketgod.mayhem.usb.CrowSerial
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.thread

/**
 * Finds the Evil Crow RF V2 on the USB-OTG port and opens a [CrowLink] to it. The Evil Crow is a CH340 serial device,
 * not an SDR, so it has its own USB-permission request here (its own action and a short-lived receiver) and never
 * touches MainActivity's radio flow. The Evil Crow app watches [link] and [status]; the functional sub-apps all drive
 * the [CrowLink] once it is non-null.
 */
object EvilCrow {
    private const val ACTION_PERMISSION = "com.rocketgod.mayhem.CROW_USB_PERMISSION"

    private val _link = MutableStateFlow<CrowLink?>(null)
    val link: StateFlow<CrowLink?> = _link.asStateFlow()
    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status.asStateFlow()
    @Volatile private var asking = false

    private fun usb(ctx: Context) = ctx.getSystemService(Context.USB_SERVICE) as UsbManager

    /** The Evil Crow on the port now, or null (whether or not we hold its USB permission yet). */
    fun find(ctx: Context): UsbDevice? = runCatching { usb(ctx).deviceList.values.firstOrNull { CrowSerial.isEvilCrow(it) } }.getOrNull()

    /** Open the Evil Crow, asking for USB permission first if we don't have it. Safe to call again while connected. */
    fun connect(ctx: Context) {
        if (_link.value != null) return
        val app = ctx.applicationContext
        val d = find(app)
        if (d == null) { _status.value = "No Evil Crow found. Plug it into the USB-OTG port."; return }
        val mgr = usb(app)
        if (mgr.hasPermission(d)) { openDevice(app, d); return }
        if (asking) return
        asking = true
        _status.value = "Asking for USB permission…"
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                asking = false
                runCatching { app.unregisterReceiver(this) }
                val dev = IntentCompat.getParcelableExtra(i, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                val granted = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                if (dev != null && granted) openDevice(app, dev)
                else _status.value = "USB permission denied. Replug and try again."
            }
        }
        ContextCompat.registerReceiver(app, rx, IntentFilter(ACTION_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        val pi = PendingIntent.getBroadcast(app, 0, Intent(ACTION_PERMISSION).setPackage(app.packageName), PendingIntent.FLAG_MUTABLE)
        mgr.requestPermission(d, pi)
    }

    /**
     * Plugged in (or already on the port at launch): open it without waiting for CONNECT, so ProtoPirate and the Evil
     * Crow app can use it straight away. Skipped while the Firmware tool is flashing, which owns the port then.
     */
    fun autoConnect(ctx: Context) {
        if (_link.value != null || CrowFlash.state.value.busy) return
        if (find(ctx.applicationContext) == null) return
        connect(ctx)
    }

    /** The Evil Crow left the port: drop the link so the apps go back to "connect an Evil Crow". */
    fun detached(d: UsbDevice) {
        if (!CrowSerial.isEvilCrow(d) || _link.value == null) return
        disconnect()
        _status.value = "Evil Crow unplugged."
    }

    @Volatile private var opening = false

    /** CrowSerial.open does blocking USB control transfers and a reset pulse (~1 s), so open off the main thread. */
    private fun openDevice(app: Context, d: UsbDevice) {
        // the attach broadcast and the manifest's attach intent can both arrive for one plug-in: open it once
        synchronized(this) { if (opening || _link.value != null) return; opening = true }
        _status.value = "Opening the Evil Crow…"
        thread(isDaemon = true, name = "crow-open") {
            try {
                val serial = CrowSerial.open(app, d)
                if (serial == null) { _status.value = "Could not open the Evil Crow. Replug and try again."; return@thread }
                _link.value = CrowLink(serial)
                _status.value = ""
                CrowFlash.clear()   // a board that connects is fine now, so an old flash error or note no longer applies
            } finally { opening = false }
        }
    }

    fun disconnect() {
        _link.value?.close()
        _link.value = null
        _status.value = ""
    }
}
