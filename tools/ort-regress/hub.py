import sys, numpy as np, onnxruntime as ort
tag=sys.argv[1]; rng=np.random.default_rng(1234)
x=rng.standard_normal(16000).astype(np.float32); k=np.hanning(64).astype(np.float32); k/=k.sum()
env=np.abs(np.sin(np.arange(16000)/1600.0)).astype(np.float32); x=(np.convolve(x,k,'same')*env*0.3).astype(np.float32)[None]
o={}
for lv,L in [('dis',ort.GraphOptimizationLevel.ORT_DISABLE_ALL),('basic',ort.GraphOptimizationLevel.ORT_ENABLE_BASIC),('ext',ort.GraphOptimizationLevel.ORT_ENABLE_EXTENDED),('all',ort.GraphOptimizationLevel.ORT_ENABLE_ALL)]:
    for th in (1,2):
        so=ort.SessionOptions(); so.graph_optimization_level=L; so.intra_op_num_threads=th
        s=ort.InferenceSession('/workspace/projects/11962330-1dce-456a-a00f-86920c8f40b0/work/ortqnn/hub/hubert_dyn8.onnx',so,providers=['CPUExecutionProvider'])
        o[f'{lv}_t{th}']=s.run(None,{'source':x})[0]
np.savez(f'hub_{tag}.npz',**o); print(tag,'ok')
