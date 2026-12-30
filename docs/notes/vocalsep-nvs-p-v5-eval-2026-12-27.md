# 评估：NeriPlayer Ultra 人声分离 nvs-p-v5 作为 MicMask 文件变声「分离人声和伴奏」高质量档（2026-12-27）

> 标注约定：**[observed]** = 实测或看到原文；**[inferred]** = 推断。本次**没有上真机**，凡是手机上的速度/内存/NPU 结论，除引用上游原文外都是推断。
> 沙盒：aarch64，2 核，约 7.9 GB 内存（可用约 3 GB），**同时有其他任务在跑 Gradle 和另一个 Python 进程（load average 6–7）**，所以耗时只能作两模型之间的相对参考，不能当手机耗时。

## 0. 结论先行

- **许可 [observed]**：nvs-p-v5 权重是 **CC BY-NC-SA 4.0**（NOTICE 原文；派生自 Apache-2.0 的 musetric 学生模型，Apache 部分仍按 Apache-2.0）。不能商用；可以非商用原样再分发（须署名、保留许可链接与 NOTICE）；改动后的权重再分发须同样用 BY-NC-SA。nvs-m-v1 不是同一份许可：上游只写「仅限非商用」，没有单独许可文件。
- **与 GPL-3.0 的关系 [inferred]**：不进 APK、不进公开仓库，照 nvs-m-v1 的做法：GPL 侧只放代码/模板，权重由用户在 App 内自选下载或导入。CC BY-NC-SA 比 nvs-m-v1 的「仅非商用」条款更清楚，原样转载到 MicMask 官方模型仓库在许可上是允许的（附 NOTICE + 许可链接），但「非商用」与 App 里「赞助期内不显示推广」的关系要先想清楚（见 §1.4）。
- **格式 [observed]**：`nvs-p-v5.pte` 是 ExecuTorch + XNNPACK 单委托，**8 位动态量化**（355 个 qcint8 权重、1316 个动态量化转换节点），XNN 节点 14,247 个；输入输出 `[1,4,1024,768]` float32。**STFT 与 nvs-m-v1 不同**：2048 点 / hop 441 / 1024 bin / 768 帧（每窗 338,247 点 ≈ 7.67 s），而 nvs-m-v1 是 4096 / 1024 / 2048 / 256（≈ 5.92 s）。所以**不能只换模板+权重**，VocalSep 的前后处理必须按模型参数化。另有 NPU 用的 `nvs-p-v5-f16.gguf`（210.4 MB，757 个张量，约 1.05 亿参数，F16）。
- **质量 [observed，沙盒，MUSDB18-HQ 测试集 8 首整曲，两者同一管线、6% 重叠]**：nvs-p-v5 人声 uSDR 6.99 → 10.27 dB、伴奏 uSDR 17.17 → 20.45 dB、伴奏 SIR（人声残留）28.3 → 34.2 dB、伴奏缺失 3.71 → 2.33 dB、残留 2.70 → 2.04 dB、齿音高频损失（上游定义 6–16 kHz）6.40 → 2.87 dB；人声/伴奏 SDR 8 首全部更好。代价：CPU 耗时约 3.1 倍（沙盒），单窗模型内存 +629 MB（nvs-m-v1 +116 MB），是上游标称 315 MB 的两倍，真机需实测。
- **NPU 复用 [observed + inferred]**：上游的「骁龙 NPU 运行时」**不是 QNN**，是 llama.cpp 的 ggml Hexagon 后端（`libnvsnpu.so` aarch64 + `libggml-htp-vXX.so` Hexagon DSP 库，经 `libcdsprpc.so` FastRPC），吃 F16 gguf。技术上能被 MicMask 复用（JNI 名字绑死在 `moe.ouom.neriplayer…NpuVocalNativeBridge`，需要同名壳类，或自己用 Hexagon SDK 从 GPL 源码重编出自己包名的库）；许可上 llama.cpp 部分 MIT、`nvs_npu.cpp`/`net.h` 在 GPL-3.0 仓库里，DSP 库用 Qualcomm Hexagon SDK 编译器构建（SDK 条款另计）。我们现有的 ORT QNN EP 路径要先有 nvs-p-v5 的 ONNX 图，目前没有。天玑没有现成路径。
- **建议**：值得做，但分两步：①先做「CPU 高质量档」：MicMask 里接 ExecuTorch 跑原版 `.pte`（与 NeriPlayer 逐位同一路径），VocalSep 参数化；只在内存 ≥ 8 GB（建议 12 GB 以上才默认可见）的机器上开放。②NPU 再说：优先评估「用户自选下载 NeriPlayer 发布页 NPU 包 + gguf」的复用路径（只骁龙 8 Gen 2 及以上），QNN EP / 天玑 tflite 需要先做 ONNX 模板，成本高、收益不确定，暂缓。

## 1. 来源与许可

### 1.1 发布页与文件 [observed]

- 发布页：NeriPlayer `vocal-separation-v4`，<https://github.com/cwuom/NeriPlayer/releases/tag/vocal-separation-v4>，作者 cwuom，页面显示 “released this 21 Dec 22:08”（GitHub 页面时间，按 UTC 理解即北京时间 12-22 06:08；上游研究文档时间线写的是 2026-12-22，见 <https://github.com/cwuom/NeriPlayer/blob/master/docs/research/README_EN.md>）。用户说的「12-21 发布」与此一致（时区差）。
- 文件（发布页 Files 表 + 我下载后核对的 SHA-256，均与发布页一致）：

