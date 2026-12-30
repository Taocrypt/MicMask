# 评估：升级 ONNX Runtime 拿 QNN EP 选项 disable_htp_advanced_activation_fusion 的代价（2026-12-29）

背景：标准档分离 nvs-m-v1 在骁龙 8 Gen 3（SM8650，V75，QNN 2.42.0）HTP 上，原生 Gelu 图校验只有 15.3 dB（105 ms/窗），
GELU 留 CPU 35.7、mask 头留 CPU 31.4；3.0.2-alpha.2 用图改写绕开（默认 as-mask 29.1 dB / 118 ms，as 30.9 / 211 ms）。
问题：升级到含新选项的 ORT 后，原生图能否到 ~35 dB（且保持 ~105 ms）；以及升级对其他 ORT 路径的影响。

标记：**observed** = 本次亲自看到（源码 / API / 文件 / 沙箱运行结果）；**inferred** = 推断。**全部未上真机。**
沙箱数值来自 x86 HTP 模拟器（qemu 跑在 aarch64 沙箱）与沙箱 CPU，不等于手机。

## 0. 结论先说

1. 选项在 **onnxruntime/onnxruntime-qnn**（不是 microsoft/onnxruntime）PR #1315，2026-12-28 合入 main，**还没有任何正式版 / 公开 nightly 含它**；
   Android 上 `com.microsoft.onnxruntime:onnxruntime-android-qnn` 已停在 1.29.0（MicMask 正在用），以后只有高通的插件 AAR，且强绑 QNN SDK 2.53+。
2. **对人声分离没用**（observed，模拟器）：模拟器默认配置把 mask 头单独放 HTP，人声 SNR **15.33 dB，与真机 15.3 一致**（模拟器可信度的佐证）；
   禁用激活融合（option 15）后输出**逐位不变**，还是 15.33。分离掉精度的根因是 HTP Sigmoid / Gelu 本身的精度，不是 Conv+激活融合。
3. 同一 HTP 图配置族里还有一个 ORT 从未暴露的 **HIGH_PRECISION_SIGMOID（16）**：对原生 Gelu 无效（逐位不变），但让 s5（x·sigmoid(多项式)）写法的 mask 头从真机 15.4 → 模拟器 **29.64 dB**。
4. option 15 对 **HuBERT 卷积特征提取**有效（observed，模拟器）：conv_layers.1–6（Conv1d→GELU）对 CPU 26.94 → **41.25 dB**；端到端影响沙箱测不了（见 §6）。
5. 不需要升级 ORT 就能用这两个选项：自带一个 ~9 KB 的 QNN 后端垫片（本分支 tools/qnn-shim/，原型），在 ORT 1.29 + QNN 2.42 上给指定会话的 graphCreate 追加配置。
6. 升级 ORT（1.29→1.32）本身的 CPU 回归（observed，沙箱）：分离标准档 / RMVPE **逐位一致**，GTCRN / GSV t2s 120 dB 以上，
   但 **HuBERT（hubert_dyn8，动态量化）在 ALL/EXTENDED 优化下输出变了（新旧 SNR 14.8 dB，逐帧 cos 0.983）**——需要真机 A/B 才能定是否可接受。
7. 建议：**不升级 ORT，维持 as-mask 图改写**；下一测试包用垫片在诊断里加「HuBERT 禁用融合」「s5/s5-mask + 高精度 Sigmoid」等写法上真机。插件 EP 迁移等需要新 SoC / QNN 新特性时再做。

## 1. 选项本身（observed）

- QNN EP 已拆成独立仓库 **onnxruntime/onnxruntime-qnn**（高通维护，MIT，「Plugin QNN EP」2.x）。microsoft/onnxruntime 的 main / v1.29.0 / v1.32.0 里 in-tree QNN EP 都没有这个选项。
- PR：https://github.com/onnxruntime/onnxruntime-qnn/pull/1315 「[QNN EP] Add option to disable HTP advanced activation fusion」，作者 minfhong-qti，
  合入 main **2026-12-28 11:44 CST**，commit 94aa41dd984a465c23cb32668965d6bf73e3e52e。动机：客户报 Conv-SiLU 精度问题，后端做了 Conv+激活融合。
