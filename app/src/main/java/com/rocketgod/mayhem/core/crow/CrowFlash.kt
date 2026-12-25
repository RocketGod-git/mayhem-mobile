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
import com.rocketgod.mayhem.Diag
import com.rocketgod.mayhem.usb.EspFlash
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Drives the in-app Evil Crow firmware flash from Settings: downloads the chosen merged image (CrowLink or stock)
 * off the live site, asks for USB permission, and writes it over [EspFlash]. Restore takes a .bin the user saved
 * and writes it back. One flow ([state]) carries the whole run so the Settings UI stays a thin observer.
 *
 * The Evil Crow is a CH340 serial device with its own USB-permission action (MainActivity's radio flow is never
 * touched), the same one [EvilCrow] uses. Any live CrowLink session is closed before a flash so the port is free.
 */
object CrowFlash {
    private const val ACTION_PERMISSION = "com.rocketgod.mayhem.CROW_USB_PERMISSION"

    /** Firmware the FLASH button can write: a merged image at 0x0 on the live site, mirrored across two hosts. */
    enum class Firmware(val label: String, val file: String, val blurb: String) {
        CROWLINK("CrowLink (ours)", "crowlink-evilcrow-v2-0.2.5.bin",
            "Our CrowLink firmware: sub-GHz receive, transmit and full duplex that feed the Evil Crow app. Back up the stock firmware first if you want a clean way back."),
        STOCK("Stock Evil Crow RF", "evilcrow-stock-v2-4m.bin",
            "The original Evil Crow RF firmware and its own Wi-Fi web interface. Use this to go back to stock after trying CrowLink."),
    }

    private val SITES = listOf(
        "https://sdr.land/assets/firmware",
        "https://rocketgod-git.github.io/mayhem-mobile/assets/firmware",
    )
    private const val FLASH_SIZE = 4 * 1024 * 1024

    /**
     * A classic-ESP32 merged image written at 0x0. The ESP image magic 0xE9 is the bootloader's first byte, and on a
     * classic ESP32 the bootloader lives at 0x1000, so a merged-at-0x0 image is 0xFF padding for its first 0x1000 bytes
     * and the magic sits at 0x1000 (chips that boot from 0x0 have it at byte 0). Accept either so a real CrowLink or
     * stock image is never rejected as "not valid".
     */
    private fun isEspImage(b: ByteArray): Boolean =
        b.size in 0x1000..FLASH_SIZE &&
            ((b[0].toInt() and 0xFF) == 0xE9 || (b.size > 0x1000 && (b[0x1000].toInt() and 0xFF) == 0xE9))

    /** The CrowLink version this app hosts, read from the firmware file name (one source of truth with the flash). */
    val LATEST: String = Regex("v2-([0-9][0-9.]*)").find(Firmware.CROWLINK.file)?.groupValues?.get(1).orEmpty()

    /** Whether a board reporting firmware [fw] is older than [LATEST], so the app can offer to update it. */
    fun isOutdated(fw: String): Boolean {
        val have = fw.trim().split('.').mapNotNull { it.toIntOrNull() }
        val latest = LATEST.split('.').mapNotNull { it.toIntOrNull() }
        if (have.isEmpty() || latest.isEmpty()) return false
        for (i in latest.indices) { val h = have.getOrElse(i) { 0 }; if (h != latest[i]) return h < latest[i] }
        return false
    }

    /** The whole run, for the UI. [pct] is 0..1 or null (indeterminate); [ok] is null while idle/running. */
    data class Run(val busy: Boolean = false, val stage: String = "", val pct: Float? = null, val message: String = "", val ok: Boolean? = null)

    private val _state = MutableStateFlow(Run())
    val state: StateFlow<Run> = _state.asStateFlow()

    private fun usb(ctx: Context) = ctx.getSystemService(Context.USB_SERVICE) as UsbManager

    /** FLASH: download [fw] and write it. Restore a saved .bin with [flashBytes] instead. */
    fun flash(ctx: Context, fw: Firmware) = begin(ctx) { download(fw) to "${fw.label} flashed." }

    /** RESTORE: write a .bin the user picked (their own backup or a stock image) back at 0x0. */
    fun flashBytes(ctx: Context, data: ByteArray, name: String) = begin(ctx) {
        if (!isEspImage(data)) throw EspFlash.FlashError("$name isn't a valid Evil Crow image.")
        data to "Restored from $name."
    }

