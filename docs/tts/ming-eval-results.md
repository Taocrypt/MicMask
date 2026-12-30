# Ming-3.0-tts-0.5B 离线后端：评估结果与移出主线说明

2026-12-30 起 Ming 从 MicMask 主线移除（用户决定「把 ming 拆出来暂时就不上主线了」），实验性离线后端改由 M5-TTS 50M Lite 承担。
这里保留关键测试数据，以后要恢复或重新评估时不用重跑。

## 代码在哪
- 备份分支 **`archive/tts-ming`**（= feat/tts-gptstream `b2ee377`，已推送到 origin 作备份）：完整的 Ming 后端
  （`core/MingEngine.kt`、`MingBatchGraph.kt`、`QwenTokenizer.kt`（含 `MingPrompt`）、`OnnxDequant.kt`、`app/…/MingAssetStore.kt`、
  `MingVoices.kt`、`MingNpu.kt`、`MingBench.kt`、`TtsBackendsMore.kt` 里的 `MingBackend`、TTS 页 Ming 卡片、bench 的 ming / ming_npu / ming_clone、
  `tools/ming_*.py`、debug 资产 `ming_bench/`、core 测试 `Ming*Test` / `QwenTokenizerTest` / `OnnxDequantTest`）。
- 主线保留：`core/OnnxRawTensor.kt`（M5 也用，`MmapEmbedding` 换成了 `QInt8Rows`）、参考音频 `app/src/debug/assets/tts_bench/lingguang.wav`
  （原 `ming_bench/lingguang.wav`，M5 内置音色与基准也用它）、`TtsText.kt` 的数字规范化（思路参考 Ming 的 TalkerTN，MIT）。
- 旧配置：存的 `ttsBackend=ming` 读出来改为 `gsv`（`TtsHub.migratePrefs`），`ttsMingVoice` / `ttsMingNpu` 删掉；
  手机上已下载的 Ming 模型（<外部私有目录>/ming，约 1.04 GB + 建音色约 0.5 GB）不自动删，TTS 页「M5 离线模型」卡片里有「删除旧版 Ming 模型」。

## 模型
- 导出：KuroiSenko/ming-3.0-tts-0.5b-onnx @761bd0dc（MIT）；上游权重 inclusionAI/Ming-3.0-tts-0.5B（MIT）。
- 结构：Qwen2 0.5B 主干（llm_decode，8 位 MatMulNBits）+ flow_head（10 步 Euler CFM）+ aggregator + vocoder（44.1 kHz，每帧 80 ms）；
  只加载 llm_decode（不加载 llm_prefill，避免两份预打包权重）；token_embedding 直接 mmap。下载约 1.04 GB，建音色另需约 0.5 GB。

## 沙盒（Neoverse-V2 2 核，ORT 1.29 CPU）
- RTF（生成）2.21–2.45，AR 约 131 ms/帧（flow 约 87、decode 约 31、aggregator 约 14）。
- 峰值：prefill + decode 两会话 1.6 GiB；只用 decode 逐 token 预填 + 嵌入 mmap + 缓存音色 → 836 MiB。
- 质量：paraformer-zh-small ASR 两句全对；CAM++ 音色相似度 0.80–0.81（无关说话人 0.04）。「笔尖在纸上沙沙作响」10 个种子约 4 个误读（采样波动）。
- 批量预填（MingBatchGraph，快约 4 倍）实现但默认关：10 种子 A/B 中长句 CER 3.8% → 9.2%。

## 真机基准（bench 包，语料 zh-short 23 字 / zh-long 159 字 / en-short，1 预热 + 3 次中位数，4 线程，种子 1895，音色 = 端上用 lingguang.wav 建的 bench_lingguang）
| 构建 / 设备 | RTF（zh-short / zh-long / en-short） | 首块 | 峰值 VmHWM | 其他 |
|---|---|---|---|---|
| 9d01555，PLC110（天玑 9400+，LWWZH） | 2.00 / 1.78 / 2.22 | 8.79 / 11.14 / 6.92 s（首块 = 整句） | 2119 MiB | 每段临时开 token_embedding 会话是峰值主因 |
| 59ad210，PLC110 | 1.62 / 1.61 / 1.73 | 1.63 / 1.98 / 1.68 s（vocoder 因果流式） | 1680 MiB | 加载 5502 ms；建音色 4507 ms / 1146 MiB，说话人向量与 Python **cos 0.9942**；线程 1–8 中 4 线程最快；性能模式 + 背夹 RTF 1.50 / 1.39 / 1.51 |
| adb71eb，V2329A（用户手机） | 2.03–2.51（有温控） | — | 1392 MiB | |
- 同机 GSV（PLC110 凉态，4 线程）：RTF 1.07 / 1.03，首块 5.05 / 7.30 s（当时整段合成），峰值 2735 MiB。GSV 吞吐快约三成；Ming 首块快 3–4 倍、峰值低约 1 GiB。
- 沙盒 ASR（单种子）：Ming CER 5.5% / 4.8%（长 / 短），GSV 6.2% / 9.5%。

## 长句后段发虚（2026-12-30）
- 同音色 bench_lingguang、同种子 1895 的 ming_zh-long，V2329A（adb71eb）与 PLC110（9d01555 / 59ad210）录音把整句等分 6 段，
  每段响度与 >4 kHz 能量比几乎相同：前 5 段约 0.4–0.5，**末段升到 0.67**；两台设备一致 → 模型自身特性，不是设备或构建问题。整体比 GSV 轻约 10 dB。
- 用户对听确认「确实也会虚」。

## 用户结论与为什么不上主线
- 2026-12-28 试听：GSV 情感更丰富、底噪更小；Ming 机械感不明显但有「AI 味」→ 听感门槛未达，GSV 继续做主后端，Ming 降为「实验性、仅旗舰」。
- 2026-12-30：长句后段发虚（模型特性，改不了）+ 更重（下载 1.04 GB + 0.5 GB，峰值 1.4–1.7 GiB，温控下 RTF 2.0–2.5）。
  同类的 M5 Lite 沙盒快约 1.7 倍、峰值约 0.93 GiB、下载 370 MB，且能段内流式 → 用 M5 Lite 代替 Ming 作实验性离线后端。
- 音色还原 Ming 明显更好（CAM++ 0.8 vs M5 约 0.5）；以后如果要「高保真克隆」档，可以从 `archive/tts-ming` 恢复。
