#!/usr/bin/env python3
"""把人声分离模板里手写的 LayerNorm 改成 fp16 安全的写法（2026-12-28，test5）。GPL-3.0。

用法：python fp16safe.py <输入模板.onnx> <输出模板.onnx> [k=0.03125]

模型的 attn_norm="ln_manual" 导出成：mean = x @ (1/C)；c = x - mean；var = (c*c) @ (1/C)；y = c / sqrt(var + eps)（模板里是 c * (1/sqrt)）。
真实权重下 c 最大约 465，c*c 最大约 2.1e5，超过 fp16 上限 65504：骁龙 HTP 以 fp16 跑时方差溢出，整窗谱 SNR 只有 15–16 dB。
改写：插入 c' = c * k，平方和归一都用 c'，eps 改成 eps * k^2。LayerNorm 对 c 的缩放不变，k 取 2 的整数次幂时
fp32 下每一步都只是指数平移，ORT CPU 输出逐位不变（沙箱 26 窗、ALL / BASIC 两种优化级别最大差 0）；k = 1/32 时 c'*c' 最大约 210。
只改节点，不碰外部数据（权重仍按偏移指向 .pte）。
"""
import sys
import numpy as np
import onnx
from onnx import helper, numpy_helper


def rewrite(m, k):
    g = m.graph
    nodes = list(g.node)
    prod = {o: n for n in nodes for o in n.output}
    cons = {}
    for n in nodes:
        for x in n.input:
            cons.setdefault(x, []).append(n)
    init = {t.name: t for t in g.initializer}

    def const_val(name):
        if name in init:
            return numpy_helper.to_array(init[name])
        p = prod.get(name)
        if p is not None and p.op_type == 'Constant':
            return numpy_helper.to_array(p.attribute[0].t)
        return None

    kname = 'fp16safe_ln_k'
    g.initializer.append(numpy_helper.from_array(np.array(k, np.float32), kname))
    cnt = 0
    new = []
    for n in nodes:
        new.append(n)
        if not (n.op_type == 'Mul' and len(n.input) == 2 and n.input[0] == n.input[1]):
            continue
        sub = n.input[0]
        if prod.get(sub) is None or prod[sub].op_type != 'Sub':
            continue
        mm = cons[n.output[0]]
        assert len(mm) == 1 and mm[0].op_type == 'MatMul', mm
        ad = cons[mm[0].output[0]]
        assert len(ad) == 1 and ad[0].op_type == 'Add', ad
        epsn = [x for x in ad[0].input if x != mm[0].output[0]][0]
        eps = const_val(epsn)
        assert eps is not None and eps.size == 1
        nm = 'fp16safe_eps_%d' % cnt
        g.initializer.append(numpy_helper.from_array((eps.astype(np.float32) * np.float32(k * k)).astype(np.float32).reshape(eps.shape), nm))
        ad[0].input[list(ad[0].input).index(epsn)] = nm
        s2 = sub + '_fp16safe'
        new.insert(len(new) - 1, helper.make_node('Mul', [sub, kname], [s2], name='/fp16safe/ln%d/Mul' % cnt))
        n.input[0] = s2
        n.input[1] = s2
        for c in cons[sub]:
            if c is n:
                continue
            assert c.op_type in ('Div', 'Mul'), c.op_type
            c.input[list(c.input).index(sub)] = s2
        cnt += 1
    # 去掉不再被引用的 Constant（原 eps）
    used = {x for n in new for x in n.input} | {o.name for o in g.output}
    new = [n for n in new if not (n.op_type == 'Constant' and n.output[0] not in used)]
    del g.node[:]
    g.node.extend(new)
    return cnt


if __name__ == '__main__':
    src, dst = sys.argv[1], sys.argv[2]
    k = float(sys.argv[3]) if len(sys.argv) > 3 else 0.03125
    assert k > 0 and float(np.log2(k)).is_integer(), 'k 必须是 2 的整数次幂'
    m = onnx.load(src, load_external_data=False)
    n = rewrite(m, k)
    print('LayerNorm 改写', n, '处')
    assert n == 20, n
    onnx.save(m, dst)
