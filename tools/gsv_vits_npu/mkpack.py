#!/usr/bin/env python3
"""GSV NPU pack models from the base-pack vits.onnx (fp16 weights + Cast, as shipped):
  vits_head.onnx      : codes,text_seq,refer,sv_emb,noise -> z [1,192,F], g [1,1024,1]   (CPU ORT, dynamic)
  dec_w96_f16w.onnx   : z [1,192,96], g [1,1024,1] -> audio [1,1,61440]                 (QNN HTP; fp16 weights + Cast, ORT folds the Casts)
  check_z.f32 / check_g.f32 / check_ref.f32 : first-use SNR fixture (zh-short z[40:136], g, fp32 dec output)
usage: mkpack.py <vits.onnx> <outdir>"""
import sys, numpy as np, onnx
from onnx import helper, TensorProto
sys.path.insert(0, __file__.rsplit('/', 1)[0])
from split import sub, Z, G
W = 96; HOP = 640


def topo(mm):
    # the exported vits.onnx lists the weight Cast nodes after their consumers; re-sort so the sub-graphs are valid ONNX
    g = mm.graph; have = {i.name for i in g.input} | {t.name for t in g.initializer} | {''}
    left, order = list(g.node), []
    while left:
        nxt = [n for n in left if all(i in have for i in n.input)]
        assert nxt, 'cycle'
        ids = {id(n) for n in nxt}
        for n in nxt: order.append(n); have.update(n.output)
        left = [n for n in left if id(n) not in ids]
    del g.node[:]; g.node.extend(order)
    return mm

src, out = sys.argv[1], sys.argv[2]
m = onnx.load(src)
F = TensorProto.FLOAT
zvi = helper.make_tensor_value_info(Z, F, [1, 192, 'frames']); gvi = helper.make_tensor_value_info(G, F, [1, 1024, 1])
head = topo(sub(m, [i.name for i in m.graph.input], [Z, G], list(m.graph.input), [zvi, gvi]))
onnx.save(head, f'{out}/vits_head.onnx')
zs = helper.make_tensor_value_info('z', F, [1, 192, W]); gs = helper.make_tensor_value_info('g', F, [1, 1024, 1])
ao = helper.make_tensor_value_info('audio', F, [1, 1, W * HOP])
dec = sub(m, [Z, G], ['audio'], [zvi, gvi], [ao])
ren = {Z: 'z', G: 'g'}
for n in dec.graph.node:
    for k, x in enumerate(n.input):
        if x in ren: n.input[k] = ren[x]
del dec.graph.input[:]; dec.graph.input.extend([zs, gs]); topo(dec)
onnx.checker.check_model(dec)
onnx.save(dec, f'{out}/dec_w96_f16w.onnx')
import collections
for nm, mm in (('head', head), ('dec', dec)):
    print(nm, len(mm.graph.node), sum(t.ByteSize() for t in mm.graph.initializer) // 2**20, 'MB',
          sorted(collections.Counter(n.op_type for n in mm.graph.node).items(), key=lambda x: -x[1])[:12])
