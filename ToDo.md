# ToDo

Open items from a static code audit. Everything on `fix/audit-findings` has unit tests for its pure logic but has
**not been tried on a radio or phone** (no instrumented tests exist). Items marked *unverified* are not confirmed
against the manual or on hardware.

## Open

- [ ] **Check on a radio: leaving SWR tune mode.** `MD0;` is not in the CAT manual and is gone; the app now sends
      `RX;MD<previous>;RX;` after TUNE and after every sweep step. Confirm that the carrier stops between steps.
- [ ] **Check on a radio: does `RX;` empty the KY text buffer** when TS-480 compatibility is off? The manual does not say.
      If not, "Stop" on the CW tab leaves up to 80 characters to be sent.
- [ ] **Hardware check of the fixes** (see list below), especially CW pacing (`KY;` reply values), PTT with the phone mic
      (600 ms mic-ready timeout may need tuning on slow phones) and the audio retry after a USB replug.
- [ ] **Deprecation:** `ScrollableTabRow` → `PrimaryScrollableTabRow` (compiler warning).
- [ ] **Tests that still need refactoring to be possible**
  - `QmxViewModel` sweep state machine and PTT/TUNE guards: needs the serial port behind an interface / a fake.
  - `AudioBridge` loop (routing loss, retry after an exception): needs the Android audio classes behind an interface.
  - UI: log auto-scroll at the 300-line cap, firmware notice, FLAT verdict card, frequency dialog (no instrumented tests exist).
- [ ] **Callsign setting.** The default CW memory still contains `N0CALL`; sending it is now refused with a notice, but a proper
      callsign field (substituted into the memories) would be nicer.

## Done on `fix/audit-findings`

First pass:
- USB detach only disconnects when the detached device is the open one.
- Antenna: no verdict for a stopped/incomplete sweep; ties use the middle of the plateau; flat SWR gets its own `FLAT` verdict.
- Console follows the newest line past 300 entries (lines carry an increasing id).
- Audio thread recovers from a per-iteration exception instead of ending.
- Long CW messages are sent chunk by chunk, each after `KY;` reports room.
- Firmware parsed from `VN`; notice below 1_04_004; `SR;` not polled on older firmware.
- PTT with the phone mic restores the SSB source (`SS`) the radio had at connect time.

Second pass (former ToDo items):
- Band chip highlight derives from `BandPlan` (`Cat.bandOf`); the top of 10 m and 6 m now highlights. `Cat.bands` only holds the
  CW/FT8 jump frequencies.
- FSK-R (mode 9) added to `Cat.Mode`; one `isRestorableMode` / `isDigitalMode` replaces three `listOf(1, 2, 3, 5, 6, 7, 9)` literals.
- Sweep `finally` no longer writes a frequency into a reset state; `sweeping` is set synchronously before the coroutine launches
  and cleared if the job is cancelled before it starts.
- Protocol numbers formatted with `Locale.ROOT` (`Cat.ritCmd`, `Cat.keyerSpeedCmd`, `Cat.formatFreq`), tested under a Devanagari-digit locale.
- CW and console keyboard "Send" are guarded (not connected / blank); the console says so instead of logging a command that was never sent.
- Raw console upper-cases the two-letter command (`fa;` → `FA;`).
- `UsbDeviceConnection` closed when `open` fails; errors from a replaced `SerialInputOutputManager` are ignored.
- Pending frequency dropped on disconnect (conflated `Channel` replaces the polling `freqSender` loop, which also removes the 25 Hz wake-up).
- `AudioBridge.stop()` no longer joins on the main thread; each audio thread has its own run flag, so a late old thread cannot
  touch a newer one's state.
- `AudioBridge` never opens a stream with a `null` device (no fallback to the default route / USB feedback loop).
- PTT with the phone mic keys the radio only after the audio thread is capturing; otherwise it refuses and logs it.
- CAT timeout (`QB`/`QC`): the radio's own values are read at connect and restored on switching the option off or disconnecting.
- Default `N0CALL` memory is not sent; the CW tab shows why.
- "Keep screen on" is now a setting (default on, as before) and is released when the Activity goes away.
- Frequency dialog validates live (range, preview) instead of closing silently; `parseUserFreq` accepts `7.074.000`.
- Dead code removed: `stopAll()`, `material-icons-core`, redundant `combinedClickable(enabled = true)`.
- New tests: `CwPacerTest` (pacing, drop on refusal, queueing, clear), frame splitting, `TB` parsing, frequency parsing, RIT/KS commands,
  watchdog restore, band lookup (`kotlinx-coroutines-test` added as a test dependency).
