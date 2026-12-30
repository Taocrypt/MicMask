# MicMask TTS 基准测试包说明（issue #40）

这个包用来在真机上一次测完 GPT-SoVITS（现有 TTS，整段解码；段内流式 2026-12-30 起已移除）和 M5-TTS 50M Lite（实验后端），口径和 #40 里 Qwen3-TTS 那组对齐：
每条语料 1 次 warmup（丢弃）+ 3 次测量取中位数，固定 seed，ONNX Runtime 1.29 CPU EP，intra-op 线程默认 4，ALL_OPT。
语料：zh-short（23 字）、zh-long（159 字）、en-short（M5 才测）。
（Ming-3.0-tts 已于 2026-12-30 移出主线，之前的真机数据见 `docs/tts/ming-eval-results.md`。）

## 1. 安装
- 安装 `MicMask-TTS-bench-*.apk`。包名是 `com.taocrypt.micmask.bench`，桌面名「MicMask 基准」，和官方 MicMask 可以同时装，互不影响。
- 首次打开按引导走完即可，不需要开无障碍、Shizuku 或麦克风权限，只用「文字转语音」页。

## 2. 下载模型（都在 App 里点，建议连 Wi-Fi）
进入「文字转语音」页：
1. GPT-SoVITS：页面上方提示下载 TTS 模型，点下载（约 615 MB）。INT8 声码器对照项要在「模型管理 → 导入模型」导入可选的 `gsv-vits-int8-model.zip`（约 140 MB，vits_int8.onnx），没有就自动跳过。以前导入过的 `vits_stream.onnx` 不会再被用到。
2. 「合成引擎」切到「M5（实验）」，在下方「M5 离线模型（实验）」卡片点下载（约 353 MB）；或者「导入模型」导入 `micmask-m5-lite-model.zip`。
3. 可选：出现「M5 音色」卡片后点「下载建音色模型」（官方 codec_encoder，约 182 MB），基准会多测一次端上建音色。
4. 合成引擎可以切回 GPT-SoVITS，不影响基准。

模型来源：GPT-SoVITS 用 MicMask 现有的模型仓库；M5 用 watertang/M5-TTS-50M-ONNX-iOS-Lite（revision 0718f4d8，Apache-2.0，ASLP-lab/M5-TTS-50M-ONNX 的 INT8 版）。

## 3. 跑基准
1. 建议：充电器拔掉、关掉省电模式、电量 50% 以上、其他 App 都关掉。
2. 「文字转语音」页最上面有「基准模式」卡片，线程数默认 4。
3. 点「开始基准」。依次跑：
   - GPT-SoVITS（只测中文）：
     - `gsv`：逐段串行、fp32 声码器（对照）；zh-short、zh-long
     - `gsv_pipe_44`：上一版（f966502）的默认——段间并行、AR 和 SoVITS 各用「线程数」个线程；只测 zh-long
     - `gsv_pipe`：现在的默认——段间并行（下一段的 AR 和这一段的 SoVITS 同时算，输出逐位相同），8 核机 AR 2 线程 + SoVITS 4 线程（不占小核），首句短段之后的长段在逗号处再切到 ≤20 字，起播等待按测到的速度推算（上限 6–10 秒）；zh-short、zh-long
     - `gsv_pipe_nospin`：同上但关掉 ONNX Runtime 线程自旋；只测 zh-long
     - `gsv_pipe_int8`：同 `gsv_pipe`，声码器用 INT8 版（导入了 INT8 包才跑）；zh-short、zh-long
     - `gsv_int8`：逐段串行 + INT8 声码器，只测 zh-short（看声码器本身快多少）
   - m5：内置音色，codec 单独线程与生成并行，zh-short、zh-long、en-short
   - m5_serial：同上但 codec 与生成在同一线程，zh-short、zh-long（看并行在这台机上有没有用）
   - M5 建音色：装了编码器时用 lingguang.wav 在端上建一次音色，记耗时、峰值、与内置码的一致率
4. 全程大约 20–40 分钟，屏幕会保持常亮，请不要切后台或锁屏。

## 4. 发回什么
点「打包分享结果」，会生成一个 zip（`micmask-tts-bench-<机型>-<时间>.zip`）。里面有：
- `bench.json`：机型 / SoC / SDK / ORT 版本、线程数；每个后端的冷加载耗时、峰值 VmHWM；每条语料的中位数（总合成时间、RTF、首块、
  first_playable_ms、断粮次数 / 时长、音频时长、帧数、ms/帧、各阶段耗时）以及 4 次（含 warmup）的原始数据；每次测量前后的 thermal / 电量；M5 建音色结果
- 每条语料一条 WAV（3 次里耗时居中那次）
- `logs.zip`：App 日志和 logcat

## 5. 指标口径
- 总合成时间：从开始合成到整段音频出来，不含模型加载（加载单独记在 load_ms，是冷启动那次）。
- 首块 / first_playable_ms：第一块 PCM 交给播放器的时间。M5 段内流式（先攒 4 帧 = 0.32 s 音频，之后每 4 帧一块）；GSV 整段模式是首句短段完成的时间。
- stall_count / stall_ms：按「第一块一到就开始播」模拟，播放中断粮的次数与总时长（RTF > 1 时会有）；hold_start_ms / hold_stall_count / hold_stall_ms 是按 App 的起播等待提示开播时的开播时刻和断粮（GSV 起播等待；M5 自适应预缓冲）。
- 各阶段：GSV 为 G2P / BERT / encoder / prefill / AR / vits（日志里每段还有一行「段 k/n：… AR … ms/帧、SoVITS … ms/帧」；段间并行时 AR 和 vits 重叠，加起来会超过总时间；vits_wait = SoVITS 那边等 AR 的时间）；M5 为 tokenize / embed / prefill / AR（= backbone + depth）/ backbone / depth / codec / drain（并行时 AR 结束后等 codec 的时间）。
- ms/帧：AR 总耗时 ÷ 帧数。GSV 一帧约 40 ms 音频（25 Hz 语义 token），M5 一帧 80 ms 音频。
- 峰值 VmHWM：每个后端开始前清零一次（写 /proc/self/clear_refs），所以是各后端自己的峰值。

## 6. 已知情况
- M5 只在沙盒（JVM 桌面 ORT 1.29）跑通、与 Python 参照逐码对拍，还没在真机上跑过；中途报错直接把 zip 发回来。
- M5 音色还原比 GPT-SoVITS 弱（CAM++ 约 0.5），定位是轻量、首块快的实验后端。
