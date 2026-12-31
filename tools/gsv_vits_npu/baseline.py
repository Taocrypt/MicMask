# refs via split path (head -> dec; split == full vits_f32 at 109.7 dB, checked on zh-short), low-RAM: one session at a time.
# saves /workspace/work/gsvnpu/ref_<case>.npz: z,g (seed 1234), audio, audio_seed2 (noise seed 999 = natural variation yardstick)
import sys, time, gc, numpy as np
from common import *
G = '/workspace/work/gsvnpu'
R = {c[0]: {} for c in CASES}
s = sess(f'{G}/vits_head.onnx')
for c in CASES:
    t0 = time.time(); z, g = s.run(None, feeds(c)); R[c[0]]['t_head'] = time.time() - t0; R[c[0]].update(z=z, g=g)
    R[c[0]]['z2'] = s.run(None, feeds(c, seed=999))[0]
del s; gc.collect()
s = sess(f'{G}/vits_dec.onnx')
for c in CASES:
    r = R[c[0]]; t0 = time.time(); a = s.run(None, {'z': r['z'], 'g': r['g']})[0]; r['t_dec'] = time.time() - t0
    a2 = s.run(None, {'z': r['z2'], 'g': r['g']})[0]
    np.savez(f'{G}/ref_{c[0]}.npz', audio=a, z=r['z'], g=r['g'], audio_seed2=a2)
    print(c[0], 'z', r['z'].shape, 'audio', a.shape, 'head %.2fs dec %.2fs' % (r['t_head'], r['t_dec']),
          'seed2 SNR %.2f LSD %.2f' % (snr(a, a2), lsd(a, a2)), flush=True)
