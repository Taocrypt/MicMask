import json, numpy as np
a = np.load('out_129.npz'); b = np.load('out_132.npz'); ta = json.load(open('time_129.json')); tb = json.load(open('time_132.json'))
print('ORT', ta['ort'], 'vs', tb['ort'])
for k in a.files:
    x = a[k].astype(np.float64); y = b[k].astype(np.float64) if k in b.files else None
    if y is None: print(k, 'missing in new'); continue
    d = y - x; snr = 10*np.log10((x*x).sum() / max((d*d).sum(), 1e-300)); print(f'{k:28s} SNR {snr:7.1f} dB  maxabs {np.abs(d).max():.3g}  bitexact {np.array_equal(a[k], b[k])}')
for n in ta['t']:
    A, B = ta['t'][n], tb['t'].get(n, {})
    if 'error' in A or 'error' in B: print(n, A.get('error'), B.get('error')); continue
    print(f"{n:24s} load {A['load_s']:.2f}->{B['load_s']:.2f}s  first {A['first_run_s']*1e3:.0f}->{B['first_run_s']*1e3:.0f}ms  median {A['median_run_s']*1e3:.1f}->{B['median_run_s']*1e3:.1f}ms")