| 文件 | 大小 | 用途 | SHA-256（已核对） |
|---|---:|---|---|
| `nvs-p-v5.pte` | 109,215,552 B（109.2 MB） | CPU，8 位 | `a2237ef7d292945c6da89a76433feba6029e7d1e0f925a2eeb1472e68ae4dfa2` ✔ |
| `nvs-p-v5-f16.gguf` | 210,359,392 B（210.4 MB） | NPU，F16 | `e2894285…ffc67d1091`（只读了前 4 MB 头，未整份下载） |
| `nvs-m-v1.pte` | 26,636,672 B | 标准档，与 v1–v3 同一文件 | `ec4d847f…9a28e756` ✔（= MicMask 内置值） |
| `nvs-p-v5-NOTICE.txt` / `LICENSE-Apache-2.0.txt` | 15 KB | 来源、训练数据、许可 | `81b8055d…` ✔ / `cfc7749b…` ✔ |
| `nvs-npu-3-v73/v75/v79/v81.zip` | 各约 2.1 MB | NPU 运行时，每代 Hexagon 一个 | v75：`36689649…` ✔（已下载拆看） |
| `nvs-runtime-executorch-1.5.1-arm64-v8a.zip` | 3.7 MB | CPU 运行时（Maven Central 原版 ExecuTorch） | 已下载，内含 `libexecutorch.so` 9.06 MB、`libfbjni.so`、`libc++_shared.so` |

- `nvs-manifest.json`（发布页）对两个模型写的参数 [observed]：

| | nvs-m-v1 | nvs-p-v5 |
|---|---|---|
| tier | standard | ultra |
| sampleRate / fftSize / hop / bins / frames | 44100 / 4096 / 1024 / 2048 / 256 | 44100 / **2048 / 441 / 1024 / 768** |
| memoryMb（上游给的手机内存需求） | 115 | **315**（NPU 版 340） |
| gmacsPerSecond | 4.61 | **50.7** |

### 1.2 宣称指标核实 [observed]

用户转述的两项数字**属实，但对比对象是上一版 Ultra `nvs-p-v4`，不是 MicMask 现在用的 nvs-m-v1**：

发布页 “Whole songs: 50 test tracks of MUSDB18-HQ”（8 位权重、7.7 s 窗）：

| 50 首均值 | nvs-p-v4 | nvs-p-v5 |
|---|---:|---:|
| 有人声时伴奏缺失（Missing），越低越好 | 3.67 dB | 2.57 dB |
| 齿音时 6–16 kHz 高频损失（Treble loss），越低越好 | 6.26 dB | 2.42 dB |
| 人声 SDR（整曲一个值，uSDR） | 10.80 dB | 10.90 dB |
| 人声 SDR（1 s 块中位数，cSDR） | 10.64 dB | 10.77 dB |
| **有人声时伴奏多出的能量（Residual，变差）** | 1.66 dB | **1.80 dB** |

与 nvs-m-v1 的对比，上游 README（<https://github.com/cwuom/neri-vocal-separation>）只给人声 SDR：nvs-m-v1 7.69 dB（50% 重叠）vs nvs-p-v5 10.90 dB；研究文档写 nvs-m-v1 7.64 dB（12% 重叠）。参数量 6.6 M vs 105 M，计算量 4.6 vs 50.7 GMAC/秒音频。上游速度（一加 15，骁龙 8 Elite Gen 5）：CPU 单线程 4.2× 实时、NPU 13.4×；小米 14 Pro（8 Gen 3）：CPU 2 线程 3.1×、NPU 9.5×。上游自述的局限：人声主导处残留比 v4 多（2 kHz 以上最明显）、说唱/重处理人声有时留在伴奏里、盲听只有作者一人。

### 1.3 许可原文 [observed]

- `nvs-p-v5-NOTICE.txt`（发布页附件）原文：
  > Licence — Creative Commons Attribution-NonCommercial-ShareAlike 4.0 International (CC BY-NC-SA 4.0) https://creativecommons.org/licenses/by-nc-sa/4.0/ — It may not be used commercially. The parts taken from the model it is derived from remain under the Apache License 2.0, see LICENSE-Apache-2.0.txt.
  >
  > Derived from musetric/mel-band-roformer-duality-student (Apache-2.0) … Fine-tuning data … the training part of MUSDB18-HQ, for non-commercial, educational use … GTSinger, CC BY-NC-SA 4.0 … M4Singer, CC BY-NC-SA 4.0
- 发布页：“**The weights are licensed under CC BY-NC-SA 4.0. Commercial use is not allowed.**”
- 上游许可说明 <https://github.com/cwuom/NeriPlayer/blob/master/docs/research/resources-and-licensing_EN.md>：
  - 表 1：“Standard separation model `nvs-m-v1` … Non-commercial use only; the release page carries no separate licence file” / “Ultra separation model `nvs-p-v5` … CC BY-NC-SA 4.0 … Commercial use: No”。
  - §4：“Models are not included in the APK … The weights are covered neither by the repository's GPL-3.0 nor by the alternative native licence.”
  - §4.1：`nvs-npu-2-v*.zip`, `nvs-npu-3-v*.zip` “Built from llama.cpp source (commit 3c7ab9a) with changes, using the compiler of Qualcomm's Hexagon SDK 6.7 … MIT for the llama.cpp part; the SDK tools are subject to Qualcomm's terms”。
  - §4.3：“The upstream separation models do not fully document their training data, so it cannot be confirmed that every step of their lineage was permitted.”（第二位教师 BS-RoFormer ViperX 1297 无许可声明）
