# Audio focus management — real-device evidence

Device: 25053RT47C / Android 16 (targetSdk 37). APK built from branch `audio-focus`
(base `main` @ `9aed50d1`), native libraries byte-for-byte identical to the official
build — this is a Java-only change in `AudioLink.java`.

All logs below are verbatim `logcat -s iDroidAudio:I` lines from the verification run.

This run specifically covers the three cases the review asked to see demonstrated:
denied/delayed focus stays silent, recovery after permanent loss, and ducking.

## Focus state machine

- `1` = `AUDIOFOCUS_GAIN`, `2` = `AUDIOFOCUS_REQUEST_DELAYED`
- `-1` = `AUDIOFOCUS_LOSS` (permanent), `-2` = `AUDIOFOCUS_LOSS_TRANSIENT`, `-3` = `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK`

The track starts silent (`gain=0`). Only a real grant — synchronous or a later GAIN
callback — raises it to 1.0. A denied request keeps draining PCM at gain 0, so the
guest never stalls and never plays over another owner.

### 1. Guest claims focus only when it actually has audio

```
12-20 10:39:44.796 I/iDroidAudio(17221): audio focus request=1 granted=true gain=1.0
```

An idle guest requests nothing, so it cannot steal the user's focus while silent.
`dumpsys audio` shows `dev.idroid.panel` on top with `gain: GAIN`,
`flags: PAUSES_ON_DUCKABLE_LOSS`, `usage=USAGE_MEDIA`.

### 2. Phone call — delayed grant stays silent, then recovers (review case 1 + 2)

Airplane mode off, real call to 10010 (screenshot shows the active call UI).

```
12-20 10:43:14.207 I/iDroidAudio(17221): audio focus change=-2 gain=0.0 granted=true   <- call took focus, guest muted
12-20 10:43:30.344 I/iDroidAudio(17221): audio focus request=2 granted=false gain=0.0  <- on hangup focus still held: DELAYED, stays silent
12-20 10:43:31.355 I/iDroidAudio(17221): audio focus change=1 gain=1.0 granted=true    <- focus returned, guest restored
```

`request=2` is `AUDIOFOCUS_REQUEST_DELAYED` (with `setAcceptsDelayedFocusGain(true)`).
On the old version a failed/delayed request left `focusGain` at 1 and played over the
call. Here the gain stays 0 for the whole time the owner holds focus, and only the GAIN
callback restores it. The guest's music is never heard on top of the caller.

![call active, guest muted](screenshots/03-phone-call-active-guest-muted.png)

After hangup the guest music resumed with continuous progress — audio was muted but
the guest kept running (socket kept draining), so no restart, no stall, no lost position.

![call ended, guest resumed](screenshots/04-call-ended-guest-resumed.png)

### 3. Permanent loss: stay muted, do not steal focus back, then recover on a new burst (review case 2)

An Android-side music app (`com.luna.music`) takes focus with `AUDIOFOCUS_GAIN`,
a permanent loss to the guest. The guest must stay muted **without re-requesting
focus during this burst** — otherwise it would steal focus straight back from the
app that just took it. `dumpsys audio` confirms the competitor kept focus throughout.

```
12-20 10:51:09.218 I/iDroidAudio(1388): audio focus change=-1 gain=0.0 granted=false   <- permanent loss, muted, no re-request
                                        (15 s: no request= line, competitor holds focus)
12-20 10:51:24.295 I/iDroidAudio(1388): audio focus request=1 granted=true pending=false gain=1.0  <- competitor stopped, new burst re-requested
```

`focusLostForBurst` blocks retries for the rest of the current burst; the
`!trackActive` path clears it and re-requests only when fresh playback begins.
On the previous revision a retry fired on the very next cycle and could interrupt
the competing player.

### 4. Navigation ducking (review case 3)

```
12-20 10:37:33.857 I/iDroidAudio(7121): audio focus change=-3 gain=0.25   <- duck
12-20 10:37:35.251 I/iDroidAudio(7121): audio focus change=1 gain=1.0     <- restore
```

`-3` = `CAN_DUCK`. The guest drops to 25% while a navigation/notification prompt plays,
then returns to full level. Gain is applied per-track via `setVolume`, never by
touching `STREAM_MUSIC` (which `VolumeLink` keeps in sync with the guest).

### 5. Delayed request is cancelled when the sound ends

A short guest sound during a locked call can get `AUDIOFOCUS_REQUEST_DELAYED` and
finish before the call ends. A pending (not yet granted) request is now tracked
separately and abandoned on drain/disconnect/shutdown, and a late GAIN for playback
that has already ended is released. So an idle, silent guest never ends up holding
media focus and blocking another player. (State handling; no focus stack is left
behind after the burst — see `trackWantsFocus` / `focusPending` in the code.)

### 6. Background playback still works with focus management

Verified on a merged build (this focus change combined with the background-listening
change) to confirm coexistence. Guest music playing, press Android HOME, wait 12 s:

- Foreground: `piid:38759 ... state:started`
- Background (MIUI Launcher is top activity): the **same `piid:38759 ... state:started`**
- Focus stack in background: `dev.idroid.panel` on top, `gain: GAIN`, client `AudioLink$1`

The same AudioTrack piid stays started across the Activity stop — the reader is
process-wide, so background playback is unaffected by adding focus management.

![background playback resumed](screenshots/06-background-playback-resumed.png)

## Raw logs

- [phone-call-focus.log](logs/phone-call-focus.log) — call / delayed / restore
- [permanent-loss-no-reclaim.log](logs/permanent-loss-no-reclaim.log) — permanent loss stays muted, no focus steal, recovery on new burst
- [focus-stack-competitor.txt](logs/focus-stack-competitor.txt) — competitor holds focus while guest is muted
- [android-music-focus-switch.log](logs/android-music-focus-switch.log) — music app focus switch
- [background-playback-dumpsys-audio.txt](logs/background-playback-dumpsys-audio.txt) — background focus stack

## Boundary (honest note)

Android's alarm stream and a few non-conforming apps do not request audio focus;
no third-party app can silence those via the focus API. This change guarantees the
guest is a well-behaved media owner: it yields to every conforming Android audio
owner (calls, ringtone, navigation, assistants, music apps), and it never claims
focus while the guest is silent.
