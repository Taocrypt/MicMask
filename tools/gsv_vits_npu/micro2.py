# micro: conv_pre as Conv1D (ORT QNN EP maps time to W) at several lengths + kernel sizes, for HTP-sim layout bug scan
import numpy as np, onnx, onnxruntime as ort
from onnx import helper, numpy_helper, TensorProto as TP
G = '/workspace/work/gsvnpu'
m = onnx.load(f'{G}/dec_w16.onnx'); init = {t.name: numpy_helper.to_array(t) for t in m.graph.initializer}
n = [x for x in m.graph.node if x.name == '/dec/conv_pre/Conv'][0]; w = init[n.input[1]]; b = init[n.input[2]]
z = np.load(f'{G}/ref_zh-short.npz')['z']
for L, k in [(64, 7), (16, 5), (16, 9), (160, 7)]:
    ww = np.ascontiguousarray(w[:, :, :k]) if k <= 7 else np.concatenate([w, w[:, :, :k - 7]], 2)
    nm = f'L{L}k{k}'
    g = helper.make_graph([helper.make_node('Conv', ['z', 'w', 'b'], ['y'], kernel_shape=[k], pads=[k // 2, k // 2])], nm,
        [helper.make_tensor_value_info('z', TP.FLOAT, [1, 192, L])], [helper.make_tensor_value_info('y', TP.FLOAT, [1, 768, L])],
        [numpy_helper.from_array(ww, 'w'), numpy_helper.from_array(b, 'b')])
    onnx.save(helper.make_model(g, opset_imports=[helper.make_opsetid('', 17)], ir_version=8), f'{G}/mic_{nm}.onnx')
    x = np.ascontiguousarray(z[:, :, :L]); x.tofile(f'{G}/mic_{nm}.in.f32')
    ort.InferenceSession(f'{G}/mic_{nm}.onnx', providers=['CPUExecutionProvider']).run(None, {'z': x})[0].tofile(f'{G}/mic_{nm}.ref.f32')
    print(nm)
