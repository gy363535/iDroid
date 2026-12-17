# On-device A/B evidence — background playback power saving (PR #2672, v0.10 build)

**Device:** Xiaomi/Redmi 25053RT47C (onyx), HyperOS, Android 16, Snapdragon 8 Elite.
**Build under test:** upstream `v0.10` base + this PR (background playback + ringer + opt-in power saving with guest HOME + IDSL), signed `CN=iDroid local`, installed over the previous build with `adb install -r` (user data preserved).
**Playback app:** Kuwo Music (酷我音乐), same track throughout the A/B window; guest audio link alive in every phase.
**Sampling:** per-UID aggregate of `/proc/<pid>/stat` CPU-time deltas across **all** guest processes (uid 10587; backboardd, binder, kgyouth/kugou, audiomxd, videocodecd, SpringBoard, …), 20–25 s per window, plus `gpu-host.log` frame/present lines and thermal zones. 100% = one full core, 800% = all eight.

## A — foreground playback baseline (Kuwo in guest foreground, full-rate render)

```
===== A-前台播放基准(HOME前) (25s wall=25.0s, 197 guest procs) =====
    226.7%  binder:18177_2
    167.6%  backboardd
     76.0%  kgyouth
     54.3%  videocodecd
     21.1%  ev.idroid.panel
     19.3%  audiomxd
  ---- iDroid UID CPU TOTAL = 591.5%  (100%=1 core, 800%=all) ----
  温度: 47.7 -> 48.7 C (delta +1.0)
  gpu fps: 119.8 -> 120.0
  音频活跃: start=True end=True 全程=YES
```

`gpu-host.log` during A (continuous 120 fps presentation):
```
gpu-host: the display: 121 frames to the app in 1.01 s (121 presents asked, 120 released, 0 dropped, ...)
gpu-host: the frame hint: 120 frames in 1.00 s took 7.0 ms from swap to picture at the median ...
```

## B — after switching to Android (guest HOME + IDSL engaged, music continues)

Trigger logcat (captured live on device at 01:00:59):
```
12-18 01:00:59.721 I iDroidPowerSave: guest HOME: app backgrounded for power save
12-18 01:00:59.722 I iDroidPowerSave: panel power: sleep=true seq=182787 (HOME + IDSL)
12-18 01:00:59.721 I iDroidPowerSave: guest display dimmed for background, path=.../panel.sock
```

```
===== B-后台省电(HOME+IDSL后) (25s wall=25.0s, 197 guest procs) =====
     50.2%  kgyouth
     40.6%  audiomxd
      7.4%  SpringBoard
      7.3%  ev.idroid.panel
  ---- iDroid UID CPU TOTAL = 149.9%  (100%=1 core, 800%=all) ----
  温度: 38.7 -> 37.5 C (delta -1.3)
  音频活跃: start=True end=True 全程=YES
```

Re-check window (B2), with frame-rate reporting fixed to detect the slept panel:
```
===== B2-后台省电复测(确认fps=0) (20s wall=20.0s, 197 guest procs) =====
     53.7%  kgyouth
     46.3%  audiomxd
      8.6%  YouthWidgetExte
  ---- iDroid UID CPU TOTAL = 173.0% ----
  温度: 37.1 -> 36.8 C (delta -0.3)
  gpu fps: 0.0 -> 0.0
  音频活跃: start=True end=True 全程=YES
```

`gpu-host.log` — the decisive render evidence. Note the transition and the GPU-time line:
```
gpu-host: the display: 113 frames to the app in 1.00 s (... )
gpu-host: the display: the app has no surface          <-- HOME applied: host presents no frames
reims-vgpu: passes over 60.0 s: 96608 passes, ... GPU 33368.4 ms     <-- before HOME (60 s window)
...
reims-vgpu: passes over 60.0 s: 686 passes, ... GPU 102.0 ms          <-- after HOME (60 s window)
```
**GPU time: 33368 ms → 102 ms per 60 s (≈99.7% lower). Presented frames: 120 fps → 0 (no surface).**

Android-side screenshot at this point: the launcher is in front, iDroid is backgrounded, and the guest audio link is still active (audio track state `A` throughout).

## C — return to the panel (wake + restore)

```
===== C-唤醒后恢复(前台渲染) (15s wall=15.0s) =====
  音频活跃: start=True end=True 全程=YES
```
`gpu-host.log` after returning:
```
gpu-host: the display: the app has no surface
gpu-host: the display: the app shows it                 <-- panel woke, surface re-presented
gpu-host: the display: live refresh 120.0 Hz (8333332 ns)
gpu-host: the display: 121 frames to the app in 1.01 s (...)   <-- full-rate render restored
```
On return, the guest iOS desktop is shown intact (all apps present, music app backgrounded but track
still playing). No black screen, no lost wake, no interrupted audio.

## Summary table

| Phase | Guest CPU (UID total) | Presented fps | GPU time / 60 s | Temperature | Audio |
|---|---|---|---|---|---|
| A · foreground playback | 591.5% | ~120 | 33368 ms | 47.7→48.7 °C (+1.0) | playing |
| B · HOME + IDSL, background | 149.9% / 173.0% | 0 | 102 ms | 38.7→37.5 °C (−1.3) | **playing** |
| C · return / wake | restored (render resumed) | ~120 | — | stable | **playing** |

**CPU −74.7%, presented frames 120→0, GPU time −99.7%, temperature falling, music uninterrupted in
every phase.** This is why background audio must not keep the guest at full render rate: with the panel
away the user sees none of those 120 frames/s, yet the guest burns most of a Phone's CPU/GPU budget to
produce them. Sending HOME (what a real iPhone does on lock) suspends the app's UI renders while the
independent audio link keeps the track playing.

## Honesty notes
- Kuwo playback app confirmed by on-device screenshot and the active guest audio track; the guest is a
  single mixed PCM stream, so the power save is opt-in and default off (users who dislike the HOME
  behaviour can leave it off).
- One device only; the maintainer should treat absolute numbers as device-specific. The *mechanism*
  (HOME backgrounds the foreground app → iOS suspends its renders → audio continues) is what the data
  validates.
- The earlier report that "IDSL alone does nothing" is consistent with this: IDSL by itself only
  blanks the host presentation; the large saving here comes from the guest HOME before IDSL. Both are
  sent in one control-only connection, no display stream.
