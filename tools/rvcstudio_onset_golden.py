# 在仓库根目录运行：python tools/rvcstudio_onset_golden.py（需 torch）
# 生成 OnsetBoost 的 torch 参考值：逐行复制 rvc-ui- tools/fast_rtrvc.py 的 _speech_onsets，额外返回 db（amount=1）
import math, torch, torch.nn.functional as F
def speech_onsets_db(source):
    x = source.float().unsqueeze(1)
    def mean(t, width): return F.avg_pool1d(t, width, 1, width // 2, count_include_pad=False)
    def unit(t): return t.clamp(0., 1.)
    low = mean(mean(x, 9), 7)
    parts = torch.cat((x, low, x - low), 1)
    power = F.avg_pool1d(parts.square(), 160, 80, 40, count_include_pad=False)
    level, body, noise = (10. * torch.log10(power + 1.e-11)).split(1, dim=1)
    level = level.clamp_min(-85.)
    smooth = mean(level, 3)
    near = F.max_pool1d(smooth, 31, 1, 15)
    weak = unit((near - level - 4.) / 12.)
    rise = smooth - F.pad(smooth, (4, 0), mode="replicate")[..., :-4]
    change = noise - mean(noise.clamp_min(-85.), 13)
    burst = unit((change + .3) / 6.) * unit((noise - body + 27.) / 17.)
    voiced = unit((body - noise - 1.) / 11.)
    audible = unit((level + 69.) / 16.) * unit((near + 48.) / 16.)
    attack = F.max_pool1d(unit((rise - 2.) / 13.), 7, 1, 3)
    gain = audible * weak * (1.8 * voiced + 5. * attack + 3. * burst)
    db = F.interpolate(mean(gain, 5), size=x.size(-1), mode="linear", align_corners=False)
    return db.squeeze()
def signal(n=16320):
    s = 12345; out = [0.0]*n
    def rnd():
        nonlocal s; s = (s * 1103515245 + 12345) % 2147483648; return s / 2147483648 * 2 - 1
    for i in range(n):
        t = i / 16000; v = 0.0
        if 3200 <= i < 3520 or 9000 <= i < 9300: v += 0.008 * rnd()        # 弱擦音字头
        if 3520 <= i < 7000 or 9300 <= i < 14000:                             # 元音
            v += 0.15 * sum(math.sin(2*math.pi*180*h*t)/h for h in range(1, 7))
        if 7000 <= i < 9000: v += 0.002 * rnd()                               # 气口
        if 14000 <= i < 14600: v += 0.03 * math.sin(2*math.pi*250*t)          # 弱鼻音尾
        out[i] = v
    return out
x = torch.tensor(signal(), dtype=torch.float32).unsqueeze(0)
db = speech_onsets_db(x)
with open('core/src/test/resources/onset_golden.txt', 'w') as f:
    f.write('# torch %s, _speech_onsets db (amount=1), every 8th sample of OnsetBoostTest.goldenSignal()\n' % torch.__version__)
    f.write('\n'.join('%.5f' % v for v in db[::8].tolist()) + '\n')
print(float(db.max()), int((db > 0.5).sum()))
