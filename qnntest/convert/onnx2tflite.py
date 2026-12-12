#!/usr/bin/env python3
"""qnntest-9：ONNX（固定形状 fp32）→ TFLite fp32，给 LiteRT CompiledModel（CPU / MediaTek NPU）用；host 上与 ORT CPU 比 SNR。

  python onnx2tflite.py <模型.onnx> <输出目录> [--keep-nchw 输入名…] [--rename 新输入名,… 新输出名,…]

- 转换器：onnx2tf 2.6.9 的 flatbuffer_direct 后端（不依赖 TensorFlow），-nuo 不跑 onnxsim。
- 声码器（dec_rw / dec_rw_notail）输入是 NCW：用 --keep-nchw 保持输入形状与 ONNX 一致（qnntest App 按 ONNX 的 .onnx.inputs
  顺序和形状直接写入 LiteRT 输入缓冲）。ONNX 输入名是 /Mul_3_output_0 这种，先用 --rename 改成 z,har（只改转换用的副本）。
- onnx2tf 会给输入 ONNX 自动补算子名并写回原文件，所以总是先复制一份再转。
- 验证：同一组输入（<模型>.onnx.inputs）跑 ORT CPU 与 LiteRT 解释器（ai-edge-litert，CPU/XNNPACK），报 SNR、最大绝对误差、
  tflite 输入输出名与形状、算子统计（MediaTek 编译插件支持的算子见 LiteRT litert/vendors/mediatek/compiler/MediaTek_Neuro_Compiler.md）。
- 输出：<输出目录>/<名>.tflite、<名>.tflite.json（验证报告）。音色衍生模型的产物不进仓库。
"""
import argparse, collections, json, os, shutil, subprocess, sys, tempfile
import numpy as np, onnx, onnxruntime as ort


def rename(src, dst, ins, outs):
    m = onnx.load(src); g = m.graph; ren = {}
    for v, n in zip(g.input, ins): ren[v.name] = n
    for v, n in zip(g.output, outs): ren[v.name] = n
    for n in g.node:
        for k, x in enumerate(n.input):
            if x in ren: n.input[k] = ren[x]
        for k, x in enumerate(n.output):
            if x in ren: n.output[k] = ren[x]
    for v in list(g.input) + list(g.output): v.name = ren.get(v.name, v.name)
    onnx.save(m, dst)


def verify(onnx_path, tfl_path):
    from ai_edge_litert.interpreter import Interpreter
    s = ort.InferenceSession(onnx_path, providers=['CPUExecutionProvider'])
    raw = open(onnx_path + '.inputs', 'rb').read(); off = 0; vals = []
    for i in s.get_inputs():
        n = int(np.prod(i.shape)) * 4
        vals.append(np.frombuffer(raw[off:off + n], np.float32).reshape(i.shape)); off += n
    refs = s.run(None, {i.name: v for i, v in zip(s.get_inputs(), vals)})
    it = Interpreter(model_path=tfl_path, num_threads=4); it.allocate_tensors()
    ind, outd = it.get_input_details(), it.get_output_details()
    rep = dict(tfl_inputs=[[d['name'], d['shape'].tolist()] for d in ind], tfl_outputs=[[d['name'], d['shape'].tolist()] for d in outd])
    for d, v in zip(ind, vals):
        if tuple(d['shape']) != v.shape: raise SystemExit(f'输入形状不同：{d["name"]} {d["shape"]} vs {v.shape}')
        it.set_tensor(d['index'], v)
    it.invoke()
    ref = refs[0]
    ys = [it.get_tensor(d['index']) for d in outd]
    y = next((t for t in ys if t.shape == ref.shape), None)  # qnntest App 同样按元素数取输出
    if y is None: raise SystemExit(f'找不到与 ONNX 第一个输出同形状 {ref.shape} 的 tflite 输出')
    e = float(((ref - y) ** 2).sum()); p = float((ref ** 2).sum())
    rep['snr_db_vs_ort_cpu'] = round(10 * np.log10(p / max(e, 1e-30)), 1); rep['max_abs'] = float(np.abs(ref - y).max())
    rep['ops'] = dict(collections.Counter(o['op_name'] for o in it._get_ops_details() if o['op_name'] != 'DELEGATE').most_common())
    return rep


def main():
    ap = argparse.ArgumentParser(); ap.add_argument('model'); ap.add_argument('out')
    ap.add_argument('--keep-nchw', nargs='*', default=[]); ap.add_argument('--rename', nargs=2, metavar=('INS', 'OUTS'))
    A = ap.parse_args()
    name = os.path.basename(A.model)[:-5]; os.makedirs(A.out, exist_ok=True)
    with tempfile.TemporaryDirectory() as td:
        work = os.path.join(td, name + '.onnx')
        if A.rename: rename(A.model, work, A.rename[0].split(','), A.rename[1].split(','))
        else: shutil.copy(A.model, work)
        cmd = ['onnx2tf', '-i', work, '-o', os.path.join(td, 'o'), '-nuo']
        if A.keep_nchw: cmd += ['-k'] + A.keep_nchw
        print(' '.join(cmd)); subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL)
        dst = os.path.join(A.out, name + '.tflite')
        shutil.copy(os.path.join(td, 'o', name + '_float32.tflite'), dst)
    rep = dict(model=os.path.basename(A.model), tflite=os.path.basename(dst), tflite_bytes=os.path.getsize(dst), converter='onnx2tf 2.6.9 flatbuffer_direct')
    rep.update(verify(A.model, dst))
    json.dump(rep, open(dst + '.json', 'w'), ensure_ascii=False, indent=1)
    print(json.dumps({k: v for k, v in rep.items() if k != 'ops'}, ensure_ascii=False)); print('ops', rep['ops'])


if __name__ == '__main__':
    main()
