#!/usr/bin/env python3
"""静态 codec 再改一步：RoPE 的 cos/sin 与注意力掩码改成 float 输入（CPU fp32 算好喂进去），去掉 offset 输入。
原因：fp16（HTP fp16 精度模式同理）下位置×频率在 offset 几百时只剩约 0.25 的分辨率，KV 逐块漂移（仿真 34 dB @ 块 89）；
同时把 int64 位置运算、Sin/Cos、Range/Where 全赶出 NPU 图。
新输入：rope_cos/rope_sin [1,1,4,64]（= cat(cos(p·f), cos(p·f))，p = offset+0..3，f = 1/10000^(2i/64)·…，按原图常量），
attn_mask [1,1,4,75]（0 或 -1e4；key j 的绝对位置 = offset-71+j，可见条件 0<=q-k<72 且 k>=0）。
用法：m5npu_ropein.py <static_fp32.onnx> <out.onnx>   （外部数据沿用原 .data 文件，out 须与 src 同目录）
"""
import sys, os, numpy as np, onnx
from onnx import helper, TensorProto
src, dst = sys.argv[1:3]
m = onnx.load(src, load_external_data=False); g = m.graph
rep = {"/Unsqueeze_21_output_0": ("rope_cos", [1, 1, 4, 64]), "/Unsqueeze_22_output_0": ("rope_sin", [1, 1, 4, 64]),
       "/Where_output_0": ("attn_mask", [4, 75])}
for n in g.node:
    for j, x in enumerate(n.input):
        if x in rep: n.input[j] = rep[x][0]
g.input.extend([helper.make_tensor_value_info(v[0], TensorProto.FLOAT, v[1]) for v in rep.values()])
# 删死节点
need = {o.name for o in g.output}; keep = []
for n in reversed(list(g.node)):
    if any(o in need for o in n.output): keep.append(n); need.update(n.input)
keep.reverse(); del g.node[:]; g.node.extend(keep)
ins = [i for i in g.input if i.name in need]; del g.input[:]; g.input.extend(ins)
inits = [t for t in g.initializer if t.name in need]; del g.initializer[:]; g.initializer.extend(inits)
del g.value_info[:]
ops = [onnx.OperatorSetIdProto(domain=o.domain, version=o.version) for o in m.opset_import if o.domain in ("", "ai.onnx")]
del m.opset_import[:]; m.opset_import.extend(ops)
onnx.save(m, dst); print("inputs", [i.name for i in g.input][:4], "... nodes", len(g.node))
