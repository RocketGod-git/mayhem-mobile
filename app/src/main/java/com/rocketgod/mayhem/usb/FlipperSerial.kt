package com.rocketgod.mayhem.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.rocketgod.mayhem.core.crow.CrowTransport
import kotlin.concurrent.thread

/**
 * USB CDC-ACM transport for a Flipper Zero (0483:5740), over the Android USB host stack (the app hand-rolls its USB; no
 * serial library). The Flipper is a two-interface CDC composite: a communication interface (class 2) that takes the
 * line-coding and control-line requests, and a data interface (class 10) with the bulk IN/OUT pair the CLI runs on.
 * The rate is ignored by a USB CDC device, but DTR must be up or the Flipper's CLI stays quiet.
 */
class FlipperSerial private constructor(
    private val conn: UsbDeviceConnection,
    private val claimed: List<UsbInterface>,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
) : CrowTransport {
    @Volatile override var onBytes: ((ByteArray) -> Unit)? = null
    @Volatile private var running = true

    init {
        thread(isDaemon = true, name = "flipper-serial-rx") {
            val buf = ByteArray(maxOf(64, epIn.maxPacketSize) * 8)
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

    override fun close() {
        running = false
        for (i in claimed) runCatching { conn.releaseInterface(i) }
        runCatching { conn.close() }
    }

    companion object {
        const val VID = 0x0483
        const val PID = 0x5740
        fun isFlipper(d: UsbDevice): Boolean = d.vendorId == VID && d.productId == PID

        private const val SET_LINE_CODING = 0x20
        private const val SET_CONTROL_LINE_STATE = 0x22

        /** Open the Flipper's CLI: claim both CDC interfaces, 115200 8N1, DTR and RTS up. Null if it cannot be opened. */
        fun open(ctx: Context, d: UsbDevice): FlipperSerial? {
            val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
            if (!mgr.hasPermission(d)) return null
            val conn = mgr.openDevice(d) ?: return null
            var comm: UsbInterface? = null; var data: UsbInterface? = null
            for (i in 0 until d.interfaceCount) {
                val intf = d.getInterface(i)
                when (intf.interfaceClass) {
                    UsbConstants.USB_CLASS_COMM -> if (comm == null) comm = intf
                    UsbConstants.USB_CLASS_CDC_DATA -> if (data == null) data = intf
                }
            }
            if (data == null) { conn.close(); return null }
            var epIn: UsbEndpoint? = null; var epOut: UsbEndpoint? = null
            for (i in 0 until data.endpointCount) {
                val ep = data.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep else epOut = ep
                }
            }
            if (epIn == null || epOut == null) { conn.close(); return null }
            val claimed = ArrayList<UsbInterface>()
            comm?.let { if (conn.claimInterface(it, true)) claimed.add(it) }
            if (!conn.claimInterface(data, true)) { for (i in claimed) conn.releaseInterface(i); conn.close(); return null }
            claimed.add(data)

            // class requests go to the communication interface (the data interface's number on a device without one)
            val ifIndex = (comm ?: data).id
            val coding = byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0x00, 0x00, 0x08)   // 115200, 1 stop, no parity, 8 bits
            conn.controlTransfer(0x21, SET_LINE_CODING, 0, ifIndex, coding, coding.size, 1000)
            conn.controlTransfer(0x21, SET_CONTROL_LINE_STATE, 0x03, ifIndex, null, 0, 1000)   // DTR | RTS
            return FlipperSerial(conn, claimed, epIn, epOut)
        }
    }
}
