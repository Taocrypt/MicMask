"""用 NeriPlayer 官方 Separator（与手机同一流程：每窗响度归一→STFT→.pte→iSTFT→交叉淡化）分离一段音频。
用法：sep.py MODEL.pte SONG_DIR START_S DUR_S OUT.npy [overlap]
打印：模型加载耗时、分离耗时、音频时长、导入后 RSS、峰值 RSS(MB)。"""
import sys, time, resource, os
sys.path.insert(0, os.environ.get("NVS_SRC", "neri-vocal-separation"))
import numpy as np, torch, soundfile as sf
torch.set_num_threads(int(os.environ.get("NT", "2")))
def rss():
    for l in open("/proc/self/status"):
        if l.startswith("VmRSS"): return int(l.split()[1]) / 1024
model, song, st, du, out = sys.argv[1:6]
ov = float(sys.argv[6]) if len(sys.argv) > 6 else 0.06
from nvs.separator import Separator
x, sr = sf.read(os.path.join(song, "mixture.wav"), dtype="float32", always_2d=True)
assert sr == 44100
a, b = int(float(st) * sr), int((float(st) + float(du)) * sr)
x = torch.from_numpy(np.ascontiguousarray(x[a:b].T))
r0 = rss(); t0 = time.time()
s = Separator(model, overlap=ov)
t1 = time.time()
v = s.vocals(x)
t2 = time.time()
np.save(out, v.numpy())
peak = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024
print(f"RESULT model={os.path.basename(model)} song={os.path.basename(song)} audio_s={x.shape[1]/sr:.2f} load_s={t1-t0:.2f} sep_s={t2-t1:.2f} rss_before_load_mb={r0:.0f} peak_rss_mb={peak:.0f} window_s={s.size/sr:.3f}")
