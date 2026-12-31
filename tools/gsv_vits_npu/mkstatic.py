# Make static-shape models for QNN.
#  dec  <W> [src=vits_dec|dec_a16w8] : vits_dec.onnx with z [1,192,W]           -> gsvnpu/dec_w<W>.onnx  (+ fp32 .in files for the x86 drv from case zh-short)
#  full <case> : vits_f32.onnx with all dims fixed for that case, ORT BASIC constant-folded -> gsvnpu/full_<case>.onnx
import sys, numpy as np, onnx, onnxruntime as ort
from common import *
G = '/workspace/work/gsvnpu'
what = sys.argv[1]
if what == 'dec':
    W = int(sys.argv[2]); src = sys.argv[3] if len(sys.argv) > 3 else 'vits_dec'; m = onnx.load(f'{G}/{src}.onnx')
    tag = '' if src == 'vits_dec' else '_' + src.replace('dec_', '')
    d = m.graph.input[0].type.tensor_type.shape.dim[2]; d.ClearField('dim_param'); d.dim_value = W
    for o in m.graph.output:
        dd = o.type.tensor_type.shape.dim
        for k, v in enumerate([1, 1, W * HOP]): dd[k].ClearField('dim_param'); dd[k].dim_value = v
    onnx.save(m, f'{G}/dec_w{W}{tag}.onnx')
    if tag: print('ok', W, tag); sys.exit(0)
    r = np.load(f'{G}/ref_zh-short.npz'); z = r['z'][:, :, 40:40 + W].astype(np.float32)
    z.tofile(f'{G}/dec_w{W}.in0.f32'); r['g'].astype(np.float32).tofile(f'{G}/dec_w{W}.in1.f32')
    s = sess(f'{G}/dec_w{W}.onnx'); s.run(None, {'z': z, 'g': r['g']})[0].astype(np.float32).tofile(f'{G}/dec_w{W}.ref.f32')
    print('ok', W)
else:
    c = [x for x in CASES if x[0] == sys.argv[2]][0]; f = feeds(c)
    so = ort.SessionOptions(); so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC
    for k, v in {'p': f['codes'].shape[2], 't': f['text_seq'].shape[1], 'w': f['refer'].shape[2], 'q': f['noise'].shape[2]}.items():
        so.add_free_dimension_override_by_name(k, v)
    so.optimized_model_filepath = f'{G}/full_{c[0]}.onnx'
    s = ort.InferenceSession('/workspace/work/gsvq8/vits_f32.onnx', so, providers=['CPUExecutionProvider'])
    import collections
    m = onnx.load(f'{G}/full_{c[0]}.onnx')
    print(len(m.graph.node), sorted(collections.Counter(n.op_type for n in m.graph.node).items(), key=lambda x: -x[1]))
    for n, v in f.items(): v.tofile(f'{G}/full_{c[0]}.{n}.bin')
