# micro models of conv_pre for HTP-sim: c1d (as exported), c2w (time on W, kernel [1,7]), c2h (time on H, kernel [7,1])
import numpy as np, onnx
from onnx import helper, numpy_helper, TensorProto as TP
G = '/workspace/work/gsvnpu'
m = onnx.load(f'{G}/dec_w16.onnx'); init = {t.name: numpy_helper.to_array(t) for t in m.graph.initializer}
n = [x for x in m.graph.node if x.name == '/dec/conv_pre/Conv'][0]
w = init[n.input[1]]; b = init[n.input[2]] if len(n.input) > 2 else np.zeros(w.shape[0], np.float32)
z = np.fromfile(f'{G}/dec_w16.in0.f32', np.float32).reshape(1, 192, 16)
def save(name, nodes, inits, ishape, oshape):
    g = helper.make_graph(nodes, name, [helper.make_tensor_value_info('z', TP.FLOAT, ishape)], [helper.make_tensor_value_info('y', TP.FLOAT, oshape)],
                          [numpy_helper.from_array(v, k) for k, v in inits.items()])
    onnx.save(helper.make_model(g, opset_imports=[helper.make_opsetid('', 17)], ir_version=8), f'{G}/mic_{name}.onnx')
save('c1d', [helper.make_node('Conv', ['z', 'w', 'b'], ['y'], kernel_shape=[7], pads=[3, 3])], {'w': w, 'b': b}, [1, 192, 16], [1, 768, 16])
save('c2w', [helper.make_node('Conv', ['z', 'w', 'b'], ['y'], kernel_shape=[1, 7], pads=[0, 3, 0, 3])], {'w': w[:, :, None, :], 'b': b}, [1, 192, 1, 16], [1, 768, 1, 16])
save('c2h', [helper.make_node('Conv', ['z', 'w', 'b'], ['y'], kernel_shape=[7, 1], pads=[3, 0, 3, 0])], {'w': w[:, :, :, None], 'b': b}, [1, 192, 16, 1], [1, 768, 16, 1])
# no-bias variant and k=3 variant
save('c1d_k3', [helper.make_node('Conv', ['z', 'w', 'b'], ['y'], kernel_shape=[3], pads=[1, 1])], {'w': w[:, :, 2:5].copy(), 'b': b}, [1, 192, 16], [1, 768, 16])
import onnxruntime as ort
for k in ['c1d', 'c2w', 'c2h', 'c1d_k3']:
    s = ort.InferenceSession(f'{G}/mic_{k}.onnx', providers=['CPUExecutionProvider'])
    s.run(None, {'z': z.reshape(s.get_inputs()[0].shape)})[0].astype(np.float32).tofile(f'{G}/mic_{k}.ref.f32')
print('w', w.shape, 'absmax w', np.abs(w).max(), 'b', np.abs(b).max())
