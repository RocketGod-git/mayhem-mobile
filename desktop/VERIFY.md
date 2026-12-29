# Verify a desktop build

One pass over a built app image (or over the installed MSI). Steps marked **[hardware]** need a
HackRF One on the machine, with the WinUSB driver (Zadig) installed for it; every other step runs
without a radio.

## Build (no hardware)

- [ ] `.\gradlew.bat :core:test :desktop:createDistributable --no-daemon` → `BUILD SUCCESSFUL`.
- [ ] `.\gradlew.bat :desktop:packageMsi --no-daemon` → an `.msi` in `desktop\build\compose\binaries\main\msi\` (needs WiX 3, which Compose downloads).
- [ ] App image: `desktop\build\compose\binaries\main\app\Mayhem Desktop\Mayhem Desktop.exe` exists.

## Install and start (no hardware)

- [ ] Start `Mayhem Desktop.exe` (or install the MSI and use its Start-menu entry): the window opens with `MAYHEM DESKTOP` and a `CONNECT HACKRF` button.
- [ ] Font bundled: `Get-ChildItem -Recurse "desktop\build\compose\binaries\main\app" -Filter JetBrainsMono.ttf` finds `...\Mayhem Desktop\app\resources\fonts\JetBrainsMono.ttf`, and the readouts are drawn with it.
- [ ] Log: `%APPDATA%\MayhemDesktop\logs\mayhem-desktop.log` exists and grows while the app runs.
- [ ] Settings: change the rate or the centre frequency, close the app, start it again → the value is kept (`%APPDATA%\MayhemDesktop\settings\mayhem.properties`).

## Radio (hardware)

- [ ] **[hardware]** The HackRF One is plugged in with the WinUSB driver: the app finds the radio.
- [ ] **[hardware]** CONNECT: the button becomes STOP, the status names the radio, and the spectrum and waterfall start to move.
- [ ] **[hardware]** STOP: the status returns to `NO RADIO` and the radio is released.
- [ ] **[hardware]** Audio: pick an output, the demodulated audio is audible, `VOL` and `MUTE` change it.
- [ ] **[hardware]** Decoding: a known signal (aircraft, pager, ...) decodes on screen.
- [ ] **[hardware]** Close the window while streaming: the app exits and the radio is released (no lingering process).

## Report

Note the commands you ran, the Gradle and JDK versions, the app version (`0.9.109`) and anything
that failed.
