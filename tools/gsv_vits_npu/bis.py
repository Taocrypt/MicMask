# Prefix sub-models of dec_w<W> for HTP-sim bisection: bisect.py <W> <tag> <tensor>[,<tensor>...]
# writes gsvnpu/bis_<tag>.onnx (static), bis_<tag>.ref.f32 (CPU fp32, outputs concatenated in order), bis_<tag>.f16.f32 (fp16-storage emulation)
import sys, numpy as np, onnx
from onnx import helper, TensorProto
from split import sub
from common import *
import fp16sim
G = '/workspace/work/gsvnpu'
W, tag, outs = int(sys.argv[1]), sys.argv[2], sys.argv[3].split(',')
m = onnx.load(f'{G}/dec_w{W}.onnx')
ovi = [helper.make_tensor_value_info(o, TensorProto.FLOAT, None) for o in outs]
p = sub(m, ['z', 'g'], outs, list(m.graph.input), ovi)
onnx.save(p, f'{G}/bis_{tag}.onnx')
fe = {'z': np.fromfile(f'{G}/dec_w{W}.in0.f32', np.float32).reshape(1, 192, W), 'g': np.fromfile(f'{G}/dec_w{W}.in1.f32', np.float32).reshape(1, 1024, 1)}
r = sess(f'{G}/bis_{tag}.onnx').run(None, fe)
np.concatenate([x.ravel() for x in r]).astype(np.float32).tofile(f'{G}/bis_{tag}.ref.f32')
s16 = fp16sim.build(f'{G}/bis_{tag}.onnx').run(None, fe)
np.concatenate([x.ravel() for x in s16]).astype(np.float32).tofile(f'{G}/bis_{tag}.f16.f32')
for o, a, b in zip(outs, r, s16): print(o, a.shape, 'fp16emu SNR %.1f' % snr(a, b), 'absmax %.3g' % np.abs(a).max())