- CC BY-NC-SA 4.0 法律文本 <https://creativecommons.org/licenses/by-nc-sa/4.0/legalcode.en> 关键条款：
  - §2(a)(1)：“reproduce and Share the Licensed Material, in whole or in part, for NonCommercial purposes only; and produce, reproduce, and Share Adapted Material for NonCommercial purposes only.”
  - §1 定义：“NonCommercial means not primarily intended for or directed towards commercial advantage or monetary compensation.”
  - §2(a)(4)：允许为在各种媒介/格式中行使权利所必需的技术性修改，“simply making modifications authorized by this Section 2(a)(4) never produces Adapted Material.”
  - §3(a)：再分发须保留署名、版权声明、许可声明、免责声明、链接，并注明是否修改。
  - §3(b) ShareAlike：分发改编物须用相同要素的 CC 许可（BY-NC-SA 4.0 或更高/兼容）。
  - §2(a)(5)(C)：“No downstream restrictions”。
- neri-vocal-separation 代码（含 `nvs/pooled.py` 部署图、`npu/net.h`、`npu/nvs_npu.cpp`、STFT C++）：GPL-3.0（仓库 LICENSE，README “Code: GPL-3.0”），提交 `f957f88`。`third_party/musetric` 为 MIT。

### 1.4 与 GPL-3.0 的关系（判断）

- [inferred] **能否内置进 APK / 公开仓库：不建议，按项目规则也不能。** 许可本身允许非商用原样再分发，但 APK 和仓库是 GPL-3.0 作品，任何人可以拿去商用再分发；把 NC 权重放进去，等于给下游加了 GPL 不允许的「不得商用」限制（GPL §7/§10「不得附加进一步限制」），至少会让 APK 的再分发者陷入两难。和 nvs-m-v1 一样，权重与 GPL 程序分开分发才干净。
- [inferred] **能用的方式：同 nvs-m-v1，「GPL 代码/模板 + 用户自选下载或导入原版权重」。** 运行时读取原版 `.pte`（或 `.gguf`）属于 CC §2(a)(4) 的技术性使用；在手机上就地折叠/转换（例如 F16 转 FP32、常量折叠）只给用户本人用，不分发，不触发 SA。**不要分发转换后的权重**；如果哪天要分发（例如预先转好的 ONNX 权重），那份权重必须以 CC BY-NC-SA 4.0 单独发布，并注明修改。
- [inferred] **MicMask 官方模型仓库原样转载**：CC BY-NC-SA 明确允许非商用原样分享，前提是保留 NOTICE.txt、LICENSE-Apache-2.0.txt、许可链接、不暗示上游背书；比 nvs-m-v1（无许可文件、只写非商用）在法律上更清楚。上游要求删除时照旧立即删除。
- [inferred，**需要用户拍板的风险**] **「非商用」与 App 的赞助机制**：README 写「赞助者会出现在 App 的赞赏墙上，赞助期内 App 不显示推广」。只要高质量档**不与赞助挂钩**（不付费解锁、不只给赞助者），NeriPlayer 模型被用于免费功能，一般不构成「primarily intended for … monetary compensation」；但 App 存在「推广」这一点本身，严格解释下仍有灰色。nvs-m-v1 已经处于同样的处境，nvs-p-v5 没有让风险变大，只是 CC 定义更明确。建议：高质量档永远免费、与赞助无关；如要稳妥，由用户自己向上游作者确认（本任务未发任何评论/issue）。
- [observed] 无「禁止与其他软件结合」条款；有署名要求（BY），App 内「许可与致谢」需要写明 nvs-p-v5 的来源、作者、CC BY-NC-SA 4.0 链接、派生自 musetric（Apache-2.0）及其上游、训练数据说明（可链接到 NOTICE）。

## 2. 格式与适配

### 2.1 .pte 结构 [observed]（`eval/pte_ops.py`）

| | nvs-m-v1.pte | nvs-p-v5.pte |
|---|---|---|
| 委托 | 1 个 XNNPACK，未委托算子 0 | 1 个 XNNPACK，未委托算子 0 |
| 输入 / 输出 | `[1,4,2048,256]` f32 | `[1,4,1024,768]` f32 |
| XNN 节点数 | 834 | **14,247** |
| 数据类型 | 全 fp32 | fp32 激活 + **qcint8 权重 355 个 + qdint8 动态量化 1,316 处** |
| 主要节点 | Mul154 Reshape136 Transpose109 FC100 Add89 Slice56 Conv2d38 … | Mul2595 Reshape2026 **FC1952** Slice1832 Add1372 Convert1316 Rsqrt636 Transpose588 BMM384 Concat2 345 Sigmoid252 Sub210 Softmax192 GELU192 Pad165 Tanh120 Concat4 63 Concat3 7 |
| 参数 | 6.6 M | 105 M（gguf 头统计 104,980,793） |

结构（上游 `nvs/pooled.py`）：剪枝后的 Mel-Band RoFormer，60 个频带，dim 384，4 头×64，前两层 ±32 帧局部注意力，之后半帧率；RoPE 表、掩码在导出时已是常量；STFT/iSTFT 不在图里（和 nvs-m-v1 一样在图外）。

### 2.2 能否套现有 ORT 管线 [observed + inferred]

