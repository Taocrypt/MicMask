#!/usr/bin/env python3
# GSV v2ProPlus 流式 VITS 导出（MicMask 段内语义 token 流式用）：在现有 vits.onnx 上加输入 stream_start_frame，
# enc_p 仍吃全部语义前缀，flow 只算 [start − 卷积左文, end)，HiFiGAN 只算 [start, end)。start=0 时与原图逐位一致，
# 所以导出的 vits_stream.onnx 可以直接顶替 vits.onnx（同样大小，不多一份权重）。
#
# 用法：python3 tools/gsv_stream_vits.py <vits.onnx> <vits_stream.onnx>
#   只需要 onnx（>=1.14）。导出后用 --check 跑 onnxruntime 对拍：
#   python3 tools/gsv_stream_vits.py <vits.onnx> <vits_stream.onnx> --check
#
# 改编自 bailu-dev/gpt-sovits-onnx-rs 的 scripts/vits_streaming.py（commit 856e1d1，非 latent-history 路径）：
#   https://github.com/bailu-dev/gpt-sovits-onnx-rs/blob/856e1d17bd1da738fef0bf6bc3e49209bf5bbcc0/scripts/vits_streaming.py
# 改动：节点名前缀自动识别（MicMask 的 vits.onnx 没有 "/vq_model" 前缀，且 noise / refer / sv_emb 仍是图输入）；
#   去掉 latent-history 分支；按依赖重排节点（原图 Cast 节点顺序不合 checker）；加 onnxruntime 对拍。
#
# MIT License
#
# Copyright (c) 2025 null-define
#
# Permission is hereby granted, free of charge, to any person obtaining a copy
# of this software and associated documentation files (the "Software"), to deal
# in the Software without restriction, including without limitation the rights
# to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
# copies of the Software, and to permit persons to whom the Software is
# furnished to do so, subject to the following conditions:
#
# The above copyright notice and this permission notice shall be included in all
# copies or substantial portions of the Software.
#
# THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
# IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
# FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
# AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
# LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
# OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
# SOFTWARE.
import argparse
from pathlib import Path

import onnx
from onnx import TensorProto, helper

START = "stream_start_frame"


def flow_left_context(nodes) -> int:
    """Conservatively sum left context across the flow's unit-stride convolutions."""
    supported = {
        "Add", "Concat", "Constant", "ConstantOfShape", "Conv", "Div", "Exp",
        "Mul", "Neg", "ReduceL2", "Shape", "Slice", "Split", "Sub",
    }
    left = 0
    for node in nodes:
        if node.domain not in ("", "ai.onnx") or node.op_type not in supported:
            raise ValueError(f"unsupported v2Pro flow operator: {node.name}")
        if node.op_type != "Conv":
            continue
        attrs = {attr.name: helper.get_attribute_value(attr) for attr in node.attribute}
        pads = attrs.get("pads", [0, 0])
        if attrs.get("strides", [1]) != [1] or attrs.get("auto_pad", b"NOTSET") != b"NOTSET" or len(pads) != 2:
            raise ValueError(f"unsupported v2Pro flow convolution: {node.name}")
        left += pads[0]
    if not left:
        raise ValueError("expected temporal convolutions in the v2Pro flow")
    return left


def toposort(graph) -> None:
    """MicMask 的 vits.onnx（fp16 权重存储 + Cast 回 fp32）里 Cast 节点排在使用者后面，checker 不认；按依赖重排。"""
    known = {i.name for i in graph.input} | {t.name for t in graph.initializer} | {""}
    pending = list(graph.node); ordered = []
    while pending:
        rest = []
        for n in pending:
            if all(i in known for i in n.input):
                ordered.append(n); known.update(n.output)
            else:
                rest.append(n)
        if len(rest) == len(pending):
            raise ValueError(f"graph has a cycle or a dangling input near {rest[0].name}")
        pending = rest
    del graph.node[:]
    graph.node.extend(ordered)