- 版本：最新正式版 **v2.9.0（2026-12-10）早于合入，不含**；下一版未发布（按 v2.6–2.9 月更节奏 inferred 2027-01 中旬 v2.10.0）。
  RC / 快照只发高通内部 Artifactory（仓库 qcom/scripts/upleveling/maven/README.md），Maven Central 只放正式版 → **无公开 nightly**。
- 启用：provider option `disable_htp_advanced_activation_fusion` = `"1"`（默认 `"0"`）；插件内按 session config 键 `ep.<EP 名>.disable_htp_advanced_activation_fusion` 读，
  用 `addExecutionProvider(devices, options)` 传即可。**是每个会话（每张图）的选项**：插件把它写进该会话的 HtpGraphConfigs，在 graphCreate 时作为该图的配置传给 QNN。
- 源码做的事（qnn_htp_graph_configs.h）：只追加一个 HTP 自定义图配置 `QNN_HTP_GRAPH_CONFIG_OPTION_ADVANCED_ACTIVATION_FUSION (=15)`，`advancedActivationFusion=false`。
  **禁用哪些融合由闭源 HTP 后端决定，ORT 源码里没有列表**；文档写「Conv + advanced activation fusions」，单测是 Conv3x3→Sigmoid→Mul（fp16，>V68）。
- 这是 QNN SDK 的老选项：公开的 QnnHtpGraph.h（如 qualcomm/geniex-qairt-plugin）里就有 15；同一枚举还有 `HIGH_PRECISION_SIGMOID (=16)`、`FP16_CLAMP_OVERFLOW (=20)`，
  **ORT（含 onnxruntime-qnn main）都没暴露 16**。
- 有人在 ORT 1.29.0 + qnn-runtime 2.42.0 上已绕开 ORT 使用 15：zoompilot/jetlink `android/qnn/htp_no_activation_fusion.c`（MIT，包一层 libQnnHtp.so 拦 graphCreate），
  其注释称 SM8650 / SM8750 fp16 默认融合造成数值漂移（对方说法，未复现真机）。

## 2. MicMask 现状（observed，main fc6c967）

- App：`com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0`（官方 AAR，排除 qnn-runtime 依赖；QNN EP 静态链进 libonnxruntime.so），Java 用 `addQnn(map)`。
- **onnxruntime-android-qnn 1.29.0 是最后一版**（Maven 无 1.30 / 1.31 / 1.32）；普通 onnxruntime-android 已到 1.32.0。之后 QNN 只走 `com.qualcomm.qti:onnxruntime-android-qnn`
  （插件 AAR 2.3.0–2.9.0，只含 libonnxruntime_providers_qnn.so 4.9 MB，不依赖 qnn-runtime）。
- QNN 库：QnnPack 按需下 `com.qualcomm.qti:qnn-runtime:2.42.0`（逐个 so SHA-256 写死、4 个镜像），不随 APK；上下文 / 结论文件名带 2.42.0。
- ORT 只用 CPU EP 与 QNN EP：代码里**没有 NNAPI / XNNPACK / WebGPU EP**（grep observed）。高质量分离档 ExecuTorch 自带 XNNPACK，与 ORT 无关。
- cli / core：桌面 `onnxruntime:1.19.2`（compileOnly / 单测），不影响 Android。

## 3. 升级路线与代价

### 路线 A：官方插件 QNN EP（等含 PR 的正式版，预计 v2.10.0）
- 依赖：`onnxruntime-android-qnn:1.29.0` → `onnxruntime-android:1.3x`（插件要求 ≥1.24.1，2.9.0 用 1.30.0 编）+ `com.qualcomm.qti:onnxruntime-android-qnn:2.10.x`。
- **QNN SDK 版本强绑定**（observed，插件 qnn_backend_manager.cc GetQnnInterfaceProvider：主版本相同且次版本 ≥ 编译时头文件，否则「Unable to find a valid interface」）；
  2.9.0 文档「built and tested with QAIRT SDK 2.53.0」。→ 用户现有 qnn-runtime 2.42.0 **不兼容**（`skip_qnn_version_check=1` 可跳过但函数表长度不同，不安全）。
  QnnPack 要换 2.53+（AAR 84.4 MB，2.42.0 为 63.1 MB；按需只下本机几个 so），**所有骁龙用户重下 QNN 库**，所有 QNN 上下文首次重编。
