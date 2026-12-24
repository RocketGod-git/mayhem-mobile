# CrowLink protocol (Mayhem <-> Evil Crow RF V2)

Our own clean-room control firmware for the Evil Crow RF V2 (ESP32 + two CC1101 sub-GHz
transceivers). The app drives the board over USB serial now, and over BLE (Nordic UART
Service) next, with the exact same byte stream on both so one app driver serves every
platform (Android USB serial, iPhone/iPad BLE, Mac either).

This is our code and our protocol. We use the public MIT CC1101 chip driver as a library
only; none of the Evil Crow application firmware is used or copied.

## Transport
- USB serial: 115200 8N1, newline (`\n`) terminated lines, UTF-8/ASCII.
- BLE (later): Nordic UART Service, same line stream.
  - Service 6e400001-b5a3-f393-e0a9-e50e24dcca9e
  - RX (host->board, write)  6e400002-...
  - TX (board->host, notify) 6e400003-...

## Board radios
Two independent CC1101s, addressed as radio `0` (module A) and `1` (module B). Either can
receive or transmit on its own frequency, so the host can receive on radio 0 while
transmitting on radio 1 at the same time (the "full duplex" the two chips allow). A single
CC1101 is half duplex: it does not receive and transmit at once on the same chip.

CC1101 coverage: roughly 300-348, 387-464 and 779-928 MHz. Modulation for raw capture is
ASK/OOK; 2-FSK/GFSK/MSK are configurable for framed modes later.

## Host -> board commands (one per line)
- `PING`                      -> `OK PONG CROW <fwver> radios=<n>`
- `INFO`                      -> `OK INFO ...` (build, pins, radio state)
- `CFG <r> f=<hz> [mod=ASK|2FSK|GFSK|MSK] [drate=<bps>] [rxbw=<khz>] [dev=<khz>] [pa=max|<dBm>]`
      configure radio r. `pa` defaults to max TX power. -> `OK CFG <r>` / `ERR <why>`
- `RX <r>`                    start raw OOK edge capture on radio r -> stream `RX` lines below
- `RXSTOP <r>`                -> `OK RXSTOP <r>`
- `TXRAW <r> reps=<n> <±us> <±us> ...`
      transmit a raw OOK timing list on radio r. Durations are signed microseconds, Flipper
      RAW_Data convention: `+` = carrier on (mark), `-` = carrier off (space). Repeats the
      whole list `n` times. TX power is max by default. -> `OK TX <r> sent=<count>`
- `RSSI <r>`                  -> `OK RSSI <r> <dBm>`
- `JAM <r> mode=<name|id> f=<hz> [pa=max]`
      jam radio r on a frequency until `JAMSTOP`/`IDLE`. Each radio jams on its own, so the two can
      jam the same or different frequencies and modes at once. A clean-room port of RocketGod's Flipper
      RF jammer (github.com/RocketGod-git/flipper-zero-rf-jammer). 14 modes (0..13):
      `ook650 2fsk238 2fsk476 msk gfsk bruteforce sine square sawtooth whitenoise triangle chirp gaussian burst`.
      TX power is max by default. -> `OK JAM <r> mode=<name> f=<mhz>` / `ERR <why>`
- `JAMSTOP <r>`               -> `OK JAMSTOP <r>`
- `IDLE <r>`                  -> `OK IDLE <r>`  (radio to idle/standby; also stops RX, SCAN or JAM on r)

## Board -> host, asynchronous
- `RX <r> <count> <±us> <±us> ...`  one captured burst on radio r. Signed-µs durations are
      Flipper RAW_Data ready, so the app builds a `.sub` with no conversion. A burst ends on
      an idle gap; short noise bursts are dropped by the board.
- `ERR <why>`                 last command failed
- `LOG <text>`                human-readable diagnostics (ignored by the parser)

## Notes
- `.sub` parsing and preset tables stay in the app (ProtoPirate already handles `.sub`); the
  firmware stays protocol-agnostic: it takes a frequency + modulation + raw signed-µs timings.
- To replay a capture: `CFG` the radio to the captured frequency/preset, then `TXRAW` the
  same signed-µs list the `RX` burst gave.
- Full duplex example: `RX 0` (watch) + `CFG 1 ...` + `TXRAW 1 ...` (transmit) run together.