def export(source: Path, target: Path) -> int:
    model = onnx.load(source)
    graph = model.graph
    if any(v.name == START for v in graph.input):
        raise ValueError("VITS graph already accepts a streaming offset")
    nodes = {n.name: n for n in graph.node}
    prefix = next((p for p in ("/vq_model", "") if f"{p}/flow/flows.7/Slice" in nodes), None)
    if prefix is None:
        raise ValueError("expected the v2Pro reverse flow (flows.7/Slice)")
    flow = [n for n in graph.node if n.name.startswith(f"{prefix}/flow/")]
    flow_entry = nodes[f"{prefix}/flow/flows.7/Slice"]
    generator = nodes.get(f"{prefix}/dec/conv_pre/Conv")
    if flow_entry.op_type != "Slice" or generator is None or generator.op_type != "Conv":
        raise ValueError("expected the v2Pro reverse flow and generator input")
    context = flow_left_context(flow)
    latent = generator.input[0]
    flow_outputs = {o for n in flow for o in n.output}
    masked_latent = None
    if latent not in flow_outputs:
        masked_latent = next(n for n in graph.node if latent in n.output)
        if masked_latent.op_type != "Mul" or masked_latent.input[0] not in flow_outputs:
            raise ValueError("unexpected v2Pro flow-to-generator connection")

    axis, end = "stream_time_axis", "stream_end_frame"
    flow_start, generator_start = "stream_flow_start_frame", "stream_generator_start_frame"
    graph.input.append(helper.make_tensor_value_info(START, TensorProto.INT64, [1]))
    graph.initializer.extend([
        helper.make_tensor(axis, TensorProto.INT64, [1], [2]),
        helper.make_tensor(end, TensorProto.INT64, [1], [(1 << 63) - 1]),
        helper.make_tensor("stream_zero", TensorProto.INT64, [1], [0]),
        helper.make_tensor("stream_flow_left_context", TensorProto.INT64, [1], [context]),
    ])

    def crop(value, offset, output):
        return helper.make_node("Slice", [value, offset, end, axis], [output])

    # z_p stays on the original timeline; the cropped flow keeps the full right boundary and enough left history.
    before_flow = [
        helper.make_node("Sub", [START, "stream_flow_left_context"], ["stream_flow_offset"]),
        helper.make_node("Max", ["stream_flow_offset", "stream_zero"], [flow_start]),
        helper.make_node("Sub", [START, flow_start], [generator_start]),
        crop(flow_entry.input[0], flow_start, "stream_flow_input"),
    ]
    flow_entry.input[0] = "stream_flow_input"
    if masked_latent is not None:
        mask = masked_latent.input[1]
        before_flow.append(crop(mask, flow_start, "stream_flow_mask"))
        for n in [*flow, masked_latent]:
            for i, v in enumerate(n.input):
                if v == mask:
                    n.input[i] = "stream_flow_mask"
    flow_index = next(i for i, n in enumerate(graph.node) if n.name == flow_entry.name)
    for i, n in enumerate(before_flow, start=flow_index):
        graph.node.insert(i, n)
    generator_index = next(i for i, n in enumerate(graph.node) if n.name == generator.name)
    generator.input[0] = "stream_latent_tail"
    graph.node.insert(generator_index, crop(latent, generator_start, "stream_latent_tail"))
    toposort(graph)
    onnx.checker.check_model(model)
    onnx.save(model, target)
    return context


def check(source: Path, target: Path) -> None:
    import numpy as np
    import onnxruntime as ort
    o = ort.SessionOptions(); o.intra_op_num_threads = 2
    a = ort.InferenceSession(str(source), o, providers=["CPUExecutionProvider"])
    b = ort.InferenceSession(str(target), o, providers=["CPUExecutionProvider"])
    rng = np.random.RandomState(0); p = 30
    feed = {"codes": rng.randint(0, 1024, (1, 1, p)).astype(np.int64), "text_seq": rng.randint(1, 300, (1, 20)).astype(np.int64),
            "refer": (rng.rand(1, 1025, 100) * 0.3).astype(np.float32), "sv_emb": (rng.randn(1, 20480) * 0.1).astype(np.float32),
            "noise": (rng.randn(1, 192, 2 * p) * 0.5).astype(np.float32)}
    full = a.run(None, feed)[0].reshape(-1)
    s0 = b.run(None, {**feed, START: np.array([0], np.int64)})[0].reshape(-1)
    print("start=0 max|diff| vs vits.onnx:", float(np.abs(full - s0).max()))
    for st in (16, 40):
        t = b.run(None, {**feed, START: np.array([st], np.int64)})[0].reshape(-1)
        ref = full[st * 640:]
        print(f"start={st}: len {t.size} (expect {ref.size}), max|diff| vs full tail {float(np.abs(ref - t).max()):.3g}")


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("source", type=Path)
    ap.add_argument("target", type=Path)
    ap.add_argument("--check", action="store_true")
    args = ap.parse_args()
    if args.target.exists():
        ap.error("target must be a new ONNX file")
    ctx = export(args.source, args.target)
    print(f"flow left context {ctx} frames -> {args.target}")
    if args.check:
        check(args.source, args.target)
