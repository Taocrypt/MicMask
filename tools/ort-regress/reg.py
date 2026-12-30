# CPU 回归：python reg.py <tag> -> out_<tag>.npz + time_<tag>.json；同输入（固定种子），ORT CPU EP，2 线程，ALL 优化（同 App OrtLoad）
import sys, time, json, numpy as np, onnxruntime as ort
tag = sys.argv[1]; rng = np.random.default_rng(1234)
H = '/workspace/projects/11962330-1dce-456a-a00f-86920c8f40b0/work/ortqnn/hub/'
FP = '/workspace/projects/11962330-1dce-456a-a00f-86920c8f40b0/work/fp16/'
def speechish(n):
    x = rng.standard_normal(n).astype(np.float32); k = np.hanning(64).astype(np.float32); k /= k.sum()
    env = np.abs(np.sin(np.arange(n) / 1600.0)).astype(np.float32)
    return (np.convolve(x, k, 'same') * env * 0.3).astype(np.float32)[None]
M = [
  ('hubert_dyn8_1s', H + 'hubert_dyn8.onnx', lambda: {'source': speechish(16000)}, 5),
  ('hubert_dyn8_chunk0.4s', H + 'hubert_dyn8.onnx', lambda: {'source': speechish(6400)}, 8),
  ('rmvpe_q8_128f', H + 'rmvpe_q8.onnx', lambda: {'input': (rng.standard_normal((1, 128, 128)) * 2 - 4).astype(np.float32)}, 5),
  ('gtcrn_frame', '/workspace/work/mm-kx/core/src/main/resources/micmask/gtcrn.onnx', lambda: {'mix': rng.standard_normal((1, 257, 1, 2)).astype(np.float32) * 0.1,
      'conv_cache': np.zeros((2, 1, 16, 16, 33), np.float32), 'tra_cache': np.zeros((2, 3, 1, 1, 16), np.float32), 'inter_cache': np.zeros((2, 1, 33, 16), np.float32)}, 50),
  ('vocalsep_std_folded', FP + 'tpl3/folded.onnx', lambda: {'spec': np.fromfile(FP + 'syn_11.f32', np.float32).reshape(1, 4, 2048, 256)}, 3),
  ('gsv_t2s_decode', '/workspace/work/gsvstream/models/t2s_decode.onnx', lambda: {'xy_pos': rng.standard_normal((1, 1, 512)).astype(np.float32),
      'k_cache': rng.standard_normal((24, 1, 64, 512)).astype(np.float32) * 0.5, 'v_cache': rng.standard_normal((24, 1, 64, 512)).astype(np.float32) * 0.5}, 10),
]
outs = {}; tm = {}
for name, path, mk, reps in M:
    try:
        feed = mk()
        so = ort.SessionOptions(); so.intra_op_num_threads = 2; so.inter_op_num_threads = 1
        so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
        t0 = time.perf_counter(); s = ort.InferenceSession(path, so, providers=['CPUExecutionProvider']); t1 = time.perf_counter()
        r = s.run(None, feed); t2 = time.perf_counter()
        ts = []
        for _ in range(reps): a = time.perf_counter(); s.run(None, feed); ts.append(time.perf_counter() - a)
        for i, o in enumerate(r): outs[f'{name}/{i}'] = np.asarray(o)
        tm[name] = dict(load_s=t1 - t0, first_run_s=t2 - t1, median_run_s=float(np.median(ts)), reps=reps)
        print(tag, name, tm[name], flush=True)
    except Exception as e:
        print(tag, name, 'FAIL', repr(e)[:300], flush=True); tm[name] = dict(error=repr(e)[:300])
np.savez(f'out_{tag}.npz', **outs); json.dump(dict(ort=ort.__version__, t=tm), open(f'time_{tag}.json', 'w'), indent=1)
