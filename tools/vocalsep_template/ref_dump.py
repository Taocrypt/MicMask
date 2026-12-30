"""逐窗参考（沙盒用，GPL-3.0）：给 Kotlin 前后处理做「回放」核对，nvs-m-v1 / nvs-p-v5 通用（按 .pte 输入的 bin 数选 STFT，同上游 LAYOUTS）。
截一段音频，按上游 overlap_add 的窗起点逐窗：chunk_gain → stft_ri → .pte（ExecuTorch）→ 存每窗模型输入 in_<k>.f32 与输出 out_<k>.f32；
再用上游 Separator.vocals（同一 .pte，6% 重叠）得到整段参考人声 v_et.f32。
Kotlin 单测（VocalSepModelTest.hqReplay）用自己的 STFT 算每窗输入（与 in_k 比 SNR），推理直接返回 out_k，拼出的人声与 v_et 比 SNR。
不含任何权重/音频；输出目录别入库。
用法：python ref_dump.py <nvs 源码目录> <model.pte> <wav> <输出目录> [起点秒] [长度秒] [重叠]"""
import sys, json, time, pathlib
import numpy as np, soundfile as sf, torch
nvs, pte, wav, out = sys.argv[1:5]
st = float(sys.argv[5]) if len(sys.argv) > 5 else 30.0
ln = float(sys.argv[6]) if len(sys.argv) > 6 else 20.0
ov = float(sys.argv[7]) if len(sys.argv) > 7 else 0.06
sys.path.insert(0, nvs)
from nvs.separator import Separator, LAYOUTS
from nvs.infer import chunk_gain
from nvs.stft import stft_ri, istft_ri
torch.set_num_threads(2)
out = pathlib.Path(out); out.mkdir(parents=True, exist_ok=True)
x, sr = sf.read(wav, dtype="float32", always_2d=True); assert sr == 44100
x = np.ascontiguousarray(x[int(st * sr): int((st + ln) * sr)])
x.astype("<f4").tofile(out / "x.f32")
w = torch.from_numpy(np.ascontiguousarray(x.T))
t0 = time.time(); sep = Separator(pte, overlap=ov); load_s = time.time() - t0
method = sep._program.load_method("forward")
_, _, bins, frames = method.metadata.input_tensor_meta(0).sizes()
n_fft, hop = LAYOUTS[bins]; size = sep.size; n = w.shape[1]
step = int(size * (1 - ov))
starts = [0] if n <= size else list(range(0, n - size, step)) + [n - size]
win_s = []
with torch.inference_mode():
    for k, s in enumerate(starts):
        seg = w[:, s:s + size]
        if seg.shape[1] < size: seg = torch.nn.functional.pad(seg, (0, size - seg.shape[1]))
        seg = seg[None]; g = chunk_gain(seg)
        spec = stft_ri(seg * g, n_fft, hop, bins).contiguous()
        t = time.time(); y = method.execute([spec])[0].clone(); win_s.append(round(time.time() - t, 2))
        spec.numpy().astype("<f4").tofile(out / f"in_{k}.f32"); y.numpy().astype("<f4").tofile(out / f"out_{k}.f32")
    t = time.time(); v = sep.vocals(w).numpy().T; sep_s = time.time() - t
v.astype("<f4").tofile(out / "v_et.f32")
m = dict(model=pathlib.Path(pte).name, n_fft=n_fft, hop=hop, bins=bins, frames=frames, size=size, step=step, overlap=ov,
         n=n, starts=starts, load_s=round(load_s, 2), window_exec_s=win_s, separator_s=round(sep_s, 2))
json.dump(m, open(out / "meta.json", "w"), indent=1); print(m)
