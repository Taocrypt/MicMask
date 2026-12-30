"""单窗内存/耗时：只加载 .pte 并跑 N 次一窗（随机谱），报告 加载前/加载后/推理后 RSS 与峰值，以及每窗耗时。用法：memwin.py X.pte N"""
import sys, time, resource, os
os.environ.setdefault("OMP_NUM_THREADS", "2")
import torch
from executorch.runtime import Runtime
def rss():
    for l in open("/proc/self/status"):
        if l.startswith("VmRSS"): return int(l.split()[1]) / 1024
r0 = rss(); t0 = time.time()
prog = Runtime.get().load_program(sys.argv[1]); m = prog.load_method("forward")
t1 = time.time(); r1 = rss()
shape = m.metadata.input_tensor_meta(0).sizes()
x = torch.randn(*shape) * 0.05
ts = []
for i in range(int(sys.argv[2])):
    a = time.time(); y = m.execute([x])[0]; ts.append(time.time() - a)
r2 = rss(); pk = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024
print(f"MEM {os.path.basename(sys.argv[1])} shape={tuple(shape)} rss0={r0:.0f} after_load={r1:.0f} after_run={r2:.0f} peak={pk:.0f} load_s={t1-t0:.2f} per_window_s={[round(t,2) for t in ts]}")
