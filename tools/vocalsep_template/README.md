# 人声分离 ONNX 模板（GPL-3.0）

`app/src/main/assets/vocalsep/nvs-m-v1.onnx` 的生成脚本。模板只有计算图，不含训练权重；226 个权重张量用 ONNX 外部数据按偏移指向原版
`nvs-m-v1.pte`（NeriPlayer 作者 cwuom 发布，仅限非商用，不在本仓库）。App 运行时把模板和用户下载或导入的 .pte 放在同一目录，由 ONNX Runtime 直接读。

模型代码来自 [cwuom/neri-vocal-separation](https://github.com/cwuom/neri-vocal-separation)（GPL-3.0），2026-12-22 用的提交 `f957f88fba3b3e789ac2c6dadb175dfec78dadcb`。
本目录脚本同样按 GPL-3.0 分发。

## 步骤（2026-12-22 沙箱，aarch64，Python 3.12，torch 2.14.1+cpu，executorch 1.5.1，onnx 1.24.0，onnxruntime 1.32.0）

1. 取 neri-vocal-separation 源码，下载 nvs-m-v1.pte（26,636,672 字节，sha256 ec4d847f…9a28e756）。
2. `python xnn_json.py nvs-m-v1.pte out/`：取出 .pte 里的 XNNPACK 委托图，用 executorch 自带的 flatc 转成 `out/graph.json`。
3. `python pte2onnx.py <nvs 源码目录> nvs-m-v1.pte out/graph.json /tmp/full.onnx <任意 44.1 kHz 立体声 wav> nvs-m-v1.onnx`：
   按 .pte 的常量顺序把权重装回 `nvs/model.py`（标准档 M，`attn_norm="ln_manual"`），和 .pte 比对（SNR 约 127 dB），再导出模板。
   `/tmp/full.onnx` 含权重，只用于本机核对，**不要入库、不要分发**。
4. 核对：`python ref_sep.py <nvs 源码目录> <放模板和 .pte 的目录> <wav> <输出目录>`，得到 ExecuTorch 参考人声 `v_et.f32`；
   再跑 `MICMASK_VOCALSEP_REF=<输出目录> gradle :core:test --tests micmask.core.VocalSepTest`，Kotlin 前后处理 + ORT 模板的整首人声应和参考 SNR ≥ 60 dB。

生成结果：模板 1,056,969 字节，sha256 `6138cfd9ea92a829b7984e62326e63712adbaca96f9a09aefa8e5740854e79de`。
