# Mayhem Mobile

A software defined radio that runs on the device in your hand. Mayhem Mobile drives a **HackRF** or an
**RTL-SDR** straight over USB, does all of the signal work locally, and turns the raw radio into more than
thirty apps: live aircraft, trunked dispatch, pagers, utility meters, weather balloons, satellites, mesh
networks, and much more. One shared codebase ships three ways: a **web app** (WebUSB), an **Android app**
(Kotlin + Jetpack Compose), and an **Apple app** for iPhone, iPad and Mac.

Run it now in Chrome or Edge, no install:
**https://rocketgod.dev/mayhem-mobile/**

Most of these apps were built here from the ground up, by reverse engineering the signals off the air nearby
or from recorded samples collected around the world, writing each decoder from the waveform up. Some receivers
began as ports of [PortaPack Mayhem](https://github.com/portapack-mayhem/mayhem-firmware) (credited below), but
many have no counterpart there at all. The device is the whole UI, with no PortaPack screen needed.

Two paths exist for the same HackRF, and this project is the direct one:

| Path | USB id | Who does the DSP | Driver |
|---|---|---|---|
| **HackRF-direct (this project)** | `1d50:6089` (One / One r9 / **Pro**), `604b` Jawbreaker, `cc15` rad1o | the device, in Kotlin / TypeScript / Swift | `usb/HackRfOne.kt` |
| PortaPack / Mayhem serial (not this project) | `1d50:6018` | Mayhem firmware on the device | n/a |

An RTL-SDR (RTL2832U with an R820T or R828D tuner) is driven the same way, directly over USB. A PortaPack
running Mayhem must be put in its on-screen **HackRF** mode to be used here.

## Screenshots

<p align="center">
  <img src="play/en-US/phone/1-launcher.png" alt="App launcher" height="430">
  <img src="play/en-US/phone/2-adsb.png" alt="Live aircraft on the map (ADS-B)" height="430">
  <img src="play/en-US/phone/3-audio.png" alt="Audio with the live waterfall" height="430">
  <img src="play/en-US/phone/4-lookingglass.png" alt="Looking Glass wideband sweep" height="430">
</p>

## How it works

There is no native code and no prebuilt libraries: the radio is driven from scratch, in Kotlin on Android,
TypeScript in the browser, and Swift on Apple, each speaking the HackRF and RTL-SDR USB protocols directly. Raw
8-bit IQ comes in off the USB endpoint and every stage after that, the FFT waterfall, the demodulators, and all
the decoders, runs on the device. Retuning reprograms the radio between buffers, so the stream never drops. The
HackRF One, One r9, Pro, Jawbreaker and rad1o are recognized by their board id, and an RTL-SDR works the same way.

## Apps

Every app runs from raw IQ on the device, on all three platforms, with nothing but the dongle. Games and
PortaPack-hardware screens (battery, touch calibration, SD card, external modules, flashing) are out of scope.

**Receive**

- **Audio**: WFM, NFM, AM and SSB, with a slide-to-tune waterfall, squelch, and bookmarks that scan.
- **HD Radio**: the digital HD subchannels, station data, album art and traffic.
- **Dispatch**: trunked voice (P25, DMR, NXDN, TETRA and Motorola Smartnet), followed across a whole band at once.
- **Pagers**: FLEX and POCSAG (alpha, numeric and tone).
- **Mesh**: Meshtastic, MeshCore and LoRaWAN.
- **Flights**: ADS-B on 1090 MHz, with a live map and table.
- **Flight UAT**: UAT on 978 MHz, with aircraft, weather and NEXRAD.
- **Flight Msgs**: ACARS and VDL Mode 2.
- **Trains**: end-of-train (EOT) and Positive Train Control (PTC).
- **Ships**: AIS on the marine band.
- **Cell**: LTE and 5G NR cell info and emergency alerts.
- **Devices**: car keys, remotes, gate openers and TPMS tire sensors (the full rtl_433 protocol set).
- **JS8**: HF JS8Call, with groups.
- **Ham Radio**: SSB, CW and repeaters, plus RTTY, PSK31, FT8, SSTV and DMR decode, satellite tracking and a logbook.
- **Repeaters**: every repeater and simplex channel in the span at once.
- **CB Radio**: all 40 channels at once.
- **GMRS**: all 30 GMRS channels and MURS at once.
- **Ham Map**: APRS, FT8 and JS8 positions on a map.
- **Utility Meters**: ERT, Neptune R900, ORION, wireless M-Bus and Landis+Gyr Gridstream.
- **Bluetooth**: BLE advertising on 2.4 GHz.
- **Wi-Fi**: networks, clients and Zigbee.
- **Satellites**: track and decode, including NOAA APT and Meteor LRPT weather pictures.
- **Satcom**: Inmarsat STD-C EGC and Aero ACARS.
- **Weather Balloons**: radiosondes across 400 to 406 MHz, every type decoded, with flight tracks and a predicted landing.
- **TV**: ATSC, the guide and still pictures.
- **Prowl**: hunts live voice across the band.

**Analyze**

- **Spectrum**: a full analyzer, down to zero span.
- **Analyzer**: turns an unknown burst into its bits.
- **Looking Glass**: a wideband stitched sweep.
- **Search**: finds the active channels across a range.

**Transmit** (off until you confirm an antenna or a dummy load, for use on your own equipment)

- **Transmit**: OOK, Morse, tone and pager generators, and raw IQ replay.
- **Troll**: novelty transmitters.

**Tools**

- **Capture**: records raw IQ to a file.
- **Settings**: theme, about and the rolling credits.

Many of these were written here from the signal up, by reverse engineering live or recorded transmissions. The
receivers that began as ports of PortaPack Mayhem (ADS-B, AIS, APRS, FLEX, POCSAG, ERT, BLE, Looking Glass and
Search) are credited below.

## Using it

Switch apps from the launcher grid. To tune, press the waterfall and slide, or key a frequency into the keypad,
or wheel the digits of the readout. The gain rides an AGC by default, and a tap hands it back to you. The
decoders are exercised against live signals off the air and against recorded samples from around the world, and
every transmitter is checked against its own receiver.

## In the browser

Open **https://rocketgod.dev/mayhem-mobile/** in Chrome or Edge, plug in the radio, and grant it when the browser
asks. It is the full app over WebUSB, on Android, Windows, macOS, Linux and ChromeOS, and it installs as a PWA.
Safari and Firefox do not support WebUSB. The Android app adds what a browser cannot: it launches on plug-in,
keeps running in the background, and writes captures straight to storage.

## Look and feel

Flat, dark, monospace: solid fills, one-pixel edges, an accent stripe across the status bar, the PortaPack
screen's language, scaled to a phone. **Settings → Theme** offers Mayhem's own firmware skins (Default,
Yellow, Aqua, Green, Red, Dark, lifted from `firmware/application/theme.cpp`) next to the *Mayhem Mobile*
default and Wardrive Go's *Cyan* palette; the choice persists. Layouts adapt to the window: phones stack
the waterfall above the controls, anything from 720 dp wide (or landscape) goes two-pane with the waterfall
left and controls right, and type/spacing scale up on tablets.

## Building

The web app: `cd web && npm ci && npm run build`. The Android app: `./gradlew assembleDebug` (JDK 17). Every
push to `main` builds and ships automatically.

**Power:** a HackRF, especially the Pro, can draw more than a phone's USB port supplies; use a powered OTG hub
if the radio delivers all zeros or drops out.

## Made by

RocketGod, [RocketGod.dev](https://rocketgod.dev), for The Pirates' Plunder crew:
[discord.gg/thepirates](https://discord.gg/thepirates).

## Credits

Settings on both platforms carry a rolling credits window (PortaPack style) with Mayhem's own contributor
lists and, for every receiver, the authors named in the source files it was ported from (`web/src/credits.ts`
and `ui/Credits.kt` hold the same text). In short:

- **PortaPack Mayhem**: [portapack-mayhem/mayhem-firmware](https://github.com/portapack-mayhem/mayhem-firmware)
  (GPL-3.0). The app model, the theme palettes (`theme.cpp`), and the receivers ported here: `proc_flex.cpp`,
  `proc_pocsag2` / `pocsag.cpp` (the EccContainer BCH(31,21) corrector is a direct port), `proc_ais` /
  `ais_packet.cpp`, `proc_aprsrx` / `aprs_packet.hpp`, `proc_ert` / `ert_packet.cpp`, `proc_btlerx` (whitening and
  CRC), `proc_adsbrx`, Looking Glass and Search.
- **HackRF**: [greatscottgadgets/hackrf](https://github.com/greatscottgadgets/hackrf). The USB vendor protocol,
  gain ranges and board IDs come from libhackrf and the HackRF firmware (Great Scott Gadgets, Jared Boone,
  Michael Ossmann and contributors).
- **multimon-ng**: [EliasOenal/multimon-ng](https://github.com/EliasOenal/multimon-ng) (GPL-2.0). The FLEX
  decoder lineage behind Mayhem's `proc_flex` (Tom Sailer, Elias Oenal, Craig Shelley and contributors).
- **dump1090**: [antirez/dump1090](https://github.com/antirez/dump1090) (BSD). The Mode-S preamble / CRC / CPR
  approach the ADS-B decoder follows.
- **PDW**: the FLEX + POCSAG on one channel idea and the message line format.
- **Wardrive Go**: the author's earlier Android SDR app. The HackRF driver, SDR engine and
  ADS-B decoder started there.

## License

GPL-3.0 (see [`LICENSE`](LICENSE)). Mayhem firmware is GPLv3 and this app ports its DSP/UI model, so the
port is GPLv3 too; the SDR code lifted from Wardrive Go is the same author's and is relicensed
here under GPLv3.

## 🤝 Community

Join **The Pirates' Plunder** on Discord:

➡️ **[https://discord.gg/thepirates](https://discord.gg/thepirates)**

<img width="1500" height="1000" alt="rocketgod_logo_transparent" src="https://github.com/user-attachments/assets/b14191a5-b509-44c4-be17-ad51e3226ec8" />