- [observed] **不能只换模板+权重。** STFT 配置不同（2048/441/1024 bin/768 帧，每窗 338,247 点），`VocalSep.kt` 里 `N_FFT/HOP/BINS/FRAMES/WIN/SPEC`、模型文件名/大小/SHA 都是 `const`。前后处理流程本身相同（每窗 RMS 归一到 0.1、center=True 反射补边的周期汉宁 STFT、去 Nyquist、iSTFT、窗间线性交叉淡化，上游 `nvs/separator.py` 的 `LAYOUTS = {2048: (4096, 1024), 1024: (2048, 441)}` 就是按 bin 数切换），所以把 `VocalSep` 改成「按模型参数」即可复用，不用重写。上游默认重叠：nvs-m-v1 6%，Ultra 评测用 4%。
- [observed] **没有现成 ONNX。** 上游只发 `.pte`（XNNPACK，8 位动态量化）和 `.gguf`（ggml F16）。
- [inferred] 两条做 ONNX 模板的路：
  1. **从 GPL 的 `nvs/pooled.py`（PooledDeploy）导出 ONNX，外部数据按偏移指向原版 `.gguf` 的 F16 张量**。gguf 头已读出：757 个张量，名字与 PooledDeploy 模块一一对应（如 `early.0.q.w [384,256] F16`），ggml 的 `[ne0=in, ne1=out]` 正好是 torch Linear 的行主序 `[out,in]`，Q/K 的 RoPE 置换与缩放在 PooledDeploy 里已经做了，所以「模板 + 用户下载的 gguf」技术上可行（未验证逐张量对齐）。代价：用户要下 210 MB（不是 109 MB）；ORT CPU 跑 F16 权重要么插 Cast 后常量折叠成 FP32（权重约 420 MB 常驻，峰值更高），要么 FP16 计算（手机 CPU 慢）。对 QNN HTP（FP16）反而自然。
  2. 从 `.pte` 的 qcint8 权重 + 每通道 scale 重建 `DequantizeLinear`/`MatMulInteger` 图：scale 存在 XNN flatbuffer 量化参数里，权重在常量段；能做，但要写 XNN→ONNX 的量化映射，ORT 动态量化算子与 XNNPACK 的数值不会逐位一致，工作量和风险都比 1 大。
- [inferred] **最省事的 CPU 路径是直接在 MicMask 里用 ExecuTorch 跑原版 `.pte`**（ExecuTorch BSD-3；上游 CPU 运行时就是 Maven Central 原版 1.5.1）。与 NeriPlayer 的 CPU 路径逐位一致，不需要任何模板，GPL 侧只多前后处理参数化 + 一个 ExecuTorch 调用封装。

### 2.3 能否走我们的 QNN EP / 天玑 tflite 写图 [inferred]

- 前提：都需要 2.2 里的 ONNX 模板（路 1）。然后照 `feat/vocalsep-npu-main` 的做法在手机上 ORT BASIC 折叠成静态图。
- **骁龙 ORT QNN EP**：算子都是 QNN HTP 常见算子（MatMul/FC、Softmax、Gelu、Sigmoid、Tanh、Pad、Slice、Concat、Transpose、Reshape、Mul/Add/Sub/Div、Sqrt/Reciprocal）。风险：图大（PyTorch 侧 ~1.4 万节点量级），QNN 上下文编译耗时与内存（首次准备）未知；FP16 精度上游已在自家 ggml HTP 路径上验证到 ~64 dB 对参考，这对我们只是旁证。
- **天玑 `VocalSepTflite`**：现支持 Identity/Transpose/Reshape/Slice/Concat/Div/Add/Sub/Mul/Sqrt/Erf(仅 GELU 结构)/Softmax/MatMul/Gemm/Conv/ConvTranspose。nvs-p-v5 还需要：**Sigmoid（→LOGISTIC）、Tanh（→TANH）、Pad（ConstantPad，→PAD）、Reciprocal/Rsqrt（rsqrt 由 Div+Sqrt 或 RSQRT 表示）**；另外如果模板保留 F16 权重，要支持 Cast 或在写图时转 FP32/FP16 常量；`join()` 的多级 Concat、`slab` 分批注意力会产生大量 Slice/Concat/BMM，写出的 tflite 节点数是现在 973 个的十几倍，天玑编译器对这种规模的图能否收下未知。
- NPU 上 8 位：上游实测 ggml 8 位在 NPU 上不快、误差大（−52 dB → −17 dB），所以 NPU 只用 F16。

## 3. 沙盒对比（nvs-m-v1 vs nvs-p-v5）

### 3.1 测试集与方法 [observed]

