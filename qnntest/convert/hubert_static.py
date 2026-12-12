#!/usr/bin/env python3
"""qnntest-9：hubert_dyn8.onnx → hubert_f32_static.onnx（+ .onnx.inputs），即 qnntest-4 的 deq_hubert.py + fold.py 参数化版。

  python hubert_static.py <hubert_dyn8.onnx> <jfk.wav(16k 单声道)> <输出目录>

MatMulInteger + DynamicQuantizeLinear 还原成 fp32 MatMul，输入固定 T=16320（约 1 s@16k），ORT BASIC 级常量折叠。
.onnx.inputs = jfk.wav[16000:32320] 的 fp32 小端原始字节（qnntest App 自动读取，作 ORT / LiteRT 共用输入）。
"""
import os, sys, subprocess, numpy as np, wave
src, wav, out = sys.argv[1:4]
os.makedirs(out, exist_ok=True)
here = os.path.dirname(os.path.abspath(__file__))
raw = os.path.join(out, 'hubert_f32_static_raw.onnx'); dst = os.path.join(out, 'hubert_f32_static.onnx')
code = open(os.path.join(here, 'deq_hubert.py')).read().replace("'/workspace/work/rvcexp/hubert_dyn8.onnx'", repr(src)).replace("'hubert_f32_static_raw.onnx'", repr(raw))
exec(compile(code, 'deq_hubert.py', 'exec'), {})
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
