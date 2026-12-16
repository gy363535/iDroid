# Background power saving — on-device A/B evidence

Device: Xiaomi onyx / 25053RT47C, HyperOS, Android 16. 8 cores (100% = one full core, 800% = all cores saturated).
Guest: iOS Kugou (kgyouth) random playback, real music playing throughout.

All numbers below are **measured on a real device**, not estimates. Sampling: full `/proc` walk, summing CPU-time deltas for every process under the iDroid UID (backboardd, binder, kgyouth, audiomxd, ...), 20–30 s per sample. Frame rate / draws / GPU time from `gpu-host.log`. Temperature from `thermal_zone`. "Audio" from `audio_flinger` AudioTrack state (`A` = actively playing).

## The headline number

| Scenario | Total guest CPU | backboardd | Render fps | draws/s | GPU time | Audio |
|---|---|---|---|---|---|---|
| Foreground playback (baseline) | **479.4%** | 154.3% | ~122 | 8,991 | ~551 ms/s | playing |
| Optimized background (panel → Android) | **142.8%** | 17.6% | 12–14 | 154–180 | ~8.9 ms/s | **still playing** |

**Total guest CPU: 479.4% → 142.8% (−70.2%). Renderer backboardd: −88.6%. GPU time: −98%. Music never stops.**

Temperature also drops: 51.2→49.1 °C (foreground) vs 40.6→40.0 °C (optimized background).

## Why the naive approach doesn't work (and what does)

The obvious idea — just send the guest display-power control (`IDSL`) when the panel goes to Android — **does nothing while music is playing**. Measured: CPU stayed at 466.5% (vs 487.2% foreground), frames stayed at 118/s. Reason: `IDSL` only stops the *host* from presenting guest frames; the guest's foreground music app keeps its Core Animation at full frame rate, so the idle GPU host keeps burning CPU. (An earlier "−88%" figure was measured with the guest sitting idle at the iOS home screen, i.e. **not** playing music — it was discarded.)

What actually works is putting the guest's **music app into the background** — the same thing a real iPhone does on lock. This is done by sending a guest HOME key tap (`page=0x0C consumer`, `usage=0x40`) immediately before the display-power control, over one short control-only connection:

- iOS suspends the foreground app's UI renders: ~120 → ~12 frames/s, draws 12,655 → 154, GPU time 517 ms → 1.9 ms.
- Audio runs through an independent `AudioLink` and is **not** touched, so playback continues seamlessly.
- Decoder work (`kgyouth` ~56%) and system audio (`audiomxd` ~34%) remain — these are the irreducible cost of actually playing music, which is why the total settles at ~143% rather than near zero.

## On-device log excerpt (optimized background transition)

```
iDroidPowerSave: guest dimmed for background, boot=<generation>
iDroidControl:   guest HOME: app backgrounded for power save
iDroidPowerSave: panel power: sleep=true (IDSL, no display stream)
```

Audio state sampled at the start and end of the run: `start=True end=True` — playback uninterrupted.

## Robustness: every "back to Android" path

Pressing Android HOME sometimes makes iOS mis-touch and move the panel through `onPause` / `onWindowFocusChanged` without a clean `onStop`. The power-save trigger is therefore attached to all of these callbacks (`onPause`, loss of window focus, `onStop`) and collapsed by an idempotent latch, so a single switch emits exactly one dim and one wake, and a quick mis-touch switch-back skips a not-yet-fired dim. Wake-up (on `onResume` / focus regained / `onStart` / confirmed boot) restores the guest; because audio was never stopped, playback resumes without a gap. State is bound to the boot generation so a guest that ended and rebooted can't be dimmed/woken on behalf of a previous session.

## Opt-in and discoverability

Power saving is an opt-in switch in Settings → Device ("Background music power saving"). On first time leaving for Android while audio is playing, a high-priority notification offers to add the live-lyric home-screen widget, so the user gets both the battery win and an on-screen lyric display.

## Desktop lyric widget (included)

- Reads the guest's real now-playing data from `userCurrentPlayList.plist` (not the lagging `PlayedHistory.plist`): title, artist, cover, singer avatar, duration.
- Decrypts Kugou `krc18` lyrics (16-byte XOR key, skip 4-byte header, zlib) and renders three synced lines (current + two following).
- Timing is stateless and restart-proof: `position = snapshotProgress + (now − plist mtime)`. Kugou only rewrites the plist on discrete events (track change / seek / pause) and freezes it during playback; anchoring to the file's own mtime makes the position independent of when the widget process was (re)started. `currentProgress` unit is auto-detected (≤1 = fraction, >1 = seconds) because Kugou writes both.
- Card background color is derived from the cover art, so it changes per song. Play/pause/prev/next use short control-only panel taps.

Screenshots (real device, Android home screen with the guest playing in the background):
- `widget_live_lyrics.png` — purple card, avatar, three synced lyric lines, controls.
- `widget_lyrics_rolling.png` — different song, blue card, color follows the cover.
- `widget_lyrics_visible.png` — lyric line progression.
