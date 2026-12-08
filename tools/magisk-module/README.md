# MicMask 模块：系统权限 + 进程内供音（Magisk / KernelSU / APatch）

> 2.0 起同一个模块（id 仍是 `micmask_privapp`，覆盖升级即可）多了 **进程内供音（Zygisk，arm64）**，见文末。

给 **已 ROOT、但 shell 没有 `MODIFY_AUDIO_ROUTING`** 的机型用（例如部分小米 Android 11：
日志里 Shizuku / ROOT 模式报「当前 ROM 的 shell 没有 MODIFY_AUDIO_ROUTING 权限」）。

刷入后 MicMask 会被挂成系统特权应用（`/product/priv-app/MicMask`），并通过
`privapp-permissions` 获得 `MODIFY_AUDIO_ROUTING`、`CAPTURE_AUDIO_OUTPUT`。App 检测到自己有这两项权限后，
「设置 → 运行模式」里会出现 **系统权限模式**：注入服务直接在 App 进程里运行，不再需要 Shizuku 或 su。

没刷模块时 App 不会被授予这两项权限，Shizuku / ROOT / 普通模式完全不受影响。

## 生成模块

```bash
bash tools/magisk-module/build.sh      # → build/micmask-privapp-module.zip
```

zip 里 **不含 APK**。刷入时 `customize.sh` 会用 `pm path` 找到手机上已安装的 MicMask，把它的 APK 复制进模块，
保证系统副本与已安装的 App 签名一致（签名不一致时系统开机会清掉 App 数据）。

## 安装

1. 先正常安装 MicMask（模块会复制这份已安装的 APK）。
2. 在 Magisk / KernelSU / APatch 管理器里「从本地安装」`micmask-privapp-module.zip`。
3. 重启手机。打开 MicMask →「设置 → 运行模式」，出现「系统权限模式」即成功（首次检测到会自动开启）。
   个别系统要 **再重启一次** 才把特权权限给到已安装的 App。
4. 首次开始变声时允许 MicMask 使用麦克风（系统权限模式在 App 进程里录真麦）。

## 文件

| 路径 | 作用 |
| --- | --- |
| `system/product/etc/permissions/privapp-permissions-com.taocrypt.micmask.xml` | 授予 `MODIFY_AUDIO_ROUTING`、`CAPTURE_AUDIO_OUTPUT` |
| `system/product/etc/sysconfig/micmask-hiddenapi-whitelist.xml` | 系统应用的隐藏 API 白名单（`AudioSystem.setA11yServicesUids` 等） |
| `customize.sh` | 刷入时复制已安装的 APK 到 `priv-app/MicMask/`，解出原生库到 `lib/<arch>/` |
| `META-INF/...` | 标准 Magisk 安装入口 |

没有 `/product` 分区的机型，`customize.sh` 会自动改放到 `system/priv-app` 与 `system/etc/...`。

## App 更新后特权是否保留

- **正常覆盖更新（同一签名）会保留。** 刷模块后，`/data` 里的 App 变成「系统应用的更新版」，
  系统按 priv-app 的系统副本授予特权权限；以后再覆盖安装新版本也一样。
- 构建 4 起 `customize.sh` 刷入时按已装 App **实际申请的特权权限**生成 `privapp-permissions-*.xml`
  （`dumpsys package` 的 requested permissions ∩ `pm list permissions -f` 里保护级别含 privileged 的，再并上静态三项；取不到时用 zip 里的静态 XML），
  App 以后新增特权权限时重刷模块即可，不会再因白名单缺项在 `ro.control_privapp_permissions=enforce` 的机型上卡开机。
- **不能装不同签名的包**（例如自己编译的 debug 包换正式包）：系统会拒绝更新。要换签名，先移除模块、重启、卸载 App 再装。
- 「卸载更新」会退回模块里那份（刷模块时的版本）；想彻底卸载 MicMask，**先在管理器里移除模块并重启**，再卸载 App。
- 想让系统副本跟上新版本（可选）：更新 App 后重新刷一次模块并重启。

## 致谢

