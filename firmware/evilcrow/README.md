# CrowLink firmware (Evil Crow RF V2)

Our own clean-room control firmware for the Evil Crow RF V2 (ESP32 + two CC1101). The app drives it over USB
serial with the CrowLink line protocol in PROTOCOL.md (RX, TX, full duplex, and an RSSI SCAN sweep for a waterfall).

## Build
PlatformIO (installs the ESP32 toolchain on the first run):

    python -m pip install --quiet platformio
    python -m platformio run

Outputs are in `.pio/build/esp32dev/` (bootloader.bin, partitions.bin, firmware.bin).

## One merged image (what the flashers write at 0x0)

    BA=$(python -c "import platform,glob,os;print(glob.glob(os.path.expanduser('~/.platformio/packages/framework-arduinoespressif32/tools/partitions/boot_app0.bin'))[0])")
    python -m esptool --chip esp32 merge-bin -o dist/crowlink.bin --flash-mode dio --flash-freq 40m --flash-size 4MB \
      0x1000 .pio/build/esp32dev/bootloader.bin 0x8000 .pio/build/esp32dev/partitions.bin 0xe000 "$BA" 0x10000 .pio/build/esp32dev/firmware.bin

A prebuilt merged image is in `dist/` already.

## Flash (CH340 serial, auto-reset)

    python -m esptool --chip esp32 --port <PORT> --baud 460800 write_flash 0x0 dist/crowlink-evilcrow-v2-0.2.4.bin

If it will not auto-enter download mode, hold the board's BOOT button while esptool connects.

## Test

    python bench.py probe          # PING, INFO, both CC1101 present
    python bench.py rx 20 433.92   # listen for a 433 fob
    python bench.py duplex         # on-board TX-on-1 / RX-on-0 loopback

Or raw, over the serial port at 115200: `PING`, `INFO`, `SCAN 0 start=433000000 step=30000 n=64`, `SCANSTOP 0`.
A healthy SCAN streams rows of per-channel RSSI in dBm that VARY with real signal; a flat row of one value means the
RSSI was read before the chip settled in RX. 0.2.2 pre-calibrates each channel and lets the RSSI settle so the sweep
reads real signal, tri-states GDO0 at idle so the board stays reflashable, and 0.2.3 zeroes the driver's per-band
frequency offsets so TX and RX land on the asked frequency (bench: 433.920 reads 433.9176, about -5.5 ppm).