- 代码：所有 `addQnn`（QnnHubStatic / QnnHubLong / QnnHubert / QnnRmvpe / QnnVocoder / SvcNpu / VocalSepQnn / VocalSepNpuDiag / perftest）改为
  `env.registerExecutionProviderLibrary("QNN", <nativeLibraryDir>/libonnxruntime_providers_qnn.so)` + `getEpDevices()` + `addExecutionProvider(devices, opts)`；注入进程（shell uid 2000）里加载插件路径要验证。
- APK（AAR 内 arm64 so，APK 内 Deflate）：现 libonnxruntime.so 23,990,744 B（压缩 9,049,270）→ 1.32.0 的 36,307,784（13,739,663）+ 插件 4,918,248（1,854,213）
  = **APK 约 +6.5 MB，安装后 +17.2 MB**。

### 路线 B：自编 ORT 1.29.0（in-tree QNN EP）回移补丁
- 补丁小（解析一个 provider option + 推一个 custom graph config，约 20–30 行，in-tree 结构不同需手改）。需 QAIRT 2.42 头文件，按 default_qnn_aar_build_settings.json 出 AAR。
  沙箱（2 核 aarch64 + qemu x86 NDK）编全量 ORT inferred 十几到几十小时，不现实；放 GitHub Actions inferred 每次 1–1.5 h，此后自维护 ORT 产物链。体积 ≈0 变化，QNN 2.42 不变。

### 路线 C（建议）：不升级，自带 QNN HTP 后端垫片（原型 tools/qnn-shim/qnnshim.c）
- ORT 的 backend_path 指向 libMicMaskQnnShim.so；它 dlopen 真 libQnnHtp.so，把接口函数表里 graphCreate（第 16 项，QNN 2.x 固定）**就地**换成包装函数
  （mprotect 后改指针，不复制 QnnInterface_t → 不依赖各 QNN 版本的函数表长度）；每次 graphCreate 读环境变量 `MM_QNN_GCFG`（如 `15=0`、`15=0,16=1`）追加 HTP 自定义图配置，不设则原样调用。
- 不含高通头文件；我们的 GPL 代码可随 APK；QNN 库照旧按需下载、版本不变。Android arm64 编出 **9,416 B**（NDK r28，沙箱 observed）。只影响首次编译（EP 上下文缓存加载不经过 graphCreate）。
- 额外：能开 HIGH_PRECISION_SIGMOID（16），任何 ORT 版本都没有。
- 原型未做：graphCreate 带配置失败时自动去掉配置重试；就地改指针后不恢复页保护。

## 4. 只给人声分离开、AI 变声保持原样：隔离方式（用户 14:03 问）

- **路线 A（ORT 选项）**：是**每会话**的 provider option（observed：插件构造 QnnEp 时从该会话的 session options 读，写进本 EP 实例的 htp_graph_configs_，graphCreate 时作为该图的 QnnGraph_Config_t 传入）。
  不会串到别的会话，前提是不开 `ep.share_ep_contexts`（MicMask 代码里没有用到，grep observed）。每个 QNN 会话各自编译 / 各自的上下文二进制；
  进程内共享的只是 libQnnHtp.so 与 HTP 设备 / 电源配置，不共享图配置。→ 只在 VocalSepQnn.opts / VocalSepNpuDiag 里加这个键，HuBERT / RMVPE / 声码器 / SVC 照旧。
  上下文 / 结论文件名需带开关标签（如 `_f0`），否则会读到旧缓存（缓存里的图已按编译时配置定型）。
