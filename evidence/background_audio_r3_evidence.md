# PR #2672 — third-review device evidence

Device: Redmi 25053RT47C (onyx), HyperOS / Android 16. Branch build of
`b99b542` (source identical to this except for three `Log.i` lines on the
ringer delivery path, added only to make the delivery observable).

## 1. First launch without firmware opens Setup, no crash

Temporarily moved `files/root/sbin/launchd` aside (the guest was later
restored), force-stopped the app and cold-launched it. The setup guide
opened and the app did not crash.

- Screenshot: `setup_firmware_missing.png` — the "欢迎使用 iDroid" system
  selection guide.
- Log: `evidence_setup_firstlaunch_logcat.txt` — `first launch: setup needed,
  opening SetupActivity then finish()` followed by `topResumedActivity =
  SetupActivity`, with no `FATAL EXCEPTION` / `unregisterReceiver` crash.

The earlier blocker was `onDestroy()` unregistering a receiver that the
setup early-return path (onCreate → finish) never registered. In this
revision the ringer receiver lives in `BackgroundService`, not the Activity,
so the setup path no longer touches receiver registration at all.

## 2. Ringer changes reach the guest while the panel is in the background

With a guest running (live `audio-link` + `AudioTrack` threads) and the
panel in the background (current focus = Launcher), Android's ringer mode
was switched SILENT → VIBRATE → NORMAL with
`cmd audio set-ringer-mode`. Every change was delivered to the guest over
a short, control-only panel-socket connection (`NO_PICTURES` + Ringer key,
no display stream), with no need to reopen the panel.

Log: `evidence_ringer_background_logcat.txt`:

```
service receiver: RINGER_MODE_CHANGED ring=false (panel in background, guest audio alive)
ringerChanged ring=false cached for handshake
control frame delivered to guest: ring=false (NO_PICTURES + Ringer key, no display stream)
service receiver: RINGER_MODE_CHANGED ring=true (panel in background, guest audio alive)
ringerChanged ring=true cached for handshake
control frame delivered to guest: ring=true (NO_PICTURES + Ringer key, no display stream)
```

`settings put global mode_ringer` was found NOT to emit the standard
broadcast on this HyperOS build (`SettingsProvider: Failed to notify`), so
`cmd audio set-ringer-mode` — which goes through AudioService — was used to
produce the real `RINGER_MODE_CHANGED` broadcast.

## 3. Device state after verification

`launchd` was restored; the app was relaunched and guest audio resumed
(`audio-link` + `AudioTrack` threads live).
