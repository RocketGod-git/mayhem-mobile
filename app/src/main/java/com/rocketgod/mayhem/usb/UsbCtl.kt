package com.rocketgod.mayhem.usb

import android.hardware.usb.UsbDeviceConnection

internal fun interface UsbCtl {
    fun controlTransfer(requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray?, length: Int, timeout: Int): Int
}

internal fun UsbDeviceConnection.ctl() = UsbCtl { t, r, v, i, b, l, to -> controlTransfer(t, r, v, i, b, l, to) }
