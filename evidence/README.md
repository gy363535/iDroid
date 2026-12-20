# Audio focus management — real-device evidence

Device: 25053RT47C / Android 16 (targetSdk 37). APK built from branch `audio-focus`
(base `main` @ `9aed50d1`), native libraries byte-for-byte identical to the official
build — this is a Java-only change in `AudioLink.java`.

All logs below are verbatim `logcat -s iDroidAudio:I` lines from the verification run.

## What was verified

The guest speaker stream now joins Android's audio focus arbitration and yields to
every Android-side sound owner instead of playing over it.

### 1. Guest claims focus only when it actually has audio

At boot, once the guest's music app produced PCM, the link requested focus and got it:

```
12-20 10:14:57.321 I/iDroidAudio(26997): audio focus request=1 granted=true
```

`dumpsys audio` focus stack confirmed `dev.idroid.panel` on top with `gain: GAIN`,
`flags: PAUSES_ON_DUCKABLE_LOSS`, `usage=USAGE_MEDIA` — a legitimate media focus owner.
An idle guest requests nothing, so it cannot steal the user's focus while silent.

![guest music playing](screenshots/01-guest-music-playing-no-airplane.png)

### 2. Android music app takes focus -> guest mutes, then recovers

Launching an Android-side music app (`com.luna.music`) took the focus. The guest
received `AUDIOFOCUS_LOSS` (`-1`) and set its gain to 0 immediately — no overlap.
After the app was stopped, the guest re-requested focus and got it back:

```
12-20 10:15:36.437 I/iDroidAudio(26997): audio focus change=-1 gain=0.0
12-20 10:16:00.573 I/iDroidAudio(26997): audio focus request=1 granted=true
```

The focus stack after recovery was back to `dev.idroid.panel` / `GAIN`.

![android music playing](screenshots/02-android-music-app-playing.png)

### 3. Phone call -> guest mutes, never plays over the caller (airplane mode OFF)

With airplane mode confirmed off (`airplane_mode_on=0`, 中国联通 LTE IN_SERVICE),
a real call to 10010 was placed. `mCallState=2` (OFFHOOK) during the call.

```
12-20 10:18:03.945 I/iDroidAudio(26997): audio focus change=-2 gain=0.0     <- call took focus, guest muted
12-20 10:18:21.859 I/iDroidAudio(26997): audio focus request=0 granted=false <- on hangup, dialer still held focus
12-20 10:18:22.125 I/iDroidAudio(26997): audio focus change=1 gain=1.0      <- focus returned, guest restored
```

`-2` = `AUDIOFOCUS_LOSS_TRANSIENT` (VOICE_COMMUNICATION), `1` = `AUDIOFOCUS_GAIN`.
The guest's music/ring/voice is never heard on top of the person talking. The
`request=0 granted=false` line shows the link does not grab focus back while the
call still owns it — it waits for the proper GAIN instead of fighting the user.

![call active, guest muted](screenshots/03-phone-call-active-guest-muted.png)

After hangup the guest's music resumed from 2:13 to 3:01 (progress continuous) —
the audio was muted but the guest kept running (socket kept draining), so there
was no restart, no stall and no lost playback position.

![call ended, guest resumed](screenshots/04-call-ended-guest-resumed.png)

### 4. Guest restored state and focus stack

Final `dumpsys audio` shows `dev.idroid.panel` back on top of the focus stack with
`gain: GAIN`. No crash / ANR during the whole session (only unrelated WifiService
permission warnings caused by location being off).

## Raw logs

- [android-music-focus-switch.log](logs/android-music-focus-switch.log)
- [phone-call-focus.log](logs/phone-call-focus.log)
- [dumpsys-audio-focus-stack.txt](logs/dumpsys-audio-focus-stack.txt)

## Boundary (honest note)

Android's alarm stream and a few non-conforming apps do not request audio focus;
no third-party app can silence those via the focus API. What this change guarantees
is that the guest is a well-behaved media owner: it yields to every conforming
Android audio owner (calls, ringtone, navigation, assistants, music apps), and it
never claims focus while the guest is silent.
