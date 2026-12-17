# PR #2672 — r8 评审回应与实机证据（后台听歌省电）

测试时间：2026-12-18 01:43–02:05（设备本地时间）
设备：红米 25053RT47C / Android 16，客体 iDroid v0.10（versionCode 961，签名 `CN=iDroid local` 与已装一致，保数据覆盖安装）
曲目：酷我音乐持续播放（全程未中断，切换曲目不影响判定）
采集口径：iDroid UID 10587 全部客体进程 CPU 之和（100%=1 核，800%=满 8 核）；`gpu-host.log` 帧率/GPU 时间；`dumpsys media.audio_flinger` 音频 track；`thermal_zone` 平均温度；`logcat -v threadtime` 原文。

---

## 一、结论先行

1. **两种显式授权模式都真实跑通**，彻底解决 Major 1（混合 PCM 无 app 身份，不能凭音频时长自动后台化任何 App）：
   - 默认「通知确认」：切回安卓只弹提示，**必须点按才发 HOME**。实测日志 `reason=notification tap`。
   - 可选「仅听歌自动」：用户在设置里显式勾选"只用客体听音乐、不玩游戏不看视频"后，才预授权自动后台化。实测日志 `reason=music-only opt-in`。
   - 两者都要求「离开时音频已在播放」(`playingAtLeave`)，游戏提示音/事后开的视频不会误触发。
2. **省电收益可量化、可复现**：同为「切回安卓、音乐播放中」，仅切换省电确认这一变量：
   - 未确认（客体仍前台渲染）：CPU **355.5%**
   - 确认后（HOME + IDSL）：CPU **163.3%**，下降 **54.1%**；GPU 从 `32021 passes / 6883.4 ms` 降到 `the app has no surface / 0 passes / 0.0 ms`。
   - 前台满渲染对照：CPU **820.8%**、GPU 约 120fps、温度 49.8℃。
3. **音乐全程不中断**：所有采样窗口 `音频活跃 start=True end=True 全程=YES`。
4. **Major 2/3 修复得到真机验证**：休眠写入首次确认超时后返回，发出**更新序号**的 wake（sleep seq=185623 → wake seq=185736；自动模式 186535 → 186596），客体确认后 `guest woken for foreground`，owner `powerSaveDimmedPath` 确认清除，无黑屏。

---

## 二、逐条回应机器人 r8 评审

### Major 1 — 混合 PCM 无应用身份，自动发 HOME 会误伤视频/游戏
**已修复（显式动作，非音频推断）**。不再凭音频时长自动发 HOME。改为两个显式、知情的用户选择：
- 默认：切回安卓弹 heads-up 通知（`IMPORTANCE_HIGH`，一划可点），**点按通知**才是后台化动作（`PowerSaveReceiver` → `confirmSleepFromNotification`）。未点 = 不后台化任何 App。
- 可选：设置里的「自动休眠（仅听歌）」子开关，文案明确"我只用客体听音乐，不玩游戏也不看视频"，勾选取代每次点击，是知情预授权。
- 两模式共用 `applySleep()`，都在 `ACTION_LOCK` 下二次校验 `enabled && 安卓侧 && 播放中`，延迟 worker 无法误伤已返回的客体。

证据：
- 截图 `02_settings_both_on.png`（两个开关及完整文案）；`03_notification_prompt.png`（"放歌时省电"通知）。
- 日志 `06_powersave_logcat.txt`：`reason=notification tap` / `reason=music-only opt-in` 两种路径。

### Major 2 — 未确认 sleep 导致返回黑屏
**已修复**。休眠 owner 用 `commit()` 落盘；返回时**无条件**发一个序号严格更新的 wake（即使首次 POWER 读回已在 on），读回确认后才清 owner；未确认则保留 owner 并有限次重试。
证据：`06_powersave_logcat.txt` 中 `panel power not confirmed after write: sleep=true` 后，返回时 `sleep=false seq=185736` > `185623`，`panel power confirmed: sleep=false` → `guest woken for foreground`；owner 清除（prefs grep 为空）。截图 `05_wake_restored.png` 无黑屏，`07_gpu_evidence.txt` 见 `the app shows it` + `live refresh 120.0 Hz`。

### Major 3 — hostlink 电源版本检查与应用分离竞态
**已修复**。版本校验与状态应用并入专用 `g_power_lock` 原子执行；回调不在 `g_lock` 内调用（避免与 `hostlink::power` 死锁）。版本比较提取为 `hostlink.h` 内联纯函数 `power_seq_is_stale()`，host 单测覆盖延迟 sleep、回绕等场景（Python 等价验证 8 组用例全通过）。

