# Pocket QMX

An Android app that controls a QRP Labs QMX / QMX+ transceiver over USB-C, using the radio's CAT command set
(QMX CAT programming manual, firmware 1_04_004).

Requires Android 16 or later. Install the APK, then connect the QMX to the phone with a USB-C **data** cable (an OTG cable or a C-to-C data cable).
Android offers to open Pocket QMX. Tick "always" and the app connects automatically every time you plug in.

## Screenshots

<table>
  <tr>
    <td align="center"><img src="docs/screenshots/radio.png" width="250" alt="Radio tab: frequency display, meters, LCD mirror, tuning knob and bands"><br><sub>Radio: tuning, bands and meters</sub></td>
    <td align="center"><img src="docs/screenshots/audio.png" width="250" alt="Audio tab: QMX sound card to phone speaker, phone mic for SSB"><br><sub>Audio: phone speaker and mic</sub></td>
    <td align="center"><img src="docs/screenshots/cw.png" width="250" alt="CW tab: memories and decoded CW"><br><sub>CW: memories and decoder</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/antenna.png" width="250" alt="Antenna tab: SWR sweep of 40 m with a too-long verdict"><br><sub>Antenna: end-fed trimming sweep</sub></td>
    <td align="center"><img src="docs/screenshots/band-warning.png" width="250" alt="Notice when tuned outside the German amateur bands"><br><sub>German band notice</sub></td>
    <td></td>
  </tr>
</table>

<sub>Rendered from the app's own UI with example radio data.</sub>

## Features
- Large frequency display: tap it to type a frequency (7074, 7.074 or 7074000)
- Rotary tuning knob with haptic detents, ± step buttons, steps from 10 Hz to 100 kHz
- Band buttons from 160 m to 6 m: a band button goes to the CW or FT8 frequency for the current mode. Band ▲/▼ use the QMX's own band table.
- Modes: LSB, USB, CW, CW-R, AM, DIGI
- Sideband hint: in LSB/USB, suggests the conventional sideband for the frequency (LSB below 10 MHz, USB from 10 MHz
  up, USB on 60 m) with a one-tap switch. On 30 m it notes that SSB doesn't fit the 800 Hz bandwidth limit.
- VFO A / B / Split, A→B, A⇄B swap
- RIT on/off, ±10/±50 Hz, clear
- S-meter while receiving, and output power and SWR while transmitting
- A live mirror of the QMX's 16×2 LCD
- AF (volume) and RF gain sliders
- Hold-to-PTT and hold-to-TUNE (SWR tune mode, MD8): the radio transmits only while your finger is on the button
- CW keyer: WPM slider, typed messages, 4 editable memories (long-press to edit), and output from the QMX's built-in CW decoder
- Phone audio: the QMX's USB sound card plays through the phone speaker, headphones or Bluetooth, and the phone mic
  transmits SSB through the QMX (PTT sends `SS0;TX;`). Includes volume, mic gain and level meters.
  Audio keeps playing in the background and with the screen off, via a foreground service whose notification
  shows the frequency and mode and has a Stop button.
- German band notice: a warning appears when the transmit frequency (VFO B in split) is outside the bands
  allowed for your licence class (A, E or N) under AFuV Anlage 1 (BGBl. 2024 I Nr. 175), or when the signal
  for the current mode would cross a band edge. It checks frequency limits only, not power or bandwidth limits.
  It is an aid only: you are responsible for staying within your licence.
- Antenna tab for trimming end-fed antennas: sweeps a band in 21 steps, keying SWR tune mode (`MD8;`) briefly at each
  step and reading the SWR. It finds the resonance from the SWR minimum and tells you whether the wire is too long
  or too short for your target frequency. With the wire length entered, it also estimates how much to cut or add
  (length scales with 1/f). Sweeps stay inside the legal band for your licence class. They stop on Stop, when the
  app leaves the screen, or when the QMX's SWR protection trips, and afterwards restore your frequency and mode.
- Raw CAT console for any command, including `MM` menu get/set
- Set the QMX clock to UTC, reset the SWR lock, power off the QMX

## Safety behaviour
- The DTR and RTS lines are held low, because QMX firmware can key CW/PTT from DTR.
- The app never sends CR/LF, because a carriage return switches the QMX port into terminal mode.
- `RX;` is sent when you release PTT or TUNE, when the app disconnects, and first thing when it connects (the radio may
  still be transmitting if the link dropped). Going to the background ends every transmission the app started, including
  CW messages and console commands.
- Settings the app changes on the radio (SSB source, SWR tune mode, CAT timeout) are put back, after a dropped link on
  the next connect.
- Frequency, VFO and mode controls are locked during an antenna sweep.
- The optional TX watchdog (on by default) sets the QMX CAT timeout to 10 s (`QC10;QB1;`), so the radio drops out of
  transmit if the phone or cable goes away. This is a session-only setting and is not saved to the radio's EEPROM.

## Build
Requires JDK 17+ and the Android SDK (platform 37.1).

    ./gradlew assembleRelease
    # -> app/build/outputs/apk/release/app-release-unsigned.apk

The release APK is unsigned; sign it with `apksigner` from the Android build tools before installing it.

## Code
- `Cat.kt`: CAT protocol helpers (IF parsing, command builders). Unit tested in `app/src/test`.
- `RadioOverrides.kt`: what the app has changed on the radio and how to put it back. Unit tested.
- `CwPacer.kt`: feeds long CW texts to the radio as its buffer empties. Unit tested.
- `QmxViewModel.kt`: USB serial connection (usb-serial-for-android), polling, and radio state
- `MainActivity.kt`: Jetpack Compose UI

## License
MIT, see [LICENSE](LICENSE).
