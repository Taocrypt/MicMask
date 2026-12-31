#!/usr/bin/env python3
"""静态 fp32 codec（外部数据）→
  (a) <out>_fp16.onnx：真 fp16 图，权重/激活 fp16，I/O 保持 fp32（入口出口各一个 Cast）；给下载体积/真 fp16 HTP 图用。
  (b) <out>_fp16sim.onnx：fp16 舍入仿真（fp32 计算；权重与每个中间 float 张量都过一次 fp32→fp16→fp32），近似 HTP fp16 存储精度，ORT CPU 能跑。
低内存：只载图，权重按需从 .data 读。用法：m5npu_fp16.py <static_fp32.onnx> <out_prefix>
"""
import sys, os, numpy as np, onnx
from onnx import helper, numpy_helper, TensorProto, shape_inference
src, pre = sys.argv[1:3]; base = os.path.dirname(os.path.abspath(src))
def load():
    m = onnx.load(src, load_external_data=False)
    ops = [onnx.OperatorSetIdProto(domain=o.domain, version=o.version) for o in m.opset_import if o.domain in ("", "ai.onnx")]
    del m.opset_import[:]; m.opset_import.extend(ops); return m
def types(m):
    g2 = onnx.ModelProto(); g2.CopyFrom(m)
    for t in g2.graph.initializer:            # 推形状不需要权重内容
        if t.data_location == TensorProto.EXTERNAL:
            a = np.zeros(list(t.dims), helper.tensor_dtype_to_np_dtype(t.data_type)) if np.prod(t.dims) < 16 else None
            if a is not None: t.CopyFrom(numpy_helper.from_array(a, t.name))
    mi = shape_inference.infer_shapes(g2)
    return {v.name: v.type.tensor_type.elem_type for v in list(mi.graph.value_info) + list(mi.graph.output) + list(mi.graph.input)}
def write_weights(m, fn, conv):
    """把每个初始化器读出来、conv() 处理、写进新的外部数据文件"""
    loc = os.path.basename(fn) + ".data"; f = open(fn + ".data", "wb"); off = 0
    for t in m.graph.initializer:
        a = conv(numpy_helper.to_array(t, base))
        nt = numpy_helper.from_array(a, t.name)
        if nt.ByteSize() > 1024:
            raw = nt.raw_data; nt.ClearField("raw_data")
            pad = (-off) % 64; f.write(b"\0" * pad); off += pad
            nt.data_location = TensorProto.EXTERNAL
            for k, v in (("location", loc), ("offset", str(off)), ("length", str(len(raw)))):
                e = nt.external_data.add(); e.key, e.value = k, v
            f.write(raw); off += len(raw)
        t.CopyFrom(nt)
    f.close()
F, H = TensorProto.FLOAT, TensorProto.FLOAT16
# ---- (b) 仿真 ----
m = load(); ty = types(m); g = m.graph; outs = {o.name for o in g.output}
new = []
for n in g.node:
    new.append(n)
    for j, y in enumerate(n.output):
        if ty.get(y) != F or y in outs: continue
        t = y + "__f32"; n.output[j] = t
        new += [helper.make_node("Cast", [t], [t + "h"], to=H), helper.make_node("Cast", [t + "h"], [y], to=F)]
del g.node[:]; g.node.extend(new)
def r16(a):
    if a.dtype != np.float32: return a
    with np.errstate(over="ignore"): return np.clip(a, -65504, 65504).astype(np.float16).astype(np.float32)
write_weights(m, pre + "_fp16sim.onnx", r16); onnx.save(m, pre + "_fp16sim.onnx"); del m, new
# ---- (a) 真 fp16 ----
m = load(); g = m.graph
for vi in list(g.value_info): pass
del g.value_info[:]
for n in g.node:
    for at in n.attribute:
        if n.op_type == "Cast" and at.name == "to" and at.i == F: at.i = H
        if at.type == onnx.AttributeProto.TENSOR and at.t.data_type == F:
            at.t.CopyFrom(numpy_helper.from_array(numpy_helper.to_array(at.t).astype(np.float16)))
ren = {}
for i in g.input:
    if i.type.tensor_type.elem_type == F: ren[i.name] = i.name + "__h"
for n in g.node:
    for j, x in enumerate(n.input):
        if x in ren: n.input[j] = ren[x]
pre_nodes = [helper.make_node("Cast", [k], [v], to=H) for k, v in ren.items()]
post = []
for o in g.output:
    if o.type.tensor_type.elem_type == F:
        for n in g.node:
            for j, y in enumerate(n.output):
                if y == o.name: n.output[j] = o.name + "__h"
        post.append(helper.make_node("Cast", [o.name + "__h"], [o.name], to=F))
nodes = pre_nodes + list(g.node) + post
del g.node[:]; g.node.extend(nodes)
def h16(a):
    if a.dtype != np.float32: return a
    with np.errstate(over="ignore"): return np.clip(a, -65504, 65504).astype(np.float16)
write_weights(m, pre + "_fp16.onnx", h16); onnx.save(m, pre + "_fp16.onnx")
print("ok")
