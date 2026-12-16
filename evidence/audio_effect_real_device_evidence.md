# iDroid 音效开关真机验证记录

- 设备：Redmi 25053RT47C（onyx），骁龙 SM8735，Android 16 / HyperOS OS3.0.302.0.WOLCNXM
- PR 分支提交：`7ff2cd9`
- 本地 APK：`idroid-audio-switch-local.apk`
  - SHA-256：`7e24367b759828296c20889b01eb903bdecd5d9ce7a6c52635ef5b3904bb68d1`
  - 签名：v2/v3 通过；`CN=iDroid local`
  - 说明：Java 代码与资源来自当前提交；native 库/guest 资源沿用 v0.9 官方 APK（PR 未改动这些部分）

## 1. 开关关闭（默认）：低延迟快轨

`dumpsys media.audio_flinger` 中 iDroid（uid 10587）的音轨为 FastTrack：

```text
F3     1181     no   22782/  10587    9337    1334 I  0x000 ... 48000 ... 3844 ... new
```

同一输出线程的 session 0 效果链存在但在快轨之外：

```text
2 effects for session 0
    - name: DAP_offload
```

另有 `miSpatializer` 输出效果器。此时 iDroid 音轨带 `F3` 快轨标记，走 FastMixer，绕过普通混音器的 insert 效果链。

## 2. 开启 `audio-effects` 后：脱离快轨，进入普通混音

写入 `shared_prefs/panel.xml`：`audio-effects=true`，重启客体后：

```
12-16 18:28:29.100 removeTrack_l ... F3 1181 no 22782/ 10587 ... 3844 ... new
```

新音轨（pid 24170 / uid 10587）出现在普通 mixer 轨道列表，**没有 F 标记**：

```
           1182     no   24170/  10587    9345    1335 I  0x000 ... 48000 ... 3844 ... new
```

效果链仍在输出线程上：

```
2 effects for session 0
    - name: DAP_offload
...
        - name: miSpatializer
```

结论：开关开启后，iDroid 客体音轨从 `F3` 快轨切换到普通混音器，不再绕过 session 0 的 Dolby/MiSound 效果链；这就是 0.7.1 的音效挂载路径。

## 3. 开关持久化

真机 `run-as dev.idroid.panel` 写 `shared_prefs/panel.xml` 的 `audio-effects=true/false`，每次 `am force-stop` + 重启应用后读取均保持；最后删除测试键恢复默认。

## 4. 稳定性

`ios-effect-on-logcat.txt` 过滤未见 AudioLink / HapticLink / AudioTrack 相关异常；仅有无关的 `PhoneAdapter: not support satellite` 系统日志。客体进程正常启动，多个 `libikernel.so` 进程运行。

## 5. 最终提交（解决冲突后）复核

- 分支已变基到上游 `main`（`b8ea481`），PR `mergeable=true`、`mergeable_state=clean`，仍是单一带 DCO 的提交 `7ff2cd9`。
- 评审提出的两项 Minor 已修复：`AudioEofTest` 改为 `link.start(null, path)`；`AudioLink.systemAudioEffects()` 增加 `Device.current(app) == Device.PHONE` 限制，避免非手机客体受该开关影响。
- 用最终提交重新编译 APK 并以相同签名 `adb install -r` 覆盖安装，用户数据/客体镜像完整保留。开启状态下当前 iDroid 音轨为普通轨 `1186 ... 10159/10587 ... 48000 ... 3844`，无 `F` 标记；`DAP_offload` 与 `miSpatializer` 仍在输出链上。路径切换结论保持不变。

## 限制

本地 APK 以 v0.9 官方 APK 的 native 库/guest 资源为底座，仅替换当前提交编译出的 Java 类与资源（PR 本身只改 Java/资源）。完整 CI 原生构建仍需维护者批准 GitHub Actions workflow。
