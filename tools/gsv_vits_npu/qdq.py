# Full-graph QDQ of vits_dec for QNN HTP (onnxruntime.quantization QNN config), evaluate on ORT CPU vs fp32.
# usage: qdq.py <a8w8|a16w8> [calW=48] [src=vits_dec|vits_dec_h]
# Calibration: z windows (W frames, stride W/2) from the 3 cases' z and seed-2 z (head outputs) -> in-sample (only 3 utterances available).
import sys, gc, numpy as np, onnx
from onnxruntime.quantization import CalibrationDataReader, QuantType, quantize
from onnxruntime.quantization.execution_providers.qnn import get_qnn_qdq_config
from common import *
G = '/workspace/work/gsvnpu'
kind = sys.argv[1]; W = int(sys.argv[2]) if len(sys.argv) > 2 else 48; SRC = sys.argv[3] if len(sys.argv) > 3 else 'vits_dec'
act = {'a8w8': QuantType.QUInt8, 'a16w8': QuantType.QUInt16}[kind]
class R(CalibrationDataReader):
    def __init__(self):
        self.f = []
        for c in CASES:
            r = np.load(f'{G}/ref_{c[0]}.npz'); z = r['z']
            for st in range(0, z.shape[2] - W + 1, W * 2):
                self.f.append({'z': np.ascontiguousarray(z[:, :, st:st + W]), 'g': r['g']})
        self.it = iter(self.f); print('calib windows', len(self.f), flush=True)
    def get_next(self): return next(self.it, None)
    def __len__(self): return len(self.f)
    def set_range(self, start_index, end_index): self.it = iter(self.f[start_index:end_index])
cfg = get_qnn_qdq_config(f'{G}/{SRC}.onnx', R(), activation_type=act, weight_type=QuantType.QInt8, per_channel=True, stride=1)
out = f'{G}/dec_{kind}' + ('' if SRC == 'vits_dec' else SRC.replace('vits_dec', '')) + '.onnx'
quantize(f'{G}/{SRC}.onnx', out, cfg); gc.collect()
s = sess(out)
for c in CASES:
    r = np.load(f'{G}/ref_{c[0]}.npz'); y = s.run(None, {'z': r['z'], 'g': r['g']})[0].ravel(); ref = r['audio'].ravel()
    print(kind, c[0], 'SNR %.2f dB  LSD %.3f dB  (seed-change LSD %.2f)' % (snr(ref, y), lsd(ref, y), lsd(ref, r['audio_seed2'])), flush=True)
