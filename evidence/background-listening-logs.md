# Background listening - real-device log evidence

All logs below were captured in one device session with the exact APK built from this branch.
Device: 25053RT47C / Android 16 / Snapdragon 8 Elite. iDroid uid 10587.
APK SHA-256: 30946bb4d4ae2d0f4df1dd8b20d3999b4ef53d1d7fd31be5867afea8a224eff8
Main baseline: d3be70f (identical code/native to 6ed308b).
Screenshots are not used as evidence; the primary evidence is logcat and dumpsys.

---

## evidence_clean_audio.txt

```text
===== CLEAN BUILD EVIDENCE: background audio (kernel-level PCM frames) =====
APK idroid-clean3.apk | base main@d3be70f | Device 25053RT47C / Android16 / SD8Elite | uid 10587

--- switch to Android side (HOME), sample active-track Server FrmCnt every 3s ---
[15:18:44] ANDROID sample#1 FrmCnt=0007497D
[15:18:48] ANDROID sample#2 FrmCnt=0009A419
[15:18:51] ANDROID sample#3 FrmCnt=000BF9B9
[15:18:54] ANDROID sample#4 FrmCnt=000E4AF4
[15:18:57] ANDROID sample#5 FrmCnt=001099F6
[15:19:00] ANDROID sample#6 FrmCnt=0012F03B

FrmCnt(decimal): [477565, 631833, 784825, 936692, 1087990, 1241147]
DELTA PCM frames over ~15s on Android side: 763582 (15.91s @48kHz)
```

---

## evidence_final_ringer.txt

```text
===== FINAL EVIDENCE: background ring/silent sync (logcat only) =====
APK idroid-clean3.apk | SHA256 30946bb4d4ae2d0f4df1dd8b20d3999b4ef53d1d7fd31be5867afea8a224eff8
Device 25053RT47C / Android 16 / iDroid uid 10587 | base main@d3be70f
mode_ringer: 2=NORMAL, 1=VIBRATE, 0=SILENT
[15:04:29] logcat cleared; mode_ringer before = 2

[15:04:31] HOME pressed: Android launcher foreground, guest in background
[15:04:34] step 1: tapped real QS silent tile; mode_ringer 2 -> 1
[15:04:39] step 2: tapped real QS silent tile; mode_ringer 1 -> 2

--- logcat: system mode change -> iDroid service -> guest control frame ---
12-18 15:04:37.040  3128  5426 D AS.AudioService: setRingerModeInternal: 1 by com.android.systemui
12-18 15:04:37.136  3128  3307 W BroadcastQueue: Greezer Denial: sending Intent { act=android.media.RINGER_MODE_CHANGED flg=0x34000010 xflg=0x4 (has extras) }, action: android.media.RINGER_MODE_CHANGED from android (uid=1000) due to receiver ProcessRecord{b64612c 12853:me.ele/u0a391} (uid 10391) need cached broadcast
12-18 15:04:37.139  6858  6858 I iDroidRinger: service receiver: RINGER_MODE_CHANGED ring=false (panel in background, guest audio alive)
12-18 15:04:37.140  6858 29286 I iDroidRinger: control frame delivered: ring=false seq=233404 (NO_PICTURES + Ringer key, no display stream)
12-18 15:04:37.147  4948  4948 D VolumePanelViewController_true: onReceive: android.media.INTERNAL_RINGER_MODE_CHANGED_ACTION, time= 0
12-18 15:04:37.147  4948  4948 D VolumePanelViewController_false: onReceive: android.media.INTERNAL_RINGER_MODE_CHANGED_ACTION, time= 0
12-18 15:04:41.355  3128  5203 D AS.AudioService: setRingerModeInternal: 2 by com.android.systemui
12-18 15:04:41.464  3128  3307 W BroadcastQueue: Greezer Denial: sending Intent { act=android.media.RINGER_MODE_CHANGED flg=0x34000010 xflg=0x4 (has extras) }, action: android.media.RINGER_MODE_CHANGED from android (uid=1000) due to receiver ProcessRecord{b64612c 12853:me.ele/u0a391} (uid 10391) need cached broadcast
12-18 15:04:41.466  6858  6858 I iDroidRinger: service receiver: RINGER_MODE_CHANGED ring=true (panel in background, guest audio alive)
12-18 15:04:41.468  6858 29286 I iDroidRinger: control frame delivered: ring=true seq=233409 (NO_PICTURES + Ringer key, no display stream)
12-18 15:04:41.478  4948  4948 D VolumePanelViewController_true: onReceive: android.media.INTERNAL_RINGER_MODE_CHANGED_ACTION, time= 1
12-18 15:04:41.478  4948  4948 D VolumePanelViewController_false: onReceive: android.media.INTERNAL_RINGER_MODE_CHANGED_ACTION, time= 0

matching log lines: 12
[15:04:40] mode_ringer final = 2
```

---

## evidence_final_effects.txt

```text
===== FINAL EVIDENCE: system effects apply to the current track (logcat only) =====
APK idroid-clean3.apk | SHA256 30946bb4d4ae2d0f4df1dd8b20d3999b4ef53d1d7fd31be5867afea8a224eff8
Device 25053RT47C / Android 16 / iDroid uid 10587 | base main@d3be70f
[15:18:32] logcat cleared; Kugou is playing in the guest; settings show 系统音效=ON, 后台听歌=ON

[15:18:34] step 1: tapped 系统音效 -> OFF; waiting for reader rebuild
[15:18:36] step 2: tapped 系统音效 -> ON; waiting for reader rebuild

--- logcat: AudioLink reapplyEffects chain ---
12-18 15:18:36.592  6858  6858 I iDroidAudio: reapplyEffects: stopping reader for boot=1 path=/data/user/0/dev.idroid.panel/files/audio.sock
12-18 15:18:36.593  6858  6858 I iDroidAudio: reapplyEffects: new reader started for boot=1 systemEffects=false
12-18 15:18:38.858  6858  6858 I iDroidAudio: reapplyEffects: stopping reader for boot=1 path=/data/user/0/dev.idroid.panel/files/audio.sock
12-18 15:18:38.859  6858  6858 I iDroidAudio: reapplyEffects: new reader started for boot=1 systemEffects=true

matching log lines: 4
--- audio_flinger: guest PCM track still active after the switches ---
2341    yes    6858/  10587   19233    2593 A  0x000 00000001 00000003  48240  3   1  2  -9.8     0     0     0         -9.8      false 0001ABB5  10604    4827 A         0        0      false        false  252.54 t
```

---

## evidence_final_switch.txt

```text
===== FINAL EVIDENCE: one Background listening switch (logcat only) =====
APK idroid-clean3.apk | SHA256 30946bb4d4ae2d0f4df1dd8b20d3999b4ef53d1d7fd31be5867afea8a224eff8
Settings page (硬件与权限) shows one 后台听歌 switch whose description names all three capabilities
[15:19:32] logcat cleared

[15:19:34] tapped 后台听歌 -> OFF
[15:19:36] tapped 后台听歌 -> ON

--- logcat: switch writes ---
12-18 15:19:37.023  6858  6858 I iDroidSettings: background listening set to false
12-18 15:19:38.688  6858  6858 I iDroidSettings: background listening set to true
```
