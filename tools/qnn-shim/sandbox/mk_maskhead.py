import sys, os, numpy as np, onnx, onnxruntime as ort
from onnx import helper, TensorProto
sys.path.insert(0,'/workspace/projects/11962330-1dce-456a-a00f-86920c8f40b0/work/fp16'); sys.path.insert(0,'/workspace/projects/11962330-1dce-456a-a00f-86920c8f40b0/work/gelu7')
os.chdir('/workspace/projects/11962330-1dce-456a-a00f-86920c8f40b0/work/fp16')
from sim import load_inputs, snr
from variants import rewrite
FOLD='tpl3/folded.onnx'; MASK='/mask/Concat_18_output_0'
m=onnx.load(FOLD); g=m.graph
prod={o:n for n in g.node for o in n.output}
init={t.name for t in g.initializer}
mnodes=[n for n in g.node if n.name.startswith('/mask/')]
mouts={o for n in mnodes for o in n.output}
ins=sorted({i for n in mnodes for i in n.input if i and i not in mouts and i not in init})
print('mask inputs', ins, 'nodes', len(mnodes))
# full model with extra outputs
for nm in ins+[MASK]: g.output.extend([helper.make_tensor_value_info(nm, TensorProto.FLOAT, None)])
so=ort.SessionOptions(); so.intra_op_num_threads=2
s=ort.InferenceSession(m.SerializeToString(),so,providers=['CPUExecutionProvider'])
xs=load_inputs()
os.chdir('/tmp/oq/mk')
names=[o.name for o in s.get_outputs()]
for k in ('syn11','syn23','mus0'):
    r=dict(zip(names,s.run(None,{s.get_inputs()[0].name:xs[k]})))
    for j,nm in enumerate(ins): r[nm].astype(np.float32).tofile(f'{k}.in{j}.f32'); print(k,nm,r[nm].shape)
    r[MASK].astype(np.float32).tofile(f'{k}.mask.ref.f32'); r[names[0]].astype(np.float32).tofile(f'{k}.out.ref.f32'); print(k,'mask',r[MASK].shape,'out',names[0],r[names[0]].shape)
    np.save(f'{k}.x.npy', xs[k])
# subgraph mask head (native Gelu) and as-mask variant
onnx.utils.extract_model(os.path.join('/workspace/projects/11962330-1dce-456a-a00f-86920c8f40b0/work/fp16',FOLD),'mask_n.onnx',ins,[MASK])
mm=onnx.load('mask_n.onnx'); n=rewrite(mm,'as_split',None); print('as rewrites',n); onnx.save(mm,'mask_as.onnx')
# tail: MASK (+ whatever else) -> model output
m2=onnx.load(os.path.join('/workspace/projects/11962330-1dce-456a-a00f-86920c8f40b0/work/fp16',FOLD))
tn=[n for n in m2.graph.node]
print('graph out', [o.name for o in m2.graph.output])
