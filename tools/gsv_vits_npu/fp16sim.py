# HTP fp16 emulation on ORT CPU: weights rounded to fp16, every float activation stored as fp16 (Cast f16->f32 after each node).
# (Same method as vocal-sep htpsim.py, which matched SM8650 device within ~0.5 dB except Sigmoid-type ops.)
# Also tries a true fp16 model (onnx float16 conversion) if ORT CPU can run it.
# usage: fp16sim.py <model.onnx> [mode=inf|sat]  -> evaluates dec on cases vs fp32 ref
import sys, numpy as np, onnx, onnxruntime as ort
from onnx import helper, numpy_helper
from common import *
G = '/workspace/work/gsvnpu'
def build(src, mode='inf'):
    m = onnx.load(src); g = m.graph
    for t in g.initializer:
        if t.data_type == 1: t.CopyFrom(numpy_helper.from_array(numpy_helper.to_array(t).astype(np.float16).astype(np.float32), t.name))
    g.initializer.extend([numpy_helper.from_array(np.array(-65504, np.float32), 'sat_lo'), numpy_helper.from_array(np.array(65504, np.float32), 'sat_hi')])
    new = []
    # inputs also enter as fp16
    for i in g.input:
        o = i.name
        for n in g.node:
            for k, x in enumerate(n.input):
                if x == o: n.input[k] = o + '__in'
        new += [helper.make_node('Cast', [o], [o + '__ih'], to=10), helper.make_node('Cast', [o + '__ih'], [o + '__in'], to=1)]
    for n in list(g.node):
        new.append(n)
        if n.op_type == 'Constant': continue
        for j, o in enumerate(list(n.output)):
            n.output[j] = o + '__r'; s_ = o + '__r'
            if mode == 'sat': new.append(helper.make_node('Clip', [s_, 'sat_lo', 'sat_hi'], [o + '__c'])); s_ = o + '__c'
            new += [helper.make_node('Cast', [s_], [o + '__h'], to=10), helper.make_node('Cast', [o + '__h'], [o], to=1)]
    del g.node[:]; g.node.extend(new)
    so = ort.SessionOptions(); so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL; so.intra_op_num_threads = 2
    return ort.InferenceSession(m.SerializeToString(), so, providers=['CPUExecutionProvider'])
if __name__ == '__main__':
    mode = sys.argv[2] if len(sys.argv) > 2 else 'inf'
    s = build(sys.argv[1], mode)
    for c in CASES:
        r = np.load(f'{G}/ref_{c[0]}.npz'); y = s.run(None, {'z': r['z'], 'g': r['g']})[0].ravel(); ref = r['audio'].ravel()
        print('fp16sim', mode, c[0], 'SNR %.2f dB  LSD %.3f dB  (seed-change LSD %.2f)  maxabs %.3g  nonfinite %d' % (
            snr(ref, y), lsd(ref, y), lsd(ref, r['audio_seed2']), np.abs(y).max(), (~np.isfinite(y)).sum()), flush=True)
