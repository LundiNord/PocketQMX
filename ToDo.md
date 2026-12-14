# ToDo

Open items from a static code audit (no device testing). Line numbers refer to `main` before the
`fix/audit-findings` branch. Items marked *unverified* have not been confirmed against the manual or on a radio.

## Bugs (minor)

- [ ] **Band chip highlight uses magic offsets** (`MainActivity.kt`, `Cat.bands` loop: `cwHz - 300_000 .. digiHz + 400_000`).
      The top of 10 m (above 28.474 MHz) and 6 m (above 50.713 MHz) is never highlighted. Derive it from `BandPlan.germany`
      (or one shared band table) instead of the second list in `Cat.bands`.
- [ ] **Mode 9 (FSK-R) is missing from `Cat.Mode`.** `BandPlan.occupied`, the tune/sweep mode restore lists and the manual all know it.
      In mode 9 the display shows "--", no mode chip is selected, `setBand` treats it as CW and the CW tab says "not in CW mode".
      Add `DIGIR(9, "DIGI-R")` (and decide on a shared `RESTORABLE_MODES` set instead of three `listOf(1,2,3,5,6,7,9)` literals).
- [ ] **Sweep `finally` writes `opFreq = savedFreq` into an already reset state** after a mid-sweep disconnect, so the display shows a
      frequency while disconnected (`QmxViewModel.startSweep`). Skip the state update when `port == null`.
- [ ] **Locale-dependent protocol strings.** `"%03d".format(...)` in `ritBy` and `setWpm` uses the default locale; in locales with
      non-ASCII digits (ar, fa, hi, …) the command is corrupted (and `US_ASCII` turns the digits into `?`). Use `Locale.ROOT`
      for anything sent to the radio.
- [ ] **CW IME "Send" action** calls `sendCw` and clears the field even when disconnected or blank (the button is guarded, the keyboard action is not).
      The console's keyboard Send does the same and logs a command that was never sent.
- [ ] **Raw console does not uppercase** the command; `fa;` is rejected by the radio.
- [ ] **Leaked `UsbDeviceConnection`** when `p.open(conn)` throws in `open()`: add `conn.close()` in the error path.
- [ ] **`MD0;` in `tune(false)` and the sweep `finally` — *unverified*.** The manual lists MD 1, 2, 3, 5, 6, 7, 8, 9 only. Probably a
      redundant no-op (restoring the previous mode already leaves SWR mode); check on a radio whether it returns `?;`.
- [ ] **`FreqDialog` closes silently** when the typed frequency is outside the accepted 100 kHz – 60 MHz range (`setFrequency` returns early).
- [ ] **`parseUserFreq` rejects the displayed format** (`7.074.000`); only plain numbers parse.

## Robustness / design

- [ ] **`sweeping` is set inside the sweep coroutine**, not before `launch`. For a few milliseconds the PTT/TUNE guards still see `false`.
      Set it synchronously in `startSweep` (and reset it in `finally`).
- [ ] **Late `onRunError` from an old `SerialInputOutputManager`** can disconnect a freshly reopened connection after a quick replug.
      Ignore errors from a manager that is no longer `ioManager`.
- [ ] **`pendingFreq` survives a disconnect** and is sent after the next connect. Clear it in `disconnect()`.
- [ ] **`AudioBridge.stop()` joins the audio thread on the main thread** (up to 1 s). If the join times out, a second thread can be started.
- [ ] **Default routing fallback in `AudioBridge`.** With no microphone listed (`micId == -1`) or no output (`outputId == -1`),
      `record(null)` / `track(null)` use the default route, which Android points at an attached USB device: radio audio would be fed back
      to the radio. Refuse to start the stream instead of passing `null`.
- [ ] **PTT keys the radio before the audio thread has switched to the mic** (`ptt()` → `TX;` immediately, `AudioRecord` reopens afterwards).
      Wait for `audio.state.transmitting` (with a timeout) before `TX;` when the phone mic is used.
- [ ] **`QB1` (CAT timeout) stays active in the radio after the app disconnects** (session-only setting). Other CAT software that does not
      poll will be dropped out of TX after 10 s. Send `QB0;` on a clean disconnect, or document it.
- [ ] **Default memory `CQ CQ DE N0CALL N0CALL K`** can go on air unedited; there is no callsign setting. Consider a callsign field and substitution.
- [ ] **`FLAG_KEEP_SCREEN_ON` is permanent**, also with audio running in the background. Make it a setting or limit it to while transmitting.

## Unnecessary code

- [ ] `QmxViewModel.stopAll()` is never called: remove.
- [ ] `material-icons-core` dependency is unused (no `Icons` import anywhere) and ships unminified: remove from `app/build.gradle.kts`.
- [ ] `freqSender()` wakes up 25 times a second for the whole life of the ViewModel, connected or not. Use a conflated `Channel`
      (or run it only while connected).
- [ ] `combinedClickable(enabled = true, …)` in `CwTab`: `true` is the default.
- [ ] Two band tables (`Cat.bands` and `BandPlan.germany`): merge, see the highlight item above.
- [ ] `AudioService.stop(app)` in `onCleared()` duplicates what `disconnect()` → `setAudio(false)` already does when audio is on
      (keep it if you want the belt-and-braces stop for the audio-off case, but say so in a comment).

## Tests still missing

- [ ] `QmxViewModel.onFrame` / `onBytes` (frame splitting, `TB` parsing with `;` or spaces in decoded text, `?;` handling).
- [ ] `parseUserFreq` boundaries (99.9, 100, 99_999, 100_000, comma decimal, `7.074.000`).
- [ ] Sweep state machine (stop, SWR lock, disconnect) and the PTT/TUNE/sweep guards: needs the ViewModel behind an interface or a fake port.
- [ ] `AudioBridge` loop (routing loss, retry after exception): needs the Android audio classes behind an interface.
- [ ] CW pacing in `pumpCw` / `waitForKyRoom` (only `Cat.kyReady` and the chunk sizes are unit tested).
- [ ] UI: log auto-scroll at the 300-line cap, firmware notice, FLAT verdict card (no instrumented tests exist).

## Done on `fix/audit-findings` (for reference, still needs a test on the radio)

- USB detach only disconnects when the detached device is the open one.
- Antenna: no verdict for a stopped/incomplete sweep; ties use the middle of the plateau; flat SWR gets its own `FLAT` verdict.
- Console follows the newest line past 300 entries (lines carry an increasing id).
- Audio thread recovers from a per-iteration exception instead of ending.
- Long CW messages are sent chunk by chunk, each after `KY;` reports room (normal mode: buffer empty = `KY2`; TS-480 mode: `KY0`).
- Firmware is parsed from `VN`; a notice appears below 1_04_004 and `SR;` is not polled on older firmware.
- PTT with the phone mic restores the SSB source (`SS`) the radio had at connect time.
