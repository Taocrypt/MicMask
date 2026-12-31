#!/usr/bin/env python3
"""codec_npu4 图改成 QNN 2.42 + ORT 1.29 QNN EP 能全收的形式（2026-12-31 真机 vivo SM8650 报
Unsupported nodes: /Split（backendValidateOpConfig 3110）、/act/Erf、/act_1/Erf）：
  1. Split → 静态 Slice（每个输出一个）；只有 1 个输出、切满整轴的 Split 直接短路掉。
  2. Erf 式 GELU（x/√2 → Erf → +1 → ·x → ·0.5）→ ONNX Gelu（approximate='none'，opset 20），
     ORT 1.29 QNN EP 把 Gelu 映射到 QNN_OP_GELU（op_builder_factory.cc / base_op_builder.h），没有 Erf 的 builder。
  3. opset 17 → 20：ReduceMean 的 axes 属性改成输入（opset 18 起）。
I/O 名字、形状、类型不变。只改图结构，权重原样引用（外部数据同目录）。
用法：m5npu_qnn242.py <in_fp32.onnx> <out_fp32.onnx>
"""
import sys, os, numpy as np, onnx
from onnx import helper, numpy_helper, TensorProto, shape_inference

src, dst = sys.argv[1:3]
m = onnx.load(src, load_external_data=False)
g = m.graph
assert os.path.dirname(os.path.abspath(src)) == os.path.dirname(os.path.abspath(dst)), "外部数据按相对路径引用，输出放同目录"
inits = {t.name: t for t in g.initializer}

def const(name):
    t = inits.get(name)
    if t is None or t.data_location == TensorProto.EXTERNAL:
        return None
    return numpy_helper.to_array(t)

def shapes():
    g2 = onnx.ModelProto(); g2.CopyFrom(m)
    for t in g2.graph.initializer:
        if t.data_location == TensorProto.EXTERNAL:
            t.CopyFrom(numpy_helper.from_array(np.zeros(list(t.dims), helper.tensor_dtype_to_np_dtype(t.data_type)), t.name)) if np.prod(t.dims) < 16 else None
    mi = shape_inference.infer_shapes(g2)
    r = {}
    for v in list(mi.graph.value_info) + list(mi.graph.input) + list(mi.graph.output):
        d = v.type.tensor_type.shape.dim
        r[v.name] = [x.dim_value if x.HasField("dim_value") else None for x in d]
    return r

shp = shapes()
new_inits = []
def add_init(name, arr):
    new_inits.append(numpy_helper.from_array(np.asarray(arr), name)); return name

rename = {}   # 被短路的张量 → 替代张量
nodes = []
nsplit = ngelu = nred = 0
out_names = {o.name for o in g.output}
byout = {o: n for n in g.node for o in n.output}
cons = {}
for n in g.node:
    for i in n.input: cons.setdefault(i, []).append(n)

# ---- GELU 匹配 ----
gelu_drop, gelu_at = set(), {}
for n in g.node:
    if n.op_type != "Erf": continue
    div = byout[n.input[0]]
    c = const(div.input[1]); assert div.op_type == "Div" and c is not None and abs(float(c) - 2 ** 0.5) < 1e-5, div.name
    x = div.input[0]
    (add,) = cons[n.output[0]]; assert add.op_type == "Add"
    one = [i for i in add.input if i != n.output[0]][0]; assert abs(float(const(one)) - 1) < 1e-7
    (mul,) = cons[add.output[0]]; assert mul.op_type == "Mul" and x in mul.input
    (mul1,) = cons[mul.output[0]]; assert mul1.op_type == "Mul"
    half = [i for i in mul1.input if i != mul.output[0]][0]; assert abs(float(const(half)) - 0.5) < 1e-7
    for t in (div.output[0], n.output[0], add.output[0], mul.output[0]):
        assert len(cons[t]) == 1 and t not in out_names, t
    gelu_drop |= {div.name, n.name, add.name, mul.name}
    gelu_at[mul1.name] = helper.make_node("Gelu", [x], [mul1.output[0]], name=n.name.replace("/Erf", "/Gelu"), approximate="none")

for n in g.node:
    if n.name in gelu_drop: continue
    if n.name in gelu_at:
        nodes.append(gelu_at[n.name]); ngelu += 1; continue
    if n.op_type == "Split":
        axis = next((a.i for a in n.attribute if a.name == "axis"), 0)
        x = n.input[0]; S = shp[x]; ax = axis % len(S); L = S[ax]; assert L, (n.name, S)
        sp = const(n.input[1]) if len(n.input) > 1 and n.input[1] else None
        if sp is None:
            k = len(n.output); step = -(-L // k); sp = [min(step, L - i * step) for i in range(k)]
        sp = [int(v) for v in sp]; assert sum(sp) == L, (n.name, sp, L)
        if len(n.output) == 1:
            assert n.output[0] not in out_names
            rename[n.output[0]] = x; nsplit += 1; continue
        axn = add_init(n.name + "_slice_axis", np.array([ax], np.int64))
        o = 0
        for j, (y, ln) in enumerate(zip(n.output, sp)):
            if y:
                st = add_init(f"{n.name}_slice_{j}_s", np.array([o], np.int64))
                en = add_init(f"{n.name}_slice_{j}_e", np.array([o + ln], np.int64))
                nodes.append(helper.make_node("Slice", [x, st, en, axn], [y], name=f"{n.name}_slice_{j}"))
            o += ln
        nsplit += 1; continue
    if n.op_type == "ReduceMean":
        ax = [a for a in n.attribute if a.name == "axes"]
        if ax:
            axes = list(ax[0].ints); n.attribute.remove(ax[0])
            n.input.append(add_init(n.name + "_axes", np.array(axes, np.int64))); nred += 1
    nodes.append(n)

for n in nodes:
    for j, i in enumerate(n.input):
        while i in rename: i = rename[i]
        n.input[j] = i
del g.node[:]; g.node.extend(nodes)
g.initializer.extend(new_inits)
used = {i for n in g.node for i in n.input} | {o.name for o in g.output}
keep = [t for t in g.initializer if t.name in used]
del g.initializer[:]; g.initializer.extend(keep)
del g.value_info[:]
for o in m.opset_import:
    if o.domain in ("", "ai.onnx"): o.version = 20
left = sorted({n.op_type for n in g.node if n.op_type in ("Split", "Erf")})
assert not left, left
onnx.save(m, dst)
onnx.checker.check_model(dst)
print(f"ok: Split {nsplit}（→Slice/短路）, GELU {ngelu}（→Gelu）, ReduceMean axes→输入 {nred}, 节点 {len(g.node)}")
