# 在仓库根目录运行：python tools/rvcstudio_f0_golden.py（需 numpy）
# 生成 F0Cleanup 的参考值：三个函数逐行复制自 rvc-ui- tools/fast_rtrvc.py（preserve_unvoiced = True）
import numpy as np

class Gate:
    def __init__(self): self._conf_pitch_ref_semi = None; self._conf_ref_stale_blocks = 0
    def _gate_rmvpe_f0_by_conf(self, f0, max_prob):
        out = f0.astype(np.float32, copy=True)
        hi_mask = (out > 50.0) & (max_prob >= 0.12)
        if np.any(hi_mask):
            cur_ref = float(np.median(12.0 * np.log2(out[hi_mask])))
            ref_semi = cur_ref
            self._conf_pitch_ref_semi = cur_ref
            self._conf_ref_stale_blocks = 0
        else:
            self._conf_ref_stale_blocks += 1
            if self._conf_ref_stale_blocks > 8:
                self._conf_pitch_ref_semi = None
            ref_semi = self._conf_pitch_ref_semi
        if ref_semi is None:
            return out, 0
        voiced = out > 0.0
        lo_mask = voiced & (max_prob < 0.10)
        if not np.any(lo_mask):
            return out, 0
        semi = np.where(voiced, 12.0 * np.log2(np.maximum(out, 1.0)), 0.0)
        diff = semi - ref_semi
        bad = lo_mask & ((diff < -5.8) | (np.abs(diff) > 8.5) | ((max_prob < 0.050) & (np.abs(diff) > 5.0)))
        gated = int(np.count_nonzero(bad))
        if gated > 0:
            out[bad] = 0.0
        return out, gated

def _bridge_short_unvoiced(f0, max_gap=3):
    out = f0.astype(np.float32, copy=True)
    n = out.shape[0]
    if n < 3:
        return out
    i = 0
    while i < n:
        if out[i] > 0.0:
            i += 1
            continue
        j = i
        while j < n and out[j] <= 0.0:
            j += 1
        gap = j - i
        if i > 0 and j < n and gap <= max_gap:
            left_f, right_f = float(out[i - 1]), float(out[j])
            if left_f > 20.0 and right_f > 20.0:
                if abs(12.0 * np.log2(right_f / left_f)) <= 5.0:
                    for k in range(gap):
                        alpha = (k + 1.0) / (gap + 1.0)
                        out[i + k] = left_f + alpha * (right_f - left_f)
        i = j
    return out

def _clean_f0_spikes(f0):
    n = f0.shape[0]
    if n < 5:
        return f0
    out = f0.astype(np.float32, copy=True)
    valid = out > 20.0
    if int(np.count_nonzero(valid)) < 5:
        return out
    semi = np.where(valid, 12.0 * np.log2(np.maximum(out, 1.0)), 0.0)
    for i in range(2, n - 2):
        if not (valid[i - 1] and valid[i] and valid[i + 1]):
            continue
        left = 0.5 * (semi[i - 2] + semi[i - 1]) if valid[i - 2] else semi[i - 1]
        right = 0.5 * (semi[i + 1] + semi[i + 2]) if valid[i + 2] else semi[i + 1]
        if abs(left - right) <= 3.5:
            ref = 0.5 * (left + right)
            if abs(semi[i] - ref) >= 5.5:
                semi[i] = ref
                out[i] = float(2.0 ** (ref / 12.0))
    for i in range(1, n - 3):
        if not (valid[i - 1] and valid[i] and valid[i + 1] and valid[i + 2]):
            continue
        if abs(semi[i - 1] - semi[i + 2]) <= 3.5:
            ref = 0.5 * (semi[i - 1] + semi[i + 2])
            if abs(semi[i] - ref) >= 6.0 and abs(semi[i + 1] - ref) >= 6.0:
                s1 = semi[i - 1] + (semi[i + 2] - semi[i - 1]) / 3.0
                s2 = semi[i - 1] + 2.0 * (semi[i + 2] - semi[i - 1]) / 3.0
                semi[i], semi[i + 1] = s1, s2
                out[i] = float(2.0 ** (s1 / 12.0))
                out[i + 1] = float(2.0 ** (s2 / 12.0))
    return out

def blocks(nblk=40, n=103):
    """与 F0CleanupTest.goldenBlocks() 相同：LCG 生成的浊音段 / 断点 / 八度跳变 / 半频塌陷 / 静音块"""
    s = 777
    def r():
        nonlocal s; s = (s * 1103515245 + 12345) % 2147483648; return s / 2147483648
    out = []
    for b in range(nblk):
        base = 120.0 + 200.0 * r()
        f0 = np.zeros(n, np.float32); conf = np.zeros(n, np.float32)
        silent = r() < 0.15
        for i in range(n):
            u = r()
            if silent: f0[i] = 0.0; conf[i] = 0.02 * u; continue
            f = base * (1.0 + 0.03 * (r() - 0.5)); c = 0.2 + 0.7 * r()
            if u < 0.10: f = 0.0; c = 0.02
            elif u < 0.14: f = f * 2.0
            elif u < 0.18: f = f * 0.5
            elif u < 0.26: f = f * 0.5; c = 0.03 + 0.08 * r()
            elif u < 0.30: c = 0.03 + 0.08 * r()
            f0[i] = f; conf[i] = c
        out.append((f0, conf))
    return out

g = Gate(); res = []
for f0, conf in blocks():
    a, _ = g._gate_rmvpe_f0_by_conf(f0, conf)
    a = _bridge_short_unvoiced(a, 3)
    a = _clean_f0_spikes(a)
    res.append(a)
with open('core/src/test/resources/f0_golden.txt', 'w') as fo:
    fo.write('# numpy %s, gate -> bridge -> spikes per 103-frame block, state carried across 40 blocks\n' % np.__version__)
    fo.write('\n'.join('%.4f' % v for a in res for v in a.tolist()) + '\n')
print(sum(int((a == 0).sum()) for a in res), 'zeros')