- **音频**：MUSDB18-HQ **测试集** 8 首整曲（共 1,447 s，44.1 kHz 16 位 WAV，含分轨真值），文档里用编号 T01–T08（= 这 8 首按 MUSDB18-HQ test 目录名字母序排列的序号，不写曲名/艺人名）：T01、T02、T03、T04、T05、T06、T07、T08。来源：Hugging Face 数据集 `danjacobellis/musdb18HQ` 的 validation 分片（内容是 `musdb18hq/test/...` 原 WAV），因为 Zenodo 在沙盒里返回 403。MUSDB18-HQ 仅限非商用/教育用途，只用于本次评测，不进仓库。上游也用同一测试集，且声明测试集从未用于训练或选模型。只取了能下到的分片里五轨齐全的 8 首，不是 50 首全集。
- **推理**：两模型都用上游 `nvs.separator.Separator`（neri-vocal-separation `f957f88`）跑原版 `.pte`（ExecuTorch 1.5.1 Python 运行时，XNNPACK，2 线程），流程与手机一致：每窗 RMS 归一 → STFT → 模型 → iSTFT → 窗间线性交叉淡化，**两者都用 6% 重叠**（MicMask/NeriPlayer 标准档默认值；上游 Ultra 官方评测用 4%）。MicMask 自己的 Kotlin+ORT 管线此前已验证与上游 ExecuTorch 参考整首 SNR ≥ 60 dB（`tools/vocalsep_template/README.md`），所以 nvs-m-v1 这一列可视为 MicMask 现状。
- **指标**（脚本 `tools/vocalsep_eval/metrics.py`，尽量照搬上游 `scripts/eval/songs.py` 的定义）：
  - `uSDR`：整曲 SDR（人声 / 伴奏），= 上游的 “SDR of the vocals, one value per song”。
  - `museval`：museval 0.4.1 BSS-eval v4（1 s 窗/步，帧中位数），**只算每首 30–90 s 段**（整曲 float64 BSS-eval 在 3 GB 可用内存下被 OOM 杀掉一次，改为截段）。伴奏 SIR = 伴奏里人声残留的标准度量。
  - `missing` / `added`：上游 `Clean()`：人声在唱的帧里，伴奏 512 带 mel 谱（4096/1024）可听格子（> −35 dB）的平均欠缺 / 多出 dB，= 发布页 “Missing energy in the accompaniment while someone sings” / “Added energy … (Residual)”。
  - `hf_less`：上游齿音指标：人声 6–16 kHz 能量高于伴奏的帧里，伴奏 6–16 kHz 平均损失 dB，= 发布页 “Treble loss (6 to 16 kHz) during sibilants”。（任务里写的 4–10 kHz 不是上游定义；我按上游 6–16 kHz 算主指标。）
  - `voc_4_10k_loss`：补充指标（我自己定义）：参考人声 4–10 kHz 能量 ≥ 该曲最大值 −30 dB 的帧里，估计人声 4–10 kHz 比参考低多少 dB（只计欠缺）。**结果噪声大（受人声很少的曲子主导），只作参考。**

### 3.2 质量 [observed]

8 首均值：

| 指标 | nvs-m-v1 | nvs-p-v5 | 上游 50 首（参考） |
|---|---:|---:|---|
| 人声 uSDR ↑ | 6.99 dB | **10.27 dB** | m-v1 7.64–7.69，p-v5 10.90 |
| 伴奏 uSDR ↑ | 17.17 dB | **20.45 dB** | — |
| 人声 museval SDR（30–90 s）↑ | 6.54 dB | **9.57 dB** | — |
| 伴奏 museval SDR（30–90 s）↑ | 23.31 dB | **26.39 dB** | — |
| 伴奏 SIR（人声残留，越高越干净）↑ | 28.30 dB | **34.23 dB** | — |
| 伴奏缺失 missing ↓ | 3.71 dB | **2.33 dB** | p-v5 2.57（p-v4 3.67） |
| 伴奏多出 added（残留）↓ | 2.70 dB | **2.04 dB** | p-v5 1.80（p-v4 1.66） |
| 齿音高频损失 hf_less（6–16 kHz）↓ | 6.40 dB | **2.87 dB** | p-v5 2.42（p-v4 6.26） |
| 人声 4–10 kHz 欠缺（补充）↓ | 13.10 dB | 13.82 dB | — |

去掉 T04、T05 两首（人声极少：T04 参考人声 RMS 只有 0.009，两模型都几乎分不出人声；这两首的 30–90 s 段基本没有人声，museval 人声项为 0）后 6 首均值与「p-v5 更好」的曲数：

| 指标 | nvs-m-v1 | nvs-p-v5 | 差 | p-v5 更好 |
|---|---:|---:|---:|---:|
| 人声 uSDR | 8.71 | 12.96 | +4.25 | 6/6 |
| 伴奏 uSDR | 15.14 | 19.39 | +4.25 | 6/6 |
| 人声 museval SDR | 8.72 | 12.77 | +4.04 | 6/6 |
| 伴奏 museval SDR | 16.17 | 20.25 | +4.07 | 6/6 |
| 伴奏 SIR | 25.81 | 33.71 | +7.90 | 6/6 |
| missing | 4.35 | 2.52 | −1.82 | 6/6 |
| added | 2.99 | 2.16 | −0.82 | 5/6（T06 变差：2.86 → 4.50） |
| hf_less | 6.55 | 1.78 | −4.77 | 6/6 |
| 人声 4–10 kHz 欠缺（补充） | 3.72 | 3.52 | −0.20 | 3/6 |

- [observed] 8 首里 p-v5 在人声/伴奏 uSDR 和 museval SDR 上 8/8 更好；伴奏 SIR、missing、added 7/8；hf_less 6/8（T05 12.32 vs 11.94 略差，T04 没有齿音帧）。
- [observed] 我们的数值和上游 50 首结果量级一致（p-v5 uSDR 10.27 vs 10.90、missing 2.33 vs 2.57、hf_less 2.87 vs 2.42），8 首子集、6% 重叠、museval 截段，所以只能说「对得上」，不能逐位比较。
- [observed] 注意 `added`：上游说 p-v5 比 p-v4 残留多 0.15 dB；对 nvs-m-v1 而言 p-v5 的残留仍然更少（2.70 → 2.04），只有 T06 一首反过来。
- 逐曲结果见附录 A。

### 3.3 耗时与内存 [observed，沙盒，仅相对参考]

整曲（含整首音频在内存、Python + torch 本身约 230–280 MB）：

| | nvs-m-v1 | nvs-p-v5 |
|---|---:|---:|
| 分离耗时 / 每分钟音频（8 首合计 1,447 s） | 13.9 s | **43.6 s（3.1×）** |
| 进程峰值 RSS（各曲最大） | 859 MB | **1,358 MB** |
| 同曲峰值差（p-v5 − m-v1） | — | +450–530 MB |

