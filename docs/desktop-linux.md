# MicMask Linux 桌面版

Linux 桌面端基于 Compose Desktop，复用 MicMask Link 协议；音频采用 PipeWire 的 PulseAudio 兼容服务或 PulseAudio。Linux 专用音频层通过 `pactl` 枚举端点、`parec` 录音、`paplay` 播放，支持 48 kHz、16-bit PCM。界面提供 Linux 虚拟麦克风创建按钮。

## 先确认音频服务

Debian/Ubuntu 可安装 Java 21 和 Pulse 兼容工具：

```sh
sudo apt-get update
sudo apt-get install -y pipewire pipewire-pulse pulseaudio-utils
pactl info
command -v pactl parec paplay
pactl list short sinks
pactl list short sources
```

请确保服务运行在当前用户的桌面会话中；不建议通过 `sudo pactl` 操作。PipeWire Pulse 服务或 PulseAudio 需要对当前用户开放。真实硬件、蓝牙热插拔、托盘与不同桌面环境行为需要在目标机器上验证。

MicMask 会分别检查命令行工具和 Pulse 兼容服务：缺少 `pactl`、`parec` 或 `paplay` 时会指出缺失命令，并提示安装 `pulseaudio-utils`；此类依赖错误不会进入设备重启循环。安装后请重新开启发送/接收。若工具都已安装但 `pactl info` 无法连接，再检查当前用户的 PipeWire-Pulse/PulseAudio 服务、桌面会话和 `pulse/native` socket；这时提示的是服务不可达，而不是缺少工具。

## 创建并使用虚拟麦克风

在 MicMask「传音」页的 Linux 虚拟麦克风卡片手动点击启动。应用启动、登录或发现音频端点时都不会自动创建它。启动会创建两个独立 null sink 和对应 remap source，共四个端点：

- 手机 → 电脑：MicMask 接收输出选 **MicMask Virtual Mic Playback**；电脑上的变声软件输入选 **MicMask Virtual Microphone**。
- 电脑变声后 → 手机：变声软件输出选 **MicMask Voice Changer Return Playback**；MicMask「发送：电脑 → 手机」的输入通道选 **MicMask Processed Voice Return**。

这让外部变声软件可以作为中间处理器；MicMask 不内置 RVC 或其他变声 DSP。`micmask_virtual_sink.monitor` 是原始播放监视端，不代表已变声结果；不要把它当成 processed 回传。Linux 版不会更改系统默认 sink/source，也不需要安装 Windows VB-CABLE。退出时先恢复仍指向本次 MicMask 端点的默认设备（若用户已切换到其他设备则保留其选择），停止 PCM 子进程，再按反向依赖顺序卸载本进程创建的模块。窗口关闭、托盘退出、正常 JVM 退出及异常导致 JVM 关闭都走此清理钩子。

`SIGKILL`、`kill -9`、断电或系统崩溃无法运行任何应用退出代码，因此不能保证这些情况下立即卸载。创建模块前，MicMask 会在用户私有配置目录记录原默认设备和返回的 Pulse 模块 ID；下次启动会自动恢复仍由该会话 ID 精确匹配的端点和默认设备，并只卸载相应模块。ID 已被复用、签名不符、Pulse 服务无法读取或原默认端点不可用时，会保留模块而不触碰其他程序，供后续重试或手动检查。

等价的 Pulse 模块大致如下：

```sh
pactl load-module module-null-sink sink_name=micmask_virtual_sink rate=48000 channels=2 \
  sink_properties=device.description=MicMask-Virtual-Mic-Playback
pactl load-module module-remap-source master=micmask_virtual_sink.monitor \
  source_name=micmask_virtual_mic channels=2 rate=48000 \
  source_properties=device.description=MicMask-Virtual-Microphone
pactl load-module module-null-sink sink_name=micmask_vc_return_sink rate=48000 channels=2 \
  sink_properties=device.description=MicMask-Voice-Changer-Return-Playback
pactl load-module module-remap-source master=micmask_vc_return_sink.monitor \
  source_name=micmask_vc_return channels=2 rate=48000 \
  source_properties=device.description=MicMask-Processed-Voice-Return
```

如果你显式选择的设备被拔出，Linux 后端不会静默改用默认麦克风或扬声器；重新接入设备后会重试。输入/输出端点按 Pulse 名称识别，因此即使设备描述重名也可分别选择；显式选「系统默认播放设备」会跟随系统默认，而未指定时才优先 MicMask 虚拟 sink。若需在命令行检查遗留模块，可用 `pactl list short modules`；手动卸载前请核实模块 ID 与参数，不要卸载第三方模块。

## 功能边界

