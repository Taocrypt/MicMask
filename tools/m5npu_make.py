#!/usr/bin/env python3
"""M5 Lite codec_decoder_cached → NPU（QNN HTP）友好的静态图。
步骤：MatMulNBits(8bit, block32, 无零点=128) → MatMul(fp32 权重)；输入形状固定（batch 1、4 帧、past 71 = window-1 的稳态长度）；
注意力掩码补 k_pos>=0（past 固定 71 后，开头几块前面是补零的假 KV，原图只按 0<=q-k<72 遮，会把补零位算进 softmax）；
再用 ORT BASIC 优化做常量折叠（Cast 掉 fp16 卷积权重、Shape/Range 链、Snake 的 exp(alpha) 等）。
用法：m5npu_make.py <in.onnx> <out_dir>
"""
import sys, os, numpy as np, onnx
from onnx import numpy_helper, helper, TensorProto
src, out = sys.argv[1], sys.argv[2]; os.makedirs(out, exist_ok=True)
FR, PL = 4, 71
m = onnx.load(src); g = m.graph
init = {i.name: i for i in g.initializer}
# 1. 反量化
new_nodes = []; drop = set(); add_init = []
for n in g.node:
    if n.op_type != "MatMulNBits": new_nodes.append(n); continue
    a = {x.name: helper.get_attribute_value(x) for x in n.attribute}
    assert a["bits"] == 8 and len(n.input) == 3, (n.name, a)
    K, N, bs = a["K"], a["N"], a["block_size"]
    q = numpy_helper.to_array(init[n.input[1]]).astype(np.float32)        # [N, kb, bs]
    s = numpy_helper.to_array(init[n.input[2]]).astype(np.float32).reshape(N, -1, 1)
    w = ((q - 128.0) * s).reshape(N, -1)[:, :K].T.copy()                  # [K, N]
    wn = n.input[1].replace("_Q8", "") + "_deq"
    add_init.append(numpy_helper.from_array(w.astype(np.float32), wn)); drop.update(n.input[1:])
    new_nodes.append(helper.make_node("MatMul", [n.input[0], wn], list(n.output), name=n.name + "_deq"))
del g.node[:]; g.node.extend(new_nodes)
keep = [i for i in g.initializer if i.name not in drop]
del g.initializer[:]; g.initializer.extend(keep + add_init)
_ops = [onnx.OperatorSetIdProto(domain=o.domain, version=o.version) for o in m.opset_import if o.domain in ("", "ai.onnx")]; del m.opset_import[:]; m.opset_import.extend(_ops)
# 2. 静态输入形状
def setdims(vi, dims):
    t = vi.type.tensor_type; del t.shape.dim[:]
    for d in dims: t.shape.dim.add().dim_value = d
for i in g.input:
    if i.name == "codes": setdims(i, [1, 16, FR])
    if i.name == "past": setdims(i, [8, 2, 1, 16, PL, 64])
for o in g.output:
    t = o.type.tensor_type
    for d in t.shape.dim:
        if d.dim_param: d.Clear()
del g.value_info[:]
# 3. 掩码补 k_pos >= 0：/Unsqueeze_17_output_0 是 key 的绝对位置（offset - past_len + range）
kp = "/Unsqueeze_17_output_0"
zero = numpy_helper.from_array(np.array(0, np.int64), "mm_kpos_zero"); g.initializer.append(zero)
andn = [n for n in g.node if n.op_type == "And"]; assert len(andn) == 1
idx = list(g.node).index(andn[0])
ge = helper.make_node("GreaterOrEqual", [kp, "mm_kpos_zero"], ["mm_kpos_ge0"], name="mm_kpos_ge0")
a2 = helper.make_node("And", [andn[0].output[0], "mm_kpos_ge0"], ["mm_mask_valid"], name="mm_mask_valid")
for n in g.node:
    for j, x in enumerate(n.input):
        if x == andn[0].output[0]: n.input[j] = "mm_mask_valid"
g.node.insert(idx + 1, ge); g.node.insert(idx + 2, a2)
# 掩码填充值 -FLT_MAX → -1e4（fp16 下 -3.4e38 溢出成 -inf，HTP softmax 有 NaN 风险；logit 量级远小于 1e4，fp32 结果不变）
for n in g.node:
    if n.op_type == "Where" and n.name == "/Where":
        for t in g.initializer:
            if t.name in n.input and t.data_type == TensorProto.FLOAT and numpy_helper.to_array(t).size == 1 and abs(float(numpy_helper.to_array(t))) > 1e30:
                t.CopyFrom(numpy_helper.from_array(np.array(-1e4, np.float32).reshape(numpy_helper.to_array(t).shape), t.name))
        for x in g.node:
            if x.op_type == "Constant" and x.output[0] in n.input:
                v = numpy_helper.to_array(x.attribute[0].t)
                if v.dtype == np.float32 and v.size == 1 and abs(float(v)) > 1e30:
                    x.attribute[0].t.CopyFrom(numpy_helper.from_array(np.full(v.shape, -1e4, np.float32)))
raw = f"{out}/codec_static_raw.onnx"
onnx.save(m, raw, save_as_external_data=True, all_tensors_to_one_file=True, location="codec_static_raw.onnx.data", size_threshold=1024); del m, g, init, keep, add_init
# 4. ORT BASIC 常量折叠
import onnxruntime as ort
so = ort.SessionOptions(); so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC
so.optimized_model_filepath = f"{out}/codec_static_fp32.onnx"
so.add_session_config_entry("session.optimized_model_external_initializers_file_name", "codec_static_fp32.onnx.data")
so.add_session_config_entry("session.optimized_model_external_initializers_min_size_in_bytes", "1024")
ort.InferenceSession(raw, so, providers=["CPUExecutionProvider"])
os.remove(raw); os.remove(raw + ".data")
print("ok", os.path.getsize(f"{out}/codec_static_fp32.onnx"))
