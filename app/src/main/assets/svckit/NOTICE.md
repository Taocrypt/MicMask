# svckit — so-vits-svc 4.1 synthesizer templates (AGPL-3.0)

`svckit.zip` in this directory holds graph-only ONNX templates of the so-vits-svc 4.1 synthesizer (`<key>.onnx`),
their weight recipes (`<key>.plan`) and a manifest (`svckit.json`). MicMask uses them on the phone to turn a
so-vits-svc `G_xxx.pth` plus its training `config.json` into an ONNX model (file voice changing, "SVC model").

## Source

- Project: so-vits-svc — https://github.com/svc-develop-team/so-vits-svc
- Branch / commit: `4.1-Stable`, `730930d337d171479eadf305f96cbed4bb393e77` (2023-10-03)
- License: GNU Affero General Public License v3.0 (full text: `LICENSE-AGPL-3.0.txt` in this directory)
- Code traced: `onnxexport/model_onnx_speaker_mix.py` (SynthesizerTrn), `modules/`, `vdecoder/hifigan/`, `configs_template/config_template.json`

## What was changed

- Generated on 2026-12-21 by `tools/svc_template/make_svckit.py` (AGPL-3.0) in the MicMask repository, which imports a
  separate clone of so-vits-svc 4.1-Stable; no so-vits-svc Python code is copied into MicMask.
- Each template is traced with **random weights** in the same way as the official `onnx_export.py`
  (opset 16, same inputs / outputs / dynamic axes, `dec.OnnxExport()`, `export_chara_mix` for multi-speaker models),
  with these differences:
  - weight norm is removed before tracing (`weight_g` / `weight_v` folded into `weight`);
  - for multi-speaker templates `speaker_map` is registered as a buffer so it becomes an initializer, and the `sid`
    speaker dimension is made symbolic (`S`);
  - **every weight initializer is stripped** after tracing, intermediate `value_info` is removed, and a `micmask`
    metadata entry is added. The `.plan` files list how each stripped initializer is computed from a `.pth`.
- Covered configurations: `preprocess_flist_config.py --speech_encoder vec768l12` and `--speech_encoder vec256l9`
  defaults (44.1 kHz, hop 512), with and without `--vol_aug` (volume embedding), single speaker and multi-speaker
  (CharaMix). The vec256l9 templates without volume embedding also cover so-vits-svc 4.0 default configs
  (ssl_dim = gin_channels = 256; same state_dict keys and shapes, loaded as vec256l9 as the 4.1 README describes).
  The vec256l9 templates were added on 2026-12-22 (`--reuse` kept the four vec768l12 templates byte-identical).

## License of the combination

MicMask itself is GPL-3.0. The templates in `svckit.zip` and `tools/svc_template/` remain under AGPL-3.0;
section 13 of both GPL-3.0 and AGPL-3.0 permits combining them into one work and conveying it, with each part
keeping its own license. The corresponding source of the templates is `tools/svc_template/make_svckit.py` together
with the so-vits-svc commit named above.

---

# svckit 说明（中文）

本目录的 `svckit.zip` 是 so-vits-svc 4.1 合成器的「只有图、没有权重」的 ONNX 模板、权重配方和清单，MicMask 在手机上
用它把 so-vits-svc 的 `G_xxx.pth` + 训练用 `config.json` 转成 ONNX（文件变声「SVC 模型」）。

- 来源：so-vits-svc（https://github.com/svc-develop-team/so-vits-svc），分支 4.1-Stable，提交 `730930d337d171479eadf305f96cbed4bb393e77`，AGPL-3.0（全文见同目录 `LICENSE-AGPL-3.0.txt`）。
- 修改：2026-12-21 由本仓库 `tools/svc_template/make_svckit.py`（AGPL-3.0，运行时 import 用户自己 clone 的 so-vits-svc，不复制其代码）
  用随机权重按官方 `onnx_export.py` 的方式导出；导出前去掉 weight norm，导出后**剥离全部权重**，去掉中间形状信息，
  多说话人模板把 speaker_map 改成初始化器、sid 的说话人维改成符号维；配方写明每个被剥离的初始化器如何从 .pth 算出。
- 协议：MicMask 本体 GPL-3.0；模板部分仍按 AGPL-3.0。GPL-3.0 与 AGPL-3.0 第 13 条允许二者合成一个作品分发。