设备级录音/播放、MicMask Link 收发、Linux 虚拟麦克风端点组、日志与 XDG 路径均有 Linux 实现。手机 → 电脑使用设备级录音/播放；电脑 → 手机可发送选定录音设备、可见应用流或系统混音，并可用手动创建的虚拟端点接入第三方变声器后回传。MicMask 不含变声 DSP，也不会自动连接或配置第三方软件。按应用与系统混音捕获通过 PulseAudio 兼容接口完成：MicMask 创建带随机名称的临时 null sink，把符合条件的播放流移动到其 monitor 捕获，同时创建 loopback 回放到每条流原先的输出；不修改系统默认设备。停止捕获时，只把仍留在 MicMask 临时 sink 上的流恢复到原输出，以免覆盖用户在捕获期间自行更改的路由。单应用模式按 `application.process.id` 与子进程树筛选；系统混音排除 MicMask 本身。

此路由要求 PipeWire-Pulse 或 PulseAudio、`pactl` 和服务端允许创建 `module-null-sink` / `module-loopback`。只枚举当前有 Pulse sink-input 的应用；使用独占 ALSA、未暴露进程元数据，或绕开 Pulse 兼容接口的应用可能不可见/无法按进程筛选。它不是 Windows WASAPI process-loopback 的内核级等价物；多音频服务器版本、沙盒应用与复杂桌面路由尚未在真实目标桌面验证。若进程被 `SIGKILL` 或系统崩溃，下一次启动会按随机端点名中的旧 PID 和完整模块参数签名检查本进程遗留模块，先卸载 loopback、再卸载 null sink；活动 PID、签名不完全匹配的模块一律不动。停止捕获时若流无法恢复、路由状态无法核验或 loopback 卸载失败，会记录问题并保留所依赖的临时模块，避免突然中断其他应用的音频路由。

全局快捷键在 X11 桌面会话使用 Xlib `XGrabKey` 注册，包含静音和按住说话的按下/松开事件。Wayland 和 XWayland 会话、无 `DISPLAY` 的 headless 运行明确不支持；这是桌面门户缺少跨桌面统一能力时的显式限制，不会静默退回键盘钩子。Linux 自启动由设置中的当前用户开关管理：从可执行 AppImage 启动，或从 jpackage 安装目录中的 MicMask 启动时，会在当前用户的 XDG autostart 下写入 `--tray` 项；IDE / Gradle 开发运行不支持。该登录项只启动 MicMask，不会启动虚拟麦克风。

Linux 的 Tailscale 集成复用用户已经安装并登录的系统客户端：MicMask 只执行 `tailscale status --json` 读取本机地址、名称与 peer 列表，并定期刷新显示。若系统客户端未登录、服务未运行或 CLI 不可用，设置页显示状态和错误，用户需在系统客户端自行登录/启动。MicMask 不执行 `tailscale up/down/logout`，不启动/停止 `tailscaled`，不安装插件、不改 Headscale 设置，也不暴露插件代理端口；音频直接经操作系统已配置的 tailnet 路由连接 MicMask 常规端口，仍使用配对码认证和 MicMask 加密。是否允许入站端口由 tailnet ACL、系统防火墙和用户管理。Windows/Android 插件链路保持独立。AWT 托盘、菜单和通知在不同 Linux 桌面上的表现仍需逐一实测。

连接诊断会报告 Linux 端口监听状态，并尝试以只读方式检查 `ufw`、`firewall-cmd`、`nft` 或 `iptables`；不会调用 sudo、自动安装工具或更改任何规则。具体防火墙由用户或发行版工具管理。当前官方更新源和安装流程只有 Windows 安装包：Linux 自动检查不请求 Windows feed、不展示 Windows 更新也不替换 AppImage；「关于」页提供官方发布页供人工查看。如果上游尚无 Linux 资产，发布页也不会提供可用于更新的 Linux 构建。版本由构建参数 `-PappVersion=...` 或环境变量 `MICMASK_APP_VERSION` 注入；每个正式/测试构建应明确传入对应版本，不能把默认开发版本当作发行版本。

## 配置、状态与凭据

Linux 的配置、单实例状态、日志、崩溃报告和插件状态统一放在 `${XDG_DATA_HOME:-$HOME/.local/share}/micmask`；日志与崩溃报告位于 `logs/` 子目录并按策略轮转。设置文件和目录为当前用户私有权限。首次升级会把旧 `XDG_CONFIG_HOME/micmask` 设置导入新目录，并把旧 `XDG_STATE_HOME/micmask/logs` 中的 MicMask 日志复制过来；旧文件会保留，不会清空或删除。

本机和已保存设备的配对码只存入当前用户的 Secret Service/keyring，配置文件只保存引用。如果 `secret-tool`、D-Bus session 或解锁的 keyring 不可用，MicMask 不会将配对码降级为明文保存；该情况下配对码可能在重启后重新生成，或需要重新输入已保存设备的配对码。建议安装发行版提供的 `libsecret` 命令行工具并确认当前用户 keyring 可用。

## 构建与检查

需要 JDK 21。独立桌面模块不依赖 Android SDK；在仓库根目录运行：

