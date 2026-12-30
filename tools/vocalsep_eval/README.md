# 人声分离模型对比脚本（GPL-3.0）

评估 NeriPlayer 的 `nvs-m-v1`（MicMask 现用）与 `nvs-p-v5`（Ultra）用。报告：`docs/notes/vocalsep-nvs-p-v5-eval-2026-12-27.md`。

**本目录不含、也不要提交任何模型、权重、音频。** 模型从 NeriPlayer 发布页 `vocal-separation-v4` 自行下载（非商用：nvs-m-v1 仅限非商用，nvs-p-v5 为 CC BY-NC-SA 4.0）；
测试音频用 MUSDB18-HQ 测试集（仅限非商用、教育用途，自行获取）。

| 脚本 | 作用 |
|---|---|
| `sep.py` | 用上游 `nvs.separator.Separator`（与手机同一流程：每窗响度归一 → STFT → .pte → iSTFT → 交叉淡化）分离，打印耗时与峰值 RSS |
| `metrics.py` | uSDR（人声/伴奏）、museval BSS-eval v4（30–90 s 段）、上游 Clean() 的 missing/added、上游齿音 hf_less（6–16 kHz）、补充的人声 4–10 kHz 欠缺 |
| `pte_ops.py` | 读 .pte 结构：委托数、XNN 节点类型、数据类型（不导出权重） |
| `gguf_head.py` | 只读 GGUF 文件头（元数据 + 张量目录），可只下前几 MB |
| `memwin.py` | 只加载 .pte 跑 N 个随机窗，看加载/推理后的 RSS 与每窗耗时 |
| `summarize.py` | 汇总 `run.log` 与 `metrics.jsonl` 成 Markdown 表 |
| `run_all.sh` | 串起来跑 |

环境（2026-12-27 沙盒）：aarch64，Python 3.12，torch 2.16.0+cpu，executorch 1.5.1，museval 0.4.1，soundfile 0.14.0；`NVS_SRC=<neri-vocal-separation 源码目录>`（提交 `f957f88fba3b3e789ac2c6dadb175dfec78dadcb`）。
