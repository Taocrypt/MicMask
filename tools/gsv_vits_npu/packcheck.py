#!/usr/bin/env python3
"""Check the GSV NPU pack (vits_head.onnx + dec_w96_f16w.onnx, ORT CPU) against the dynamic fp32 references (gsvnpu/ref_*.npz),
using the edge-aligned window plan of mtknpu/gsv_eval.py (W=96, K=16), and write the first-use fixture check_{z,g,ref}.f32.
usage: packcheck.py <packdir>"""
import sys, numpy as np, onnxruntime as ort
sys.path.insert(0, __file__.rsplit('/', 1)[0])
from common import CASES, feeds, snr
sys.path.insert(0, '/workspace/work/mtknpu')
from gsv_eval import windows, decode
P = sys.argv[1]; W, K, HOP = 96, 16, 640
so = ort.SessionOptions(); so.intra_op_num_threads = 2; so.enable_cpu_mem_arena = False
dec = ort.InferenceSession(f'{P}/dec_w96_f16w.onnx', so, providers=['CPUExecutionProvider'])
run = lambda f: {'audio': dec.run(None, f)[0]}
head = ort.InferenceSession(f'{P}/vits_head.onnx', so, providers=['CPUExecutionProvider'])
for c in CASES:
    r = np.load(f'/workspace/work/gsvnpu/ref_{c[0]}.npz')
    z, g = head.run(None, feeds(c))
    y = decode(run, z, g, W, K)
    print(f'{c[0]:9s} F={z.shape[2]} head z {snr(r["z"], z):6.1f} dB g {snr(r["g"], g):6.1f} dB | windows {windows(z.shape[2], W, K)} | audio vs ref {snr(r["audio"], y):6.1f} dB', flush=True)
r = np.load('/workspace/work/gsvnpu/ref_zh-short.npz')
zz = np.ascontiguousarray(r['z'][:, :, 40:40 + W]).astype(np.float32); gg = r['g'].astype(np.float32)
ref = dec.run(None, {'z': zz, 'g': gg})[0].astype(np.float32)
old = np.fromfile('/workspace/work/gsvnpu/dec_w96.ref.f32', np.float32)
print('fixture vs old dec_w96.ref.f32', snr(old, ref))
zz.tofile(f'{P}/check_z.f32'); gg.tofile(f'{P}/check_g.f32'); ref.tofile(f'{P}/check_ref.f32')
