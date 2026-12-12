#!/usr/bin/env python3
"""qnntest-9：hubert_dyn8.onnx → hubert_f32_static.onnx（+ .onnx.inputs），即 qnntest-4 的 deq_hubert.py + fold.py 参数化版。

  python hubert_static.py <hubert_dyn8.onnx> <jfk.wav(16k 单声道)> <输出目录>

MatMulInteger + DynamicQuantizeLinear 还原成 fp32 MatMul，输入固定 T=16320（约 1 s@16k），ORT BASIC 级常量折叠。
另把分组卷积（encoder.pos_conv，group=16，k=128）拆成 16 个 Slice + 普通 Conv + Concat：onnx2tf flatbuffer_direct 对分组 Conv
输出自定义算子 ONNX_CONV（LiteRT 不认），拆开后数值等价（host 上与拆前比 SNR 见输出）。
.onnx.inputs = jfk.wav[16000:32320] 的 fp32 小端原始字节（qnntest App 自动读取，作 ORT / LiteRT 共用输入）。
"""
import os, sys, subprocess, numpy as np, wave
src, wav, out = sys.argv[1:4]
os.makedirs(out, exist_ok=True)
here = os.path.dirname(os.path.abspath(__file__))
raw = os.path.join(out, 'hubert_f32_static_raw.onnx'); dst = os.path.join(out, 'hubert_f32_static.onnx')
code = open(os.path.join(here, 'deq_hubert.py')).read().replace("'/workspace/work/rvcexp/hubert_dyn8.onnx'", repr(src)).replace("'hubert_f32_static_raw.onnx'", repr(raw))
exec(compile(code, 'deq_hubert.py', 'exec'), {})
import onnx
from onnx import helper as H, numpy_helper as nh


def split_group_convs(path):
    m = onnx.load(path); g = m.graph; init = {i.name: i for i in g.initializer}; new = []; n_done = 0
    for n in g.node:
        a = {x.name: H.get_attribute_value(x) for x in n.attribute}
        if n.op_type != 'Conv' or a.get('group', 1) == 1:
            new.append(n); continue
        G = a['group']; W = nh.to_array(init[n.input[1]]); B = nh.to_array(init[n.input[2]]) if len(n.input) > 2 and n.input[2] else None
        oc, icg = W.shape[0] // G, W.shape[1]; outs = []
        for k in range(G):
            p = f'{n.name}_g{k}'
            for nm, v in ((p + '_st', [k * icg]), (p + '_en', [(k + 1) * icg]), (p + '_ax', [1])):
                g.initializer.append(nh.from_array(np.array(v, np.int64), nm))
            g.initializer.append(nh.from_array(W[k * oc:(k + 1) * oc].copy(), p + '_W'))
            ins = [p + '_x', p + '_W']
            if B is not None: g.initializer.append(nh.from_array(B[k * oc:(k + 1) * oc].copy(), p + '_B')); ins.append(p + '_B')
            new.append(H.make_node('Slice', [n.input[0], p + '_st', p + '_en', p + '_ax'], [p + '_x'], name=p + '_slice'))
            at = {k2: v for k2, v in a.items() if k2 != 'group'}
            new.append(H.make_node('Conv', ins, [p + '_y'], name=p + '_conv', **at)); outs.append(p + '_y')
        new.append(H.make_node('Concat', outs, [n.output[0]], name=n.name + '_concat', axis=1)); n_done += 1
    del g.node[:]; g.node.extend(new)
    used = set(i for x in g.node for i in x.input)
    keep = [i for i in g.initializer if i.name in used]; del g.initializer[:]; g.initializer.extend(keep)
    onnx.save(m, path); print('拆分组卷积', n_done, '个')


import onnxruntime as _o
_w = wave.open(wav); _x = (np.frombuffer(_w.readframes(_w.getnframes()), np.int16) / 32768).astype(np.float32)[16000:16000 + 16320][None]
_before = _o.InferenceSession(raw).run(None, {'source': _x})[0]
split_group_convs(raw)
_after = _o.InferenceSession(raw).run(None, {'source': _x})[0]
print('拆前后 SNR %.1f dB' % (10 * np.log10((_before ** 2).sum() / max(((_before - _after) ** 2).sum(), 1e-30))))
import onnxruntime as ort
w = wave.open(wav); x = (np.frombuffer(w.readframes(w.getnframes()), np.int16) / 32768).astype(np.float32)
seg = x[16000:16000 + 16320][None]
o = ort.SessionOptions(); o.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC; o.optimized_model_filepath = dst; o.intra_op_num_threads = 2
a = ort.InferenceSession(raw, o).run(None, {'source': seg})[0]
r = ort.InferenceSession(src).run(None, {'source': seg})[0]
print('vs hubert_dyn8：', a.shape, 'rel', float(np.abs(a - r).max() / np.abs(r).max()), 'cos', float((a * r).sum() / np.linalg.norm(a) / np.linalg.norm(r)))
seg.astype('<f4').tofile(dst + '.inputs')
os.remove(raw)
print('写出', dst, os.path.getsize(dst))
