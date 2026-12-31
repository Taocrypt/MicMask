# shared helpers: test cases (real GSV semantic codes + built-in refs), metrics
import struct, numpy as np, onnxruntime as ort
W = '/workspace/work'
CASES = [('zh-short', f'{W}/gsvstream/codes_zh-short.npz', 'calm'),
         ('lead', f'{W}/gsvstream/codes_lead.npz', 'joy'),
         ('zh-long1', f'{W}/gsvstream/codes_zh-long1.npz', 'sad')]
import os
if os.environ.get('CASES'): CASES = [c for c in CASES if c[0] in os.environ['CASES'].split(',')]
HOP = 640  # audio samples per z frame (32 kHz, 50 Hz)

def load_refbin(path):
    b = open(path, 'rb').read()
    n_ssl, n_prompt, n_refer, _ = struct.unpack('<4i', b[8:24]); o = 24
    def take(n):
        nonlocal o
        a = np.frombuffer(b, dtype='<f4', count=n, offset=o); o += n * 4; return a
    take(n_ssl * 768); sv = take(20480).copy(); take(n_prompt)
    return sv, take(n_refer * 1025).reshape(1, 1025, n_refer).copy()

def feeds(case, seed=1234, max_sem=None):
    name, npz, ref = case
    d = np.load(npz); sem = d['sem'].astype(np.int64); ph = d['phones'].astype(np.int64)
    if max_sem: sem = sem[:max_sem]
    sv, refer = load_refbin(f'{W}/gsvbase/stage8/ref/ref_{ref}.refbin')
    T = len(sem)
    noise = (np.random.default_rng(seed).standard_normal((1, 192, 2 * T)) * 0.5).astype(np.float32)
    return {'codes': sem.reshape(1, 1, -1), 'text_seq': ph[None], 'refer': refer, 'sv_emb': sv[None], 'noise': noise}

def sess(path, threads=2, opt=ort.GraphOptimizationLevel.ORT_ENABLE_ALL):
    so = ort.SessionOptions(); so.intra_op_num_threads = threads; so.graph_optimization_level = opt; so.enable_cpu_mem_arena = False
    return ort.InferenceSession(path, so, providers=['CPUExecutionProvider'])

def snr(ref, x):
    ref = np.asarray(ref, np.float64).ravel(); x = np.asarray(x, np.float64).ravel()
    n = min(len(ref), len(x)); ref, x = ref[:n], x[:n]
    return 10 * np.log10((ref ** 2).sum() / max(((ref - x) ** 2).sum(), 1e-30))

def logmel(x, sr=32000, n_fft=2048, hop=320, n_mels=128):
    x = np.asarray(x, np.float64).ravel()
    win = np.hanning(n_fft + 1)[:-1]
    nfr = 1 + max(0, (len(x) - n_fft) // hop)
    fr = np.stack([x[i * hop:i * hop + n_fft] * win for i in range(nfr)])
    S = np.abs(np.fft.rfft(fr, axis=1)) ** 2
    f = np.fft.rfftfreq(n_fft, 1 / sr)
    mel = lambda h: 2595 * np.log10(1 + h / 700); imel = lambda m: 700 * (10 ** (m / 2595) - 1)
    pts = imel(np.linspace(mel(0), mel(sr / 2), n_mels + 2))
    fb = np.zeros((n_mels, len(f)))
    for i in range(n_mels):
        l, c, r = pts[i:i + 3]
        fb[i] = np.clip(np.minimum((f - l) / (c - l + 1e-9), (r - f) / (r - c + 1e-9)), 0, None)
    return 10 * np.log10(S @ fb.T + 1e-10)

def lsd(ref, x):
    """log-mel spectral distance (dB, RMS over bins, mean over frames) - same metric family as gsv_vits_int8.py"""
    n = min(len(np.ravel(ref)), len(np.ravel(x)))
    a, b = logmel(np.ravel(ref)[:n]), logmel(np.ravel(x)[:n])
    return float(np.mean(np.sqrt(np.mean((a - b) ** 2, axis=1))))
