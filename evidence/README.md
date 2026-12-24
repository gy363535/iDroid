# Screen Pinning evidence (Redmi 25053RT47C / Android 16)

Build: `iDroid-build` branch `pin-screen-gesture-guard` at `a059dd0f`, built on top of
official `b0020f93` (v0.12.0). Verification APK `versionCode=1709`,
SHA-256 `4374332efb8ec571816c8609cdb809b1f64c85700399082397d9ad84911f500a`.

## Before — official `b0020f93` settings

![before](before.png)

"Navigation and input" exposed three separate edge-workaround switches:
- "Android navigation bar" (shows the three on-screen keys / 三大金刚键)
- "Room for Android's status bar swipe" (top strip)
- "Room for Android's bottom gesture" (black bottom strip)
- "Pin screen to block Android gestures" was **off by default**.

## After — this PR's settings

![after](after.png)

Those three workarounds are gone; a single "防误触" / "Prevent accidental swipes"
switch is **on by default**, and can be turned off by the user.

## System pin confirmation and active guest

![pin-dialog](pin-dialog.png)

![pinned](pinned.png)

## Logcat / dumpsys

```
LockTaskController:
  mLockTaskModeState=PINNED

12-25 02:41:23.977  3128  3286 I WindowManager: disableKeyguard callingUid =3128, caller is com.android.server.wm.LockTaskController.setKeyguardState:967 com.android.server.wm.LockTaskController.performStartLockTask:755 com.android.server.wm.LockTaskController.lambda$setLockTaskMode$3:706 ...
12-25 02:41:23.999  4948  4948 D DynamicIslandWindowViewController: onLockTaskModeChanged: screenPinningActive:true
```

Full logcat is available at `pin-verify.logcat`.