- **路线 C（垫片）**：就地替换后，同一进程里所有经由该 libQnnHtp.so 的 graphCreate 都会先进包装函数，所以**隔离靠「只在建分离会话时设环境变量」**：
  - 进程划分（observed）：实时变声（LiveRvc：QnnHubStatic/QnnHubert、QnnRmvpe、QnnVocoder）在注入进程（shell）；文件变声（FileVcRun：分离 VocalSepNpu → QnnHubLong / QnnRmvpe / SvcNpu+QnnVocoder）
    与诊断在 App 进程。实时进程从不设 `MM_QNN_GCFG` → 完全不受影响。
  - App 进程内：分离与文件变声其余 NPU 环节是**顺序**的（FileVcRun 先 VocalSepRun.separate 再建 HuBERT/RMVPE/SVC 会话），建会话都在 npuGate / FileVcRunner NPU 锁下（inferred：需确认没有并行建 QNN 会话的路径，
    例如分离编译线程 guarded 120 s 超时后在后台继续编译，与随后 HuBERT 编译可能重叠）。做法：加一个全进程 `QnnCompileLock`，`Os.setenv(MM_QNN_GCFG)` → 建会话（编译）→ `Os.unsetenv` 都在锁内；
    后台继续编译的分离线程同样持锁。垫片在 graphCreate 内读环境变量（原型已是每次读），所以锁外建的会话不带配置。
  - 也可以不用环境变量：给垫片导出一个 `mm_qnn_shim_set(const char*)`（经 dlsym 由一个小 JNI 调），语义相同，仍需同一把锁。
- **文件变声路径**（用户 14:04）：分离（标准档 QNN / 天玑 LiteRT / 高质量档 ExecuTorch CPU）、HuBERT 整段图 QnnHubLong、RMVPE QnnRmvpe（或 ORT CPU）、SVC 合成 SvcNpu（QnnVocoder）、
  AstraF0 / 其他 F0（ORT CPU）——开关只挂在分离会话上时，其余环节的图不变、上下文不变（文件名不含新标签），回归面只有分离本身。

## 5. ORT 升级的回归风险与对照测试（用户 14:03 / 14:04 问；仅对路线 A / 任何 ORT 升级）

### 5.1 用到 ORT 的地方（grep `ai.onnxruntime`，observed）
- 实时 RVC：LiveRvc、RvcTuner、core RvcPipeline/DecOnnx、OrtLoad（.ort 缓存）、ModelStore、PthConvert/PthImport。QNN：QnnHubStatic、QnnHubert、QnnRmvpe、QnnVocoder。
- 文件变声：FileVcRun/FileVcModels、core FileVcOrt/RvcFilePipeline/SvcFilePipeline/SvcSplit/SvcAux、QnnHubLong、SvcNpu、VocalSepRun/VocalSepNpu/VocalSepQnn、AstraF0。
- 天玑：MtkRmvpe、MtkSvcDec、SvcNpuMtk、MtkVocoder、VocalSepMtk——NPU 推理是 LiteRT，**但图的折叠（ORT BASIC 优化 + setOptimizedModelFilePath）、CPU 参考校验与 CPU 尾段都用 ORT**（observed）。
- 降噪 / 其他：core GtcrnStream（CPU 单线程）、Df3Stream、BweSr/BweModels、MeanVc2Stream/MeanVc2Speaker、SpeakerEmbedder、NeonVocoder、TtsEngine（feat/tts 的 GSV / Ming 也走它）。

### 5.2 沙箱 CPU 对照（observed；aarch64，ORT Python 1.29.0 vs 1.32.0，CPU EP、2 线程、ALL 优化，同输入固定种子；脚本 work/ortqnn/reg/）
| 模型 / 输入 | 1.29 vs 1.32 输出 | 备注 |
|---|---|---|
| 分离标准档 folded（syn11，[1,4,2048,256]） | **逐位一致** | |
| rmvpe_q8（[1,128,128]） | **逐位一致** | |
| GTCRN 单帧（含 3 个 cache 输出） | 120–137 dB | |
| GSV t2s_decode（k/v cache 64） | 127–136 dB | |
| **hubert_dyn8**（1 s 类语音噪声） | **feat 14.8 dB / feat9 23.5 dB，逐帧 cos 0.983**；0.4 s 块 13.8 / 19.1 dB | 见下 |
- HuBERT 细查：DISABLE_ALL / BASIC 两版**逐位一致**；差异来自 EXTENDED 以上的动态量化 MatMul 融合（DynamicQuantizeMatMul / MatMulIntegerToFloat 一类，inferred 具体名）。
  同一版本里「融合 vs 不融合」本来就差：1.29 为 17.7 dB，1.32 为 12.8 dB。且 dyn8 图对极小扰动非常敏感（输入加 1e-6 噪声，feat 只剩 ~6 dB，动态 int8 量化取整翻转），
  所以 14.8 dB 不等于听感变差，但**确实不是逐位一致，必须拿真语音、真音色做输出 A/B**。
