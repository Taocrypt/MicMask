import sys,time,numpy as np,onnxruntime as ort
H='/workspace/projects/11962330-1dce-456a-a00f-86920c8f40b0/work/ortqnn/hub/'
rng=np.random.default_rng(1)
for name,f,feed in [('hubert1s',H+'hubert_dyn8.onnx',{'source':rng.standard_normal((1,16000)).astype(np.float32)*0.1}),('rmvpe',H+'rmvpe_q8.onnx',{'input':rng.standard_normal((1,128,128)).astype(np.float32)})]:
    so=ort.SessionOptions(); so.intra_op_num_threads=2; s=ort.InferenceSession(f,so,providers=['CPUExecutionProvider'])
    s.run(None,feed); ts=[]
    for _ in range(10): a=time.perf_counter(); s.run(None,feed); ts.append(time.perf_counter()-a)
    print(ort.__version__,name,'median %.1f ms min %.1f'%(np.median(ts)*1e3,min(ts)*1e3))