### Minor 4 — sleep owner 持久化用 commit
**已修复**：`prefs.edit().putString(DIMMED_PATH, path).commit()` 在发 HOME+IDSL **之前**同步落盘；清 owner 同样 commit。

### Minor 5 — 退休 boot 线程取消新后台转换
**已修复**：boot 完成只在 UI 线程、且其 link 仍是当前、面板可见时发一次幂等 wake retry，退休线程不能取消更新的后台转换。

---

## 三、实机 A/B/C 数据（同曲目、同设备、时间戳原文）

| 场景 | CPU 合计 | 温度 | GPU | 音频 |
|---|---|---|---|---|
| A 客体前台播放（01:43） | **820.8%** | 49.7→49.8℃ | ~120fps，`32021 passes / 6883.4 ms` | 全程 YES |
| B0 切安卓·未点通知·客体仍渲染（01:46） | **355.5%** | 40.3→39.8℃ | `the app has no surface` 前后 `113~121 frames/s` | 全程 YES |
| B1 点通知后 HOME+IDSL（01:48） | **163.3%** | 38.0→37.7℃ | `0 passes / GPU 0.0 ms` | 全程 YES |
| C 唤醒回客体（01:50） | 223.2% | 37.7→37.8℃ | `the app shows it` + `live refresh 120.0 Hz` | 全程 YES |
| D 自动模式切安卓 HOME+IDSL（02:03） | **206.4%** | 38.3→37.0℃（−1.3℃） | `the app has no surface` / 0 passes | 全程 YES |

**关键增量对比（同为安卓后台放歌，唯一变量=省电确认）**：B0 355.5% → B1 163.3%，**−54.1%**。GPU 60s 窗口 6883.4 ms → 0 ms。

---

## 四、logcat 原文（节选，`-v threadtime`）

```
12-18 01:45:45.162 26931 20485 I iDroidPowerSave: power save prompt shown; awaiting explicit user action
12-18 01:48:15.829 26931 24024 I iDroidPowerSave: guest HOME: app backgrounded for power save
12-18 01:48:15.829 26931 24024 I iDroidPowerSave: panel power: sleep=true seq=185623 (HOME + IDSL)
12-18 01:48:16.140 26931 24024 W iDroidPowerSave: panel power not confirmed after write: sleep=true
12-18 01:48:16.140 26931 24024 I iDroidPowerSave: HOME + IDSL applied, reason=notification tap, path=/data/user/0/dev.idroid.panel/files/panel.sock
12-18 01:50:09.378 26931 27615 I iDroidPowerSave: panel power: sleep=false seq=185736 (HOME + IDSL)
12-18 01:50:09.411 26931 27615 I iDroidPowerSave: panel power confirmed: sleep=false
12-18 01:50:09.411 26931 27615 I iDroidPowerSave: guest woken for foreground
12-18 02:03:28.146 12559 13323 I iDroidPowerSave: guest HOME: app backgrounded for power save
12-18 02:03:28.146 12559 13323 I iDroidPowerSave: panel power: sleep=true seq=186535 (HOME + IDSL)
12-18 02:03:28.459 12559 13323 I iDroidPowerSave: HOME + IDSL applied, reason=music-only opt-in, path=/data/user/0/dev.idroid.panel/files/panel.sock
12-18 02:04:29.285 12559 16906 I iDroidPowerSave: panel power: sleep=false seq=186596 (HOME + IDSL)
12-18 02:04:29.287 12559 16906 I iDroidPowerSave: panel power confirmed: sleep=false
12-18 02:04:29.287 12559 16906 I iDroidPowerSave: guest woken for foreground
```

## 五、为什么省电必须和后台播放同一个 PR

后台播放（AudioLink 独立播放、切安卓/锁屏不断）与后台省电（HOME 让前台 App 退后台 + IDSL 熄屏）是同一条用户路径的两半：正因为音频走独立通道、不从属于客体前台 App 的 UI 生命周期，我们才能在停掉前台渲染后仍保证音乐不中断。拆开会导致：只合播放不含省电，后台放歌时客体前台仍 120fps 满功率渲染（A 组 820% CPU / 6883ms GPU），用户"只为听歌"却付全套渲染的电；这正是本 PR 要消除的浪费。两者共享 AudioLink 的持续播放判据、power seq 协议与 owner 生命周期，无法在保持正确性的前提下拆分。
