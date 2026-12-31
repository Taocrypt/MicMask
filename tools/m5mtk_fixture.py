#!/usr/bin/env python3
"""M5 MTK codec CPU-side codebook lookup fixtures (for M5CodebooksTest):
 - small synthetic table [16,8,4] fp16 + codes [16,4] -> q_first / q_rest in the tflite's NWC layout [t][c] (fp32 accumulation, books 1..15 in order)
 - real table check: m5_codebooks_16x2048x256.f16 lookup vs front.onnx (fp32 Div_* tables) on zh_long codes chunk 5
usage: m5mtk_fixture.py <out.json>"""
import sys, json, numpy as np, onnxruntime as ort
def lookup(tab, codes):  # tab [16,V,D] fp16, codes [16,4] -> q_first, q_rest [4,D] fp32
    t = tab.astype(np.float32)
    qf = np.stack([t[0, codes[0, i]] for i in range(codes.shape[1])])
    qr = np.zeros_like(qf)
    for b in range(1, 16):
        qr = (qr + np.stack([t[b, codes[b, i]] for i in range(codes.shape[1])])).astype(np.float32)
    return qf, qr
rng = np.random.default_rng(7)
small = (rng.standard_normal((16, 8, 4)) * 0.7).astype(np.float16)
sc = rng.integers(0, 8, (16, 4))
qf, qr = lookup(small, sc)
real = np.fromfile('/workspace/work/mtknpu/m5/m5_codebooks_16x2048x256.f16', np.float16).reshape(16, 2048, 256)
codes = np.load('/workspace/work/m5npu/zh_long_codes.npy')[20:24].T  # [16,4]
fr = ort.InferenceSession('/workspace/work/mtknpu/m5/front.onnx', providers=['CPUExecutionProvider'])
e1, e2 = fr.run(['/Transpose_1_output_0', '/Add_15_output_0'], {'codes': codes[None].astype(np.int64)})
rf, rr = lookup(real, codes)
def rel(a, b): return float(np.abs(a - b).max() / np.abs(b).max())
print('real table vs front.onnx: q_first rel', rel(rf, e1[0].T), 'q_rest rel', rel(rr, e2[0].T))
json.dump({'small_table_f16_bits': small.view(np.uint16).ravel().tolist(), 'books': 16, 'vocab': 8, 'dim': 4,
           'small_codes': sc.ravel().tolist(), 'small_q_first': qf.ravel().tolist(), 'small_q_rest': qr.ravel().tolist(),
           'real_codes': codes.ravel().tolist(), 'real_q_first': e1[0].T.ravel().tolist(), 'real_q_rest': e2[0].T.ravel().tolist()},
          open(sys.argv[1], 'w'))
