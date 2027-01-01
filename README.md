# Mayhem Mobile

## Fork status

Development of this fork's experimental desktop port has stopped. The desktop port
and Android changes proposed by this fork have not been tested on HackRF hardware.
Builds and unit tests do not establish hardware compatibility or safe device shutdown.
The code remains available for reference. For the maintained project, see
[RocketGod-git/mayhem-mobile](https://github.com/RocketGod-git/mayhem-mobile).

A software defined radio that runs on the device in your hand. Mayhem Mobile drives a **HackRF** or an
**RTL-SDR** straight over USB, does all of the signal work locally, and turns the raw radio into more than
thirty apps: live aircraft, trunked dispatch, pagers, utility meters, weather balloons, satellites, mesh
networks, and much more. One shared codebase ships three ways: a **web app** (WebUSB), an **Android app**
(Kotlin + Jetpack Compose), and an **Apple app** for iPhone, iPad and Mac.

<p align="center">
  <a href="https://rocketgod.dev/mayhem-mobile/"><img src="docs/screenshots/buttons/web.png" alt="Web App, runs in Chrome or Edge" height="56"></a>
  &nbsp;
  <a href="https://play.google.com/store/apps/details?id=com.rocketgod.mayhem"><img src="docs/screenshots/buttons/android.png" alt="Android on Google Play" height="56"></a>
  &nbsp;
  <a href="https://apps.apple.com/us/app/mayhem-mobile-sdr/id6831759452"><img src="docs/screenshots/buttons/ios.png" alt="iPhone, iPad and Mac on the App Store" height="56"></a>
</p>

<p align="center"><sub>GPL-3.0&nbsp; &middot; &nbsp;34 apps&nbsp; &middot; &nbsp;379 rtl_433 device protocols&nbsp; &middot; &nbsp;HackRF + RTL-SDR&nbsp; &middot; &nbsp;no account, nothing leaves the device</sub></p>

Most of these apps were built here from the ground up, by reverse engineering the signals off the air nearby
or from recorded samples collected around the world, writing each decoder from the waveform up. Some receivers
began as ports of [PortaPack Mayhem](https://github.com/portapack-mayhem/mayhem-firmware) (credited below), but
many have no counterpart there at all. The device is the whole UI, with no PortaPack screen needed.

## See it run

The web app driving a HackRF on the desktop, every app cycling through in turn:

<p align="center">
  <img src="docs/screenshots/carousel-desktop.webp" alt="Mayhem Mobile apps cycling: Audio, Flights, Dispatch, Cell, Utility Meters, Trains, Satellites, Looking Glass and more" width="900">
</p>

The same native app on an Android phone:

<p align="center">
  <img src="docs/screenshots/carousel-phone.webp" alt="Mayhem Mobile on Android: Audio, Flights, Ham Map, Devices, Looking Glass and Satellites" width="320">
</p>

On Android it also runs straight from the web app in Chrome with a USB-OTG cable, or install it from Google Play.

<details>
<summary><b>See every app (still shots)</b></summary>
<br>

**Receive**

<p align="center">
  <img src="docs/screenshots/desktop/audio.webp" width="410" alt="Audio">
  <img src="docs/screenshots/desktop/flights.webp" width="410" alt="Flights (ADS-B)">
  <img src="docs/screenshots/desktop/flight-uat.webp" width="410" alt="Flight UAT">
  <img src="docs/screenshots/desktop/dispatch.webp" width="410" alt="Dispatch">
  <img src="docs/screenshots/desktop/cell.webp" width="410" alt="Cell">
  <img src="docs/screenshots/desktop/meters.webp" width="410" alt="Utility Meters">
  <img src="docs/screenshots/desktop/trains.webp" width="410" alt="Trains">
  <img src="docs/screenshots/desktop/satellites.webp" width="410" alt="Satellites">
  <img src="docs/screenshots/desktop/ham.webp" width="410" alt="Ham Radio">
  <img src="docs/screenshots/desktop/gmrs.webp" width="410" alt="GMRS">
  <img src="docs/screenshots/desktop/hd-radio.webp" width="410" alt="HD Radio">
</p>

**Analyze**

<p align="center">
  <img src="docs/screenshots/desktop/spectrum.webp" width="410" alt="Spectrum analyzer">
  <img src="docs/screenshots/desktop/looking-glass.webp" width="410" alt="Looking Glass wideband sweep">
  <img src="docs/screenshots/desktop/search.webp" width="410" alt="Search">
</p>

**On a phone**

<p align="center">
  <img src="docs/screenshots/phone/audio.webp" height="360" alt="Audio on Android">
  <img src="docs/screenshots/phone/flights.webp" height="360" alt="Flights on Android">
  <img src="docs/screenshots/phone/ham-map.webp" height="360" alt="Ham Map on Android">
  <img src="docs/screenshots/phone/devices.webp" height="360" alt="Devices on Android">
  <img src="docs/screenshots/phone/looking-glass.webp" height="360" alt="Looking Glass on Android">
  <img src="docs/screenshots/phone/satellites.webp" height="360" alt="Satellites on Android">
</p>
</details>

## What you need

- **A radio.** An RTL-SDR dongle (about $30, for example the RTL-SDR Blog V4) receives from 24 MHz to 1.7 GHz. A
  **HackRF One** or **HackRF Pro** receives and transmits from 1 MHz to 6 GHz, up to 20 MHz wide. A PortaPack
  running Mayhem works too, once you put it in its on-screen HackRF mode.
- **Nothing else.** Open the web app in Chrome or Edge and plug the radio in, or install the Android or Apple
  app. No account, no driver, no setup. Without a radio attached the app still opens and shows every screen.

## How it works

There is no native code and no prebuilt libraries: the radio is driven from scratch, in Kotlin on Android,
TypeScript in the browser, and Swift on Apple, each speaking the HackRF and RTL-SDR USB protocols directly. Raw
8-bit IQ comes in off the USB endpoint and every stage after that, the FFT waterfall, the demodulators, and all
the decoders, runs on the device. Retuning reprograms the radio between buffers, so the stream never drops. The
HackRF One, One r9, Pro, Jawbreaker and rad1o are recognized by their board id, and an RTL-SDR works the same way.

Two paths exist for the same HackRF, and this project is the direct one:

| Path | USB id | Who does the DSP | Driver |
|---|---|---|---|
| **HackRF-direct (this project)** | `1d50:6089` (One / One r9 / **Pro**), `604b` Jawbreaker, `cc15` rad1o | the device, in Kotlin / TypeScript / Swift | `usb/HackRfOne.kt` |
| PortaPack / Mayhem serial (not this project) | `1d50:6018` | Mayhem firmware on the device | n/a |

An RTL-SDR (RTL2832U with an R820T or R828D tuner) is driven the same way, directly over USB. A PortaPack
running Mayhem must be put in its on-screen **HackRF** mode to be used here.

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
