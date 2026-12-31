#!/usr/bin/env python3
# Split GSV v2ProPlus vits (fp32-folded, e.g. gsvq8/vits_f32.onnx) into
#   vits_head.onnx : codes,text_seq,refer,sv_emb,noise -> z [1,192,F] (= z*y_mask), g [1,1024,1]   (enc_p+ref_enc+flow; CPU, dynamic)
#   vits_dec.onnx  : z, g -> audio [1,1,F*640]                                                   (HiFiGAN; NPU candidate)
# usage: split.py <vits_f32.onnx> <outdir>
import sys, onnx
from onnx import helper, TensorProto
Z, G = '/Mul_2_output_0', '/prelu/PRelu_output_0'

def sub(m, inputs, outputs, in_vi, out_vi):
    g = m.graph
    prod = {o: n for n in g.node for o in n.output}
    need, keep, stack = set(outputs), [], list(outputs)
    inset = set(inputs)
    seen = set()
    while stack:
        t = stack.pop()
        if t in inset or t in seen or t not in prod: continue
        seen.add(t); n = prod[t]
        if id(n) in {id(k) for k in keep}: continue
        keep.append(n)
        for i in n.input:
            if i: stack.append(i)
    order = {id(n): k for k, n in enumerate(g.node)}
    keep.sort(key=lambda n: order[id(n)])
    used = {i for n in keep for i in n.input}
    inits = [t for t in g.initializer if t.name in used]
    return helper.make_model(helper.make_graph(keep, 'g', in_vi, out_vi, inits), opset_imports=m.opset_import, ir_version=m.ir_version)

if __name__ == '__main__':
    src, out = sys.argv[1], sys.argv[2]
    m = onnx.load(src)
    F = TensorProto.FLOAT
    zvi = helper.make_tensor_value_info(Z, F, [1, 192, 'frames']); gvi = helper.make_tensor_value_info(G, F, [1, 1024, 1])
    head = sub(m, [i.name for i in m.graph.input], [Z, G], list(m.graph.input), [zvi, gvi])
    onnx.save(head, f'{out}/vits_head.onnx')
    dec = sub(m, [Z, G], ['audio'], [zvi, gvi], list(m.graph.output))
    ren = {Z: 'z', G: 'g'}
    for n in dec.graph.node:
        for k, x in enumerate(n.input):
            if x in ren: n.input[k] = ren[x]
    for i in dec.graph.input: i.name = ren[i.name]
    onnx.save(dec, f'{out}/vits_dec.onnx')
    for nm, mm in (('head', head), ('dec', dec)):
        print(nm, len(mm.graph.node), sum(t.ByteSize() for t in mm.graph.initializer) // 2**20, 'MB')
