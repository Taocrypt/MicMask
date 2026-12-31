#!/usr/bin/env python3
"""past / present 从 6 维 [8,2,1,16,71,64] 改成 4 维 [16,16,71,64]（下标 = 2·层 + k/v；内存布局不变，调用侧 reshape 即可）。
原因：QNN HTP 张量最多 5 维，x86 HTP 模拟器校验 6 维上的 Gather ×16、Unsqueeze(Reshape) ×16、Concat ×2 全部失败（0xc26）。
用法：m5npu_kv4.py <in.onnx> <out.onnx>（外部数据沿用 in 的 .data，须同目录）
"""
import sys, numpy as np, onnx
from onnx import helper, numpy_helper, TensorProto
src, dst = sys.argv[1:3]
m = onnx.load(src, load_external_data=False); g = m.graph
cons = {}
for n in g.node:
    for i in n.input: cons.setdefault(i, []).append(n)
prod = {o: n for n in g.node for o in n.output}
init = {t.name: t for t in g.initializer}
def cval(name):
    if name in init: return int(numpy_helper.to_array(init[name]))
    n = prod[name]; assert n.op_type == "Constant"; return int(numpy_helper.to_array(n.attribute[0].t))
new_nodes = []; c = 0
for g1 in [n for n in cons["past"] if n.op_type == "Gather"]:
    l = cval(g1.input[1])
    for g2 in cons[g1.output[0]]:
        assert g2.op_type == "Gather", g2.op_type
        kv = cval(g2.input[1]); i0 = 2 * l + kv
        s, e, ax = f"mm_kv_s{i0}", f"mm_kv_e{i0}", "mm_kv_ax0"
        g.initializer.extend([numpy_helper.from_array(np.array([i0], np.int64), s), numpy_helper.from_array(np.array([i0 + 1], np.int64), e)])
        new_nodes.append(helper.make_node("Slice", ["past", s, e, ax], [g2.output[0]], name=f"mm_kv_slice{i0}")); c += 1
        g2.output[0] = g2.output[0] + "__dead"
g.initializer.append(numpy_helper.from_array(np.array([0], np.int64), "mm_kv_ax0"))
assert c == 16, c
# present：按层收集 k、v（Concat_41 ← Unsqueeze ← Concat(k,v) ← Unsqueeze ← Slice）
top = prod["present"]; parts = []
for u in top.input:
    cc = prod[prod[u].input[0]]; assert cc.op_type == "Concat"
    for uu in cc.input: parts.append(prod[uu].input[0])
top.output[0] = "present__dead"
new_nodes.append(helper.make_node("Concat", parts, ["present"], axis=0, name="mm_present_concat"))
g.node.extend(new_nodes)
for vi in list(g.input) + list(g.output):
    if vi.name in ("past", "present"):
        t = vi.type.tensor_type; del t.shape.dim[:]
        for d in (16, 16, 71, 64): t.shape.dim.add().dim_value = d
# 拓扑排序 + 删死节点
need = {o.name for o in g.output}; keep = []
order = list(g.node)
avail = {i.name for i in g.input} | {t.name for t in g.initializer} | {""}
# 先拓扑排序（新节点在末尾），再删死
done, out, pending = set(avail), [], order
while pending:
    rest = []
    for n in pending:
        if all(i in done for i in n.input): out.append(n); done.update(n.output)
        else: rest.append(n)
    if len(rest) == len(pending): print([(n.name, [i for i in n.input if i not in done]) for n in rest][:5]); sys.exit(1)
    pending = rest
live = set(need); alive = []
for n in reversed(out):
    if any(o in live for o in n.output): alive.append(n); live.update(n.input)
out = alive[::-1]
del g.node[:]; g.node.extend(out)
inits = [t for t in g.initializer if t.name in live]; del g.initializer[:]; g.initializer.extend(inits)
onnx.checker.check_model(m) if False else None
onnx.save(m, dst); print("nodes", len(out))