```sh
cd desktop
./gradlew -Dorg.gradle.java.installations.paths="$JAVA_HOME" :compileKotlin
./gradlew -Dorg.gradle.java.installations.paths="$JAVA_HOME" :test
./gradlew -Dorg.gradle.java.installations.paths="$JAVA_HOME" run --args='--smoke --no-window --smoke-out=/tmp/micmask-smoke.txt'
```

Compose Desktop 已配置 Linux **单文件 AppImage、jpackage app-image 目录、Deb 和 RPM**，支持 x86_64 与 AArch64（ARM64）的本机原生构建。插件的默认打包任务不运行 ProGuard；把 `-PdiagnosticBuild=true` 与默认任务配合使用，即为非压缩、启用 Linux 音频详细诊断的 Debug 包。Release 任务运行 ProGuard 代码裁剪。默认包任务是 `packageDeb`、`packageRpm`、`packageAppImageFile`；Release 包任务是 `packageReleaseDeb`、`packageReleaseRpm`、`packageReleaseAppImageFile`。两类 AppImage 先由 Compose/jpackage 生成带私有 Java 运行时的目录，再封装为单文件；AppImage 文件名包含构建者传入的动态版本号和当前架构（`x86_64` 或 `aarch64`）。Debug 与 Release 包使用相同产品标识和版本，适合作为二选一安装包，不应并排安装。

封装结构和运行入口遵循 [AppImage 官方手工打包指南](https://docs.appimage.org/packaging-guide/manual.html)；构建工具来自 [AppImage 官方 appimagetool continuous release](https://github.com/AppImage/appimagetool/releases/continuous)。脚本会按宿主架构获取官方 x86_64/AArch64 工具，并在使用前校验发布 API 提供的 SHA-256。Compose Desktop 不支持跨架构 jpackage；要生成 ARM64 包，须在 ARM64 主机/runner 原生构建。

```sh
# 本机 Debug（未运行 ProGuard，启用详细 Linux 音频诊断）
./gradlew -PappVersion=0.1.0-linux-local.20261211.1 -PdiagnosticBuild=true packageDeb packageRpm packageAppImageFile
# 本机 Release（ProGuard 只裁剪，不混淆）
./gradlew -PappVersion=0.1.0-linux-local.20261211.1 packageReleaseDeb packageReleaseRpm packageReleaseAppImageFile
```

版本号由 Linux 构建调用者明确指定，可用 `-PappVersion=...`（优先）或 `MICMASK_APP_VERSION=...`；未指定时仅使用 `0.1.0-dev` 开发回退值，不应作为正式发行版本。CI 版本由 workflow run number/attempt 动态生成。AppImage 文件名、关于页版本和 `--version-out=文件` 都来自同一个构建版本值。

Windows 的 `win-v*` 标签和 `.msi` / `.exe` 资产只用于 Windows 发布，不能自动作为 Linux 发行版本或更新源。Linux/macOS 当前没有应用内更新器；界面明确显示暂无适用的应用内更新，并且不会检查、提示或下载 Windows 专属发行包。Linux 关于页的链接只打开官方发布页，不会自动下载、替换或安装任何资产。

如需检查 jpackage 应用目录，可分别运行 `packageAppImage`（`build/compose/binaries/main/app/MicMask/`）或 `packageReleaseAppImage`（`build/compose/binaries/main-release/app/MicMask/`）。Linux CI 在原生 `ubuntu-24.04` x86_64 和 `ubuntu-24.04-arm` ARM64 runner 上分别编译、跑回归测试、构建 Debug/Release 的 DEB、RPM、AppImage，验证包架构与 AppImage 文件结构/版本，并上传 Actions 构建产物。两个 AppImage 都会在虚拟显示和 PipeWire/Pulse 软件端点上执行无窗口 smoke 与 PCM 读写检查；这不是实体声卡或手机互通验收。Linux 主机打 RPM 还需 `fakeroot` 和 `rpmbuild`。Debian 包系统库依赖由 jpackage 按构建发行版探测，应在计划支持的发行版上分别构建和验证。

## 尚需目标桌面验证

当前 sandbox/CI 的 PipeWire/Pulse 检查属于软件端点测试，没有真实声卡；与用户 Debian 14 Wayland VM 不同。该 VM 提供的证据是 PipeWire、pipewire-pulse、WirePlumber 和 Pulse socket 正常，但没有安装 `pulseaudio-utils`，因此应用应报告缺少客户端工具，而不是报告音频服务故障；尚未在该 VM 上复测补装后的行为。按应用路由筛选、崩溃恢复判定、仅清理 MicMask 自有模块有模拟后端/纯函数测试，尚未在真实 PipeWire/Pulse 验证 `module-loopback` 参数、延迟、双声道、设备热插拔和目标进程退出恢复。X11 `XGrabKey` 未在真实 X11 会话运行；Wayland/XWayland 全局热键不支持。手机与第三方变声软件真实回环、默认设备恢复、蓝牙热插拔、托盘/通知、自启动以及防火墙诊断仍需目标桌面复测。沙箱 AppImage smoke 和软件端点测试不等于真实声卡、手机或不同桌面环境验证。
