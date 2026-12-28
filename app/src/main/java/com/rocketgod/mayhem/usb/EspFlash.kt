package com.rocketgod.mayhem.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import com.rocketgod.mayhem.Diag
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.Deflater

/**
 * In-app USB flash of an Evil Crow RF V2 (ESP32 + two CC1101) straight from the phone (USB-OTG), so CrowLink or the
 * stock firmware can be written without a computer. The Evil Crow is a classic ESP32 behind a CH340 USB-serial
 * bridge, so this is the classic-ESP32 path only; it is a trimmed port of Wardrive Go's proven [EspFlasher]
 * (the multi-chip, native-USB and board-identity parts are left out — an Evil Crow is always a CH340 ESP32).
 *
 * It speaks Espressif's serial bootloader, first loading esptool's RAM flasher stub (see runStub): SLIP framing, SYNC, the CHIP_DETECT_MAGIC register
 * for the chip id (the classic ESP32 ROM has no GET_SECURITY_INFO), SPI_ATTACH, SPI_SET_PARAMS,
 * FLASH_DEFL_BEGIN / FLASH_DEFL_DATA (zlib-compressed writes) and SPI_FLASH_MD5 to verify every byte. The image is
 * a single merged .bin written at 0x0 (bootloader + partition table + app together), the same artifact the web
 * flasher writes. It writes and verifies but does not read flash back, so there is no on-device backup here; "go
 * back to stock" is a flash of the stock image.
 *
 * Reset is the classic esptool DTR/RTS auto-reset (DTR -> GPIO0, RTS -> EN, active-low) that the Evil Crow's CH340
 * circuit uses.
 */
object EspFlash {
    private const val FLASH_SIZE = 4 * 1024 * 1024        // Evil Crow RF V2 is a 4 MB part
    private const val BLOCK = 0x400                        // ROM loader write block size
    private const val RAM_BLOCK = 0x1800                   // MEM_DATA block size for loading the stub
    private const val CHIP_DETECT_MAGIC_REG = 0x40001000
    private const val ESP32_MAGIC = 0x00f01d83            // classic ESP32 CHIP_DETECT_MAGIC value
    private const val EFUSE_BLK0_RDATA3 = 0x3ff5a00c       // holds the chip package bits
    private const val RTC_CNTL_SDIO_CONF_REG = 0x3ff48074
    private const val SDIO_3V3 = (1 shl 31) or (1 shl 23) or (1 shl 22) or (1 shl 21)   // XPD, TIEH (3.3 V), FORCE, PD_EN

    enum class Stage(val word: String) {
        CONNECTING("Connecting"), ERASING("Erasing"), WRITING("Writing"), VERIFYING("Verifying"), RESTARTING("Restarting")
    }

    /** A failure with a short, user-facing, one-line message. */
    open class FlashError(message: String) : Exception(message)
    private class Timeout(op: Int) : Exception("no reply to 0x%02x".format(op))
    private class Unsupported : Exception("command not supported")
    private class RomError(op: Int, val code: Int) : Exception("0x%02x failed, error 0x%02x".format(op, code))

    /** The Evil Crow's CH340 on the bus now, or null. */
    fun findBoard(ctx: Context): UsbDevice? = runCatching {
        (ctx.getSystemService(Context.USB_SERVICE) as UsbManager).deviceList.values.firstOrNull { CrowSerial.isEvilCrow(it) }
    }.getOrNull()

    // ---- CH340 transport (same WCH vendor init as CrowSerial / Wardrive's Ch34x) ----------------------------

    private class Ch340(private val conn: UsbDeviceConnection, private val device: UsbDevice) {
        private var epIn: UsbEndpoint? = null
        private var epOut: UsbEndpoint? = null

