#!/usr/bin/env python3
"""M5 codec 流式对拍：同一串码按 4 帧一块、状态逐块带下去，存每块波形和若干块的状态。
  run <model.onnx> <out.npz> [--static] [--codes zh_long_codes.npy] [--fp16io]
  cmp <ref.npz> <test.npz> [...]
--static：past 固定 71（开头补零），对应 m5npu_make.py 的静态图。
"""
import sys, json, argparse, numpy as np
CM = json.load(open("/workspace/work/m5lite/codec_cached.json"))
SNAP = (0, 5, 17, 18, 30, 60, 89)
INV_FREQ = 10000.0 ** (-np.arange(32) / 32.0)
def rope_inputs(off, fr=4, pl=71, win=72):
    """CPU 侧算 RoPE cos/sin（fp64→fp32）和加性掩码；Kotlin 照抄即可"""
    pos = off + np.arange(fr); ang = pos[:, None] * INV_FREQ[None]; e = np.concatenate([ang, ang], 1)
    kpos = off - pl + np.arange(pl + fr); d = pos[:, None] - kpos[None]
    mask = np.where((d >= 0) & (d < win) & (kpos[None] >= 0), 0.0, -1e4).astype(np.float32)
    return {"rope_cos": np.cos(e).astype(np.float32)[None, None], "rope_sin": np.sin(e).astype(np.float32)[None, None], "attn_mask": mask}
def run(a):
    import onnxruntime as ort
    so = ort.SessionOptions(); so.intra_op_num_threads = 2; so.enable_cpu_mem_arena = False
    import os
    if os.environ.get('ORT_OPT') == '0': so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
    s = ort.InferenceSession(a.model, so, providers=["CPUExecutionProvider"])
    itype = {i.name: i.type for i in s.get_inputs()}
    codes = np.load(a.codes); T = len(codes) // 4 * 4
    P = 71 if a.static else 0
    past = np.zeros((8, 2, 1, 16, P, 64), np.float32); st = [np.zeros(x["shape"], np.float32) for x in CM["states"]]
    aud, snaps = [], {}
    for k in range(T // 4):
        c = np.ascontiguousarray(codes[4*k:4*k+4].T[None])
        feed = dict(zip(CM["inputs"], [c, np.array([4*k], np.int64), past] + st))
        if len(s.get_inputs()[[i.name for i in s.get_inputs()].index("past")].shape) == 4: feed["past"] = past.reshape(16, 16, 71, 64)
        if "rope_cos" in itype:
            feed.pop("offset"); feed.update(rope_inputs(4*k))
        for n, v in feed.items():
            if "float16" in itype[n] and v.dtype == np.float32: feed[n] = v.astype(np.float16)
        out = [o.astype(np.float32) for o in s.run(None, feed)]
        if not a.static and out[1].shape[4] < 71 and False: pass
        past, st = out[1].reshape(8, 2, 1, 16, -1, 64), out[2:]
        aud.append(out[0].reshape(-1))
        if k in SNAP:
            pp = past if past.shape[4] == 71 else np.concatenate([np.zeros((8,2,1,16,71-past.shape[4],64),np.float32), past], 4)
            snaps[f"past_{k}"] = pp
            for j, x in enumerate(st): snaps[f"conv{j}_{k}"] = x
    np.savez(a.out, audio=np.stack(aud), **snaps)
    print("saved", a.out, len(aud), "chunks")
def snr(r, t):
    e = np.sum((r - t) ** 2); return 10 * np.log10(np.sum(r ** 2) / max(e, 1e-30))
def cmp(a):
    R = np.load(a.files[0])
    for f in a.files[1:]:
        X = np.load(f); ra, xa = R["audio"], X["audio"]
        per = np.array([snr(ra[i], xa[i]) for i in range(len(ra))])
        q = [np.mean(per[i:i+15]) for i in range(0, len(per), 15)]
        print(f"== {f} vs {a.files[0]}\n audio 全段 SNR {snr(ra.ravel(), xa.ravel()):.2f} dB；逐块 中位 {np.median(per):.2f} 最低 {per.min():.2f}（块 {per.argmin()}）；每 15 块均值 " + " ".join(f"{v:.1f}" for v in q))
        for k in SNAP:
            if f"past_{k}" not in R: continue
            # 有效 KV：块 k 之后有效长度 min(4(k+1),71)
            n = min(4 * (k + 1), 71)
            ps = snr(R[f"past_{k}"][..., -n:, :], X[f"past_{k}"][..., -n:, :])
            cs = [snr(R[f"conv{j}_{k}"], X[f"conv{j}_{k}"]) for j in range(21)]
            print(f"  块 {k:3d}: KV SNR {ps:6.2f}  卷积状态 SNR 最低 {min(cs):6.2f} 中位 {np.median(cs):6.2f}")
p = argparse.ArgumentParser(); p.add_argument("mode"); p.add_argument("files", nargs="*"); p.add_argument("--static", action="store_true")
p.add_argument("--codes", default="/workspace/work/m5npu/zh_long_codes.npy")
a = p.parse_args()
if a.mode == "run": a.model, a.out = a.files; run(a)
else: cmp(a)