    /** Shared run: resolve the image (download or validate), grab USB permission, then flash off-thread. */
    private fun begin(ctx: Context, image: () -> Pair<ByteArray, String>) {
        if (_state.value.busy) return
        val app = ctx.applicationContext
        val d = EspFlash.findBoard(app)
        if (d == null) { _state.value = Run(message = "No Evil Crow found. Plug it into the USB-OTG port.", ok = false); return }
        _state.value = Run(busy = true, stage = "Starting", message = "Preparing…")
        val mgr = usb(app)
        if (mgr.hasPermission(d)) { run(app, d, image); return }
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                runCatching { app.unregisterReceiver(this) }
                val dev = IntentCompat.getParcelableExtra(i, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                val granted = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                if (dev != null && granted) run(app, dev, image)
                else _state.value = Run(message = "USB permission denied. Replug and try again.", ok = false)
            }
        }
        ContextCompat.registerReceiver(app, rx, IntentFilter(ACTION_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        val pi = PendingIntent.getBroadcast(app, 0, Intent(ACTION_PERMISSION).setPackage(app.packageName), PendingIntent.FLAG_MUTABLE)
        _state.value = Run(busy = true, stage = "Permission", message = "Allow USB access to the Evil Crow…")
        mgr.requestPermission(d, pi)
    }

    private fun run(app: Context, d: UsbDevice, image: () -> Pair<ByteArray, String>) {
        thread(isDaemon = true, name = "crow-flash") {
            EvilCrow.disconnect()   // free the port if the Evil Crow app held it
            Thread.sleep(200)
            val session = EspFlash.Session(app, d)
            try {
                val (data, doneMsg) = image()
                _state.value = Run(busy = true, stage = "Connecting", message = "Connecting to the board…")
                session.open()
                session.connect()
                session.flash(data) { stage, pct ->
                    _state.value = Run(busy = true, stage = stage.word,
                        pct = pct, message = "${stage.word}…" + (pct?.let { " ${(it * 100).toInt()}%" } ?: ""))
                }
                _state.value = Run(busy = true, stage = "Restarting", message = "Restarting the board…")
                session.restart()
                _state.value = Run(stage = "Done", pct = 1f, ok = true,
                    message = "$doneMsg Unplug and replug the Evil Crow, then open the Evil Crow app.")
            } catch (e: EspFlash.FlashError) {
                Diag.log("crow flash: ${e.message}")
                _state.value = Run(message = e.message ?: "Flashing stopped.", ok = false)
            } catch (e: Exception) {
                Diag.log("crow flash: ${e.message}")
                _state.value = Run(message = "Flashing stopped: ${e.message}", ok = false)
            } finally { session.close() }
        }
    }

    fun clear() { if (!_state.value.busy) _state.value = Run() }

    /** Download [fw]'s merged image, trying each mirror; sanity-check it is an ESP image. */
    private fun download(fw: Firmware): ByteArray {
        _state.value = Run(busy = true, stage = "Downloading", message = "Downloading ${fw.label}…")
        var last: Exception? = null
        for (site in SITES) {
            try {
                val b = httpGet("$site/${fw.file}?t=${System.currentTimeMillis()}")
                if (!isEspImage(b)) throw EspFlash.FlashError("The downloaded ${fw.label} image isn't valid. Try again.")
                return b
            } catch (e: Exception) { last = e; Diag.log("crow flash: $site failed (${e.message})") }
        }
        throw EspFlash.FlashError("Couldn't download ${fw.label}. Check your connection and try again.")
            .also { if (last != null) Diag.log("crow flash: last download error ${last.message}") }
    }

    private fun httpGet(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.useCaches = false
            c.connectTimeout = 15_000; c.readTimeout = 30_000
            c.setRequestProperty("Cache-Control", "no-cache")
            val code = try { c.responseCode } catch (e: Exception) { throw EspFlash.FlashError("No connection. Check your internet and try again.") }
            if (code != 200) throw EspFlash.FlashError("Download failed (HTTP $code). Try again.")
            val total = c.contentLengthLong
            if (total > FLASH_SIZE) throw EspFlash.FlashError("The download is too big. Try again later.")
            val out = ByteArrayOutputStream(if (total > 0) total.toInt() else 512 * 1024)
            val buf = ByteArray(32 * 1024)
            c.inputStream.use { inp ->
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > FLASH_SIZE) throw EspFlash.FlashError("The download is too big. Try again later.")
                    if (total > 0) _state.value = _state.value.copy(pct = out.size().toFloat() / total,
                        message = "Downloading… ${(out.size() * 100L / total)}%")
                }
            }
            return out.toByteArray()
        } finally { c.disconnect() }
    }
}