- 耗时：沙箱负载 9 以上（模拟器与另一个构建并发），两次交替测量结果互相矛盾（HuBERT 1 s：221→220 ms、198→201 ms；RMVPE 124→146、90→212），**不能下结论**，需真机。
- 未测：RVC 合成器（音色模型不在沙箱，且不进公开仓库）、首包延迟（需实时链路）、Android 版 ORT（与 Python 同源 MLAS，inferred 一致）。

### 5.3 其他风险（inferred）
- .ort 缓存文件名带 ORT 版本：升级后所有模型首次重新优化另存（一次性变慢 / 首包变长），旧缓存成垃圾。
- 「金标准哈希」类单测（VocalSep 标准档、AstraF0、GtcrnStream 等）在 JVM 用桌面 ORT 1.19.2 跑，不受 Android 升级影响；但 Android 端结论缓存 / 阈值按 versionCode 记，需要重新校验。
- 天玑：ORT BASIC 折叠结果若变（新的 BASIC 级常量折叠 / 融合），手写 tflite 转换（VocalSepTflite、MtkVocoder 等）可能遇到没映射的算子 → 退回 CPU；需天玑机回归。
- 非高通机型（联发科 / Tensor / Exynos / 麒麟）：ORT 只跑 CPU EP（无 NNAPI / XNNPACK），风险就是 CPU EP 数值与速度变化 + 包体增大；Tensor / Exynos 没有 NPU 路径。
- 路线 A 下所有骁龙 QNN 路径换 EP 加载方式 + QNN 2.53，HuBERT 6033 之类旧问题会不会变都要重测。

### 5.4 对照测试步骤（同一台手机装新旧两个测试包，同输入）
1. 离线逐模型：perftest 加「ORT 对照」页，对 hubert_dyn8 / rmvpe_q8 / 声码器 / SVC / GTCRN / 分离标准档 / GSV（t2s、vits）各跑固定输入，导出输出 .npy 与每次耗时（首次、取中位），
   新旧两包输出算 SNR / cos（HuBERT 用逐帧 cos，门槛建议 ≥0.99 均值）。
2. 实时变声：同一段录音经「文件模拟麦克风」喂给实时链路 60 s，记 RTF（每块推理耗时 / 块长）、首包延迟（启动到第一块输出）、欠载次数，输出 wav 新旧对比 SNR 与主观听。
3. 文件变声：同一首歌（含分离）跑完整流程，记各阶段耗时（分离 / HuBERT / F0 / 合成）、峰值内存、输出 SNR。
4. 冷启动：清 .ortcache 与 QNN 上下文后各测一次首次准备时间。

## 6. 变声也跑 HTP 吗？option 15 对它有没有用（用户 14:03 问）

- 有 QNN 路径（observed）：实时 HuBERT（QnnHubStatic / QnnHubert：hubert_dyn8 在手机上把 MatMulInteger 改写成 MatMul+DequantizeLinear 再交给 HTP fp16）、
  RMVPE（QnnRmvpe）、声码器 / 合成器（QnnVocoder、SvcNpu），文件变声 HuBERT 整段图（QnnHubLong）。
- hubert_dyn8 的 20 个 GELU：特征提取 conv_layers.1–6 共 6 个是 **Conv1d → GELU**（option 15 的目标形态），conv_layers.0 是 Conv→InstanceNorm→GELU，pos_conv 是 Conv→Slice→GELU，编码器 12 个是 MatMul→GELU。
- 模拟器（observed）：抽 conv_layers.1–6 子图（真实权重、真实 0.25 s 输入的中间激活 [1,512,799]，静态形状，finalization 3 同 App），对 ORT CPU fp32：
  | 配置 | SNR | max 误差 | 模拟器单次 |
  |---|---|---|---|
  | 默认 | 26.94 dB | 0.0035 | 148 s |
  | 15=0（禁用激活融合） | **41.25 dB** | 0.00066 | 258 s |
  | 16=1（高精度 Sigmoid） | 26.94（与默认相同） | 0.0035 | 140 s |
