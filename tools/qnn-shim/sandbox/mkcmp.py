import sys, numpy as np, onnxruntime as ort
k, f = sys.argv[1], sys.argv[2]
def snr(r, g):
    r = r.astype(np.float64); d = g.astype(np.float64) - r; return 10*np.log10((r*r).sum()/max((d*d).sum(), 1e-30))
mr = np.fromfile(f'/tmp/oq/mk/{k}.mask.ref.f32', np.float32); mh = np.fromfile(f, np.float32)
x = np.load(f'/tmp/oq/mk/{k}.x.npy')
s = ort.InferenceSession('/tmp/oq/mk/tail.onnx', providers=['CPUExecutionProvider'])
vh = s.run(None, {'spec': x, '/mask/Concat_18_output_0': mh.reshape(1, 4, 2048, 256)})[0]
vr = np.fromfile(f'/tmp/oq/mk/{k}.out.ref.f32', np.float32).reshape(vh.shape)
print(f'{k}: mask SNR {snr(mr, mh):.2f} dB, vocal SNR {snr(vr, vh):.2f} dB (rest of graph fp32 CPU)')
