# Mayhem Desktop (desktop build)

Development has stopped. This desktop port is experimental and has not been tested
on HackRF hardware. Builds and unit tests do not establish hardware compatibility
or safe device shutdown. The code remains available for reference; no further
development or hardware testing is planned by this fork's author.

A native desktop build of Mayhem for the **HackRF One**: the same DSP, decoders and apps as the
Android app, in a Compose Multiplatform window on Windows. The desktop module (`:desktop`) reuses the
shared JVM core (`:core`); it does not change the Android app (`:app`).

This module is **not upstream yet**. It lives in the fork <https://github.com/Pinaplast/mayhem-mobile>;
upstream is <https://github.com/RocketGod-git/mayhem-mobile>.

## Requirements

| Need | Why |
| --- | --- |
| JDK 21 (Temurin) | runs the Gradle build; the modules themselves target JVM 17 |
| Android SDK (`ANDROID_HOME` or `local.properties`) | the root build still configures `:app`, so Gradle needs an SDK location even for desktop-only tasks |
| Windows 10/11 | the app image and the MSI are Windows-only, and the HackRF driver is WinUSB |
| WinUSB driver for the HackRF One (Zadig) | `libusb` needs the radio on a WinUSB-compatible driver; the stock driver does not work |
| A HackRF One | only for the radio features; the app starts and runs without one |

## Build, run, package (PowerShell)

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-21"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
cd "C:\Users\pinaplast\Desktop\Mayhem Desktop Port\mayhem-mobile"

# Run from source
.\gradlew.bat :desktop:run --no-daemon

# Core unit tests plus the app image (no installer)
.\gradlew.bat :core:test :desktop:createDistributable --no-daemon

# The MSI installer (needs WiX 3; Compose downloads it)
.\gradlew.bat :desktop:packageMsi --no-daemon
```

Outputs:

- app image: `desktop\build\compose\binaries\main\app\Mayhem Desktop\` (`Mayhem Desktop.exe`)
- installer: `desktop\build\compose\binaries\main\msi\`

The bundled JetBrains Mono font lives in `desktop\resources\common\fonts\` and reaches the app image
as `Mayhem Desktop\app\resources\fonts\JetBrainsMono.ttf` (the launcher points
`compose.application.resources.dir` at that folder).

## Where the app keeps its files

| What | Windows | Linux / macOS |
| --- | --- | --- |
| Log | `%APPDATA%\MayhemDesktop\logs\mayhem-desktop.log` | `~/.mayhem/logs/mayhem-desktop.log` |
| Settings | `%APPDATA%\MayhemDesktop\settings\<store>.properties` (`mayhem.properties`, `flipper.properties`, ...) | `~/.mayhem/settings/<store>.properties` |
| Cache | `%APPDATA%\MayhemDesktop\cache\` | `~/.mayhem/cache/` |

Log lines also go to the console, so a run started from a terminal shows them live.

## Verified without a radio / needs a radio

Verified without hardware (checklist in [VERIFY.md](VERIFY.md)):

- `:core:test` passes and the desktop module compiles;
- the app image and the MSI build and start;
- the font ships inside the app image;
- the log file is written and the settings survive a restart.

Needs the HackRF One (hardware, user-side):

- CONNECT: opening the radio, reading its settings, tuning rate and centre frequency;
- the live spectrum and the waterfall;
- decoding and the audio output (device, volume, mute);
- STOP, and closing the window while streaming (the radio has to be released).

## License

GPL-3.0, the same license as the rest of the project (see [`../LICENSE`](../LICENSE)).
