# Background audio playback - real-device evidence

All logs and screenshots below were captured on one real device with the exact APK built from
the PR branch (commit `63a66814`).

- Device: 25053RT47C / Android 16 / Snapdragon 8 Elite
- iDroid panel uid 10587, guest audio process pid 29318
- Base: `main` @ `9aed50d1` (no merge conflicts, single commit, `Signed-off-by`)

This change implements **one thing only**: guest audio keeps playing after the panel Activity
stops (Android Home / screen lock).

---

## 1. Guest music keeps playing in the background (Kugou)

A Kugou track played in the guest. The kernel-level PCM frame counter (`Server FrmCnt`) of the
active AudioTrack was sampled before Home / after Home / after returning.

```text
[09:41:37] FOREGROUND  Server FrmCnt = 000E928B  (955,019 frames)   state A (active)
[09:41:51] ANDROID HOME, 14 s later
           BACKGROUND   Server FrmCnt = 0018E83B  (1,632,315 frames) state A (active)
           DELTA = +677,296 frames ~= 14.1 s @ 48 kHz
[09:42:xx] BACK IN GUEST
           RESUMED      Server FrmCnt = 004A9659  (4,888,153 frames) state A (active)
```

The frame counter grew continuously across Home / background / return with the track still
active (`A`). Playback position and lyrics continued seamlessly on return - no restart, no gap.

| Foreground | Android Home (background) | Back in guest |
|:---:|:---:|:---:|
| ![foreground](screenshots/05-kugou-playing-foreground.png) | ![background](screenshots/06-kugou-android-home-background.png) | ![resumed](screenshots/07-kugou-resumed-guest.png) |

---

## 2. Guest alarm keeps ringing in the background

The guest clock alarm set for 09:45 was ringing. Android Home was pressed while it rang.

Before Home (foreground): the guest alarm banner is up and the iDroid audio track is active.

![alarm ringing in foreground](screenshots/01-alarm-ringing-foreground.png)

After Home: the foreground Activity is the MIUI Launcher (`com.miui.home/.launcher.Launcher`),
i.e. the panel is fully in the background. The iDroid audio track is still `state:started`.

```text
topResumedActivity = ActivityRecord{... u0 com.miui.home/.launcher.Launcher ...}

$ dumpsys audio | grep -i "u/pid:10587"
  AudioPlaybackConfiguration piid:38559 deviceIds:[3] type:android.media.AudioTrack
  u/pid:10587/29318 state:started
  attr: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC sessionId:51489
```

![alarm ringing with Android Launcher in foreground](screenshots/02-alarm-ringing-android-home.png)

Full `dumpsys audio` capture: [logs/alarm-background-dumpsys-audio.txt](logs/alarm-background-dumpsys-audio.txt)

Back in the guest: the same audio track `piid:38559` is still `state:started`, the alarm banner
is still up and ringing. The track was **not** released or recreated while in the background.

![alarm still ringing back in guest](screenshots/03-alarm-still-ringing-back-in-guest.png)

Tapping the alarm's dismiss button: the track immediately goes `state:stopped`, proving the
background playback stays fully controllable (not a stuck runaway stream).

```text
$ dumpsys audio | grep -i "u/pid:10587"
  AudioPlaybackConfiguration piid:38559 ... state:stopped ...
```

![alarm dismissed, track stopped](screenshots/04-alarm-dismissed-track-stopped.png)

---

## 3. Guest features unaffected

After the background/foreground transitions, the guest UI and its apps render and respond
normally. No crash / ANR was observed during the whole test.

| Guest home screen | Clock app - Stopwatch tab |
|:---:|:---:|
| ![guest home](screenshots/08-guest-home-intact.png) | ![stopwatch](screenshots/09-guest-stopwatch-tab.png) |
