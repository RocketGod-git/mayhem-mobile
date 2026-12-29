package com.rocketgod.mayhem.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import com.rocketgod.mayhem.core.crow.CrowTransport
import kotlin.concurrent.thread

/**
 * CH340/CH341 USB-serial transport for the Evil Crow RF V2, over the Android USB host stack (the app hand-rolls its
 * USB; no external serial library). The WCH vendor init here is ported from Wardrive Go's proven Ch34x driver:
 * 0xA1 serial init, 0x9A register writes (divisor/prescaler at 0x1312/0x0F2C, line control 0xC3 at 0x2518) and 0xA4
 * modem control (active-low, for the ESP32 auto-reset circuit). A read thread streams the bulk IN endpoint to CrowLink.
 */
class CrowSerial private constructor(
    private val conn: UsbDeviceConnection,
    private val device: UsbDevice,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
) : CrowTransport {
    @Volatile override var onBytes: ((ByteArray) -> Unit)? = null
    @Volatile private var running = true

    init {
        thread(isDaemon = true, name = "crow-serial-rx") {
            val buf = ByteArray(64)
            while (running) {
                val n = try { conn.bulkTransfer(epIn, buf, buf.size, 200) } catch (_: Exception) { -1 }
                if (n > 0) onBytes?.invoke(buf.copyOf(n))
            }
        }
    }

    override fun write(bytes: ByteArray) {
        var off = 0
        while (off < bytes.size) {
            val len = minOf(epOut.maxPacketSize.coerceAtLeast(1), bytes.size - off)
            val part = if (off == 0 && len == bytes.size) bytes else bytes.copyOfRange(off, off + len)
            val n = conn.bulkTransfer(epOut, part, part.size, 1000)
            if (n < 0) break
            off += if (n > 0) n else len
        }
    }

    /** DTR -> GPIO0, RTS -> EN (active-low). Used for the ESP32 auto-reset. */
    private fun setLines(dtr: Boolean, rts: Boolean) {
        var v = 0
        if (dtr) v = v or 0x20
        if (rts) v = v or 0x40
        conn.controlTransfer(0x40, MODEM_CTRL, v.inv() and 0xFFFF, 0, null, 0, 1000)
    }

    override fun close() {
        running = false
        runCatching { conn.releaseInterface(device.getInterface(0)) }
        runCatching { conn.close() }
    }

    companion object {
        const val VID = 0x1A86
        val PIDS = setOf(0x7523, 0x5523)
        fun isEvilCrow(d: UsbDevice): Boolean = d.vendorId == VID && d.productId in PIDS

        private const val VENDOR_READ = 0x95
        private const val VENDOR_WRITE = 0x9A
        private const val SERIAL_INIT = 0xA1
        private const val MODEM_CTRL = 0xA4
        private const val LCR_8N1_RX_TX = 0xC3

        /** Open the CH340 at 115200 8N1 and pulse the board into run mode. Returns null if it cannot be opened. */
        fun open(ctx: Context, d: UsbDevice): CrowSerial? {
            val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
            if (!mgr.hasPermission(d)) return null
            val conn = mgr.openDevice(d) ?: return null
            val intf = d.getInterface(0)
            if (!conn.claimInterface(intf, true)) { conn.close(); return null }
            var epIn: UsbEndpoint? = null; var epOut: UsbEndpoint? = null
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep else epOut = ep
                }
            }
            if (epIn == null || epOut == null) { conn.close(); return null }

            fun ctrlOut(req: Int, value: Int, index: Int) = conn.controlTransfer(0x40, req, value and 0xFFFF, index and 0xFFFF, null, 0, 1000)
            fun ctrlIn(req: Int, value: Int, index: Int) = conn.controlTransfer(0xC0, req, value, index, ByteArray(2), 2, 1000)
            fun setBaud(baud: Int) {
                var factor = 1_532_620_800L / baud
                var divisor = 3L
                while (factor > 0xFFF0 && divisor > 0) { factor = factor shr 3; divisor-- }
                factor = 0x10000 - factor
                divisor = divisor or 0x80
                ctrlOut(VENDOR_WRITE, 0x1312, ((factor and 0xFF00) or divisor).toInt())
                ctrlOut(VENDOR_WRITE, 0x0F2C, (factor and 0xFF).toInt())
            }

            // WCH init (ported from Wardrive Go's Ch34x).
            ctrlIn(0x5F, 0, 0)
            if (ctrlOut(SERIAL_INIT, 0, 0) < 0) { conn.close(); return null }
            setBaud(115200)
            ctrlIn(VENDOR_READ, 0x2518, 0)
            if (ctrlOut(VENDOR_WRITE, 0x2518, LCR_8N1_RX_TX) < 0) { conn.close(); return null }
            ctrlIn(VENDOR_READ, 0x0706, 0)
            ctrlOut(SERIAL_INIT, 0x501F, 0xD90A)
            setBaud(115200)

            val cs = CrowSerial(conn, d, epIn, epOut)
            // Pulse the board into run mode (EN low then high, GPIO0 high) so it runs CrowLink after a flash and is
            // not held in reset by the port opening.
            cs.setLines(dtr = false, rts = false)
            Thread.sleep(60)
            cs.setLines(dtr = false, rts = true)    // EN low: reset
            Thread.sleep(120)
            cs.setLines(dtr = false, rts = false)   // EN high: boot into the app
            Thread.sleep(900)
            return cs
        }
    }
}