单窗（`memwin.py`，只加载 .pte 跑 3 个随机窗，进程起点 RSS 335 MB）：

| | nvs-m-v1 | nvs-p-v5 |
|---|---:|---:|
| 加载后 RSS 增量 | +43 MB | **+460 MB** |
| 跑完 3 窗后 RSS 增量（≈ 模型峰值） | +116 MB | **+629 MB** |
| 每窗耗时（2 线程） | 0.88–0.96 s / 5.92 s 音频 | 6.0–6.3 s / 7.67 s 音频 |

- [observed] 沙盒同时被其他任务占满 CPU（load 6–7），首窗/加载时间受 JuiceFS 冷读影响很大（加载 0.1–88 s 不等），绝对值没意义；两模型交替跑，比值（约 3–5 倍）可参考。
- [observed] nvs-m-v1 单窗 +116 MB 与上游 manifest 的 115 MB 吻合；**nvs-p-v5 单窗 +629 MB，是上游 manifest 315 MB 的两倍**。[inferred] 差异可能来自 Python 运行时把整个 .pte 读进内存（不是 mmap）且 XNNPACK 另外打包一份权重；手机上 NeriPlayer 用的加载方式可能更省。MicMask 接入时必须在真机上实测，并按 600+ MB 做保守门槛，直到测出来为止。
- [inferred] 手机耗时参考上游：一加 15 CPU 单线程 4.2× 实时、小米 14 Pro 2 线程 3.1× 实时；中端机估计 1–2× 实时，3 分钟歌约 1.5–3 分钟。文件变声是离线处理，可以接受，但要有进度和取消。


## 4. 上游 NPU 运行时能否复用

### 4.1 它是什么 [observed]

- 上游 `npu/README.md`：“This uses the ggml Hexagon backend of llama.cpp, **not Qualcomm's QNN runtime**. The network is in net.h and matches the graph in nvs/pooled.py one to one; pre/post-processing runs on the CPU, all matrix multiplies and attention in between go to the NPU. Weights are 16-bit float.” 需要 Android 12+，清单要加 `<uses-native-library android:name="libcdsprpc.so" android:required="false" />`，普通 App 无需 root。
- 拆 `nvs-npu-3-v75.zip`：`libnvsnpu.so`（ELF aarch64，NDK r30，依赖 `libcdsprpc.so`/liblog/libdl/libm/libc，内嵌 ggml + ggml-hexagon 前端）+ `libggml-htp-v75.so`（ELF 32 位 QUALCOMM DSP6，跑在 Hexagon 上）。JNI 导出只有三个：`Java_moe_ouom_neriplayer_core_player_karaoke_engine_NpuVocalNativeBridge_nativeOpen/nativeRun/nativeClose`，签名见上游 `android/bench/stub/.../NpuVocalNativeBridge.java`：`long nativeOpen(String directory, String model, int bins, int frames)`、`boolean nativeRun(long handle, FloatBuffer input, FloatBuffer output)`、`void nativeClose(long)`。输入输出就是 `[4,1024,768]` 谱，STFT 仍在 CPU。
- 覆盖：v73（8 Gen 2）、v75（8 Gen 3，真机验证过 v3）、v79（8 Elite）、v81（8 Elite Gen 5，真机验证）；v73/v75/v79 包还是 `nvs-npu-2` 的旧库。没有 v85，也不支持 8 Gen 1 及更老、7 系、天玑。
- 速度/能耗（上游）：一加 15 NPU 每 7.68 s 窗约 456–514 ms，对 PyTorch 参考 63.6–64.8 dB；小米 14 Pro NPU 9.5× 实时。

### 4.2 能否被 MicMask 复用

- [inferred] **技术上能**，两种做法：
  1. **原样复用上游二进制**：MicMask 里放一个 `moe.ouom.neriplayer.core.player.karaoke.engine.NpuVocalNativeBridge` 同名壳类（上游自己的命令行工具就是这么做的），按芯片代号从 NeriPlayer 发布页按需下载 `nvs-npu-3-vXX.zip`（校验 SHA-256）+ `nvs-p-v5-f16.gguf`（210 MB），`System.load` 后调三个 JNI。工作量小（2–3 天 + 真机），缺点是 App 里出现别人的包名、依赖上游二进制不变、v73/v75/v79 用的是旧库、需要额外 210 MB 权重。
  2. **从 GPL 源码自己编**（`npu/nvs_npu.cpp` + `net.h` + 打过补丁的 llama.cpp `3c7ab9a`），改成 MicMask 的 JNI 包名；需要自行下载并接受 Qualcomm Hexagon SDK 6.7 条款、Docker 构建环境。产物是我们自己的二进制，分发方式仍应按项目规则「不随 APK/仓库/CDN」，App 内按需下载（从哪下需要另定）。
- [inferred] **许可上**：`libnvsnpu.so` = 上游 GPL-3.0 代码（`nvs_npu.cpp`/`net.h`）+ llama.cpp/ggml（MIT），与 MicMask 的 GPL-3.0 兼容；`libggml-htp-vXX.so` = MIT 代码 + Hexagon SDK 编译器产物（可能静态链接 SDK 运行时片段），上游说 “the SDK tools are subject to Qualcomm's terms”，SDK 对编译产物再分发的条款我没核实。按 MicMask 规则（QNN 库不随 APK/仓库/CDN 分发）同样处理：**只让 App 从上游发布页直接下载或让用户导入，不进 APK、不进仓库、不放我们的 CDN**。gguf 权重同 §1.4。
- [inferred] **和我们已有的 QNN EP 路径对比**：

