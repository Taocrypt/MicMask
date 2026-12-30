#!/usr/bin/env python3
# MicMask：GPT-SoVITS 声码器 vits.onnx → INT8 版 vits_int8.onnx（可选包 gsv-vits-int8-model.zip，2026-12-30）。
#
# 量化方案照 bailu-dev/gpt-sovits-onnx-rs（MIT，commit 856e1d1）scripts/optimize_aio.py 的 quantize_mobile_vits：
#   只量化 HiFiGAN 生成器 /dec/resblocks.0–8 的 Conv（54 个），静态 QDQ，权重 INT8 按通道、激活 UInt8。
# MicMask 的 vits.onnx 权重按 fp16 存 + Cast：先把初始化器上的 Cast 折成 fp32 再量化，量化后没动的大权重重新按 fp16 + Cast 存。
# 输入输出与 vits.onnx 完全相同，App 直接代替 vits.onnx 加载（TtsEngine.VITS_INT8）。
#
# 用法：python3 tools/gsv_vits_int8.py <vits.onnx> <vits_int8.onnx> --cal <codes.npz>... --ref <ref_x.refbin>...
#   codes.npz：一段文本的 GSV 中间结果，含 sem（语义 token，int）与 phones（text_seq，int），由桌面 GSV 管线导出；
#   每个 npz 从头起每 40 个 token 取一段（最多 3 段）做校准，参考特征轮流用 --ref 给的 refbin。
#   依赖：onnx、onnxruntime（≥1.17，带 quantization）、numpy。
# 沙盒结果（2 核 aarch64，ORT 1.29，2 线程）：快 2.16–2.19×，与 fp32 的 log-mel 谱距离 1.97–2.12 dB < fp32 换噪声种子的差异 3.33–3.43 dB。
# 全部 90 个残差块卷积都量化会更快（2.7–2.9×），但谱距离 3.6–4.1 dB 超过种子差异，所以只量化 0–8。
import argparse, gc, os, struct, sys, tempfile
import numpy as np
import onnx
from onnx import numpy_helper, helper, TensorProto


def load_refbin(path):
    b = open(path, "rb").read()
    n_ssl, n_prompt, n_refer, _n_phone = struct.unpack("<4i", b[8:24]); o = 24
    def take(n):
        nonlocal o
        a = np.frombuffer(b, dtype="<f4", count=n, offset=o); o += n * 4; return a
    take(n_ssl * 768); sv = take(20480).copy(); take(n_prompt)
    refer = take(n_refer * 1025).reshape(1, 1025, n_refer).copy()
    return sv, refer


def fold_casts(src, dst):
    m = onnx.load(src)
    inits = {t.name: t for t in m.graph.initializer}
    keep = []
    for node in m.graph.node:
        if node.op_type == "Cast" and node.input[0] in inits:
            m.graph.initializer.append(numpy_helper.from_array(numpy_helper.to_array(inits[node.input[0]]).astype(np.float32), node.output[0]))
        else:
            keep.append(node)
    del m.graph.node[:]; m.graph.node.extend(keep)
    used = {i for nd in m.graph.node for i in nd.input}
    live = [t for t in m.graph.initializer if t.name in used]
    del m.graph.initializer[:]; m.graph.initializer.extend(live)
    onnx.save(m, dst)
    convs = [n.name for n in m.graph.node if n.op_type == "Conv" and any(f"/dec/resblocks.{i}/" in n.name for i in range(9))]
    return convs


def restore_fp16(src, dst):
    m = onnx.load(src)
    dq = {i for n in m.graph.node if n.op_type in ("DequantizeLinear", "QuantizeLinear") for i in n.input}
    inits, casts = [], []
    for k, t in enumerate(list(m.graph.initializer)):
        if t.data_type == TensorProto.FLOAT and t.name not in dq and np.prod(t.dims) >= 1024:
            h = numpy_helper.from_array(numpy_helper.to_array(t).astype(np.float16), t.name + "__f16")
            inits.append(h); casts.append(helper.make_node("Cast", [h.name], [t.name], to=TensorProto.FLOAT, name=f"f16cast_{k}"))
        else:
            inits.append(t)
    del m.graph.initializer[:]; m.graph.initializer.extend(inits)
    nodes = list(m.graph.node); del m.graph.node[:]; m.graph.node.extend(casts + nodes)
    m.producer_name = "micmask-gsv-vits-int8"
    onnx.save(m, dst)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src"); ap.add_argument("dst")
    ap.add_argument("--cal", nargs="+", required=True); ap.add_argument("--ref", nargs="+", required=True)
    a = ap.parse_args()
    from onnxruntime.quantization import CalibrationDataReader, QuantFormat, QuantType, quantize_static
    refs = [load_refbin(r) for r in a.ref]
    feeds = []
    for ci, p in enumerate(a.cal):
        d = np.load(p); sem = d["sem"].astype(np.int64); ph = d["phones"].astype(np.int64)
        for s in range(0, min(len(sem), 120), 40):
            c = sem[s:s + 40]
            if len(c) < 16: break
            sv, refer = refs[len(feeds) % len(refs)]
            feeds.append({"codes": c.reshape(1, 1, -1), "text_seq": ph[None], "refer": refer, "sv_emb": sv[None],
                          "noise": (np.random.RandomState(len(feeds) + 1).randn(1, 192, 2 * len(c)) * 0.5).astype(np.float32)})

    class Cal(CalibrationDataReader):
        def __init__(self): self.it = iter(feeds)
        def get_next(self): return next(self.it, None)

    with tempfile.TemporaryDirectory() as td:
        folded = os.path.join(td, "f32.onnx"); raw = os.path.join(td, "q8raw.onnx")
        convs = fold_casts(a.src, folded); gc.collect()
        print(f"{len(convs)} convs, {len(feeds)} calibration samples", flush=True)
        quantize_static(folded, raw, Cal(), quant_format=QuantFormat.QDQ, activation_type=QuantType.QUInt8, weight_type=QuantType.QInt8,
                        op_types_to_quantize=["Conv"], nodes_to_quantize=convs, per_channel=True,
                        calibration_providers=["CPUExecutionProvider"], extra_options={"CalibMaxIntermediateOutputs": 3})
        restore_fp16(raw, a.dst)
    print(a.dst, os.path.getsize(a.dst), "bytes")


if __name__ == "__main__":
    sys.exit(main())
