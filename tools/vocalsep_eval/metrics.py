"""对 sep.py 的输出算指标。用法：metrics.py SONG_DIR START_S DUR_S EST.npy [EST2.npy ...]  → 每个 EST 打印一行 JSON。
指标定义（尽量与 neri-vocal-separation scripts/eval/songs.py 一致，提交 f957f88）：
  usdr_v / usdr_a：整段 SDR（人声 / 伴奏），10log10(|ref|^2/|ref-est|^2)，即官方 uSDR。
  museval_sdr_v/a、museval_sir_a：museval 0.4.1（BSS-eval v4，1 s 窗/1 s 步，帧中位数），只算每首 30–90 s 这一段（环境变量 MUSEVAL_SPAN）；伴奏 SIR 反映伴奏里的人声残留。
  missing / added：官方 Clean()：人声在唱的帧里，伴奏 512 带 mel(4096/1024) dB 谱中可听格子（>-35 dB）的平均欠缺 / 多出，dB（官方表中 Missing / Residual）。
  hf_less：官方齿音指标：人声 6–16 kHz 能量高过伴奏的帧里，伴奏在 6–16 kHz 的平均损失 dB（官方 Treble loss under vocal treble）。
  voc_4_10k_loss：补充：参考人声 4–10 kHz 能量 >= 该段最大值 -30 dB 的帧里，估计人声 4–10 kHz 能量比参考低多少 dB（只计欠缺，帧平均）。
"""
import sys, json, os
sys.path.insert(0, os.environ.get("NVS_SRC", "neri-vocal-separation"))
import numpy as np, torch, soundfile as sf
from nvs.evaluation import Clean
SR = 44100
song, st, du = sys.argv[1], float(sys.argv[2]), float(sys.argv[3])
a, b = int(st * SR), int((st + du) * SR)
rd = lambda n: torch.from_numpy(np.ascontiguousarray(sf.read(os.path.join(song, n + ".wav"), dtype="float32", always_2d=True)[0][a:b].T))
mix, voc = rd("mixture"), rd("vocals")
acc = mix - voc
win = torch.hann_window(4096)
hz = torch.arange(2049) * SR / 4096
def band(w, lo, hi):
    m = (hz >= lo) & (hz < hi)
    return torch.stft(w, 4096, 1024, window=win, return_complex=True)[:, m].abs().pow(2).mean((0, 1)) + 1e-9
hv, ha = band(voc, 6000, 16000), band(acc, 6000, 16000)
sib = (hv > ha) & (hv > hv.max() * 1e-3)
rv = band(voc, 4000, 10000); act = rv > rv.max() * 1e-3
clean = Clean(torch.device("cpu"))
sdr = lambda e, r: float(10 * torch.log10(r.pow(2).sum() / (r - e).pow(2).sum()))
import museval
for p in sys.argv[4:]:
    est = torch.from_numpy(np.load(p))[:, : mix.shape[1]]
    ea = mix - est
    added, missing = clean(ea, acc, voc)
    gap = 10 * torch.log10(band(ea, 6000, 16000) / ha)[sib]
    vg = 10 * torch.log10(band(est, 4000, 10000) / rv)[act]
    # museval 只在 [MS, MS+ML) 秒这一段上算（整曲 float64 BSS-eval 在 2 核/3 GB 沙盒会被 OOM 杀掉）
    ms, ml = (int(float(x) * SR) for x in os.environ.get("MUSEVAL_SPAN", "30,60").split(","))
    sl = slice(ms, ms + ml)
    refs = np.stack([voc[:, sl].T.numpy(), acc[:, sl].T.numpy()]).astype(np.float64)
    ests = np.stack([est[:, sl].T.numpy(), ea[:, sl].T.numpy()]).astype(np.float64)
    S, I, N, A = museval.evaluate(refs, ests, win=SR, hop=SR)
    med = lambda x: float(np.nanmedian(x))
    print(json.dumps({"song": os.path.basename(song), "est": os.path.basename(p), "usdr_v": sdr(est, voc), "usdr_a": sdr(ea, acc),
        "museval_sdr_v": med(S[0]), "museval_sdr_a": med(S[1]), "museval_sir_a": med(I[1]), "museval_sir_v": med(I[0]),
        "missing": missing, "added": added, "hf_less": float(-gap.clamp_max(0).mean()), "voc_4_10k_loss": float(-vg.clamp_max(0).mean())}, ensure_ascii=False), flush=True)