        fun open(baud: Int): Boolean {
            val intf = device.getInterface(0)
            if (!conn.claimInterface(intf, true)) return false
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep else epOut = ep
                }
            }
            if (epIn == null || epOut == null) return false
            ctrlIn(0x5F, 0, 0)
            if (ctrlOut(SERIAL_INIT, 0, 0) < 0) return false
            setBaud(baud)
            ctrlIn(VENDOR_READ, 0x2518, 0)
            if (ctrlOut(VENDOR_WRITE, 0x2518, LCR_8N1_RX_TX) < 0) return false
            ctrlIn(VENDOR_READ, 0x0706, 0)
            ctrlOut(SERIAL_INIT, 0x501F, 0xD90A)
            setBaud(baud)
            setLines(dtr = false, rts = false)
            return true
        }

        private fun ctrlOut(req: Int, value: Int, index: Int): Int =
            conn.controlTransfer(0x40, req, value and 0xFFFF, index and 0xFFFF, null, 0, 1000)

        private fun ctrlIn(req: Int, value: Int, index: Int): Int =
            conn.controlTransfer(0xC0, req, value, index, ByteArray(2), 2, 1000)

        fun setBaud(baud: Int) {
            var factor = 1_532_620_800L / baud
            var divisor = 3L
            while (factor > 0xFFF0 && divisor > 0) { factor = factor shr 3; divisor-- }
            factor = 0x10000 - factor
            divisor = divisor or 0x80
            ctrlOut(VENDOR_WRITE, 0x1312, ((factor and 0xFF00) or divisor).toInt())
            ctrlOut(VENDOR_WRITE, 0x0F2C, (factor and 0xFF).toInt())
        }

        /** DTR -> GPIO0, RTS -> EN on the ESP32 auto-reset circuit. The CH34x modem lines are active-low. */
        fun setLines(dtr: Boolean, rts: Boolean) {
            var v = 0
            if (dtr) v = v or 0x20
            if (rts) v = v or 0x40
            ctrlOut(MODEM_CTRL, v.inv(), 0)
        }

        fun writeBytes(b: ByteArray, timeoutMs: Int): Int = conn.bulkTransfer(epOut!!, b, b.size, timeoutMs)
        fun read(buf: ByteArray, timeoutMs: Int): Int = conn.bulkTransfer(epIn!!, buf, buf.size, timeoutMs)
        fun drain() { val b = ByteArray(2048); repeat(4) { if (conn.bulkTransfer(epIn!!, b, b.size, 120) <= 0) return } }
        fun close() {
            runCatching { conn.releaseInterface(device.getInterface(0)) }
            runCatching { conn.close() }
        }

        companion object {
            const val VENDOR_READ = 0x95; const val VENDOR_WRITE = 0x9A
            const val SERIAL_INIT = 0xA1; const val MODEM_CTRL = 0xA4; const val LCR_8N1_RX_TX = 0xC3
        }
    }

    // ---- One flashing session over one USB connection -------------------------------------------------------

    class Session(private val ctx: Context, val device: UsbDevice) : java.io.Closeable {
        private var link: Ch340? = null
        private var statusLen = 4
        private var identified = false
        private var fastBaud = true
        @Volatile private var canceled = false

        fun cancel() { canceled = true }

        fun open() {
            if (!CrowSerial.isEvilCrow(device)) throw FlashError("That USB device isn't an Evil Crow.")
            val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
            val conn = runCatching { mgr.openDevice(device) }.getOrNull()
                ?: throw FlashError("Couldn't open the board. Unplug it, plug it back in and try again.")
            val l = Ch340(conn, device)
            if (!l.open(115200)) { l.close(); throw FlashError("Couldn't open the board's serial port.") }
            link = l
            Diag.log("esp flasher: opened %04x:%04x (CH340)".format(device.vendorId, device.productId))
        }

        override fun close() { runCatching { link?.close() }; link = null }

        // ---- SLIP framing over a fragmenting byte stream ----
        private val rbuf = ByteArray(16 * 1024)
        private val frames = ArrayDeque<ByteArray>()
        private val cur = ByteArrayOutputStream(2048)
        private var inFrame = false
        private var esc = false

        private fun feed(n: Int) {
            for (i in 0 until n) {
                val b = rbuf[i].toInt() and 0xFF
                if (b == 0xC0) {
                    if (inFrame && cur.size() > 0) { frames.addLast(cur.toByteArray()); cur.reset(); inFrame = false }
                    else { inFrame = true; cur.reset() }
                    esc = false
                } else if (inFrame) {
                    if (esc) { cur.write(when (b) { 0xDC -> 0xC0; 0xDD -> 0xDB; else -> b }); esc = false }
                    else if (b == 0xDB) esc = true
                    else cur.write(b)
                    if (cur.size() > 70_000) { cur.reset(); inFrame = false }
                }
            }
        }

        private fun resetParser() { frames.clear(); cur.reset(); inFrame = false; esc = false }

        private fun readFrame(deadline: Long): ByteArray? {
            val l = link ?: throw FlashError("The board isn't open.")
            while (true) {
                frames.removeFirstOrNull()?.let { return it }
                if (canceled) throw FlashError("Canceled.")
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return null
                val n = l.read(rbuf, left.coerceIn(1L, 200L).toInt())
                if (n > 0) feed(n)
            }
        }

        private fun drainQuiet() {
            val l = link ?: return
            val end = System.currentTimeMillis() + 400
            while (System.currentTimeMillis() < end) { if (l.read(rbuf, 40) <= 0) break }
            resetParser()
        }

        private fun writeAll(b: ByteArray) {
            val l = link ?: throw FlashError("The board isn't open.")
            var off = 0
            while (off < b.size) {
                val chunk = if (off == 0) b else b.copyOfRange(off, b.size)
                val n = l.writeBytes(chunk, 2000)
                if (n <= 0) throw java.io.IOException("USB write failed")
                off += n
            }
        }

        private fun send(op: Int, data: ByteArray, chk: Int) {
            val raw = ByteArray(8 + data.size)
            raw[0] = 0; raw[1] = op.toByte()
            raw[2] = data.size.toByte(); raw[3] = (data.size shr 8).toByte()
            putU32(raw, 4, chk)
            System.arraycopy(data, 0, raw, 8, data.size)
            val out = ByteArrayOutputStream(raw.size + raw.size / 16 + 2)
            out.write(0xC0)
            for (x in raw) when (val v = x.toInt() and 0xFF) {
                0xC0 -> { out.write(0xDB); out.write(0xDC) }
                0xDB -> { out.write(0xDB); out.write(0xDD) }
                else -> out.write(v)
            }
            out.write(0xC0)
            writeAll(out.toByteArray())
        }

        private class Resp(val value: Int, val data: ByteArray)

        private fun command(op: Int, data: ByteArray = ByteArray(0), chk: Int = 0, timeoutMs: Long = 3000): Resp {
            resetParser()
            send(op, data, chk)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val f = readFrame(deadline) ?: throw Timeout(op)
                if (f.size < 8 || f[0].toInt() != 1) continue
                val size = (f[2].toInt() and 0xFF) or ((f[3].toInt() and 0xFF) shl 8)
                val d = f.copyOfRange(8, minOf(f.size, 8 + size))
                if ((f[1].toInt() and 0xFF) == op) return Resp(u32(f, 4), d)
                if (d.size >= 2 && d[0].toInt() != 0 && d[1].toInt() == 0x05) { drainQuiet(); throw Unsupported() }
            }
        }

        private fun checked(op: Int, data: ByteArray = ByteArray(0), chk: Int = 0, timeoutMs: Long = 3000): Resp {
            val r = command(op, data, chk, timeoutMs)
            if (r.data.size < statusLen) throw RomError(op, 0xFF)
            val status = r.data[r.data.size - statusLen].toInt() and 0xFF
            val err = r.data[r.data.size - statusLen + 1].toInt() and 0xFF
            if (status != 0) { if (err == 0x05) throw Unsupported(); throw RomError(op, err) }
            return r
        }

        private fun payload(r: Resp) = r.data.copyOfRange(0, (r.data.size - statusLen).coerceAtLeast(0))

        private fun readReg(addr: Int): Int = checked(0x0A, words(addr)).value

        private fun trySync(): Boolean {
            val r = try { command(0x08, SYNC, 0, 120) } catch (e: Timeout) { return false }
            if (r.data.size == 2 || r.data.size == 4) statusLen = r.data.size
            drainQuiet()
            return true
        }

        private fun classicBootloaderReset(holdMs: Long) {
            val l = link ?: return
            l.setLines(false, true); Thread.sleep(100)      // EN low (reset)
            l.setLines(true, false); Thread.sleep(holdMs)   // EN high, GPIO0 low = download mode
            l.setLines(false, false)
        }

        /** Put the board in the ROM bootloader and sync; confirm it is a classic ESP32. */
        fun connect(): Boolean {
            for (attempt in 0 until 6) {
                if (canceled) throw FlashError("Canceled.")
                try {
                    classicBootloaderReset(if (attempt % 2 == 0) 50L else 550L)
                    drainQuiet()
                    for (i in 0 until 5) if (trySync()) { identify(); return true }
                } catch (e: FlashError) { throw e
                } catch (e: Exception) { Diag.log("esp flasher: connect attempt ${attempt + 1} — ${e.message}") }
            }
            throw FlashError("The Evil Crow did not answer. Close any other app using it, unplug it and plug it back in, then press FLASH again. If it still will not answer, hold its BOOT button while you press FLASH.")
        }

        private fun identify() {
            // The classic ESP32 ROM has no GET_SECURITY_INFO (0x14), so read the CHIP_DETECT_MAGIC register.
            val magic = readReg(CHIP_DETECT_MAGIC_REG)
            if (magic != ESP32_MAGIC) throw FlashError("That board isn't a classic ESP32 (Evil Crow). Nothing was written.")
            Diag.log("esp flasher: classic ESP32 in ROM bootloader (magic 0x%08x)".format(magic))
            identified = true
            stub = runStub()
            if (fastBaud) raiseBaud()
        }

        /** True once Espressif's RAM flasher stub is running: replies then carry 2 status bytes, and it erases fast. */
        private var stub = false

        /**
         * Load Espressif's flasher stub into RAM and start it, the way esptool and the web flasher do. The bare ROM
         * loader can sit on FLASH_DEFL_BEGIN without ever answering on some boards (an Evil Crow erase that never
         * starts, at any baud); the stub erases sector by sector as it writes and answers at once. The stub image is
         * esptool's (GPL-2.0-or-later, shipped through esptool-js), read from assets/esp/esp32-stub.json. Any failure
         * falls back to the ROM loader, which needs a fresh reset to be trusted again.
         */
        private fun runStub(): Boolean {
            return try {
                val j = org.json.JSONObject(ctx.assets.open("esp/esp32-stub.json").use { String(it.readBytes(), Charsets.UTF_8) })
                val text = android.util.Base64.decode(j.getString("text"), android.util.Base64.DEFAULT)
                val data = android.util.Base64.decode(j.getString("data"), android.util.Base64.DEFAULT)
                for ((bytes, start) in listOf(text to j.getLong("text_start").toInt(), data to j.getLong("data_start").toInt())) {
                    val blocks = (bytes.size + RAM_BLOCK - 1) / RAM_BLOCK
                    checked(0x05, words(bytes.size, blocks, RAM_BLOCK, start))                  // MEM_BEGIN
                    for (seq in 0 until blocks) {
                        val part = bytes.copyOfRange(seq * RAM_BLOCK, minOf(bytes.size, (seq + 1) * RAM_BLOCK))
                        checked(0x07, words(part.size, seq, 0, 0) + part, checksum(part))      // MEM_DATA
                    }
                }
                // MEM_END jumps to the stub; the ROM may or may not ack first, then the stub says "OHAI"
                val entry = j.getLong("entry").toInt()
                resetParser()
                send(0x06, words(if (entry == 0) 1 else 0, entry), 0)
                val deadline = System.currentTimeMillis() + 3000
                while (true) {
                    val f = readFrame(deadline) ?: throw java.io.IOException("the stub did not start")
                    if (f.size == 4 && String(f, Charsets.US_ASCII) == "OHAI") break
                }
                statusLen = 2
                Diag.log("esp flasher: flasher stub running")
                true
            } catch (e: FlashError) { throw e
            } catch (e: Exception) {
                Diag.log("esp flasher: stub didn't start (${e.message}), using the ROM loader")
                runCatching { classicBootloaderReset(50L); drainQuiet(); for (i in 0 until 5) if (trySync()) break }
                false
            }
        }

        /** Ask for 460800 baud (the Evil Crow's CH340 does it; ~4x faster than 115200). Falls back on any doubt. */
        private fun raiseBaud() {
            val l = link ?: return
            try {
                // the stub wants the baud it is on now as the second word; the ROM takes 0 there
                checked(0x0F, words(460_800, if (stub) 115_200 else 0))
                l.setBaud(460_800); Thread.sleep(60); drainQuiet()
                readReg(CHIP_DETECT_MAGIC_REG)
                Diag.log("esp flasher: UART at 460800 baud")
            } catch (e: Exception) {
                Diag.log("esp flasher: 460800 didn't hold (${e.message}) — staying at 115200")
                dropToSlowBaud()
            }
        }

        /** Drop back to the ROM's default 115200 and re-sync in the bootloader. Used when 460800 syncs but a
         *  longer transfer (the erase) drops bytes; the CH340 and a marginal cable are reliable at the slower rate. */
        private fun dropToSlowBaud() {
            val l = link ?: return
            l.setBaud(115_200); fastBaud = false
            drainQuiet()
            classicBootloaderReset(50L); drainQuiet()
            for (i in 0 until 5) if (trySync()) break
            readReg(CHIP_DETECT_MAGIC_REG)
            stub = runStub()   // the reset cleared RAM, so load the stub again
        }

        /**
         * The Evil Crow's CC1101 data-out line sits on GPIO12, the ESP32 strap that picks the flash voltage at reset.
         * When a radio holds it high, the chip powers its 3.3 V flash at 1.8 V and the flash never answers (an erase
         * that fails, a flash ID of ffffff). On ESP32-PICO packages, whose built-in flash is always 3.3 V, force VDD_SDIO
         * to 3.3 V for this session only: a RAM register the next reset clears, no efuse. Other packages are left alone.
         */
        private fun forceFlash3v3() {
            runCatching {
                val w3 = readReg(EFUSE_BLK0_RDATA3)
                val pkg = ((w3 shr 9) and 7) or (((w3 shr 2) and 1) shl 3)
                if (pkg != 5 && pkg != 6) return
                checked(0x09, words(RTC_CNTL_SDIO_CONF_REG, SDIO_3V3, -1, 0))   // WRITE_REG
                Thread.sleep(20)
                Diag.log("esp flasher: ESP32-PICO, flash power held at 3.3 V")
            }.onFailure { Diag.log("esp flasher: flash power override skipped (${it.message})") }
        }

        /**
         * Write [image0] at 0x0 (4 KB aligned) with compressed ROM writes, then verify it with SPI_FLASH_MD5.
         * [onProgress] gets the stage and a 0..1 fraction (null = indeterminate).
         */
        fun flash(image0: ByteArray, onProgress: (Stage, Float?) -> Unit) {
            if (!identified) throw FlashError("Not connected.")
            val at = 0
            val image = if (image0.size % 4 == 0) image0 else image0.copyOf((image0.size + 3) / 4 * 4).also {
                for (i in image0.size until it.size) it[i] = 0xFF.toByte()
            }
            val md5 = hex(MessageDigest.getInstance("MD5").digest(image))
            val comp = deflate(image)
            val blocks = (comp.size + BLOCK - 1) / BLOCK
            val eraseSize = (image.size + BLOCK - 1) / BLOCK * BLOCK
            fun spiSetup() {
                forceFlash3v3()
                checked(0x0D, if (stub) words(0) else words(0, 0))             // SPI_ATTACH (the ROM form has a second word)
                checked(0x0B, words(0, FLASH_SIZE, 0x10000, 0x1000, 0x100, 0xFFFF))   // SPI_SET_PARAMS
            }
            try { spiSetup() } catch (e: Exception) { throw FlashError("The board's flash didn't respond. Try again.") }

            onProgress(Stage.ERASING, null)
            // FLASH_DEFL_BEGIN erases the whole target region before it acks, and the classic ESP32 ROM loader (no
            // stub) does that erase itself, sector by sector, which can take far longer than a stub would. Budget
            // generously (~45 s floor for a small image, scaling up for the 4 MB stock restore) so a slow but healthy
            // chip is not cut off mid-erase.
            val eraseMs = maxOf(45_000L, perMb(60_000, eraseSize)) + 5_000
            try {
                checked(0x10, words(eraseSize, blocks, BLOCK, at), timeoutMs = eraseMs)   // FLASH_DEFL_BEGIN, ESP32 takes 4 words
            } catch (e: FlashError) { throw e
            } catch (e: Exception) {
                // A board often syncs cleanly at 460800 but drops bytes during the long, line-quiet ROM erase (a
                // marginal cable or a hub shows up right here). If we were running fast, fall back to the ROM default
                // 115200, re-attach the flash and erase once more before giving up. The writes below then run at
                // whatever baud we settled on, so a slower-but-reliable link still finishes the flash.
                if (!fastBaud) {
                    Diag.log("esp flasher: erase failed at 115200 (${e.javaClass.simpleName}: ${e.message})")
                    throw FlashError("Erase failed. Try again.")
                }
                Diag.log("esp flasher: erase failed at 460800 (${e.javaClass.simpleName}: ${e.message}), retrying at 115200")
                try {
                    dropToSlowBaud()
                    spiSetup()
                    checked(0x10, words(eraseSize, blocks, BLOCK, at), timeoutMs = eraseMs)
                } catch (e2: FlashError) { throw e2
                } catch (e2: Exception) {
                    Diag.log("esp flasher: erase failed again at 115200 (${e2.javaClass.simpleName}: ${e2.message})")
                    throw FlashError("Erase failed. Try again.")
                }
            }

            Diag.log("esp flasher: writing ${image.size} bytes at 0x0 (${comp.size} compressed, $blocks blocks)")
            val inflater = java.util.zip.Inflater()
            val sink = ByteArray(64 * 1024)
            try {
                for (seq in 0 until blocks) {
                    val block = comp.copyOfRange(seq * BLOCK, minOf(comp.size, (seq + 1) * BLOCK))
                    // comp is ONE zlib stream cut into blocks, so the inflater streams across them (only block 0
                    // carries the header; a reset here would throw "incorrect header check" on block 1). It only
                    // measures how much this block unpacks to, for the timeout, and never stops the flash.
                    var produced = 0
                    try {
                        inflater.setInput(block)
                        while (!inflater.needsInput() && !inflater.finished()) {
                            val n = inflater.inflate(sink); if (n <= 0) break; produced += n
                        }
                    } catch (e: java.util.zip.DataFormatException) { produced = BLOCK * 8 }
                    val timeout = perMb(40_000, produced) + 2_000
                    val pkt = words(block.size, seq, 0, 0) + block
                    val chk = checksum(block)
                    var tries = 0
                    while (true) {
                        try { checked(0x11, pkt, chk, timeout); break }   // FLASH_DEFL_DATA
                        catch (e: FlashError) { throw e }
                        catch (e: Exception) {
                            if (++tries >= 3) {
                                Diag.log("esp flasher: block $seq failed — ${e.message}")
                                throw FlashError("Write failed at ${(seq * 100) / blocks}%. Try again.")
                            }
                            drainQuiet()
                        }
                    }
                    onProgress(Stage.WRITING, (seq + 1f) / blocks)
                }
            } finally { inflater.end() }

            onProgress(Stage.VERIFYING, null)
            val got = try {
                val p = payload(checked(0x13, words(at, image.size, 0, 0), timeoutMs = perMb(8_000, image.size) + 5_000))
                if (p.size >= 32) String(p, 0, 32, Charsets.US_ASCII).lowercase() else hex(p.copyOf(16))
            } catch (e: FlashError) { throw e
            } catch (e: Exception) { throw FlashError("Couldn't verify the flash. Try again.") }
            if (got != md5) {
                Diag.log("esp flasher: MD5 mismatch — flash $got vs image $md5")
                throw FlashError("Verify failed. Try again.")
            }
            Diag.log("esp flasher: verified, MD5 $md5")
        }

        /** Leave the bootloader and boot the firmware (RTS pulse into normal boot; FLASH_END as a backstop). */
        fun restart() {
            val l = link ?: return
            runCatching { l.setLines(false, true); Thread.sleep(100); l.setLines(false, false) }
            Thread.sleep(600)
            if (!stillInLoader()) { Diag.log("esp flasher: board restarted"); return }
            Diag.log("esp flasher: still in the bootloader — asking the ROM to run the firmware")
            runCatching {
                checked(0x02, words(0, 0, BLOCK, 0, 0))   // FLASH_BEGIN, 0 size
                send(0x04, words(1), 0)                   // FLASH_END, 1 = run user code
            }
        }

        private fun stillInLoader(): Boolean = try { drainQuiet(); trySync() } catch (e: Exception) { false }
    }

    // ---- helpers ----
    private val SYNC = ByteArray(36).also {
        it[0] = 0x07; it[1] = 0x07; it[2] = 0x12; it[3] = 0x20
        for (i in 4 until 36) it[i] = 0x55
    }

    private fun words(vararg w: Int): ByteArray {
        val b = ByteArray(w.size * 4)
        w.forEachIndexed { i, v -> putU32(b, i * 4, v) }
        return b
    }

    private fun putU32(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte(); b[at + 2] = (v shr 16).toByte(); b[at + 3] = (v shr 24).toByte()
    }

    private fun u32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun checksum(data: ByteArray): Int {
        var c = 0xEF
        for (x in data) c = c xor (x.toInt() and 0xFF)
        return c
    }

    private fun perMb(msPerMb: Long, bytes: Int): Long = maxOf(3_000L, msPerMb * bytes / 1_000_000L)

    private fun deflate(data: ByteArray): ByteArray {
        val d = Deflater(Deflater.BEST_COMPRESSION)
        try {
            d.setInput(data); d.finish()
            val out = ByteArrayOutputStream(data.size / 2)
            val buf = ByteArray(64 * 1024)
            while (!d.finished()) { val n = d.deflate(buf); out.write(buf, 0, n) }
            return out.toByteArray()
        } finally { d.end() }
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
