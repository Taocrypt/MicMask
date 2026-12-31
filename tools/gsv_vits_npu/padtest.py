# Static-shape schemes for vits_dec on CPU fp32, against unpadded dynamic run (ref_<case>.npz audio).
#  A) bucket: pad z with zeros to B frames, crop F*640 samples.
#  B) chunk: fixed window W = core C + left/right context K frames; overlap-crop (hard cut, no crossfade).
import sys, time, numpy as np
from common import *
G = '/workspace/work/gsvnpu'
s = sess(f'{G}/vits_dec.onnx')
def dec(z, g): return s.run(None, {'z': z.astype(np.float32), 'g': g})[0].ravel()
def chunked(z, g, C, K):
    F = z.shape[2]; out = []
    for st in range(0, F, C):
        a, b = st - K, st + C + K
        w = np.zeros((1, 192, C + 2 * K), np.float32)
        lo, hi = max(a, 0), min(b, F)
        w[:, :, lo - a:hi - a] = z[:, :, lo:hi]
        y = dec(w, g)
        out.append(y[K * HOP:(K + min(C, F - st)) * HOP])
    return np.concatenate(out)
def chunked_aligned(z, g, C, K):
    # fixed window W=C+2K, windows never extend past the sequence edges (first starts at 0, last ends at F): no fake padding
    # unless F < W. Keep for each window only its core, crop hard (no crossfade).
    F = z.shape[2]; W = C + 2 * K; assert F >= W
    out = np.zeros(F * HOP, np.float32); st = 0
    while st < F:
        a = min(max(st - K, 0), F - W)          # window start
        y = dec(z[:, :, a:a + W], g)
        e = min(st + C, F) if a + W < F else F  # core end (last window takes everything to F)
        out[st * HOP:e * HOP] = y[(st - a) * HOP:(e - a) * HOP]
        st = e
    return out
mode = sys.argv[1]
for c in CASES:
    r = np.load(f'{G}/ref_{c[0]}.npz'); z, g = r['z'], r['g']; F = z.shape[2]
    ref = dec(z, g)  # dynamic, same session (== split path)
    if mode == 'bucket':
        for B in [F + 1, F + 8, F + 32, ((F + 63) // 64) * 64 + 64]:
            zp = np.zeros((1, 192, B), np.float32); zp[:, :, :F] = z
            y = dec(zp, g)[:F * HOP]
            tail = 32 * HOP
            print(c[0], 'F', F, 'B', B, 'SNR %.1f dB' % snr(ref, y), 'tail0.64s SNR %.1f' % snr(ref[-tail:], y[-tail:]),
                  'body SNR %.1f' % snr(ref[:-tail], y[:-tail]), 'LSD %.3f' % lsd(ref, y), flush=True)
    elif mode == 'chunk2':
        for C, K in [(64, 8), (64, 12), (64, 16), (96, 16), (32, 16)]:
            if F < C + 2 * K: continue
            t0 = time.time(); y = chunked_aligned(z, g, C, K)
            print(c[0], 'F', F, 'aligned chunk C', C, 'K', K, 'W', C + 2 * K, 'SNR %.1f dB LSD %.4f' % (snr(ref, y), lsd(ref, y)), '%.1fs' % (time.time() - t0), flush=True)
    else:
        for C, K in [(64, 4), (64, 8), (64, 16), (128, 16), (32, 16)]:
            t0 = time.time(); y = chunked(z, g, C, K)
            print(c[0], 'F', F, 'chunk C', C, 'K', K, 'W', C + 2 * K, 'SNR %.1f dB LSD %.3f' % (snr(ref, y), lsd(ref, y)), '%.1fs' % (time.time() - t0), flush=True)