`META-INF` 安装入口与 `system/product/etc/permissions` 的目录结构参照
[VirtuMic](https://github.com/IndiTheo/VirtuMic) 的 `systemless-overlay-module`（MIT License，
Copyright (c) 2026 IndiTheo and IndiDevs），详见仓库根目录 `NOTICE.md`。

## 进程内供音（Zygisk，模块 2.0）

不走 AudioPolicy 注入：只在你勾选的应用（白名单）进程里，用 Zygisk 加载一个小后端，hook 录音读取，
把 MicMask 变声后的声音直接填进它读到的录音数据。适合 AudioPolicy 注入被系统/游戏接管、串道、并发录音被静音的机型。

- 需要管理器开启 Zygisk：Magisk 的 Zygisk；KernelSU / APatch 装 Zygisk Next（或同类实现）。只支持 arm64，Android 10–16。
- 重启后打开 MicMask →「设置 → 运行模式」：出现「进程内供音（模块）」（首次检测到自动开启），再点「进程内供音目标应用」勾选应用（默认不选任何应用）。
  **已在运行的应用要重启后才会加载**。白名单为空、Zygisk 没生效、共享通道打不开时，变声自动回退 AudioPolicy 注入并在日志写明原因。
- 勾选游戏会提示反作弊风险：进程内供音会把代码加载进游戏进程。

### 原理

| 部分 | 作用 |
| --- | --- |
| `post-fs-data.sh` | 开机早期建 `/dev/micmask/{pcm,stat,targets.txt,status}`，打 SELinux 标签 `micmask_shm` |
| `sepolicy.rule` | `micmask_shm`（`mlstrustedobject`）：zygote / 应用 / shell 可读写映射，magisk / su / ksu 三个 root 域各一行 |
| `service.sh` | 每 3 s 把白名单同步到 `/data/adb/micmask/`（重启后还原）与模块目录（loader 的回退副本） |
| `zygisk/arm64-v8a.so` | loader：不在白名单立即卸载；MicMask 自身只设环境变量 `MICMASK_ZYGISK`；白名单进程 mmap 共享通道后关 fd、按 fd 加载后端 |
| `lib/arm64-v8a/libmicmask_zyg.so` | 后端：ShadowHook hook `AudioRecord::read`（必做）、AAudio、OpenSL ES（尽力）；心跳超过 500 ms 或供音关闭时放行真麦 |
| `native/` | 上述源码；`prepare_deps.py` 按 `deps.lock.json` 固定 sha256 下载 ShadowHook v2.0.1 与 `zygisk.hpp` |
| `licenses/` | ShadowHook（MIT）、zygisk.hpp（ISC）、GlassMic（GPL-3.0，结构参考与改写来源） |

写入端在 MicMask 注入服务里（Shizuku / ROOT 的 shell 进程，或系统权限模式的 App 进程），经 JNI 写共享内存，
所以进程内供音不需要 `MODIFY_AUDIO_ROUTING`。编译：`bash tools/magisk-module/build.sh`（需要 NDK；CI 里 `MM_REQUIRE_ZYGISK=1`）。

## 防卡开机自救与开机诊断（模块构建 4，2.1.4-alpha.5 起）

| 文件 | 作用 |
| --- | --- |
| `post-fs-data.sh` | 判定上一次开机；轮转保留最近 4 次开机诊断；自动降级；后台限时抓 logcat（W 级以上 + 开机相关 tag，1 MB×3）/ dmesg（2 MB），各 240 s |
| `service.sh` | 开机看门狗、心跳与阶段时间戳、收集 Zygisk 阶段标记；开机完成 120 s 后调用 `diag-export.sh` |
| `diag-export.sh` | 把摘要与日志包复制到 App 的 DE 私有目录 `/data/user_de/0/com.taocrypt.micmask/files/module-diag/`（改属主、照抄 App 目录的 SELinux 标签） |
| `zygisk/arm64-v8a.so` | 追加写 `/dev/micmask/zyg`：`ss_spec`（system_server 分叉）、`self`、`hit`、`deny`、`nopcm`、`fail`、`prepared`，64 KB 封顶 |

- **失败判定**（上一次开机没到 `sys.boot_completed`，且满足任一）：post-fs-data 起到最后一次心跳 ≥ 45 s；看门狗主动重启过；system_server 或 zygote 重启（pid 变化）≥ 2 次。没到 45 s、也没有重启迹象的（多半是用户自己强制重启）不计。
- **降级**：normal / partial 失败 1 次 → `soft`：写 `skip_mount`（不挂 `system/`：priv-app 与两个 XML）、`zygisk/` 改名 `zygisk.off`（不加载 loader），脚本与诊断照跑，Magisk 上本次开机生效；`soft` 再失败 1 次 → `hard`：写 `disable`。`hard` 后用户在管理器里重新启用 → 回到 `soft`。重刷模块 → `normal`。
- **看门狗**：开机完成前 system_server 或 zygote 重启（不含第一次出现）≥ 3 次 → 记 `watchdog_reboot` 后主动 `reboot`；1 小时内最多 2 次；`hard` 或存在 `diag/norescue` 时不重启；开机 600 s 内没完成也没有重启迹象只记 `watchdog_timeout`。
- **状态与诊断**：`/data/adb/micmask/diag/`（root 0700）：`state`、`cur/`、`boot.1..3/`（含上一次的 pstore / last_kmsg 与判定 `verdict`）、`incident/*.tgz`（自救时的事故快照，留 3 个）、`RESCUE.txt`、`install.txt`；`diag/norescue` 存在时只诊断不降级（开发用）。`/dev/micmask/status` 多了 `mode=` 与（非 normal 时）`rescue=`。
- **App**：启动时检测到新的自救记录弹「上次开机异常，模块已自动降级」，可分项恢复（su：删 `skip_mount` / 把 `zygisk.off` 改回 / 删 `disable`，`state` 改为 partial 或 normal）；「导出日志」打包 `module-diag/`，有 root 时再经 su 拉完整诊断 `full-diag.tgz`。
- **关键系统进程硬拒绝**：loader 不在 SystemUI、桌面、GMS 及其进程、GSF、Play 商店、电话、通话管理、设置、权限控制器、网络栈、蓝牙、NFC、安全元件、`com.android.providers.*`、`android.process.*` 里加载（名单见 `native/loader.cpp` 与 App `inject/ZygDeny.kt`，两边由 JVM 单测核对一致）。
- **管理器内更新**：`module.prop` 的 `updateJson` 由 `build.sh` 按 App 版本选通道：测试版 → `update-feed/module-beta.json`，正式版 → `update-feed/module-stable.json`（发版时 build.yml 生成）。
