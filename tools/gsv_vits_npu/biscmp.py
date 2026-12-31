import sys, numpy as np, onnx
from common import snr
G = '/workspace/work/gsvnpu'; t = sys.argv[1]
m = onnx.load(f'{G}/bis_{t}.onnx', load_external_data=False)
import onnxruntime as ort
s = ort.InferenceSession(f'{G}/bis_{t}.onnx', providers=['CPUExecutionProvider'])
W = 16
r = s.run(None, {'z': np.fromfile(f'{G}/dec_w{W}.in0.f32', np.float32).reshape(1, 192, W), 'g': np.fromfile(f'{G}/dec_w{W}.in1.f32', np.float32).reshape(1, 1024, 1)})
a = np.fromfile(f'{G}/bis_{t}.sim.f32', np.float32); o = 0
for x, out in zip(r, s.get_outputs()):
    n = x.size; y = a[o:o + n].reshape(x.shape); o += n
    e = np.abs(y - x).reshape(x.shape[1], -1).max(1)
    print(t, out.name, x.shape, 'HTPsim vs CPU SNR %.2f dB' % snr(x, y), 'worst ch', int(e.argmax()), 'err %.3g' % e.max(), 'nan', int(np.isnan(y).sum()))