| | 上游 ggml Hexagon 运行时 | 我们的 ORT QNN EP |
|---|---|---|
| 是否需要 ONNX 模板 | 否（直接吃 gguf） | **是**（nvs-p-v5 还没有） |
| 额外下载 | 2.1 MB 运行时 + 210 MB gguf | QnnPack（已有）+ 权重（gguf 210 MB 或 pte 109 MB 视模板而定） |
| 已验证 | 上游真机 v75/v81，~64 dB | 我们的 nvs-m-v1 QNN 也还没真机 |
| 芯片 | v73–v81 | 理论上 QNN 支持的都行（含 8 Gen 1/7 系部分），实际看 HTP 版本 |
| 维护 | 依赖上游二进制/包名 | 自己控制 |

- **天玑**：上游没有任何天玑 NPU 路径；我们只能走 `VocalSepTflite`（需要先做 ONNX 模板并补算子，见 §2.3），或天玑一律 CPU（ExecuTorch）。[inferred] 建议天玑先 CPU。

## 5. 接入成本与建议

### 5.1 推荐方案：先做「CPU 高质量档（ExecuTorch 跑原版 .pte）」[inferred]

| 分项 | 估计 |
|---|---|
| `VocalSep` 参数化（STFT 2048/441/1024/768、窗长、重叠 4–6%、模型描述表），Kotlin 单测对上游 `Separator` 参考整曲 SNR ≥ 60 dB | 1–1.5 天 |
| ExecuTorch 接入：二选一 —— (a) 依赖 `org.pytorch:executorch-android:1.5.1`（AAR 7.6 MB，arm64 `libexecutorch.so` 约 9 MB 未压缩，APK 约 +4–5 MB）；(b) APK 只带 Java 层，native 库像 QnnPack 一样按需下载（可直接用上游 `nvs-runtime-executorch-1.5.1-arm64-v8a.zip` 3.7 MB，内容是 Maven 原版，JNI 与同版本 Java 层匹配） | 1–2 天 |
| `VocalSepStore` 第二个模型：文件名/大小/SHA（109,215,552 / `a2237ef7…`）、仓库 hashes.json 条目、导入、NOTICE/许可文本、删除 | 1 天 |
| `VocalSepRun` 分档：模型选择、ExecuTorch 会话生命周期（加载一次、逐窗 execute、及时释放）、内存门槛与 OOM 兜底回落标准档、进度与取消 | 1–1.5 天 |
| 界面与文案、i18n、许可与致谢页 | 0.5–1 天 |
| 真机验证（至少 1 台 8 GB、1 台 12 GB、1 台天玑） | 1–2 天 |
| **合计** | **约 6–9 人日** |

### 5.2 NPU（可选、后做）[inferred]

| 方案 | 估计 | 备注 |
|---|---|---|
| 复用上游 ggml Hexagon 二进制（同名壳类 + 按芯片下载 + gguf） | 2–3 天 + 真机 | 最快拿到骁龙 NPU；仅 v73–v81 |
| ONNX 模板（PooledDeploy→ONNX，F16 外部数据指向 gguf）+ 对齐验证 | 3–4 天 | QNN EP 与天玑的前置 |
| 接到现有 QNN EP（折叠、上下文缓存、首次 SNR 自检） | 2–3 天 + 真机 | 大图编译时间/内存未知 |
| 天玑 tflite：补 Sigmoid/Tanh/Pad/Rsqrt/Cast，规模放大后的写图与编译 | 4–6 天 + 真机 | 编译器能否收下未知，风险最高 |

### 5.3 体积与内存 [observed + inferred]

- APK：方案 (b) 几乎不变（只多 Java 封装）；方案 (a) 约 +4–5 MB。
- 用户下载：高质量档 CPU 109.2 MB（+ 运行时 3.7 MB，若走 (b)）；NPU 再 +210.4 MB + 2.1 MB。
- 内存：上游 manifest 给 315 MB（CPU）/ 340 MB（NPU）；上游官网建议极致档「12 GB 内存以上的旗舰机」。沙盒实测（§3.3）：单窗模型本身 +629 MB（上游标称 315 MB），整曲管线比 nvs-m-v1 峰值多 0.45–0.53 GB。[inferred] 手机上再加整首音频缓冲（立体声 float，3 分钟约 63 MB，人声+伴奏输出再各一份），高质量档峰值按 0.6–0.9 GB 估；8 GB 机器在文件变声场景（前台、无实时音频）一般可承受，6 GB 及以下风险高。

### 5.4 界面分档建议（不写代码）[inferred]

- 「分离人声和伴奏」下加一个「质量」选择：**标准（约 27 MB，快）** / **高质量（约 110 MB，慢 3–4 倍，需要较大内存）**。默认标准。
- 高质量只在 `ActivityManager.MemoryInfo.totalMem` ≥ 8 GB 时可选，≥ 12 GB 时不加提示，8–12 GB 显示一句「可能较慢、占用内存较多」；不满足时显示灰色并说明原因。
- 下载按档分开，各自显示大小、来源与许可（非商用、CC BY-NC-SA 4.0、上游作者），删除也分开。
- 高质量运行中 OOM 或 ExecuTorch 初始化失败：自动回落标准档并告知一次。
- 「分离用 NPU」开关对高质量档：先灰显「高质量档暂不支持 NPU」，等 §5.2 做完再开。
- 文案不出现角色/真人名，不出现广告字样。