- 端到端：把模拟器的特征提取输出接到 dyn8 剩余部分（CPU）比 feat，默认 3.5 dB、15=0 4.3 dB——但只做 fp16 取整（73.5 dB）也只有 2.9 dB，说明 dyn8 尾段对扰动混沌（动态量化），
  这个测法无意义；App 的 QNN HuBERT 用的是浮点改写图，沙箱没有模拟整图（模拟器跑整个 HuBERT 估计数小时）。
- inferred：HuBERT 上 option 15 能把卷积前端误差压低约 14 dB，对特征余弦（现门槛 0.97）可能有小幅改善，代价是编译变长、前端变慢（模拟器 1.7 倍，真机未知）。
  RMVPE（Conv+ReLU / Sigmoid 输出）、声码器（LeakyReLU / Tanh）是否受益未测。是否值得：要真机看 HuBERT NPU 余弦与 RTF。

## 7. 沙箱验证细节（observed，x86 HTP 模拟）

环境：onnxruntime-qnn v2.9.0 linux-x64 包（插件 EP + QAIRT 2.53 x86_64 libQnnHtp.so，含 HTP 模拟执行）+ onnxruntime-linux-x64 1.30.0，qemu-user 跑；
C 驱动 tools/qnn-shim/sandbox/drv.c（ORT C API，插件 EP，`soc_model=SM8650`、`enable_htp_fp16_precision=1`、禁止回 CPU）；2.9.0 插件无此选项，开关由 x86 版垫片注入。参考 = 同图 aarch64 ORT 1.29 CPU fp32。
垫片日志：`patched provider HTP_QTI_AISW api 5.53.0`，graphCreate status 0。

| 用例 | 默认 | 15=0 | 16=1 | 15=0,16=1 |
|---|---|---|---|---|
| Conv3x3(32→32)→Sigmoid→Mul（SiLU） | 42.50 dB | **60.24** | 42.50 | 60.24 |
| Conv3x3(32→32)→精确 GELU | 41.53 | **53.55** | 41.53 | — |
| MatMul→精确 GELU | 61.35 | 61.35 | — | — |
| 单独 Sigmoid | 68.09（max 8.7e-4） | — | **75.35**（max 3.8e-4） | — |
| nvs-m-v1 mask 头（原生 Gelu，其余 CPU fp32），syn11 人声 SNR | **15.33**（mask 30.34） | 15.33（逐位相同） | 15.33（逐位相同） | — |
| mask 头 s5 写法（对照真机 s5 只改 mask 15.4） | **15.49**（mask 30.26；模拟 245 s） | — | **29.64**（mask 34.54；模拟 449 s） | — |
| mask 头 as 写法（对照真机 as-mask 29.1，真机为整图两组最小） | 28.13（mask 31.18；模拟 1308 s） | — | — | — |

- 真机对照：原生 15.3（模拟 15.33）、s5 只改 mask 15.4（模拟 15.49）、as-mask 29.1（模拟 mask 头 as 28.13）——三处都对得上，模拟器可信度较高（inferred）。
- 高精度 Sigmoid 的代价：模拟器里 s5 mask 头单次 245 → 449 s（真机耗时未知，inferred 会变慢；s5 本身真机 161 ms/窗、s5 只改 mask 未测耗时）。s5-mask+16 预计与 as-mask 精度相当（29.6 vs 28.1 模拟），是否更快要真机。
- nvs-m-v1 的 24 个 Gelu 里 14 个前面是 Conv（mask 头 6 个都是，但都是 H=1 的 1×1 卷积 fc1）；option 15 对它们无效，inferred 这类 1×1 / 全连接式卷积不走「高级激活融合」。
- 模拟器每窗十几分钟（mask 头），只测了合成样本 syn11 一组（真机校验取 syn11/syn23 最小）。

