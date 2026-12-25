"""Python reference for MicMask vocal separation V1 (sandbox only).
Cuts a clip, runs the upstream Separator (neri-vocal-separation nvs/separator.py, ExecuTorch on the .pte, 6% overlap),
and also the ORT path (weightless template + .pte as external data) with the same pre/post-processing.
Writes <out>/x.f32 (interleaved stereo float32), <out>/v_et.f32, <out>/v_ort.f32 and meta.json.
Usage: python ref_sep.py <nvs repo> <dir with nvs-m-v1.pte + nvs-m-v1.onnx> <wav> <out> [start_s] [len_s]"""
import sys, time, json, pathlib
import numpy as np, soundfile as sf, torch
nvs, mdir, wav, out = sys.argv[1:5]
st = float(sys.argv[5]) if len(sys.argv) > 5 else 140.0; ln = float(sys.argv[6]) if len(sys.argv) > 6 else 30.0
sys.path.insert(0, nvs)
from nvs.separator import Separator
from nvs.infer import chunk_gain, overlap_add
from nvs.stft import stft_ri, istft_ri
out = pathlib.Path(out); out.mkdir(parents=True, exist_ok=True)
mdir = pathlib.Path(mdir)
x, sr = sf.read(wav, dtype="float32", always_2d=True); assert sr == 44100
x = x[int(st * sr): int((st + ln) * sr)]
x.astype("<f4").tofile(out / "x.f32")
w = torch.from_numpy(np.ascontiguousarray(x.T))
sep = Separator(mdir / "nvs-m-v1.pte", overlap=0.06)
sep.vocals(w[:, :sep.size])
t = time.perf_counter(); v = sep.vocals(w).numpy().T; t_et = time.perf_counter() - t
v.astype("<f4").tofile(out / "v_et.f32")
import onnxruntime as ort
so = ort.SessionOptions(); so.intra_op_num_threads = 2; so.enable_cpu_mem_arena = False; so.enable_mem_pattern = False
s = ort.InferenceSession(str(mdir / "nvs-m-v1.onnx"), so, providers=["CPUExecutionProvider"])
def fn(xx):
    g = chunk_gain(xx)
    y = torch.from_numpy(s.run(None, {"spec": stft_ri(xx * g, 4096, 1024, 2048).contiguous().numpy()})[0])
    return istft_ri(y, sep.size, 4096, 1024) / g
t = time.perf_counter()
with torch.inference_mode():
    vo = overlap_add(fn, w, sep.size, int(sep.size * 0.94), 1).numpy().T
t_ort = time.perf_counter() - t
vo.astype("<f4").tofile(out / "v_ort.f32")
def snr(a, b): return float(10 * np.log10((a.astype(np.float64) ** 2).sum() / max(((a - b).astype(np.float64) ** 2).sum(), 1e-30)))
m = dict(frames=len(x), sec=len(x) / sr, et_s=round(t_et, 2), ort_s=round(t_ort, 2), snr_ort_vs_et=round(snr(v, vo), 2),
         vocal_db=round(float(10 * np.log10((v ** 2).sum() / (x ** 2).sum())), 2), torch_threads=torch.get_num_threads())
json.dump(m, open(out / "meta.json", "w"), indent=1); print(m)