### 5.5 是否值得做 [inferred]

值得，作为可选档：沙盒里 nvs-p-v5 相对 nvs-m-v1 的人声/伴奏 SDR、残留和齿音都有明显改善（§3），对文件变声（先分离、变声、再与伴奏混回）最直接的收益是伴奏里人声残留更少、变声后的人声更干净。代价是 4 倍下载、约 3–4 倍 CPU 时间、更高内存，以及第二个非商用权重带来的许可说明负担。实时变声不适用（窗长 7.7 s）。


## 6. 未验证项

- **未上真机**：手机上的耗时、峰值内存（尤其上游标称 315 MB 与沙盒 629 MB 的差距）、发热、ExecuTorch 在 MicMask 进程里与 ORT 共存、低内存机型行为，全部未测。
- 上游 NPU 运行时（ggml Hexagon）未在任何设备上运行；同名壳类复用、`libcdsprpc.so` 在 MicMask 进程里可否打开，未验证。v73/v79 上游自己也没真机验证。
- `nvs-p-v5-f16.gguf` 只读了文件头（前 4 MB），没整份下载；「ONNX 模板 + gguf 外部数据」逐张量对齐未验证。
- 没有做 nvs-p-v5 的 ONNX 导出，所以 QNN EP / 天玑 tflite 的可行性都是按算子清单推断。
- 测试集只有 8 首（其中 2 首人声极少），museval 只算 30–90 s 段；重叠用 6%（上游 Ultra 评测 4%）。补充指标「人声 4–10 kHz 欠缺」结果噪声大。
- Hexagon SDK 对编译产物再分发的条款没核实；「非商用」与 App 赞助/推广机制的关系是我的判断，不是法律意见。
- 沙盒 CPU 被其他任务占用，耗时只能作两模型的相对比较。

## 7. 复现

- 脚本：`tools/vocalsep_eval/`（`sep.py`、`metrics.py`、`pte_ops.py`、`gguf_head.py`、`memwin.py`、`summarize.py`、`run_all.sh`，说明见其 README）。不含任何模型、权重、音频。
- 依赖：neri-vocal-separation 源码（`f957f88fba3b3e789ac2c6dadb175dfec78dadcb`，`NVS_SRC` 指向它），Python 3.12，torch 2.16.0+cpu，executorch 1.5.1，museval 0.4.1，soundfile 0.14.0。
- 模型：NeriPlayer `vocal-separation-v4` 发布页（SHA-256 见 §1.1）。音频：MUSDB18-HQ 测试集。

## 附录 A：逐曲结果 [observed]

| 曲目 | 模型 | usdr_v | usdr_a | museval_sdr_v | museval_sdr_a | museval_sir_a | missing | added | hf_less | voc_4_10k_loss |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| T01 | nvs-m-v1 | 9.87 | 13.94 | 9.15 | 15.18 | 25.96 | 3.53 | 2.84 | 8.78 | 6.72 |
| T01 | nvs-p-v5 | 15.61 | 19.68 | 16.15 | 20.62 | 36.22 | 2.29 | 1.49 | 2.07 | 4.06 |
| T02 | nvs-m-v1 | 6.83 | 18.03 | 6.74 | 16.46 | 23.48 | 4.92 | 1.93 | 5.37 | 6.43 |
| T02 | nvs-p-v5 | 8.50 | 19.71 | 8.26 | 17.74 | 28.81 | 2.60 | 1.63 | 1.52 | 10.12 |
| T03 | nvs-m-v1 | 10.98 | 10.73 | 11.92 | 13.27 | 22.64 | 5.72 | 4.34 | 11.06 | 0.88 |
| T03 | nvs-p-v5 | 17.68 | 17.43 | 14.97 | 17.54 | 30.44 | 3.47 | 2.45 | 2.90 | 0.88 |
| T04 | nvs-m-v1 | 0.00 | 25.79 | -0.03 | 59.86 | 44.28 | 0.49 | 1.83 | -0.00 | 53.87 |
| T04 | nvs-p-v5 | 0.10 | 25.89 | 0.00 | 59.89 | 44.28 | 0.50 | 1.81 | -0.00 | 70.04 |
| T05 | nvs-m-v1 | 3.68 | 20.74 | -0.00 | 29.55 | 27.27 | 3.11 | 1.86 | 11.94 | 28.58 |
| T05 | nvs-p-v5 | 4.30 | 21.36 | 0.00 | 29.76 | 27.30 | 2.97 | 1.54 | 12.32 | 19.41 |
| T06 | nvs-m-v1 | 9.29 | 20.83 | 8.33 | 21.19 | 33.11 | 4.02 | 2.86 | 5.01 | 4.13 |
| T06 | nvs-p-v5 | 12.91 | 24.45 | 12.80 | 25.63 | 42.59 | 2.30 | 4.50 | 1.36 | 2.50 |
| T07 | nvs-m-v1 | 9.33 | 11.83 | 9.88 | 14.11 | 23.59 | 4.90 | 3.56 | 5.60 | 2.52 |
| T07 | nvs-p-v5 | 13.04 | 15.54 | 12.91 | 17.34 | 30.89 | 2.74 | 1.82 | 1.74 | 2.58 |
| T08 | nvs-m-v1 | 5.96 | 15.46 | 6.32 | 16.83 | 26.09 | 2.99 | 2.40 | 3.46 | 1.63 |
| T08 | nvs-p-v5 | 10.04 | 19.54 | 11.51 | 22.61 | 33.33 | 1.74 | 1.10 | 1.07 | 0.99 |
