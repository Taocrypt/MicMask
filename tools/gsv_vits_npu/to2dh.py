# Rewrite vits_dec (1-D convs) into explicit 2-D NCHW with time on H (kernel [k,1]) for QNN HTP.
# Why: HTP sim (QAIRT 2.53, SM8650) computes Conv with kernel [1,7] (time on W — what ORT QNN EP does with Conv1D) wrong
# (conv_pre 7.7 dB), the same conv as [7,1] is right (73 dB).
# usage: to2dh.py <in.onnx> <out.onnx> [W]    (W: fix time length; omit = keep dynamic)
import sys, numpy as np, onnx
from onnx import helper, numpy_helper, TensorProto as TP
src, dst = sys.argv[1], sys.argv[2]; W = int(sys.argv[3]) if len(sys.argv) > 3 else None
m = onnx.load(src); g = m.graph
inits = {t.name: t for t in g.initializer}
def a(n, k, d=None):
    for x in n.attribute:
        if x.name == k: return helper.get_attribute_value(x)
    return d
newn = []
newn.append(helper.make_node('Unsqueeze', ['z', 'ax3'], ['z4']))
newn.append(helper.make_node('Unsqueeze', ['g', 'ax3'], ['g4']))
ren = {'z': 'z4', 'g': 'g4'}
done_w = set()
for n in g.node:
    ins = [ren.get(x, x) for x in n.input]
    if n.op_type in ('Conv', 'ConvTranspose'):
        wn = n.input[1]
        if wn not in done_w:
            t = inits[wn]; arr = numpy_helper.to_array(t); t.CopyFrom(numpy_helper.from_array(arr[..., None], wn)); done_w.add(wn)
        k = a(n, 'kernel_shape'); p = a(n, 'pads', [0, 0]); d = a(n, 'dilations', [1]); s = a(n, 'strides', [1]); grp = a(n, 'group', 1)
        attrs = dict(kernel_shape=[k[0], 1], pads=[p[0], 0, p[1], 0], dilations=[d[0], 1], strides=[s[0], 1], group=grp)
        op = a(n, 'output_padding')
        if op: attrs['output_padding'] = [op[0], 0]
        newn.append(helper.make_node(n.op_type, ins, list(n.output), name=n.name, **attrs))
    elif n.op_type in ('LeakyRelu', 'Add', 'Div', 'Tanh', 'Mul', 'Constant'):
        nn = helper.make_node(n.op_type, ins, list(n.output), name=n.name); nn.attribute.extend(n.attribute); newn.append(nn)
    else:
        raise SystemExit(f'unhandled op {n.op_type} {n.name}')
out = g.output[0].name
for nn in newn:
    nn.output[:] = [o + '_4d' if o == out else o for o in nn.output]
newn.append(helper.make_node('Squeeze', [out + '_4d', 'ax3'], [out]))
g.initializer.append(numpy_helper.from_array(np.array([3], np.int64), 'ax3'))
del g.node[:]; g.node.extend(newn)
if W:
    d = g.input[0].type.tensor_type.shape.dim[2]; d.ClearField('dim_param'); d.dim_value = W
    for k, v in enumerate([1, 1, W * 640]):
        dd = g.output[0].type.tensor_type.shape.dim[k]; dd.ClearField('dim_param'); dd.dim_value = v
onnx.save(m, dst); print('saved', dst, len(newn))