## 8. 真机验证步骤（建议，路线 C 一次测完）
1. 垫片编进 APK（CMake 一个 SHARED 目标，~9 KB），QNN 会话 `backend_path` = 垫片路径，`MM_QNN_HTP_REAL` = 真 libQnnHtp.so 路径；建会话前后在 QnnCompileLock 内 setenv / unsetenv `MM_QNN_GCFG`。
2. 分离诊断加：「s5 + 16=1」「s5-mask + 16=1」「as-mask + 16=1」「原生 + 15=0」（对照，预计无效）；上下文 / 结论名带 `_s1` / `_f0`。
3. HuBERT（实时 QnnHubert/QnnHubStatic、文件 QnnHubLong）加实验开关「NPU 禁用激活融合」：记余弦（对 CPU）、编译时长、单块耗时、RTF。
4. 记录：校验 SNR、编译时长、单窗 ms、分区 / CPU 节点数、垫片 logcat（tag MicMaskQnnShim：patched provider…api、每个 option、graphCreate status）。
5. 判据：分离某写法 ≥30 dB 且单窗 < as-mask 118 ms → 改默认；HuBERT 余弦提升且 RTF 不恶化 → 默认开。
6. V73 / V79 / V81 各一台：确认 15 / 16 在这些架构上被接受（graphCreate 报错时应自动去配置重试——原型未做）。

## 9. 测试清单（机型类别 × 路径；看 SNR / RTF / 首包延迟 / 崩溃；全部待真机）

| 机型类别 | 实时变声 | 文件变声 | 分离 | TTS / GSV | 降噪（GTCRN / DF3） |
|---|---|---|---|---|---|
| 骁龙 V75（8 Gen 3） | HuBERT/RMVPE/声码器 QNN：余弦、RTF、首包、欠载 | 分离+HuBERT 整段+RMVPE+SVC：各阶段耗时、输出 SNR | QNN 校验 SNR、编译、单窗；CPU 回退 | GSV t2s/vits CPU：RTF、首包、输出 SNR | CPU：每帧耗时、输出 SNR |
| 骁龙 V79 / V81 | 同上（QNN 2.42 支持情况） | 同上 | 同上 | 同上 | 同上 |
| 骁龙 V73 / V69 / 无 HTP 中低端 | QNN 可用性或 CPU 回退 | 同上 | 同上 | CPU | CPU |
| 天玑（MT6989 / MT6991） | LiteRT NPU（HuBERT/RMVPE/声码器）：折叠是否仍成功、余弦 | 同上 | LiteRT 分离：折叠、tflite 写图、校验 SNR | CPU | CPU |
| Tensor / Exynos / 麒麟 等（只 CPU） | ORT CPU：RTF、首包、输出 SNR | 同上 | ORT CPU 标准档 / ExecuTorch 高质量档 | CPU | CPU |
每格：新旧包同输入输出 SNR（或余弦）、RTF、首包延迟、峰值内存、崩溃 / ANR、首次准备时间（清缓存后）。路线 C（不升 ORT）只需测骁龙行的「分离」「实时/文件 HuBERT」两列。

## 10. 代价估算与建议

| 路线 | 工时（inferred） | 体积 | 风险 | 何时可做 |
|---|---|---|---|---|
| A 官方插件 EP（v2.10+） | 3–5 天：依赖与 EP 加载改造 1、QnnPack 换 2.53+ 0.5、全路径回归与基准 1–2、真机多轮 | APK +6.5 MB，安装 +17 MB；用户重下 QNN 库（~60–85 MB 包中按需几十 MB） | 高：QNN 跳 11 个小版本、所有上下文重编、HuBERT CPU 输出变化（§5.2）、shell 进程加载插件未验证；**且对分离无收益（§7）** | 等正式版（预计 2027-01，无公开 nightly） |
| B 自编 ORT 1.29 + 回移补丁 | 2–3 天 + 每次升级维护；CI 每次 1–1.5 h | ≈0 | 中：自维护产物链、QAIRT 头文件获取与许可；同样只拿到 15 | 现在 |
| C 垫片（原型在本分支） | 0.5–1 天接诊断 / 实验开关 + 1 轮真机；正式启用再 0.5 天 | +~10 KB | 低：不动 ORT / QNN；风险在 HTP 是否在各架构接受 15/16、就地改函数表的可移植性 | 现在 |

建议：**不升级 ORT**（Android 现在也没有可升级的 QNN 版本，且对分离无用）；分离继续默认 as-mask；
若要提精度 / 提速，下一测试包用路线 C 垫片上真机试「s5(-mask) + 高精度 Sigmoid」与「HuBERT 禁用激活融合」。插件 EP 迁移留到需要新 SoC（V85）或 QNN 新特性时一起做。
